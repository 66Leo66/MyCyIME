package com.kingzcheung.xime.clipboard.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.kingzcheung.xime.clipboard.sync.wetype.WeTypeProtocol
import com.kingzcheung.xime.plugin.core.api.ClipboardProfile
import java.io.ByteArrayOutputStream

/**
 * Reads a copied `content://` image and ensures it is in a WeType-compatible format
 * (PNG or JPEG, at most [maxBytes]). Already-valid PNG/JPEG images are passed through untouched.
 */
internal object ClipboardImageSyncCodec {
    private const val MAX_SOURCE_BYTES = 32 * 1024 * 1024

    fun readAndNormalize(context: Context, uri: Uri, maxBytes: Int): SyncedImage? {
        val raw = readBounded(context, uri, MAX_SOURCE_BYTES) ?: return null
        if (raw.isEmpty()) return null
        val detected = WeTypeProtocol.detectImageMime(raw)
        if ((detected == "image/png" || detected == "image/jpeg") && raw.size <= maxBytes) {
            return SyncedImage(
                bytes = raw,
                mimeType = detected,
                sha256 = ClipboardProfile.sha256Hex(raw),
            )
        }
        val transcoded = transcodeToJpegOrPng(raw, maxBytes) ?: return null
        val (bytes, mime) = transcoded
        return SyncedImage(
            bytes = bytes,
            mimeType = mime,
            sha256 = ClipboardProfile.sha256Hex(bytes),
        )
    }

    private fun readBounded(context: Context, uri: Uri, limit: Int): ByteArray? {
        val stream = runCatching { context.contentResolver.openInputStream(uri) }.getOrNull() ?: return null
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > limit) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    private fun transcodeToJpegOrPng(raw: ByteArray, maxBytes: Int): Pair<ByteArray, String>? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while ((bounds.outWidth.toLong() / sampleSize) * (bounds.outHeight / sampleSize) > 16_000_000) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bitmap = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
        try {
            if (bitmap.hasAlpha()) {
                val pngOut = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)) {
                    val bytes = pngOut.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= maxBytes) return bytes to "image/png"
                }
            }
            for (quality in intArrayOf(92, 85, 75, 65)) {
                val jpgOut = ByteArrayOutputStream()
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, jpgOut)) {
                    val bytes = jpgOut.toByteArray()
                    if (bytes.isNotEmpty() && bytes.size <= maxBytes) return bytes to "image/jpeg"
                }
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }
}
