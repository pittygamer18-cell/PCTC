package com.matthew.pctc

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.Normalizer
import org.json.JSONObject
import org.json.JSONTokener

/**
 * Automatic box art from the free libretro thumbnail library, read straight from its GitHub home
 * (github.com/libretro-thumbnails). The thumbnails.libretro.com mirror went empty in December 2026.
 * For each system it downloads the list of box art names once (cached for 30 days), fuzzy-matches the
 * ROM's file name against it, downloads the matching PNG, and keeps it in the app's private storage.
 */
object BoxArt {
    private const val API = "https://api.github.com/repos/libretro-thumbnails/"
    private const val RAW = "https://raw.githubusercontent.com/libretro-thumbnails/"
    private const val BRANCH = "master"
    private const val INDEX_MAX_AGE = 30L * 24 * 60 * 60 * 1000
    private const val RETRY_AFTER = 10L * 60 * 1000
    private val indexes = HashMap<String, Map<String, List<String>>>() // system -> normalized -> names
    private val exact = HashMap<String, Set<String>>()
    private val failedAt = HashMap<String, Long>()

    /** "Nintendo - Nintendo DS" → "Nintendo_-_Nintendo_DS", the system's GitHub repo. */
    private fun repo(system: String) = system.replace(" ", "_")

    private fun dir(ctx: Context, sub: String) = File(ctx.filesDir, "boxart/$sub").apply { mkdirs() }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** libretro replaces these characters with "_" in thumbnail names. */
    private fun sanitize(s: String) = s.replace(Regex("[&*/:`<>?\\\\|\"]"), "_")

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Lowercase, no accents, no (region)/[tags], no "the", letters+digits only. */
    fun norm(s: String): String {
        var t = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "")
        t = t.lowercase().replace(Regex("\\(.*?\\)|\\[.*?]"), " ").replace("&", " and ")
        t = t.replace(Regex("[^a-z0-9]+"), " ").trim()
        return t.split(" ").filter { it.isNotEmpty() && it != "the" }.joinToString("") { ROMAN[it] ?: it }
    }

    /** "Final Fantasy III" and "Final Fantasy 3" should match. (Single letters like V and X are left alone.) */
    private val ROMAN = mapOf("ii" to "2", "iii" to "3", "iv" to "4", "vi" to "6", "vii" to "7", "viii" to "8")

    private fun bigrams(s: String): List<String> =
        if (s.length < 2) listOf(s) else (0 until s.length - 1).map { s.substring(it, it + 2) }

    /** 0..1 likeness of two normalized names (letter-pair overlap), with a small bonus for one being the start of the other. */
    private fun similarity(a: String, b: String): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        val x = bigrams(a)
        val yAll = bigrams(b)
        val y = yAll.toMutableList()
        var hit = 0
        for (g in x) {
            val i = y.indexOf(g)
            if (i >= 0) { hit++; y.removeAt(i) }
        }
        var score = 2.0 * hit / (x.size + yAll.size)
        if (b.startsWith(a) || a.startsWith(b)) score += 0.12
        return score
    }

    private fun httpGet(url: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 20000
                setRequestProperty("User-Agent", "PCTC-Launcher")
            }
            if (conn.responseCode != 200) null else conn.inputStream.use { it.readBytes() }
        } catch (e: Exception) { null } finally { conn?.disconnect() }
    }

    /** Every box art name for a system: two small GitHub calls (find the Named_Boxarts folder, then list it). */
    private fun fetchNames(system: String): List<String>? {
        val root = httpGet(API + repo(system) + "/git/trees/" + BRANCH)?.toString(Charsets.UTF_8) ?: return null
        val sha = try {
            val tree = JSONObject(root).getJSONArray("tree")
            (0 until tree.length()).map { tree.getJSONObject(it) }
                .firstOrNull { it.optString("path") == "Named_Boxarts" && it.optString("type") == "tree" }
                ?.optString("sha")
        } catch (e: Exception) { null } ?: return null
        val json = httpGet(API + repo(system) + "/git/trees/" + sha)?.toString(Charsets.UTF_8) ?: return null
        return Regex("\"path\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\\.png\"").findAll(json)
            .map { val raw = it.groupValues[1]; if (raw.contains('\\')) JSONTokener("\"$raw\"").nextValue().toString() else raw }
            .distinct().toList()
    }

    @Synchronized
    private fun index(ctx: Context, system: String): Map<String, List<String>>? {
        indexes[system]?.let { return it }
        val cache = File(dir(ctx, "index"), md5(system) + ".gh.txt")
        val names: List<String> = if (cache.exists() && System.currentTimeMillis() - cache.lastModified() < INDEX_MAX_AGE) {
            cache.readLines()
        } else {
            // After a failed try (offline, or GitHub's hourly limit), wait a while before asking again.
            val failed = failedAt[system] ?: 0L
            val list = if (System.currentTimeMillis() - failed < RETRY_AFTER) null
                else fetchNames(system).also { if (it.isNullOrEmpty()) failedAt[system] = System.currentTimeMillis() }
            when {
                !list.isNullOrEmpty() -> { cache.writeText(list.joinToString("\n")); list }
                cache.exists() -> cache.readLines()
                else -> return null
            }
        }
        val map = HashMap<String, MutableList<String>>()
        for (n in names) map.getOrPut(norm(n)) { ArrayList() }.add(n)
        indexes[system] = map
        exact[system] = names.toHashSet()
        return map
    }

    /** A release number at the start of a ROM name, like "0123 - ". */
    private val releaseNo = Regex("^\\s*\\d{1,5}\\s*[-_.]\\s*")

    /** Best libretro name for a ROM file name, preferring USA → World → Europe → anything. */
    private fun match(ctx: Context, system: String, romBase: String): String? {
        val idx = index(ctx, system) ?: return null
        val s = sanitize(romBase)
        if (exact[system]?.contains(s) == true) return s
        fun score(n: String): Int = when {
            n.contains("(USA") -> 0
            n.contains("(World") -> 1
            n.contains("(Europe") -> 2
            else -> 3
        } * 10 + (if (n.contains("[")) 5 else 0) + (if (n.contains("Beta") || n.contains("Demo") || n.contains("Proto")) 3 else 0)
        fun best(cands: List<String>?): String? = cands?.minByOrNull { score(it) }

        val key = norm(romBase)
        best(idx[key])?.let { return it }
        // Many ROM sets start names with a release number ("0123 - Mario Kart DS (U).nds").
        val trimmed = norm(romBase.replace(releaseNo, ""))
        if (trimmed != key) best(idx[trimmed])?.let { return it }
        // Shortened names, like "Pokemon Platinum" for "Pokemon - Platinum Version (USA)": take the closest longer title.
        if (trimmed.length < 6) return null
        var closest: String? = null
        for (k in idx.keys) {
            if (k.startsWith(trimmed) && (closest == null || k.length < closest.length)) closest = k
        }
        closest?.let { c -> best(idx[c])?.let { return it } }
        // Last try: the most similar title overall, if it's clearly close (handles typos and small wording changes).
        var bestKey: String? = null
        var bestScore = 0.0
        for (k in idx.keys) {
            val sc = similarity(trimmed, k)
            if (sc > bestScore) { bestScore = sc; bestKey = k }
        }
        val bk = bestKey
        return if (bestScore >= 0.80 && bk != null) best(idx[bk]) else null
    }

    /** The closest box art names to [query], best first, for picking art by hand. */
    fun candidates(ctx: Context, system: String, query: String, n: Int): List<String> {
        if (index(ctx, system) == null) return emptyList()
        val names = exact[system] ?: return emptyList()
        val q = norm(query.replace(releaseNo, ""))
        if (q.isEmpty()) return emptyList()
        return names.map { it to similarity(q, norm(it)) }
            .filter { it.second > 0.3 }
            .sortedByDescending { it.second }
            .take(n)
            .map { it.first }
    }

    /** Downloads the art named [pick] and uses it for [romBase] from now on. */
    fun pick(ctx: Context, system: String, romBase: String, pick: String): File? {
        val folder = dir(ctx, md5(system).take(10))
        val key = md5(romBase)
        val bytes = httpGet(RAW + repo(system) + "/" + BRANCH + "/Named_Boxarts/" + enc(pick) + ".png") ?: return null
        val png = File(folder, "$key.png")
        png.writeBytes(bytes)
        File(folder, "$key.miss3").delete()
        File(folder, "$key.none").delete()
        return png
    }

    /** Removes the art for [romBase] and stops looking for it (the HUD shows its initials cover instead). */
    fun clear(ctx: Context, system: String, romBase: String) {
        val folder = dir(ctx, md5(system).take(10))
        val key = md5(romBase)
        File(folder, "$key.png").delete()
        File(folder, "$key.none").writeText("")
    }

    /** Forgets every "no art found" note so all missing games are searched again. Returns how many were cleared. */
    fun retryMisses(ctx: Context): Int {
        var n = 0
        File(ctx.filesDir, "boxart").walkTopDown().forEach { f ->
            if (f.isFile && (f.name.endsWith(".miss2") || f.name.endsWith(".miss3"))) { if (f.delete()) n++ }
        }
        failedAt.clear()
        return n
    }

    /** True if this system's box art list loaded (from the server or the 30-day cache). */
    fun reachable(ctx: Context, system: String): Boolean = index(ctx, system)?.isNotEmpty() == true

    /** Returns the cached box art file, downloading it if needed. null = none found (remembered). */
    fun get(ctx: Context, system: String, romBase: String): File? {
        val folder = dir(ctx, md5(system).take(10))
        val key = md5(romBase)
        val png = File(folder, "$key.png")
        if (png.exists() && png.length() > 0) return png
        if (File(folder, "$key.none").exists()) return null
        // ".miss3": misses remembered by older, stricter matching are ignored, so those games get another try.
        val miss = File(folder, "$key.miss3")
        if (miss.exists() && System.currentTimeMillis() - miss.lastModified() < INDEX_MAX_AGE) return null
        val name = match(ctx, system, romBase)
        if (name == null) {
            // Only remember a miss if the index actually loaded (i.e. we were online).
            if (indexes.containsKey(system)) miss.writeText("")
            return null
        }
        val bytes = httpGet(RAW + repo(system) + "/" + BRANCH + "/Named_Boxarts/" + enc(name) + ".png") ?: return null
        png.writeBytes(bytes)
        return png
    }

    fun cachedOnly(ctx: Context, system: String, romBase: String): File? {
        val png = File(dir(ctx, md5(system).take(10)), md5(romBase) + ".png")
        return if (png.exists() && png.length() > 0) png else null
    }
}
