package com.omega.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import java.io.File
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Bounded app-private disk cache for ordinary image media and avatars.
 * View-once media must never be passed to this cache.
 */
object MediaCache {
    private const val MAX_BYTES = 128L * 1024L * 1024L
    private const val MAX_IMAGE_BYTES = 16L * 1024L * 1024L

    private fun directory(context: Context): File =
        File(context.filesDir, "omega_media").apply { if (!exists()) mkdirs() }

    private fun cacheFile(context: Context, url: String): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(url.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory(context), "$digest.img")
    }

    @Synchronized
    fun load(context: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        val file = cacheFile(context, url)
        if (!file.isFile || file.length() !in 1..MAX_IMAGE_BYTES) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, options)?.also {
                file.setLastModified(System.currentTimeMillis())
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Download a bounded image payload, decode a display-sized bitmap, then cache it. */
    fun fetch(context: Context, url: String): Bitmap? {
        if (url.isBlank()) return null
        val connection = URL(url).openConnection()
        connection.connectTimeout = 10000
        connection.readTimeout = 15000
        connection.setRequestProperty("User-Agent", "Mozilla/5.0")
        try {
            val bytes = connection.getInputStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_IMAGE_BYTES) throw IOException("Image exceeds the preview cache limit")
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
                try { save(context, url, bitmap) }
                catch (error: Exception) { android.util.Log.w("OmegAMedia", "Image cache save failed", error) }
                return bitmap
            } finally {
                bytes.fill(0)
            }
        } finally {
            (connection as? HttpURLConnection)?.disconnect()
        }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (width / (sample * 2) >= 1024 && height / (sample * 2) >= 1024) {
            sample *= 2
        }
        while (width / sample > 1536 || height / sample > 1536) sample *= 2
        return sample
    }

    @Synchronized
    fun save(context: Context, url: String, bitmap: Bitmap) {
        if (url.isBlank()) return
        val directory = directory(context)
        val target = cacheFile(context, url)
        val atomic = AtomicFile(target)
        var stream: java.io.FileOutputStream? = null
        try {
            val output = atomic.startWrite()
            stream = output
            if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                throw java.io.IOException("Could not encode cached image")
            }
            atomic.finishWrite(output)
            stream = null
            trim(directory, target)
        } catch (error: Exception) {
            stream?.let { atomic.failWrite(it) }
            throw error
        }
    }

    private fun trim(directory: File, newest: File) {
        val files = directory.listFiles()?.filter { it.isFile && it.extension == "img" } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_BYTES) return
        for (file in files.filter { it != newest }.sortedBy { it.lastModified() }) {
            if (total <= MAX_BYTES) break
            val size = file.length()
            if (file.delete()) total -= size
        }
    }
}
