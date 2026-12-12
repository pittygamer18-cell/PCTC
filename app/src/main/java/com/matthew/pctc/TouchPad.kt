package com.matthew.pctc

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * PCTC's on-screen controller for the built-in emulator: D-pad, stick, face buttons, shoulders,
 * START / SELECT and the pause chip, drawn in the player's HUD colors.
 * Touches that miss every control go to the game itself (the DS touch screen).
 *
 * Buttons send RetroPad keys: A = right, B = bottom, X = top, Y = left.
 */
@SuppressLint("ViewConstructor")
class TouchPad(
    ctx: Context,
    private val layout: String,
    private val accent: Int,
    private val accent2: Int,
    private val out: Output,
) : View(ctx) {

    interface Output {
        fun key(keyCode: Int, down: Boolean)
        fun dpad(x: Float, y: Float)
        fun stick(right: Boolean, x: Float, y: Float)
        fun pause()
        fun screenTouch(ev: MotionEvent)
    }

    /** False = only the pause chip shows (a controller is in use); the game screen still takes touches. */
    var controlsVisible = true
        set(v) { if (field != v) { field = v; releaseAll(); invalidate(); updateExclusion() } }

    private enum class Kind { BUTTON, PILL, DPAD, STICK, PAUSE }

    private class Ctl(val kind: Kind, val label: String, val key: Int = 0, val group: Int = 0, val right: Boolean = false) {
        var cx = 0f; var cy = 0f; var r = 0f; var w = 0f; var h = 0f
        var holders = 0              // pointers holding this control
        var dx = 0f; var dy = 0f     // D-pad / stick position
        val pressed get() = holders > 0
        fun dist(x: Float, y: Float): Float = when (kind) {
            Kind.PILL, Kind.PAUSE -> maxOf(abs(x - cx) - w / 2, abs(y - cy) - h / 2, 0f)
            else -> maxOf(hypot(x - cx, y - cy) - r, 0f)
        }
        fun size() = if (kind == Kind.PILL || kind == Kind.PAUSE) minOf(w, h) else r
    }

    private val controls = ArrayList<Ctl>()
    private val pauseChip = Ctl(Kind.PAUSE, "❚❚")
    private val owner = HashMap<Int, Ctl>()
    private var screenPointer = -1
    private var screenDownTime = 0L

    // N64 C buttons are the right stick: these fake key codes are folded into stick values.
    private val cUp = -1; private val cDown = -2; private val cLeft = -3; private val cRight = -4
    private val cHeld = HashMap<Int, Int>()

    init {
        isClickable = true
        build()
    }

    // ───────────────────────── layout ─────────────────────────

    private fun build() {
        controls.clear()
        val ka = KeyEvent.KEYCODE_BUTTON_A; val kb = KeyEvent.KEYCODE_BUTTON_B
        val kx = KeyEvent.KEYCODE_BUTTON_X; val ky = KeyEvent.KEYCODE_BUTTON_Y
        val face = 1; val cGroup = 2
        fun btn(label: String, key: Int, group: Int = face) = controls.add(Ctl(Kind.BUTTON, label, key, group))
        fun pill(label: String, key: Int) = controls.add(Ctl(Kind.PILL, label, key))
        when (layout) {
            "gb", "gba" -> {
                controls.add(Ctl(Kind.DPAD, "dpad"))
                btn("B", kb); btn("A", ka)
                if (layout == "gba") { pill("L", KeyEvent.KEYCODE_BUTTON_L1); pill("R", KeyEvent.KEYCODE_BUTTON_R1) }
                pill("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT); pill("START", KeyEvent.KEYCODE_BUTTON_START)
            }
            "n64" -> {
                controls.add(Ctl(Kind.STICK, "stick"))
                controls.add(Ctl(Kind.DPAD, "dpad2"))
                btn("A", kb); btn("B", ky)
                btn("▲", cUp, cGroup); btn("▼", cDown, cGroup); btn("◀", cLeft, cGroup); btn("▶", cRight, cGroup)
                pill("L", KeyEvent.KEYCODE_BUTTON_L1); pill("Z", KeyEvent.KEYCODE_BUTTON_L2); pill("R", KeyEvent.KEYCODE_BUTTON_R1)
                pill("START", KeyEvent.KEYCODE_BUTTON_START)
            }
            "psp", "ps1" -> {
                controls.add(Ctl(Kind.DPAD, "dpad"))
                if (layout == "psp") controls.add(Ctl(Kind.STICK, "stick2"))
                btn("○", ka); btn("✕", kb); btn("□", ky); btn("△", kx)
                pill(if (layout == "ps1") "L1" else "L", KeyEvent.KEYCODE_BUTTON_L1)
                pill(if (layout == "ps1") "R1" else "R", KeyEvent.KEYCODE_BUTTON_R1)
                if (layout == "ps1") { pill("L2", KeyEvent.KEYCODE_BUTTON_L2); pill("R2", KeyEvent.KEYCODE_BUTTON_R2) }
                pill("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT); pill("START", KeyEvent.KEYCODE_BUTTON_START)
            }
            else -> { // "nds" and anything new: a full SNES-style pad
                controls.add(Ctl(Kind.DPAD, "dpad"))
                btn("A", ka); btn("B", kb); btn("X", kx); btn("Y", ky)
                pill("L", KeyEvent.KEYCODE_BUTTON_L1); pill("R", KeyEvent.KEYCODE_BUTTON_R1)
                pill("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT); pill("START", KeyEvent.KEYCODE_BUTTON_START)
            }
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        place(w.toFloat(), h.toFloat())
        updateExclusion()
    }

    /** Positions are in units of the screen height, measured from the nearest side edge. */
    private fun place(w: Float, h: Float) {
        val u = minOf(h, w / 1.6f)
        fun lx(d: Float) = d * u
        fun rx(d: Float) = w - d * u
        val faceX = rx(0.27f); val faceY = h * 0.58f
        val off = 0.125f * u; val br = 0.075f * u
        for (c in controls) {
            when {
                c.kind == Kind.DPAD && c.label == "dpad" -> { c.cx = lx(0.27f); c.cy = h * 0.58f; c.r = 0.17f * u }
                c.kind == Kind.DPAD -> { c.cx = lx(0.52f); c.cy = h * 0.86f; c.r = 0.10f * u }            // N64's small D-pad
                c.kind == Kind.STICK && c.label == "stick" -> { c.cx = lx(0.27f); c.cy = h * 0.58f; c.r = 0.16f * u }
                c.kind == Kind.STICK -> { c.cx = lx(0.52f); c.cy = h * 0.86f; c.r = 0.10f * u }           // PSP's nub
                c.kind == Kind.BUTTON && c.group == 2 -> {                                                // N64 C buttons
                    val cx = rx(0.50f); val cy = h * 0.84f; val o = 0.075f * u
                    c.r = 0.045f * u
                    when (c.key) { cUp -> { c.cx = cx; c.cy = cy - o }; cDown -> { c.cx = cx; c.cy = cy + o }
                        cLeft -> { c.cx = cx - o; c.cy = cy }; else -> { c.cx = cx + o; c.cy = cy } }
                }
                c.kind == Kind.BUTTON -> {
                    c.r = br
                    when (layout) {
                        "gb", "gba" -> if (c.label == "A") { c.cx = faceX + 0.08f * u; c.cy = faceY - 0.05f * u } else { c.cx = faceX - 0.08f * u; c.cy = faceY + 0.05f * u }
                        "n64" -> if (c.label == "A") { c.cx = faceX + 0.02f * u; c.cy = faceY + 0.06f * u; c.r = 0.085f * u } else { c.cx = faceX - 0.13f * u; c.cy = faceY - 0.05f * u }
                        else -> when (c.key) {
                            KeyEvent.KEYCODE_BUTTON_A -> { c.cx = faceX + off; c.cy = faceY }
                            KeyEvent.KEYCODE_BUTTON_B -> { c.cx = faceX; c.cy = faceY + off }
                            KeyEvent.KEYCODE_BUTTON_X -> { c.cx = faceX; c.cy = faceY - off }
                            else -> { c.cx = faceX - off; c.cy = faceY }
                        }
                    }
                }
                c.kind == Kind.PILL -> {
                    c.w = 0.20f * u; c.h = 0.085f * u
                    when (c.key) {
                        KeyEvent.KEYCODE_BUTTON_L1 -> { c.cx = lx(0.15f); c.cy = h * 0.10f }
                        KeyEvent.KEYCODE_BUTTON_R1 -> { c.cx = rx(0.15f); c.cy = h * 0.10f }
                        KeyEvent.KEYCODE_BUTTON_L2 -> { c.cx = lx(0.39f); c.cy = h * 0.10f; if (layout == "n64") { c.w = 0.24f * u; c.h = 0.10f * u } }
                        KeyEvent.KEYCODE_BUTTON_R2 -> { c.cx = rx(0.39f); c.cy = h * 0.10f }
                        KeyEvent.KEYCODE_BUTTON_SELECT -> { c.cx = lx(0.16f); c.cy = h * 0.92f; c.w = 0.17f * u; c.h = 0.07f * u }
                        else -> { c.cx = rx(0.16f); c.cy = h * 0.92f; c.w = 0.17f * u; c.h = 0.07f * u }   // START
                    }
                }
            }
        }
        pauseChip.w = 0.15f * u; pauseChip.h = 0.075f * u
        pauseChip.cx = w / 2f; pauseChip.cy = 0.055f * u
    }

    /** Keeps Android's back-swipe from firing when a thumb slides off the D-pad or the buttons. */
    private fun updateExclusion() {
        if (Build.VERSION.SDK_INT < 29 || width == 0) return
        if (!controlsVisible) { systemGestureExclusionRects = emptyList(); return }
        val band = (200 * resources.displayMetrics.density).toInt().coerceAtMost(height)
        val top = (height * 0.58f - band / 2f).toInt().coerceIn(0, height - band)
        val side = (width * 0.30f).toInt()
        systemGestureExclusionRects = listOf(Rect(0, top, side, top + band), Rect(width - side, top, width, top + band))
    }

    // ───────────────────────── drawing ─────────────────────────

    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f * dp }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }
    private val rect = RectF()

    private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    private fun style(pressed: Boolean, alt: Boolean = false) {
        val c = if (alt) accent2 else accent
        fill.color = withAlpha(c, if (pressed) 0x99 else 0x26)
        stroke.color = withAlpha(c, if (pressed) 0xFF else 0x8C)
        text.color = if (pressed) Color.WHITE else withAlpha(c, 0xD9)
        if (Build.VERSION.SDK_INT >= 28) stroke.setShadowLayer(if (pressed) 10f * dp else 4f * dp, 0f, 0f, c) else stroke.clearShadowLayer()
    }

    override fun onDraw(canvas: Canvas) {
        drawPause(canvas)
        if (!controlsVisible) return
        for (c in controls) when (c.kind) {
            Kind.DPAD -> drawDpad(canvas, c)
            Kind.STICK -> drawStick(canvas, c)
            Kind.BUTTON -> {
                style(c.pressed, c.group == 2)
                canvas.drawCircle(c.cx, c.cy, c.r, fill)
                canvas.drawCircle(c.cx, c.cy, c.r, stroke)
                text.textSize = c.r * (if (c.label.length > 1) 0.7f else 0.95f)
                canvas.drawText(c.label, c.cx, c.cy - (text.descent() + text.ascent()) / 2, text)
            }
            Kind.PILL -> {
                style(c.pressed)
                rect.set(c.cx - c.w / 2, c.cy - c.h / 2, c.cx + c.w / 2, c.cy + c.h / 2)
                val rr = c.h / 2
                canvas.drawRoundRect(rect, rr, rr, fill)
                canvas.drawRoundRect(rect, rr, rr, stroke)
                text.textSize = c.h * 0.5f
                canvas.drawText(c.label, c.cx, c.cy - (text.descent() + text.ascent()) / 2, text)
            }
            Kind.PAUSE -> Unit
        }
    }

    private fun drawPause(canvas: Canvas) {
        val c = pauseChip
        style(c.pressed)
        if (!c.pressed) { fill.color = withAlpha(accent, 0x1A); stroke.color = withAlpha(accent, 0x66) }
        rect.set(c.cx - c.w / 2, c.cy - c.h / 2, c.cx + c.w / 2, c.cy + c.h / 2)
        canvas.drawRoundRect(rect, c.h / 2, c.h / 2, fill)
        canvas.drawRoundRect(rect, c.h / 2, c.h / 2, stroke)
        text.textSize = c.h * 0.48f
        canvas.drawText(c.label, c.cx, c.cy - (text.descent() + text.ascent()) / 2, text)
    }

    private fun drawDpad(canvas: Canvas, c: Ctl) {
        val arm = c.r * 0.36f
        val dirs = listOf(Triple(0f, -1f, c.dy < 0), Triple(0f, 1f, c.dy > 0), Triple(-1f, 0f, c.dx < 0), Triple(1f, 0f, c.dx > 0))
        for ((x, y, on) in dirs) {
            style(on)
            val cx = c.cx + x * c.r * 0.5f; val cy = c.cy + y * c.r * 0.5f
            val hw = if (x == 0f) arm / 2 else c.r * 0.5f
            val hh = if (y == 0f) arm / 2 else c.r * 0.5f
            rect.set(cx - hw, cy - hh, cx + hw, cy + hh)
            canvas.drawRoundRect(rect, arm * 0.25f, arm * 0.25f, fill)
            canvas.drawRoundRect(rect, arm * 0.25f, arm * 0.25f, stroke)
            // arrow tip
            text.textSize = arm * 0.7f
            val g = when { y < 0 -> "▲"; y > 0 -> "▼"; x < 0 -> "◀"; else -> "▶" }
            canvas.drawText(g, c.cx + x * c.r * 0.68f, c.cy + y * c.r * 0.68f - (text.descent() + text.ascent()) / 2, text)
        }
        style(false)
        canvas.drawCircle(c.cx, c.cy, arm * 0.28f, stroke)
    }

    private fun drawStick(canvas: Canvas, c: Ctl) {
        style(false)
        canvas.drawCircle(c.cx, c.cy, c.r, fill)
        canvas.drawCircle(c.cx, c.cy, c.r, stroke)
        style(c.pressed)
        val kx = c.cx + c.dx * c.r * 0.55f; val ky = c.cy + c.dy * c.r * 0.55f
        canvas.drawCircle(kx, ky, c.r * 0.45f, fill)
        canvas.drawCircle(kx, ky, c.r * 0.45f, stroke)
    }

    // ───────────────────────── touch ─────────────────────────

    private fun find(x: Float, y: Float): Ctl? {
        if (pauseChip.dist(x, y) <= 6f * dp) return pauseChip
        if (!controlsVisible) return null
        var best: Ctl? = null; var bestD = Float.MAX_VALUE
        for (c in controls) {
            val slop = c.size() * (if (c.kind == Kind.DPAD || c.kind == Kind.STICK) 0.45f else 0.3f)
            val d = c.dist(x, y)
            if (d <= slop && d < bestD) { best = c; bestD = d }
        }
        return best
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex; val id = e.getPointerId(i); val x = e.getX(i); val y = e.getY(i)
                val c = find(x, y)
                if (c != null) { owner[id] = c; press(c, x, y) }
                else if (screenPointer == -1) {
                    screenPointer = id; screenDownTime = SystemClock.uptimeMillis()
                    forward(MotionEvent.ACTION_DOWN, x, y)
                }
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val id = e.getPointerId(i); val x = e.getX(i); val y = e.getY(i)
                owner[id]?.let { move(id, it, x, y) }
                if (id == screenPointer) forward(MotionEvent.ACTION_MOVE, x, y)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex; val id = e.getPointerId(i)
                owner.remove(id)?.let { release(it, fire = true) }
                if (id == screenPointer) { forward(MotionEvent.ACTION_UP, e.getX(i), e.getY(i)); screenPointer = -1 }
            }
            MotionEvent.ACTION_CANCEL -> {
                releaseAll()
                if (screenPointer != -1) { forward(MotionEvent.ACTION_UP, -1f, -1f); screenPointer = -1 }
            }
        }
        return true
    }

    private fun forward(action: Int, x: Float, y: Float) {
        val ev = MotionEvent.obtain(screenDownTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try { out.screenTouch(ev) } finally { ev.recycle() }
    }

    private fun tick() = performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)

    private fun press(c: Ctl, x: Float, y: Float) {
        c.holders++
        when (c.kind) {
            Kind.PAUSE -> invalidate()
            Kind.DPAD -> { aimDpad(c, x, y); invalidate() }
            Kind.STICK -> { aimStick(c, x, y) }
            else -> {
                if (c.holders == 1) { sendKey(c, true); tick() }
                invalidate()
            }
        }
    }

    private fun move(id: Int, c: Ctl, x: Float, y: Float) {
        when (c.kind) {
            Kind.DPAD -> aimDpad(c, x, y)
            Kind.STICK -> aimStick(c, x, y)
            Kind.BUTTON -> {
                // Slide between face buttons without lifting your thumb.
                val n = find(x, y)
                if (n != null && n !== c && n.kind == Kind.BUTTON && n.group == c.group) {
                    release(c, fire = false)
                    owner[id] = n
                    press(n, x, y)
                }
            }
            else -> Unit
        }
    }

    private fun release(c: Ctl, fire: Boolean) {
        if (c.holders <= 0) return
        c.holders--
        if (c.holders > 0) return
        when (c.kind) {
            Kind.PAUSE -> if (fire) out.pause()
            Kind.DPAD -> { c.dx = 0f; c.dy = 0f; out.dpad(0f, 0f) }
            Kind.STICK -> { c.dx = 0f; c.dy = 0f; out.stick(false, 0f, 0f) }
            else -> sendKey(c, false)
        }
        invalidate()
    }

    fun releaseAll() {
        owner.clear()
        for (c in controls + pauseChip) if (c.holders > 0) { c.holders = 1; release(c, fire = false) }
        cHeld.clear()
    }

    private fun sendKey(c: Ctl, down: Boolean) {
        if (c.key < 0) {           // N64 C button → right stick
            if (down) cHeld[c.key] = 1 else cHeld.remove(c.key)
            val x = (if (cHeld.containsKey(cRight)) 1f else 0f) - (if (cHeld.containsKey(cLeft)) 1f else 0f)
            val y = (if (cHeld.containsKey(cDown)) 1f else 0f) - (if (cHeld.containsKey(cUp)) 1f else 0f)
            out.stick(true, x, y)
        } else out.key(c.key, down)
    }

    private fun aimDpad(c: Ctl, x: Float, y: Float) {
        val vx = x - c.cx; val vy = y - c.cy
        var nx = 0f; var ny = 0f
        if (hypot(vx, vy) > c.r * 0.22f) {
            val sector = ((atan2(vy, vx) / (PI / 4)).roundToInt() + 8) % 8   // 0 = right, 2 = down, 4 = left, 6 = up
            nx = when (sector) { 0, 1, 7 -> 1f; 3, 4, 5 -> -1f; else -> 0f }
            ny = when (sector) { 1, 2, 3 -> 1f; 5, 6, 7 -> -1f; else -> 0f }
        }
        if (nx != c.dx || ny != c.dy) {
            c.dx = nx; c.dy = ny
            out.dpad(nx, ny)
            if (nx != 0f || ny != 0f) tick()
            invalidate()
        }
    }

    private fun aimStick(c: Ctl, x: Float, y: Float) {
        var vx = (x - c.cx) / c.r; var vy = (y - c.cy) / c.r
        val len = hypot(vx, vy)
        if (len > 1f) { vx /= len; vy /= len }
        if (len < 0.12f) { vx = 0f; vy = 0f }
        c.dx = vx; c.dy = vy
        out.stick(false, vx, vy)
        invalidate()
    }
}
