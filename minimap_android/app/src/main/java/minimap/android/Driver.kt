package minimap.android

import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** One view to render: centre, zoom and size in logical pixels (dp). */
data class RenderRequest(
    val lon: Double, val lat: Double, val zoom: Float, val w: Int, val h: Int, val wx: Double, val wy: Double,
    val bearing: Float = 0f         // the map's turn when the frame was asked for (MapView)
)

/** A recorded frame: lines in runs of one style, and labels. Filled on the driver thread. */
class Frame {
    var pts = FloatArray(0)
    var runs = FloatArray(0)
    var tmeta = FloatArray(0)
    var tbytes = ByteArray(0)
    var nPts = 0
    var nRuns = 0
    var texts: Array<String> = emptyArray()
    var req: RenderRequest? = null
    var err = 0
    var overflow = false
    var fetchMs = 0.0               // JNI copy and label decoding, after the driver's part
    var stats: Array<String> = emptyArray()
    var state: AppState? = null
    private val counts = IntArray(5)

    fun render(r: RenderRequest, m: TextMeasurer) {
        req = r
        err = Native.nRender(r.lon, r.lat, r.zoom, r.w, r.h, m, counts)
        val t0 = SystemClock.elapsedRealtimeNanos()
        if (pts.size < counts[0]) pts = FloatArray(counts[0] + counts[0] / 2)
        if (runs.size < counts[1]) runs = FloatArray(counts[1] + 64)
        if (tmeta.size < counts[2]) tmeta = FloatArray(counts[2] + 64)
        if (tbytes.size < counts[3]) tbytes = ByteArray(counts[3] + 1024)
        Native.nCopyFrame(pts, runs, tmeta, tbytes)
        nPts = counts[0]
        nRuns = counts[1] / 4
        overflow = counts[4] != 0
        texts = Array(counts[2] / 6) { i ->
            val start = tmeta[i * 6 + 4].toInt()
            val len = tmeta[i * 6 + 5].toInt()
            String(tbytes, start, len, Charsets.UTF_8)
        }
        fetchMs = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        stats = Native.nStats()
        state = AppState.read()
    }
}

/**
 * The driver thread: every call into the native part runs here, one after the other, like
 * the one task that runs the driver on a device. GPS fixes and taps are handed over to it.
 */
object Driver {
    private val thread = HandlerThread("minimap-driver").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())

    /** Called on the main thread when work on this thread failed on the Kotlin side (no
     *  memory for a frame, a mistake in the code), unless the work has its own 'failed'. The
     *  thread goes on with its next work: one failure must not end the app, which would
     *  fail the same way at its next start. (A crash of the native part cannot be caught:
     *  for that the start has its marker, Settings.starting.) */
    @Volatile var onFailure: ((Throwable) -> Unit)? = null

    private fun report(t: Throwable, tell: ((Throwable) -> Unit)? = null) {
        main.post { (tell ?: onFailure)?.invoke(t) }
    }

    /** runs work on the driver thread, then done with its result on the main thread; if the
     *  work fails, failed (or onFailure) instead */
    fun <T> call(work: () -> T, failed: ((Throwable) -> Unit)? = null, done: (T) -> Unit) {
        handler.post {
            val r = try { work() } catch (t: Throwable) { report(t, failed); return@post }
            main.post { done(r) }
        }
    }

    fun post(work: () -> Unit) {
        handler.post { try { work() } catch (t: Throwable) { report(t) } }
    }

    // ---------------------------------------------------------------- frames
    // Three frames: one shown, one being filled, one in between. The UI gives a frame back
    // when it shows the next one. The thread never waits for one: if all are out (a screen
    // that keeps its frame while another one is built), it takes a new one, and a frame
    // given back to a full pool is dropped.
    private val pool = ArrayBlockingQueue<Frame>(3).apply { repeat(3) { add(Frame()) } }
    private val pending = AtomicReference<RenderRequest?>(null)
    private val scheduled = AtomicBoolean(false)

    /** called on the main thread with each new frame; must give the old one back */
    var onFrame: ((Frame) -> Unit)? = null

    fun release(f: Frame) {
        pool.offer(f)
    }

    /** the newest request wins: requests that arrive while a frame is rendered are merged */
    fun requestRender(r: RenderRequest) {
        pending.set(r)
        if (!scheduled.getAndSet(true)) handler.post {
            scheduled.set(false)
            val req = pending.getAndSet(null) ?: return@post
            val f = pool.poll() ?: Frame()
            try { f.render(req, measurer) } catch (t: Throwable) { release(f); report(t); return@post }
            main.post {
                val cb = onFrame
                if (cb != null) cb(f) else release(f)
            }
        }
    }

    /** text widths for the driver's label placement, with the paints MapView draws with
     *  (their sizes are the same by day and night) */
    private val measurer = object : TextMeasurer {
        private val paints = HashMap<Int, Paint>()
        private val pal = Palette(false)
        override fun textWidth(utf8: ByteArray, cls: Int): Int {
            val p = paints.getOrPut(cls) { pal.textPaint(cls) }
            return p.measureText(String(utf8, Charsets.UTF_8)).toInt() + 1
        }
    }
}
