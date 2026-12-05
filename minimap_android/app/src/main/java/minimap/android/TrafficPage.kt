package minimap.android

import android.app.Activity
import android.text.InputType
import minimap.android.traffic.TrafficFeed
import minimap.android.traffic.TrafficProviders
import java.util.Locale

/**
 * Menu → Settings → Routing → Traffic: on or off, the service (if there is more than one), its API key,
 * how often. Every change acts at once; a key that was typed is stored when the page is left.
 */
class TrafficPage(private val act: Activity, private val card: MenuCard, private val settings: Settings,
                  private val back: () -> Unit) {
    fun show() {
        val providers = TrafficProviders.all
        val chosen = TrafficProviders.byId(settings.trafficProvider)
        val minutes = settings.trafficMinutes
        card.page(act.getString(R.string.menu_traffic), back) {
            switch(R.string.traffic_show, settings.trafficOn) { on ->
                settings.trafficOn = on
                changed()
            }
            if (providers.size > 1) for (p in providers) choice(p.title, p == chosen) {
                settings.trafficProvider = p.id
                changed()
                show()
            }
            val keys = providers.map { p ->
                p to field(act.getString(R.string.traffic_key_hint, p.title), settings.trafficKey(p.id)).apply {
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                }
            }
            onLeave = {
                var new = false
                for ((p, f) in keys) {
                    val key = f.text.toString().trim()
                    if (key != settings.trafficKey(p.id)) { settings.setTrafficKey(p.id, key); new = true }
                }
                if (new) changed()
            }
            note(act.getString(R.string.traffic_every))
            for (m in TrafficFeed.INTERVALS_MIN)
                choice(String.format(Locale.US, act.getString(R.string.traffic_minutes), m), m == minutes) {
                    settings.trafficMinutes = m
                    changed()
                    show()
                }
            note(String.format(Locale.US, act.getString(R.string.traffic_asked), TrafficFeed.MAX_CALLS_PER_DAY,
                TrafficFeed.callsToday()))
        }
    }

    /** the feed reads the settings again and asks soon */
    private fun changed() {
        TrafficFeed.configure(settings, act)
        TrafficFeed.poke()
    }
}
