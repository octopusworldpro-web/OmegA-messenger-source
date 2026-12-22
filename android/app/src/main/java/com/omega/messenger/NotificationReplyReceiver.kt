package com.omega.messenger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.RemoteInput

class NotificationReplyReceiver : BroadcastReceiver() {
    companion object {
        const val EXTRA_THREAD_ID = "thread_id"
        const val EXTRA_NOTIFICATION_ID = "notification_id"
        private const val REPLY_KEY = "omega_reply_text"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val threadId = intent.getStringExtra(EXTRA_THREAD_ID).orEmpty()
        val reply = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(REPLY_KEY)?.toString()?.trim().orEmpty()
        if (threadId.isBlank() || reply.isBlank()) return
        val serviceIntent = Intent(context, BackgroundMessagingService::class.java)
            .setAction(BackgroundMessagingService.ACTION_REPLY)
            .putExtra(EXTRA_THREAD_ID, threadId)
            .putExtra(EXTRA_NOTIFICATION_ID, intent.getIntExtra(EXTRA_NOTIFICATION_ID, threadId.hashCode()))
            .putExtra(BackgroundMessagingService.EXTRA_REPLY_TEXT, reply)
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) context.startForegroundService(serviceIntent)
            else context.startService(serviceIntent)
        } catch (error: Exception) {
            android.util.Log.e("OmegaBackground", "Could not start reply handler", error)
        }
    }
}
