package minimap.android

import org.json.JSONArray
import org.json.JSONObject

/** A place the user gave a name: the name, the point, and what the goal field said when it
 *  was saved (shown under the name). */
class Favorite(val name: String, val lon: Double, val lat: Double, val place: String)

/**
 * The favorites: goals saved under a name ("Home", "Work"), kept in the settings in the order
 * they were added. Menu → Favorites shows them (FavoritesPage); typed into a field for start
 * or goal, a name after MARK is searched among them (".ho" finds "Home").
 */
class Favorites(private val settings: Settings) {
    fun all(): List<Favorite> = decode(settings.favorites)

    /** the favorite of this name, upper and lower case alike */
    fun named(name: String): Favorite? = all().firstOrNull { it.name.equals(name, true) }

    /** saves it; one of the same name is replaced, at its place in the list */
    fun save(f: Favorite) {
        val list = all().toMutableList()
        val at = list.indexOfFirst { it.name.equals(f.name, true) }
        if (at >= 0) list[at] = f else list.add(f)
        settings.favorites = encode(list)
    }

    fun delete(name: String) {
        settings.favorites = encode(all().filter { !it.name.equals(name, true) })
    }

    /** For a text typed into a field that begins with MARK: the favorites whose name begins
     *  with the rest of it (all of them for MARK alone); only the one of exactly that name, if
     *  there is one and 'exact' is asked for (the field was sent off, not typed on). */
    fun matching(typed: String, exact: Boolean): List<Favorite> = match(all(), typed, exact)

    companion object {
        /** typed first in a field: what follows is the name of a favorite */
        const val MARK = "."
        private const val NAME_MAX = 40

        /** matching() on a given list */
        fun match(list: List<Favorite>, typed: String, exact: Boolean): List<Favorite> {
            val key = typed.removePrefix(MARK).trim()
            val found = list.filter { it.name.startsWith(key, true) }
            val same = found.filter { it.name.equals(key, true) }
            return if (exact && same.size == 1) same else found
        }

        /** A name as it is kept: one line, without the mark in front, not longer than NAME_MAX;
         *  "" = no name. */
        fun cleanName(typed: String): String =
            typed.map { if (it < ' ') ' ' else it }.joinToString("").trim().trimStart('.').trim().take(NAME_MAX).trim()

        fun encode(list: List<Favorite>): String = JSONArray().apply {
            for (f in list) put(JSONObject().put("name", f.name).put("lon", f.lon).put("lat", f.lat).put("place", f.place))
        }.toString()

        /** what was stored; an entry without a name or without a position on the earth is left out */
        fun decode(stored: String): List<Favorite> {
            val a = try { JSONArray(stored) } catch (e: Exception) { return emptyList() }
            val out = ArrayList<Favorite>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val name = cleanName(o.optString("name"))
                val lon = o.optDouble("lon")
                val lat = o.optDouble("lat")
                if (name.isEmpty() || !(lon >= -180.0 && lon <= 180.0) || !(lat >= -90.0 && lat <= 90.0)) continue
                if (out.any { it.name.equals(name, true) }) continue
                out.add(Favorite(name, lon, lat, o.optString("place")))
            }
            return out
        }
    }
}
