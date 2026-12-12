package com.matthew.pctc

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.swordfish.libretrodroid.VirtualFile
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * Gets a game from the folder you linked in PCTC ready for the built-in emulator.
 *
 * - PS1 and PSP cores read straight from the folder link (no copy, even for 1.8 GB ISOs);
 *   a .cue / .m3u brings its .bin / disc files along.
 * - The other cores need a normal file, so the game is copied once into PCTC's cache
 *   (zips are unpacked). The last few games stay cached so they start instantly next time.
 */
object RomLoader {

    sealed class Source {
        class Path(val file: File) : Source()
        class Virtual(val files: List<VirtualFile>) : Source()
    }

    class LoadException(msg: String) : Exception(msg)

    private const val VIRTUAL_DIR = "/virtual/file/path"
    private const val CACHE_DIR = "roms"
    private const val CACHE_MAX_BYTES = 2L * 1024 * 1024 * 1024
    private const val CACHE_MAX_GAMES = 8

    fun prepare(ctx: Context, uri: Uri, ext: String, builtin: JSONObject, progress: (Float) -> Unit): Source {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: throw LoadException("Game file not found"))
            if (!f.exists()) throw LoadException("Game file not found")
            return Source.Path(f)
        }
        val vfs = builtin.optBoolean("vfs", false) && ext != "zip"
        return if (vfs) Source.Virtual(virtualFiles(ctx, uri, ext)) else Source.Path(cachedCopy(ctx, uri, ext, builtin, progress))
    }

    // ───────────────────────── straight from the folder ─────────────────────────

    private fun virtualFiles(ctx: Context, uri: Uri, ext: String): List<VirtualFile> {
        val name = BuiltIn.fileName(ctx, uri) ?: "game.$ext"
        val out = ArrayList<VirtualFile>()
        out.add(VirtualFile("$VIRTUAL_DIR/$name", open(ctx, uri)))
        if (ext == "cue" || ext == "m3u") {
            val siblings = siblings(ctx, uri)
            val added = HashSet<String>().apply { add(name.lowercase()) }
            fun addRefs(fileUri: Uri, depth: Int) {
                for (ref in references(ctx, fileUri)) {
                    val key = ref.substringAfterLast('/').substringAfterLast('\\').lowercase()
                    if (!added.add(key)) continue
                    val u = siblings[key] ?: continue
                    out.add(VirtualFile("$VIRTUAL_DIR/${ref.substringAfterLast('/').substringAfterLast('\\')}", open(ctx, u)))
                    if (depth < 2 && key.endsWith(".cue")) addRefs(u, depth + 1)
                }
            }
            addRefs(uri, 0)
        }
        return out
    }

    private fun open(ctx: Context, uri: Uri) =
        ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw LoadException("Couldn't open the game file")

    /** File names a .cue (FILE "x.bin" BINARY) or .m3u (one disc per line) points at. */
    private fun references(ctx: Context, uri: Uri): List<String> {
        val isCue = BuiltIn.extOf(BuiltIn.fileName(ctx, uri)) == "cue"
        val text = try {
            ctx.contentResolver.openInputStream(uri)?.use { s ->
                val bytes = s.readBytes()
                String(if (bytes.size > 256 * 1024) bytes.copyOf(256 * 1024) else bytes)
            }
        } catch (e: Exception) { null } ?: return emptyList()
        val fileLine = Regex("""^FILE\s+"?(.+?)"?\s+\w+$""", RegexOption.IGNORE_CASE)
        val refs = ArrayList<String>()
        for (raw in text.lines()) {
            val line = raw.trim().trimStart('\uFEFF')
            if (line.isEmpty() || line.startsWith("#")) continue
            if (isCue) fileLine.find(line)?.let { refs.add(it.groupValues[1]) } else refs.add(line)
        }
        return refs
    }

    /** Every file next to the game, by lower-case name. */
    private fun siblings(ctx: Context, uri: Uri): Map<String, Uri> {
        val out = HashMap<String, Uri>()
        val tree = try { DocumentsContract.buildTreeDocumentUri(uri.authority, DocumentsContract.getTreeDocumentId(uri)) } catch (e: Exception) { null }
            ?: return out
        val docId = try { DocumentsContract.getDocumentId(uri) } catch (e: Exception) { return out }
        fun list(parentId: String, depth: Int, recurse: Boolean) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
            try {
                ctx.contentResolver.query(children, arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE), null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0) ?: continue
                        val n = c.getString(1) ?: continue
                        if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) {
                            if (recurse && depth < 3) list(id, depth + 1, true)
                        } else out.putIfAbsent(n.lowercase(), DocumentsContract.buildDocumentUriUsingTree(tree, id))
                    }
                }
            } catch (ignored: Exception) { }
        }
        // Phone storage and SD cards name files like "primary:Games/PS1/game.cue": list that folder.
        val slash = docId.lastIndexOf('/')
        val parent = when {
            slash > 0 -> docId.substring(0, slash)
            docId.indexOf(':') in 1 until docId.length -> docId.substring(0, docId.indexOf(':') + 1)
            else -> null
        }
        if (parent != null) list(parent, 0, false)
        // Other storage apps: search the whole linked folder instead.
        if (out.size <= 1) list(DocumentsContract.getTreeDocumentId(tree), 0, true)
        return out
    }

    // ───────────────────────── cached copy ─────────────────────────

    private fun cachedCopy(ctx: Context, uri: Uri, ext: String, builtin: JSONObject, progress: (Float) -> Unit): File {
        val name = BuiltIn.fileName(ctx, uri) ?: "game.$ext"
        var size = -1L
        var modified = 0L
        try {
            ctx.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    if (!c.isNull(0)) size = c.getLong(0)
                    if (!c.isNull(1)) modified = c.getLong(1)
                }
            }
        } catch (ignored: Exception) { }

        val root = File(ctx.cacheDir, CACHE_DIR).also { it.mkdirs() }
        val dir = File(root, sha1("$uri|$size|$modified"))
        dir.listFiles()?.firstOrNull { it.isFile && !it.name.endsWith(".part") }?.let { done ->
            dir.setLastModified(System.currentTimeMillis())
            return done
        }

        trimCache(root, keep = dir, incoming = size)
        dir.deleteRecursively()
        dir.mkdirs()
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                if (ext == "zip") {
                    val allowed = HashSet<String>()
                    builtin.optJSONArray("ext")?.let { for (i in 0 until it.length()) allowed.add(it.getString(i).lowercase()) }
                    allowed.remove("zip")
                    ZipInputStream(input.buffered()).use { zip ->
                        while (true) {
                            val e = zip.nextEntry ?: break
                            val entryName = e.name.substringAfterLast('/')
                            if (e.isDirectory || BuiltIn.extOf(entryName) !in allowed) continue
                            val target = File(dir, safe(entryName))
                            copy(zip, target, e.size, progress)
                            return target
                        }
                    }
                    throw LoadException("No ${allowed.joinToString("/") { "." + it }} game inside this zip")
                }
                val target = File(dir, safe(name))
                copy(input, target, size, progress)
                return target
            } ?: throw LoadException("Couldn't open the game file")
        } catch (e: Exception) {
            dir.deleteRecursively()
            if (e is LoadException) throw e
            throw LoadException(if (e is java.io.IOException && e.message?.contains("ENOSPC") == true) "Not enough free space on the phone to start this game"
                else "Couldn't read the game file")
        }
    }

    private fun copy(input: java.io.InputStream, target: File, total: Long, progress: (Float) -> Unit) {
        val part = File(target.parentFile, target.name + ".part")
        part.outputStream().use { out ->
            val buf = ByteArray(1 shl 20)
            var done = 0L
            var lastReport = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                done += n
                if (total > 0 && done - lastReport > 4L * 1024 * 1024) { lastReport = done; progress((done.toFloat() / total).coerceIn(0f, 1f)) }
            }
        }
        if (!part.renameTo(target)) throw java.io.IOException("rename failed")
        progress(1f)
    }

    /** Keeps the cache under 2 GB / 8 games, dropping the ones played longest ago. */
    private fun trimCache(root: File, keep: File, incoming: Long) {
        val dirs = root.listFiles()?.filter { it.isDirectory && it != keep }?.sortedBy { it.lastModified() }?.toMutableList() ?: return
        fun sizeOf(d: File) = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        var total = dirs.sumOf { sizeOf(it) } + maxOf(0L, incoming)
        while (dirs.isNotEmpty() && (total > CACHE_MAX_BYTES || dirs.size >= CACHE_MAX_GAMES)) {
            val d = dirs.removeAt(0)
            total -= sizeOf(d)
            d.deleteRecursively()
        }
    }

    private fun safe(name: String) = name.replace(Regex("""[\\/:*?"<>|]"""), "_").ifBlank { "game" }

    private fun sha1(s: String): String =
        MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
}
