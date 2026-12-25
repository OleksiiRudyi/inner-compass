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
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * The floating "I'm here" bubble and the mini-map panel it opens, drawn over other apps
 * (Google Maps keeps navigating underneath). Plain Views, all calls on the main thread.
 */
class NavOverlay(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        /** Where the panel's map should start: latitude, longitude, bearing up. */
        fun initialView(): Triple<Double, Double, Double>
        fun onImHere(latitude: Double, longitude: Double, headingDegrees: Double): String?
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

    /** Short status in the bubble, e.g. current DR speed. */
    fun setBubbleText(text: String, anchored: Boolean) {
        bubble?.let {
            it.text = text
            (it.background as? GradientDrawable)?.setColor(
                if (anchored) Color.argb(230, 46, 125, 50) else Color.argb(230, 21, 101, 192)
            )
        }
    }

    /** One line about the car connection, shown in the panel (e.g. "Car data: listening (1480 frames/s)"). */
    fun setCarStatus(text: String) {
        if (text == carStatus) return
        carStatus = text
        carStatusView?.text = text
    }

    fun togglePanel() = if (panel == null) showPanel() else hidePanel()

    private fun showPanel() {
        val metrics = context.resources.displayMetrics
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(10), px(10), px(10))
            background = GradientDrawable().apply {
                cornerRadius = 16f * dp
                setColor(Color.WHITE)
            }
            elevation = 12f * dp
        }
        root.addView(TextView(context).apply {
            text = "Drag the map so the cross is on your real spot. Twist with two fingers so your direction of travel points up."
            textSize = 13f
            setTextColor(Color.DKGRAY)
        })
        val mapView = MiniMapView(context).also { m ->
            val (lat, lon, bearing) = callbacks.initialView()
            m.setCenter(lat, lon, bearing)
        }
        root.addView(mapView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = px(6); bottomMargin = px(6)
        })

        val speedRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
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
        root.addView(speedRow)
        refreshSpeedButtons()
        carStatusView = TextView(context).apply {
            text = carStatus; textSize = 12f; setTextColor(Color.DKGRAY)
        }.also { root.addView(it) }

        val status = TextView(context).apply { textSize = 12f; setTextColor(Color.rgb(183, 28, 28)); visibility = View.GONE }
        root.addView(status)

        val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(smallButton("Close") { hidePanel() }, LinearLayout.LayoutParams(0, px(52), 1f))
        actions.addView(smallButton("Turn off") { callbacks.onTurnOff() }, LinearLayout.LayoutParams(0, px(52), 1f).apply { marginStart = px(6) })
        actions.addView(Button(context).apply {
            text = "I'm here"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply { cornerRadius = 10f * dp; setColor(Color.rgb(46, 125, 50)) }
            setOnClickListener {
                val error = callbacks.onImHere(mapView.centerLatitude, mapView.centerLongitude, mapView.bearingUp)
                if (error == null) hidePanel() else showError(error)
            }
        }, LinearLayout.LayoutParams(0, px(52), 1.6f).apply { marginStart = px(6) })
        root.addView(actions)

        val params = overlayParams(metrics.widthPixels - px(24), (metrics.heightPixels * 0.62).toInt()).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = px(24)
        }
        windowManager.addView(root, params)
        panel = root
        map = mapView
        panelStatus = status
    }

    private fun showError(message: String) {
        val status = panelStatus ?: return
        status.text = message + "  (tap here to open Developer options)"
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
        panelStatus = null
        carStatusView = null
    }

    fun removeAll() {
        hidePanel()
        bubble?.let { runCatching { windowManager.removeView(it) } }
        bubble = null
    }

    companion object {
        val SPEED_PRESETS = listOf(0, 20, 40, 60, 80, 100)
    }
}
