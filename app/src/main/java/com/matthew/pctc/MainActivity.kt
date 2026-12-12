package com.matthew.pctc

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.DocumentsContract
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors

/**
 * PCTC (Phone Convert To Console) — a custom home-screen launcher.
 * The whole look lives in assets/index.html (a WebView). This class is the "engine":
 * it forwards controller buttons to the HUD, scans ROM folders and launches emulators.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newFixedThreadPool(6)  // room for box art, server polls and save backups at once
    private val prefs by lazy { Prefs.get(this) }
    private val systems: JSONArray by lazy { JSONArray(assets.open("systems.json").bufferedReader().use { it.readText() }) }

    /** True while we've sent the user into a game/app/settings screen (so a screen-off there doesn't reset to pilot select). */
    @Volatile private var launchedOther = false

    // Time the screen spent off while a game was open (so sleeping mid-game doesn't count as play time).
    @Volatile private var screenOffAt = 0L
    @Volatile private var pausedMs = 0L

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    if (!launchedOther) js("window.hudEvent && window.hudEvent('lock')")
                    else screenOffAt = System.currentTimeMillis()
                }
                Intent.ACTION_SCREEN_ON -> {
                    if (screenOffAt > 0) { pausedMs += System.currentTimeMillis() - screenOffAt; screenOffAt = 0 }
                }
            }
        }
    }

    private fun startExternal(intent: Intent) {
        if (!launchedOther) { pausedMs = 0; screenOffAt = 0 }
        launchedOther = true
        startActivity(intent)
    }

    private val labelCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    private var pendingPickId = -1
    private var pendingPickSystem = ""
    private val coverCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 80
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 28) {
            // Use the whole screen, including the area beside a notch/camera hole.
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        web = WebView(this)
        web.setBackgroundColor(Color.BLACK)
        web.isFocusable = false
        web.isFocusableInTouchMode = false
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.isVerticalScrollBarEnabled = false
        web.isHorizontalScrollBarEnabled = false
        with(web.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
        }
        web.webViewClient = WebViewClient()
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "HUD")
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")
        hideSystemBars()
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply { addAction(Intent.ACTION_SCREEN_ON) }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
        else registerReceiver(screenReceiver, filter)
    }

    override fun onDestroy() {
        PctcNotificationService.onChange = null
        try { tts?.shutdown() } catch (ignored: Exception) { }
        try { unregisterReceiver(screenReceiver) } catch (ignored: Exception) { }
        super.onDestroy()
    }

    private fun nm() = getSystemService(NotificationManager::class.java)

    /** Mute notifications while a game runs (only if the user allowed it and DND wasn't already on). */
    private fun enableGameDnd() {
        if (!prefs.getBoolean("dnd_game", false)) return
        val n = nm() ?: return
        if (!n.isNotificationPolicyAccessGranted) return
        if (n.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
            try {
                n.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                prefs.edit().putBoolean("dnd_set_by_pctc", true).apply()
            } catch (ignored: Exception) { }
        }
    }

    private fun restoreDnd() {
        if (!prefs.getBoolean("dnd_set_by_pctc", false)) return
        val n = nm() ?: return
        try {
            if (n.isNotificationPolicyAccessGranted) n.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        } catch (ignored: Exception) { }
        prefs.edit().putBoolean("dnd_set_by_pctc", false).apply()
    }

    private val notifPing = Runnable { js("window.hudEvent && window.hudEvent('notif')") }

    override fun onResume() {
        super.onResume()
        PctcNotificationService.onChange = { main.removeCallbacks(notifPing); main.postDelayed(notifPing, 250) }
        PctcNotificationService.rebind(this)
        launchedOther = false
        restoreDnd()
        hideSystemBars()
        js("window.hudEvent && window.hudEvent('resume')")
    }

    override fun onPause() {
        super.onPause()
        js("window.hudEvent && window.hudEvent('pause')")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    // Pressing Home while already on the launcher: tell the HUD to jump back to its main screen.
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        js("window.hudEvent && window.hudEvent('home')")
    }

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

    private fun js(code: String) = main.post { web.evaluateJavascript(code, null) }

    /** Send a result back to the HUD. `json` must already be valid JSON. */
    private fun resolve(id: Int, json: String) {
        val safe = json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        js("window.__hudResolve && window.__hudResolve($id, $safe)")
    }

    // ───────────────────────── Controller input ─────────────────────────

    private fun sendInput(btn: String) = js("window.hudInput && window.hudInput('$btn')")

    // START and SELECT: a tap sends "START"/"SELECT" on release; holding ~0.7s sends "START_HOLD"/"SELECT_HOLD".
    private val holdFired = HashMap<String, Boolean>()
    private val holdTimers = HashMap<String, Runnable>()

    private fun holdable(btn: String, event: KeyEvent) {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                holdFired[btn] = false
                val r = Runnable { holdFired[btn] = true; sendInput(btn + "_HOLD") }
                holdTimers[btn]?.let { main.removeCallbacks(it) }
                holdTimers[btn] = r
                main.postDelayed(r, 700)
            }
            KeyEvent.ACTION_UP -> {
                holdTimers.remove(btn)?.let { main.removeCallbacks(it) }
                if (holdFired[btn] != true) sendInput(btn)
                holdFired[btn] = false
            }
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val btn = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> "UP"
            KeyEvent.KEYCODE_DPAD_DOWN -> "DOWN"
            KeyEvent.KEYCODE_DPAD_LEFT -> "LEFT"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "RIGHT"
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> "A"
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> "B"
            KeyEvent.KEYCODE_BUTTON_X -> "X"
            KeyEvent.KEYCODE_BUTTON_Y -> "Y"
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2 -> "L"
            KeyEvent.KEYCODE_BUTTON_R1, KeyEvent.KEYCODE_BUTTON_R2 -> "R"
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU -> "START"
            KeyEvent.KEYCODE_BUTTON_SELECT -> "SELECT"
            else -> null
        }
        if (btn != null) {
            if (btn == "START" || btn == "SELECT") holdable(btn, event)
            else if (event.action == KeyEvent.ACTION_DOWN) sendInput(btn)
            return true // consume, so Back never closes the launcher
        }
        return super.dispatchKeyEvent(event)
    }

    // Analog stick / hat → D-pad, with key-repeat while held.
    private var stickDir: String? = null
    private val stickRepeat = object : Runnable {
        override fun run() {
            stickDir?.let { sendInput(it); main.postDelayed(this, 120) }
        }
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        val fromStick = event.isFromSource(InputDevice.SOURCE_JOYSTICK) || event.isFromSource(InputDevice.SOURCE_GAMEPAD)
        if (fromStick && event.action == MotionEvent.ACTION_MOVE) {
            var x = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            var y = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            if (x == 0f && y == 0f) {
                x = event.getAxisValue(MotionEvent.AXIS_X)
                y = event.getAxisValue(MotionEvent.AXIS_Y)
            }
            val dir = when {
                y < -0.55f -> "UP"
                y > 0.55f -> "DOWN"
                x < -0.55f -> "LEFT"
                x > 0.55f -> "RIGHT"
                else -> null
            }
            if (dir != stickDir) {
                stickDir = dir
                main.removeCallbacks(stickRepeat)
                if (dir != null) {
                    sendInput(dir)
                    main.postDelayed(stickRepeat, 380)
                }
            }
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    // ───────────────────────── Folder picking ─────────────────────────

    @Deprecated("Uses the classic Activity API on purpose (no extra libraries).")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SPEECH) {
            val heard = if (resultCode == RESULT_OK) data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull() else null
            if (pendingListenId >= 0) resolve(pendingListenId, JSONObject().put("text", heard ?: JSONObject.NULL).toString())
            pendingListenId = -1
            return
        }
        if (requestCode != REQ_PICK) return
        val id = pendingPickId
        val uri = data?.data
        if (resultCode == RESULT_OK && uri != null) {
            try {
                // Read + write access is requested, but PCTC only reads game folders (it never moves or deletes your files).
                contentResolver.takePersistableUriPermission(uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            } catch (ignored: SecurityException) {
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (ignored2: SecurityException) { }
            }
            prefs.edit().putString("folder_$pendingPickSystem", uri.toString())
                .remove("games_$pendingPickSystem").apply()
            resolve(id, JSONObject().put("ok", true).toString())
        } else {
            resolve(id, JSONObject().put("ok", false).toString())
        }
        pendingPickId = -1
    }

    // ───────────────────────── ROM scanning ─────────────────────────

    private fun system(id: String): JSONObject? {
        for (i in 0 until systems.length()) if (systems.getJSONObject(i).getString("id") == id) return systems.getJSONObject(i)
        return null
    }

    private fun scan(sysId: String): JSONArray {
        val sys = system(sysId) ?: return JSONArray()
        val folder = prefs.getString("folder_$sysId", null) ?: return JSONArray()
        val tree = Uri.parse(folder)
        val exts = HashSet<String>()
        val extArr = sys.getJSONArray("ext")
        for (i in 0 until extArr.length()) exts.add(extArr.getString(i).lowercase())

        val roms = ArrayList<Triple<String, Uri, Long>>()
        val romExt = HashMap<Uri, String>()
        val images = HashMap<String, Uri>()
        val imageExts = setOf("png", "jpg", "jpeg", "webp")

        fun walk(docId: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
            )
            try {
                contentResolver.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val childId = c.getString(0)
                        val name = c.getString(1) ?: continue
                        val mime = c.getString(2) ?: ""
                        if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (depth < 3 && !name.startsWith(".")) walk(childId, depth + 1)
                            continue
                        }
                        val dot = name.lastIndexOf('.')
                        if (dot <= 0) continue
                        val ext = name.substring(dot + 1).lowercase()
                        val base = name.substring(0, dot)
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId)
                        when {
                            ext in exts -> { roms.add(Triple(base, uri, if (c.isNull(3)) 0L else c.getLong(3))); romExt[uri] = ext }
                            ext in imageExts -> images[base.lowercase()] = uri
                        }
                    }
                }
            } catch (ignored: Exception) { }
        }

        try {
            walk(DocumentsContract.getTreeDocumentId(tree), 0)
        } catch (ignored: Exception) { return JSONArray() }

        roms.sortBy { it.first.lowercase() }
        val out = JSONArray()
        for ((base, uri, size) in roms) {
            val o = JSONObject().put("name", base).put("uri", uri.toString()).put("size", size).put("ext", romExt[uri] ?: "")
            images[base.lowercase()]?.let { o.put("cover", it.toString()) }
            out.put(o)
        }
        prefs.edit().putString("games_$sysId", out.toString()).apply()
        return out
    }

    // ───────────────────────── Box art ─────────────────────────

    /** Which libretro thumbnail folder to use for this system + file extension. */
    private fun thumbSystem(sysId: String, ext: String): String? {
        val t = system(sysId)?.optJSONObject("thumbs") ?: return null
        val v = t.optString(ext.lowercase(), "")
        return v.ifEmpty { t.optString("*", "").ifEmpty { null } }
    }

    private fun boxartDataUrl(sysId: String, name: String, ext: String, download: Boolean): String? {
        val ts = thumbSystem(sysId, ext) ?: return null
        val file = (if (download) BoxArt.get(this, ts, name) else BoxArt.cachedOnly(this, ts, name)) ?: return null
        return loadCover(Uri.fromFile(file).toString())
    }

    @Volatile private var boxartRunning = false

    private fun downloadAllBoxart() {
        if (boxartRunning) return
        boxartRunning = true
        Thread {
            var done = 0; var found = 0
            val jobs = ArrayList<Triple<String, String, String>>()
            for (i in 0 until systems.length()) {
                val id = systems.getJSONObject(i).getString("id")
                val games = prefs.getString("games_$id", null) ?: continue
                val arr = JSONArray(games)
                for (j in 0 until arr.length()) {
                    val g = arr.getJSONObject(j)
                    if (!g.has("cover")) jobs.add(Triple(id, g.getString("name"), g.optString("ext", "")))
                }
            }
            // Check each system's art list once, so being offline fails fast instead of timing out on every game.
            val online = HashMap<String, Boolean>()
            for ((id, name, ext) in jobs) {
                val ts = thumbSystem(id, ext)
                if (ts != null && online.getOrPut(ts) { BoxArt.reachable(this, ts) } && BoxArt.get(this, ts, name) != null) found++
                done++
                if (done % 5 == 0 || done == jobs.size) {
                    val p = JSONObject().put("done", done).put("total", jobs.size).put("found", found)
                        .put("offline", online.isNotEmpty() && online.values.none { it })
                    js("window.hudEvent && window.hudEvent('boxart', $p)")
                }
            }
            if (jobs.isEmpty()) js("window.hudEvent && window.hudEvent('boxart', {done:0,total:0,found:0})")
            boxartRunning = false
        }.start()
    }

    // ───────────────────────── Rumble ─────────────────────────

    private fun vibrateWith(v: Vibrator?, ms: Long) {
        if (v == null || !v.hasVibrator()) return
        if (Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(ms, 90))
        else @Suppress("DEPRECATION") v.vibrate(ms)
    }

    private fun buzz(ms: Long) {
        try {
            val phone: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
                getSystemService(VibratorManager::class.java)?.defaultVibrator
            else @Suppress("DEPRECATION") (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
            vibrateWith(phone, ms)
            // Also rumble a connected controller, if it has motors.
            for (devId in InputDevice.getDeviceIds()) {
                val d = InputDevice.getDevice(devId) ?: continue
                if ((d.sources and InputDevice.SOURCE_GAMEPAD) != InputDevice.SOURCE_GAMEPAD) continue
                val cv: Vibrator? = if (Build.VERSION.SDK_INT >= 31) d.vibratorManager.defaultVibrator
                    else @Suppress("DEPRECATION") d.vibrator
                vibrateWith(cv, ms)
            }
        } catch (ignored: Exception) { }
    }

    // ───────────────────────── Launching ─────────────────────────

    private fun installed(pkg: String): Boolean = try {
        packageManager.getPackageInfo(pkg, 0); true
    } catch (ignored: Exception) { false }

    @Suppress("DEPRECATION")
    private fun storageRoot(): String = android.os.Environment.getExternalStorageDirectory().absolutePath

    /** Turns a folder-picker link into a real file path (phone storage or SD card), which RetroArch needs. */
    private fun romPath(uri: Uri): String? {
        if (uri.scheme == "file") return uri.path
        val docId = try { DocumentsContract.getDocumentId(uri) } catch (ignored: Exception) { return null }
        if (docId.startsWith("raw:")) return docId.removePrefix("raw:")
        if (uri.authority != "com.android.externalstorage.documents") return null
        val colon = docId.indexOf(':')
        if (colon < 0) return null
        val volume = docId.substring(0, colon)
        val rest = docId.substring(colon + 1)
        val root = if (volume.equals("primary", ignoreCase = true)) storageRoot() else "/storage/$volume"
        return if (rest.isEmpty()) root else "$root/$rest"
    }

    private fun activeEmulator(sys: JSONObject): JSONObject? {
        val emus = sys.optJSONArray("emulators") ?: return null
        for (i in 0 until emus.length()) {
            val e = emus.getJSONObject(i)
            if (installed(e.getString("pkg"))) return e
        }
        return null
    }

    private fun launchGame(sysId: String, romUri: String, hud: JSONObject = JSONObject()): JSONObject {
        val sys = system(sysId) ?: return JSONObject().put("ok", false).put("msg", "Unknown system")
        val uri = Uri.parse(romUri)
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION
        val emus = sys.optJSONArray("emulators") ?: JSONArray()

        // PCTC's own emulator first (unless this console is set to an emulator app in Settings › Emulators).
        val ext = BuiltIn.extOf(BuiltIn.fileName(this, uri))
        val wantBuiltIn = BuiltIn.player(this, sysId) == "builtin" && BuiltIn.available(this, sys)
        if (wantBuiltIn && BuiltIn.supports(sys, ext)) {
            return try {
                BuiltIn.killGameProcess(this)
                startExternal(BuiltIn.intent(this, sysId, uri, hud.optString("name", ""), ext, hud))
                JSONObject().put("ok", true).put("emu", "Built-in " + (BuiltIn.displayName(sys) ?: ""))
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("msg", "THE BUILT-IN EMULATOR DIDN'T START")
            }
        }

        for (i in 0 until emus.length()) {
            val e = emus.getJSONObject(i)
            val pkg = e.getString("pkg")
            if (!installed(pkg)) continue
            val core = e.optString("retroarchCore", "")
            if (core.isNotEmpty()) {
                // RetroArch can't open folder-picker links: it needs the ROM's real path plus the core to load.
                val path = romPath(uri) ?: return JSONObject().put("ok", false)
                    .put("msg", "RETROARCH CAN'T OPEN THIS FOLDER — LINK ONE ON THE PHONE OR SD CARD")
                val ra = Intent(Intent.ACTION_MAIN).apply {
                    setClassName(pkg, "com.retroarch.browser.retroactivity.RetroActivityFuture")
                    putExtra("ROM", path)
                    putExtra("LIBRETRO", "/data/data/$pkg/cores/$core")
                    putExtra("CONFIGFILE", "${storageRoot()}/Android/data/$pkg/files/retroarch.cfg")
                    Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.let { putExtra("IME", it) }
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                }
                try {
                    startExternal(ra)
                    return JSONObject().put("ok", true).put("emu", e.getString("name"))
                } catch (ignored: ActivityNotFoundException) {
                } catch (ignored: SecurityException) { }
                continue
            }
            val intent = Intent(Intent.ACTION_VIEW).apply {
                val act = e.optString("activity", "")
                if (act.isNotEmpty()) setClassName(pkg, act) else setPackage(pkg)
                data = uri
                e.optString("uriExtra", "").takeIf { it.isNotEmpty() }?.let { putExtra(it, romUri) }
                addFlags(flags)
            }
            try {
                grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startExternal(intent)
                return JSONObject().put("ok", true).put("emu", e.getString("name"))
            } catch (ignored: ActivityNotFoundException) {
            } catch (ignored: SecurityException) { }
        }

        // The built-in emulator can't open this kind of file (e.g. .7z) and no emulator app is installed.
        if (wantBuiltIn) return JSONObject().put("ok", false)
            .put("msg", "THE BUILT-IN ${sys.getString("short")} EMULATOR CAN'T OPEN .${ext.uppercase()} FILES — UNZIP IT OR INSTALL AN EMULATOR APP")

        // No configured emulator worked: let Android ask which app should open the file.
        return try {
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/octet-stream")
                addFlags(flags)
            }
            startExternal(Intent.createChooser(view, "Launch with…").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            JSONObject().put("ok", true).put("emu", "chooser")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("msg", "No emulator found for ${sys.getString("short")}")
        }
    }

    // ───────────────────────── Images ─────────────────────────

    private fun toDataUrl(bmp: Bitmap, png: Boolean): String {
        val out = ByteArrayOutputStream()
        bmp.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 82, out)
        val mime = if (png) "image/png" else "image/jpeg"
        return "data:$mime;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    private fun loadCover(uriStr: String): String? {
        synchronized(coverCache) { coverCache[uriStr] }?.let { return it }
        return try {
            val uri = Uri.parse(uriStr)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 420 && bounds.outHeight / (sample * 2) >= 420) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            toDataUrl(bmp, false).also { synchronized(coverCache) { coverCache[uriStr] = it } }
        } catch (ignored: Exception) { null }
    }

    private fun drawableToDataUrl(d: Drawable): String {
        if (d is BitmapDrawable && d.bitmap != null) {
            return toDataUrl(Bitmap.createScaledBitmap(d.bitmap, 96, 96, true), true)
        }
        val bmp = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, 96, 96)
        d.draw(canvas)
        return toDataUrl(bmp, true)
    }

    // ───────────────────────── JS bridge ─────────────────────────

    inner class Bridge {
        /** Short haptic tick for menu movement (phone + controller). Fire-and-forget. */
        @JavascriptInterface
        fun buzz(ms: Int) { main.post { this@MainActivity.buzz(ms.toLong().coerceIn(5, 300)) } }

        /** Every HUD request comes through here and is answered via window.__hudResolve(id, result). */
        @JavascriptInterface
        fun call(id: Int, method: String, argsJson: String) {
            val args = try { JSONObject(argsJson) } catch (ignored: Exception) { JSONObject() }
            if (method == "pickFolder") {
                main.post { pickFolder(id, args.optString("system")) }
                return
            }
            if (method == "listen") {
                main.post { listen(id, args.optString("prompt", "Ask your co-pilot")) }
                return
            }
            if (method == "askPhotos") {
                main.post { askPhotos(id) }
                return
            }
            pool.execute {
                val result: String = try {
                    handle(method, args)
                } catch (e: Exception) {
                    JSONObject().put("error", e.message ?: "error").toString()
                }
                resolve(id, result)
            }
        }
    }

    private fun pickFolder(id: Int, sysId: String) {
        pendingPickId = id
        pendingPickSystem = sysId
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        try {
            @Suppress("DEPRECATION")
            launchedOther = true
            startActivityForResult(intent, REQ_PICK)
        } catch (ignored: ActivityNotFoundException) {
            resolve(id, JSONObject().put("ok", false).toString())
        }
    }

    // ───────────────────────── Co-pilot voice ─────────────────────────

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingListenId = -1

    /** Speaks [text] out loud (Android's built-in text-to-speech). Starts the speech engine the first time. */
    private fun speak(text: String, rate: Float, pitch: Float) {
        val t = tts
        if (t == null) {
            tts = TextToSpeech(this) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) speak(text, rate, pitch)
            }
            return
        }
        if (!ttsReady) return
        t.setSpeechRate(rate)
        t.setPitch(pitch)
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "pctc")
    }

    /** Opens Android's "speak now" box and hands back what you said. */
    private fun listen(id: Int, prompt: String) {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, prompt)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        try {
            pendingListenId = id
            launchedOther = true
            @Suppress("DEPRECATION")
            startActivityForResult(i, REQ_SPEECH)
        } catch (e: ActivityNotFoundException) {
            pendingListenId = -1
            resolve(id, JSONObject().put("text", JSONObject.NULL).put("error", "No voice typing on this phone - press Y to type instead").toString())
        }
    }

    // ───────────────────────── Photo access (Album tab) ─────────────────────────

    private var pendingPhotosId = -1

    private fun askPhotos(id: Int) {
        if (Photos.granted(this)) { resolve(id, JSONObject().put("granted", true).toString()); return }
        pendingPhotosId = id
        launchedOther = true
        requestPermissions(arrayOf(Photos.permission()), REQ_PHOTOS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_PHOTOS || pendingPhotosId < 0) return
        val granted = Photos.granted(this)
        // After two "Don't allow" answers Android stops asking; the HUD then opens PCTC's settings page instead.
        val blocked = !granted && !shouldShowRequestPermissionRationale(Photos.permission())
        resolve(pendingPhotosId, JSONObject().put("granted", granted).put("blocked", blocked).toString())
        pendingPhotosId = -1
    }

    private fun handle(method: String, a: JSONObject): String = when (method) {
        "systems" -> {
            val out = JSONArray()
            for (i in 0 until systems.length()) {
                val s = systems.getJSONObject(i)
                val emu = activeEmulator(s)
                // Built-in emulator: bundled core, used unless the player picked an emulator app for this console.
                val builtinName = if (BuiltIn.available(this, s)) BuiltIn.displayName(s) else null
                val player = BuiltIn.player(this, s.getString("id"))
                val shown = if (builtinName != null && player == "builtin") "Built-in $builtinName" else emu?.getString("name")
                out.put(JSONObject()
                    .put("id", s.getString("id"))
                    .put("name", s.getString("name"))
                    .put("short", s.getString("short"))
                    .put("color", s.optString("color", "#00e5ff"))
                    .put("folderSet", prefs.contains("folder_${s.getString("id")}"))
                    .put("emulator", shown ?: JSONObject.NULL)
                    .put("builtin", builtinName ?: JSONObject.NULL)
                    .put("player", player)
                    .put("external", emu?.getString("name") ?: JSONObject.NULL)
                    .put("emulatorPkg", emu?.getString("pkg")
                        ?: s.optJSONArray("emulators")?.optJSONObject(0)?.optString("pkg") ?: JSONObject.NULL))
            }
            out.toString()
        }
        "games" -> {
            val sys = a.getString("system")
            val cached = prefs.getString("games_$sys", null)
            if (cached != null && !a.optBoolean("refresh")) cached else scan(sys).toString()
        }
        "launch" -> {
            prefs.edit().putString("now_playing", a.optString("name", "")).apply()
            val r = launchGame(a.getString("system"), a.getString("uri"), a)
            if (r.optBoolean("ok")) enableGameDnd()
            r.toString()
        }
        "cover" -> JSONObject.quote(loadCover(a.getString("uri")) ?: "")
        // ── built-in emulator settings (Settings › Emulators) ──
        "emuCfg" -> {
            val o = BuiltIn.settings(this)
            o.put("saveDir", "Android/data/$packageName/files")
            o.toString()
        }
        "setEmuCfg" -> {
            val key = a.getString("key")
            if (key in BuiltIn.DEFAULTS) BuiltIn.set(this, key, a.getString("value"))
            "{\"ok\":true}"
        }
        "setPlayer" -> {
            BuiltIn.set(this, "player_" + a.getString("system"), if (a.optString("player") == "external") "external" else "builtin")
            "{\"ok\":true}"
        }
        "apps" -> {
            val q = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val emuPkgs = HashSet<String>()
            for (i in 0 until systems.length()) {
                val emus = systems.getJSONObject(i).optJSONArray("emulators") ?: continue
                for (j in 0 until emus.length()) emuPkgs.add(emus.getJSONObject(j).getString("pkg"))
            }
            val out = JSONArray()
            // Reading app names is the slow part on older phones, so names are remembered until the app changes.
            fun label(ri: android.content.pm.ResolveInfo): String {
                val ai = ri.activityInfo.applicationInfo
                val key = (ai.sourceDir ?: "") + ":" + java.io.File(ai.sourceDir ?: "").lastModified()
                val hit = labelCache[ai.packageName]
                if (hit != null && hit.first == key) return hit.second
                val l = ri.loadLabel(packageManager).toString()
                labelCache[ai.packageName] = key to l
                return l
            }
            packageManager.queryIntentActivities(q, 0)
                .filter { it.activityInfo.packageName != packageName }
                .distinctBy { it.activityInfo.packageName }
                .map { it to label(it) }
                .sortedBy { it.second.lowercase() }
                .forEach { (ri, name) ->
                    val ai = ri.activityInfo.applicationInfo
                    @Suppress("DEPRECATION")
                    val game = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && ai.category == ApplicationInfo.CATEGORY_GAME) ||
                        (ai.flags and ApplicationInfo.FLAG_IS_GAME) != 0
                    val system = (ai.flags and ApplicationInfo.FLAG_SYSTEM) != 0 && (ai.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
                    out.put(JSONObject()
                        .put("label", name)
                        .put("pkg", ai.packageName)
                        .put("game", game)
                        .put("system", system)
                        .put("emu", ai.packageName in emuPkgs))
                }
            out.toString()
        }
        "appIcon" -> JSONObject.quote(
            try { drawableToDataUrl(packageManager.getApplicationIcon(a.getString("pkg"))) } catch (ignored: Exception) { "" }
        )
        "openApp" -> {
            prefs.edit().putString("now_playing", a.optString("name", "")).apply()
            if (a.optBoolean("game")) enableGameDnd()
            val i = packageManager.getLaunchIntentForPackage(a.getString("pkg"))
            if (i != null) main.post { startExternal(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            JSONObject().put("ok", i != null).toString()
        }
        "appDetails" -> {
            // "self" (or nothing) = PCTC's own info page, e.g. to switch photo access back on
            val pkg = a.optString("pkg", "").let { if (it.isEmpty() || it == "self") packageName else it }
            main.post { startExternal(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "{\"ok\":true}"
        }
        "boxart" -> JSONObject.quote(
            boxartDataUrl(a.getString("system"), a.getString("name"), a.optString("ext", ""), a.optBoolean("download", true)) ?: ""
        )
        "boxartAll" -> { downloadAllBoxart(); "{\"ok\":true}" }
        "away" -> {
            val off = if (screenOffAt > 0) System.currentTimeMillis() - screenOffAt else 0L
            JSONObject().put("pausedMs", pausedMs + off).toString()
        }
        "guard" -> JSONObject()
            .put("enabled", guardEnabled())
            .put("shade", prefs.getBoolean("guard_shade", true))
            .put("bubble", prefs.getBoolean("guard_bubble", true))
            .put("fp", prefs.getBoolean("guard_fp", true))
            .put("fpAvailable", PctcHelperService.fingerprintAvailable)
            .put("shot", prefs.getBoolean("guard_shot", true))
            .toString()
        "setGuard" -> {
            prefs.edit().putBoolean("guard_" + a.getString("key"), a.getBoolean("on")).apply()
            "{\"ok\":true}"
        }
        "openAccessibility" -> {
            main.post { startExternal(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "{\"ok\":true}"
        }
        "quick" -> {
            val what = a.getString("what")
            val guard = PctcHelperService.instance
            when (what) {
                "sleep" -> JSONObject().put("ok", guard?.sleepScreen() ?: false).toString()
                "power" -> JSONObject().put("ok", guard?.powerMenu() ?: false).toString()
                else -> {
                    val action = when (what) {
                        "wifi" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_WIFI else Settings.ACTION_WIFI_SETTINGS
                        "volume" -> if (Build.VERSION.SDK_INT >= 29) Settings.Panel.ACTION_VOLUME else Settings.ACTION_SOUND_SETTINGS
                        "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
                        "display" -> Settings.ACTION_DISPLAY_SETTINGS
                        "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
                        "storage" -> Settings.ACTION_INTERNAL_STORAGE_SETTINGS
                        else -> Settings.ACTION_SETTINGS
                    }
                    main.post {
                        try { startExternal(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        catch (ignored: Exception) { startExternal(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                    "{\"ok\":true}"
                }
            }
        }
        "getEmulator" -> {
            val pkg = a.getString("pkg")
            main.post {
                try {
                    startExternal(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (ignored: Exception) {
                    startExternal(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            "{\"ok\":true}"
        }
        "battery" -> {
            val b = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            JSONObject().put("level", if (level >= 0) level * 100 / scale else -1).put("charging", charging).toString()
        }
        "controller" -> {
            val list = JSONArray()
            for (devId in InputDevice.getDeviceIds()) {
                val d = InputDevice.getDevice(devId) ?: continue
                val src = d.sources
                val pad = (src and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
                    (src and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
                if (!pad || d.isVirtual) continue
                var battery = -1
                var charging = false
                if (Build.VERSION.SDK_INT >= 31) {
                    try {
                        val b = d.batteryState
                        if (b.isPresent && !b.capacity.isNaN()) battery = (b.capacity * 100).toInt()
                        charging = b.status == android.hardware.BatteryState.STATUS_CHARGING
                    } catch (ignored: Exception) { }
                }
                list.put(JSONObject().put("name", d.name).put("battery", battery).put("charging", charging)
                    .put("vendor", d.vendorId).put("product", d.productId))
            }
            val first = if (list.length() > 0) list.getJSONObject(0) else null
            JSONObject()
                .put("name", first?.getString("name") ?: JSONObject.NULL)
                .put("battery", first?.getInt("battery") ?: -1)
                .put("charging", first?.getBoolean("charging") ?: false)
                .put("list", list).toString()
        }
        "dnd" -> {
            val n = nm()
            JSONObject().put("granted", n?.isNotificationPolicyAccessGranted ?: false)
                .put("on", prefs.getBoolean("dnd_game", false)).toString()
        }
        "setDnd" -> {
            prefs.edit().putBoolean("dnd_game", a.getBoolean("on")).apply()
            "{\"ok\":true}"
        }
        "dndAccess" -> {
            main.post { startExternal(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "{\"ok\":true}"
        }
        "shots" -> Screens.list(this).toString()
        "shotImage" -> {
            val id = a.getString("id")
            val w = a.optInt("w", 360)
            JSONObject.quote((if (id.startsWith(Photos.PREFIX)) Photos.image(this, id, w) else Screens.image(this, id, w)) ?: "")
        }
        "photos" -> JSONObject()
            .put("granted", Photos.granted(this))
            .put("items", Photos.list(this, a.optInt("limit", 300)))
            .toString()
        "shotDelete" -> JSONObject().put("ok", Screens.delete(this, a.getString("id"))).toString()
        // ── home server + transfers ──
        "http" -> PctcNet.http(a).toString()
        "discover" -> PctcNet.discover(a.optInt("timeout", 2500)).toString()
        // ── notifications tab ──
        "notifAccess" -> JSONObject().put("granted", PctcNotificationService.accessGranted(this))
            .put("connected", PctcNotificationService.instance != null).toString()
        "notifAccessOpen" -> {
            main.post {
                val direct = if (Build.VERSION.SDK_INT >= 30) Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS)
                    .putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, PctcNotificationService.component(this).flattenToString()) else null
                try { startActivity(direct ?: Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
                catch (e: Exception) { try { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) } catch (ignored: Exception) { } }
            }
            "{\"ok\":true}"
        }
        "notifications" -> {
            PctcNotificationService.rebind(this)
            PctcNotificationService.list(this).toString()
        }
        "notifOpen" -> JSONObject().put("ok", PctcNotificationService.open(this, a.optString("key"))).toString()
        "notifDismiss" -> JSONObject().put("ok", PctcNotificationService.dismiss(a.optString("key"))).toString()
        "notifClear" -> JSONObject().put("ok", PctcNotificationService.clearAll()).toString()
        "tcpPing" -> PctcNet.tcpPing(a).toString()
        "mcStatus" -> PctcNet.mcStatus(a).toString()
        "wol" -> PctcNet.wake(a).toString()
        "listTree" -> PctcNet.listTree(this, a.getString("key")).toString()
        "upload" -> PctcNet.upload(this, a).toString()
        "download" -> {
            Thread { PctcNet.download(this, a) { p -> js("window.hudEvent && window.hudEvent('xfer', $p)") } }.start()
            "{\"ok\":true}"
        }
        "folderInfo" -> {
            val key = a.getString("key")
            JSONObject().put("linked", prefs.contains("folder_$key")).put("writable", PctcNet.writable(this, key)).toString()
        }
        "unlinkFolder" -> {
            val key = a.getString("key")
            prefs.getString("folder_$key", null)?.let { u ->
                try {
                    contentResolver.releasePersistableUriPermission(Uri.parse(u),
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                } catch (ignored: Exception) { }
            }
            prefs.edit().remove("folder_$key").remove("games_$key").apply()
            "{\"ok\":true}"
        }
        "deviceName" -> JSONObject.quote(Build.MODEL ?: "Phone")
        // ── co-pilot voice ──
        "speak" -> {
            val text = a.optString("text", "")
            val rate = a.optDouble("rate", 1.0).toFloat()
            val pitch = a.optDouble("pitch", 1.0).toFloat()
            main.post { speak(text, rate, pitch) }
            "{\"ok\":true}"
        }
        "stopSpeak" -> {
            main.post { tts?.stop() }
            "{\"ok\":true}"
        }
        "openUrl" -> {
            val u = a.getString("url")
            main.post {
                try { startExternal(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (ignored: Exception) { js("window.hudEvent && window.hudEvent('nourl')") }
            }
            "{\"ok\":true}"
        }
        // ── box art by hand ──
        "artCandidates" -> {
            val ts = thumbSystem(a.getString("system"), a.optString("ext", ""))
            JSONArray(if (ts == null) emptyList<String>() else BoxArt.candidates(this, ts, a.getString("query"), 12)).toString()
        }
        "artPick" -> {
            val ts = thumbSystem(a.getString("system"), a.optString("ext", ""))
            val f = if (ts == null) null else BoxArt.pick(this, ts, a.getString("name"), a.getString("pick"))
            if (f == null) "\"\"" else {
                val key = Uri.fromFile(f).toString()
                synchronized(coverCache) { coverCache.remove(key) }
                JSONObject.quote(loadCover(key) ?: "")
            }
        }
        "artClear" -> {
            val ts = thumbSystem(a.getString("system"), a.optString("ext", ""))
            if (ts != null) BoxArt.clear(this, ts, a.getString("name"))
            "{\"ok\":true}"
        }
        "artRetry" -> JSONObject().put("cleared", BoxArt.retryMisses(this)).toString()
        "openSettings" -> {
            main.post { startExternal(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            "{\"ok\":true}"
        }
        "homeSettings" -> {
            main.post {
                try { startExternal(Intent(Settings.ACTION_HOME_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (ignored: Exception) { startExternal(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }
            "{\"ok\":true}"
        }
        // ── new in PCTC 1.1 ──
        "net" -> {
            // Online / Wi-Fi status for the header, and so box art can wait for Wi-Fi
            val cm = getSystemService(android.net.ConnectivityManager::class.java)
            val net = cm?.activeNetwork
            val caps = if (cm != null && net != null) cm.getNetworkCapabilities(net) else null
            val online = caps?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
            val wifi = caps != null && (caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET))
            JSONObject().put("online", online).put("wifi", wifi).toString()
        }
        "keepAwake" -> {
            val on = a.optBoolean("on", true)
            main.post {
                if (on) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            "{\"ok\":true}"
        }
        else -> JSONObject().put("error", "unknown method $method").toString()
    }

    private fun guardEnabled(): Boolean {
        val list = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val full = "$packageName/${PctcHelperService::class.java.name}"
        val short = "$packageName/.PctcHelperService"
        return list.split(':').any { it.equals(full, true) || it.equals(short, true) }
    }

    companion object {
        private const val REQ_PICK = 4242
        private const val REQ_SPEECH = 4444
        private const val REQ_PHOTOS = 4343
    }
}
