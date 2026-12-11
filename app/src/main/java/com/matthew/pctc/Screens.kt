package com.matthew.pctc

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * PCTC's screenshot album. Shots are kept in the app's private folder (the in-PCTC album)
 * and also copied to Pictures/PCTC so they show up in Gallery for sharing.
 */
object Screens {
    private fun dir(ctx: Context) = File(ctx.filesDir, "screens").apply { mkdirs() }

    private fun safe(s: String) = s.replace(Regex("[^A-Za-z0-9 _.-]"), "").trim().take(40)

    fun save(ctx: Context, bmp: Bitmap, game: String): File {
        val t = System.currentTimeMillis()
        val name = "${t}_${safe(game).ifEmpty { "PCTC" }}.jpg"
        val file = File(dir(ctx), name)
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "PCTC_$name")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PCTC")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                if (uri != null) ctx.contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
            } catch (ignored: Exception) { }
        }
        return file
    }

    fun list(ctx: Context): JSONArray {
        val out = JSONArray()
        dir(ctx).listFiles { f -> f.name.endsWith(".jpg") }
            ?.sortedByDescending { it.name }
            ?.forEach { f ->
                val parts = f.nameWithoutExtension.split("_", limit = 2)
                out.put(JSONObject()
                    .put("id", f.name)
                    .put("t", parts[0].toLongOrNull() ?: f.lastModified())
                    .put("game", if (parts.size > 1) parts[1] else ""))
            }
        return out
    }

    private fun file(ctx: Context, id: String): File? {
        if (id.contains("/") || id.contains("..")) return null
        val f = File(dir(ctx), id)
        return if (f.exists()) f else null
    }

    fun image(ctx: Context, id: String, maxW: Int): String? {
        val f = file(ctx, id) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW) sample *= 2
        val bmp = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    fun delete(ctx: Context, id: String): Boolean = file(ctx, id)?.delete() ?: false
}
