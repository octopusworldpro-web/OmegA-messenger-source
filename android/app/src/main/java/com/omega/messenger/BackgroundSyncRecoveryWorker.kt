package com.omega.messenger

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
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
 * A low-frequency recovery guard for the user-started background messaging service.
 *
 * The foreground service remains responsible for live event polling and history sync.
 * This worker only restarts that service if Android/process death removed it.
 */
class BackgroundSyncRecoveryWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {

    override fun doWork(): Result {
        if (SessionVault.load(applicationContext) == null) return Result.success()
        if (isMessagingServiceRunning()) return Result.success()

        return try {
            val intent = Intent(applicationContext, BackgroundMessagingService::class.java)
                .setAction(BackgroundMessagingService.ACTION_BACKGROUND)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(applicationContext, intent)
            } else {
                applicationContext.startService(intent)
            }
            Result.success()
        } catch (error: Exception) {
            AppDebugLog.recordException(
                "WARN",
                "BACKGROUND_RECOVERY",
                "Could not restart background messaging service",
                error
            )
            Result.retry()
        }
    }

    @Suppress("DEPRECATION")
    private fun isMessagingServiceRunning(): Boolean {
        val manager = applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return manager.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == BackgroundMessagingService::class.java.name
        }
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "omega_background_messaging_recovery"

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
