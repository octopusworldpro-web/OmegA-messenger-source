package com.omega.messenger

import android.content.Intent

/**
 * Separate-task floating Chat Head host. The full MainActivity UI is reused,
 * while a new bubble selection is delivered to this singleTask window.
 */
class ChatHeadActivity : MainActivity() {
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        routeToChatHeadConversation(intent)
    }

    companion object {
        const val EXTRA_THREAD_ID = "omega_chat_head_thread_id"
        const val EXTRA_THREAD_NAME = "omega_chat_head_thread_name"
        const val EXTRA_AVATAR_URL = "omega_chat_head_avatar_url"
    }
}
