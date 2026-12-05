package minimap.android

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListPopupWindow
import android.widget.TextView
import android.widget.Toast
import minimap.android.traffic.TrafficFeed
import java.util.Locale
import kotlin.math.ceil

/**
 * The one screen: the map, the fields for start and goal, the line of the drive. It shows
 * the state of the app core (applyState) and starts what the user asks for. The rest of the
 * Kotlin side has its own files:
 *   Settings       what is remembered between runs
 *   Navigation     the drive, shown or not: GPS fixes to the core, the voice, the service of a route
 *   NavService     the service that keeps a route going with the screen off, and its notification
 *   NavText        the arrow and the line of the drive, for the screen and the notification
 *   Gps            the receiver and its permission
 *   Speech         the announcements, spoken
 *   Menu           the menu (AppMenu): its pages and what their lines do; MenuCard: the card they are
 *                  shown on; FavoritesPage, MapsPage, TrafficPage: the larger pages
 *   Favorites      goals saved under a name
 *   MapView        the map and its gestures;  Driver: the thread of the native part
 *   ScreenLayout   where the cards, the buttons and the menu lie, upright and sideways
 * Every text is in res/values/strings.xml.
 */
class MainActivity : Activity(), Screen, MapView.Listener, Navigation.Listener, TrafficFeed.Listener {
    private lateinit var root: View
    private lateinit var map: MapView
    private lateinit var fromField: EditText
    private lateinit var toField: EditText
    private lateinit var nav: TextView
    private lateinit var stats: TextView
    private lateinit var followBtn: View
    private lateinit var compass: View
    private lateinit var banner: View
    private lateinit var arrow: ImageView
    private lateinit var manDist: TextView
    private lateinit var manText: TextView
    private lateinit var cancelReroute: TextView
    private lateinit var addressCard: View
    private lateinit var menuBtn: ImageButton

    private val settings by lazy { Settings(this) }
    private val favorites by lazy { Favorites(settings) }
    private lateinit var menu: AppMenu

    private var follow = true
    private var lastState: AppState? = null
    private var lastStats: Array<String> = emptyArray()
    private var lastFrame: Frame? = null
    private var canvasMs = 0.0
    private var lastRouteGen = -1L

    // Start and goal: a point (pick) with the text shown for it. Typed text is searched and
    // one of its matches chosen (search); a tap on the map fills the field that has the focus
    // with that point and the road there. An empty start is the GPS position.
    private var fromPick: DoubleArray? = null
    private var toPick: DoubleArray? = null
    private var activeField: EditText? = null
    private var settingText = false

    // Night mode: by default the app follows the system's dark theme (values-night, and the
    // map's Palette). Switched off, the activity is told that it is day.
    private var nightAtStart = false

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (!settings.nightFollowsSystem)
            applyOverrideConfiguration(Configuration().apply {
                uiMode = (base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
                    Configuration.UI_MODE_NIGHT_NO
            })
    }

    private fun isNight(c: Configuration) =
        (c.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES

    /** the manifest keeps the activity on a change of uiMode: when the system switches between
     *  day and night, the screen is built again with the other resources */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (settings.nightFollowsSystem && isNight(newConfig) != nightAtStart) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        val store = MapStore(this)
        root = findViewById(R.id.root)
        map = findViewById(R.id.map)
        fromField = findViewById(R.id.from)
        toField = findViewById(R.id.to)
        nav = findViewById(R.id.nav)
        stats = findViewById(R.id.stats)
        followBtn = findViewById(R.id.follow)
        compass = findViewById(R.id.compass)
        banner = findViewById(R.id.banner)
        cancelReroute = findViewById(R.id.cancelReroute)
        addressCard = findViewById(R.id.addressCard)
        menuBtn = findViewById(R.id.menu)
        arrow = findViewById(R.id.arrow)
        manDist = findViewById(R.id.manDist)
        manText = findViewById(R.id.manText)
        map.listener = this
        nightAtStart = isNight(resources.configuration)
        underSystemBars()
        // the root takes the focus that the fields give up, so that no field holds it unasked
        root.isFocusableInTouchMode = true
        root.requestFocus()
        Navigation.created(this)
        menu = AppMenu(this, this, settings, store, favorites)
        stats.visibility = if (settings.stats) View.VISIBLE else View.GONE
        setField(fromField, settings.from, settings.fromPick)
        setField(toField, settings.to, settings.toPick)

        setupField(fromField)
        setupField(toField)
        fromField.setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_NEXT || action == EditorInfo.IME_ACTION_DONE ||
                ev?.keyCode == KeyEvent.KEYCODE_ENTER) {
                // a typed start is searched now; with a start, the goal is asked for next
                val typed = fromPick == null && !startIsGps()
                if (!typed && toField.text.isBlank() && toPick == null) toField.requestFocus()
                else { hideKeyboard(); route() }
                true
            } else false
        }
        toField.setOnEditorActionListener { _, action, ev ->
            if (action == EditorInfo.IME_ACTION_GO || action == EditorInfo.IME_ACTION_DONE ||
                ev?.keyCode == KeyEvent.KEYCODE_ENTER) { hideKeyboard(); route(); true } else false
        }
        findViewById<View>(R.id.clear).setOnClickListener { clearRoute() }
        cancelReroute.setOnClickListener {
            cancelReroute.visibility = View.GONE
            Driver.call({ Native.nTrafficCancel(); AppState.read() }) { s ->
                applyState(s)
                notice(getString(R.string.reroute_cancelled), true)
            }
        }
        followBtn.setOnClickListener { setFollow(!follow) }
        menuBtn.setOnClickListener { if (locked) unlock() else menu.show() }
        compass.setOnClickListener {
            settings.headingUp = !map.headingUp
            setHeadingUp(settings.headingUp)
        }
        setHeadingUp(settings.headingUp)
        setFollow(true)

        Driver.onFrame = frameHandler
        Driver.onFailure = failureHandler
        TrafficFeed.configure(settings, this)
        TrafficFeed.listener = this

        // Open the maps once per process, then show the last view (or where the first map has
        // its data). An activity built again (night mode switched, or a relaunch) finds the
        // native part as it was: maps, route and GPS state stay.
        val hadView = settings.hasView
        if (hadView) map.setCenter(settings.viewLon, settings.viewLat, settings.viewZoom)
        val restricted = settings.useRestricted
        val areas = settings.jamAreas
        val known = MapStore.opened
        val kb = settings.cacheKb
        // The start has a marker (Settings.starting), set before the maps are opened and
        // cleared with the first frame after that. Still set now, the last start did not get
        // that far: a map ended or stalled the native part. Then the maps are held back, and
        // the Maps page offers to delete one or to open them after all.
        if (known == null) {
            if (settings.starting && store.files().isNotEmpty()) MapStore.heldBack = true
            else settings.starting = true
        }
        val held = MapStore.heldBack
        Driver.call({
            var cacheOk = true
            val infos = known ?: run {
                store.clearLeftovers()
                cacheOk = Native.nInit(kb) == Native.OK
                Native.nSetUseRestricted(restricted)
                Native.nSetJamAreas(areas)
                if (held) store.unopened() else store.openAll()
            }
            // where the first map has its data: only asked for when there is no view to go back to
            val c = DoubleArray(2)
            Started(infos, if (!hadView && Native.nDataCentre(c)) c else null, AppState.read(), cacheOk)
        }) { r ->
            val infos = r.infos
            val centre = r.centre
            MapStore.opened = infos
            applyState(r.state)
            started = true                          // the next frame is one after the maps were opened
            if (!hadView && centre != null) showMapAt(centre[0], centre[1]) else map.redraw()
            if (!r.cacheOk) notice(getString(R.string.no_cache))
            if (known == null) {
                if (held) { notice(getString(R.string.maps_held_back)); menu.maps.show() }
                else if (infos.isEmpty()) notice(getString(R.string.no_map_yet))
                else infos.filter { !it.ok }.forEach { notice("${it.file.name}: ${it.error}") }
            }
        }
    }

    // GPS and traffic are on while the screen is shown; with a route they go on without it
    // (Navigation, NavService). Shown again, the screen gets the state as it is now.
    private var shown = false

    override fun onStart() {
        super.onStart()
        shown = true
        watchLock()
        Navigation.shown(this, this)
        TrafficFeed.start()
    }

    override fun onResume() {
        super.onResume()
        watchLock()
    }

    override fun onStop() {
        super.onStop()
        shown = false
        ui.removeCallbacks(lockWatch)
        Navigation.hidden(this)
        TrafficFeed.stop()
    }

    // ---------------------------------------------------------------- over the lock screen
    // While there is a route the screen is shown over the phone's lock screen: the map, the
    // banner and the line of the drive, without unlocking. Whoever holds the locked phone
    // must not get at what its owner stored, so in that time there is no address card (start,
    // goal, favorites by name, the search) and no menu (favorites, the traffic key, the
    // maps): the menu button is a lock, which asks Android to unlock. What stays are the
    // map and its gestures, compass, follow, and "Cancel" of a new route for traffic.
    private var locked = false
    private var overLock = false
    private val keyguard by lazy { getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager }

    /** While the screen is shown in the locked mode, the phone is asked again and again
     *  whether it still is locked. Android's message about an unlocking is not enough: it
     *  may come before this screen is started (the notification tapped on the lock screen,
     *  then unlocked), and the phone still calls itself locked while its lock screen goes. */
    private val lockWatch = object : Runnable {
        override fun run() {
            lockMode()
            if (shown && locked) ui.postDelayed(this, LOCK_WATCH_MS)
        }
    }

    private fun watchLock() {
        ui.removeCallbacks(lockWatch)
        lockWatch.run()
    }

    /** takes the screen into the mode of the phone: locked or not */
    private fun lockMode() {
        val now = keyguard.isKeyguardLocked
        if (now == locked) return
        locked = now
        if (now) {
            listPopup.dismiss()
            hideKeyboard()
            activeField = null
        }
        menu.blocked = now
        addressCard.visibility = if (now) View.GONE else View.VISIBLE
        menuBtn.setImageResource(if (now) R.drawable.ic_lock else R.drawable.ic_menu)
        menuBtn.contentDescription = getString(if (now) R.string.unlock else R.string.menu)
    }

    /** the lock button: Android asks for the PIN, the pattern or the finger */
    private fun unlock() {
        keyguard.requestDismissKeyguard(this, null)     // lockWatch sees the result
    }

    /** with a route the screen is shown over the lock screen, without one the lock screen is */
    @Suppress("DEPRECATION")                // the window flag: Android 8.0 has no other way
    private fun showOverLock(on: Boolean) {
        if (on == overLock) return
        overLock = on
        if (Build.VERSION.SDK_INT >= 27) setShowWhenLocked(on)
        else if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
    }

    /** the view and the fields change all the time: they are stored when the app is left */
    override fun onPause() {
        super.onPause()
        settings.saveView(map.centerLon, map.centerLat, map.zoom)
        settings.saveEnds(fromField.text.toString(), fromPick, toField.text.toString(), toPick)
    }

    /** the maps are opened (or held back): a frame from now on was drawn after that */
    private var started = false

    private val failureHandler: (Throwable) -> Unit = { t ->
        notice(getString(R.string.driver_failed, t.javaClass.simpleName))
    }

    private val frameHandler: (Frame) -> Unit = { f ->
        // the start got as far as a frame with its maps: its marker goes
        if (started && !MapStore.heldBack && settings.starting) settings.starting = false
        map.show(f)
        lastFrame = f
        lastStats = f.stats
        f.state?.let { applyState(it) }
        showStats()
    }

    override fun onDestroy() {
        super.onDestroy()
        Navigation.destroyed()
        // a new activity may have set its own handler already
        if (Driver.onFrame === frameHandler) Driver.onFrame = null
        if (Driver.onFailure === failureHandler) Driver.onFailure = null
        if (TrafficFeed.listener === this) TrafficFeed.listener = null
        map.detach()
    }

    /** the back key closes the menu first (the platform calls this while the manifest does not
     *  ask for the newer back callbacks) */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        @Suppress("DEPRECATION")
        if (!menu.back()) super.onBackPressed()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) =
        Navigation.onPermissionResult(requestCode, grantResults)

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        menu.maps.onActivityResult(requestCode, resultCode, data)
    }

    // ---------------------------------------------------------------- what the other parts ask for (Screen)
    override fun notice(text: String, short: Boolean) =
        Toast.makeText(this, text, if (short) Toast.LENGTH_SHORT else Toast.LENGTH_LONG).show()

    override fun redrawMap() = map.redraw()

    override fun showMapAt(lon: Double, lat: Double) = map.setCenter(lon, lat, 13f)

    override fun statsSwitched() {
        stats.visibility = if (settings.stats) View.VISIBLE else View.GONE
        showStats()
    }

    override fun goal(): Favorite? {
        val p = toPick ?: return null
        return Favorite(toField.text.toString().trim(), p[0], p[1], "")
    }

    override fun routeTo(f: Favorite) = chooseFavorite(toField, f)

    override fun onTrafficChanged(routeChanged: Boolean) {
        if (shown) map.redraw()
        if (routeChanged) notice(getString(R.string.route_changed_for_traffic), true)
    }

    override fun onTrafficNotice(text: String) = notice(text)

    // ---------------------------------------------------------------- state and statistics
    override fun applyState(s: AppState) {
        lastState = s
        map.state = s
        if (s.routeGen != lastRouteGen) {        // a new route: traffic for its cells, if not known yet
            lastRouteGen = s.routeGen
            TrafficFeed.poke()
        }
        map.setHeading(s.heading.toFloat())
        Navigation.state(s)                      // the voice, and the service of a route
        // the screen stays on while there is a route, and is shown over the lock screen
        if (s.haveRoute) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        showOverLock(s.haveRoute)
        // the next manoeuvre, while the vehicle is on the route
        if (hasManoeuvre(s)) {
            banner.visibility = View.VISIBLE
            arrow.setImageBitmap(arrowPicture(resources, arrowOf(s), 48f))
            manDist.text = s.dist
            manDist.visibility = if (s.dist.isEmpty()) View.GONE else View.VISIBLE
            manText.text = s.instr
        } else banner.visibility = View.GONE
        nav.text = navLine(resources, s, Navigation.gpsDenied)
        nav.visibility = View.VISIBLE
        // a new route for traffic ahead is coming: it can be cancelled until it is searched
        if (s.offer) {
            cancelReroute.text = String.format(Locale.US, getString(R.string.cancel_reroute_in),
                ceil(s.offerSecs).toInt().coerceAtLeast(1))
            cancelReroute.visibility = View.VISIBLE
        } else cancelReroute.visibility = View.GONE
    }

    /** figures for the developer: not in strings.xml */
    private fun showStats() {
        if (stats.visibility != View.VISIBLE) return
        val f = lastFrame
        // the Kotlin side of a frame: drawing it, and copying it from the core
        val drawn = if (f != null) listOf(String.format(Locale.US, "canvas %.1f ms, JNI copy %.1f ms%s",
            canvasMs, f.fetchMs, if (f.overflow) " | OVERFLOW" else "")) else emptyList()
        stats.text = (lastStats.toList() + drawn + TrafficFeed.status()).joinToString("\n")
    }

    override fun onFrameDrawn(canvasMs: Double) {
        this.canvasMs = canvasMs
    }

    /** the compass needle points to north on the screen: it turns against the map */
    override fun onTurn(bearing: Float) {
        compass.rotation = -bearing
    }

    /** the compass button: map with north up, or with the direction of travel up */
    private fun setHeadingUp(on: Boolean) {
        map.headingUp = on
        compass.isSelected = on
    }

    /** the map reaches under the system bars; the cards keep away from them (ScreenLayout) */
    @Suppress("DEPRECATION")
    private fun underSystemBars() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                (if (nightAtStart) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR)   // dark icons by day
    }

    // ---------------------------------------------------------------- start and goal
    /** text of a field, set by the app (not typed); pick = the point on the map, or null */
    private fun setField(f: EditText, text: String, pick: DoubleArray?) {
        settingText = true
        f.setText(text)
        settingText = false
        if (f === fromField) fromPick = pick else toPick = pick
    }

    private fun setupField(f: EditText) {
        f.setOnFocusChangeListener { _, has ->
            if (has) {
                activeField = f
                // the map must stay where the user looks for a point to tap
                setFollow(false)
            } else if (activeField === f) activeField = null
        }
        f.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                // typed: the field no longer holds a point
                if (!settingText) { if (f === fromField) fromPick = null else toPick = null; suggestLater(f) }
            }
        })
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(root.windowToken, 0)
        root.requestFocus()
        activeField = null
    }

    /** the start is the GPS position: its field is empty, or says so */
    private fun startIsGps(): Boolean {
        val from = fromField.text.toString().trim()
        return fromPick == null && (from.isEmpty() || from.equals(getString(R.string.start_word_gps), true) ||
            from.equals(getString(R.string.start_word_my_location), true))
    }

    /** a field has its point: after the start the goal is asked for, else the route is searched */
    private fun picked(f: EditText) {
        if (f === fromField && toField.text.isBlank() && toPick == null) toField.requestFocus() else route()
    }

    /** a tap on the map fills the field that has the focus with that point, then routes */
    override fun onMapTap(lon: Double, lat: Double) {
        if (locked) return
        val f = activeField ?: return
        val pick = doubleArrayOf(lon, lat)
        hideKeyboard()
        Driver.call({ Native.nDescribe(lon, lat) }) { road ->
            setField(f, road.ifEmpty { String.format(Locale.US, "%.5f, %.5f", lat, lon) }, pick)
            picked(f)                              // after the start, the next tap on the map is the goal
        }
    }

    // ---------------------------------------------------------------- start and goal by search
    // Exactly as typed, for both fields: suggestions of the names on the maps while typing,
    // then every place and street occurrence of the chosen name, nearest first (app_suggest,
    // app_matches). A position typed as "lat, lon" is its own one match.
    private val listPopup by lazy { ListPopupWindow(this) }
    private val ui = Handler(Looper.getMainLooper())
    private var pendingSuggest: Runnable? = null
    private var suggestGen = 0

    /** a list under a field; with the keyboard (suggestions) or without (matches) */
    private fun showList(f: EditText, items: List<String>, keyboard: Boolean, onPick: (Int) -> Unit) {
        listPopup.dismiss()
        if (locked) return                      // a list that was on its way when the phone was locked
        listPopup.anchorView = f
        listPopup.setAdapter(ArrayAdapter(this, android.R.layout.simple_list_item_1, items))
        listPopup.isModal = !keyboard
        listPopup.inputMethodMode =
            if (keyboard) ListPopupWindow.INPUT_METHOD_NEEDED else ListPopupWindow.INPUT_METHOD_NOT_NEEDED
        listPopup.height = if (items.size > 6) (6 * 48 * resources.displayMetrics.density).toInt()
        else ListPopupWindow.WRAP_CONTENT
        listPopup.setOnItemClickListener { _, _, i, _ -> listPopup.dismiss(); onPick(i) }
        listPopup.show()
    }

    /** names that begin with the typed text, from 3 characters on, once the typing pauses */
    private fun suggestLater(f: EditText) {
        val gen = ++suggestGen
        pendingSuggest?.let { ui.removeCallbacks(it) }
        val text = f.text.toString()
        if (text.startsWith(Favorites.MARK) && f.hasFocus()) {     // the name of a favorite: no waiting, from its mark on
            val found = favorites.matching(text, false)
            if (found.isEmpty()) listPopup.dismiss()
            else showList(f, found.map { favoriteLabel(it) }, true) { i -> chooseFavorite(f, found[i]) }
            return
        }
        if (text.trim().length < 3 || !f.hasFocus()) { listPopup.dismiss(); return }
        val r = Runnable {
            Driver.call({ Native.nSuggest(text.toByteArray()) }) { names ->
                if (gen == suggestGen && f.hasFocus()) {
                    if (names.isEmpty() || (names.size == 1 && names[0] == text)) listPopup.dismiss()
                    else showList(f, names.toList(), true) { i ->
                        setField(f, names[i], null)
                        hideKeyboard()
                        search(f, names[i])
                    }
                }
            }
        }
        pendingSuggest = r
        ui.postDelayed(r, 250)
    }

    private fun distText(m: Double) = when {
        m < 950 -> String.format(Locale.US, getString(R.string.dist_m), m)
        m < 99500 -> String.format(Locale.US, getString(R.string.dist_km_tenths), m / 1000)
        else -> String.format(Locale.US, getString(R.string.dist_km), m / 1000)
    }

    /** every place and street occurrence of a field's text: one is taken at once, several are listed */
    private fun search(f: EditText, query: String) {
        suggestGen++                        // a suggestion still on its way is not shown
        if (query.startsWith(Favorites.MARK)) {
            val found = favorites.matching(query, true)
            when (found.size) {
                0 -> notice(getString(R.string.favorite_not_found, query.removePrefix(Favorites.MARK).trim()))
                1 -> chooseFavorite(f, found[0])
                else -> showList(f, found.map { favoriteLabel(it) }, false) { i -> chooseFavorite(f, found[i]) }
            }
            return
        }
        val s = lastState
        val refLon = if (s?.haveFix == true) s.fixLon else map.centerLon
        val refLat = if (s?.haveFix == true) s.fixLat else map.centerLat
        Driver.call({
            val out = DoubleArray(3 * 50)
            Pair(Native.nMatches(query.toByteArray(), refLon, refLat, out), out)
        }) { (texts, v) ->
            when (texts.size) {
                0 -> notice(getString(R.string.not_found, query))
                1 -> choose(f, texts[0], v[0], v[1])
                else -> showList(f, texts.mapIndexed { i, t ->
                    val area = t.substringAfter(Native.SEP, "")
                    t.substringBefore(Native.SEP) + (if (area.isNotEmpty()) " · $area" else "") + " · " + distText(v[i * 3 + 2])
                }, false) { i -> choose(f, texts[i], v[i * 3], v[i * 3 + 1]) }
            }
        }
    }

    /** a match ("what|area") becomes the field's point; its text can be edited and searched again */
    private fun choose(f: EditText, t: String, lon: Double, lat: Double) {
        val area = t.substringAfter(Native.SEP, "")
        setField(f, t.substringBefore(Native.SEP) + if (area.isNotEmpty()) ", $area" else "", doubleArrayOf(lon, lat))
        picked(f)
    }

    // ---------------------------------------------------------------- favorites
    // A text that begins with Favorites.MARK (".ho") names a favorite: the matching ones are
    // listed while typing, and the one chosen becomes the field's point under its name.
    private fun favoriteLabel(f: Favorite) = if (f.place.isEmpty()) f.name else "${f.name} · ${f.place}"

    private fun chooseFavorite(field: EditText, f: Favorite) {
        listPopup.dismiss()
        setField(field, f.name, doubleArrayOf(f.lon, f.lat))
        hideKeyboard()
        picked(field)
    }

    private class Started(val infos: List<MapStore.Info>, val centre: DoubleArray?, val state: AppState,
                          val cacheOk: Boolean)

    /** why: the core's reason when there is no route */
    private class RouteResult(val err: Int, val why: String, val state: AppState, val fit: DoubleArray?,
                              val fromGps: Boolean)

    private fun route() {
        val from = fromField.text.toString().trim()
        val to = toField.text.toString().trim()
        val fp = fromPick
        val tp = toPick
        val useGps = startIsGps()
        // typed text is searched first, the start before the goal: choosing a match comes back here
        if (!useGps && fp == null) { search(fromField, from); return }
        if (tp == null) { if (to.isNotEmpty()) search(toField, to); return }
        notice(getString(R.string.searching), true)
        Driver.call({
            Native.nSetEnds(!useGps, fp?.get(0) ?: 0.0, fp?.get(1) ?: 0.0, useGps, true, tp[0], tp[1])
            val e = Native.nRoute()
            val s = AppState.read()
            val why = if (e != Native.OK && e != Native.E_NOFIX) Native.nErrText(e) else ""
            val fit = if (e == Native.OK) doubleArrayOf(if (useGps) s.fixLon else s.lon0, if (useGps) s.fixLat else s.lat0,
                s.lon1, s.lat1) else null
            RouteResult(e, why, s, fit, useGps)
        }) { r ->
            when (r.err) {
                Native.OK ->
                    if ((r.state.restricted and Native.ROUTE_THROUGH) != 0) notice(getString(R.string.route_uses_restricted))
                Native.E_NOFIX -> notice(getString(R.string.waiting_for_fix))
                else -> notice(getString(R.string.no_route, r.why))
            }
            applyState(r.state)
            // from the GPS position: navigation, the view follows; otherwise an overview
            if (r.fromGps && r.err == Native.OK) setFollow(true)
            else if (r.fit != null) map.fit(r.fit[0], r.fit[1], r.fit[2], r.fit[3])
            map.redraw()
        }
    }

    private fun clearRoute() {
        hideKeyboard()
        listPopup.dismiss()
        setField(fromField, "", null)
        setField(toField, "", null)
        Driver.call({ Native.nRouteClear(); AppState.read() }) { s -> applyState(s); map.redraw() }
    }

    // ---------------------------------------------------------------- GPS
    private fun setFollow(on: Boolean) {
        follow = on
        followBtn.isSelected = on                  // filled while on (drawable/button.xml)
        if (on) lastState?.let { s ->
            if (s.haveFix) map.setCenter(s.hereLon, s.hereLat)
        }
    }

    override fun onUserMoved() {
        if (follow) setFollow(false)
    }

    /** the core took a fix (Navigation): its state, and the map after it */
    override fun onFix(s: AppState, arrived: Boolean, noRoute: String?) {
        applyState(s)
        if (noRoute != null) notice(getString(R.string.no_route, noRoute))
        if (arrived) {
            // the goal is reached and the route cleared: the fields too, as with the blue cross
            listPopup.dismiss()
            setField(fromField, "", null)
            setField(toField, "", null)
            notice(getString(R.string.arrived))
        }
        if (follow && s.haveFix) map.setCenter(s.hereLon, s.hereLat, if (map.zoom < 15f) 16f else null)
        else map.redraw()
    }

    override fun askPermission(name: String, requestCode: Int) = requestPermissions(arrayOf(name), requestCode)

    /** the line under the map says that the permission is missing */
    override fun onLocationDenied() {
        lastState?.let { applyState(it) }
    }

    private companion object {
        const val LOCK_WATCH_MS = 500L      // how often a screen in the locked mode asks whether the phone still is locked
    }
}
