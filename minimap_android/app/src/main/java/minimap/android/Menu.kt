package minimap.android

import android.app.Activity
import minimap.android.traffic.TrafficProviders
import java.util.Locale

/** What the menu and its pages ask of the main screen. */
interface Screen {
    /** the core's state changed: show it */
    fun applyState(s: AppState)
    fun redrawMap()
    /** move the map to where a map has its data */
    fun showMapAt(lon: Double, lat: Double)
    /** the statistics were switched on or off (Settings.stats) */
    fun statsSwitched()
    /** the goal the screen has: its point, and as its name what the goal field says; null = none */
    fun goal(): Favorite?
    /** the favorite becomes the goal, and the route to it is searched */
    fun routeTo(f: Favorite)
    fun notice(text: String, short: Boolean = false)
}

/**
 * The menu: what its pages are and what their lines do. The first page has the voice, the
 * favorites and "Advanced"; every other setting, the maps and "About" are on the page "Advanced" or on a
 * page behind it. A new setting is one line in advancedPage(): a switch, or a line that
 * opens its own page. The card itself and the kinds of lines are MenuCard's; the settings
 * are stored by Settings, and what the native part must know of them is told on the driver
 * thread. The larger pages have their own files (FavoritesPage, MapsPage, TrafficPage).
 */
class AppMenu(private val act: Activity, private val screen: Screen, private val settings: Settings,
              private val speech: Speech, store: MapStore, favorites: Favorites) {
    private val card = MenuCard(act)
    private val favorites = FavoritesPage(act, card, favorites, screen) { mainPage() }
    val maps = MapsPage(act, card, store, screen) { advancedPage() }
    private val traffic = TrafficPage(act, card, settings) { advancedPage() }

    /** the menu button */
    fun show(): Unit = mainPage()

    /** the back key; false = the menu was not open */
    fun back(): Boolean = card.back()

    /** the activity ends */
    fun close() = maps.close()

    private fun mainPage(): Unit = card.page(null, null) {
        switch(R.string.menu_voice, settings.voice) { on ->
            settings.voice = on
            if (!on) speech.stop()
        }
        opens(act.getString(R.string.menu_favorites)) { favorites.show() }
        opens(act.getString(R.string.menu_advanced)) { advancedPage() }
    }

    private fun advancedPage(): Unit = card.page(act.getString(R.string.menu_advanced), { mainPage() }) {
        val hasTraffic = TrafficProviders.all.isNotEmpty()  // no service built in: no line for it
        opens(act.getString(R.string.menu_maps)) { maps.show() }
        if (hasTraffic) opens(act.getString(R.string.menu_traffic)) { traffic.show() }
        opens(act.getString(R.string.menu_map_language, act.getString(mapLanguageTitle()))) { mapLanguagePage() }
        opens(act.getString(R.string.menu_voice_boost, boostTitle(settings.voiceBoostDb))) { voiceBoostPage() }
        if (hasTraffic) switch(R.string.menu_jam_areas, settings.jamAreas) { on ->
            settings.jamAreas = on
            Driver.post { Native.nSetJamAreas(on) }
            screen.notice(act.getString(if (on) R.string.jam_areas_on else R.string.jam_areas_off))
        }
        switch(R.string.menu_restricted, settings.useRestricted) { on ->
            settings.useRestricted = on
            Driver.post { Native.nSetUseRestricted(on) }
            screen.notice(act.getString(if (on) R.string.restricted_on else R.string.restricted_off))
        }
        switch(R.string.menu_night, settings.nightFollowsSystem) { on ->
            settings.nightFollowsSystem = on
            act.recreate()                      // MainActivity.attachBaseContext applies it
        }
        switch(R.string.menu_stats, settings.stats) { on ->
            settings.stats = on
            screen.statsSwitched()
        }
        opens(String.format(Locale.US, act.getString(R.string.menu_cache), settings.cacheKb)) { cachePage() }
        opens(act.getString(R.string.menu_about)) { aboutPage() }
    }

    /** the name of the setting chosen: a language, or "as the map's country" */
    private fun mapLanguageTitle() =
        MAP_LANGUAGES.firstOrNull { it.tag == settings.mapLanguage }?.title ?: R.string.language_auto

    /** the language the roads' names and numbers are spoken in, from the next announcement on */
    private fun mapLanguagePage(): Unit = card.page(act.getString(R.string.map_language_page), { advancedPage() }) {
        note(act.getString(R.string.map_language_title))
        val pick = { tag: String ->
            settings.mapLanguage = tag
            mapLanguagePage()
        }
        choice(act.getString(R.string.language_auto), settings.mapLanguage == MAP_LANGUAGE_AUTO) { pick(MAP_LANGUAGE_AUTO) }
        for (l in MAP_LANGUAGES) choice(act.getString(l.title), l.tag == settings.mapLanguage) { pick(l.tag) }
        note(act.getString(R.string.language_auto_note))
    }

    /** the size of the tile cache: with a new one the native part gives up the route */
    private fun boostTitle(db: Int) =
        if (db == 0) act.getString(R.string.voice_boost_none)
        else String.format(Locale.US, act.getString(R.string.voice_boost_db), db)

    private fun voiceBoostPage(): Unit = card.page(act.getString(R.string.voice_boost_page), { advancedPage() }) {
        for (db in Settings.VOICE_BOOST_DB) choice(boostTitle(db), db == settings.voiceBoostDb) {
            settings.voiceBoostDb = db
            voiceBoostPage()
        }
        note(act.getString(R.string.voice_boost_note))
    }

    private fun cachePage(): Unit = card.page(act.getString(R.string.cache_page), { advancedPage() }) {
        note(act.getString(R.string.cache_title))
        for (kb in Settings.CACHE_KB)
            choice(String.format(Locale.US, act.getString(R.string.cache_kib), kb), kb == settings.cacheKb) {
                if (kb != settings.cacheKb) {
                    settings.cacheKb = kb
                    cachePage()
                    Driver.call({ Pair(Native.nInit(kb) == Native.OK, AppState.read()) }) { (ok, s) ->
                        screen.applyState(s)
                        screen.redrawMap()
                        if (!ok) screen.notice(act.getString(R.string.no_cache))
                        else if (s.haveGoal) screen.notice(act.getString(R.string.cache_changed))
                    }
                }
            }
    }

    private fun aboutPage(): Unit = card.page(act.getString(R.string.menu_about), { advancedPage() }) {
        val app = act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: ""
        note(act.getString(R.string.about_text, app, Native.DRIVER_VERSION))
    }
}
