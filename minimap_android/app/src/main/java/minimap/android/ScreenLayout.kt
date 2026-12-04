package minimap.android

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import kotlin.math.min

/**
 * The screen (the root of activity_main.xml): the map, and over it the cards, the round
 * buttons and the menu. This says where they lie, for the size the screen has:
 *
 *   upright   the cards from edge to edge, the buttons under the address card at the right
 *             edge, the menu there too, over the buttons
 *   sideways  the cards on the left half only. The right half stays free: for the position
 *             on the map (MapView.anchorX), with the buttons at its top, and for the menu,
 *             which fills it
 *
 * All of them keep away from the system bars (the insets) by the same distance as from each
 * other. Everything is set while the screen is measured, so that a turned screen is right
 * with its first picture.
 */
class ScreenLayout(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private lateinit var topPanel: View     // the address card's container
    private lateinit var bottomPanel: View  // the container of the card below
    private lateinit var buttons: View      // the round buttons' column
    private lateinit var menuCard: View
    private val inset = Rect()              // the system bars at the four edges
    private val dp = resources.displayMetrics.density
    private val pad = (PAD_DP * dp).toInt()

    override fun onFinishInflate() {
        super.onFinishInflate()
        topPanel = findViewById(R.id.top)
        bottomPanel = findViewById(R.id.bottomPanel)
        buttons = findViewById(R.id.buttons)
        menuCard = findViewById(R.id.menuCard)
    }

    @Suppress("DEPRECATION")                // the system bars' sizes, by their names before API 30
    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        inset.set(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
            insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        requestLayout()
        super.onApplyWindowInsets(insets)
        return insets
    }

    override fun onMeasure(wSpec: Int, hSpec: Int) {
        val w = MeasureSpec.getSize(wSpec)
        val h = MeasureSpec.getSize(hSpec)
        val sideways = isSideways(w, h)
        val atLeft = pad + inset.left             // where the cards begin and end at the four edges
        val atRight = pad + inset.right
        val atTop = pad + inset.top
        val atBottom = pad + inset.bottom

        // the cards: sideways they end at the middle, half a distance before it
        val cardsEnd = if (sideways) pad / 2 else atRight
        setWidth(topPanel, if (sideways) w / 2 else ViewGroup.LayoutParams.MATCH_PARENT)
        setWidth(bottomPanel, if (sideways) w / 2 else ViewGroup.LayoutParams.MATCH_PARENT)
        topPanel.setPadding(atLeft, atTop, cardsEnd, pad)
        bottomPanel.setPadding(atLeft, pad, cardsEnd, atBottom)

        // the buttons: upright under the address card, whose height is needed for that
        measureChildWithMargins(topPanel, wSpec, 0, hSpec, 0)
        val underCard = topPanel.measuredHeight - pad + (BUTTON_GAP_DP * dp).toInt()
        buttons.setPadding(0, if (sideways) atTop else underCard, atRight, 0)

        // the menu: sideways the free half. Upright where the buttons are, no wider than a
        // phone; with too little room there (a small screen) from the top
        val lp = menuCard.layoutParams as LayoutParams
        val menuWidth = if (sideways) w / 2 - pad / 2 - atRight
            else min(w - atLeft - atRight, (MENU_MAX_WIDTH_DP * dp).toInt())
        val menuLeft = if (sideways) 0 else atLeft
        val menuTop = if (!sideways && h - underCard - atBottom >= MENU_MIN_ROOM_DP * dp) underCard else atTop
        if (lp.width != menuWidth || lp.leftMargin != menuLeft || lp.topMargin != menuTop ||
            lp.rightMargin != atRight || lp.bottomMargin != atBottom) {
            lp.width = menuWidth
            lp.setMargins(menuLeft, menuTop, atRight, atBottom)
            menuCard.layoutParams = lp
        }
        super.onMeasure(wSpec, hSpec)
    }

    private fun setWidth(v: View, width: Int) {
        val lp = v.layoutParams
        if (lp.width == width) return
        lp.width = width
        v.layoutParams = lp
    }

    companion object {
        /** a screen wider than high: the phone is held sideways */
        fun isSideways(width: Int, height: Int) = width > height

        private const val PAD_DP = 8                // between the cards, and to the edges
        private const val BUTTON_GAP_DP = 12        // above a round button, as between them (activity_main.xml)
        private const val MENU_MAX_WIDTH_DP = 400
        private const val MENU_MIN_ROOM_DP = 320    // six lines and a title: less room under the address card is too little
    }
}
