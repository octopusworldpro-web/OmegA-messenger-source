package com.omega.messenger

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** One-slot private updater shared by Stable and Beta. */
internal object PrivateUpdateDownloader {
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(Long, Long, String, String?) -> Unit>()
    private val cancelled = AtomicBoolean(false)
    @Volatile private var running = false
    @Volatile private var activeCall: okhttp3.Call? = null
    @Volatile private var workerThread: Thread? = null
    @Volatile private var notificationContext: Context? = null
    @Volatile private var notificationRelease: MessengerRelease? = null

    private fun directory(context: Context) = File(context.filesDir, "updates").apply { mkdirs() }
    private fun partial(context: Context) = File(directory(context), "messenger-update.apk.part")
    private fun apk(context: Context) = File(directory(context), "messenger-update.apk")
    private fun metadata(context: Context) = File(directory(context), "metadata.json")


    fun hasPending(context: Context): Boolean = metadata(context).isFile &&
        (partial(context).isFile || apk(context).isFile)

    fun prepare(context: Context, release: MessengerRelease) {
        require(release.channel == "stable" || release.channel == "beta")
        synchronized(lock) {
            val file = metadata(context)
            val old = try { if (file.isFile) JSONObject(file.readText()) else JSONObject() } catch (_: Exception) { JSONObject() }
            val same = old.optString("apkUrl") == release.apkUrl &&
                old.optLong("versionCode") == release.versionCode &&
                old.optString("sha256").equals(release.sha256, true)
            if (!same) {
                partial(context).delete()
                apk(context).delete()
                file.delete()
            }
            val json = if (same) old else JSONObject()
            json.put("versionName", release.versionName)
                .put("versionCode", release.versionCode)
                .put("notes", release.notes)
                .put("apkUrl", release.apkUrl)
                .put("channel", release.channel)
                .put("publishedAtMillis", release.publishedAtMillis)
                .put("serverNowMillis", release.serverNowMillis)
                .put("sha256", release.sha256.lowercase())
            saveMetadata(metadata(context), json)
        }
    }

    fun savedRelease(context: Context): MessengerRelease? {
        return try {
            val file = metadata(context)
            if (!file.isFile) null else {
                val json = JSONObject(file.readText())
                MessengerRelease(
                    json.optString("versionName"), json.optLong("versionCode"),
                    json.optString("notes"), json.optString("apkUrl"),
                    json.optString("channel"), json.optLong("publishedAtMillis"),
                    json.optLong("serverNowMillis"), json.optString("sha256")
                ).takeIf { it.versionName.isNotBlank() && it.apkUrl.isNotBlank() }
            }
        } catch (_: Exception) { null }
    }

    fun completedFile(context: Context): File? = apk(context).takeIf { it.isFile && it.length() > 0L }

    fun cleanupIfInstalled(context: Context) {
        val release = savedRelease(context) ?: return
        val installed = try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val currentCode = if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
            currentCode
        } catch (_: Exception) { 0L }
        if (installed >= release.versionCode && release.versionCode > 0L) clear(context)
    }

    fun clear(context: Context) {
        cancel()
        synchronized(lock) {
            partial(context).delete()
            apk(context).delete()
            metadata(context).delete()
        }
    }

    fun cancel() {
        cancelled.set(true)
        activeCall?.cancel()
        workerThread?.interrupt()
    }

    private fun saveMetadata(file: File, json: JSONObject) {
        val temp = File(file.parentFile, "metadata.json.tmp")
        temp.writeText(json.toString())
        if (file.exists() && !file.delete()) throw IllegalStateException("Could not replace update metadata")
        if (!temp.renameTo(file)) throw IllegalStateException("Could not save update metadata")
    }

    private fun digest(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                md.update(buffer, 0, count)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun start(context: Context, release: MessengerRelease, listener: (Long, Long, String, String?) -> Unit) {
        listeners.add(listener)
        notificationContext = context.applicationContext
        notificationRelease = release
        UpdateDownloadNotificationService.start(context.applicationContext, release)
        synchronized(lock) {
            if (running) return
            running = true
            cancelled.set(false)
        }
        val worker = Thread({
            try {
                val file = download(context.applicationContext, release)
                publish(file.length(), file.length(), "complete", null)
            } catch (error: InterruptedIOException) {
                publish(partial(context).length(), -1L, "cancelled", error.message)
            } catch (error: Exception) {
                Log.e("OmegAUpdates", "Private " + release.channel + " update download failed", error)
                AppDebugLog.record("ERROR", "UPDATES", "Private " + release.channel + " download failed: " + error.javaClass.simpleName + ": " + (error.message ?: "unknown error"))
                publish(partial(context).length(), -1L, "error", error.message ?: "Update download failed")
            } finally {
                synchronized(lock) {
                    running = false
                    listeners.clear()
                    activeCall = null
                    workerThread = null
                    notificationContext = null
                    notificationRelease = null
                }
            }
        }, "omega-private-update").apply { isDaemon = true }
        workerThread = worker
        worker.start()
    }

    private fun publish(downloaded: Long, total: Long, state: String, error: String?) {
        val appContext = notificationContext
        val release = notificationRelease
        if (appContext != null && release != null) {
            UpdateDownloadNotificationService.update(appContext, release, downloaded, total, state, error)
        }
        listeners.forEach { callback -> try { callback(downloaded, total, state, error) } catch (_: Exception) { } }
    }

    private fun download(context: Context, release: MessengerRelease): File {
        require(release.sha256.matches(Regex("^[a-fA-F0-9]{64}$"))) {
            "This release has no valid SHA-256 checksum. Update manifest must be refreshed before installation."
        }
        val part = partial(context)
        val target = apk(context)
        val metaFile = metadata(context)
        var meta = try { if (metaFile.isFile) JSONObject(metaFile.readText()) else JSONObject() } catch (_: Exception) { JSONObject() }
        val sameRelease = meta.optString("apkUrl") == release.apkUrl &&
            meta.optString("versionName") == release.versionName &&
            meta.optLong("versionCode") == release.versionCode &&
            meta.optString("sha256").equals(release.sha256, true)
        if (!sameRelease) {
            part.delete()
            target.delete()
            meta = JSONObject()
        }
        if (target.isFile && target.length() > 0L) {
            if (digest(target).equals(release.sha256, true)) return target
            target.delete()
        }
        meta.put("versionName", release.versionName)
            .put("versionCode", release.versionCode)
            .put("notes", release.notes)
            .put("apkUrl", release.apkUrl)
            .put("channel", release.channel)
            .put("publishedAtMillis", release.publishedAtMillis)
            .put("serverNowMillis", release.serverNowMillis)
            .put("sha256", release.sha256.lowercase())
        saveMetadata(metaFile, meta)

        var attempt = 0
        while (attempt < 10) {
            if (cancelled.get()) throw InterruptedIOException("Download cancelled")
            var offset = part.length()
            val etag = meta.optString("etag")
            val lastModified = meta.optString("lastModified")
            if (offset > 0L && etag.isBlank() && lastModified.isBlank()) {
                part.delete()
                offset = 0L
            }
            val requestBuilder = Request.Builder()
                .url(release.apkUrl)
                .header("User-Agent", "OmegA-Messenger-Android")
                .header("Accept", "application/vnd.android.package-archive,application/octet-stream;q=0.9,*/*;q=0.8")
            if (offset > 0L) {
                requestBuilder.header("Range", "bytes=" + offset + "-")
                requestBuilder.header("If-Range", if (etag.isNotBlank()) etag else lastModified)
            }
            try {
                val call = client.newCall(requestBuilder.get().build())
                activeCall = call
                try {
                    call.execute().use { response ->
                    if (offset > 0L) {
                        val range = response.header("Content-Range").orEmpty()
                        val rangeStart = Regex("^bytes (\\d+)-\\d+/(?:\\d+|\\*)$").find(range)?.groupValues?.get(1)?.toLongOrNull()
                        val responseEtag = response.header("ETag").orEmpty()
                        val responseModified = response.header("Last-Modified").orEmpty()
                        val validatorMatches = (etag.isNotBlank() && responseEtag == etag) ||
                            (etag.isBlank() && lastModified.isNotBlank() && responseModified == lastModified)
                        if (response.code == 200 || response.code == 416 || response.code != 206 ||
                            rangeStart != offset || !validatorMatches) {
                            part.delete()
                            meta.remove("etag")
                            meta.remove("lastModified")
                            meta.put("expectedLength", -1L)
                            saveMetadata(metaFile, meta)
                            attempt++
                            return@use
                        }
                    } else if (response.code !in 200..299) {
                        if (response.code in 400..499 && response.code != 408 && response.code != 429) {
                            throw IllegalStateException("Update server returned HTTP " + response.code)
                        }
                        throw java.io.IOException("Update server returned HTTP " + response.code)
                    }
                    val body = response.body ?: throw java.io.IOException("Update server returned an empty response")
                    val responseEtag = response.header("ETag").orEmpty()
                    val responseModified = response.header("Last-Modified").orEmpty()
                    if (responseEtag.isNotBlank()) meta.put("etag", responseEtag)
                    if (responseModified.isNotBlank()) meta.put("lastModified", responseModified)
                    val contentRange = response.header("Content-Range").orEmpty()
                    val totalFromRange = Regex("^bytes \\d+-\\d+/(\\d+)$").find(contentRange)?.groupValues?.get(1)?.toLongOrNull()
                    val expectedTotal = totalFromRange ?: if (body.contentLength() >= 0L) offset + body.contentLength() else meta.optLong("expectedLength", -1L)
                    meta.put("expectedLength", expectedTotal)
                    saveMetadata(metaFile, meta)
                    FileOutputStream(part, offset > 0L).use { output ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(64 * 1024)
                            var downloaded = offset
                            var lastPublish = 0L
                            while (true) {
                                if (cancelled.get()) throw InterruptedIOException("Download cancelled")
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                                downloaded += count
                                if (downloaded - lastPublish >= 256 * 1024L) {
                                    publish(downloaded, expectedTotal, "downloading", null)
                                    lastPublish = downloaded
                                }
                            }
                            output.fd.sync()
                        }
                    }
                    val actual = part.length()
                    if (expectedTotal > 0L && actual != expectedTotal) throw java.io.IOException("Download interrupted at " + actual + " of " + expectedTotal + " bytes")
                    val actualSha = digest(part)
                    if (!actualSha.equals(release.sha256, true)) {
                        part.delete()
                        throw IllegalStateException("Downloaded APK SHA-256 does not match the release manifest. The file was discarded.")
                    }
                    if (target.exists() && !target.delete()) throw IllegalStateException("Could not replace previous update APK")
                    if (!part.renameTo(target)) throw IllegalStateException("Could not finalize the downloaded APK")
                    meta.put("complete", true).put("downloadedBytes", target.length())
                    saveMetadata(metaFile, meta)
                    return target
                    }
                } finally {
                    if (activeCall === call) activeCall = null
                }
            } catch (error: java.io.IOException) {
                if (cancelled.get()) throw InterruptedIOException("Download cancelled")
                attempt++
                if (attempt >= 10) throw error
                publish(part.length(), meta.optLong("expectedLength", -1L), "retrying", "Connection interrupted; retrying automatically (" + attempt + "/9)")
                try { Thread.sleep((1000L shl (attempt - 1).coerceAtMost(5)).coerceAtMost(30000L)) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); throw InterruptedIOException("Download interrupted") }
            }
        }
        if (target.isFile && target.length() > 0L && digest(target).equals(release.sha256, true)) return target
        throw java.io.IOException("Update download could not be resumed after repeated network interruptions")
    }
}
