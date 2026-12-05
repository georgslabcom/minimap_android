package minimap.android.traffic

import minimap.android.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.Locale

/**
 * TomTom Traffic API, Orbis Maps v2, Incident Details: closures and jams in a box of up to
 * 10,000 km², one request per box.
 * https://docs.tomtom.com/traffic-api/documentation/tomtom-orbis-maps/v2/traffic-incidents/incident-details
 *
 * The answer is kept small: only the categories that change a drive, and only the fields
 * used here (Attributes header). Android's HttpURLConnection asks for gzip and unpacks it.
 * Flow tiles are not used: one request per map tile, far more requests for the same route.
 *
 * The answer comes from outside: it is read up to MAX_ANSWER bytes and within REQUEST_MS,
 * the request follows no redirect (the key is in its header), and of what the answer says
 * only positions on the map's world, delays and lengths of a sane size are taken.
 */
object TomTomIncidents : TrafficProvider {
    override val id = "tomtom"
    override val title = "TomTom"
    override val maxAreaKm2 = 10_000.0

    private const val ENDPOINT = "https://api.tomtom.com/maps/orbis/traffic/incidents/details"
    private const val CATEGORIES = "roadClosed,jam,accident,laneClosed,roadWorks,brokenDownVehicle"
    private const val ATTRIBUTES = "incidents(type,geometry(type,coordinates),properties(id,iconCategory," +
        "delayInSeconds,lengthInMeters,endTime,events(iconCategory)))"
    const val MAX_ANSWER = 4 shl 20              // bytes of an answer, unpacked: a longer one is refused
    private const val MAX_ERROR = 16 shl 10      // and of the text of an error
    private const val REQUEST_MS = 60_000L       // a request with its answer takes no longer
    const val MAX_EVENTS = 4096                  // events taken from one answer
    const val MAX_LINE_POINTS = 16384            // a line with more points is no road's (the native part holds this many in all)
    private const val MAX_DELAY_S = 24 * 3600
    private const val MAX_LENGTH_M = 1_000_000.0
    private const val MAX_LAT = 85.06            // APP_LAT_MAX of the native part

    override fun fetch(box: Box, key: String): List<TrafficEvent> {
        val bbox = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", box.lon0, box.lat0, box.lon1, box.lat1)
        val url = URL("$ENDPOINT?apiVersion=2&bbox=$bbox&iconCategories=$CATEGORIES&timeValidity=present")
        val c = url.openConnection() as HttpURLConnection
        val until = System.nanoTime() + REQUEST_MS * 1_000_000
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.instanceFollowRedirects = false       // the key goes to this host and no other
            c.setRequestProperty("TomTom-Api-Key", key)
            c.setRequestProperty("Attributes", ATTRIBUTES)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code == 200) {
                val body = c.inputStream.use { readLimited(it, MAX_ANSWER, until) }
                    ?: throw TrafficError(TrafficError.Kind.DATA, R.string.traffic_err_answer)
                return parse(body.toString(Charsets.UTF_8))
            }
            // what the service says about the error, never with the key in it
            val said = c.errorStream?.use { readLimited(it, MAX_ERROR, until) }?.toString(Charsets.UTF_8)?.let(::errorText) ?: ""
            val why = if (key.isEmpty()) said else said.replace(key, "…")
            throw when (code) {
                401, 403 -> TrafficError(TrafficError.Kind.KEY, R.string.traffic_err_key, why)
                429 -> TrafficError(TrafficError.Kind.LIMIT, R.string.traffic_err_limit, why)
                400 -> TrafficError(TrafficError.Kind.DATA, R.string.traffic_err_request, why)
                else -> TrafficError(TrafficError.Kind.NET, R.string.traffic_err_http, "$code$why")
            }
        } catch (e: IOException) {
            throw TrafficError(TrafficError.Kind.NET, R.string.traffic_err_unreachable, e.javaClass.simpleName)
        } finally {
            c.disconnect()
        }
    }

    /** All of the stream, if that is at most max bytes and read before the time 'untilNs'
     *  (System.nanoTime); else null. The time between two reads is the connection's. */
    fun readLimited(input: InputStream, max: Int, untilNs: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        while (true) {
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > max || System.nanoTime() - untilNs > 0) return null
            out.write(buf, 0, n)
        }
    }

    private fun errorText(body: String): String = try {
        val m = JSONObject(body).optJSONObject("detailedError")?.optString("message") ?: ""
        if (m.isEmpty()) "" else ": $m"
    } catch (e: Exception) { "" }

    /** The events of an answer: lines that are closed, or slow by a known delay. */
    fun parse(json: String): List<TrafficEvent> {
        val all = try { JSONObject(json).optJSONArray("incidents") } catch (e: Exception) { null }
            ?: throw TrafficError(TrafficError.Kind.DATA, R.string.traffic_err_answer)
        val out = ArrayList<TrafficEvent>()
        for (i in 0 until all.length()) {
            if (out.size >= MAX_EVENTS) break
            val f = all.optJSONObject(i) ?: continue
            val g = f.optJSONObject("geometry") ?: continue
            if (g.optString("type") != "LineString") continue      // a point alone: no road to mark
            val cs = g.optJSONArray("coordinates") ?: continue
            if (cs.length() < 2 || cs.length() > MAX_LINE_POINTS) continue
            val line = DoubleArray(cs.length() * 2)
            var ok = true
            for (k in 0 until cs.length()) {
                val pt = cs.optJSONArray(k)
                if (pt == null || pt.length() < 2) { ok = false; break }
                val lon = pt.optDouble(0)
                val lat = pt.optDouble(1)
                // a position on the map's world (false for "not a number" too)
                if (!(lon >= -180.0 && lon <= 180.0 && lat >= -MAX_LAT && lat <= MAX_LAT)) { ok = false; break }
                line[2 * k] = lon
                line[2 * k + 1] = lat
            }
            if (!ok) continue
            val p = f.optJSONObject("properties") ?: JSONObject()
            val events = p.optJSONArray("events") ?: JSONArray()
            var closed = text(p, "iconCategory") == "roadClosed"
            for (k in 0 until events.length())
                if (text(events.optJSONObject(k), "iconCategory") == "roadClosed") closed = true
            val delay = (if (p.isNull("delayInSeconds")) 0 else p.optInt("delayInSeconds", 0)).coerceIn(0, MAX_DELAY_S)
            if (!closed && delay <= 0) continue                     // roadworks without delay and the like
            val until = text(p, "endTime").let {
                if (it.isEmpty()) 0L else try { Instant.parse(it).toEpochMilli() } catch (e: Exception) { 0L }
            }
            out.add(TrafficEvent(
                id = text(p, "id").ifEmpty { "tomtom-${line[0]},${line[1]},${line[line.size - 2]},${line[line.size - 1]}" },
                closed = closed, delayS = delay,
                // a length that is none (not a number, negative, longer than any road) is "not known"
                lengthM = (if (p.isNull("lengthInMeters")) 0.0 else p.optDouble("lengthInMeters", 0.0))
                    .let { if (it > 0.0 && it <= MAX_LENGTH_M) it.toFloat() else 0f },
                line = line, untilMs = until))
        }
        return out
    }

    /** a string field, "" when missing or null */
    private fun text(o: JSONObject?, name: String) = if (o == null || o.isNull(name)) "" else o.optString(name)
}
