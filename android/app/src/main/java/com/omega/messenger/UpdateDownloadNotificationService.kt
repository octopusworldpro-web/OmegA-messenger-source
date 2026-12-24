package com.omega.messenger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Keeps the private APK transfer visible while the app is backgrounded.
 * The APK itself remains in the app-private updates directory.
 */
internal class UpdateDownloadNotificationService : Service() {
    private lateinit var manager: NotificationManager
    private var releaseName = "OmegA Messenger update"

    override fun onCreate() {
        super.onCreate()
        manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "App updates", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress of OmegA Messenger app updates"
                    setShowBadge(false)
                }
            )
        }
        startForeground(NOTIFICATION_ID, buildNotification("Preparing download", 0, false, ongoing = true))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        releaseName = intent?.getStringExtra(EXTRA_RELEASE).orEmpty().ifBlank { releaseName }
        val state = intent?.getStringExtra(EXTRA_STATE) ?: "starting"
        val downloaded = intent?.getLongExtra(EXTRA_DOWNLOADED, 0L) ?: 0L
        val total = intent?.getLongExtra(EXTRA_TOTAL, -1L) ?: -1L
        val error = intent?.getStringExtra(EXTRA_ERROR)
        when (state) {
            "complete" -> {
                manager.notify(NOTIFICATION_ID, buildNotification("Download complete · Ready to install", 100, true, ongoing = false))
                stopForeground(false)
                stopSelf(startId)
            }
            "error" -> {
                manager.notify(NOTIFICATION_ID, buildNotification(error ?: "Download failed", 0, false, ongoing = false))
                stopForeground(false)
                stopSelf(startId)
            }
            "cancelled" -> {
                manager.notify(NOTIFICATION_ID, buildNotification("Download paused", 0, false, ongoing = false))
                stopForeground(false)
                stopSelf(startId)
            }
            else -> {
                val percent = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 100) else 0
                val detail = when (state) {
                    "retrying" -> error ?: "Connection interrupted · retrying"
                    else -> if (total > 0L) "$percent% · ${formatBytes(downloaded)} of ${formatBytes(total)}"
                        else "${formatBytes(downloaded)} downloaded"
                }
                manager.notify(NOTIFICATION_ID, buildNotification(detail, percent, total > 0L, ongoing = true))
            }
        }
        return START_NOT_STICKY
    }

    private fun buildNotification(text: String, progress: Int, determinate: Boolean, ongoing: Boolean): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (ongoing) "Downloading OmegA Messenger" else releaseName)
            .setContentText(text)
            .setContentIntent(openApp)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ongoing) builder.setProgress(100, progress, !determinate)
        return builder.build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "omega_update_downloads"
        private const val NOTIFICATION_ID = 74021
        private const val EXTRA_RELEASE = "release"
        private const val EXTRA_STATE = "state"
        private const val EXTRA_DOWNLOADED = "downloaded"
        private const val EXTRA_TOTAL = "total"
        private const val EXTRA_ERROR = "error"

        fun start(context: Context, release: MessengerRelease) {
            val intent = Intent(context, UpdateDownloadNotificationService::class.java)
                .putExtra(EXTRA_RELEASE, "OmegA Messenger ${release.versionName}")
                .putExtra(EXTRA_STATE, "starting")
            ContextCompat.startForegroundService(context, intent)
        }

        fun update(context: Context, release: MessengerRelease, downloaded: Long, total: Long, state: String, error: String?) {
            val intent = Intent(context, UpdateDownloadNotificationService::class.java)
                .putExtra(EXTRA_RELEASE, "OmegA Messenger ${release.versionName}")
                .putExtra(EXTRA_STATE, state)
                .putExtra(EXTRA_DOWNLOADED, downloaded)
                .putExtra(EXTRA_TOTAL, total)
                .putExtra(EXTRA_ERROR, error)
            try {
                context.startService(intent)
            } catch (_: Exception) {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        private fun formatBytes(bytes: Long): String {
            if (bytes < 1024L) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024.0) return String.format(java.util.Locale.US, "%.1f KB", kb)
            return String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0)
        }
    }
}
