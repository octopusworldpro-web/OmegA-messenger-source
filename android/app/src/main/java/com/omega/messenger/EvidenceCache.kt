package com.omega.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypted, metadata-only evidence records. Media bytes, message bodies and URLs are never stored. */
object EvidenceCache {
    private const val KEY_ALIAS = "omega_messenger_evidence_v1"
    private const val IV_LENGTH = 12

    private fun file(context: Context, userId: String): AtomicFile {
        val account = userId.filter { it.isLetterOrDigit() }.take(64)
        return AtomicFile(File(context.filesDir, "evidence_${account}.enc"))
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun viewOnceFlag(message: JSONObject, attachments: JSONArray): Boolean {
        val keys = arrayOf("isViewOnce", "viewOnce", "isOneView", "oneView", "isOneTime",
            "isEphemeral", "ephemeral", "view_once", "is_view_once")
        if (keys.any { message.optBoolean(it, false) }) return true
        for (i in 0 until attachments.length()) {
            val item = attachments.optJSONObject(i) ?: continue
            if (keys.any { item.optBoolean(it, false) }) return true
            val type = item.optString("type").lowercase()
            if (type.contains("view_once") || type.contains("view-once") || type.contains("one_view")) return true
        }
        return false
    }

    @Synchronized
    fun save(context: Context, userId: String, threadId: String, message: JSONObject): JSONObject {
        require(userId.isNotBlank() && threadId.isNotBlank()) { "Missing account or conversation ID" }
        val attachments = message.optJSONArray("attachments") ?: JSONArray()
        val attachmentRecords = JSONArray()
        for (i in 0 until attachments.length()) {
            val item = attachments.optJSONObject(i) ?: continue
            val meta = JSONObject()
                .put("type", item.optString("type"))
                .put("filename", item.optString("filename").ifBlank { item.optString("name") })
                .put("size", item.optLong("fileSize", item.optLong("size", -1L)))
                .put("attachmentID", item.optString("attachmentID").ifBlank { item.optString("id") })
            attachmentRecords.put(meta)
        }
        val record = JSONObject()
            .put("evidenceVersion", 1)
            .put("capturedAt", System.currentTimeMillis())
            .put("threadID", threadId)
            .put("messageID", message.optString("messageID"))
            .put("senderID", message.optString("senderID").ifBlank { message.optString("senderId") })
            .put("senderName", message.optString("senderName").ifBlank { message.optString("authorName") })
            .put("timestamp", message.optString("timestamp"))
            .put("messageType", message.optString("type"))
            .put("isDeleted", message.optBoolean("isDeleted", false) || message.optBoolean("isUnsent", false))
            .put("isViewOnce", viewOnceFlag(message, attachments))
            .put("attachments", attachmentRecords)

        val target = file(context, userId)
        val records = try {
            val raw = target.openRead().use { it.readBytes() }
            try {
                if (raw.size < 1 + IV_LENGTH + 16 || (raw[0].toInt() and 0xff) != IV_LENGTH) JSONArray()
                else {
                    val iv = raw.copyOfRange(1, 1 + IV_LENGTH)
                    val encrypted = raw.copyOfRange(1 + IV_LENGTH, raw.size)
                    try {
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                        cipher.updateAAD(userId.toByteArray(Charsets.UTF_8))
                        JSONArray(String(cipher.doFinal(encrypted), Charsets.UTF_8))
                    } finally {
                        iv.fill(0)
                        encrypted.fill(0)
                    }
                }
            } finally { raw.fill(0) }
        } catch (_: Exception) { JSONArray() }

        val id = record.optString("messageID")
        var replaced = false
        val updated = JSONArray()
        for (i in 0 until records.length()) {
            val old = records.optJSONObject(i) ?: continue
            if (id.isNotBlank() && old.optString("messageID") == id && old.optString("threadID") == threadId) {
                updated.put(record)
                replaced = true
            } else updated.put(old)
        }
        if (!replaced) updated.put(record)

        val plain = updated.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(userId.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plain)
        plain.fill(0)
        val output = ByteBuffer.allocate(1 + cipher.iv.size + encrypted.size)
            .put(cipher.iv.size.toByte()).put(cipher.iv).put(encrypted).array()
        val stream = target.startWrite()
        try {
            stream.write(output)
            target.finishWrite(stream)
        } catch (error: Exception) {
            target.failWrite(stream)
            throw error
        } finally {
            output.fill(0)
            encrypted.fill(0)
        }
        return record
    }
}
