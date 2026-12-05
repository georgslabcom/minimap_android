package minimap.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock

/**
 * The GPS receiver (platform LocationManager) and its permission. It belongs to the process,
 * not to a screen: Navigation switches it on and off. Every fix is handed on, on the main
 * thread.
 */
class Gps(private val ctx: Context, private val listener: Listener, private val notice: (String) -> Unit) :
    LocationListener {
    interface Listener {
        /** speed in m/s and course in degrees, -1 = not known; time: ms since the device started */
        fun onFix(lon: Double, lat: Double, speed: Float, course: Float, timeMs: Long)
    }

    /** the permission was refused: it is not asked for again in this run */
    var denied = false
        private set
    private var listening = false

    fun permitted() =
        ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** asks for the permission if it is missing; the answer goes to onPermissionResult */
    fun ask(act: Activity) {
        if (!permitted() && !denied)
            act.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
    }

    /** the activity's onRequestPermissionsResult: true = granted, false = refused, null = not ours */
    fun onPermissionResult(requestCode: Int, grantResults: IntArray): Boolean? {
        if (requestCode != REQ_LOCATION) return null
        denied = !(grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
        return !denied
    }

    /** without the permission nothing happens */
    fun start() {
        if (listening || !permitted()) return
        denied = false
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) notice(ctx.getString(R.string.location_off))
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            listening = true
        } catch (e: SecurityException) {
            notice(ctx.getString(R.string.location_no_permission))
        } catch (e: IllegalArgumentException) {
            notice(ctx.getString(R.string.location_no_gps))
        }
    }

    fun stop() {
        if (!listening) return
        (ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        listening = false
    }

    override fun onLocationChanged(loc: Location) {
        val speed = if (loc.hasSpeed()) loc.speed else -1f
        // a direction the receiver itself rates as poor (standing still) is not used
        val course = if (loc.hasBearing() && !(loc.hasBearingAccuracy() && loc.bearingAccuracyDegrees > 45f))
            loc.bearing else -1f
        // the time since the device started, not the clock's: the native part counts seconds
        // with it (the offer of a new route), and a clock can be set, also backwards
        // (a provider that does not say when its fix was taken: now)
        val at = if (loc.elapsedRealtimeNanos > 0) loc.elapsedRealtimeNanos / 1_000_000 else SystemClock.elapsedRealtime()
        listener.onFix(loc.longitude, loc.latitude, speed, course, at)
    }

    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {}

    companion object {
        private const val REQ_LOCATION = 1
    }
}
