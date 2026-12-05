package minimap.android

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import minimap.android.traffic.TrafficFeed
import kotlin.reflect.KProperty

/**
 * What the app remembers between runs (SharedPreferences "minimap"). Every key is named here
 * and nowhere else. A setting is stored when it is set; the view and the route's ends, which
 * change all the time, are stored when the app leaves the foreground (saveView, saveEnds).
 *
 * The keys of the traffic services have preferences of their own ("minimap_keys"), which a
 * copy of the app's data to another device leaves out (res/xml/data_extraction_rules.xml).
 */
class Settings(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("minimap", Context.MODE_PRIVATE)
    private val keys: SharedPreferences = ctx.getSharedPreferences("minimap_keys", Context.MODE_PRIVATE)

    private inner class Flag(val key: String, val default: Boolean) {
        operator fun getValue(t: Any?, pr: KProperty<*>): Boolean = p.getBoolean(key, default)
        operator fun setValue(t: Any?, pr: KProperty<*>, v: Boolean) = p.edit().putBoolean(key, v).apply()
    }

    var voice by Flag("voice", true)
    var stats by Flag("stats", false)
    var headingUp by Flag("headingUp", false)
    /** roads without through traffic are used like any other */
    var useRestricted by Flag("useRestricted", false)
    /** detours round jams may use smaller roads */
    var jamAreas by Flag("jamAreas", false)
    /** the permission for notifications was asked for (once: with the first route, Navigation) */
    var notifyAsked by Flag("notifyAsked", false)
    /** night mode as the system has it; off: always day */
    var nightFollowsSystem by Flag("nightFollowSystem", true)

    /** the language the map's texts (roads' names and numbers) are spoken in: a tag of
     *  MAP_LANGUAGES for all maps, or MAP_LANGUAGE_AUTO: for each map that of its country */
    var mapLanguage: String
        get() = p.getString("mapLanguage", null).let { t ->
            if (MAP_LANGUAGES.any { it.tag == t }) t!! else MAP_LANGUAGE_AUTO
        }
        set(v) = p.edit().putString("mapLanguage", v).apply()

    /** how much louder the voice is than the engine delivers it, in decibels: one of VOICE_BOOST_DB */
    var voiceBoostDb: Int
        get() = p.getInt("voiceBoostDb", 0).let { if (it in VOICE_BOOST_DB) it else 0 }
        set(v) = p.edit().putInt("voiceBoostDb", v).apply()

    /** the tile cache in KiB, one of CACHE_KB */
    var cacheKb: Int
        get() = p.getInt("cacheKb", CACHE_DEFAULT).let { if (it in CACHE_KB) it else CACHE_DEFAULT }
        set(v) = p.edit().putInt("cacheKb", v).apply()

    // ---------------------------------------------------------------- the start
    /** Set before the maps are opened, cleared when the first frame after that is shown.
     *  Still set at the next start: that start did not get so far (a map that the native
     *  part cannot take), and the maps are held back instead of opened again (MainActivity).
     *  Written at once, not later: the process may end with the next call. */
    var starting: Boolean
        get() = p.getBoolean("starting", false)
        @SuppressLint("ApplySharedPref")
        set(v) { p.edit().putBoolean("starting", v).commit() }

    // ---------------------------------------------------------------- the last view
    val hasView get() = p.contains("lon")
    val viewLon get() = p.getFloat("lon", 10f).toDouble()
    val viewLat get() = p.getFloat("lat", 53.55f).toDouble()
    val viewZoom get() = p.getFloat("zoom", 13f)

    fun saveView(lon: Double, lat: Double, zoom: Float) =
        p.edit().putFloat("lon", lon.toFloat()).putFloat("lat", lat.toFloat()).putFloat("zoom", zoom).apply()

    // ---------------------------------------------------------------- start and goal
    val from get() = p.getString("from", "") ?: ""
    val to get() = p.getString("to", "") ?: ""
    /** the point of a field (lon, lat), null = its text was typed and not searched yet */
    val fromPick get() = pick("fromPick")
    val toPick get() = pick("toPick")

    private fun pick(key: String): DoubleArray? =
        p.getString(key, "")?.split(',')?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 2 }?.toDoubleArray()

    fun saveEnds(from: String, fromPick: DoubleArray?, to: String, toPick: DoubleArray?) =
        p.edit().putString("from", from).putString("to", to)
            .putString("fromPick", fromPick?.joinToString(",") ?: "")
            .putString("toPick", toPick?.joinToString(",") ?: "").apply()

    /** the favorites as Favorites writes and reads them */
    var favorites: String
        get() = p.getString("favorites", "") ?: ""
        set(v) = p.edit().putString("favorites", v).apply()

    // ---------------------------------------------------------------- traffic
    var trafficOn by Flag("traffic", true)
    /** the id of the chosen service, null = none chosen yet */
    var trafficProvider: String?
        get() = p.getString("trafficProvider", null)
        set(v) = p.edit().putString("trafficProvider", v).apply()
    /** minutes between two updates while driving: one of TrafficFeed.INTERVALS_MIN (a stored
     *  one that is no longer offered: the longest) */
    var trafficMinutes: Int
        get() = p.getInt("trafficMin", TrafficFeed.INTERVAL_DEFAULT)
            .let { if (it in TrafficFeed.INTERVALS_MIN) it else TrafficFeed.INTERVALS_MIN.last() }
        set(v) = p.edit().putInt("trafficMin", v).apply()

    /** the API key of a service, "" = none. (A key stored by an earlier version, with the
     *  other settings, moves to the keys' own preferences when it is first asked for.) */
    fun trafficKey(provider: String): String {
        val name = "trafficKey_$provider"
        p.getString(name, null)?.let { old ->
            if (!keys.contains(name)) keys.edit().putString(name, cleanKey(old)).apply()
            p.edit().remove(name).apply()
        }
        return keys.getString(name, "") ?: ""
    }

    fun setTrafficKey(provider: String, key: String) =
        keys.edit().putString("trafficKey_$provider", cleanKey(key)).apply()

    /** a key as it is stored and sent: without blanks around it and without control
     *  characters, which a request's header does not take */
    private fun cleanKey(key: String) = key.filter { it >= ' ' && it != '\u007f' }.trim()

    /** the requests to the traffic service on a day ("2026-12-02") */
    fun trafficCalls(day: String): Int = if (p.getString("trafficDay", "") == day) p.getInt("trafficCalls", 0) else 0
    fun setTrafficCalls(day: String, calls: Int) =
        p.edit().putString("trafficDay", day).putInt("trafficCalls", calls).apply()

    companion object {
        // tile cache sizes, KiB: 64 shows that drawing and short routes work with very little;
        // routes of about 1,000 km need about 1,000 KiB
        val CACHE_KB = intArrayOf(64, 512, 2048)
        val VOICE_BOOST_DB = intArrayOf(0, 6, 12, 18)
        const val CACHE_DEFAULT = 2048
    }
}
