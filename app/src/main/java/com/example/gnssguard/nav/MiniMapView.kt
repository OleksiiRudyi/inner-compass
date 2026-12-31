package com.example.gnssguard.nav

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow

/**
 * Small OSM map with a fixed crosshair in the centre.
 * One finger drags the map; two fingers zoom and twist it. Between touches the map keeps moving with
 * the car ([moveWithCar]), so the cross always shows the spot "I'm here" would set. The blue arrow is the direction of
 * travel ([travelBearing]); it points up the screen, unless the user turned the map to north ([toggleNorth]).
 */
class MiniMapView(context: Context) : View(context) {

    private val tiles = OsmTileCache(context) { postInvalidate() }

    private var mx = WebMercator.x(30.5234)
    private var my = WebMercator.y(50.4501)
    private var zoom = 18.0
    private val standInSource = Rect()
    private val standInTarget = RectF()

    private val heading = MapHeading()

    /** Direction of travel, degrees clockwise from north: what "I'm here" sets. */
    val travelBearing: Double get() = heading.travel

    val centerLatitude: Double get() = WebMercator.lat(my)
    val centerLongitude: Double get() = WebMercator.lon(mx)

    fun setCenter(latitude: Double, longitude: Double, bearing: Double, zoomLevel: Double = zoom) {
        mx = WebMercator.x(longitude)
        my = WebMercator.y(latitude)
        heading.set(bearing)
        zoom = zoomLevel.coerceIn(MIN_ZOOM, MAX_ZOOM)
        invalidate()
    }

    /** True once the user turned the map, by twisting it or with the rotate buttons. */
    var headingSetByUser = false
        private set
    private var touching = false
    private var pendingTurn = 0.0

    /** The car drove [meters] (negative = backwards) and turned [turnDegrees] clockwise since the last call. */
    fun moveWithCar(meters: Double, turnDegrees: Double) {
        pendingTurn += turnDegrees
        // Do not pull the map from under the finger. The spot is chosen when the finger lifts, so only the turn is kept.
        if (touching) return
        if (meters == 0.0 && kotlin.math.abs(pendingTurn) < 0.3) return
        heading.carTurned(pendingTurn)
        pendingTurn = 0.0
        val (lat, lon) = WebMercator.offset(centerLatitude, centerLongitude, meters, heading.travel)
        mx = WebMercator.x(lon)
        my = WebMercator.y(lat)
        invalidate()
    }

    /** Turns the map, or the arrow when north is up, by [degrees] clockwise on the screen. */
    fun turnBy(degrees: Double) {
        heading.turnOnScreen(degrees)
        headingSetByUser = true
        invalidate()
    }

    private var northAnimator: ValueAnimator? = null

    /** Turns the map to north up, or back to the direction of travel up. The chosen direction does not change. */
    fun toggleNorth() {
        northAnimator?.cancel()
        northAnimator = ValueAnimator.ofFloat(heading.northness.toFloat(), heading.toggleNorth().toFloat()).apply {
            duration = NORTH_TURN_MS
            addUpdateListener {
                heading.northness = (it.animatedValue as Float).toDouble()
                invalidate()
            }
            start()
        }
    }

    fun zoomBy(levels: Double) {
        zoom = (zoom + levels).coerceIn(MIN_ZOOM, MAX_ZOOM)
        invalidate()
    }

    fun release() {
        northAnimator?.cancel()
        tiles.shutdown()
    }

    private val dp = resources.displayMetrics.density
    private val tilePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val emptyPaint = Paint().apply { color = Color.rgb(230, 230, 225) }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(211, 47, 47); strokeWidth = 2.5f * dp; style = Paint.Style.STROKE
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 21, 101, 192) }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 21, 101, 192); strokeWidth = 3f * dp
        pathEffect = android.graphics.DashPathEffect(floatArrayOf(10f * dp, 7f * dp), 0f)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; textSize = 12f * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(220, 255, 255, 255) }
    private val badgeEdgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.LTGRAY; strokeWidth = dp; style = Paint.Style.STROKE
    }
    private val creditPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.DKGRAY; textSize = 9f * dp }

    /** Until a tile loads, shows the same place from another zoom level, so the map does not go blank while zooming. */
    private fun drawStandIn(canvas: Canvas, z: Int, tile: TileGrid.Tile, size: Float) {
        val left = tile.left.toFloat()
        val top = tile.top.toFloat()
        for (levels in 1..MAX_STAND_IN_LEVELS) {
            if (z - levels < 0) break
            val parent = tiles.peek(z - levels, tile.x shr levels, tile.y shr levels) ?: continue
            val part = TileGrid.partOfParent(tile.x, tile.y, levels, parent.width)
            standInSource.set(part.left, part.top, part.left + part.size, part.top + part.size)
            standInTarget.set(left - 0.5f, top - 0.5f, left + size + 0.5f, top + size + 0.5f)
            canvas.drawBitmap(parent, standInSource, standInTarget, tilePaint)
            return
        }
        val half = size / 2
        for (dx in 0..1) for (dy in 0..1) {
            val child = tiles.peek(z + 1, tile.x * 2 + dx, tile.y * 2 + dy) ?: continue
            standInTarget.set(left + dx * half, top + dy * half, left + (dx + 1) * half, top + (dy + 1) * half)
            canvas.drawBitmap(child, null, standInTarget, tilePaint)
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, emptyPaint)

        val up = heading.up
        val grid = TileGrid(width, height, dp, zoom, mx, my, up)
        canvas.save()
        canvas.translate(w / 2f, h / 2f)
        canvas.rotate(-up.toFloat())
        val rect = RectF()
        val size = grid.tileSize.toFloat()
        for (tile in grid.tiles) {
            val bmp = tiles.get(grid.tileZoom, tile.x, tile.y)
            val left = tile.left.toFloat()
            val top = tile.top.toFloat()
            // Half a pixel of overlap hides seams between scaled tiles.
            rect.set(left - 0.5f, top - 0.5f, left + size + 0.5f, top + size + 0.5f)
            if (bmp != null) canvas.drawBitmap(bmp, null, rect, tilePaint) else drawStandIn(canvas, grid.tileZoom, tile, size)
        }
        canvas.restore()

        // Direction of travel: up the screen, unless north is up. The long line is for lining it up with the street.
        canvas.save()
        canvas.rotate(heading.arrow.toFloat(), w / 2f, h / 2f)
        canvas.drawLine(w / 2f, h / 2f - hypot(w, h) / 2f, w / 2f, h / 2f - 46f * dp, linePaint)
        val mid = Path().apply {
            moveTo(w / 2f, h / 2f - 46f * dp)
            lineTo(w / 2f - 11f * dp, h / 2f - 24f * dp)
            lineTo(w / 2f + 11f * dp, h / 2f - 24f * dp)
            close()
        }
        canvas.drawPath(mid, arrowPaint)
        canvas.restore()
        // Crosshair.
        val r = 14f * dp
        canvas.drawCircle(w / 2f, h / 2f, r, crossPaint)
        canvas.drawLine(w / 2f - 2 * r, h / 2f, w / 2f - r * 0.4f, h / 2f, crossPaint)
        canvas.drawLine(w / 2f + r * 0.4f, h / 2f, w / 2f + 2 * r, h / 2f, crossPaint)
        canvas.drawLine(w / 2f, h / 2f - 2 * r, w / 2f, h / 2f - r * 0.4f, crossPaint)
        canvas.drawLine(w / 2f, h / 2f + r * 0.4f, w / 2f, h / 2f + 2 * r, crossPaint)

        // North badge, rotated with the map, plus the direction of travel. NavOverlay puts the button over it.
        val bx = w - COMPASS_CENTER_DP * dp
        val by = COMPASS_CENTER_DP * dp
        canvas.drawCircle(bx, by, 24f * dp, badgePaint)
        canvas.drawCircle(bx, by, 24f * dp, badgeEdgePaint)
        canvas.save()
        canvas.rotate(-up.toFloat(), bx, by)
        canvas.drawText("N", bx, by - 4f * dp, textPaint)
        canvas.drawLine(bx, by - 2f * dp, bx, by + 12f * dp, crossPaint)
        canvas.restore()
        canvas.drawText("%.0f°".format(heading.travel), bx, by + 40f * dp, textPaint)

        canvas.drawText("© OpenStreetMap contributors", 6f * dp, h - 6f * dp, creditPaint)
    }

    // ---- gestures ----
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0.0
    private var lastAngle = 0.0
    private var twoFinger = false
    private var twisted = 0.0
    private var twisting = false

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                twoFinger = false
                touching = true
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
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> touching = false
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
                    twisted += dA
                    // Zooming always twists a little: ignore it until it is clearly meant.
                    if (twisting || kotlin.math.abs(twisted) > MIN_TWIST_DEG) {
                        twisting = true
                        headingSetByUser = true
                        heading.turnOnScreen(dA)
                    }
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
        val (mxd, myd) = WebMercator.rotate(dx.toDouble(), dy.toDouble(), heading.up)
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
        twisted = 0.0; twisting = false
    }

    companion object {
        /** Distance of the compass centre from the top and the right edge. */
        const val COMPASS_CENTER_DP = 38f
        private const val NORTH_TURN_MS = 300L
        private const val MIN_TWIST_DEG = 4.0
        private const val MAX_STAND_IN_LEVELS = 4
        private const val MIN_ZOOM = 3.0
        private const val MAX_ZOOM = 20.0
    }
}
