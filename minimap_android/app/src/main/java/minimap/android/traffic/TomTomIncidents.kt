package minimap.android.traffic

import minimap.android.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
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
 */
object TomTomIncidents : TrafficProvider {
    override val id = "tomtom"
    override val title = "TomTom"
    override val maxAreaKm2 = 10_000.0

    private const val ENDPOINT = "https://api.tomtom.com/maps/orbis/traffic/incidents/details"
    private const val CATEGORIES = "roadClosed,jam,accident,laneClosed,roadWorks,brokenDownVehicle"
    private const val ATTRIBUTES = "incidents(type,geometry(type,coordinates),properties(id,iconCategory," +
        "delayInSeconds,lengthInMeters,endTime,events(iconCategory)))"

    override fun fetch(box: Box, key: String): List<TrafficEvent> {
        val bbox = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", box.lon0, box.lat0, box.lon1, box.lat1)
        val url = URL("$ENDPOINT?apiVersion=2&bbox=$bbox&iconCategories=$CATEGORIES&timeValidity=present")
        val c = url.openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000
            c.readTimeout = 20_000
            c.setRequestProperty("TomTom-Api-Key", key)
            c.setRequestProperty("Attributes", ATTRIBUTES)
            c.setRequestProperty("Accept", "application/json")
            val code = c.responseCode
            if (code == 200) return parse(c.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8))
            val why = c.errorStream?.use { it.readBytes() }?.toString(Charsets.UTF_8)?.let(::errorText) ?: ""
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
            val f = all.optJSONObject(i) ?: continue
            val g = f.optJSONObject("geometry") ?: continue
            if (g.optString("type") != "LineString") continue      // a point alone: no road to mark
            val cs = g.optJSONArray("coordinates") ?: continue
            val line = DoubleArray(cs.length() * 2)
            var ok = cs.length() >= 2
            for (k in 0 until cs.length()) {
                val pt = cs.optJSONArray(k)
                if (pt == null || pt.length() < 2) { ok = false; break }
                line[2 * k] = pt.optDouble(0)
                line[2 * k + 1] = pt.optDouble(1)
                if (line[2 * k].isNaN() || line[2 * k + 1].isNaN()) { ok = false; break }
            }
            if (!ok) continue
            val p = f.optJSONObject("properties") ?: JSONObject()
            val events = p.optJSONArray("events") ?: JSONArray()
            var closed = text(p, "iconCategory") == "roadClosed"
            for (k in 0 until events.length())
                if (text(events.optJSONObject(k), "iconCategory") == "roadClosed") closed = true
            val delay = if (p.isNull("delayInSeconds")) 0 else p.optInt("delayInSeconds", 0)
            if (!closed && delay <= 0) continue                     // roadworks without delay and the like
            val until = text(p, "endTime").let {
                if (it.isEmpty()) 0L else try { Instant.parse(it).toEpochMilli() } catch (e: Exception) { 0L }
            }
            out.add(TrafficEvent(
                id = text(p, "id").ifEmpty { "tomtom-${line[0]},${line[1]},${line[line.size - 2]},${line[line.size - 1]}" },
                closed = closed, delayS = delay,
                lengthM = if (p.isNull("lengthInMeters")) 0f else p.optDouble("lengthInMeters", 0.0).toFloat(),
                line = line, untilMs = until))
        }
        return out
    }

    /** a string field, "" when missing or null */
    private fun text(o: JSONObject?, name: String) = if (o == null || o.isNull(name)) "" else o.optString(name)
}
