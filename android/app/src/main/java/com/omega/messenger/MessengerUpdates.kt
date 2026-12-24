package com.omega.messenger
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
internal data class MessengerRelease(
    val versionName: String, val versionCode: Long, val notes: String, val apkUrl: String,
    val channel: String, val publishedAtMillis: Long, val serverNowMillis: Long
)
internal object MessengerUpdates {
    private const val OWNER = "nirzon-islam"
    private const val REPO = "OmegA-Messenger-Releases"
    private const val MANIFEST_BASE = "https://raw.githubusercontent.com/$OWNER/$REPO/main/latest-"
    fun latest(channel: String): MessengerRelease {
        val normalizedChannel = channel.lowercase(java.util.Locale.ROOT)
        require(normalizedChannel == "stable" || normalizedChannel == "beta") { "Unsupported update channel" }
        val address = "$MANIFEST_BASE$normalizedChannel.json"
        android.util.Log.i("OmegAUpdates", "Checking $normalizedChannel update manifest")
        AppDebugLog.record("INFO", "UPDATES", "Checking $normalizedChannel update manifest")
        val connection = URL(address).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 12000
            connection.readTimeout = 15000
            connection.requestMethod = "GET"
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Cache-Control", "no-cache")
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
                val diagnostic = "$detail; endpoint=${URL(address).path}; response=${response.replace(Regex("[\\r\\n\\t]+"), " ").take(240)}"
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
            val notes = manifest.optString("notes", "")
            val apkUrl = manifest.optString("apkUrl", "")
            val publishedAtMillis = manifest.optLong("publishedAtMillis", 0L)
            val parsedApk = try { Uri.parse(apkUrl) } catch (_: Exception) { null }
            if (versionName.isBlank() || versionCode <= 0L || publishedAtMillis <= 0L ||
                parsedApk?.scheme != "https" || parsedApk?.host != "github.com" ||
                !parsedApk?.path.orEmpty().contains("/releases/download/")) {
                AppDebugLog.record("ERROR", "UPDATES", "Rejected $normalizedChannel manifest: required metadata or APK URL is invalid")
                throw IllegalStateException("Update manifest is incomplete or contains an invalid APK URL")
            }
            val serverNowMillis = connection.getHeaderFieldDate("Date", System.currentTimeMillis())
            AppDebugLog.record("INFO", "UPDATES", "Found $normalizedChannel version $versionName (code=$versionCode); publishedAt=$publishedAtMillis")
            android.util.Log.i("OmegAUpdates", "Found $normalizedChannel version $versionName (code=$versionCode)")
            return MessengerRelease(versionName, versionCode, notes, apkUrl, normalizedChannel, publishedAtMillis, serverNowMillis)
        } catch (error: Exception) {
            if (error !is IllegalStateException) {
                val diagnostic = "Manifest fetch failed for $normalizedChannel: ${error.javaClass.simpleName}: ${error.message ?: "unknown error"}"
                android.util.Log.e("OmegAUpdates", diagnostic, error)
                AppDebugLog.record("ERROR", "UPDATES", diagnostic)
            }
            throw error
        } finally { connection.disconnect() }
    }
    fun enqueueDownload(context: Context, release: MessengerRelease, recoveryAttempt: Int? = null): Long {
        val request = DownloadManager.Request(Uri.parse(release.apkUrl))
            .setTitle("OmegA Messenger ${release.versionName}")
            .setDescription("Downloading app update")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                when {
                    release.channel == "beta" && recoveryAttempt != null ->
                        "omega-messenger-beta-recovery-$recoveryAttempt-${System.currentTimeMillis()}.apk"
                    release.channel == "beta" -> "omega-messenger-beta.apk"
                    else -> "omega-messenger-stable.apk"
                })
            .setAllowedOverMetered(true).setAllowedOverRoaming(false)
        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        return manager.enqueue(request)
    }
}
