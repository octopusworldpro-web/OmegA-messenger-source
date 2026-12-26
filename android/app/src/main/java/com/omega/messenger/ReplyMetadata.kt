package com.omega.messenger

import org.json.JSONArray
import org.json.JSONObject

/**
 * Resolve Messenger/FCA and Matrix-style reply relations to the exact original
 * message in the loaded conversation history. Never infer a target from text.
 */
object ReplyMetadata {
    private val replyKey = Regex("reply|quote|reference|source.?message|relates.?to", RegexOption.IGNORE_CASE)
    private val messageIdKeys = setOf(
        "messageid", "mid", "replysourceid", "replysourcemessageid",
        "replysourcefbid", "replysourcemessagefbid", "replytomessageid",
        "replytomessagefbid", "replymessageid", "replymessagefbid", "replymid",
        "replytoid", "repliedtomessageid", "repliedtomessagefbid", "repliedtomid",
        "quotedmessageid", "quotedmessagefbid", "quotedmid", "quotedid",
        "targetmessageid", "targetid", "parentmessageid", "sourcemessageid", "eventid"
    )
    private val bodyKeys = arrayOf(
        "body", "snippet", "text", "messageText", "message_text"
    )

    private fun normalizedKey(key: String): String =
        key.lowercase().filter { it.isLetterOrDigit() }

    fun resolve(message: JSONObject, history: JSONArray): JSONObject? {
        val currentId = messageId(message)
        val byId = HashMap<String, JSONObject>()
        fun addIdAliases(value: JSONObject, target: JSONObject) {
            // Index common FCA/GraphQL aliases so reply references match history rows
            // even when the two payloads use different ID field names.
            for (key in arrayOf(
                "messageID", "messageId", "message_id", "mid", "event_id", "eventId",
                "stanzaId", "stanza_id", "id"
            )) {
                val alias = value.optString(key).trim()
                if (alias.isNotBlank() && alias != "null" && alias != currentId) {
                    if (!byId.containsKey(alias)) byId[alias] = target
                }
            }
            val metadata = value.optJSONObject("messageMetadata")
                ?: value.optJSONObject("message_metadata")
            for (key in arrayOf("messageId", "message_id", "id")) {
                val alias = metadata?.optString(key).orEmpty().trim()
                if (alias.isNotBlank() && alias != "null" && alias != currentId) {
                    if (!byId.containsKey(alias)) byId[alias] = target
                }
            }
        }
        for (index in 0 until history.length()) {
            val item = history.optJSONObject(index) ?: continue
            if (messageId(item) != currentId) addIdAliases(item, item)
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

            val content = value.optJSONObject("content")
            val contentBody = content?.optString("body").orEmpty()
            if (contentBody.isNotBlank() && contentBody != "null") return true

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
            val content = value.optJSONObject("content")
            val nestedText = nestedMessage?.optString("text").orEmpty()
                .ifBlank { content?.optString("body").orEmpty() }
            if (normalized.optString("body").isBlank() && nestedText.isNotBlank() && nestedText != "null") {
                normalized.put("body", nestedText)
            }
            if (normalized.optString("snippet").isBlank()) {
                val nestedSnippet = nestedMessage?.optString("snippet").orEmpty()
                    .ifBlank { content?.optString("formatted_body").orEmpty() }
                if (nestedSnippet.isNotBlank() && nestedSnippet != "null") normalized.put("snippet", nestedSnippet)
            }

            val metadata = value.optJSONObject("messageMetadata") ?: value.optJSONObject("message_metadata")
            val sender = value.optJSONObject("message_sender")
                ?: value.optJSONObject("sender")
                ?: value.optJSONObject("author")
            if (normalized.optString("senderID").isBlank()) {
                val senderId = sender?.optString("id").orEmpty()
                    .ifBlank { sender?.optString("user_id").orEmpty() }
                    .ifBlank { value.optString("sender_id") }
                    .ifBlank { value.optString("senderId") }
                    .ifBlank { metadata?.optString("actorFbId").orEmpty() }
                    .ifBlank { metadata?.optString("actor_fb_id").orEmpty() }
                    .ifBlank { value.optString("sender").takeIf { sender == null }.orEmpty() }
                if (senderId.isNotBlank() && senderId != "null") normalized.put("senderID", senderId)
            }
            if (normalized.optString("senderName").isBlank()) {
                val senderName = sender?.optString("name").orEmpty()
                    .ifBlank { sender?.optString("full_name").orEmpty() }
                    .ifBlank { sender?.optString("short_name").orEmpty() }
                    .ifBlank { sender?.optString("displayname").orEmpty() }
                if (senderName.isNotBlank() && senderName != "null") normalized.put("senderName", senderName)
            }
            if (normalized.optJSONArray("attachments") == null &&
                ((value.optJSONArray("blob_attachments")?.length() ?: 0) > 0 ||
                    (value.optJSONArray("attachments")?.length() ?: 0) > 0)) {
                normalized.put("hasReplyAttachments", true)
            }
            return normalized
        }

        fun findEmbeddedId(value: JSONObject): String? {
            val keys = value.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val normalized = normalizedKey(key)
                val likelyMessage = hasMessageContent(value) ||
                    value.has("message_sender") || value.has("sender") || value.has("author")
                if (normalized in messageIdKeys || (normalized == "id" && likelyMessage)) {
                    val id = value.optString(key).trim()
                    if (id.isNotBlank() && id != "null") return id
                }
            }
            val metadata = value.optJSONObject("messageMetadata") ?: value.optJSONObject("message_metadata")
            return metadata?.optString("messageId").orEmpty().ifBlank {
                metadata?.optString("message_id").orEmpty()
            }.ifBlank {
                metadata?.optString("id").orEmpty()
            }.takeIf { it.isNotBlank() && it != "null" }
        }

        fun resolveEmbeddedQuote(value: JSONObject?): JSONObject? {
            if (value == null) return null
            findEmbeddedId(value)?.let { lookup(it)?.let { found -> return found } }
            val id = messageId(value)
            if (id.isNotBlank()) lookup(id)?.let { return it }
            if (hasMessageContent(value) && id != currentId) return normalizeEmbeddedMessage(value)
            return null
        }

        // FCA's working Delta formatter emits messageReply; GraphQL history
        // preserves replied_to_message / repliedToMessage under replyMetadata.
        // Resolve these explicit shapes first, then use the recursive fallback.
        val directQuotes = listOf(
            message.optJSONObject("messageReply"),
            message.optJSONObject("message_reply"),
            message.optJSONObject("replyTo"),
            message.optJSONObject("replyToMessage"),
            message.optJSONObject("repliedToMessage"),
            message.optJSONObject("replyMessage"),
            message.optJSONObject("reply_to_message"),
            message.optJSONObject("replied_to_message"),
            message.optJSONObject("quotedMessage"),
            message.optJSONObject("quoted_message")
        )
        for (quote in directQuotes) resolveEmbeddedQuote(quote)?.let { return it }

        val replyMetadata = message.optJSONObject("replyMetadata") ?: message.optJSONObject("reply_metadata")
        if (replyMetadata != null) {
            val metadataQuotes = listOf(
                replyMetadata.optJSONObject("replied_to_message"),
                replyMetadata.optJSONObject("repliedToMessage"),
                replyMetadata.optJSONObject("reply_to_message"),
                replyMetadata.optJSONObject("messageReply")
            )
            for (quote in metadataQuotes) {
                resolveEmbeddedQuote(quote)?.let { return it }
                quote?.optJSONObject("message")?.let { resolveEmbeddedQuote(it)?.let { found -> return found } }
            }
        }

        fun walk(node: Any?, depth: Int, inReplyContext: Boolean): JSONObject? {
            if (depth > 12) return null
            when (node) {
                is JSONObject -> {
                    if (inReplyContext) {
                        findEmbeddedId(node)?.let { lookup(it)?.let { found -> return found } }
                        if (hasMessageContent(node) && messageId(node) != currentId) {
                            return normalizeEmbeddedMessage(node)
                        }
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
                                    if (hasMessageContent(value) && messageId(value) != currentId) {
                                        return normalizeEmbeddedMessage(value)
                                    }
                                }
                                walk(value, depth + 1, context)?.let { return it }
                            }
                            is JSONArray -> {
                                for (index in 0 until value.length()) {
                                    walk(value.opt(index), depth + 1, context)?.let { return it }
                                }
                            }
                            is String -> {
                                if (context && (keyIsReply || normalizedKey(key) in messageIdKeys)) {
                                    lookup(value)?.let { return it }
                                }
                                if (context) {
                                    val trimmed = value.trim()
                                    if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
                                        (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                                        try {
                                            val decoded: Any = if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONArray(trimmed)
                                            walk(decoded, depth + 1, true)?.let { return it }
                                        } catch (_: Exception) {
                                            // Ignore ordinary text fields that only resemble JSON.
                                        }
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

        val resolved = walk(message, 0, false)
        if (resolved != null) return resolved
        val unresolvedId = replyTargetId(message)
        if (unresolvedId.isBlank()) return null
        return JSONObject()
            .put("messageID", unresolvedId)
            .put("senderName", "Original message")
            .put("body", "Loading original message…")
            .put("isReplyPlaceholder", true)
    }

    fun replyTargetId(message: JSONObject): String {
        val currentId = messageId(message)
        fun walk(node: Any?, depth: Int, inReplyContext: Boolean): String? {
            if (node == null || depth > 12) return null
            when (node) {
                is JSONObject -> {
                    val keys = node.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = node.opt(key)
                        val normalized = normalizedKey(key)
                        val keyIsReply = replyKey.containsMatchIn(key)
                        val context = inReplyContext || keyIsReply
                        if (context && (normalized in messageIdKeys || keyIsReply)) {
                            val candidate = when (value) {
                                is JSONObject -> messageId(value)
                                is String, is Number -> value.toString().trim()
                                else -> ""
                            }
                            val looksLikeMessageId = candidate.all { it.isDigit() } || candidate.length >= 8
                            if (candidate.isNotBlank() && candidate != "null" && candidate != currentId &&
                                candidate.length <= 512 && !candidate.any { it.isWhitespace() } && looksLikeMessageId) return candidate
                        }
                        when (value) {
                            is JSONObject -> walk(value, depth + 1, context)?.let { return it }
                            is JSONArray -> walk(value, depth + 1, context)?.let { return it }
                            is String -> if (context) {
                                val trimmed = value.trim()
                                if ((trimmed.startsWith("{") && trimmed.endsWith("}")) ||
                                    (trimmed.startsWith("[") && trimmed.endsWith("]"))) {
                                    try {
                                        val decoded: Any = if (trimmed.startsWith("{")) JSONObject(trimmed) else JSONArray(trimmed)
                                        walk(decoded, depth + 1, true)?.let { return it }
                                    } catch (_: Exception) {
                                        // Ignore ordinary text that only resembles JSON.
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
        return walk(message, 0, false).orEmpty()
    }

    fun messageId(message: JSONObject): String {
        for (key in arrayOf("messageID", "messageId", "message_id", "mid", "event_id", "eventId", "stanzaId", "stanza_id", "id")) {
            val id = message.optString(key).trim()
            if (id.isNotBlank() && id != "null") return id
        }
        val metadata = message.optJSONObject("messageMetadata") ?: message.optJSONObject("message_metadata")
        for (key in arrayOf("messageId", "message_id", "id")) {
            val id = metadata?.optString(key).orEmpty().trim()
            if (id.isNotBlank() && id != "null") return id
        }
        return ""
    }

    fun previewText(message: JSONObject): String {
        for (key in bodyKeys) {
            val text = message.optString(key).trim()
            if (text.isNotBlank() && text != "null") return text
        }
        val contentBody = message.optJSONObject("content")?.optString("body").orEmpty().trim()
        if (contentBody.isNotBlank() && contentBody != "null") return contentBody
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
