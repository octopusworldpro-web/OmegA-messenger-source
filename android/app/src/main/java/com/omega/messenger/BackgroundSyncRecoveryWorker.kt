package com.omega.messenger

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Recovery guard for the user-started messaging foreground service.
 *
 * Android restricts background foreground-service launches. The normal service
 * uses START_STICKY for OS process recovery; if Android still leaves it stopped,
 * this worker posts a user-tappable reconnect notice rather than bypassing that
 * restriction or launching the app/service invisibly.
 */
class BackgroundSyncRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (SessionVault.load(applicationContext) == null) return Result.success()
        val prefs = applicationContext.getSharedPreferences("background_recovery", Context.MODE_PRIVATE)
        if (isMessagingServiceRunning()) {
            prefs.edit().remove("last_recovery_notice_at").apply()
            return Result.success()
        }

        val now = System.currentTimeMillis()
        val lastNotice = prefs.getLong("last_recovery_notice_at", 0L)
        if (now - lastNotice >= NOTICE_COOLDOWN_MS) {
            postReconnectNotice()
            prefs.edit().putLong("last_recovery_notice_at", now).apply()
        }
        AppDebugLog.record(
            "WARN",
            "BACKGROUND_RECOVERY",
            "Saved session exists but background service is not running; user reconnect notice evaluated"
        )
        return Result.success()
    }

    @Suppress("DEPRECATION")
    private fun isMessagingServiceRunning(): Boolean {
        val manager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == BackgroundMessagingService::class.java.name
        }
    }

    private fun postReconnectNotice() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(applicationContext, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Background connection recovery",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "A reminder when Android has stopped the background connection"
                    setShowBadge(false)
                }
            )
        }

        val openApp = Intent(applicationContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val pendingIntent = PendingIntent.getActivity(
            applicationContext,
            4303,
            openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("OmegA Messenger connection paused")
            .setContentText("Open the app to restore background message sync.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        NotificationManagerCompat.from(applicationContext).notify(NOTIFICATION_ID, notification)
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "omega_background_messaging_recovery"
        private const val CHANNEL_ID = "omega_background_recovery"
        private const val NOTIFICATION_ID = 4303
        private const val NOTICE_COOLDOWN_MS = 2 * 60 * 60 * 1000L

        fun enqueue(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = PeriodicWorkRequestBuilder<BackgroundSyncRecoveryWorker>(
                15, TimeUnit.MINUTES
            )
                .setConstraints(constraints)
                .setBackoffCriteria(
                    androidx.work.BackoffPolicy.EXPONENTIAL,
                    30,
                    TimeUnit.SECONDS
                )
                .build()
            WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }
    }
}
