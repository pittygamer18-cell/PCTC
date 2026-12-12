package com.matthew.pctc

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The in-game pause menu of the built-in emulator, in PCTC's neon HUD style.
 * Controller: ↑ ↓ pick, ← → change, A select, B resume. Touch: tap a row.
 */
@SuppressLint("ViewConstructor")
class GameMenu(ctx: Context, private val accent: Int, private val accent2: Int) : FrameLayout(ctx) {

    class Item(
        val label: String,
        val value: () -> String = { "" },
        val change: ((Int) -> Unit)? = null,   // ← / → (−1 / +1); tap = +1
        val select: (() -> Unit)? = null,
        val danger: Boolean = false,
    )

    enum class Nav { UP, DOWN, LEFT, RIGHT, OK, BACK }

    var onClose: (() -> Unit)? = null
    val isOpen get() = visibility == View.VISIBLE

    private val dp = resources.displayMetrics.density
    private val font = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    /** The panel never grows taller than 92% of the screen; the item list scrolls instead. */
    private class Panel(ctx: Context) : LinearLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val maxH = (resources.displayMetrics.heightPixels * 0.92f).toInt()
            val size = MeasureSpec.getSize(heightMeasureSpec)
            val limit = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) maxH else minOf(size, maxH)
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST))
        }
    }

    private val panel = Panel(ctx)
    private val titleView = TextView(ctx)
    private val subView = TextView(ctx)
    private val list = LinearLayout(ctx)
    private val scroll = ScrollView(ctx)
    private val hint = TextView(ctx)
    private var items: List<Item> = emptyList()
    private val rows = ArrayList<TextView>()
    private var sel = 0

    init {
        visibility = View.GONE
        setBackgroundColor(Color.argb(0xB3, 0, 0, 0))
        isClickable = true   // swallow taps behind the menu

        panel.orientation = LinearLayout.VERTICAL
        panel.background = GradientDrawable().apply {
            setColor(Color.argb(0xF2, 8, 5, 18))
            setStroke((2 * dp).toInt(), accent)
            cornerRadius = 10 * dp
        }
        val pad = (18 * dp).toInt()
        panel.setPadding(pad, pad, pad, (12 * dp).toInt())

        titleView.apply {
            setTextColor(accent); typeface = font; setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            letterSpacing = 0.08f; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setShadowLayer(8 * dp, 0f, 0f, accent)
        }
        subView.apply {
            setTextColor(accent2); typeface = font; setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            letterSpacing = 0.12f; setPadding(0, (2 * dp).toInt(), 0, (12 * dp).toInt())
        }
        list.orientation = LinearLayout.VERTICAL
        scroll.isVerticalScrollBarEnabled = false
        scroll.addView(list)
        hint.apply {
            setTextColor(Color.argb(0x99, 255, 255, 255)); typeface = font; setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            letterSpacing = 0.1f; setPadding(0, (10 * dp).toInt(), 0, 0); gravity = Gravity.CENTER
        }
        panel.addView(titleView)
        panel.addView(subView)
        panel.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        panel.addView(hint)

        addView(panel, LayoutParams((440 * dp).toInt(), LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        setOnClickListener { close() }   // tap outside the panel = resume
        panel.isClickable = true
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val lp = panel.layoutParams as LayoutParams
        val want = minOf((440 * dp).toInt(), (w * 0.9f).toInt())
        if (lp.width != want) { lp.width = want; post { panel.layoutParams = lp } }
    }

    fun setHeader(title: String, sub: String) { titleView.text = title.uppercase(); subView.text = sub.uppercase() }
    fun setHint(text: String) { hint.text = text }

    fun open(newItems: List<Item>) {
        items = newItems
        sel = 0
        list.removeAllViews(); rows.clear()
        for ((i, it) in items.withIndex()) {
            val tv = TextView(context).apply {
                typeface = font; setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); letterSpacing = 0.06f
                val p = (10 * dp).toInt()
                setPadding((14 * dp).toInt(), p, (14 * dp).toInt(), p)
                maxLines = 1
                setOnTouchListener { v, ev ->
                    if (ev.action == MotionEvent.ACTION_UP) {
                        sel = i; refresh()
                        // Tapping the ◀ value ▶ end of a row changes it; the rest of the row selects it.
                        val sideways = items[i].change != null && (items[i].select == null || ev.x > v.width * 0.6f)
                        activate(+1, sideways)
                    }
                    true
                }
            }
            val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            lp.topMargin = (4 * dp).toInt()
            list.addView(tv, lp)
            rows.add(tv)
        }
        visibility = View.VISIBLE
        refresh()
        requestLayout()
    }

    fun close() {
        if (!isOpen) return
        visibility = View.GONE
        onClose?.invoke()
    }

    fun refresh() {
        for ((i, tv) in rows.withIndex()) {
            val it = items[i]
            val on = i == sel
            val v = it.value()
            val color = if (it.danger) Color.parseColor("#FF5C8A") else accent
            tv.text = if (v.isEmpty()) it.label.uppercase() else "${it.label.uppercase()}    ${if (it.change != null) "◀ $v ▶" else v}"
            tv.setTextColor(if (on) Color.WHITE else Color.argb(0xD9, Color.red(color), Color.green(color), Color.blue(color)))
            tv.background = GradientDrawable().apply {
                cornerRadius = 6 * dp
                if (on) { setColor(Color.argb(0x55, Color.red(color), Color.green(color), Color.blue(color))); setStroke((2 * dp).toInt(), color) }
                else { setColor(Color.argb(0x14, 255, 255, 255)); setStroke((1 * dp).toInt(), Color.argb(0x33, Color.red(color), Color.green(color), Color.blue(color))) }
            }
        }
        rows.getOrNull(sel)?.let { row -> scroll.post { scroll.smoothScrollTo(0, maxOf(0, row.top - (24 * dp).toInt())) } }
    }

    fun nav(n: Nav) {
        if (!isOpen || items.isEmpty()) return
        when (n) {
            Nav.UP -> { sel = (sel - 1 + items.size) % items.size; refresh() }
            Nav.DOWN -> { sel = (sel + 1) % items.size; refresh() }
            Nav.LEFT -> activate(-1, sideways = true)
            Nav.RIGHT -> activate(+1, sideways = true)
            Nav.OK -> activate(+1, sideways = false)
            Nav.BACK -> close()
        }
    }

    private fun activate(dir: Int, sideways: Boolean) {
        val it = items.getOrNull(sel) ?: return
        if (it.change != null && (sideways || it.select == null)) { it.change.invoke(dir); refresh(); return }
        if (sideways) return
        it.select?.invoke()
        if (isOpen) refresh()
    }
}
