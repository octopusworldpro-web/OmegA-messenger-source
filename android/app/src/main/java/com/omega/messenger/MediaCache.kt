package com.omega.messenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import java.io.File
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
            BitmapFactory.decodeFile(file.absolutePath)?.also {
                file.setLastModified(System.currentTimeMillis())
            }
        } catch (_: Exception) {
            null
        }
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
