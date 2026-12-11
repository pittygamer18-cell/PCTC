package com.matthew.pctc

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer

/**
 * NOVA's network + file helpers for the home server:
 *  • plain HTTP requests (the HUD speaks the server's JSON API through this)
 *  • finding the server on the Wi-Fi (UDP broadcast)
 *  • moving files between the server and linked folders (ROM downloads, save backups/restores)
 * Linked folders are the ones picked with the folder picker, stored as "folder_<key>".
 */
object NovaNet {

    private fun applyHeaders(c: HttpURLConnection, a: JSONObject) {
        val h = a.optJSONObject("headers") ?: return
        val keys = h.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            c.setRequestProperty(k, h.getString(k))
        }
    }

    private fun readCapped(s: InputStream, cap: Int): String {
        val buf = ByteArrayOutputStream()
        val chunk = ByteArray(16384)
        while (true) {
            val n = s.read(chunk)
            if (n < 0) break
            buf.write(chunk, 0, n)
            if (buf.size() > cap) break
        }
        return buf.toString("UTF-8")
    }

    /** {method, url, headers, body, timeout} → {status, body}. status 0 = couldn't reach it. */
    fun http(a: JSONObject): JSONObject {
        val out = JSONObject()
        var conn: HttpURLConnection? = null
        try {
            val c = URL(a.getString("url")).openConnection() as HttpURLConnection
            conn = c
            val t = a.optInt("timeout", 5000)
            c.requestMethod = a.optString("method", "GET")
            c.connectTimeout = minOf(t, 4000)
            c.readTimeout = t
            applyHeaders(c, a)
            if (!a.isNull("body")) {
                val bytes = a.optString("body", "").toByteArray(Charsets.UTF_8)
                c.doOutput = true
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            val code = c.responseCode
            val stream: InputStream? = if (code >= 400) c.errorStream else c.inputStream
            val text = if (stream == null) "" else stream.use { readCapped(it, 4 * 1024 * 1024) }
            out.put("status", code).put("body", text)
        } catch (e: Exception) {
            out.put("status", 0).put("error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            conn?.disconnect()
        }
        return out
    }

    // ───────────── find the server on the Wi-Fi ─────────────

    private fun broadcastAddresses(): List<String> {
        val out = ArrayList<String>()
        out.add("255.255.255.255")
        try {
            val all = NetworkInterface.getNetworkInterfaces()
            while (all != null && all.hasMoreElements()) {
                val ni = all.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val b = ia.broadcast?.hostAddress
                    if (b != null && !out.contains(b)) out.add(b)
                }
            }
        } catch (ignored: Exception) { }
        return out
    }

    /** Shouts on the Wi-Fi for [timeoutMs] and returns every PCTC Server (UDP 8791) or NOVA server (UDP 8788) that answers. */
    fun discover(timeoutMs: Int): JSONArray {
        val found = JSONArray()
        val seen = HashSet<String>()
        var sock: DatagramSocket? = null
        try {
            val s = DatagramSocket()
            sock = s
            s.broadcast = true
            s.soTimeout = 300
            val asks = listOf("NOVA_DISCOVER".toByteArray() to 8788, "PCTC_DISCOVER".toByteArray() to 8791)
            val targets = broadcastAddresses()
            val end = System.currentTimeMillis() + timeoutMs
            var nextSend = 0L
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < end) {
                if (System.currentTimeMillis() >= nextSend) {
                    for (t in targets) for ((msg, port) in asks) {
                        try {
                            s.send(DatagramPacket(msg, msg.size, InetAddress.getByName(t), port))
                        } catch (ignored: Exception) { }
                    }
                    nextSend = System.currentTimeMillis() + 700
                }
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val host = p.address?.hostAddress ?: continue
                    val j = JSONObject(String(p.data, 0, p.length, Charsets.UTF_8))
                    val app = j.optString("app")
                    if (app != "nova-server" && app != "pctc-server") continue
                    if (!seen.add(host + ":" + j.optInt("port"))) continue
                    found.put(j.put("host", host))
                } catch (ignored: SocketTimeoutException) {
                } catch (ignored: Exception) { }
            }
        } catch (ignored: Exception) {
        } finally {
            sock?.close()
        }
        return found
    }

    // ───────────── server checks (Servers tab) ─────────────

    private fun errJson(e: Exception) = JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
    private fun timeoutOf(a: JSONObject) = a.optInt("timeout", 3000).coerceIn(500, 15000)

    /** Can we open a TCP connection to host:port? Answers {ok, ms}. */
    fun tcpPing(a: JSONObject): JSONObject = try {
        val t0 = System.currentTimeMillis()
        Socket().use { it.connect(InetSocketAddress(a.getString("host"), a.getInt("port")), timeoutOf(a)) }
        JSONObject().put("ok", true).put("ms", System.currentTimeMillis() - t0)
    } catch (e: Exception) { errJson(e) }

    /** Minecraft server status: Java (server list ping) or Bedrock (RakNet unconnected ping). */
    fun mcStatus(a: JSONObject): JSONObject {
        val bedrock = a.optString("edition", "java") == "bedrock"
        val host = a.optString("host")
        val port = a.optInt("port", if (bedrock) 19132 else 25565)
        return try { if (bedrock) mcBedrock(host, port, timeoutOf(a)) else mcJava(host, port, timeoutOf(a)) } catch (e: Exception) {
            // Bedrock 26.60+ servers speak NetherNet: no RakNet ping, but signaling answers over TCP on the same port
            if (!bedrock) return errJson(e)
            val t = tcpPing(a)
            if (t.optBoolean("ok")) t.put("nethernet", true).put("version", "").put("motd", "").put("online", 0).put("max", 0).put("sample", JSONArray())
            else errJson(e)
        }
    }

    private fun writeVarInt(o: OutputStream, value: Int) {
        var v = value
        while (true) {
            if ((v and 0x7F.inv()) == 0) { o.write(v); return }
            o.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
    }

    private fun readVarInt(i: DataInputStream): Int {
        var n = 0
        var shift = 0
        while (true) {
            val b = i.readUnsignedByte()
            n = n or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return n
            shift += 7
            if (shift > 35) throw IOException("bad varint")
        }
    }

    private fun mcText(d: Any?): String = when (d) {
        is String -> d
        is JSONObject -> buildString {
            append(d.optString("text"))
            val ex = d.optJSONArray("extra")
            if (ex != null) for (k in 0 until ex.length()) append(mcText(ex.opt(k)))
        }
        is JSONArray -> buildString { for (k in 0 until d.length()) append(mcText(d.opt(k))) }
        else -> ""
    }

    private fun mcJava(host: String, port: Int, timeout: Int): JSONObject {
        val t0 = System.currentTimeMillis()
        return Socket().use { s ->
            s.connect(InetSocketAddress(host, port), timeout)
            s.soTimeout = timeout
            var ms = System.currentTimeMillis() - t0
            val out = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
            val inp = DataInputStream(BufferedInputStream(s.getInputStream()))
            val hs = ByteArrayOutputStream()
            writeVarInt(hs, 0x00)
            writeVarInt(hs, 767)
            val hb = host.toByteArray(Charsets.UTF_8)
            writeVarInt(hs, hb.size)
            hs.write(hb)
            hs.write((port shr 8) and 0xFF)
            hs.write(port and 0xFF)
            writeVarInt(hs, 1)
            writeVarInt(out, hs.size())
            out.write(hs.toByteArray())
            writeVarInt(out, 1)
            out.write(0x00)
            out.flush()
            readVarInt(inp)
            if (readVarInt(inp) != 0x00) throw IOException("not a Minecraft server")
            val len = readVarInt(inp)
            if (len <= 0 || len > 2_000_000) throw IOException("bad reply")
            val jb = ByteArray(len)
            inp.readFully(jb)
            try {
                val p0 = System.currentTimeMillis()
                writeVarInt(out, 9)
                out.write(0x01)
                out.writeLong(p0)
                out.flush()
                readVarInt(inp)
                if (readVarInt(inp) == 0x01) { inp.readLong(); ms = System.currentTimeMillis() - p0 }
            } catch (ignored: Exception) { }
            val j = JSONObject(String(jb, Charsets.UTF_8))
            val pl = j.optJSONObject("players")
            val sample = JSONArray()
            pl?.optJSONArray("sample")?.let { arr -> for (k in 0 until arr.length()) arr.optJSONObject(k)?.optString("name")?.let { if (it.isNotBlank()) sample.put(it) } }
            JSONObject().put("ok", true).put("ms", ms)
                .put("version", j.optJSONObject("version")?.optString("name") ?: "")
                .put("online", pl?.optInt("online") ?: 0).put("max", pl?.optInt("max") ?: 0).put("sample", sample)
                .put("motd", mcText(j.opt("description")).replace(Regex("§."), "").trim())
        }
    }

    private val RAKNET_MAGIC = byteArrayOf(0x00, 0xFF.toByte(), 0xFF.toByte(), 0x00, 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(), 0xFE.toByte(),
        0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(), 0xFD.toByte(), 0x12, 0x34, 0x56, 0x78)

    private fun mcBedrock(host: String, port: Int, timeout: Int): JSONObject {
        val addr = InetAddress.getByName(host)
        return DatagramSocket().use { s ->
            s.soTimeout = timeout
            val bb = ByteBuffer.allocate(33)
            bb.put(0x01.toByte())
            bb.putLong(System.currentTimeMillis())
            bb.put(RAKNET_MAGIC)
            bb.putLong(0x50435443L)
            val t0 = System.currentTimeMillis()
            s.send(DatagramPacket(bb.array(), 33, addr, port))
            val buf = ByteArray(2048)
            val p = DatagramPacket(buf, buf.size)
            s.receive(p)
            val ms = System.currentTimeMillis() - t0
            if (p.length < 35 || buf[0] != 0x1C.toByte()) throw IOException("not a Bedrock server")
            val n = ((buf[33].toInt() and 0xFF) shl 8) or (buf[34].toInt() and 0xFF)
            val f = String(buf, 35, minOf(n, p.length - 35), Charsets.UTF_8).split(";")
            JSONObject().put("ok", true).put("ms", ms)
                .put("motd", f.getOrElse(1) { "" }.replace(Regex("§."), "").trim()).put("version", f.getOrElse(3) { "" })
                .put("online", f.getOrElse(4) { "0" }.toIntOrNull() ?: 0).put("max", f.getOrElse(5) { "0" }.toIntOrNull() ?: 0)
                .put("world", f.getOrElse(7) { "" }).put("mode", f.getOrElse(8) { "" }).put("sample", JSONArray())
        }
    }

    /** Wake-on-LAN: sends the magic packet (6×FF then the MAC 16 times) to UDP 9 and 7 on every broadcast address. */
    fun wake(a: JSONObject): JSONObject {
        val hex = a.optString("mac").replace(Regex("[^0-9A-Fa-f]"), "")
        if (hex.length != 12) return JSONObject().put("ok", false).put("error", "bad MAC address")
        val mac = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        val pkt = ByteArray(102)
        for (i in 0 until 6) pkt[i] = 0xFF.toByte()
        for (r in 1..16) System.arraycopy(mac, 0, pkt, r * 6, 6)
        val targets = LinkedHashSet<String>()
        a.optString("ip").takeIf { it.isNotBlank() }?.let { targets.add(it) }
        targets.addAll(broadcastAddresses())
        var sent = 0
        try {
            DatagramSocket().use { s ->
                s.broadcast = true
                for (t in targets) for (port in intArrayOf(9, 7)) {
                    try { s.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName(t), port)); sent++ } catch (ignored: Exception) { }
                }
            }
        } catch (e: Exception) { return errJson(e) }
        return JSONObject().put("ok", sent > 0).put("sent", sent)
    }

    // ───────────── linked folders (Storage Access Framework) ─────────────

    private class Doc(val id: String, val name: String, val mime: String, val size: Long, val mtime: Long)

    fun treeFor(ctx: Context, key: String): Uri? =
        ctx.getSharedPreferences("nova", Context.MODE_PRIVATE).getString("folder_$key", null)?.let { Uri.parse(it) }

    /** True if NOVA may write into this linked folder (needed for downloads and restores). */
    fun writable(ctx: Context, key: String): Boolean {
        val tree = treeFor(ctx, key) ?: return false
        return ctx.contentResolver.persistedUriPermissions.any { it.uri == tree && it.isWritePermission }
    }

    private fun children(ctx: Context, tree: Uri, parentId: String): List<Doc> {
        val out = ArrayList<Doc>()
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        val cols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        try {
            ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    out.add(Doc(id, c.getString(1) ?: "", c.getString(2) ?: "",
                        if (c.isNull(3)) 0L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4)))
                }
            }
        } catch (ignored: Exception) { }
        return out
    }

    /** Every file in a linked folder (relative paths, size, last-modified), up to [maxDepth] folders deep. */
    fun listTree(ctx: Context, key: String, maxDepth: Int = 6): JSONArray {
        val out = JSONArray()
        val tree = treeFor(ctx, key) ?: return out
        val rootId = try { DocumentsContract.getTreeDocumentId(tree) } catch (e: Exception) { return out }
        fun walk(id: String, prefix: String, depth: Int) {
            for (d in children(ctx, tree, id)) {
                if (d.name.startsWith(".")) continue
                if (d.mime == Document.MIME_TYPE_DIR) {
                    if (depth < maxDepth) walk(d.id, prefix + d.name + "/", depth + 1)
                } else {
                    out.put(JSONObject().put("path", prefix + d.name).put("size", d.size).put("mtime", d.mtime))
                }
            }
        }
        walk(rootId, "", 0)
        return out
    }

    /** (folder doc id, file name) for a relative path like "saves/game.sav"; makes missing folders if [create]. */
    private fun parentFor(ctx: Context, tree: Uri, path: String, create: Boolean): Pair<String, String>? {
        val parts = path.split('/', '\\').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (parts.isEmpty()) return null
        var id = DocumentsContract.getTreeDocumentId(tree)
        for (dir in parts.dropLast(1)) {
            val hit = children(ctx, tree, id).firstOrNull { it.name == dir && it.mime == Document.MIME_TYPE_DIR }
            id = if (hit != null) {
                hit.id
            } else if (create) {
                val made = DocumentsContract.createDocument(ctx.contentResolver,
                    DocumentsContract.buildDocumentUriUsingTree(tree, id), Document.MIME_TYPE_DIR, dir) ?: return null
                DocumentsContract.getDocumentId(made)
            } else {
                return null
            }
        }
        return Pair(id, parts.last())
    }

    private fun findFile(ctx: Context, tree: Uri, path: String): Uri? {
        val p = parentFor(ctx, tree, path, false) ?: return null
        val hit = children(ctx, tree, p.first).firstOrNull { it.name == p.second && it.mime != Document.MIME_TYPE_DIR } ?: return null
        return DocumentsContract.buildDocumentUriUsingTree(tree, hit.id)
    }

    private fun createFile(ctx: Context, tree: Uri, path: String): Uri? {
        val p = parentFor(ctx, tree, path, true) ?: return null
        return DocumentsContract.createDocument(ctx.contentResolver,
            DocumentsContract.buildDocumentUriUsingTree(tree, p.first), "application/octet-stream", p.second)
    }

    /** PUTs one file from a linked folder to [url]. {key, path, url, headers} → {status}. */
    fun upload(ctx: Context, a: JSONObject): JSONObject {
        val tree = treeFor(ctx, a.getString("key")) ?: return JSONObject().put("status", 0).put("error", "Folder not linked")
        var conn: HttpURLConnection? = null
        return try {
            val src = findFile(ctx, tree, a.getString("path")) ?: throw IOException("File not found")
            val bytes = ctx.contentResolver.openInputStream(src)?.use { it.readBytes() } ?: throw IOException("Can't read file")
            val c = URL(a.getString("url")).openConnection() as HttpURLConnection
            conn = c
            c.requestMethod = "PUT"
            c.doOutput = true
            c.connectTimeout = 5000
            c.readTimeout = 60000
            applyHeaders(c, a)
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(bytes.size)
            c.outputStream.use { it.write(bytes) }
            JSONObject().put("status", c.responseCode)
        } catch (e: Exception) {
            JSONObject().put("status", 0).put("error", e.message ?: "Upload failed")
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Downloads [url] into a linked folder at relative [path] (overwriting), reporting progress.
     * {id, key, path, url, headers}. Runs on the caller's thread: call it from a background thread.
     */
    fun download(ctx: Context, a: JSONObject, progress: (JSONObject) -> Unit) {
        val id = a.optString("id")
        val tree = treeFor(ctx, a.getString("key"))
        if (tree == null) {
            progress(JSONObject().put("id", id).put("done", true).put("ok", false).put("error", "Folder not linked"))
            return
        }
        var conn: HttpURLConnection? = null
        var created: Uri? = null
        try {
            val c = URL(a.getString("url")).openConnection() as HttpURLConnection
            conn = c
            c.connectTimeout = 5000
            c.readTimeout = 30000
            applyHeaders(c, a)
            if (c.responseCode != 200) throw IOException("Server answered " + c.responseCode)
            val total = c.contentLengthLong
            val path = a.getString("path")
            var target = findFile(ctx, tree, path)
            if (target == null) {
                target = createFile(ctx, tree, path) ?: throw IOException("Couldn't create the file")
                created = target
            }
            var done = 0L
            var last = 0L
            val out = ctx.contentResolver.openOutputStream(target, "wt") ?: throw IOException("Couldn't write the file")
            out.use { o ->
                c.inputStream.use { input ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        done += n
                        val now = System.currentTimeMillis()
                        if (now - last > 400) {
                            last = now
                            progress(JSONObject().put("id", id).put("bytes", done).put("total", total))
                        }
                    }
                }
            }
            if (total > 0 && done < total) throw IOException("Download was cut off")
            progress(JSONObject().put("id", id).put("bytes", done).put("total", total).put("done", true).put("ok", true))
        } catch (e: Exception) {
            val made = created
            if (made != null) {
                try { DocumentsContract.deleteDocument(ctx.contentResolver, made) } catch (ignored: Exception) { }
            }
            progress(JSONObject().put("id", id).put("done", true).put("ok", false).put("error", e.message ?: "Download failed"))
        } finally {
            conn?.disconnect()
        }
    }
}
