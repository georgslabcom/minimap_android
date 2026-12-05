package minimap.android

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * The card of the menu (menuLayer in activity_main.xml): a card like the others of the
 * screen, which shows one page at a time. Where it lies is ScreenLayout's. Everything the menu has to show is a page of it;
 * nothing opens a window of its own. A page is built from the lines below (switch, opens,
 * choice, action, note, field); what the pages are is in Menu.kt, MapsPage.kt and
 * TrafficPage.kt.
 */
class MenuCard(private val act: Activity) {
    private val layer: View = act.findViewById(R.id.menuLayer)
    private val card: View = act.findViewById(R.id.menuCard)
    private val rows: LinearLayout = act.findViewById(R.id.menuRows)
    private val root: View = act.findViewById(R.id.root)
    // the round buttons: the card lies over them, and its round corner would let one show
    private val buttons: View = act.findViewById(R.id.buttons)

    private var title: String? = null           // of the page shown; null = the first page
    private var goBack: (() -> Unit)? = null    // where its title line and the back key lead
    private var locked = false                  // the page shows work that must end first: it cannot be left

    /** A page sets this while it is built, to store what was typed on it: called once, when
     *  the page is left (another page, or the menu closes). */
    var onLeave: (() -> Unit)? = null

    /** The phone is locked and the app is shown over its lock screen: the menu is closed and
     *  no page is shown, whoever asks for one (the end of an import, a start held back). */
    var blocked = false
        set(v) {
            field = v
            if (v && isOpen) hide()
        }

    init {
        card.clipToOutline = true               // a pressed line stays inside the round corners
        layer.setOnClickListener { if (!locked) hide() }    // a tap beside the card
    }

    val isOpen get() = layer.visibility == View.VISIBLE

    fun hide() {
        leave()
        layer.visibility = View.GONE
        buttons.visibility = View.VISIBLE
        rows.removeAllViews()
        title = null
        goBack = null
        locked = false
    }

    /** the back key: to the page before, from the first page the menu closes; false = it was not open */
    fun back(): Boolean {
        if (!isOpen) return false
        val to = goBack
        if (locked) return true
        if (to != null) to() else hide()
        return true
    }

    /**
     * Shows a page, and opens the menu for it if it is closed. title: its first line, which
     * leads to the page 'before' (as the back key does); null for the first page of the
     * menu. entries: its lines, in their order. The same page again (after a choice on it)
     * stays where it was scrolled to.
     */
    fun page(title: String?, before: (() -> Unit)?, entries: MenuCard.() -> Unit) {
        leave()
        if (blocked) return
        val again = isOpen && title == this.title
        if (!isOpen) {
            buttons.visibility = View.INVISIBLE
            layer.visibility = View.VISIBLE
        }
        rows.removeAllViews()
        if (!again) card.scrollTo(0, 0)
        this.title = title
        goBack = before
        locked = false
        if (title != null) row(R.layout.menu_row).apply {
            text = title
            setTypeface(typeface, Typeface.BOLD)
            if (before != null) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_back, 0, 0, 0)
                setOnClickListener { before() }
            }
        }
        entries()
    }

    /** a page for work that must end first (an import): no way back, no closing, until
     *  another page is shown. With giveUp it has one line, named giveUpText, that ends the
     *  waiting: work that depends on another app must not lock the menu for good. */
    fun busy(title: String, text: String, giveUpText: String? = null, giveUp: (() -> Unit)? = null) {
        page(title, null) {
            note(text)
            if (giveUpText != null && giveUp != null) action(giveUpText, run = giveUp)
        }
        locked = true
    }

    // ---------------------------------------------------------------- the lines of a page
    /** on or off; acts at once */
    fun switch(title: Int, on: Boolean, set: (Boolean) -> Unit) {
        (row(R.layout.menu_switch) as Switch).apply {
            setText(title)
            isChecked = on
            setOnCheckedChangeListener { _, v -> set(v) }
        }
    }

    /** leads to another page; detail: a second, smaller line under the text */
    fun opens(text: String, detail: String? = null, open: () -> Unit) {
        row(R.layout.menu_row).apply {
            this.text = withDetail(text, detail)
            setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_chevron, 0)
            setOnClickListener { open() }
        }
    }

    /** one of several of which one is chosen (it has the tick); pick shows the page again */
    fun choice(text: String, chosen: Boolean, pick: () -> Unit) {
        row(R.layout.menu_row).apply {
            this.text = text
            if (chosen) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0)
                compoundDrawableTintList = ColorStateList.valueOf(act.getColor(R.color.primary))
            }
            setOnClickListener { pick() }
        }
    }

    /** does something; warn: something that cannot be undone, in the colour of an error;
     *  detail: a second, smaller line under the text */
    fun action(text: String, warn: Boolean = false, detail: String? = null, run: () -> Unit) {
        row(R.layout.menu_row).apply {
            this.text = withDetail(text, detail)
            if (warn) setTextColor(act.getColor(R.color.error))
            setOnClickListener { run() }
        }
    }

    /** a text that only says something */
    fun note(text: String) {
        row(R.layout.menu_note).text = text
    }

    /** a text to type; the page reads it in its onLeave, or when one of its lines is tapped.
     *  focus: the keyboard opens for it at once */
    fun field(hint: String, text: String, focus: Boolean = false): EditText =
        (row(R.layout.menu_field) as EditText).apply {
            this.hint = hint
            setText(text)
            if (focus) post {
                if (isAttachedToWindow && requestFocus())
                    (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, 0)
            }
        }

    private fun withDetail(text: String, detail: String?): CharSequence =
        if (detail == null) text else SpannableString("$text\n$detail").apply {
            setSpan(RelativeSizeSpan(0.85f), text.length + 1, length, 0)
            setSpan(ForegroundColorSpan(act.getColor(R.color.on_surface_variant)), text.length + 1, length, 0)
        }

    private fun row(layout: Int): TextView =
        (act.layoutInflater.inflate(layout, rows, false) as TextView).also { rows.addView(it) }

    // ---------------------------------------------------------------- the card
    /** the page shown is left: it stores what was typed, and a field on it gives up the
     *  keyboard and the focus (to the root: no address field takes it unasked) */
    private fun leave() {
        val stored = onLeave
        onLeave = null
        stored?.invoke()
        if (rows.hasFocus()) {
            root.requestFocus()
            (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(root.windowToken, 0)
        }
    }
}
