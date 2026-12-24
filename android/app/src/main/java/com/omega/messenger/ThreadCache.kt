package com.omega.messenger

import android.content.Context
import android.security.keystore.KeyProperties
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Account-scoped thread snapshot encrypted with an Android Keystore AES-GCM key. */
object ThreadCache {
    private const val KEY_ALIAS = "omega_messenger_thread_cache_v1"
    private const val IV_LENGTH = 12
    private const val MAX_BYTES = 5 * 1024 * 1024

    private fun safeUser(userId: String) = userId.filter { it.isLetterOrDigit() }.take(64)
    private fun safeFolder(folder: String) = folder.filter { it.isLetterOrDigit() }.take(16)
    private fun name(userId: String, folder: String) = "threads_${safeUser(userId)}_${safeFolder(folder)}.json"
    private fun legacyFile(context: Context, userId: String, folder: String) =
        File(context.filesDir, "threads_${safeUser(userId)}_${safeFolder(folder)}.enc")

    @Synchronized
    fun save(context: Context, userId: String, folder: String, items: JSONArray) {
        if (userId.isBlank()) return
        val bytes = items.toString().toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "Conversation cache is too large" }
        try { EncryptedAppStorage.write(context, name(userId, folder), bytes) }
        finally { bytes.fill(0) }
    }

    @Synchronized
    fun load(context: Context, userId: String, folder: String): JSONArray? {
        if (userId.isBlank()) return null
        val target = try { AppStorage.file(context, name(userId, folder)) } catch (_: Exception) { return null }
        if (target.isFile) {
            return try {
                val bytes = EncryptedAppStorage.read(context, name(userId, folder), MAX_BYTES) ?: return null
                try { JSONArray(String(bytes, Charsets.UTF_8)) } finally { bytes.fill(0) }
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "Storage", "Thread cache is corrupt; it will be refreshed from Messenger")
                null
            }
        }
        val migrated = try { loadLegacy(context, userId, folder) } catch (_: Exception) { null } ?: return null
        save(context, userId, folder, migrated)
        val verified = load(context, userId, folder)
        if (verified != null) try { legacyFile(context, userId, folder).delete() } catch (_: Exception) { }
        return verified
    }

    private fun loadLegacy(context: Context, userId: String, folder: String): JSONArray? {
        val old = legacyFile(context, userId, folder)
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
                cipher.updateAAD("$userId:$folder".toByteArray(Charsets.UTF_8))
                val plain = cipher.doFinal(encrypted)
                try { return JSONArray(String(plain, Charsets.UTF_8)) } finally { plain.fill(0) }
            } finally { iv.fill(0); encrypted.fill(0) }
        } finally { raw.fill(0) }
    }

    @Synchronized
    fun clear(context: Context, userId: String) {
        val safe = safeUser(userId)
        try {
            AppStorage.root(context).listFiles()?.filter {
                it.name.startsWith("threads_${safe}_") && it.name.endsWith(".json")
            }?.forEach { it.delete() }
        } catch (_: Exception) { }
        context.filesDir.listFiles()?.filter {
            it.name.startsWith("threads_${safe}_") && it.name.endsWith(".enc")
        }?.forEach { it.delete() }
    }
}
