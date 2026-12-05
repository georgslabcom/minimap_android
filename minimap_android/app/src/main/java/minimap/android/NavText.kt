package minimap.android

import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.TypedValue
import java.util.Locale

/**
 * The drive in words and signs, as the screen and the notification both show it: the arrow
 * of the next manoeuvre, and the one line about the drive or the position.
 */

/** the vehicle is on the route, and there is a manoeuvre to show */
fun hasManoeuvre(s: AppState) = s.haveProg && (s.progFlags and Native.NAV_ON_ROUTE) != 0 && s.instr.isNotEmpty()

/** the arrow of a manoeuvre (roundabouts: anticlockwise, as driven on the right) */
fun arrowOf(s: AppState): String {
    if ((s.progFlags and Native.NAV_ARRIVED) != 0) return "⚑"
    val left = s.nextSide < 0
    return when (s.nextType) {
        Native.MAN_ARRIVE -> "⚑"
        Native.MAN_TURN_SLIGHT, Native.MAN_KEEP -> if (left) "↖" else "↗"
        Native.MAN_TURN -> if (left) "←" else "→"
        Native.MAN_TURN_SHARP -> if (left) "↙" else "↘"
        Native.MAN_EXIT -> if (left) "↖" else "↗"
        Native.MAN_JOIN, Native.MAN_NAME -> "↑"
        Native.MAN_ROUNDABOUT, Native.MAN_ROUNDABOUT_EXIT ->
            "↺" + if (s.nextExit > 0) s.nextExit.toString() else ""
        else -> ""
    }
}

/**
 * An arrow (arrowOf) as a picture that is exactly as large as what is drawn of it. Shown as
 * a text, an arrow does not stand in the middle of its line: a font puts "←" at the height
 * of a minus sign, below the middle. The picture is centred by the view instead. White: the
 * view gives it its colour (android:tint), and makes it smaller if it is wider than its
 * place (a roundabout's arrow with the number of its exit). sizeSp: the size of the text it
 * is drawn with.
 */
fun arrowPicture(r: Resources, arrow: String, sizeSp: Float): Bitmap? {
    if (arrow.isEmpty()) return null
    val px = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, r.displayMetrics)
    return arrowPictures.getOrPut("$arrow $px") {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = -1
            textSize = px
            typeface = Typeface.DEFAULT_BOLD
        }
        val ink = Rect()
        p.getTextBounds(arrow, 0, arrow.length, ink)
        val edge = 2                            // room for the soft edge of the lines
        Bitmap.createBitmap(ink.width().coerceAtLeast(1) + 2 * edge, ink.height().coerceAtLeast(1) + 2 * edge,
            Bitmap.Config.ARGB_8888).also {
            Canvas(it).drawText(arrow, (edge - ink.left).toFloat(), (edge - ink.top).toFloat(), p)
        }
    }
}

/** the few arrows there are, in the sizes they are shown in (main thread only) */
private val arrowPictures = HashMap<String, Bitmap>()

/** the line of the drive: what is left of the route, or where the vehicle is, or why not */
fun navLine(r: Resources, s: AppState, gpsDenied: Boolean): String = when {
    s.haveProg && (s.progFlags and Native.NAV_ARRIVED) != 0 -> r.getString(R.string.nav_arrived)
    s.haveProg && (s.progFlags and Native.NAV_ON_ROUTE) != 0 -> {
        val km = s.leftM / 1000
        val min = (if (s.leftSTraffic >= 0) s.leftSTraffic else s.leftS) / 60
        val road = s.road.ifEmpty { s.posName }
        if (road.isEmpty()) String.format(Locale.US, r.getString(R.string.nav_left), km, min)
        else String.format(Locale.US, r.getString(R.string.nav_left_on), km, min, road)
    }
    s.haveProg && (s.progFlags and Native.NAV_OFF_ROUTE) != 0 ->
        String.format(Locale.US, r.getString(R.string.nav_left_route), s.distM)
    s.haveProg -> String.format(Locale.US, r.getString(R.string.nav_not_on_route), s.distM)
    gpsDenied -> r.getString(R.string.gps_no_permission)
    !s.haveFix -> r.getString(R.string.gps_waiting)
    s.posOk -> r.getString(R.string.gps_on_road, s.posName.ifEmpty { r.getString(R.string.road_unnamed) })
    else -> r.getString(R.string.gps_no_road)
}
