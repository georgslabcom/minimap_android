package minimap.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.view.View
import android.widget.RemoteViews
import minimap.android.traffic.TrafficFeed

/**
 * Keeps the app running while there is a route, with the screen off or another app in
 * front: a foreground service of the kind "location", which Android asks for before it
 * delivers GPS fixes to an app that is not shown. Navigation starts and stops it; it does no
 * navigation itself. What it holds:
 *  - the notification Android wants for such a service: the next manoeuvre, drawn like the
 *    banner on the screen (res/layout/notification_nav*.xml)
 *  - the processor awake (a partial wake lock), so that fixes, the voice and the traffic
 *    round are on time while the screen is off
 *  - traffic running (TrafficFeed counts who started it)
 * The app swiped away from the recent apps ends the service and the process with it: the
 * route and the open maps are the process's.
 */
class NavService : Service() {
    private var wake: PowerManager.WakeLock? = null
    private var feeding = false
    private var shownKey = ""
    private var closing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.channel_navigation),
            NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        try {
            val n = build(Navigation.last)
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            else startForeground(ID, n)
        } catch (e: RuntimeException) {         // not allowed now (the app is not shown), or no permission
            Navigation.serviceRefused()
            stopSelf()
            return
        }
        wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "minimap:navigation").apply {
                setReferenceCounted(false)
                acquire(WAKE_MAX_MS)
            }
        TrafficFeed.start()
        feeding = true
        running = this
    }

    override fun onDestroy() {
        super.onDestroy()
        if (running === this) running = null
        if (feeding) TrafficFeed.stop()
        feeding = false
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        // after Android has finished with this service (it waits for the settings to be written)
        if (closing) Handler(Looper.getMainLooper()).post { Process.killProcess(Process.myPid()) }
    }

    /** the app was swiped away from the recent apps: the navigation ends, and the app with it */
    override fun onTaskRemoved(rootIntent: Intent?) {
        closing = true
        stopSelf()
    }

    private fun update(s: AppState, note: String?) {
        if (key(s, note) == shownKey) return
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(ID, build(s, note))
    }

    /** what the notification says, in one text: it is built again only when this changes */
    private fun key(s: AppState?, note: String?) = when {
        note != null -> note
        s == null -> ""
        hasManoeuvre(s) -> arrowOf(s) + "\n" + s.dist + "\n" + s.instr
        else -> line(s)
    }

    private fun line(s: AppState) = navLine(resources, s, Navigation.gpsDenied)

    /** The notification: closed, one line like the banner (arrow, distance, instruction);
     *  opened, the banner as on the screen. Without a manoeuvre (off the route, no fix) the
     *  line of the drive in its place; note: a text in its place (the goal is reached). */
    private fun build(s: AppState?, note: String? = null): Notification {
        val man = note == null && s != null && hasManoeuvre(s)
        val line = note ?: if (s != null) line(s) else getString(R.string.nav_running)
        val arrow = if (s != null && man) arrowOf(s) else ""
        val dist = if (s != null && man) s.dist else ""
        val text = if (s != null && man) s.instr else line
        shownKey = key(s, note)

        fun fill(layout: Int, arrowSp: Float) = RemoteViews(packageName, layout).apply {
            setImageViewBitmap(R.id.nArrow, arrowPicture(resources, arrow, arrowSp))
            setViewVisibility(R.id.nArrow, if (arrow.isEmpty()) View.GONE else View.VISIBLE)
            setTextViewText(R.id.nDist, dist)
            setViewVisibility(R.id.nDist, if (dist.isEmpty()) View.GONE else View.VISIBLE)
            setTextViewText(R.id.nText, text)
        }
        // a tap leads back to the screen: the one activity, as the launcher starts it
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_nav)
            .setColor(getColor(R.color.primary))
            .setContentTitle(if (dist.isEmpty()) text else "$dist · $text")     // for where the layouts are not shown
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(fill(R.layout.notification_nav, 30f))
            .setCustomBigContentView(fill(R.layout.notification_nav_big, 36f))
            .setContentIntent(open)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (Build.VERSION.SDK_INT >= 28) b.setCategory(Notification.CATEGORY_NAVIGATION)
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return b.build()
    }

    companion object {
        private const val CHANNEL = "navigation"
        private const val ID = 1
        private const val WAKE_MAX_MS = 24 * 3600_000L      // no drive is longer: a lock is never held for good

        private var running: NavService? = null

        /** the state of the core for the notification, if the service runs */
        fun show(s: AppState, note: String? = null) {
            running?.update(s, note)
        }
    }
}
