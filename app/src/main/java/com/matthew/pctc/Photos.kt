package com.matthew.pctc

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.util.Size
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream

/**
 * The phone's own photos (what Gallery shows), for PCTC's Album tab.
 * Read-only: PCTC never changes or deletes them. Their ids look like "ms:<MediaStore id>".
 */
object Photos {
    const val PREFIX = "ms:"

    fun permission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE

    fun granted(ctx: Context): Boolean =
        ctx.checkSelfPermission(permission()) == PackageManager.PERMISSION_GRANTED ||
            (Build.VERSION.SDK_INT >= 34 &&
                ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED)

    /** Newest photos first, at most [limit]. PCTC's own captures (Pictures/PCTC) are left out: the album already has them. */
    fun list(ctx: Context, limit: Int): JSONArray {
        val out = JSONArray()
        if (!granted(ctx)) return out
        val pathCol = if (Build.VERSION.SDK_INT >= 29) MediaStore.Images.Media.RELATIVE_PATH
            else @Suppress("DEPRECATION") MediaStore.Images.Media.DATA
        val cols = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            pathCol
        )
        try {
            ctx.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cols, null, null,
                MediaStore.Images.Media.DATE_ADDED + " DESC")?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val iTaken = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val iAdded = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                val iBucket = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val iPath = c.getColumnIndexOrThrow(pathCol)
                while (out.length() < limit && c.moveToNext()) {
                    val path = (c.getString(iPath) ?: "").replace('\\', '/')
                    if (path.contains("Pictures/PCTC/")) continue
                    val taken = if (c.isNull(iTaken)) 0L else c.getLong(iTaken)
                    out.put(JSONObject()
                        .put("id", PREFIX + c.getLong(iId))
                        .put("t", if (taken > 0) taken else c.getLong(iAdded) * 1000)
                        .put("game", c.getString(iBucket) ?: "Photos")
                        .put("phone", true))
                }
            }
        } catch (ignored: Exception) { }
        return out
    }

    /** A photo as a JPEG data URL about [maxW] pixels across (small = grid thumbnail, large = viewer). */
    fun image(ctx: Context, id: String, maxW: Int): String? {
        val mediaId = id.removePrefix(PREFIX).toLongOrNull() ?: return null
        if (!granted(ctx)) return null
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        var bmp: Bitmap = try {
            when {
                // Android keeps ready-made thumbnails, so the grid loads fast.
                Build.VERSION.SDK_INT >= 29 && maxW <= 512 -> ctx.contentResolver.loadThumbnail(uri, Size(maxW, maxW), null)
                // ImageDecoder turns photos upright by itself (camera rotation info).
                Build.VERSION.SDK_INT >= 28 -> ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { decoder, info, _ ->
                    var sample = 1
                    while (maxOf(info.size.width, info.size.height) / (sample * 2) >= maxW) sample *= 2
                    decoder.setTargetSampleSize(sample)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                else -> decodeOld(ctx, uri, maxW) ?: return null
            }
        } catch (e: Exception) { return null }
        if (Build.VERSION.SDK_INT >= 26 && bmp.config == Bitmap.Config.HARDWARE) bmp = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
    }

    /** Older Android (before 9): decode smaller, then rotate using the photo's camera rotation info. */
    private fun decodeOld(ctx: Context, uri: Uri, maxW: Int): Bitmap? {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxW) sample *= 2
        val bmp = cr.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: return null
        val degrees = try {
            cr.openInputStream(uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
            } ?: 0f
        } catch (e: Exception) { 0f }
        if (degrees == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(degrees) }, true)
    }
}
