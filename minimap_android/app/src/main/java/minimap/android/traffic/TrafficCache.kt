package minimap.android.traffic

/**
 * The grid in which traffic is asked for: cells of cellLon x cellLat degrees, numbered as
 * app_traffic_cells() numbers them (x from 180 W, y from 90 S).
 */
class Grid(val cellLon: Double, val cellLat: Double) {
    /** the box of the cells x0..x1, y0..y1 */
    fun box(r: IntArray) = Box(r[0] * cellLon - 180, r[1] * cellLat - 90, (r[2] + 1) * cellLon - 180,
        (r[3] + 1) * cellLat - 90)
}

/**
 * What has been asked for, when, and what came back. Requests are planned per grid cell:
 * only cells along the route ahead that have no fresh answer are asked for, as few boxes
 * as cover them, so a new route over the same roads, or the same drive again, costs nothing.
 * Without Android, so that it is tested on the PC (app/src/test). Used on one thread.
 */
class TrafficCache(private val grid: Grid) {
    private val fetched = HashMap<Long, Long>()          // cell -> time of its answer, ms
    private class Held(val event: TrafficEvent, val box: Box, val seenMs: Long)
    private val held = LinkedHashMap<String, Held>()

    private fun key(x: Int, y: Int) = (x.toLong() shl 32) or (y.toLong() and 0xFFFFFFFFL)

    val size get() = held.size
    fun events(): List<TrafficEvent> = held.values.map { it.event }

    /**
     * The boxes to ask for now, as cell ranges x0, y0, x1, y1: the cells (x, y pairs, n of
     * them, in the order the route reaches them) that were never answered or not since
     * staleBefore, grouped in that order into boxes of at most maxAreaKm2. At most maxBoxes;
     * the rest (further along the route) waits for the next round.
     */
    fun plan(cells: IntArray, n: Int, staleBefore: Long, maxAreaKm2: Double, maxBoxes: Int): List<IntArray> {
        val out = ArrayList<IntArray>()
        var cur: IntArray? = null
        for (i in 0 until n) {
            val x = cells[2 * i]; val y = cells[2 * i + 1]
            val t = fetched[key(x, y)]
            if (t != null && t >= staleBefore) continue
            if (out.any { inside(it, x, y) }) continue
            val c = cur
            if (c == null) { cur = intArrayOf(x, y, x, y); continue }
            if (inside(c, x, y)) continue
            val u = intArrayOf(minOf(c[0], x), minOf(c[1], y), maxOf(c[2], x), maxOf(c[3], y))
            if (grid.box(u).areaKm2() <= maxAreaKm2) { cur = u; continue }
            out.add(c)
            if (out.size >= maxBoxes) return out
            cur = intArrayOf(x, y, x, y)
        }
        cur?.let { if (out.size < maxBoxes) out.add(it) }
        return out
    }

    private fun inside(r: IntArray, x: Int, y: Int) = x in r[0]..r[2] && y in r[1]..r[3]

    /** The answer for the cells r (from plan): it replaces every event the box touches,
     *  because the service would have sent those again if they were still there. */
    fun store(r: IntArray, events: List<TrafficEvent>, nowMs: Long) {
        for (x in r[0]..r[2]) for (y in r[1]..r[3]) fetched[key(x, y)] = nowMs
        val b = grid.box(r)
        held.values.removeAll { it.box.intersects(b) }
        for (e in events) held[e.id] = Held(e, e.box(), nowMs)
    }

    /** Drops events that have ended or were not confirmed for keepMs, and old cell times.
     *  Returns whether events were dropped. */
    fun expire(nowMs: Long, keepMs: Long): Boolean {
        fetched.values.removeAll { it < nowMs - keepMs }
        return held.values.removeAll { it.seenMs < nowMs - keepMs || (it.event.untilMs in 1 until nowMs) }
    }

    fun clear(): Boolean {
        fetched.clear()
        if (held.isEmpty()) return false
        held.clear()
        return true
    }
}
