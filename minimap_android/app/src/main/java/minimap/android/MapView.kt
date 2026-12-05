package minimap.android

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.tan

/**
 * Colours and fonts of the map. Day: those of the emulator (tools/emulator/sdl_demo.c in
 * minimap). Night: dark ground, muted roads, light labels on dark halos, a lighter route.
 * Label sizes are the same by day and night (the driver's label placement measures them).
 */
class Palette(night: Boolean) {
    // per road class: motorway, trunk, primary, secondary, tertiary, the five links,
    // unclassified, residential, living street, service, road
    private val fill = if (night) intArrayOf(
        0xB06070, 0xB07258, 0xA3824F, 0x8E9050, 0x6B7079, 0xB06070, 0xB07258, 0xA3824F,
        0x8E9050, 0x6B7079, 0x5E636B, 0x5E636B, 0x54585F, 0x4C5057, 0x4C5057
    ) else intArrayOf(
        0xE892A2, 0xF9B29C, 0xFCD6A4, 0xF7FABF, 0xFFFFFF, 0xE892A2, 0xF9B29C, 0xFCD6A4,
        0xF7FABF, 0xFFFFFF, 0xFFFFFF, 0xFFFFFF, 0xEDEDED, 0xFFFFFF, 0xDDDDDD
    )
    private val case = if (night) intArrayOf(
        0x6E2E40, 0x74402F, 0x66502C, 0x555830, 0x3A3E45, 0x6E2E40, 0x74402F, 0x66502C,
        0x555830, 0x3A3E45, 0x383C42, 0x383C42, 0x33363B, 0x303338, 0x303338
    ) else intArrayOf(
        0xC24E6B, 0xC84E2F, 0xA06B00, 0x707D05, 0x8F8F8F, 0xC24E6B, 0xC84E2F, 0xA06B00,
        0x707D05, 0x8F8F8F, 0xB5B5B5, 0xB5B5B5, 0xC4C4C4, 0xC4C4C4, 0xAAAAAA
    )
    // thin roads (zoomed out) are drawn in the outline colour by day; at night that is too
    // close to the ground, so they take the fill colour
    private val thinFill = night
    val background = if (night) 0xFF1E2126.toInt() else 0xFFF2EFE9.toInt()
    val halo = if (night) background else Color.WHITE
    private val route = if (night) 0xFF5C8DFF.toInt() else 0xFF286EEB.toInt()
    /** the border around the vehicle (its own colour is MapView's): dark on the light map,
     *  white on the dark one */
    val vehicleEdge = if (night) Color.WHITE else 0xFF1E2126.toInt()
    private val closed = if (night) 0xFFFF5A5A.toInt() else 0xFFD32F2F.toInt()
    private val jam = if (night) 0xFFFFA742.toInt() else 0xFFF57C00.toInt()
    private val place = if (night) 0xFFE6E6E6.toInt() else 0xFF1E1E1E.toInt()
    private val street = if (night) 0xFFD0D0D0.toInt() else 0xFF323232.toInt()
    private val number = if (night) 0xFFB09A80.toInt() else 0xFF7A6046.toInt()

    fun lineColor(cls: Int, pass: Int): Int = when {
        cls == Native.CLASS_CLOSED -> closed
        cls == Native.CLASS_JAM -> jam
        cls >= Native.CLASS_COUNT -> route
        pass == Native.PASS_FILL || (thinFill && pass != Native.PASS_CASING) -> fill[cls] or 0xFF000000.toInt()
        else -> case[cls] or 0xFF000000.toInt()
    }

    /** label paint per style class, sizes in logical pixels (the canvas is scaled to dp) */
    fun textPaint(cls: Int): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        when (cls) {
            Native.PLACE_CLASS -> { textSize = 17f; typeface = Typeface.DEFAULT_BOLD; color = place }
            Native.PLACE_CLASS + 1 -> { textSize = 14f; typeface = Typeface.DEFAULT_BOLD; color = place }
            Native.PLACE_CLASS + 2 -> { textSize = 12f; color = place }
            Native.NUMBER_CLASS -> { textSize = 9.5f; color = number }
            else -> { textSize = 11f; color = street }
        }
    }
}

/** 2^32 world coordinates of the driver (mm_lonlat_to_world) */
object World {
    const val SIZE = 4294967296.0
    fun x(lon: Double) = (lon + 180.0) / 360.0 * SIZE
    fun y(lat: Double) = (1.0 - asinh(tan(lat * PI / 180.0)) / PI) / 2.0 * SIZE
    fun lon(x: Double) = x / SIZE * 360.0 - 180.0
    fun lat(y: Double) = atan(sinh(PI * (1.0 - 2.0 * y / SIZE))) * 180.0 / PI
    /** pixels per world unit at a zoom (256 px tiles) */
    fun ppu(zoom: Float) = 2.0.pow(zoom - 24.0)
}

/**
 * Shows the frames the driver records. While a frame is rendered the last one is moved and
 * scaled with the gesture, so panning and zooming stay smooth whatever the driver costs.
 */
class MapView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    interface Listener {
        fun onMapTap(lon: Double, lat: Double)
        fun onUserMoved()
        fun onFrameDrawn(canvasMs: Double)
        fun onTurn(bearing: Float)
    }

    var listener: Listener? = null
    var state: AppState? = null
        set(v) { field = v; invalidate() }

    /** day or night colours, from the activity's configuration (night mode) */
    private val pal = Palette((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
        Configuration.UI_MODE_NIGHT_YES)

    /** logical pixel = dp: the driver's line widths and label metrics are meant for ~1 px = 1 dp */
    private val scale = resources.displayMetrics.density
    private var cwx = World.x(10.0)
    private var cwy = World.y(53.55)
    var zoom = 13f
        private set
    private var frame: Frame? = null

    val centerLon get() = World.lon(cwx)
    val centerLat get() = World.lat(cwy)

    // Heading up: the map turns so that the direction of travel points up, around the centre
    // (cwx, cwy), which sits below the screen's middle (anchorY). The driver draws north up; the turn is
    // the canvas's, and a turned frame is a square that covers the screen at any angle, so
    // turning costs no driver time.
    var headingUp = false
        set(v) { field = v; target = if (v) heading else 0f; changed() }
    private var heading = 0f        // the last known direction of travel
    private var headingKnown = false    // one was given since the app started
    private var target = 0f         // the turn to reach
    private var bearing = 0f        // the turn shown, degrees clockwise from north
    private var lastTick = 0L
    private var shownTurn = Float.NaN

    /** the direction of travel with every fix, degrees clockwise from north; negative = keep */
    fun setHeading(h: Float) {
        if (h < 0) return
        heading = h
        headingKnown = true
        if (headingUp && h != target) { target = h; invalidate() }
    }

    // Where the centre lies on the screen, and with it the position that is followed.
    // Across: the middle; held sideways, the cards cover the left half of the screen
    // (ScreenLayout), so the middle of the right half. Down: ANCHOR_DOWN of the height, the
    // same with north up and with the direction of travel up.
    private val sideways get() = ScreenLayout.isSideways(width, height)
    private fun anchorX() = width / scale * if (sideways) 0.75f else 0.5f
    private fun anchorY() = height / scale * ANCHOR_DOWN

    /** how far the world point under screen pixel (px, py) lies from the centre, at zoom z */
    private fun offset(px: Float, py: Float, z: Float): Pair<Double, Double> {
        val x = (px / scale - anchorX()).toDouble()
        val y = (py / scale - anchorY()).toDouble()
        val b = Math.toRadians(bearing.toDouble())
        val ppu = World.ppu(z)
        return Pair((x * cos(b) - y * sin(b)) / ppu, (x * sin(b) + y * cos(b)) / ppu)
    }

    fun setCenter(lon: Double, lat: Double, z: Float? = null) {
        cwx = World.x(lon)
        cwy = World.y(lat)
        if (z != null) zoom = z.coerceIn(MIN_ZOOM, MAX_ZOOM)
        changed()
    }

    /** a view that shows both points */
    fun fit(lon0: Double, lat0: Double, lon1: Double, lat1: Double) {
        val x0 = World.x(lon0); val x1 = World.x(lon1); val y0 = World.y(lat0); val y1 = World.y(lat1)
        cwx = (x0 + x1) / 2
        cwy = (y0 + y1) / 2
        val lw = width / scale * if (sideways) 0.4 else 0.8      // sideways: in the right half
        val lh = height / scale * 0.6
        val dx = max(kotlin.math.abs(x1 - x0), 1.0); val dy = max(kotlin.math.abs(y1 - y0), 1.0)
        val ppu = min(lw / dx, lh / dy)
        zoom = (ln(ppu) / ln(2.0) + 24.0).toFloat().coerceIn(MIN_ZOOM, 17f)
        // the two points around the screen's middle height, not around the centre below it
        val (ox, oy) = offset(anchorX() * scale, height / 2f, zoom)
        cwx = (cwx - ox).coerceIn(0.0, World.SIZE - 1)
        cwy = (cwy - oy).coerceIn(0.0, World.SIZE - 1)
        changed()
    }

    fun redraw() = changed()

    private fun changed() {
        invalidate()
        if (width <= 0 || height <= 0) return
        val lw = width / scale
        val lh = height / scale
        // the frame is drawn around the screen's middle, which is not always the centre
        val (ox, oy) = offset(width / 2f, height / 2f, zoom)
        val wx = cwx + ox
        val wy = cwy + oy
        if (!headingUp && bearing == 0f) {
            Driver.requestRender(RenderRequest(World.lon(wx), World.lat(wy), zoom, lw.toInt(), lh.toInt(), wx, wy))
            return
        }
        // turned: a square that covers the screen at any angle; the margin lets the turn go
        // on by 10 degrees before the next frame (onDraw asks for it)
        val side = (hypot(lw, lh) + 64).toInt()
        Driver.requestRender(RenderRequest(World.lon(wx), World.lat(wy), zoom, side, side, wx, wy, bearing))
    }

    /** -180 .. 180 */
    private fun norm(a: Float) = ((a % 360f) + 540f) % 360f - 180f

    /** one step of the turn towards its target, by time: smooth whatever the fix rate */
    private fun turnStep() {
        val now = SystemClock.uptimeMillis()
        val d = norm(target - bearing)
        if (d == 0f) { lastTick = 0L; return }
        val dt = if (lastTick == 0L) 16L else min(now - lastTick, 100L)
        lastTick = now
        bearing = if (abs(d) < 0.3f) target else norm(bearing + d * (1 - exp(-dt / 300.0)).toFloat())
        if (bearing == target) lastTick = 0L else postInvalidateOnAnimation()
        val r = frame?.req
        if (r != null && abs(norm(bearing - r.bearing)) > 10f) changed()
    }

    /** a new frame from the driver; the old one goes back */
    fun show(f: Frame) {
        val old = frame
        frame = f
        if (old != null) Driver.release(old)
        invalidate()
    }

    /** the view goes away: its frame goes back to the pool (the pool has only three) */
    fun detach() {
        frame?.let { Driver.release(it) }
        frame = null
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = changed()

    // ---------------------------------------------------------------- drawing
    private val linePaints = HashMap<Int, Paint>()
    private val textPaints = HashMap<Int, Paint>()
    private val haloPaints = HashMap<Int, Paint>()
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun linePaint(key: Int, width: Float): Paint {
        val p = linePaints.getOrPut(key) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = pal.lineColor(key / 4, key % 4)
            }
        }
        p.strokeWidth = width
        p.strokeCap = if (width > 1.5f) Paint.Cap.ROUND else Paint.Cap.BUTT
        return p
    }

    private fun textPaint(cls: Int) = textPaints.getOrPut(cls) { pal.textPaint(cls) }

    private fun haloPaint(cls: Int) = haloPaints.getOrPut(cls) {
        pal.textPaint(cls).apply {
            style = Paint.Style.STROKE
            strokeWidth = if (cls >= Native.PLACE_CLASS && cls != Native.NUMBER_CLASS) 3f else 2.2f
            strokeJoin = Paint.Join.ROUND
            color = pal.halo
        }
    }

    override fun onDraw(c: Canvas) {
        val t0 = SystemClock.elapsedRealtimeNanos()
        turnStep()
        if (bearing != shownTurn) { shownTurn = bearing; listener?.onTurn(bearing) }
        c.drawColor(pal.background)
        c.save()
        c.scale(scale, scale)
        // from here on: the centre at the origin, north turned by the bearing
        c.translate(anchorX(), anchorY())
        c.rotate(-bearing)
        val ppu = World.ppu(zoom)
        val f = frame
        val r = f?.req
        if (f != null && r != null) {
            // the frame was rendered around its own centre and zoom: move and scale it to this view
            val k = 2.0.pow((zoom - r.zoom).toDouble()).toFloat()
            c.save()
            c.translate(((r.wx - cwx) * ppu).toFloat(), ((r.wy - cwy) * ppu).toFloat())
            c.scale(k, k)
            c.translate(-r.w / 2f, -r.h / 2f)
            drawFrame(c, f)
            c.restore()
        }
        drawMarkers(c, ppu)
        c.restore()
        listener?.onFrameDrawn((SystemClock.elapsedRealtimeNanos() - t0) / 1e6)
    }

    private fun drawFrame(c: Canvas, f: Frame) {
        for (i in 0 until f.nRuns) {
            val key = f.runs[i * 4].toInt()
            val p = linePaint(key, f.runs[i * 4 + 1])
            c.drawLines(f.pts, f.runs[i * 4 + 2].toInt(), f.runs[i * 4 + 3].toInt(), p)
        }
        for (i in f.texts.indices) {
            val x = f.tmeta[i * 6]
            val y = f.tmeta[i * 6 + 1]
            val angle = f.tmeta[i * 6 + 2]
            val cls = f.tmeta[i * 6 + 3].toInt()
            val s = f.texts[i]
            val p = textPaint(cls)
            val dy = -(p.ascent() + p.descent()) / 2       // centred on y
            // place names and house numbers stay level on the screen; street names go along
            // their road (the driver's angle is counter-clockwise), never upside down
            var rot = if (cls >= Native.PLACE_CLASS) bearing else -angle
            if (abs(norm(rot - bearing)) > 90f) rot += 180f
            c.save()
            c.translate(x, y)
            c.rotate(rot)
            c.drawText(s, 0f, dy, haloPaint(cls))
            c.drawText(s, 0f, dy, p)
            c.restore()
        }
    }

    // a point relative to the centre, before the turn
    private fun sx(lon: Double, ppu: Double) = ((World.x(lon) - cwx) * ppu).toFloat()
    private fun sy(lat: Double, ppu: Double) = ((World.y(lat) - cwy) * ppu).toFloat()

    private fun dot(c: Canvas, x: Float, y: Float, color: Int, r: Float = 5f, edge: Float = 1.5f,
                    edgeColor: Int = pal.halo) {
        marker.color = edgeColor
        c.drawCircle(x, y, r + edge, marker)
        marker.color = color
        c.drawCircle(x, y, r, marker)
    }

    private fun drawMarkers(c: Canvas, ppu: Double) {
        val s = state ?: return
        if (s.haveStart && !s.fromFix) dot(c, sx(s.lon0, ppu), sy(s.lat0, ppu), 0xFF1EA03C.toInt(), 6f)
        if (s.haveGoal) dot(c, sx(s.lon1, ppu), sy(s.lat1, ppu), 0xFFD22828.toInt(), 6f)
        if (s.haveFix) vehicle(c, sx(s.hereLon, ppu), sy(s.hereLat, ppu))
    }

    // The vehicle, where the core says it is (on the route, on its road, or at the fix): an
    // arrow in the direction of travel, in one colour. The direction is the one the map turns
    // to (setHeading), kept while standing; until one is known, a circle. The colour is the
    // blue of the round buttons that are on (R.color.primary, with its night value). Both
    // have a border (Palette.vehicleEdge: dark by day, white by night): without it the blue
    // arrow has no edge on the blue route it lies on.
    private val vehicleColor = context.getColor(R.color.primary)

    private val arrow = Path().apply {
        moveTo(0f, -ARROW)                      // the tip
        lineTo(ARROW * 0.72f, ARROW * 0.82f)
        lineTo(0f, ARROW * 0.42f)               // the notch at the back
        lineTo(-ARROW * 0.72f, ARROW * 0.82f)
        close()
    }

    // drawn along the arrow's outline before the arrow: the half outside it is the border
    private val arrowEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeWidth = 2 * ARROW_EDGE
    }

    private fun vehicle(c: Canvas, x: Float, y: Float) {
        if (!headingKnown) { dot(c, x, y, vehicleColor, ARROW * 0.6f, ARROW_EDGE, pal.vehicleEdge); return }
        c.save()
        c.translate(x, y)
        c.rotate(heading)                       // the canvas has north up here: degrees clockwise from it
        arrowEdge.color = pal.vehicleEdge
        c.drawPath(arrow, arrowEdge)
        marker.color = vehicleColor
        c.drawPath(arrow, marker)
        c.restore()
    }

    // ---------------------------------------------------------------- gestures
    /** taps only: panning and pinching are handled in onTouchEvent */
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            moveFocus(e.x, e.y, e.x, e.y, 1f)
            listener?.onUserMoved()
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            performClick()
            val (ox, oy) = offset(e.x, e.y, zoom)
            listener?.onMapTap(World.lon(cwx + ox), World.lat(cwy + oy))
            return true
        }
    })

    // Pan and pinch from the fingers themselves. Android's ScaleGestureDetector ends a pinch
    // when the fingers come closer than a minimum span (about 27 mm on many phones), so
    // zooming out stopped half-way. Here every move compares the fingers' focus (their
    // middle) and span (their mean distance from it) with the previous move: the map point
    // under the old focus goes to the new focus, scaled by the change of the span.
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var lastFx = 0f
    private var lastFy = 0f
    private var lastSpan = 0f
    private var downX = 0f
    private var downY = 0f
    private var moving = false

    private var fx = 0f
    private var fy = 0f
    private var span = 0f

    /** focus and span of the pointers, without the one at index 'skip' (it is lifting) */
    private fun measure(e: MotionEvent, skip: Int) {
        var sx = 0f
        var sy = 0f
        var n = 0
        for (i in 0 until e.pointerCount) if (i != skip) { sx += e.getX(i); sy += e.getY(i); n++ }
        if (n == 0) return
        fx = sx / n
        fy = sy / n
        var d = 0f
        if (n > 1) for (i in 0 until e.pointerCount) if (i != skip) d += hypot(e.getX(i) - fx, e.getY(i) - fy)
        span = if (n > 1) d / n else 0f
    }

    private fun baseline() {
        lastFx = fx
        lastFy = fy
        lastSpan = span
    }

    override fun performClick(): Boolean = super.performClick()

    @android.annotation.SuppressLint("ClickableViewAccessibility")   // taps call performClick
    override fun onTouchEvent(e: MotionEvent): Boolean {
        taps.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                measure(e, -1)
                baseline()
                downX = fx
                downY = fy
                moving = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                measure(e, -1)
                baseline()
                moving = true                  // two fingers: pan and zoom at once
            }
            MotionEvent.ACTION_POINTER_UP -> {
                measure(e, e.actionIndex)      // go on with the fingers that stay
                baseline()
            }
            MotionEvent.ACTION_MOVE -> {
                measure(e, -1)
                // one finger: a tap until it has moved further than the touch slop; the
                // baseline stays at the touch-down point, so no movement is lost
                if (!moving && hypot(fx - downX, fy - downY) < slop) return true
                moving = true
                val dz = if (span > 1f && lastSpan > 1f) (ln((span / lastSpan).toDouble()) / ln(2.0)).toFloat() else 0f
                moveFocus(lastFx, lastFy, fx, fy, dz)
                baseline()
                listener?.onUserMoved()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> moving = false
        }
        return true
    }

    /** the map point under (x0, y0) goes to (x1, y1), and the zoom changes by dz */
    private fun moveFocus(x0: Float, y0: Float, x1: Float, y1: Float, dz: Float) {
        val (ox0, oy0) = offset(x0, y0, zoom)
        val wx = cwx + ox0
        val wy = cwy + oy0
        zoom = (zoom + dz).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val (ox1, oy1) = offset(x1, y1, zoom)
        cwx = (wx - ox1).coerceIn(0.0, World.SIZE - 1)
        cwy = (wy - oy1).coerceIn(0.0, World.SIZE - 1)
        changed()
    }

    companion object {
        private const val ANCHOR_DOWN = 0.6f // the map's centre: this part of the height from the top
        private const val ARROW = 18f       // the vehicle's arrow from its middle to its tip, in dp
        private const val ARROW_EDGE = 3f   // the border around the arrow and the circle, in dp
        const val MIN_ZOOM = 5f
        const val MAX_ZOOM = 20f
    }
}
