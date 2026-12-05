package minimap.android

import minimap.android.traffic.TrafficEvent

/** Width of a label in pixels, as the app will draw it; called by the driver while it renders. */
interface TextMeasurer {
    fun textWidth(utf8: ByteArray, cls: Int): Int
}

/**
 * The native part: the minimap C driver and the app core (app/src/main/cpp). Every call must
 * come from the driver thread (Driver.kt): the driver has no locking.
 */
object Native {
    init {
        System.loadLibrary("minimap_app")
    }

    // The constants below are copies of values in the C headers. jni_bridge.c checks each of
    // them when it is compiled (KOTLIN_HAS): a new one gets a line there too.

    // results: mm_err (minimap.h) and the app's own errors (app_core.h)
    const val OK = 0
    const val E_NOFIX = -101        // the route starts at the GPS position, and there is no fix yet

    // driver style classes (minimap.h, minimap_route.h)
    const val CLASS_COUNT = 15
    const val ROUTE_CLASS = 15
    const val PLACE_CLASS = 16      // + 0 city, 1 town, 2 village
    const val NUMBER_CLASS = 19
    // style classes of drawn traffic (app_core.h)
    const val CLASS_CLOSED = 24
    const val CLASS_JAM = 25
    const val PASS_CASING = 0
    const val PASS_FILL = 1

    // mm_nav_progress.flags
    const val NAV_ON_ROUTE = 0x10
    const val NAV_OFF_ROUTE = 0x20
    const val NAV_ARRIVED = 0x40
    // in AppState.say: the characters before and after a text of the map (app_core.h)
    const val SAY_NAME = 2
    const val SAY_NAME_END = 3

    // app_fix() result bits
    const val FIX_REROUTED = 1
    const val FIX_ROUTED = 2
    const val FIX_ARRIVED = 8

    // mm_nav_manoeuvre.type (minimap_nav.h)
    const val MAN_NONE = 0
    const val MAN_ARRIVE = 1
    const val MAN_TURN_SLIGHT = 2
    const val MAN_TURN = 3
    const val MAN_TURN_SHARP = 4
    const val MAN_KEEP = 5
    const val MAN_EXIT = 6
    const val MAN_JOIN = 7
    const val MAN_ROUNDABOUT = 8
    const val MAN_ROUNDABOUT_EXIT = 9
    const val MAN_NAME = 10

    // mm_route.restricted
    const val ROUTE_THROUGH = 0x10

    /** between the parts of an answer that is one text (app_core.h): no text has it inside */
    const val PART_SEP = 0x1f
    val SEP = PART_SEP.toChar()

    /** the cache of cacheKb KiB; 0, or -1 if there is no memory for it (then nothing is cached,
     *  and no route can be searched) */
    @JvmStatic external fun nInit(cacheKb: Int): Int
    @JvmStatic external fun nCloseMaps()
    /** "ok", region, features or "error", reason, with SEP between them; the path as UTF-8 */
    @JvmStatic external fun nOpenMap(path: ByteArray): String
    /** opens, checks the CRC and closes again: the same answer */
    @JvmStatic external fun nCheckFile(path: ByteArray): String
    @JvmStatic external fun nDataCentre(out: DoubleArray): Boolean

    /** records a frame; counts: point floats, run floats, label floats, label bytes, overflow */
    @JvmStatic external fun nRender(
        lon: Double, lat: Double, zoom: Float, w: Int, h: Int, measurer: TextMeasurer?, counts: IntArray
    ): Int

    @JvmStatic external fun nCopyFrame(pts: FloatArray, runs: FloatArray, tmeta: FloatArray, tbytes: ByteArray)

    @JvmStatic external fun nSetEnds(
        haveStart: Boolean, lon0: Double, lat0: Double, fromFix: Boolean,
        haveGoal: Boolean, lon1: Double, lat1: Double
    )

    @JvmStatic external fun nRoute(): Int
    @JvmStatic external fun nRouteClear()
    @JvmStatic external fun nFix(lon: Double, lat: Double, speed: Float, course: Float, timeMs: Long): Int
    @JvmStatic external fun nFixClear()
    /** the state the UI shows, with its texts, into out (every field of AppState) */
    @JvmStatic external fun nState(out: AppState)
    @JvmStatic external fun nStats(): Array<String>
    @JvmStatic external fun nSetUseRestricted(on: Boolean)
    /** names on the maps that begin with the text, exactly as typed */
    @JvmStatic external fun nSuggest(prefix: ByteArray): Array<String>
    /** every place and street occurrence (or the position typed as "lat, lon"), nearest first:
     *  what, SEP, area each; out: lon, lat, metres */
    @JvmStatic external fun nMatches(query: ByteArray, refLon: Double, refLat: Double, out: DoubleArray): Array<String>
    /** the road nearest to a point (within 100 m), "" = none */
    @JvmStatic external fun nDescribe(lon: Double, lat: Double): String
    /** all traffic events at once; of each its closed, delayS, lengthM and line are read (by
     *  these names: jni_bridge.c). They are drawn and put on the roads for routing.
     *  Returns 1 if the route, not driven yet, was searched again because of them. */
    @JvmStatic external fun nTrafficSet(events: Array<TrafficEvent>): Int
    /** the new route offered for traffic ahead is not searched (AppState.offer) */
    @JvmStatic external fun nTrafficCancel()
    /** smaller roads around jams too, not only around closures (from the next route) */
    @JvmStatic external fun nSetJamAreas(on: Boolean)
    /** the grid cells along the route ahead (app_traffic_cells): x, y pairs into out; how many */
    @JvmStatic external fun nTrafficCells(cellLon: Double, cellLat: Double, aheadM: Float, marginM: Float,
                                          out: IntArray): Int
    @JvmStatic external fun nErrText(e: Int): String
    /** a constant of the driver: safe on any thread */
    @JvmStatic external fun nDriverVersion(): String

    val DRIVER_VERSION: String by lazy { nDriverVersion() }
}

/**
 * What the UI shows of the core's state. Native.nState fills it, every field by its name:
 * each has a line of that name in STATE_FIELDS of jni_bridge.c, and a new one needs both. A
 * name or type that differs ends the start of the app (the library is not loaded); a field
 * without a line there fails NativeTest. Nothing else writes these fields.
 */
class AppState {
    // route ends and the route
    var haveStart = false
    var lon0 = 0.0
    var lat0 = 0.0
    var haveGoal = false
    var lon1 = 0.0
    var lat1 = 0.0
    var fromFix = false             // the route starts at the GPS position
    var haveRoute = false
    var routeErr = 0
    var routeTried = false
    var lengthM = 0.0
    var timeS = 0.0
    var uturn = false
    var routeMs = 0.0
    var restricted = 0
    var routeGen = 0L               // grows with every route found
    var reroutes = 0
    var nMaps = 0

    // the GPS fix and its place on the road
    var haveFix = false
    var fixLon = 0.0
    var fixLat = 0.0
    var fixSpeed = 0.0
    var posOk = false               // the fix lies on a road
    var hereLon = 0.0               // where the vehicle is shown: on the route, else on its road,
    var hereLat = 0.0               // else the fix itself (with haveFix)
    var posName = ""                // the road of the last fix, "" = none
    var heading = 0.0               // direction of travel, for the map and the arrow; -1 = keep the last

    // on the route
    var haveProg = false
    var progFlags = 0
    var doneM = 0.0
    var leftM = 0.0
    var leftS = 0.0
    var distM = 0.0
    var nextType = 0
    var nextSide = 0
    var nextExit = 0
    var nextDist = 0.0
    var nextAngle = 0
    var instr = ""                  // the next manoeuvre in words, "" = none
    var dist = ""                   // "300 m"
    var road = ""                   // the road of the route the vehicle is on
    var say = ""                    // the last announcement (saySeq counts them)
    var sayCountry = ""             // the country of the map its road names come from ("DE"), "" = not known
    var saySeq = 0L

    // traffic ahead
    var offer = false               // a new route for traffic ahead is about to be searched
    var offerSecs = 0.0             //   in this many seconds
    var leftSTraffic = 0.0          // time left with the jams ahead now, -1 = not on a route
    var closedAheadM = 0.0          // a closed road ahead on the route, -1 = none
    var delayAheadS = 0.0           // what jams ahead add

    companion object {
        /** on the driver thread */
        fun read(): AppState = AppState().also { Native.nState(it) }
    }
}
