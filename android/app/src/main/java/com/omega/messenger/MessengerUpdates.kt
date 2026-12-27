package com.omega.messenger

import android.net.Uri
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

internal data class MessengerRelease(
    val versionName: String, val versionCode: Long, val notes: String, val apkUrl: String,
    val channel: String, val publishedAtMillis: Long, val serverNowMillis: Long,
    val sha256: String = ""
)

internal object MessengerUpdates {
    private const val OWNER = "nirzon-islam"
    private const val REPO = "OmegA-Messenger-Releases"
    private const val MANIFEST_BASE = "https://raw.githubusercontent.com/$OWNER/$REPO/main/latest-"

    private fun cleanReleaseNotes(raw: String): String =
        raw.lineSequence()
            .filterNot { line ->
                val metadata = line.trim()
                metadata.matches(Regex("OOMEGA_VERSION_CODE:\\s*\\d+")) ||
                    metadata.matches(Regex("OOMEGA_APK_SHA256:\\s*[a-fA-F0-9]{64}"))
            }
            .dropWhile { it.isBlank() }
            .joinToString("\n")
            .trim()
    fun latest(channel: String): MessengerRelease {
        val normalizedChannel = channel.lowercase(java.util.Locale.ROOT)
        require(normalizedChannel == "stable" || normalizedChannel == "beta") { "Unsupported update channel" }
        // Bypass GitHub raw/CDN and URLConnection caches after a release publish.
        val address = "$MANIFEST_BASE$normalizedChannel.json?omega_check=${System.currentTimeMillis()}"
        android.util.Log.i("OmegAUpdates", "Checking fresh $normalizedChannel update manifest")
        AppDebugLog.record("INFO", "UPDATES", "Checking $normalizedChannel update manifest")
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12000
            connection.readTimeout = 15000
            connection.requestMethod = "GET"
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0")
            connection.setRequestProperty("Pragma", "no-cache")
            connection.setRequestProperty("User-Agent", "OmegA-Messenger-Android")
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status !in 200..299) {
                val detail = when (status) {
                    HttpURLConnection.HTTP_NOT_FOUND -> "No $normalizedChannel release manifest has been published yet"
                    HttpURLConnection.HTTP_UNAVAILABLE, HttpURLConnection.HTTP_GATEWAY_TIMEOUT -> "Update service is temporarily unavailable (HTTP $status)"
                    else -> "Update manifest request failed (HTTP $status)"
                }
                val diagnostic = "$detail; endpoint=" + URL(address).path + "; response=" + response.replace(Regex("[\\r\\n\\t]+"), " ").take(240)
                android.util.Log.e("OmegAUpdates", diagnostic)
                AppDebugLog.record("ERROR", "UPDATES", diagnostic)
                throw IllegalStateException(detail)
            }
            val manifest = JSONObject(response)
            val manifestChannel = manifest.optString("channel").lowercase(java.util.Locale.ROOT)
            if (manifestChannel != normalizedChannel) {
                AppDebugLog.record("ERROR", "UPDATES", "Rejected $normalizedChannel manifest: channel mismatch")
                throw IllegalStateException("Update manifest channel mismatch")
            }
            val versionName = manifest.optString("versionName").trim()
            val versionCode = manifest.optLong("versionCode", 0L)
            val notes = cleanReleaseNotes(manifest.optString("notes", ""))
            val apkUrl = manifest.optString("apkUrl", "")
            val sha256 = manifest.optString("sha256", "").trim().lowercase(java.util.Locale.ROOT)
            val publishedAtMillis = manifest.optLong("publishedAtMillis", 0L)
            val parsedApk = try { Uri.parse(apkUrl) } catch (_: Exception) { null }
            if (versionName.isBlank() || versionCode <= 0L || publishedAtMillis <= 0L ||
                parsedApk?.scheme != "https" || parsedApk?.host != "github.com" ||
                !parsedApk?.path.orEmpty().contains("/releases/download/")) {
                AppDebugLog.record("ERROR", "UPDATES", "Rejected $normalizedChannel manifest: required metadata or APK URL is invalid")
                throw IllegalStateException("Update manifest is incomplete or contains an invalid APK URL")
            }
            if (sha256.isNotBlank() && !sha256.matches(Regex("^[a-f0-9]{64}$"))) {
                throw IllegalStateException("Update manifest contains an invalid SHA-256 checksum")
            }
            val serverNowMillis = connection.getHeaderFieldDate("Date", System.currentTimeMillis())
            AppDebugLog.record("INFO", "UPDATES", "Found $normalizedChannel version $versionName (code=$versionCode); publishedAt=$publishedAtMillis")
            android.util.Log.i("OmegAUpdates", "Found $normalizedChannel version $versionName (code=$versionCode)")
            return MessengerRelease(versionName, versionCode, notes, apkUrl, normalizedChannel, publishedAtMillis, serverNowMillis, sha256)
        } catch (error: Exception) {
            if (error !is IllegalStateException) {
                val diagnostic = "Manifest fetch failed for $normalizedChannel: " + error.javaClass.simpleName + ": " + (error.message ?: "unknown error")
                android.util.Log.e("OmegAUpdates", diagnostic, error)
                AppDebugLog.record("ERROR", "UPDATES", diagnostic)
            }
            throw error
        } finally { connection.disconnect() }
    }
}
