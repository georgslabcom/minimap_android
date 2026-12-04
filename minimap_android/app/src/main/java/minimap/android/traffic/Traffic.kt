package minimap.android.traffic

import kotlin.math.PI
import kotlin.math.cos

/*
 * Traffic from online services, provider-neutral. Each service is one file that implements
 * TrafficProvider and has one line in TrafficProviders.all: to remove a service, delete its
 * file and that line. Nothing else in the app knows a provider.
 */

/** One closure or jam, as a service reports it. The native part reads closed, delayS, lengthM
 *  and line by these names (nTrafficSet in jni_bridge.c): a new name here needs the same one
 *  there, else the app does not start. The rest is for the cache. */
class TrafficEvent(
    val id: String,              // the provider's id, unique within one provider
    val closed: Boolean,         // the road is closed; else it is slow
    val delayS: Int,             // seconds lost against free flow; 0 = not known
    val lengthM: Float,          // length of the affected road, 0 = not known
    val line: DoubleArray,       // lon, lat pairs, in the direction of travel it affects
    val untilMs: Long            // expected end, UNIX ms; 0 = not known
) {
    fun box(): Box {
        var lon0 = 180.0; var lat0 = 90.0; var lon1 = -180.0; var lat1 = -90.0
        for (i in 0 until line.size / 2) {
            val lon = line[2 * i]; val lat = line[2 * i + 1]
            if (lon < lon0) lon0 = lon
            if (lon > lon1) lon1 = lon
            if (lat < lat0) lat0 = lat
            if (lat > lat1) lat1 = lat
        }
        return Box(lon0, lat0, lon1, lat1)
    }
}

/** A box in degrees (WGS84). */
data class Box(val lon0: Double, val lat0: Double, val lon1: Double, val lat1: Double) {
    fun areaKm2(): Double =
        (lon1 - lon0) * 111.32 * cos((lat0 + lat1) / 2 * PI / 180) * (lat1 - lat0) * 110.574

    fun intersects(o: Box) = lon0 <= o.lon1 && o.lon0 <= lon1 && lat0 <= o.lat1 && o.lat0 <= lat1
}

/** A traffic service. fetch() makes exactly one request: every call may cost money. */
interface TrafficProvider {
    val id: String               // key of its settings ("tomtom")
    val title: String            // for the user ("TomTom")
    val maxAreaKm2: Double       // the largest box one request may cover

    /** The events in the box, on the traffic thread (blocking). Throws TrafficError. */
    fun fetch(box: Box, key: String): List<TrafficEvent>
}

/** text: the notice for the user (R.string.traffic_err_*), with the name of the service as
 *  {1} and detail as {2} */
class TrafficError(val kind: Kind, val text: Int, val detail: String = "") : Exception("$kind $detail") {
    enum class Kind {
        KEY,                     // the key was refused: no more requests with it
        LIMIT,                   // too many requests: pause
        NET,                     // no connection or a server error: try again later
        DATA                     // the request or the answer was not understood
    }
}

object TrafficProviders {
    /** every service the app has; to remove one, delete its file and its entry here */
    val all: List<TrafficProvider> = listOf(TomTomIncidents)

    fun byId(id: String?): TrafficProvider? = all.firstOrNull { it.id == id } ?: all.firstOrNull()
}
