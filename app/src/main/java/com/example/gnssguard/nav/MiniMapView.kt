package com.example.gnssguard.nav

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow

/**
 * Small OSM map with a fixed crosshair in the centre.
 * One finger drags the map; two fingers zoom and twist it. The bearing that points up the screen
 * ([bearingUp]) is taken as the direction of travel when the user taps "I'm here".
 */
class MiniMapView(context: Context) : View(context) {

    private val tiles = OsmTileCache(context) { postInvalidate() }

    private var mx = WebMercator.x(30.5234)
    private var my = WebMercator.y(50.4501)
    private var zoom = 16.0

    /** Bearing (degrees clockwise from north) that points up the screen. */
    var bearingUp = 0.0
        private set

    val centerLatitude: Double get() = WebMercator.lat(my)
    val centerLongitude: Double get() = WebMercator.lon(mx)

    fun setCenter(latitude: Double, longitude: Double, bearing: Double, zoomLevel: Double = zoom) {
        mx = WebMercator.x(longitude)
        my = WebMercator.y(latitude)
        bearingUp = (bearing + 360.0) % 360.0
        zoom = zoomLevel.coerceIn(MIN_ZOOM, MAX_ZOOM)
        invalidate()
    }

    fun release() = tiles.shutdown()

    private val dp = resources.displayMetrics.density
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = Color.rgb(230, 230, 225) }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(211, 47, 47); strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 21, 101, 192) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = 12f * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 255, 255, 255) }
    private val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 9f * dp }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, emptyPaint)

        val z = floor(zoom).toInt().coerceIn(MIN_ZOOM.toInt(), MAX_ZOOM.toInt())
        val s = 2.0.pow(zoom - z)
        val worldTiles = 1 shl z
        val cx = mx * WebMercator.TILE_SIZE * worldTiles
        val cy = my * WebMercator.TILE_SIZE * worldTiles
        val radius = hypot(w, h) / 2.0 / s
        val tileStep = WebMercator.TILE_SIZE

        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(-bearingUp.toFloat())
        val x0 = floor((cx - radius) / tileStep).toInt()
        val x1 = floor((cx + radius) / tileStep).toInt()
        val y0 = floor((cy - radius) / tileStep).toInt()
        val y1 = floor((cy + radius) / tileStep).toInt()
        val rect = RectF()
        for (tx in x0..x1) for (ty in y0..y1) {
            val bmp = tiles.get(z, tx, ty) ?: continue
            val left = ((tx * tileStep - cx) * s).toFloat()
            val top = ((ty * tileStep - cy) * s).toFloat()
            val size = (tileStep * s).toFloat()
            // Half a pixel of overlap hides seams between scaled tiles.
            rect.set(left - 0.5f, top - 0.5f, left + size + 0.5f, top + size + 0.5f)
            canvas.drawBitmap(bmp, null, rect, tilePaint)
        }
        canvas.restore()

        // Direction of travel: always up the screen.
        val mid = Path().apply {
            moveTo(w / 2f, h / 2f - 46f * dp)
            lineTo(w / 2f - 11f * dp, h / 2f - 24f * dp)
            lineTo(w / 2f + 11f * dp, h / 2f - 24f * dp)
            close()
        }
        canvas.drawPath(mid, arrowPaint)
        // Crosshair.
        val r = 14f * dp
        canvas.drawCircle(w / 2f, h / 2f, r, crossPaint)
        canvas.drawLine(w / 2f - 2 * r, h / 2f, w / 2f - r * 0.4f, h / 2f, crossPaint)
        canvas.drawLine(w / 2f + r * 0.4f, h / 2f, w / 2f + 2 * r, h / 2f, crossPaint)
        canvas.drawLine(w / 2f, h / 2f - 2 * r, w / 2f, h / 2f - r * 0.4f, crossPaint)
        canvas.drawLine(w / 2f, h / 2f + r * 0.4f, w / 2f, h / 2f + 2 * r, crossPaint)

        // North badge, rotated with the map, plus the heading that is up.
        val bx = w - 26f * dp
        val by = 26f * dp
        canvas.drawCircle(bx, by, 18f * dp, badgePaint)
        canvas.save()
        canvas.rotate(-bearingUp.toFloat(), bx, by)
        canvas.drawText("N", bx, by - 4f * dp, textPaint)
        canvas.drawLine(bx, by - 2f * dp, bx, by + 12f * dp, crossPaint)
        canvas.restore()
        canvas.drawText("%.0f°".format(bearingUp), bx, by + 34f * dp, textPaint)

        canvas.drawText("© OpenStreetMap contributors", 6f * dp, h - 6f * dp, creditPaint)
    }

    // ---- gestures ----
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0.0
    private var lastAngle = 0.0
    private var twoFinger = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                twoFinger = false
                lastX = event.x; lastY = event.y
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                // Re-baseline whenever the finger count changes, so nothing jumps.
                val upIndex = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
                val ids = (0 until event.pointerCount).filter { it != upIndex }
                twoFinger = ids.size >= 2
                if (twoFinger) baselineTwo(event, ids[0], ids[1])
                else if (ids.isNotEmpty()) { lastX = event.getX(ids[0]); lastY = event.getY(ids[0]) }
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2) {
                    val (fx, fy, span, angle) = twoState(event, 0, 1)
                    pan(fx - lastX, fy - lastY)
                    if (lastSpan > 10.0 && span > 10.0) {
                        zoom = (zoom + ln(span / lastSpan) / ln(2.0)).coerceIn(MIN_ZOOM, MAX_ZOOM)
                    }
                    var dA = angle - lastAngle
                    if (dA > 180) dA -= 360
                    if (dA < -180) dA += 360
                    bearingUp = ((bearingUp - dA) % 360.0 + 360.0) % 360.0
                    lastX = fx; lastY = fy; lastSpan = span; lastAngle = angle
                } else if (!twoFinger) {
                    pan(event.x - lastX, event.y - lastY)
                    lastX = event.x; lastY = event.y
                }
                invalidate()
            }
        }
        return true
    }

    private fun pan(dx: Float, dy: Float) {
        val (mxd, myd) = WebMercator.rotate(dx.toDouble(), dy.toDouble(), bearingUp)
        val scale = WebMercator.TILE_SIZE * 2.0.pow(zoom)
        mx -= mxd / scale
        my = (my - myd / scale).coerceIn(0.0, 1.0)
        mx = ((mx % 1.0) + 1.0) % 1.0
    }

    private data class Two(val fx: Float, val fy: Float, val span: Double, val angle: Double)

    private fun twoState(e: MotionEvent, a: Int, b: Int): Two {
        val ax = e.getX(a); val ay = e.getY(a); val bx = e.getX(b); val by = e.getY(b)
        return Two(
            (ax + bx) / 2f, (ay + by) / 2f,
            hypot((bx - ax).toDouble(), (by - ay).toDouble()),
            Math.toDegrees(atan2((by - ay).toDouble(), (bx - ax).toDouble()))
        )
    }

    private fun baselineTwo(e: MotionEvent, a: Int, b: Int) {
        val t = twoState(e, a, b)
        lastX = t.fx; lastY = t.fy; lastSpan = t.span; lastAngle = t.angle
    }

    companion object {
        private const val MIN_ZOOM = 3.0
        private const val MAX_ZOOM = 19.0
    }
}
