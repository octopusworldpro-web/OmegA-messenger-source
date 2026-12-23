package com.omega.messenger

import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolves Messenger/FCA reply metadata without assuming that the reply object
 * is always at the top level. It deliberately requires a reply/quote context
 * before treating a nested message as the quoted message.
 */
object ReplyMetadata {
    private val replyKey = Regex("reply|quote|repl(y|ied)|referenc|source.?message", RegexOption.IGNORE_CASE)
    private val messageIdKeys = setOf(
        "messageid", "message_id", "messageid", "mid", "reply_source_id",
        "reply_source_message_id", "replytomessageid", "reply_to_message_id",
        "repliedtomessageid", "quotedmessageid", "quoted_message_id",
        "targetmessageid", "target_message_id", "source_message_id"
    )
    private val bodyKeys = arrayOf(
        "body", "snippet", "text", "messageText", "message_text", "content"
    )

    fun resolve(message: JSONObject, history: JSONArray): JSONObject? {
        val currentId = messageId(message)
        val byId = HashMap<String, JSONObject>()
        for (index in 0 until history.length()) {
            val item = history.optJSONObject(index) ?: continue
            val id = messageId(item)
            if (id.isNotBlank() && id != currentId) byId[id] = item
        }

        fun lookup(idValue: String): JSONObject? {
            val id = idValue.trim().takeIf { it.isNotEmpty() && it != "null" && it != currentId } ?: return null
            return byId[id]
        }

        fun hasMessageContent(value: JSONObject): Boolean {
            if (bodyKeys.any { key ->
                    val text = value.optString(key)
                    text.isNotBlank() && text != "null"
                }) return true
            val nestedMessage = value.optJSONObject("message")
            val nestedText = nestedMessage?.optString("text").orEmpty()
            if (nestedText.isNotBlank() && nestedText != "null") return true
            if ((value.optJSONArray("attachments")?.length() ?: 0) > 0) return true
            if ((value.optJSONArray("blob_attachments")?.length() ?: 0) > 0) return true
            val media = value.optJSONObject("attachment")
            return media != null && media.length() > 0
        }

        fun normalizeEmbeddedMessage(value: JSONObject): JSONObject {
            val normalized = JSONObject(value.toString())
            val id = messageId(value)
            if (id.isNotBlank()) normalized.put("messageID", id)

            val nestedMessage = value.optJSONObject("message")
            val nestedText = nestedMessage?.optString("text").orEmpty()
            if (normalized.optString("body").isBlank() && nestedText.isNotBlank() && nestedText != "null") {
                normalized.put("body", nestedText)
            }
            if (normalized.optString("snippet").isBlank()) {
                val nestedSnippet = nestedMessage?.optString("snippet").orEmpty()
                if (nestedSnippet.isNotBlank() && nestedSnippet != "null") normalized.put("snippet", nestedSnippet)
            }

            val sender = value.optJSONObject("message_sender")
            if (normalized.optString("senderID").isBlank()) {
                val senderId = sender?.optString("id").orEmpty()
                if (senderId.isNotBlank() && senderId != "null") normalized.put("senderID", senderId)
            }
            if (normalized.optString("senderName").isBlank()) {
                val senderName = sender?.optString("name").orEmpty()
                    .ifBlank { sender?.optString("full_name").orEmpty() }
                    .ifBlank { sender?.optString("short_name").orEmpty() }
                if (senderName.isNotBlank() && senderName != "null") normalized.put("senderName", senderName)
            }
            if (normalized.optJSONArray("attachments") == null &&
                (value.optJSONArray("blob_attachments")?.length() ?: 0) > 0) {
                normalized.put("hasReplyAttachments", true)
            }
            return normalized
        }

        fun findEmbeddedId(value: JSONObject): String? {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val normalized = key.lowercase().replace("-", "").replace(".", "")
                if (normalized in messageIdKeys) {
                    val id = value.optString(key).trim()
                    if (id.isNotBlank() && id != "null") return id
                }
            }
            return null
        }

        fun walk(node: Any?, depth: Int, inReplyContext: Boolean): JSONObject? {
            if (depth > 12) return null
            when (node) {
                is JSONObject -> {
                    if (inReplyContext) {
                        findEmbeddedId(node)?.let { lookup(it)?.let { found -> return found } }
                        if (hasMessageContent(node) && messageId(node) != currentId) return normalizeEmbeddedMessage(node)
                    }

                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = node.opt(key)
                        val keyIsReply = replyKey.containsMatchIn(key)
                        val context = inReplyContext || keyIsReply
                        when (value) {
                            is JSONObject -> {
                                if (context) {
                                    findEmbeddedId(value)?.let { lookup(it)?.let { found -> return found } }
                                    if (hasMessageContent(value) && messageId(value) != currentId) return normalizeEmbeddedMessage(value)
                                }
                                walk(value, depth + 1, context)?.let { return it }
                            }
                            is JSONArray -> {
                                for (index in 0 until value.length()) {
                                    walk(value.opt(index), depth + 1, context)?.let { return it }
                                }
                            }
                            is String -> {
                                if (context && (keyIsReply || key.lowercase().replace("_", "") in messageIdKeys)) {
                                    lookup(value)?.let { return it }
                                    val trimmed = value.trim()
                                    if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                                        try {
                                            walk(JSONObject(trimmed), depth + 1, true)?.let { return it }
                                        } catch (_: Exception) { }
                                    }
                                }
                            }
                        }
                    }
                }
                is JSONArray -> {
                    for (index in 0 until node.length()) {
                        walk(node.opt(index), depth + 1, inReplyContext)?.let { return it }
                    }
                }
            }
            return null
        }

        return walk(message, 0, false)
    }

    fun messageId(message: JSONObject): String {
        for (key in arrayOf("messageID", "messageId", "message_id", "mid")) {
            val id = message.optString(key).trim()
            if (id.isNotBlank() && id != "null") return id
        }
        return ""
    }

    fun previewText(message: JSONObject): String {
        for (key in bodyKeys) {
            val text = message.optString(key).trim()
            if (text.isNotBlank() && text != "null") return text
        }
        val attachments = message.optJSONArray("attachments")
        if ((attachments?.length() ?: 0) > 0 ||
            (message.optJSONArray("blob_attachments")?.length() ?: 0) > 0 ||
            message.optBoolean("hasReplyAttachments", false) ||
            message.optJSONObject("attachment") != null) return "Attachment"
        return "Message"
    }

    fun senderId(message: JSONObject): String =
        message.optString("senderID").ifBlank { message.optString("senderId") }
            .ifBlank { message.optString("author") }
}
