package com.omega.messenger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Account/conversation snapshots encrypted with an Android Keystore AES-GCM key. */
object MessageCache {
    private const val KEY_ALIAS = "omega_messenger_message_cache_v1"
    private const val IV_LENGTH = 12
    private const val MAX_BYTES = 16 * 1024 * 1024

    private fun account(userId: String) = userId.filter { it.isLetterOrDigit() }.take(64)
    private fun thread(threadId: String) = threadId.filter { it.isLetterOrDigit() }.take(80)
    private fun name(userId: String, threadId: String) = "messages_${account(userId)}_${thread(threadId)}.json"
    private fun legacyFile(context: Context, userId: String, threadId: String) =
        File(context.filesDir, "messages_${account(userId)}_${thread(threadId)}.enc")

    private fun isViewOnce(message: JSONObject): Boolean {
        val flags = arrayOf("isViewOnce", "viewOnce", "isOneView", "oneView", "isOneTime",
            "isEphemeral", "ephemeral", "view_once", "is_view_once")
        if (flags.any { message.optBoolean(it, false) }) return true
        val attachments = message.optJSONArray("attachments") ?: JSONArray()
        for (index in 0 until attachments.length()) {
            val item = attachments.optJSONObject(index) ?: continue
            if (flags.any { item.optBoolean(it, false) }) return true
            val type = item.optString("type").lowercase()
            if (type.contains("view_once") || type.contains("view-once") || type.contains("one_view")) return true
        }
        return false
    }

    private fun persistentSnapshot(messages: JSONArray): JSONArray {
        val snapshot = JSONArray()
        for (index in 0 until messages.length()) {
            val original = messages.optJSONObject(index) ?: continue
            // E2EE plaintext is allowed here only because EncryptedAppStorage wraps
            // the complete snapshot with Android Keystore AES-GCM before disk I/O.
            val copy = JSONObject(original.toString())
            if (isViewOnce(original)) {
                val safeAttachments = JSONArray()
                val attachments = original.optJSONArray("attachments") ?: JSONArray()
                for (attachmentIndex in 0 until attachments.length()) {
                    val attachment = attachments.optJSONObject(attachmentIndex) ?: continue
                    safeAttachments.put(JSONObject()
                        .put("type", attachment.optString("type").ifBlank { "view_once" })
                        .put("isViewOnce", true)
                        .put("filename", attachment.optString("filename").ifBlank { attachment.optString("name") }))
                }
                copy.put("attachments", safeAttachments)
                arrayOf("url", "mediaUrl", "media_url", "attachmentUrl", "attachment_url",
                    "previewUrl", "thumbnailUrl", "playableUrl", "downloadUrl", "sourceUrl",
                    "largePreviewUrl", "viewOnceUrl", "view_once_url").forEach { copy.remove(it) }
                copy.put("isViewOnce", true)
            }
            snapshot.put(copy)
        }
        return snapshot
    }

    @Synchronized
    fun save(context: Context, userId: String, threadId: String, messages: JSONArray) {
        if (userId.isBlank() || threadId.isBlank()) return
        val bytes = persistentSnapshot(messages).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "Message cache is too large" }
        try { EncryptedAppStorage.write(context, name(userId, threadId), bytes) }
        finally { bytes.fill(0) }
    }

    /** Merge one live event into the canonical account/thread snapshot and persist once. */
    @Synchronized
    fun upsert(context: Context, userId: String, threadId: String, message: JSONObject): JSONArray {
        if (userId.isBlank() || threadId.isBlank()) return JSONArray()
        val existing = load(context, userId, threadId) ?: JSONArray()
        val byId = linkedMapOf<String, JSONObject>()
        fun key(item: JSONObject): String {
            val id = item.optString("messageID").ifBlank { item.optString("messageId").ifBlank { item.optString("id") } }
            if (id.isNotBlank()) return id
            val sender = item.optString("senderID").ifBlank { item.optString("senderId") }
            val timestamp = item.optString("timestamp")
            val body = item.optString("body").ifBlank { item.optString("text") }
            return if (sender.isBlank() || timestamp.isBlank()) "" else "$sender:$timestamp:$body"
        }
        fun merge(item: JSONObject) {
            val id = key(item)
            if (id.isBlank()) return
            val old = byId[id]
            if (old == null) byId[id] = JSONObject(item.toString())
            else {
                val oldBody = old.optString("body").trim()
                val incomingBody = item.optString("body").trim()
                val oldUnsent = old.optBoolean("isUnsent", false) ||
                    oldBody.equals("This message was unsent", true)
                val incomingUnsent = item.optBoolean("isUnsent", false) ||
                    incomingBody.equals("This message was unsent", true)
                if (oldUnsent || incomingUnsent) {
                    fun hasOriginalContent(candidate: JSONObject): Boolean {
                        val body = candidate.optString("body").ifBlank { candidate.optString("text") }.trim()
                        val placeholder = body.equals("This message was unsent", true) ||
                            body.equals("This message was deleted", true) ||
                            body.equals("Message unsent", true)
                        val attachments = candidate.optJSONArray("attachments") ?: JSONArray()
                        val hasReply = candidate.has("replyTo") || candidate.has("messageReply") ||
                            candidate.has("replyMetadata") || candidate.has("replied_to_message")
                        return (!placeholder && body.isNotBlank()) || attachments.length() > 0 || hasReply
                    }
                    val original = listOf(old, item).firstOrNull(::hasOriginalContent) ?: old
                    byId[id] = JSONObject(original.toString())
                        .put("isDeleted", true)
                        .put("isUnsent", true)
                } else {
                    val updated = JSONObject(old.toString())
                    val fields = item.keys()
                    while (fields.hasNext()) {
                        val field = fields.next()
                        val value = item.opt(field)
                        if (value != null && value != JSONObject.NULL) updated.put(field, value)
                    }
                    byId[id] = updated
                }
            }
        }
        for (i in 0 until existing.length()) existing.optJSONObject(i)?.let(::merge)
        merge(message)
        val result = JSONArray().apply {
            byId.values.sortedBy { it.optString("timestamp").toLongOrNull() ?: 0L }.forEach { put(it) }
        }
        save(context, userId, threadId, result)
        return result
    }

    /**
     * Merge a fetched history page into the encrypted snapshot without dropping
     * locally cached messages or replacing an unsent message's original body.
     * One encrypted write is performed for the whole page.
     */
    @Synchronized
    fun mergeAndSave(context: Context, userId: String, threadId: String, incoming: JSONArray): JSONArray {
        if (userId.isBlank() || threadId.isBlank()) return JSONArray()
        val byId = linkedMapOf<String, JSONObject>()
        fun key(item: JSONObject): String {
            val id = item.optString("messageID").ifBlank {
                item.optString("messageId").ifBlank { item.optString("id") }
            }
            if (id.isNotBlank()) return id
            val sender = item.optString("senderID").ifBlank { item.optString("senderId") }
            val timestamp = item.optString("timestamp")
            val body = item.optString("body").ifBlank { item.optString("text") }
            return if (sender.isBlank() || timestamp.isBlank()) "" else "$sender:$timestamp:$body"
        }
        fun hasOriginalContent(candidate: JSONObject): Boolean {
            val body = candidate.optString("body").ifBlank { candidate.optString("text") }.trim()
            val placeholder = body.equals("This message was unsent", true) ||
                body.equals("This message was deleted", true) ||
                body.equals("Message unsent", true)
            val attachments = candidate.optJSONArray("attachments") ?: JSONArray()
            val hasReply = candidate.has("replyTo") || candidate.has("messageReply") ||
                candidate.has("replyMetadata") || candidate.has("replied_to_message")
            return (!placeholder && body.isNotBlank()) || attachments.length() > 0 || hasReply
        }
        fun merge(item: JSONObject) {
            val id = key(item)
            if (id.isBlank()) return
            val old = byId[id]
            if (old == null) {
                byId[id] = JSONObject(item.toString())
                return
            }
            val oldBody = old.optString("body").trim()
            val newBody = item.optString("body").trim()
            val oldUnsent = old.optBoolean("isUnsent", false) || old.optBoolean("isDeleted", false) ||
                oldBody.equals("This message was unsent", true)
            val newUnsent = item.optBoolean("isUnsent", false) || item.optBoolean("isDeleted", false) ||
                newBody.equals("This message was unsent", true)
            if (oldUnsent || newUnsent) {
                val original = listOf(old, item).firstOrNull(::hasOriginalContent) ?: old
                byId[id] = JSONObject(original.toString())
                    .put("isDeleted", true)
                    .put("isUnsent", true)
            } else {
                val updated = JSONObject(old.toString())
                val fields = item.keys()
                while (fields.hasNext()) {
                    val field = fields.next()
                    val value = item.opt(field)
                    if (value != null && value != JSONObject.NULL) updated.put(field, value)
                }
                byId[id] = updated
            }
        }
        val existing = load(context, userId, threadId) ?: JSONArray()
        for (index in 0 until existing.length()) existing.optJSONObject(index)?.let(::merge)
        for (index in 0 until incoming.length()) incoming.optJSONObject(index)?.let(::merge)
        val result = JSONArray().apply {
            byId.values.sortedBy { it.optString("timestamp").toLongOrNull() ?: 0L }.forEach { put(it) }
        }
        save(context, userId, threadId, result)
        return result
    }

    @Synchronized
    fun load(context: Context, userId: String, threadId: String): JSONArray? {
        if (userId.isBlank() || threadId.isBlank()) return null
        val file = try { AppStorage.file(context, name(userId, threadId)) } catch (_: Exception) { return null }
        if (file.isFile) {
            return try {
                val bytes = EncryptedAppStorage.read(context, name(userId, threadId), MAX_BYTES) ?: return null
                try { JSONArray(String(bytes, Charsets.UTF_8)) } finally { bytes.fill(0) }
            } catch (_: Exception) {
                AppDebugLog.record("WARN", "Storage", "Message cache is corrupt; conversation history will be refreshed")
                null
            }
        }
        val migrated = try { loadLegacy(context, userId, threadId) } catch (_: Exception) { null } ?: return null
        save(context, userId, threadId, migrated)
        val verified = load(context, userId, threadId)
        if (verified != null) try { legacyFile(context, userId, threadId).delete() } catch (_: Exception) { }
        return verified
    }

    private fun loadLegacy(context: Context, userId: String, threadId: String): JSONArray? {
        val old = legacyFile(context, userId, threadId)
        if (!old.isFile) return null
        val raw = old.readBytes()
        try {
            if (raw.size < 1 + IV_LENGTH + 16 || raw.size > MAX_BYTES + 64 || (raw[0].toInt() and 0xff) != IV_LENGTH) return null
            val iv = raw.copyOfRange(1, 1 + IV_LENGTH)
            val encrypted = raw.copyOfRange(1 + IV_LENGTH, raw.size)
            try {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                val key = store.getKey(KEY_ALIAS, null) as? SecretKey ?: return null
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                cipher.updateAAD("$userId:$threadId".toByteArray(Charsets.UTF_8))
                val plain = cipher.doFinal(encrypted)
                try { return JSONArray(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
            } finally { iv.fill(0); encrypted.fill(0) }
        } finally { raw.fill(0) }
    }

    @Synchronized
    fun clear(context: Context, userId: String) {
        val safe = account(userId)
        try {
            AppStorage.root(context).listFiles()?.filter {
                it.name.startsWith("messages_${safe}_") && it.name.endsWith(".json")
            }?.forEach { it.delete() }
        } catch (_: Exception) { }
        context.filesDir.listFiles()?.filter {
            it.name.startsWith("messages_${safe}_") && it.name.endsWith(".enc")
        }?.forEach { it.delete() }
    }
}
