package com.matthew.pctc

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

/**
 * PCTC's built-in emulator: libretro cores bundled inside the app (app/src/main/jniLibs), run by
 * [EmulatorActivity] in its own ":game" process. Nothing to install, works with no internet.
 *
 * The per-system core lives in systems.json under "builtin". The player's choices
 * (built-in or emulator app, touch controls, screen filter…) live in a small JSON file instead of
 * SharedPreferences, because the game process and PCTC both read and write them.
 */
object BuiltIn {

    const val EXTRA_SYSTEM = "pctc.system"
    const val EXTRA_URI = "pctc.uri"
    const val EXTRA_NAME = "pctc.name"
    const val EXTRA_EXT = "pctc.ext"
    const val EXTRA_ACCENT = "pctc.accent"
    const val EXTRA_ACCENT2 = "pctc.accent2"
    const val EXTRA_SWAP_AB = "pctc.swapAB"
    const val EXTRA_PROMPTS = "pctc.prompts"

    private const val FILE = "emu-settings.json"

    /** Defaults for every setting the HUD and the in-game menu can change. */
    val DEFAULTS: Map<String, String> = mapOf(
        "touch" to "auto",      // on-screen controls: auto (hidden while a controller is connected) / on / off
        "filter" to "auto",     // auto / sharp / smooth / crt / lcd
        "resume" to "on",       // pick up where you left off
        "rumble" to "on",
        "dsLayout" to "auto",   // auto / stacked / side
        "ff" to "2",            // fast-forward speed for the in-game menu
    )

    // ───────────────────────── settings file (shared by both processes) ─────────────────────────

    private val lock = Any()

    fun settings(ctx: Context): JSONObject = synchronized(lock) {
        val f = File(ctx.filesDir, FILE)
        val o = try { if (f.exists()) JSONObject(f.readText()) else JSONObject() } catch (e: Exception) { JSONObject() }
        for ((k, v) in DEFAULTS) if (!o.has(k)) o.put(k, v)
        o
    }

    fun get(ctx: Context, key: String): String = settings(ctx).optString(key, DEFAULTS[key] ?: "")

    fun set(ctx: Context, key: String, value: String) = synchronized(lock) {
        val o = settings(ctx)
        o.put(key, value)
        val f = File(ctx.filesDir, FILE)
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        try {
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) { f.writeText(o.toString()); tmp.delete() }
        } catch (ignored: Exception) { }
    }

    /** "builtin" (the default) or "external" (hand the game to an installed emulator app). */
    fun player(ctx: Context, sysId: String): String =
        if (settings(ctx).optString("player_$sysId", "builtin") == "external") "external" else "builtin"

    // ───────────────────────── cores ─────────────────────────

    fun libName(core: String) = "lib${core}_libretro_android.so"

    /** The bundled core for this phone's processor, or null (for example on an x86 Chromebook). */
    fun coreFile(ctx: Context, core: String): File? {
        val f = File(ctx.applicationInfo.nativeLibraryDir ?: return null, libName(core))
        return if (f.exists()) f else null
    }

    fun config(sys: JSONObject?): JSONObject? = sys?.optJSONObject("builtin")

    fun available(ctx: Context, sys: JSONObject?): Boolean {
        val b = config(sys) ?: return false
        return coreFile(ctx, b.getString("core")) != null
    }

    fun supports(sys: JSONObject?, ext: String): Boolean {
        val arr = config(sys)?.optJSONArray("ext") ?: return false
        for (i in 0 until arr.length()) if (arr.getString(i).equals(ext, ignoreCase = true)) return true
        return false
    }

    fun displayName(sys: JSONObject?): String? = config(sys)?.optString("name")?.takeIf { it.isNotEmpty() }

    /** True when this game should open in PCTC's own emulator. */
    fun shouldUse(ctx: Context, sys: JSONObject, ext: String): Boolean =
        player(ctx, sys.getString("id")) == "builtin" && available(ctx, sys) && supports(sys, ext)

    // ───────────────────────── launching ─────────────────────────

    /**
     * A game left running in the background (Home pressed mid-game) already saved itself when it
     * paused. Close it first, so every game starts in a fresh process with a clean core.
     */
    fun killGameProcess(ctx: Context) {
        val am = ctx.getSystemService(ActivityManager::class.java) ?: return
        val name = ctx.packageName + ":game"
        val pids = am.runningAppProcesses?.filter { it.processName == name }?.map { it.pid } ?: return
        if (pids.isEmpty()) return
        pids.forEach { android.os.Process.killProcess(it) }
        // Wait (briefly) until it's really gone so Android doesn't hand the new game to the dying process.
        val until = System.currentTimeMillis() + 1500
        while (System.currentTimeMillis() < until) {
            if (am.runningAppProcesses?.none { it.processName == name } != false) break
            try { Thread.sleep(50) } catch (ignored: InterruptedException) { break }
        }
    }

    fun intent(ctx: Context, sysId: String, uri: Uri, name: String, ext: String, hud: JSONObject): Intent =
        Intent(ctx, EmulatorActivity::class.java).apply {
            putExtra(EXTRA_SYSTEM, sysId)
            putExtra(EXTRA_URI, uri.toString())
            putExtra(EXTRA_NAME, name)
            putExtra(EXTRA_EXT, ext.lowercase())
            putExtra(EXTRA_ACCENT, hud.optString("accent", ""))
            putExtra(EXTRA_ACCENT2, hud.optString("accent2", ""))
            putExtra(EXTRA_SWAP_AB, hud.optBoolean("swapAB", false))
            putExtra(EXTRA_PROMPTS, hud.optString("prompts", "xbox"))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    // ───────────────────────── files ─────────────────────────

    /** Saves, save states and BIOS files: Android/data/<app>/files, so they can be copied over USB. */
    fun baseDir(ctx: Context): File = (ctx.getExternalFilesDir(null) ?: ctx.filesDir).also { it.mkdirs() }

    fun systemDir(ctx: Context) = File(baseDir(ctx), "system").also { it.mkdirs() }
    fun savesDir(ctx: Context, sysId: String) = File(baseDir(ctx), "saves/$sysId").also { it.mkdirs() }
    fun statesDir(ctx: Context, sysId: String) = File(baseDir(ctx), "states/$sysId").also { it.mkdirs() }

    /** The file name of a game, from its folder-picker link (e.g. "Pokemon Emerald.gba"). */
    fun fileName(ctx: Context, uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
            }
        } catch (ignored: Exception) { }
        return try { DocumentsContract.getDocumentId(uri).substringAfterLast('/').substringAfterLast(':') } catch (e: Exception) { null }
    }

    fun extOf(name: String?): String = name?.substringAfterLast('.', "")?.lowercase() ?: ""

    /** Unpacks PPSSPP's fonts and shaders (bundled in assets) the first time a PSP game starts. */
    fun ensurePpssppAssets(ctx: Context) {
        val dir = File(systemDir(ctx), "PPSSPP")
        val marker = File(dir, ".pctc-assets")
        val version = "1.15"
        if (marker.exists() && marker.readText() == version) return
        dir.deleteRecursively()
        dir.mkdirs()
        ZipInputStream(ctx.assets.open("cores/ppsspp-assets.zip").buffered()).use { zip ->
            val root = dir.canonicalPath + File.separator
            while (true) {
                val e = zip.nextEntry ?: break
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(root)) continue   // never write outside the folder
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { zip.copyTo(it) }
            }
        }
        marker.writeText(version)
    }
}
