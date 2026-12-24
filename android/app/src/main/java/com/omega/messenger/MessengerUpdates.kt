package com.omega.messenger
import android.app.DownloadManager
import android.content.Context
import android.content.pm.PackageManager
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
    private const val DOWNLOAD_PROVIDER_PACKAGE = "com.android.providers.downloads"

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

    private fun verifyDownloadProvider(context: Context) {
        val provider = try {
            context.packageManager.getApplicationInfo(DOWNLOAD_PROVIDER_PACKAGE, 0)
        } catch (error: PackageManager.NameNotFoundException) {
            val message = "Android Download Manager system component is unavailable. Check Settings > Apps > Show system apps > Download Manager."
            AppDebugLog.record("ERROR", "UPDATES", "Download provider package is not installed or visible")
            throw IllegalStateException(message, error)
        }
        val enabledSetting = try {
            context.packageManager.getApplicationEnabledSetting(DOWNLOAD_PROVIDER_PACKAGE)
        } catch (_: Exception) {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        val disabled = !provider.enabled || enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            enabledSetting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        if (disabled) {
            val message = "Android Download Manager is disabled. Enable it in Settings > Apps > Show system apps > Download Manager, then retry."
            AppDebugLog.record("ERROR", "UPDATES", "Download provider is disabled (enabledSetting=$enabledSetting)")
            throw IllegalStateException(message)
        }
        AppDebugLog.record("INFO", "UPDATES", "Android Download Manager provider is installed and enabled (enabledSetting=$enabledSetting)")
    }

    fun enqueueDownload(context: Context, release: MessengerRelease, recoveryAttempt: Int? = null): Long {
        if (release.channel == "beta") verifyDownloadProvider(context)
        val filename = when {
            release.channel == "beta" && recoveryAttempt != null ->
                "omega-messenger-beta-${release.versionCode}-recovery-$recoveryAttempt-${System.currentTimeMillis()}.apk"
            release.channel == "beta" ->
                "omega-messenger-beta-${release.versionCode}-${System.currentTimeMillis()}.apk"
            else -> "omega-messenger-stable.apk"
        }
        val request = DownloadManager.Request(Uri.parse(release.apkUrl))
            .setTitle("OmegA Messenger ${release.versionName}")
            .setDescription("Downloading app update")
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, filename)
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(false)
        if (release.channel == "beta") {
            request.addRequestHeader("User-Agent", "OmegA-Messenger-Android")
            request.addRequestHeader("Accept", "application/vnd.android.package-archive,application/octet-stream;q=0.9,*/*;q=0.8")
        }

        val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        if (release.channel != "beta") return manager.enqueue(request)
        return try {
            val downloadId = manager.enqueue(request)
            if (downloadId <= 0L) {
                AppDebugLog.record("ERROR", "UPDATES", "DownloadManager.enqueue returned invalid id=$downloadId (channel=${release.channel}, filename=$filename)")
                throw IllegalStateException("Android Download Manager did not accept the download request.")
            }
            AppDebugLog.record("INFO", "UPDATES", "DownloadManager accepted request (id=$downloadId, channel=${release.channel}, filename=$filename, host=${Uri.parse(release.apkUrl).host})")
            android.util.Log.i("OmegAUpdates", "DownloadManager accepted request id=$downloadId channel=${release.channel}")
            downloadId
        } catch (error: Exception) {
            val diagnostic = "DownloadManager enqueue failed (${error.javaClass.simpleName}): ${error.message ?: "unknown error"}; channel=${release.channel}; host=${Uri.parse(release.apkUrl).host}"
            AppDebugLog.record("ERROR", "UPDATES", diagnostic)
            android.util.Log.e("OmegAUpdates", diagnostic, error)
            throw error
        }
    }
}
