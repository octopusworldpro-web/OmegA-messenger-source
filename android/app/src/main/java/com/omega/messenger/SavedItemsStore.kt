package com.omega.messenger

import android.content.Context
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
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

/** User-selected saved messages, encrypted with a per-device Android Keystore key. */
object SavedItemsStore {
    private const val KEY_ALIAS = "omega_messenger_saved_items_v1"
    private const val IV_LENGTH = 12

    private fun file(context: Context, userId: String): AtomicFile {
        val account = userId.filter { it.isLetterOrDigit() }.take(64)
        return AtomicFile(File(context.filesDir, "saved_items_${account}.enc"))
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    @Synchronized
    private fun read(context: Context, userId: String): JSONArray {
        val target = file(context, userId)
        if (!File(context.filesDir, "saved_items_${userId.filter { it.isLetterOrDigit() }.take(64)}.enc").exists()) return JSONArray()
        val bytes = target.openRead().use { it.readBytes() }
        try {
            if (bytes.size < 1 + IV_LENGTH + 16 || (bytes[0].toInt() and 0xff) != IV_LENGTH) return JSONArray()
            val iv = bytes.copyOfRange(1, 1 + IV_LENGTH)
            val encrypted = bytes.copyOfRange(1 + IV_LENGTH, bytes.size)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
                cipher.updateAAD(userId.toByteArray(Charsets.UTF_8))
                return JSONArray(String(cipher.doFinal(encrypted), Charsets.UTF_8))
            } finally { iv.fill(0); encrypted.fill(0) }
        } finally { bytes.fill(0) }
    }

    @Synchronized
    private fun write(context: Context, userId: String, records: JSONArray) {
        val plain = records.toString().toByteArray(Charsets.UTF_8)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(userId.toByteArray(Charsets.UTF_8))
        val encrypted = cipher.doFinal(plain)
        plain.fill(0)
        val output = ByteBuffer.allocate(1 + cipher.iv.size + encrypted.size)
            .put(cipher.iv.size.toByte()).put(cipher.iv).put(encrypted).array()
        val target = file(context, userId)
        val stream = target.startWrite()
        try { stream.write(output); target.finishWrite(stream) }
        catch (error: Exception) { target.failWrite(stream); throw error }
        finally { output.fill(0); encrypted.fill(0) }
    }

    @Synchronized
    fun save(context: Context, userId: String, threadId: String, message: JSONObject) {
        require(userId.isNotBlank() && threadId.isNotBlank()) { "Missing account or conversation" }
        val record = JSONObject(message.toString())
            .put("_savedThreadId", threadId)
            .put("_savedAt", System.currentTimeMillis())
        val old = read(context, userId)
        val updated = JSONArray()
        val id = record.optString("messageID")
        var replaced = false
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (id.isNotBlank() && item.optString("messageID") == id &&
                item.optString("_savedThreadId") == threadId) {
                updated.put(record); replaced = true
            } else updated.put(item)
        }
        if (!replaced) updated.put(record)
        write(context, userId, updated)
    }

    @Synchronized
    fun list(context: Context, userId: String): JSONArray = read(context, userId)

    @Synchronized
    fun remove(context: Context, userId: String, threadId: String, messageId: String) {
        val old = read(context, userId)
        val updated = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("messageID") != messageId || item.optString("_savedThreadId") != threadId) updated.put(item)
        }
        write(context, userId, updated)
    }
}
