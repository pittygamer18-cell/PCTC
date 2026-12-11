package com.matthew.pctc

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.FingerprintGestureController
import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.KeyEvent
import android.widget.Toast
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * PCTC Helper (from NOVA Guard) — the optional "console lockdown helper".
 *  • Closes the pull-down notification panel the moment it opens.
 *  • Shows a small floating NOVA hex button inside games/apps; tap it to return to NOVA.
 *  • Swiping on the fingerprint sensor returns to NOVA (only on phones whose sensor reports swipes).
 *  • Lets NOVA put the screen to sleep or open the power menu.
 *  • Hold SELECT on the controller (anywhere, even in games) to save a screenshot to the NOVA album.
 * Settings live in the same SharedPreferences ("nova") as the launcher.
 */
class NovaGuardService : AccessibilityService() {

    companion object {
        @Volatile var instance: NovaGuardService? = null
        @Volatile var fingerprintAvailable = false
        private const val SYSTEM_UI = "com.android.systemui"
    }

    private val prefs by lazy { getSharedPreferences("nova", Context.MODE_PRIVATE) }
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var bubble: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var fpCallback: Any? = null
    private var topBlocker: View? = null

    // React immediately when NOVA's settings flip a switch.
    private val prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "guard_shade" -> main.post { updateTopBlocker() }
            "guard_bubble" -> main.post { if (!prefs.getBoolean("guard_bubble", true)) hideBubble() }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        setupFingerprint()
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
        updateTopBlocker()
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener)
        hideTopBlocker()
        hideBubble()
        instance = null
        super.onDestroy()
    }

    // ───────────── events ─────────────

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (e.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = e.packageName?.toString() ?: return
        val cls = e.className?.toString() ?: ""

        if (pkg == SYSTEM_UI) {
            if (prefs.getBoolean("guard_shade", true)) closeShade(e)
            return
        }
        if (pkg == packageName) {
            // Only react to NOVA's own screen, not to our floating button window.
            if (cls.contains("MainActivity")) hideBubble()
            return
        }
        if (isKeyboard(pkg)) return
        if (prefs.getBoolean("guard_bubble", true)) showBubble() else hideBubble()
    }

    private fun isKeyboard(pkg: String) =
        pkg.contains("inputmethod") || pkg.contains("keyboard") || pkg == "com.touchtype.swiftkey"

    private fun closeShade(e: AccessibilityEvent) {
        if (Build.VERSION.SDK_INT >= 31) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)
            // The panel can re-open on a long swipe; close it again shortly after.
            main.postDelayed({ performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE) }, 250)
        } else {
            // Older Android has no "close panel" action: press Back only when it's clearly the panel.
            val hint = (e.className?.toString() ?: "") + " " + (e.text?.joinToString(" ") ?: "")
            val h = hint.lowercase()
            if (h.contains("notification") || h.contains("shade") || h.contains("quick settings") || h.contains("panel")) {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
        }
    }

    // ───────────── top-edge blocker ─────────────
    // An invisible strip over the status bar that swallows touches, so a swipe down from the
    // top never reaches Android's pull-down panel. Works on every Android version.

    private fun updateTopBlocker() {
        if (prefs.getBoolean("guard_shade", true)) showTopBlocker() else hideTopBlocker()
    }

    @SuppressLint("ClickableViewAccessibility", "InternalInsetResource", "DiscouragedApi")
    private fun showTopBlocker() {
        if (topBlocker != null) return
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusH = if (resId > 0) resources.getDimensionPixelSize(resId) else dp(24f).toInt()
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            statusH + dp(10f).toInt(),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSPARENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0; y = 0
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val v = View(this)
        v.setBackgroundColor(Color.TRANSPARENT)
        v.setOnTouchListener { _, _ -> true } // eat every touch in the strip
        try {
            wm?.addView(v, params)
            topBlocker = v
        } catch (ignored: Exception) { }
    }

    private fun hideTopBlocker() {
        val v = topBlocker ?: return
        try { wm?.removeView(v) } catch (ignored: Exception) { }
        topBlocker = null
    }

    // ───────────── hold SELECT = screenshot ─────────────

    private val shotRunnable = Runnable { takeShot() }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        val e = event ?: return false
        if (e.keyCode == KeyEvent.KEYCODE_BUTTON_SELECT && prefs.getBoolean("guard_shot", true)) {
            when (e.action) {
                KeyEvent.ACTION_DOWN -> if (e.repeatCount == 0) {
                    main.removeCallbacks(shotRunnable)
                    main.postDelayed(shotRunnable, 700)
                }
                KeyEvent.ACTION_UP -> main.removeCallbacks(shotRunnable)
            }
        }
        return false // never swallow the button: the game still gets SELECT
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }

    private fun shotBuzz() {
        try {
            @Suppress("DEPRECATION")
            val v = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(60, 160))
            else @Suppress("DEPRECATION") v.vibrate(60)
        } catch (ignored: Exception) { }
    }

    private fun takeShot() {
        if (Build.VERSION.SDK_INT < 30) { toast("PCTC: screenshots need Android 11 or newer"); return }
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                    val hw = android.graphics.Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    val bmp = hw?.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                    result.hardwareBuffer.close()
                    if (bmp == null) { toast("PCTC: screenshot failed"); return }
                    val game = prefs.getString("now_playing", "") ?: ""
                    Thread {
                        try {
                            Screens.save(this@NovaGuardService, bmp, game)
                            shotBuzz()
                            toast("📸 Saved to PCTC album")
                        } catch (ex: Exception) { toast("PCTC: couldn't save screenshot") }
                    }.start()
                }
                override fun onFailure(errorCode: Int) { toast("PCTC: screenshot failed") }
            })
        } catch (ex: Exception) { toast("PCTC: screenshot failed") }
    }

    // ───────────── actions used by NOVA ─────────────

    fun goHome() = main.post { performGlobalAction(GLOBAL_ACTION_HOME) }

    fun sleepScreen(): Boolean =
        if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false

    fun powerMenu(): Boolean = performGlobalAction(GLOBAL_ACTION_POWER_DIALOG)

    // ───────────── fingerprint swipe → home ─────────────

    private fun setupFingerprint() {
        if (Build.VERSION.SDK_INT < 26) return
        try {
            val controller = fingerprintGestureController
            fingerprintAvailable = controller.isGestureDetectionAvailable
            val cb = object : FingerprintGestureController.FingerprintGestureCallback() {
                override fun onGestureDetected(gesture: Int) {
                    if (prefs.getBoolean("guard_fp", true)) goHome()
                }
                override fun onGestureDetectionAvailabilityChanged(available: Boolean) {
                    fingerprintAvailable = available
                }
            }
            controller.registerFingerprintGestureCallback(cb, main)
            fpCallback = cb
        } catch (ignored: Exception) {
            fingerprintAvailable = false
        }
    }

    // ───────────── floating NOVA button ─────────────

    private fun dp(v: Float) = v * resources.displayMetrics.density

    @SuppressLint("ClickableViewAccessibility")
    private fun showBubble() {
        if (bubble != null) return
        val size = dp(46f).toInt()
        val params = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("bubble_x", 0)
            y = prefs.getInt("bubble_y", dp(90f).toInt())
        }
        val view = HexButton(this)
        view.alpha = 0.55f

        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        view.setOnTouchListener { v, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY; startX = params.x; startY = params.y; moved = false
                    v.alpha = 1f; true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (abs(dx) > dp(6f) || abs(dy) > dp(6f)) moved = true
                    if (moved) {
                        params.x = (startX + dx).toInt().coerceAtLeast(0)
                        params.y = (startY + dy).toInt().coerceAtLeast(0)
                        try { wm?.updateViewLayout(v, params) } catch (ignored: Exception) { }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 0.55f
                    if (moved) {
                        // Snap to the nearest side edge and remember the spot.
                        val screenW = resources.displayMetrics.widthPixels
                        params.x = if (params.x + size / 2 < screenW / 2) 0 else screenW - size
                        try { wm?.updateViewLayout(v, params) } catch (ignored: Exception) { }
                        prefs.edit().putInt("bubble_x", params.x).putInt("bubble_y", params.y).apply()
                    } else if (ev.action == MotionEvent.ACTION_UP) {
                        goHome()
                    }
                    true
                }
                else -> false
            }
        }
        try {
            wm?.addView(view, params)
            bubble = view
            bubbleParams = params
        } catch (ignored: Exception) { }
    }

    private fun hideBubble() {
        val v = bubble ?: return
        try { wm?.removeView(v) } catch (ignored: Exception) { }
        bubble = null
        bubbleParams = null
    }

    /** A small glowing hexagon with "P" — matches the PCTC neon purple look. */
    private class HexButton(ctx: Context) : View(ctx) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#E607030F") }
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B44CFF"); style = Paint.Style.STROKE
            strokeWidth = ctx.resources.displayMetrics.density * 2f
            setShadowLayer(ctx.resources.displayMetrics.density * 4f, 0f, 0f, Color.parseColor("#B44CFF"))
        }
        private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#B44CFF"); textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        private val path = Path()

        init { setLayerType(LAYER_TYPE_SOFTWARE, null) }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val cx = w / 2; val cy = h / 2; val r = minOf(w, h) / 2 - stroke.strokeWidth * 2
            path.reset()
            for (i in 0 until 6) {
                val a = Math.toRadians((60 * i).toDouble())
                val px = cx + r * cos(a).toFloat(); val py = cy + r * sin(a).toFloat()
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            path.close()
            canvas.drawPath(path, fill)
            canvas.drawPath(path, stroke)
            text.textSize = r * 0.95f
            canvas.drawText("P", cx, cy - (text.descent() + text.ascent()) / 2, text)
        }
    }
}
