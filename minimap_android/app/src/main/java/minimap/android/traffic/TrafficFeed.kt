package minimap.android.traffic

import android.content.Context
import android.content.res.Resources
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import minimap.android.AppState
import minimap.android.Driver
import minimap.android.Native
import minimap.android.R
import minimap.android.Settings
import java.time.LocalDate
import java.util.Locale

/**
 * Asks the chosen traffic service for closures and jams along the route ahead and hands
 * them to the native part, which draws them, puts them on the roads for the route search,
 * and offers a new route for those ahead (app_core.h). Requests may cost money, so:
 *  - only while the app is shown or the service of a route runs (NavService), Traffic is on,
 *    a key is set and there is a route
 *  - only for the grid cells along the next AHEAD_M of the route (TrafficCache), each answer
 *    kept for the update interval; a new route over the same roads asks again for nothing
 *  - answers are refreshed only while driving or when the route is new: a route on the
 *    screen of a parked phone is asked for once
 *  - at most MAX_CALLS_PER_ROUND requests per minute and MAX_CALLS_PER_DAY a day; a pause
 *    after "too many requests" or a network error, none at all with a refused key
 * Network calls run on their own thread, never on the driver thread or the UI thread.
 */
object TrafficFeed {
    private val grid = Grid(0.15, 0.1)            // cells of about 10 x 11 km at 53 degrees north
    private const val AHEAD_M = 100_000f          // traffic for this much of the route ahead
    private const val MARGIN_M = 2_000f           // and this far on each side of it
    private const val MAX_CELLS = 512
    private const val TICK_MS = 60_000L
    private const val MAX_CALLS_PER_ROUND = 2
    const val MAX_CALLS_PER_DAY = 100
    private const val KEEP_MS = 30 * 60_000L      // events not confirmed for this long are dropped: longer
                                                  // than every interval, so that a refresh comes first
    private const val PAUSE_MS = 30 * 60_000L     // after "too many requests"
    private const val RETRY_MS = 5 * 60_000L      // after a network error
    private const val MOVING_MS = 2f              // GPS speed from which the vehicle drives, m/s
    val INTERVALS_MIN = intArrayOf(10, 20)
    const val INTERVAL_DEFAULT = 10

    interface Listener {
        /** routeChanged: the route was searched again because of the new traffic */
        fun onTrafficChanged(routeChanged: Boolean)
        fun onTrafficNotice(text: String)
    }

    /** called on the main thread */
    @Volatile var listener: Listener? = null

    private val thread = HandlerThread("minimap-traffic").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val cache = TrafficCache(grid)

    // settings (configure), read on the traffic thread
    @Volatile private var enabled = true
    @Volatile private var provider: TrafficProvider? = null
    @Volatile private var key = ""
    @Volatile private var intervalMs = INTERVAL_DEFAULT * 60_000L
    @Volatile private var settings: Settings? = null
    @Volatile private var texts: Resources? = null    // of the application: strings.xml for the notices

    // traffic thread only
    private var running = false
    private var starts = 0
    private var lastGen = -1L
    private var pausedUntil = 0L
    private var refusedKey: String? = null
    private var lastNotice = ""

    // for the statistics line
    @Volatile private var nEvents = 0
    @Volatile private var lastAnswerMs = 0L
    @Volatile private var lastError = ""

    /** Reads the settings: at the start of the app and when they were changed. */
    fun configure(s: Settings, ctx: Context) {
        settings = s
        texts = ctx.applicationContext.resources
        enabled = s.trafficOn
        val pr = TrafficProviders.byId(s.trafficProvider)
        provider = pr
        key = if (pr == null) "" else s.trafficKey(pr.id)
        intervalMs = s.trafficMinutes * 60_000L
        handler.post { lastNotice = ""; if (key != refusedKey) refusedKey = null }
    }

    /** while an activity is started, and while the service of a route runs (counted: one may
     *  start before the other stops) */
    fun start() = handler.post {
        starts++
        running = true
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    fun stop() = handler.post {
        starts--
        if (starts <= 0) { starts = 0; running = false; handler.removeCallbacks(tick) }
    }

    /** the route changed or the settings did: a round soon (the cells decide whether it asks) */
    fun poke() = handler.post { if (running) { handler.removeCallbacks(tick); handler.postDelayed(tick, 1_500) } }

    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            handler.postDelayed(this, TICK_MS)
            val cells = IntArray(2 * MAX_CELLS)
            Driver.post {
                val s = AppState.read()
                val n = Native.nTrafficCells(grid.cellLon, grid.cellLat, AHEAD_M, MARGIN_M, cells)
                val moving = s.haveProg && s.fixSpeed >= MOVING_MS
                handler.post { round(cells, n, s.routeGen, moving) }
            }
        }
    }

    /** A mistake in the traffic code must not end the app, nor an answer that needs more
     *  memory or a deeper stack than there is: it pauses traffic and says so. */
    private fun round(cells: IntArray, n: Int, gen: Long, moving: Boolean) {
        try {
            roundUnsafe(cells, n, gen, moving)
        } catch (e: Throwable) {
            pausedUntil = System.currentTimeMillis() + RETRY_MS
            // its kind only: a message could hold what was sent, the key among it
            failed(R.string.traffic_internal_error, e.javaClass.simpleName)
        }
    }

    private fun roundUnsafe(cells: IntArray, n: Int, gen: Long, moving: Boolean) {
        val now = System.currentTimeMillis()
        var changed = cache.expire(now, KEEP_MS)
        val p = provider
        if (!enabled || p == null) {
            if (cache.clear() || changed) push()
            return
        }
        if (key.isEmpty() && n > 0) notice(text(R.string.traffic_need_key, p.title))
        val routeNew = gen != lastGen
        lastGen = gen
        // the native part puts only events near the route on the roads: a new route takes them again
        if (routeNew && cache.size > 0) changed = true
        if (key.isNotEmpty() && key != refusedKey && n > 0 && now >= pausedUntil) {
            // stale cells are asked for again only while driving or for a new route
            val staleBefore = if (moving || routeNew) now - intervalMs else Long.MIN_VALUE
            for (r in cache.plan(cells, n, staleBefore, p.maxAreaKm2 * 0.95, MAX_CALLS_PER_ROUND)) {
                if (!takeCall()) {
                    notice(text(R.string.traffic_daily_limit, MAX_CALLS_PER_DAY))
                    break
                }
                try {
                    cache.store(r, p.fetch(grid.box(r), key), now)
                    changed = true
                    lastAnswerMs = now
                    lastError = ""
                    lastNotice = ""
                } catch (e: TrafficError) {
                    when (e.kind) {
                        TrafficError.Kind.KEY -> refusedKey = key
                        TrafficError.Kind.LIMIT -> pausedUntil = now + PAUSE_MS
                        TrafficError.Kind.NET, TrafficError.Kind.DATA -> pausedUntil = now + RETRY_MS
                    }
                    failed(e.text, p.title, e.detail)
                    break
                }
            }
        }
        if (changed) push()
    }

    /** counts one request against the daily limit; false = the limit is reached */
    private fun takeCall(): Boolean {
        val s = settings ?: return false
        val today = LocalDate.now().toString()
        val calls = s.trafficCalls(today)
        if (calls >= MAX_CALLS_PER_DAY) return false
        s.setTrafficCalls(today, calls + 1)
        return true
    }

    fun callsToday(): Int = settings?.trafficCalls(LocalDate.now().toString()) ?: 0

    /** a text of strings.xml with its places filled */
    private fun text(id: Int, vararg args: Any): String {
        val r = texts ?: return ""
        return String.format(Locale.US, r.getString(id), *args)
    }

    /** something went wrong: told to the user once, and kept for the statistics line */
    private fun failed(id: Int, vararg args: Any) {
        lastError = text(id, *args)
        notice(lastError)
    }

    private fun notice(text: String) {
        if (text.isEmpty() || text == lastNotice) return
        lastNotice = text
        main.post { listener?.onTrafficNotice(text) }
    }

    /** all events to the native part, then a new frame */
    private fun push() {
        val ev = cache.events().toTypedArray()
        nEvents = ev.size
        Driver.post {
            val again = Native.nTrafficSet(ev) == 1
            main.post { listener?.onTrafficChanged(again) }
        }
    }

    /** one line for the statistics */
    fun status(): String {
        val p = provider ?: return "traffic service: none built in"
        if (!enabled) return "${p.title}: off"
        val age = if (lastAnswerMs == 0L) "no answer yet" else
            String.format(Locale.US, "%d min ago", (System.currentTimeMillis() - lastAnswerMs) / 60_000)
        return String.format(Locale.US, "%s: %d events, %s, %d of %d requests today%s%s",
            p.title, nEvents, age, callsToday(), MAX_CALLS_PER_DAY,
            if (key.isEmpty()) " | NO KEY" else "", if (lastError.isNotEmpty()) " | $lastError" else "")
    }
}
