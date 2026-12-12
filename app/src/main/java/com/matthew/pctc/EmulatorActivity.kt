package com.matthew.pctc

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.RumbleEvent
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.Variable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.util.Date
import kotlin.math.abs
import kotlin.math.hypot

/**
 * PCTC's built-in emulator screen. Runs one game with a bundled libretro core (LibretroDroid),
 * in its own ":game" process so a core crash can never take PCTC down with it.
 *
 * Controller: play as normal · SELECT + START (or the controller's Home button) = menu.
 * Touch: on-screen pad, ❚❚ at the top = menu. Phone Back = menu.
 * Saves (SRAM) are written when you leave and every 30 s; leaving also makes a resume point.
 */
class EmulatorActivity : ComponentActivity(), TouchPad.Output, InputManager.InputDeviceListener {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var root: FrameLayout
    private lateinit var pad: TouchPad
    private lateinit var menu: GameMenu
    private lateinit var loading: LinearLayout
    private lateinit var loadingTop: TextView
    private lateinit var loadingSub: TextView
    private lateinit var toastView: TextView
    private var retro: GLRetroView? = null

    private lateinit var sysId: String
    private lateinit var sys: JSONObject
    private lateinit var builtin: JSONObject
    private lateinit var romUri: Uri
    private var gameName = "Game"
    private var gameBase = "game"
    private var ext = ""
    private var accent = Color.parseColor("#B44CFF")
    private var accent2 = Color.parseColor("#00E5FF")
    private var swapAB = false
    private var prompts = "xbox"

    @Volatile private var ready = false
    @Volatile private var saving = false
    private var quitting = false
    private var errorShown = false
    private var slot = 1
    private var ffOn = false
    private var lastSram: ByteArray? = null

    private val inputManager by lazy { getSystemService(InputManager::class.java) }

    // Settings are read on every button press, so keep them in memory; changes are written straight back.
    private var cfg = JSONObject()
    private fun setting(key: String): String = cfg.optString(key, BuiltIn.DEFAULTS[key] ?: "")
    private fun setSetting(key: String, value: String) { cfg.put(key, value); setSetting(key, value) }

    // ───────────────────────── start ─────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        sysId = intent.getStringExtra(BuiltIn.EXTRA_SYSTEM) ?: ""
        romUri = Uri.parse(intent.getStringExtra(BuiltIn.EXTRA_URI) ?: "")
        gameName = intent.getStringExtra(BuiltIn.EXTRA_NAME)?.takeIf { it.isNotBlank() } ?: "Game"
        ext = intent.getStringExtra(BuiltIn.EXTRA_EXT) ?: ""
        parseColor(intent.getStringExtra(BuiltIn.EXTRA_ACCENT))?.let { accent = it }
        parseColor(intent.getStringExtra(BuiltIn.EXTRA_ACCENT2))?.let { accent2 = it }
        swapAB = intent.getBooleanExtra(BuiltIn.EXTRA_SWAP_AB, false)
        prompts = intent.getStringExtra(BuiltIn.EXTRA_PROMPTS) ?: "xbox"
        cfg = BuiltIn.settings(this)

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(root)
        hideSystemBars()

        val systems = try { JSONArray(assets.open("systems.json").bufferedReader().use { it.readText() }) } catch (e: Exception) { JSONArray() }
        var found: JSONObject? = null
        for (i in 0 until systems.length()) if (systems.getJSONObject(i).optString("id") == sysId) found = systems.getJSONObject(i)
        val b = BuiltIn.config(found)
        buildLoading()
        if (found == null || b == null || romUri.toString().isEmpty()) { fail("Nothing to play — go back and pick a game."); return }
        sys = found
        builtin = b
        gameBase = (BuiltIn.fileName(this, romUri)?.substringBeforeLast('.') ?: gameName).replace(Regex("""[\\/:*?"<>|]"""), "_")

        pad = TouchPad(this, padLayout(), accent, accent2, this)
        root.addView(pad, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        pad.controlsVisible = wantTouchControls()
        loading.bringToFront()

        menu = GameMenu(this, accent, accent2).apply { onClose = { resumeEmulation() } }
        root.addView(menu, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        toastView = TextView(this).apply {
            setTextColor(Color.WHITE); typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); letterSpacing = 0.08f
            val p = (10 * dp()).toInt(); setPadding(p * 2, p, p * 2, p)
            background = GradientDrawable().apply { setColor(Color.argb(0xE6, 8, 5, 18)); setStroke((2 * dp()).toInt(), accent); cornerRadius = 8 * dp() }
            visibility = View.GONE
        }
        root.addView(toastView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (40 * dp()).toInt() })

        inputManager?.registerInputDeviceListener(this, main)
        lifecycleScope.launch { start() }
    }

    private suspend fun start() {
        val core = builtin.getString("core")
        val coreFile = BuiltIn.coreFile(this, core)
        if (coreFile == null) {
            fail("The built-in ${builtin.optString("name", core)} isn't available for this phone's processor (${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"}).\nPick an emulator app in PCTC › Settings › Emulators.")
            return
        }
        val source = try {
            withContext(Dispatchers.IO) {
                if (core == "ppsspp") BuiltIn.ensurePpssppAssets(this@EmulatorActivity)
                RomLoader.prepare(this@EmulatorActivity, romUri, ext, builtin) { p -> main.post { loadingSub.text = "COPYING GAME · ${(p * 100).toInt()}%" } }
            }
        } catch (e: RomLoader.LoadException) {
            fail(e.message ?: "Couldn't open the game."); return
        } catch (e: Exception) {
            fail("Couldn't open the game file. Check the folder is still linked in PCTC."); return
        }
        if (isFinishing) return
        loadingSub.text = "STARTING ${builtin.optString("name", core).uppercase()}"

        val sram = withContext(Dispatchers.IO) { sramFile().takeIf { it.exists() }?.readBytes() }
        lastSram = sram
        val data = GLRetroViewData(this).apply {
            coreFilePath = coreFile.absolutePath
            when (source) {
                is RomLoader.Source.Path -> gameFilePath = source.file.absolutePath
                is RomLoader.Source.Virtual -> gameVirtualFiles = source.files
            }
            systemDirectory = BuiltIn.systemDir(this@EmulatorActivity).absolutePath
            savesDirectory = BuiltIn.savesDir(this@EmulatorActivity, sysId).absolutePath
            variables = coreVariables()
            saveRAMState = sram
            shader = shaderFor(setting("filter"))
            rumbleEventsEnabled = setting("rumble") != "off"
            preferLowLatencyAudio = true
        }

        val view = GLRetroView(this, data)
        view.isFocusable = false
        view.isFocusableInTouchMode = false
        retro = view
        root.addView(view, 0, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        lifecycle.addObserver(view)

        lifecycleScope.launch { view.getGLRetroErrors().collect { onRetroError(it) } }
        lifecycleScope.launch { view.getRumbleEvents().collect { rumble(it) } }
        lifecycleScope.launch {
            view.getGLRetroEvents().filterIsInstance<GLRetroView.GLRetroEvents.FrameRendered>().first()
            onFirstFrame()
        }
    }

    private suspend fun onFirstFrame() {
        val view = retro ?: return
        var resumed = false
        if (setting("resume") != "off") {
            val f = stateFile("auto")
            if (f.exists()) resumed = withContext(Dispatchers.IO) { try { view.unserializeState(f.readBytes()) } catch (e: Exception) { false } }
        }
        ready = true
        loading.animate().alpha(0f).setDuration(250).withEndAction { loading.visibility = View.GONE }.start()
        val how = if (pad.controlsVisible) "TAP ❚❚ FOR THE MENU" else "SELECT + START FOR THE MENU"
        toast(if (resumed) "RESUMED WHERE YOU LEFT OFF · $how" else how, 3500)
        // Keep the in-game save safe even if the phone dies mid-game.
        lifecycleScope.launch {
            while (true) {
                delay(30_000)
                if (ready && !quitting) withContext(Dispatchers.IO) { saveSram() }
            }
        }
    }

    // ───────────────────────── leaving ─────────────────────────

    override fun onPause() {
        super.onPause()
        if (ready && !quitting) { saveSram(); saveState("auto") }
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        // The lifecycle restarts drawing after this; a menu that was open must keep the game paused.
        main.post { if (::menu.isInitialized && menu.isOpen) pauseEmulation() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        inputManager?.unregisterInputDeviceListener(this)
        super.onDestroy()
    }

    private fun quit() {
        if (quitting) return
        quitting = true
        if (::menu.isInitialized && menu.isOpen) menu.visibility = View.GONE
        lifecycleScope.launch {
            if (ready) withContext(Dispatchers.IO) { saveSram(); saveState("auto") }
            finishAndRemoveTask()
            // Cores don't always unload cleanly: a fresh process for every game is the safe way.
            main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 400)
        }
    }

    // ───────────────────────── saves ─────────────────────────

    private fun sramFile() = File(BuiltIn.savesDir(this, sysId), "$gameBase.srm")
    private fun stateFile(slot: String) = File(BuiltIn.statesDir(this, sysId), "$gameBase.$slot.state")

    @Synchronized private fun saveSram() {
        val view = retro ?: return
        try {
            val bytes = view.serializeSRAM()
            if (bytes.isEmpty() || lastSram?.contentEquals(bytes) == true) return
            writeAtomic(sramFile(), bytes)
            lastSram = bytes
        } catch (ignored: Exception) { }
    }

    @Synchronized private fun saveState(slot: String): Boolean {
        val view = retro ?: return false
        return try {
            val bytes = view.serializeState()
            if (bytes.isEmpty()) false else { writeAtomic(stateFile(slot), bytes); true }
        } catch (e: Exception) { false }
    }

    private fun writeAtomic(f: File, bytes: ByteArray) {
        f.parentFile?.mkdirs()
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(f)) { f.writeBytes(bytes); tmp.delete() }
    }

    private fun slotLabel(): String {
        val f = stateFile(slot.toString())
        val whenSaved = if (f.exists()) DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(f.lastModified())) else "EMPTY"
        return "SLOT $slot · $whenSaved"
    }

    // ───────────────────────── core setup ─────────────────────────

    private fun padLayout(): String {
        val p = builtin.optString("pad", sysId)
        return if (p == "gba" && (ext == "gb" || ext == "gbc")) "gb" else p
    }

    private fun coreVariables(): Array<Variable> {
        val list = ArrayList<Variable>()
        builtin.optJSONObject("vars")?.let { v -> for (k in v.keys()) list.add(Variable(k, v.getString(k))) }
        dsLayoutVar()?.let { list.removeAll { v -> v.key == it.key }; list.add(it) }
        return list.toTypedArray()
    }

    /** DS screens: stacked leaves room for the on-screen pad; side by side is bigger with a controller. */
    private fun dsLayoutVar(): Variable? {
        if (builtin.optString("core") != "melonds") return null
        val pick = when (setting("dsLayout")) {
            "stacked" -> "top-bottom"
            "side" -> "left-right"
            else -> if (::pad.isInitialized && pad.controlsVisible) "top-bottom" else "left-right"
        }
        return Variable("melonds_screen_layout1", pick)
    }

    private fun shaderFor(filter: String): ShaderConfig = when (filter) {
        "sharp" -> ShaderConfig.Sharp
        "smooth" -> ShaderConfig.Default
        "crt" -> ShaderConfig.CRT
        "lcd" -> ShaderConfig.LCD
        else -> if (builtin.optBoolean("smooth", false)) ShaderConfig.Default else ShaderConfig.Sharp
    }

    // ───────────────────────── touch controls ─────────────────────────

    private fun padConnected(): Boolean {
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            if (d.isVirtual) continue
            val s = d.sources
            if ((s and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (s and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) return true
        }
        return false
    }

    private fun wantTouchControls(): Boolean = when (setting("touch")) {
        "on" -> true
        "off" -> false
        else -> !padConnected()
    }

    private fun applyTouchControls() {
        val want = wantTouchControls()
        if (pad.controlsVisible == want) return
        pad.controlsVisible = want
        if (setting("dsLayout") == "auto") dsLayoutVar()?.let { v -> retro?.updateVariables(v) }
    }

    override fun onInputDeviceAdded(deviceId: Int) = applyTouchControls()
    override fun onInputDeviceRemoved(deviceId: Int) = applyTouchControls()
    override fun onInputDeviceChanged(deviceId: Int) = applyTouchControls()

    // TouchPad.Output
    override fun key(keyCode: Int, down: Boolean) {
        if (!ready || menu.isOpen) return
        retro?.sendKeyEvent(if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, keyCode, 0)
    }
    override fun dpad(x: Float, y: Float) { if (ready) retro?.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, x, y, 0) }
    override fun stick(right: Boolean, x: Float, y: Float) {
        if (ready) retro?.sendMotionEvent(if (right) GLRetroView.MOTION_SOURCE_ANALOG_RIGHT else GLRetroView.MOTION_SOURCE_ANALOG_LEFT, x, y, 0)
    }
    override fun pause() { if (errorShown) quit() else openMenu() }
    override fun screenTouch(ev: MotionEvent) {
        if (errorShown) { if (ev.action == MotionEvent.ACTION_UP) quit(); return }
        if (ready && !menu.isOpen) retro?.onTouchEvent(ev)
    }

    // ───────────────────────── controller ─────────────────────────

    private val gamepadKeys = setOf(
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT,
        KeyEvent.KEYCODE_DPAD_UP_LEFT, KeyEvent.KEYCODE_DPAD_UP_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN_LEFT, KeyEvent.KEYCODE_DPAD_DOWN_RIGHT,
        KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_BUTTON_Y,
        KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_R2,
        KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_THUMBR, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_SELECT,
    )

    /** Android names buttons by Xbox position (A = bottom); the RetroPad's A is the right button. */
    private fun toRetro(kc: Int) = when (kc) {
        KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B
        KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
        KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y
        KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
        else -> kc
    }

    private fun isPad(source: Int) =
        (source and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD || (source and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK

    private fun portOf(dev: InputDevice?): Int {
        val n = dev?.controllerNumber ?: 0
        return if (n > 0) (n - 1).coerceAtMost(3) else 0
    }

    private var startHeld = false
    private var selectHeld = false

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        var kc = e.keyCode
        when (kc) {
            KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> return super.dispatchKeyEvent(e)
        }
        val fromPad = isPad(e.source)
        if (kc == KeyEvent.KEYCODE_BACK && fromPad) kc = KeyEvent.KEYCODE_BUTTON_B   // some pads send Back for B
        val down = e.action == KeyEvent.ACTION_DOWN
        val up = e.action == KeyEvent.ACTION_UP

        if (errorShown) {
            if (up && kc in setOf(KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_START,
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER)) quit()
            return true
        }
        if (::menu.isInitialized && menu.isOpen) {
            if (down) menuKey(kc)
            return true
        }
        if (kc == KeyEvent.KEYCODE_BACK || kc == KeyEvent.KEYCODE_BUTTON_MODE) {
            if (up) { if (ready) openMenu() else quit() }   // Back while it's still loading = cancel
            return true
        }
        if (kc in gamepadKeys) {
            if (fromPad && setting("touch") == "auto" && pad.controlsVisible) applyTouchControls()
            if (!ready) return true
            if (e.repeatCount > 0) return true
            if (kc == KeyEvent.KEYCODE_BUTTON_START) startHeld = down
            if (kc == KeyEvent.KEYCODE_BUTTON_SELECT) selectHeld = down
            if (startHeld && selectHeld) {
                val port = portOf(e.device)
                retro?.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_START, port)
                retro?.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_SELECT, port)
                startHeld = false; selectHeld = false
                openMenu()
                return true
            }
            if (down || up) retro?.sendKeyEvent(e.action, toRetro(kc), portOf(e.device))
            return true
        }
        return super.dispatchKeyEvent(e)
    }

    private val triggerHeld = HashMap<Int, Boolean>()
    private var menuStickAt = 0L

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (!isPad(e.source) || e.action != MotionEvent.ACTION_MOVE) return super.dispatchGenericMotionEvent(e)
        if (errorShown || !::pad.isInitialized) return true
        val hx = e.getAxisValue(MotionEvent.AXIS_HAT_X); val hy = e.getAxisValue(MotionEvent.AXIS_HAT_Y)
        var lx = e.getAxisValue(MotionEvent.AXIS_X); var ly = e.getAxisValue(MotionEvent.AXIS_Y)
        var rx = e.getAxisValue(MotionEvent.AXIS_Z); var ry = e.getAxisValue(MotionEvent.AXIS_RZ)
        if (hypot(lx, ly) < 0.15f) { lx = 0f; ly = 0f }
        if (hypot(rx, ry) < 0.15f) { rx = 0f; ry = 0f }

        if (::menu.isInitialized && menu.isOpen) {
            val x = if (hx != 0f) hx else lx; val y = if (hy != 0f) hy else ly
            val now = System.currentTimeMillis()
            if ((abs(x) > 0.6f || abs(y) > 0.6f) && now - menuStickAt > 220) {
                menuStickAt = now
                menu.nav(when { y < -0.6f -> GameMenu.Nav.UP; y > 0.6f -> GameMenu.Nav.DOWN; x < 0 -> GameMenu.Nav.LEFT; else -> GameMenu.Nav.RIGHT })
            } else if (abs(x) < 0.3f && abs(y) < 0.3f) menuStickAt = 0
            return true
        }
        if (setting("touch") == "auto" && pad.controlsVisible) applyTouchControls()
        val view = retro
        if (!ready || view == null || errorShown) return true
        val port = portOf(e.device)
        view.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, hx, hy, port)
        view.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, lx, ly, port)
        view.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, rx, ry, port)
        // Many pads report L2 / R2 only as analog triggers.
        val lt = maxOf(e.getAxisValue(MotionEvent.AXIS_LTRIGGER), e.getAxisValue(MotionEvent.AXIS_BRAKE))
        val rt = maxOf(e.getAxisValue(MotionEvent.AXIS_RTRIGGER), e.getAxisValue(MotionEvent.AXIS_GAS))
        trigger(view, port, KeyEvent.KEYCODE_BUTTON_L2, lt)
        trigger(view, port, KeyEvent.KEYCODE_BUTTON_R2, rt)
        return true
    }

    private fun trigger(view: GLRetroView, port: Int, kc: Int, value: Float) {
        val key = port * 1000 + kc
        val was = triggerHeld[key] == true
        val now = if (was) value > 0.35f else value > 0.55f
        if (now != was) {
            triggerHeld[key] = now
            view.sendKeyEvent(if (now) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP, kc, port)
        }
    }

    private fun menuKey(kc: Int) {
        // In the menu, confirm/back follow PCTC's own "Swap A and B" setting.
        val ok = if (swapAB) KeyEvent.KEYCODE_BUTTON_B else KeyEvent.KEYCODE_BUTTON_A
        val back = if (swapAB) KeyEvent.KEYCODE_BUTTON_A else KeyEvent.KEYCODE_BUTTON_B
        menu.nav(when (kc) {
            KeyEvent.KEYCODE_DPAD_UP -> GameMenu.Nav.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> GameMenu.Nav.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_BUTTON_L1 -> GameMenu.Nav.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_R1 -> GameMenu.Nav.RIGHT
            ok, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> GameMenu.Nav.OK
            back, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_BUTTON_MODE -> GameMenu.Nav.BACK
            else -> return
        })
    }

    // ───────────────────────── pause menu ─────────────────────────

    private fun pauseEmulation() {
        val v = retro ?: return
        v.renderMode = android.opengl.GLSurfaceView.RENDERMODE_WHEN_DIRTY
        v.audioEnabled = false
    }

    private fun resumeEmulation() {
        val v = retro ?: return
        if (quitting) return
        v.renderMode = android.opengl.GLSurfaceView.RENDERMODE_CONTINUOUSLY
        v.audioEnabled = true
        hideSystemBars()
    }

    private fun label(b: String) = when (prompts) {
        "ps" -> mapOf("A" to "✕", "B" to "○")[b] ?: b
        "nin" -> mapOf("A" to "B", "B" to "A")[b] ?: b
        else -> b
    }

    private fun openMenu() {
        if (!ready || quitting || menu.isOpen) return
        pad.releaseAll()
        pauseEmulation()
        val okB = label(if (swapAB) "B" else "A"); val backB = label(if (swapAB) "A" else "B")
        menu.setHeader(gameName, "${sys.optString("short")} · BUILT-IN ${builtin.optString("name").uppercase()}")
        menu.setHint("$okB SELECT  ·  ◀ ▶ CHANGE  ·  $backB RESUME")
        val filters = listOf("auto" to "AUTO", "sharp" to "SHARP", "smooth" to "SMOOTH", "crt" to "CRT", "lcd" to "LCD")
        val touch = listOf("auto" to "AUTO", "on" to "ON", "off" to "OFF")
        val ds = listOf("auto" to "AUTO", "stacked" to "STACKED", "side" to "SIDE BY SIDE")
        fun <T> cycle(list: List<T>, cur: Int, d: Int) = (cur + d + list.size) % list.size
        val items = ArrayList<GameMenu.Item>()
        items.add(GameMenu.Item("Resume", select = { menu.close() }))
        items.add(GameMenu.Item("Save state", value = { slotLabel() }, change = { d -> slot = cycle(listOf(1, 2, 3), slot - 1, d) + 1 }, select = {
            lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { saveState(slot.toString()) }
                menu.refresh(); toast(if (ok) "SAVED TO SLOT $slot" else "THIS GAME CAN'T SAVE A STATE RIGHT NOW", 1800)
            }
        }))
        items.add(GameMenu.Item("Load state", value = { slotLabel() }, change = { d -> slot = cycle(listOf(1, 2, 3), slot - 1, d) + 1 }, select = {
            val f = stateFile(slot.toString())
            if (!f.exists()) toast("SLOT $slot IS EMPTY", 1500)
            else lifecycleScope.launch {
                val ok = withContext(Dispatchers.IO) { try { retro?.unserializeState(f.readBytes()) == true } catch (e: Exception) { false } }
                if (ok) { menu.close(); toast("LOADED SLOT $slot", 1500) } else toast("COULDN'T LOAD SLOT $slot", 1800)
            }
        }))
        val ffSpeed = setting("ff").toIntOrNull()?.coerceIn(2, 4) ?: 2
        items.add(GameMenu.Item("Fast forward", value = { if (ffOn) "${retro?.frameSpeed ?: ffSpeed}×" else "OFF" }, change = { d ->
            val opts = listOf(1, 2, 3, 4)
            val cur = if (ffOn) (retro?.frameSpeed ?: 1) else 1
            val next = opts[cycle(opts, opts.indexOf(cur).coerceAtLeast(0), d)]
            ffOn = next > 1
            retro?.frameSpeed = next
            if (ffOn) setSetting("ff", next.toString())
        }))
        items.add(GameMenu.Item("Screen", value = { filters.firstOrNull { it.first == setting("filter") }?.second ?: "AUTO" }, change = { d ->
            val i = filters.indexOfFirst { it.first == setting("filter") }.coerceAtLeast(0)
            val next = filters[cycle(filters, i, d)].first
            setSetting("filter", next)
            retro?.shader = shaderFor(next)
        }))
        items.add(GameMenu.Item("Touch controls", value = { touch.firstOrNull { it.first == setting("touch") }?.second ?: "AUTO" }, change = { d ->
            val i = touch.indexOfFirst { it.first == setting("touch") }.coerceAtLeast(0)
            setSetting("touch", touch[cycle(touch, i, d)].first)
            applyTouchControls()
        }))
        if (builtin.optString("core") == "melonds") {
            items.add(GameMenu.Item("DS screens", value = { ds.firstOrNull { it.first == setting("dsLayout") }?.second ?: "AUTO" }, change = { d ->
                val i = ds.indexOfFirst { it.first == setting("dsLayout") }.coerceAtLeast(0)
                setSetting("dsLayout", ds[cycle(ds, i, d)].first)
                dsLayoutVar()?.let { v -> retro?.updateVariables(v) }
            }))
        }
        items.add(GameMenu.Item("Restart game", select = {
            lifecycleScope.launch { withContext(Dispatchers.IO) { retro?.reset() }; menu.close(); toast("RESTARTED", 1200) }
        }))
        items.add(GameMenu.Item("Quit to PCTC", danger = true, select = { quit() }))
        menu.open(items)
    }

    // ───────────────────────── loading, errors, toasts ─────────────────────────

    private fun dp() = resources.displayMetrics.density

    private fun buildLoading() {
        val font = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        loading = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = true
        }
        loadingTop = TextView(this).apply {
            text = gameName.uppercase(); setTextColor(accent); typeface = font; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); letterSpacing = 0.1f; setShadowLayer(10 * dp(), 0f, 0f, accent)
            val p = (24 * dp()).toInt(); setPadding(p, 0, p, 0)
        }
        loadingSub = TextView(this).apply {
            text = "LOADING"; setTextColor(accent2); typeface = font; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); letterSpacing = 0.18f
            val p = (24 * dp()).toInt(); setPadding(p, (10 * dp()).toInt(), p, 0)
        }
        loading.addView(loadingTop)
        loading.addView(loadingSub)
        loading.setOnClickListener { if (errorShown) quit() }
        root.addView(loading, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    }

    private fun fail(msg: String) {
        errorShown = true
        ready = false
        loading.animate().cancel()
        loading.visibility = View.VISIBLE
        loading.alpha = 1f
        loading.bringToFront()
        loadingTop.text = "CAN'T START ${gameName.uppercase()}"
        loadingTop.setTextColor(Color.parseColor("#FF5C8A"))
        loadingSub.text = msg.uppercase() + "\n\nPRESS ANY BUTTON OR TAP TO GO BACK"
        loadingSub.setTextColor(Color.WHITE)
        loadingSub.letterSpacing = 0.06f
    }

    private fun onRetroError(code: Int) {
        val name = builtin.optString("name")
        fail(when (code) {
            GLRetroView.ERROR_LOAD_LIBRARY -> "The built-in $name didn't start on this phone."
            GLRetroView.ERROR_LOAD_GAME -> "This game file didn't load. It may be damaged, the wrong region/format, or need a BIOS file in Android/data/$packageName/files/system."
            GLRetroView.ERROR_GL_NOT_COMPATIBLE -> "This phone's graphics chip can't run the built-in $name (it needs OpenGL ES 3)."
            GLRetroView.ERROR_SERIALIZATION -> "The saved game couldn't be read."
            else -> "The built-in $name stopped unexpectedly."
        })
    }

    private val hideToast = Runnable { toastView.animate().alpha(0f).setDuration(300).withEndAction { toastView.visibility = View.GONE }.start() }

    private fun toast(msg: String, ms: Long) {
        toastView.text = msg
        toastView.animate().cancel()
        toastView.alpha = 1f
        toastView.visibility = View.VISIBLE
        toastView.bringToFront()
        main.removeCallbacks(hideToast)
        main.postDelayed(hideToast, ms)
    }

    // ───────────────────────── rumble ─────────────────────────

    private fun rumble(ev: RumbleEvent) {
        if (setting("rumble") == "off") return
        val strength = maxOf(ev.strengthWeak, ev.strengthStrong)
        val vibrators = ArrayList<Vibrator>()
        for (id in InputDevice.getDeviceIds()) {
            val d = InputDevice.getDevice(id) ?: continue
            if (!isPad(d.sources) || portOf(d) != ev.port) continue
            val v: Vibrator? = if (Build.VERSION.SDK_INT >= 31) d.vibratorManager.defaultVibrator else @Suppress("DEPRECATION") d.vibrator
            if (v != null && v.hasVibrator()) vibrators.add(v)
        }
        if (vibrators.isEmpty() && ev.port == 0) {
            val phone: Vibrator? = if (Build.VERSION.SDK_INT >= 31) getSystemService(VibratorManager::class.java)?.defaultVibrator
                else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            phone?.let { vibrators.add(it) }
        }
        for (v in vibrators) try {
            if (strength <= 0.01f) v.cancel()
            else if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(1000, (strength * 255).toInt().coerceIn(1, 255)))
            else @Suppress("DEPRECATION") v.vibrate(1000)
        } catch (ignored: Exception) { }
    }

    // ───────────────────────── misc ─────────────────────────

    private fun parseColor(s: String?): Int? = try { if (s.isNullOrBlank()) null else Color.parseColor(s.trim()) } catch (e: Exception) { null }

    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }
}
