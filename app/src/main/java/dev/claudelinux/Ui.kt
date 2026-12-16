package dev.claudelinux

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ScrollView
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/** Tiny view-building helpers so every screen shares one look. */
object Ui {
    val BG = Color.parseColor("#0B0B0D")
    val SURFACE = Color.parseColor("#141417")
    val SURFACE2 = Color.parseColor("#1E1E22")
    val SURFACE3 = Color.parseColor("#28282D")
    val BORDER = Color.parseColor("#2A2A30")
    val ACCENT = Color.parseColor("#D97757")
    val ACCENT_SOFT = Color.parseColor("#26D97757")
    val TEXT = Color.parseColor("#F0F0F2")
    val DIM = Color.parseColor("#8E8E96")
    val OK = Color.parseColor("#6BCB77")
    val ERR = Color.parseColor("#FF6B6B")
    val WARN = Color.parseColor("#E8B04B")

    // Console window (same look as WanXiang's Matrix console)
    val TERM_BG = Color.parseColor("#101116")
    val TERM_BAR = Color.parseColor("#171B26")
    val TERM_BORDER = Color.parseColor("#272B36")
    val TERM_ACCENT = Color.parseColor("#EFA9A9")
    val TERM_DIM = Color.parseColor("#91949D")
    val KEY_BG = Color.parseColor("#2C2B29")
    val KEY_BORDER = Color.parseColor("#3D3A39")
    val KEY_DANGER = Color.parseColor("#93000A")
    val KEY_DANGER_TEXT = Color.parseColor("#FFDAD6")

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun round(color: Int, radiusDp: Int, c: Context, stroke: Int? = null) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(c, radiusDp).toFloat()
        if (stroke != null) setStroke(dp(c, 1), stroke)
    }

    fun ripple(base: Drawable): Drawable =
        RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), base, null)

    fun tap(v: View) { v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP) }

    fun text(c: Context, s: String, sp: Float = 14f, color: Int = TEXT, bold: Boolean = false) = TextView(c).apply {
        text = s; textSize = sp; setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun primary(c: Context, s: String, onClick: () -> Unit) = Button(c).apply {
        text = s; isAllCaps = false; textSize = 15f; setTextColor(Color.WHITE)
        setTypeface(typeface, Typeface.BOLD)
        background = ripple(round(ACCENT, 14, c)); stateListAnimator = null
        minHeight = dp(c, 48); minimumHeight = dp(c, 48)
        setPadding(dp(c, 20), dp(c, 10), dp(c, 20), dp(c, 10))
        setOnClickListener { tap(this); onClick() }
    }

    fun ghost(c: Context, s: String, onClick: () -> Unit) = Button(c).apply {
        text = s; isAllCaps = false; textSize = 14f; setTextColor(TEXT)
        background = ripple(round(SURFACE2, 14, c, BORDER)); stateListAnimator = null
        minHeight = dp(c, 48); minimumHeight = dp(c, 48)
        setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10))
        setOnClickListener { tap(this); onClick() }
    }

    fun cardBg(c: Context): Drawable = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(Color.parseColor("#1C1C21"), SURFACE)).apply { cornerRadius = dp(c, 20).toFloat(); setStroke(dp(c, 1), BORDER) }

    fun card(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        background = cardBg(c)
        setPadding(dp(c, 16), dp(c, 14), dp(c, 16), dp(c, 16))
    }

    /** A card whose children land in a body that can be folded away by tapping the header. Use it like a normal card. */
    class Fold(c: Context) : LinearLayout(c) {
        var body: LinearLayout? = null
        var arrow: TextView? = null
        var isOpen = true
        fun expand(o: Boolean) {
            isOpen = o
            body?.visibility = if (o) View.VISIBLE else View.GONE
            arrow?.text = if (o) "⌄" else "›"
        }
        override fun addView(child: View, index: Int, params: ViewGroup.LayoutParams) {
            val b = body
            if (b == null) super.addView(child, index, params) else b.addView(child, index, params)
        }
    }

    fun foldCard(c: Context, glyph: String, title: String, sub: String = "", open: Boolean = false): Fold {
        val f = Fold(c).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(c)
            setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 14))
        }
        val head = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL; isClickable = true
            background = ripple(round(Color.TRANSPARENT, 14, c))
            setPadding(dp(c, 2), dp(c, 2), dp(c, 2), dp(c, 2))
        }
        head.addView(TextView(c).apply {
            text = glyph; textSize = 16f; gravity = Gravity.CENTER; setTextColor(ACCENT)
            background = round(ACCENT_SOFT, 12, c)
        }, LinearLayout.LayoutParams(dp(c, 38), dp(c, 38)).apply { rightMargin = dp(c, 12) })
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(c, title, 16f, TEXT, true))
            if (sub.isNotEmpty()) addView(text(c, sub, 12f, DIM))
        }
        head.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        val arrow = text(c, "⌄", 22f, DIM)
        head.addView(arrow, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(c, 8) })
        f.arrow = arrow
        f.addView(head, lp())
        val body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        f.addView(body, lp())
        f.body = body
        head.setOnClickListener { tap(head); f.expand(!f.isOpen) }
        f.expand(open)
        return f
    }

    /** Big status banner at the top of a screen. */
    class Hero(val view: LinearLayout, val glyph: TextView, val title: TextView, val sub: TextView)

    fun hero(c: Context): Hero {
        val v = LinearLayout(c).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.parseColor("#40D97757"), Color.parseColor("#141417"))).apply {
                cornerRadius = dp(c, 22).toFloat(); setStroke(dp(c, 1), Color.parseColor("#55D97757"))
            }
            setPadding(dp(c, 16), dp(c, 16), dp(c, 16), dp(c, 16))
        }
        val g = TextView(c).apply {
            textSize = 22f; gravity = Gravity.CENTER; setTextColor(Color.WHITE); setTypeface(typeface, Typeface.BOLD)
            background = round(ACCENT, 26, c)
        }
        v.addView(g, LinearLayout.LayoutParams(dp(c, 52), dp(c, 52)).apply { rightMargin = dp(c, 14) })
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val t = text(c, "", 18f, TEXT, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        val s = text(c, "", 12.5f, DIM).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        col.addView(t); col.addView(s, lp(top = 3, c = c))
        v.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        return Hero(v, g, t, s)
    }

    fun chip(c: Context, label: String, selected: Boolean = false, mono: Boolean = false, onClick: () -> Unit) = TextView(c).apply {
        text = label; textSize = 12.5f; setTextColor(if (selected) Color.WHITE else TEXT)
        if (mono) setTypeface(Typeface.MONOSPACE)
        background = ripple(round(if (selected) ACCENT else SURFACE2, 16, c, if (selected) null else BORDER))
        gravity = Gravity.CENTER; minHeight = dp(c, 36)
        setSingleLine(true)
        setPadding(dp(c, 14), dp(c, 6), dp(c, 14), dp(c, 6))
        isClickable = true
        setOnClickListener { tap(this); onClick() }
    }

    fun divider(c: Context) = View(c).apply { setBackgroundColor(BORDER) }

    fun sectionTitle(c: Context, title: String, sub: String = "") = LinearLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(c, title, 16f, TEXT, true))
        if (sub.isNotEmpty()) addView(text(c, sub, 12f, DIM), lp(top = 2, c = c))
    }

    /** A standalone themed switch. */
    fun toggle(c: Context, checked: Boolean, onChange: (Boolean) -> Unit): Switch {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        return Switch(c).apply {
            isChecked = checked
            thumbTintList = ColorStateList(states, intArrayOf(ACCENT, DIM))
            trackTintList = ColorStateList(states, intArrayOf(Color.parseColor("#55D97757"), SURFACE2))
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
    }

    fun switchRow(c: Context, title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): Pair<LinearLayout, Switch> {
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(c, title, 14f, TEXT))
            if (sub.isNotEmpty()) addView(text(c, sub, 12f, DIM))
        }
        val sw = toggle(c, checked, onChange)
        row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(sw, LinearLayout.LayoutParams(-2, -2))
        return Pair(row, sw)
    }

    fun input(c: Context, value: String, hint: String, secret: Boolean = false, multiline: Boolean = false, plain: Boolean = false) = EditText(c).apply {
        setText(value); this.hint = hint; textSize = 14f
        setTextColor(TEXT); setHintTextColor(DIM)
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(SURFACE2, 12, c, ACCENT))
            addState(intArrayOf(), round(SURFACE2, 12, c, BORDER))
        }
        setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12))
        inputType = when {
            secret -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            plain -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        if (multiline) { minLines = 3; gravity = Gravity.TOP or Gravity.START }
    }

    fun lp(w: Int = -1, h: Int = -2, top: Int = 0, c: Context? = null) =
        LinearLayout.LayoutParams(w, h).apply { if (c != null) topMargin = dp(c, top) }

    /** Standard screen header: round back button, title and a one-line subtitle. Returns the header row and the subtitle view. */
    fun header(c: Context, title: String, sub: String = "", subColor: Int = DIM, onBack: () -> Unit): Pair<LinearLayout, TextView> {
        val row = LinearLayout(c).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(dp(c, 16), dp(c, 12), dp(c, 16), dp(c, 10)) }
        row.addView(TextView(c).apply {
            text = "←"; textSize = 20f; setTextColor(TEXT); gravity = Gravity.CENTER
            background = ripple(round(SURFACE2, 22, c, BORDER)); isClickable = true
            contentDescription = "Back"
            setOnClickListener { tap(this); onBack() }
        }, LinearLayout.LayoutParams(dp(c, 44), dp(c, 44)))
        val titles = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(text(c, title, 20f, TEXT, true).apply { maxLines = 1 })
        val subView = text(c, sub, 12f, subColor).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
        if (sub.isEmpty()) subView.visibility = View.GONE
        titles.addView(subView)
        row.addView(titles, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(c, 14) })
        return Pair(row, subView)
    }

    fun show(v: View, on: Boolean) { v.visibility = if (on) View.VISIBLE else View.GONE }

    // ---------- v3.3 additions ----------

    /** Small rounded label, e.g. "stdio", "http", "ON". */
    fun badge(c: Context, label: String, color: Int = DIM, filled: Boolean = false) = TextView(c).apply {
        text = label; textSize = 10.5f; setTextColor(if (filled) Color.WHITE else color)
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        background = round(if (filled) color else SURFACE3, 7, c)
        setPadding(dp(c, 7), dp(c, 2), dp(c, 7), dp(c, 2))
    }

    /** Small all-caps group label above a block of rows. */
    fun groupLabel(c: Context, t: String) = TextView(c).apply {
        text = t.uppercase(); textSize = 11f; setTextColor(DIM); letterSpacing = 0.08f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(c, 4), 0, 0, 0)
    }

    /** Tappable row: glyph, title, optional subtitle, optional chevron. */
    fun navRow(c: Context, glyph: String, title: String, sub: String = "", danger: Boolean = false, chevron: Boolean = false, onClick: () -> Unit) =
        LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = ripple(round(Color.TRANSPARENT, 14, c))
            setPadding(dp(c, 10), dp(c, 9), dp(c, 10), dp(c, 9)); minimumHeight = dp(c, 52)
            val g = TextView(c).apply {
                text = glyph; textSize = 16f; gravity = Gravity.CENTER
                setTextColor(if (danger) ERR else ACCENT)
                background = round(if (danger) Color.parseColor("#26FF6B6B") else ACCENT_SOFT, 12, c)
            }
            addView(g, LinearLayout.LayoutParams(dp(c, 36), dp(c, 36)).apply { rightMargin = dp(c, 12) })
            val col = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(c, title, 14.5f, if (danger) ERR else TEXT))
                if (sub.isNotEmpty()) addView(text(c, sub, 12f, DIM))
            }
            addView(col, LinearLayout.LayoutParams(0, -2, 1f))
            if (chevron) addView(text(c, "›", 20f, DIM))
            isClickable = true
            setOnClickListener { tap(this); onClick() }
        }

    /** Dark, rounded bottom sheet. `build` fills the content; call the given function to close it. */
    fun sheet(c: Context, title: String?, build: (LinearLayout, () -> Unit) -> Unit): Dialog {
        val d = Dialog(c, android.R.style.Theme_Material_Dialog_NoActionBar)
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            val r = dp(c, 24).toFloat()
            background = GradientDrawable().apply { setColor(SURFACE); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f); setStroke(dp(c, 1), BORDER) }
            setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 22))
        }
        val grab = View(c).apply { background = round(SURFACE3, 3, c) }
        box.addView(grab, LinearLayout.LayoutParams(dp(c, 40), dp(c, 5)).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(c, 10) })
        if (title != null) box.addView(text(c, title, 17f, TEXT, true).apply { setPadding(dp(c, 6), dp(c, 2), 0, dp(c, 8)) }, lp())
        build(box) { d.dismiss() }
        val sv = ScrollView(c).apply { isVerticalScrollBarEnabled = false; addView(box, ViewGroup.LayoutParams(-1, -2)) }
        d.setContentView(sv)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.6f)
            setWindowAnimations(android.R.style.Animation_InputMethod)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return d
    }

    /** Centered rounded dialog with a content view and up to three buttons. Buttons never auto-close; call dismiss yourself. */
    class Btn(val label: String, val primary: Boolean = false, val danger: Boolean = false, val act: (Dialog) -> Unit)

    fun modal(c: Context, title: String, content: View, vararg buttons: Btn): Dialog {
        val d = Dialog(c, android.R.style.Theme_Material_Dialog_NoActionBar)
        val box = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            background = round(SURFACE, 22, c, BORDER)
            setPadding(dp(c, 18), dp(c, 18), dp(c, 18), dp(c, 14))
        }
        box.addView(text(c, title, 18f, TEXT, true), lp())
        val sv = ScrollView(c).apply { addView(content, ViewGroup.LayoutParams(-1, -2)) }
        box.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = dp(c, 12) })
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL }
        for (bt in buttons) {
            val b = TextView(c).apply {
                text = bt.label; textSize = 14f; gravity = Gravity.CENTER
                setTextColor(if (bt.primary || bt.danger) Color.WHITE else if (bt.label == "Delete") ERR else TEXT)
                setTypeface(typeface, Typeface.BOLD)
                background = ripple(round(if (bt.danger) ERR else if (bt.primary) ACCENT else Color.TRANSPARENT, 12, c))
                minHeight = dp(c, 44); minWidth = dp(c, 64)
                setPadding(dp(c, 16), dp(c, 10), dp(c, 16), dp(c, 10))
                isClickable = true
                setOnClickListener { tap(this); bt.act(d) }
            }
            row.addView(b, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = dp(c, 6) })
        }
        box.addView(row, lp(top = 12, c = c))
        d.setContentView(box)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(minOf((c.resources.displayMetrics.widthPixels * 0.92f).toInt(), dp(c, 460)), WindowManager.LayoutParams.WRAP_CONTENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        return d
    }

    /** Simple yes/no confirmation in the app's own style. */
    fun confirm(c: Context, title: String, msg: String, yes: String, danger: Boolean = false, onYes: () -> Unit) {
        val body = text(c, msg, 14f, DIM).apply { setLineSpacing(0f, 1.15f) }
        modal(c, title, body,
            Btn("Cancel") { d -> d.dismiss() },
            Btn(yes, primary = !danger, danger = danger) { d -> d.dismiss(); onYes() }
        ).show()
    }

    /** Segmented selector: one chip per option, exactly one selected. */
    fun segmented(c: Context, options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit): LinearLayout {
        val row = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        fun render(sel: String) {
            row.removeAllViews()
            options.forEach { (id, label) ->
                row.addView(chip(c, label, selected = id == sel) { render(id); onPick(id) },
                    LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(c, 8) })
            }
        }
        render(selected)
        return row
    }

    // ---------- v4.0: dropdowns with no default ----------

    /** One choice in a dropdown. [sub] is a short explanation shown under the label in the list. */
    class Opt(val id: String, val label: String, val sub: String = "")

    /**
     * A field that looks like an input and opens a list of choices when tapped.
     * It starts empty ("Select…") unless [initial] is given, so nothing is ever chosen for the user.
     */
    class Dropdown(
        private val ctx: Context,
        private val title: String,
        private val options: List<Opt>,
        private val placeholder: String,
        initial: String?,
        private val onPick: (String) -> Unit
    ) : LinearLayout(ctx) {
        var value: String? = initial?.takeIf { id -> options.any { it.id == id } }
            private set
        private var invalid = false
        private val valueView = Ui.text(ctx, "", 14.5f, Ui.TEXT).apply {
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        private val chevron = Ui.text(ctx, "⌄", 20f, Ui.DIM)

        init {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            minimumHeight = Ui.dp(ctx, 50)
            setPadding(Ui.dp(ctx, 14), Ui.dp(ctx, 8), Ui.dp(ctx, 12), Ui.dp(ctx, 8))
            isClickable = true; isFocusable = true
            addView(valueView, LinearLayout.LayoutParams(0, -2, 1f))
            addView(chevron, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = Ui.dp(ctx, 8) })
            setOnClickListener { Ui.tap(this); showChoices() }
            refresh()
        }

        private fun labelOf(id: String?) = options.firstOrNull { it.id == id }?.label

        private fun refresh() {
            val l = labelOf(value)
            valueView.text = l ?: placeholder
            valueView.setTextColor(if (l != null) Ui.TEXT else Ui.DIM)
            background = Ui.ripple(Ui.round(Ui.SURFACE2, 12, ctx, if (invalid) Ui.ERR else Ui.BORDER))
            contentDescription = title + ": " + (l ?: "not selected")
        }

        /** Sets the value from code without calling onPick. Pass null to clear it. */
        fun select(id: String?) {
            value = id?.takeIf { x -> options.any { it.id == x } }
            refresh()
        }

        /** Red outline for "you must choose something here". */
        fun flagMissing(on: Boolean) { invalid = on; refresh() }

        private fun showChoices() {
            Ui.sheet(ctx, title) { box, close ->
                for (o in options) {
                    val sel = o.id == value
                    val row = Ui.navRow(ctx, if (sel) "✓" else "", o.label, o.sub) { close(); pick(o.id) }
                    if (sel) row.background = Ui.ripple(Ui.round(Ui.ACCENT_SOFT, 14, ctx))
                    box.addView(row, Ui.lp())
                }
            }.show()
        }

        private fun pick(id: String) {
            value = id; invalid = false; refresh(); onPick(id)
        }
    }

    fun dropdown(c: Context, title: String, options: List<Opt>, selected: String?, placeholder: String = "Select…",
                 onPick: (String) -> Unit) = Dropdown(c, title, options, placeholder, selected, onPick)

    /** A labelled yes/no dropdown for settings that used to be switches. [cur] null = nothing chosen yet. */
    fun boolRow(c: Context, title: String, sub: String, cur: Boolean?, yes: Opt, no: Opt, onPick: (Boolean) -> Unit): Pair<LinearLayout, Dropdown> {
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(c, title, 14f, TEXT))
        if (sub.isNotEmpty()) col.addView(text(c, sub, 12f, DIM).apply { setLineSpacing(0f, 1.1f) }, lp(top = 2, c = c))
        val dd = dropdown(c, title, listOf(yes, no), when (cur) { true -> yes.id; false -> no.id; null -> null }) { onPick(it == yes.id) }
        col.addView(dd, lp(top = 8, c = c))
        return Pair(col, dd)
    }

    @Suppress("unused")
    fun clear(): Drawable = ColorDrawable(Color.TRANSPARENT)
}
