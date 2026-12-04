package minimap.android

import android.app.Activity
import android.view.inputmethod.EditorInfo

/**
 * Menu → Favorites: the saved goals, a page for each (route to it, or delete it), and "Add
 * current destination", which asks for a name for the goal the screen has.
 */
class FavoritesPage(private val act: Activity, private val card: MenuCard, private val favorites: Favorites,
                    private val screen: Screen, private val back: () -> Unit) {
    fun show(): Unit = card.page(act.getString(R.string.menu_favorites), back) {
        val all = favorites.all()
        if (all.isEmpty()) note(act.getString(R.string.favorites_none))
        for (f in all) opens(f.name, f.place.ifEmpty { null }) { favoritePage(f) }
        action(act.getString(R.string.favorites_add)) { add("") }
    }

    /** one favorite: what to do with it */
    private fun favoritePage(f: Favorite): Unit = card.page(f.name, { show() }) {
        if (f.place.isNotEmpty()) note(f.place)
        action(act.getString(R.string.favorite_route)) {
            card.hide()
            screen.routeTo(f)
        }
        action(act.getString(R.string.favorite_delete), warn = true) {
            favorites.delete(f.name)
            show()
        }
    }

    /** the goal of the screen gets a name; name: what was typed before (back from "Replace?") */
    private fun add(name: String) {
        val goal = screen.goal()
        if (goal == null) { screen.notice(act.getString(R.string.favorites_no_goal)); return }
        // a goal that is a favorite shows that favorite's name: what it stands for is kept
        val place = favorites.named(goal.name)?.takeIf { it.lon == goal.lon && it.lat == goal.lat }?.place ?: goal.name
        card.page(act.getString(R.string.favorites_add), { show() }) {
            note(place)
            val typed = field(act.getString(R.string.favorite_name_hint), name, focus = true)
            val save = {
                val n = Favorites.cleanName(typed.text.toString())
                val f = Favorite(n, goal.lon, goal.lat, place)
                when {
                    n.isEmpty() -> screen.notice(act.getString(R.string.favorite_name_missing), true)
                    favorites.named(n) != null -> replacePage(f)
                    else -> { favorites.save(f); show() }
                }
            }
            typed.setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_DONE) { save(); true } else false
            }
            action(act.getString(R.string.favorite_save)) { save() }
        }
    }

    /** a favorite of this name exists: asked before it is overwritten */
    private fun replacePage(f: Favorite) {
        val old = favorites.named(f.name) ?: return
        card.page(act.getString(R.string.favorite_replace_title, old.name), { add(f.name) }) {
            if (old.place.isNotEmpty()) note(old.place)
            action(act.getString(R.string.favorite_replace), warn = true) {
                favorites.save(f)
                show()
            }
        }
    }
}
