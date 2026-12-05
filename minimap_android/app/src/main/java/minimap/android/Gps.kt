package minimap.android

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.SystemClock

/**
 * The GPS receiver (platform LocationManager), on while the app is in the foreground: asks
 * for the permission, and hands every fix on. All on the main thread.
 */
class Gps(private val act: Activity, private val listener: Listener, private val notice: (String) -> Unit) :
    LocationListener {
    interface Listener {
        /** speed in m/s and course in degrees, -1 = not known; time: ms since the device started */
        fun onFix(lon: Double, lat: Double, speed: Float, course: Float, timeMs: Long)
        /** the user refused the permission for the location */
        fun onLocationDenied()
    }

    /** the permission was refused: it is not asked for again in this run */
    var denied = false
        private set
    private var listening = false

    fun start() {
        if (listening) return
        if (act.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            if (!denied)
                act.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
            return
        }
        denied = false
        val lm = act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) notice(act.getString(R.string.location_off))
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, act.mainLooper)
            listening = true
        } catch (e: SecurityException) {
            notice(act.getString(R.string.location_no_permission))
        } catch (e: IllegalArgumentException) {
            notice(act.getString(R.string.location_no_gps))
        }
    }

    fun stop() {
        if (!listening) return
        (act.getSystemService(Context.LOCATION_SERVICE) as LocationManager).removeUpdates(this)
        listening = false
    }

    /** the activity's onRequestPermissionsResult */
    fun onPermissionResult(requestCode: Int, grantResults: IntArray) {
        if (requestCode != REQ_LOCATION) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) start()
        else {
            denied = true
            notice(act.getString(R.string.location_needed))
            listener.onLocationDenied()
        }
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
