package minimap.android

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * What goes on with a drive whether the screen shows it or not: the GPS receiver, the fixes
 * for the native part, the voice, and the service that keeps the app running while there is
 * a route (NavService). It belongs to the process; the screen (MainActivity) is its listener
 * while it is shown. Everything here runs on the main thread.
 *
 *  - GPS is on while the screen is shown, and while there is a route (the service runs).
 *  - The service starts with a route and ends with it: cleared, the goal reached, or the app
 *    swiped away from the recent apps (which ends the process). Android lets it start only
 *    while the app is shown, which is where a route is asked for. A route that ends while
 *    the app is not shown (the goal reached) leaves the service TAIL_MS more: the last words
 *    are spoken with the processor awake, and the notification says that the goal is reached.
 *  - Every state of the core passes through state(): the voice speaks what is new in it, and
 *    the notification shows the next manoeuvre.
 */
@SuppressLint("StaticFieldLeak")      // the contexts kept here are the application's, which lives as long as the process
object Navigation : Gps.Listener {
    interface Listener {
        /** the core took a fix: its state now; arrived: the goal was reached and the route is
         *  cleared; noRoute: why a route searched with this fix was not found, else null.
         *  The listener hands the state to state() (MainActivity.applyState). */
        fun onFix(s: AppState, arrived: Boolean, noRoute: String?)
        fun onLocationDenied()
        /** asks the user for a permission (only an activity can) */
        fun askPermission(name: String, requestCode: Int)
        fun notice(text: String, short: Boolean)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private lateinit var settings: Settings
    private lateinit var gps: Gps

    private var listener: Listener? = null      // the screen, while it is shown
    private var screens = 0                     // activities that exist (a new one may come before the old one goes)
    private var speech: Speech? = null
    private var guiding = false                 // the service was started and not stopped
    private var mayGuide = true                 // false: Android refused the service; asked again when the app is shown next
    private var arrivedAway = false             // the goal was reached while no screen was shown
    private var missed: String? = null          // the last notice no screen was there for

    /** the last state of the core that passed through here */
    var last: AppState? = null
        private set

    val gpsDenied get() = gps.denied

    // ---------------------------------------------------------------- the screen
    /** an activity was created */
    fun created(ctx: Context) {
        if (!::app.isInitialized) {
            app = ctx.applicationContext
            settings = Settings(app)
            gps = Gps(app, this) { notice(it) }
        }
        screens++
    }

    fun destroyed() {
        screens--
        main.postDelayed(quiet, TAIL_MS)
    }

    /** the screen is shown from now on: it is asked for the permissions, and gets what it missed */
    fun shown(act: Activity, l: Listener) {
        listener = l
        mayGuide = true
        gps.ask(act)
        receive()
        last?.let { l.onFix(it, arrivedAway, null) }
        arrivedAway = false
        missed?.let { l.notice(it, false) }
        missed = null
    }

    fun hidden(l: Listener) {
        if (listener === l) listener = null
        receive()
    }

    /** the activity's onRequestPermissionsResult */
    fun onPermissionResult(requestCode: Int, grantResults: IntArray) {
        when (gps.onPermissionResult(requestCode, grantResults)) {
            true -> { receive(); last?.let { state(it) } }
            false -> { notice(app.getString(R.string.location_needed)); listener?.onLocationDenied() }
            null -> {}      // the answer about notifications: the service runs with and without them
        }
    }

    // ---------------------------------------------------------------- the state of the core
    /** every state the core gives: its announcement is spoken, the service follows the route */
    fun state(s: AppState) {
        last = s
        val sp = speech ?: Speech(app) { notice(it) }.also { speech = it }
        sp.announce(s, settings.voice, settings.mapLanguage, settings.voiceBoostDb)
        if (s.haveRoute) guide() else if (guiding) endGuiding()
        NavService.show(s, if (arrivedAway) app.getString(R.string.arrived) else null)
    }

    /** what is being said is cut off (the voice was switched off) */
    fun silence() {
        speech?.stop()
    }

    private fun notice(text: String) {
        val l = listener
        if (l != null) l.notice(text, false) else missed = text
    }

    private fun receive() {
        if (listener != null || guiding) gps.start() else gps.stop()
    }

    // ---------------------------------------------------------------- the service
    /** the service for a route: started while the app is shown, as Android asks for it, and
     *  with the location permission, without which it would have nothing to do */
    private fun guide() {
        val l = listener
        main.removeCallbacks(end)               // a route again before the service was ended
        if (guiding || !mayGuide || l == null || !gps.permitted()) return
        try {
            app.startService(Intent(app, NavService::class.java))
            guiding = true
        } catch (e: RuntimeException) {         // refused: the drive goes on while the app is shown
            serviceRefused()
            return
        }
        // the notification needs its own permission from Android 13 on: asked for once, with
        // the first route. Refused, the service runs all the same, without being seen.
        if (Build.VERSION.SDK_INT >= 33 && !settings.notifyAsked &&
            app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            settings.notifyAsked = true
            l.askPermission(Manifest.permission.POST_NOTIFICATIONS, REQ_NOTIFY)
        }
    }

    /** the route is gone: at once while the app is shown, else after the last words */
    private fun endGuiding() {
        main.removeCallbacks(end)
        if (listener != null) end.run() else main.postDelayed(end, TAIL_MS)
    }

    private val end = Runnable {
        if (guiding && last?.haveRoute != true) {
            guiding = false
            app.stopService(Intent(app, NavService::class.java))
            receive()
            main.postDelayed(quiet, TAIL_MS)
        }
    }

    /** NavService: Android did not let it run in the foreground */
    fun serviceRefused() {
        guiding = false
        mayGuide = false
        receive()
        notice(app.getString(R.string.nav_no_background))
    }

    /** the voice is given up when nothing is left that speaks, after its last words */
    private val quiet = Runnable {
        if (screens <= 0 && !guiding) {
            speech?.shutdown()
            speech = null
        }
    }

    // ---------------------------------------------------------------- GPS
    private class Fixed(val state: AppState, val arrived: Boolean, val noRoute: String?)

    /** a fix from the receiver: handed over to the driver thread, as on a device */
    override fun onFix(lon: Double, lat: Double, speed: Float, course: Float, timeMs: Long) {
        Driver.call({
            val r = Native.nFix(lon, lat, speed, course, timeMs)
            val s = AppState.read()
            // a route searched with this fix: only a failure is news, the voice tells the rest
            val failed = (r and (Native.FIX_REROUTED or Native.FIX_ROUTED)) != 0 && !s.haveRoute
            Fixed(s, (r and Native.FIX_ARRIVED) != 0, if (failed) Native.nErrText(s.routeErr) else null)
        }) { f ->
            val l = listener
            if (l != null) l.onFix(f.state, f.arrived, f.noRoute)
            else {
                if (f.arrived) arrivedAway = true
                state(f.state)
                if (f.noRoute != null) missed = app.getString(R.string.no_route, f.noRoute)
            }
        }
    }

    private const val REQ_NOTIFY = 2
    private const val TAIL_MS = 15_000L             // room for "You have arrived" after the route is gone
}
