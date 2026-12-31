package com.example.gnssguard.nav

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/**
 * The floating "I'm here" bubble and the full-screen map it opens, drawn over other apps
 * (Google Maps keeps navigating underneath). Plain Views, all calls on the main thread.
 */
class NavOverlay(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        /** Called when the map opens: where it should start. */
        fun pickerStart(): PickerStart
        /** Returns null on success, or a message for the user. */
        fun onImHere(latitude: Double, longitude: Double, headingDegrees: Double, headingSetByUser: Boolean): String?
        fun onPickerClosed()
        /** false = test mode: the app calculates its position but Maps keeps the real GPS. */
        fun sendToMaps(): Boolean
        fun mockWholePhone(): Boolean
        fun onMockWholePhone(on: Boolean): String?
        fun snapToRoads(): Boolean
        fun onSnapToRoads(on: Boolean)
        fun onSendToMaps(on: Boolean): String?
        fun onManualSpeedKph(kph: Int)
        fun manualSpeedKph(): Int
        fun onTurnOff()
    }

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = context.resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    private var bubble: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var map: MiniMapView? = null
    private var menu: View? = null
    private var panelStatus: TextView? = null
    private var carStatusView: TextView? = null
    private var carStatus = ""
    private val speedButtons = mutableMapOf<Int, Button>()

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        // Not focusable: Maps keeps keyboard/voice focus, touches outside our windows go to Maps.
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT
    )

    @SuppressLint("ClickableViewAccessibility")
    fun showBubble() {
        if (bubble != null) return
        val view = TextView(context).apply {
            text = "I'm\nhere"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(230, 21, 101, 192))
                setStroke(px(2), Color.WHITE)
            }
            elevation = 8f * dp
        }
        val params = overlayParams(px(64), px(64)).apply {
            gravity = Gravity.TOP or Gravity.START
            x = px(12)
            y = px(220)
        }
        val slop = ViewConfiguration.get(context).scaledTouchSlop
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragging = false
        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; dragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX; val dy = e.rawY - downY
                    if (dragging || abs(dx) > slop || abs(dy) > slop) {
                        dragging = true
                        params.x = startX + dx.toInt(); params.y = startY + dy.toInt()
                        windowManager.updateViewLayout(view, params)
                    }
                }
                MotionEvent.ACTION_UP -> if (!dragging) togglePanel()
            }
            true
        }
        windowManager.addView(view, params)
        bubble = view
        bubbleParams = params
    }

    /** Short status in the bubble, e.g. current DR speed. Orange when the user should check or confirm the position. */
    fun setBubbleText(text: String, anchored: Boolean, checkDirection: Boolean = false) {
        bubble?.let {
            it.text = text
            (it.background as? GradientDrawable)?.setColor(
                when {
                    checkDirection -> Color.argb(230, 239, 108, 0)
                    anchored -> Color.argb(230, 46, 125, 50)
                    else -> Color.argb(230, 21, 101, 192)
                }
            )
        }
    }

    /** One line about the car connection, shown in the panel (e.g. "Car data: listening (1480 frames/s)"). */
    fun setCarStatus(text: String) {
        if (text == carStatus) return
        carStatus = text
        carStatusView?.text = text
    }

    fun togglePanel() = if (panel == null) showPanel() else closePicker()

    /**
     * Full-screen map with a few buttons on top. Every button is pinned to an edge or corner, so the same
     * layout works in portrait and landscape, and turning the phone keeps the chosen spot.
     */
    private fun showPanel() {
        val root = FrameLayout(context).apply { setBackgroundColor(Color.WHITE) }
        val mapView = MiniMapView(context).also { m ->
            val start = callbacks.pickerStart()
            m.setCenter(start.latitude, start.longitude, start.headingDegrees)
        }
        root.addView(mapView, FrameLayout.LayoutParams(MATCH, MATCH))

        fun place(view: View, w: Int, h: Int, gravity: Int, x: Int = 12, y: Int = 12) =
            root.addView(view, FrameLayout.LayoutParams(w, h, gravity).apply { setMargins(px(x), px(y), px(x), px(y)) })

        place(mapButton("☰  Menu") { toggleMenu() }, px(104), px(52), Gravity.TOP or Gravity.START)
        // The compass is drawn by the map; this is only its touch area.
        val compass = View(context).apply {
            contentDescription = "Turn the map to north or back"
            setOnClickListener { mapView.toggleNorth() }
        }
        val compassMargin = MiniMapView.COMPASS_CENTER_DP.toInt() - COMPASS_TOUCH_DP / 2
        place(compass, px(COMPASS_TOUCH_DP), px(COMPASS_TOUCH_DP), Gravity.TOP or Gravity.END, compassMargin, compassMargin)
        // Turn the map (or the arrow, when north is up) until the street runs along the dashed line.
        val turn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(mapButton("⟲") { mapView.turnBy(-TURN_STEP_DEG) }, LinearLayout.LayoutParams(px(56), px(56)))
            addView(mapButton("⟳") { mapView.turnBy(TURN_STEP_DEG) }, LinearLayout.LayoutParams(px(56), px(56)).apply { topMargin = px(8) })
        }
        place(turn, WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.START)
        val zoom = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(mapButton("+") { mapView.zoomBy(1.0) }, LinearLayout.LayoutParams(px(56), px(56)))
            addView(mapButton("−") { mapView.zoomBy(-1.0) }, LinearLayout.LayoutParams(px(56), px(56)).apply { topMargin = px(8) })
        }
        place(zoom, WRAP, WRAP, Gravity.CENTER_VERTICAL or Gravity.END)
        place(mapButton("Close") { closePicker() }, px(104), px(60), Gravity.BOTTOM or Gravity.START, y = 22)
        place(Button(context).apply {
            text = "I'm here"
            textSize = 18f
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = 14f * dp; setColor(Color.rgb(46, 125, 50)) }
            setOnClickListener {
                val error = callbacks.onImHere(
                    mapView.centerLatitude, mapView.centerLongitude, mapView.travelBearing, mapView.headingSetByUser
                )
                if (error == null) hidePanel() else showError(error)
            }
        }, px(184), px(60), Gravity.BOTTOM or Gravity.END, y = 22)

        val status = TextView(context).apply {
            textSize = 13f
            setTextColor(Color.rgb(183, 28, 28))
            setBackgroundColor(Color.WHITE)
            setPadding(px(10), px(10), px(10), px(10))
            visibility = View.GONE
        }
        place(status, WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, y = 92)

        // Scrolls when it does not fit, which is the case in landscape.
        val menuView = ScrollView(context).apply { addView(buildMenu()); visibility = View.GONE }
        root.addView(menuView, FrameLayout.LayoutParams(px(320), WRAP, Gravity.TOP or Gravity.START).apply {
            setMargins(px(12), px(70), px(12), px(12))
        })

        // MATCH_PARENT without NO_LIMITS: Android keeps the window inside the system bars and re-lays it out on rotation.
        val params = overlayParams(MATCH, MATCH).apply { flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE }
        windowManager.addView(root, params)
        panel = root
        map = mapView
        menu = menuView
        panelStatus = status
    }

    private fun toggleMenu() {
        menu?.let { it.visibility = if (it.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
    }

    private fun buildMenu(): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(12), px(12), px(12))
            background = GradientDrawable().apply { cornerRadius = 14f * dp; setColor(Color.WHITE) }
            elevation = 10f * dp
        }
        box.addView(TextView(context).apply {
            text = "Drag the map so the cross is on your spot. Turn it so your street runs along the dashed line, away from you. Tap the compass for north up; the arrow keeps your direction."
            textSize = 13f
            setTextColor(Color.DKGRAY)
        })
        carStatusView = TextView(context).apply {
            text = carStatus; textSize = 12f; setTextColor(Color.DKGRAY); setPadding(0, px(8), 0, 0)
        }.also { box.addView(it) }
        val speedRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(8), 0, 0)
        }
        speedRow.addView(TextView(context).apply { text = "km/h"; textSize = 12f; setTextColor(Color.DKGRAY) })
        speedButtons.clear()
        for (kph in SPEED_PRESETS) {
            val b = smallButton(kph.toString()) {
                callbacks.onManualSpeedKph(kph)
                refreshSpeedButtons()
            }
            speedButtons[kph] = b
            speedRow.addView(b, LinearLayout.LayoutParams(0, px(44), 1f).apply { marginStart = px(4) })
        }
        box.addView(speedRow)
        refreshSpeedButtons()
        fun mapsLabel() = if (callbacks.sendToMaps()) "Maps shows: app position" else "Maps shows: real GPS (test mode)"
        val mapsButton = smallButton(mapsLabel()) {}
        mapsButton.setOnClickListener {
            callbacks.onSendToMaps(!callbacks.sendToMaps())?.let { showError(it) }
            mapsButton.text = mapsLabel()
        }
        box.addView(mapsButton, LinearLayout.LayoutParams(MATCH, px(48)).apply { topMargin = px(8) })
        fun scopeLabel() = if (callbacks.mockWholePhone()) "Position for: all apps, always" else "Position for: auto (real GPS kept while good)"
        val scopeButton = smallButton(scopeLabel()) {}
        scopeButton.setOnClickListener {
            callbacks.onMockWholePhone(!callbacks.mockWholePhone())?.let { showError(it) }
            scopeButton.text = scopeLabel()
        }
        box.addView(scopeButton, LinearLayout.LayoutParams(MATCH, px(48)).apply { topMargin = px(8) })
        fun roadsLabel() = if (callbacks.snapToRoads()) "Keep on roads: on" else "Keep on roads: off"
        val roadsButton = smallButton(roadsLabel()) {}
        roadsButton.setOnClickListener {
            callbacks.onSnapToRoads(!callbacks.snapToRoads())
            roadsButton.text = roadsLabel()
        }
        box.addView(roadsButton, LinearLayout.LayoutParams(MATCH, px(48)).apply { topMargin = px(8) })
        box.addView(
            smallButton("Back to real GPS") { callbacks.onTurnOff() },
            LinearLayout.LayoutParams(MATCH, px(48)).apply { topMargin = px(8) }
        )
        return box
    }

    /** Keeps the open map under the moving car. */
    fun moveMapWithCar(meters: Double, turnDegrees: Double) {
        map?.moveWithCar(meters, turnDegrees)
    }

    private fun closePicker() {
        hidePanel()
        callbacks.onPickerClosed()
    }

    /** After a rotation the bubble could be left outside the screen. */
    fun onScreenChanged() {
        val view = bubble ?: return
        val params = bubbleParams ?: return
        val metrics = context.resources.displayMetrics
        params.x = params.x.coerceIn(0, (metrics.widthPixels - params.width).coerceAtLeast(0))
        params.y = params.y.coerceIn(0, (metrics.heightPixels - params.height).coerceAtLeast(0))
        windowManager.updateViewLayout(view, params)
    }

    private fun showError(message: String) {
        val status = panelStatus ?: return
        status.text = message + "  (tap here to open Developer options)"
        menu?.visibility = View.GONE
        status.visibility = View.VISIBLE
        status.setOnClickListener {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    private fun refreshSpeedButtons() {
        val current = callbacks.manualSpeedKph()
        speedButtons.forEach { (kph, b) ->
            (b.background as? GradientDrawable)?.setColor(
                if (kph == current) Color.rgb(21, 101, 192) else Color.rgb(236, 239, 241)
            )
            b.setTextColor(if (kph == current) Color.WHITE else Color.BLACK)
        }
    }

    private fun mapButton(label: String, onClick: () -> Unit) = smallButton(label, onClick).apply {
        textSize = if (label.length == 1) 24f else 15f
        background = GradientDrawable().apply {
            cornerRadius = 14f * dp
            setColor(Color.argb(235, 255, 255, 255))
            setStroke(px(1), Color.LTGRAY)
        }
        elevation = 4f * dp
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(context).apply {
        text = label
        textSize = 14f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(px(2), 0, px(2), 0)
        setTextColor(Color.BLACK)
        background = GradientDrawable().apply { cornerRadius = 10f * dp; setColor(Color.rgb(236, 239, 241)) }
        setOnClickListener { onClick() }
    }

    fun hidePanel() {
        panel?.let { runCatching { windowManager.removeView(it) } }
        map?.release()
        panel = null
        map = null
        menu = null
        panelStatus = null
        carStatusView = null
    }

    fun removeAll() {
        hidePanel()
        bubble?.let { runCatching { windowManager.removeView(it) } }
        bubble = null
    }

    companion object {
        private const val MATCH = FrameLayout.LayoutParams.MATCH_PARENT
        private const val WRAP = FrameLayout.LayoutParams.WRAP_CONTENT
        private const val TURN_STEP_DEG = 5.0
        private const val COMPASS_TOUCH_DP = 60
        val SPEED_PRESETS = listOf(0, 20, 40, 60, 80, 100)
    }
}
