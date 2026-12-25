package com.omega.messenger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Keeps unsent-message tombstones in the encrypted conversation snapshot. */
object UnsendMessageCache {
    private fun sources(event: JSONObject): List<JSONObject> {
        val result = mutableListOf<JSONObject>()
        fun visit(value: Any?, depth: Int) {
            if (depth > 10) return
            when (value) {
                is JSONObject -> {
                    result.add(value)
                    val keys = value.keys()
                    while (keys.hasNext()) visit(value.opt(keys.next()), depth + 1)
                }
                is JSONArray -> for (index in 0 until value.length()) visit(value.opt(index), depth + 1)
            }
        }
        visit(event, 0)
        return result
    }

    fun isUnsendEvent(event: JSONObject): Boolean {
        val raw = sources(event).flatMap { source ->
            listOf("logMessageType", "eventType", "type", "action", "messageType", "class")
                .map { source.optString(it).lowercase().replace('-', '_').replace(' ', '_') }
        }.filter { it.isNotBlank() && it != "null" }.joinToString("_")
        return raw.contains("unsend") || raw.contains("message_removed") ||
            raw.contains("message_deleted") || raw.contains("message_unsent") ||
            raw.contains("message_recall") || raw.contains("recall_message") ||
            raw.contains("message_revoke") || raw.contains("revoke_message")
    }

    fun threadId(event: JSONObject): String {
        val keys = listOf(
            "threadID", "threadId", "threadKey", "thread_id", "conversationId",
            "threadFbId", "thread_fbid", "otherUserFbId", "other_user_id"
        )
        return sources(event).asSequence().flatMap { source ->
            keys.asSequence().map { key -> source.optString(key).trim() }
        }.firstOrNull { it.isNotBlank() && it != "null" && it != "0" }.orEmpty()
    }

    private fun targetId(event: JSONObject): String {
        val preferredKeys = listOf(
            "targetMessageID", "targetMessageId", "target_message_id",
            "unsentMessageID", "unsentMessageId", "unsent_message_id",
            "message_id_to_unsend", "messageID", "messageId", "message_id", "mid"
        )
        val all = sources(event)
        for (key in preferredKeys) {
            val found = all.asSequence().map { it.optString(key).trim() }
                .firstOrNull { it.isNotBlank() && it != "null" && it != "0" }
            if (!found.isNullOrBlank()) return found
        }
        return ""
    }

    private fun messageId(message: JSONObject): String {
        val keys = listOf("messageID", "messageId", "message_id", "mid")
        return keys.asSequence().map { message.optString(it).trim() }
            .firstOrNull { it.isNotBlank() && it != "null" && it != "0" }.orEmpty()
    }

    fun applyTo(messages: JSONArray, event: JSONObject, threadId: String): JSONArray? {
        val id = targetId(event)
        if (threadId.isBlank()) return null
        val values = sources(event)
        val eventSenderId = values.asSequence().map { source ->
            source.optString("senderID").ifBlank { source.optString("senderId") }
        }.firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
        val eventTimestamp = values.asSequence().map { source ->
            source.optString("timestamp").ifBlank { source.optString("timestampMs") }
        }.firstOrNull { it.isNotBlank() && it != "null" }.orEmpty()
        val updated = JSONArray()
        var found = false
        for (index in 0 until messages.length()) {
            val original = messages.optJSONObject(index) ?: continue
            val copy = JSONObject(original.toString())
            val cachedSender = copy.optString("senderID").ifBlank { copy.optString("senderId") }
            val cachedTimestamp = copy.optString("timestamp").ifBlank { copy.optString("timestampMs") }
            val idMatches = id.isNotBlank() && messageId(copy) == id
            val stableFallbackMatches = eventSenderId.isNotBlank() && eventTimestamp.isNotBlank() &&
                cachedSender == eventSenderId && cachedTimestamp == eventTimestamp
            if (idMatches || stableFallbackMatches) {
                // Keep the original body, emoji, attachments, reply context and reactions.
                // Unsend is represented only by a Deleted marker in the renderer.
                copy.put("isDeleted", true)
                copy.put("isUnsent", true)
                found = true
            }
            updated.put(copy)
        }
        if (!found) {
            val timestamp = eventTimestamp.toLongOrNull() ?: (System.currentTimeMillis() / 1000)
            val senderId = eventSenderId
            val senderName = values.asSequence().map { source ->
                source.optString("senderName").ifBlank { source.optString("authorName") }
            }.firstOrNull { it.isNotBlank() && it != "null" } ?: "Facebook user"
            val eventBody = values.asSequence().map { source ->
                source.optString("body").ifBlank { source.optString("text") }
            }.firstOrNull {
                it.isNotBlank() && it != "null" &&
                    !it.equals("This message was unsent", true) &&
                    !it.equals("This message was deleted", true)
            }.orEmpty()
            val eventAttachments = values.asSequence().mapNotNull { it.optJSONArray("attachments") }
                .firstOrNull() ?: JSONArray()
            val tombstone = JSONObject()
                .put("messageID", id)
                .put("threadID", threadId)
                .put("timestamp", timestamp)
                .put("senderID", senderId)
                .put("senderName", senderName)
                .put("type", "message")
                .put("isDeleted", true)
                .put("isUnsent", true)
                .put("body", eventBody.ifBlank { "This message was unsent" })
                .put("attachments", eventAttachments)
            updated.put(tombstone)
        }
        val sorted = JSONArray()
        (0 until updated.length()).mapNotNull { updated.optJSONObject(it) }
            .sortedBy { it.optLong("timestamp", 0L) }
            .forEach { sorted.put(it) }
        return sorted
    }

    @Synchronized
    fun persist(context: Context, userId: String, threadId: String, event: JSONObject) {
        if (userId.isBlank() || threadId.isBlank() || !isUnsendEvent(event)) return
        val cached = MessageCache.load(context, userId, threadId) ?: JSONArray()
        val updated = applyTo(cached, event, threadId) ?: return
        MessageCache.save(context, userId, threadId, updated)
    }
}
