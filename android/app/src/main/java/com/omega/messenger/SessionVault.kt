package com.omega.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class StoredFcaSession(val cookie: String, val userId: String)

/** Encrypted session file protected by an Android Keystore AES-GCM key. */
object SessionVault {
    private const val KEY_ALIAS = "omega_messenger_fca_session_v1"
    private const val LEGACY_VERSION: Byte = 1
    private const val IV_LENGTH = 12
    private const val MAX_COOKIE_BYTES = 1_000_000
    private const val FILE_NAME = "fca-session.json"

    private fun legacyFile(context: Context) = AtomicFile(File(context.filesDir, "fca-session.enc"))

    private fun legacyKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("Legacy session key is unavailable")
        return key
    }

    @Synchronized
    fun save(context: Context, cookie: String, userId: String) {
        require(cookie.isNotBlank()) { "Facebook session cookie is empty" }
        require(cookie.toByteArray(Charsets.UTF_8).size <= MAX_COOKIE_BYTES) { "Facebook session cookie is too large" }
        require(userId.isNotBlank() && userId.length <= 64) { "Invalid Facebook user ID" }
        val json = JSONObject()
            .put("version", 1)
            .put("cookie", cookie)
            .put("userId", userId)
            .put("savedAt", System.currentTimeMillis())
        EncryptedAppStorage.write(context, FILE_NAME, json.toString().toByteArray(Charsets.UTF_8))
    }

    @Synchronized
    fun load(context: Context): StoredFcaSession? {
        val current = try { EncryptedAppStorage.read(context, FILE_NAME, MAX_COOKIE_BYTES + 16_384) }
        catch (error: Exception) {
            AppDebugLog.record("WARN", "Storage", "Session file could not be read; sign-in is required")
            return null
        }
        if (current != null) {
            try {
                val json = JSONObject(String(current, Charsets.UTF_8))
                val cookie = json.optString("cookie")
                val userId = json.optString("userId")
                if (json.optInt("version") != 1 || cookie.isBlank() || userId.isBlank()) {
                    throw IllegalStateException("Session file is incomplete")
                }
                return StoredFcaSession(cookie, userId)
            } catch (error: Exception) {
                AppDebugLog.record("WARN", "Storage", "Session file is corrupt; sign-in is required")
                return null
            } finally {
                current.fill(0)
            }
        }

        // One-time compatibility migration: decrypt the old private session, write and verify the
        // new Keystore-encrypted file, then remove only the verified legacy copy and old key.
        val migrated = try { loadLegacy(context) } catch (error: Exception) {
            AppDebugLog.record("WARN", "Storage", "Legacy session could not be migrated; sign-in is required")
            null
        } ?: return null
        save(context, migrated.cookie, migrated.userId)
        val verified = load(context)
        if (verified?.userId == migrated.userId && verified.cookie == migrated.cookie) {
            try { legacyFile(context).delete() } catch (_: Exception) { }
            try {
                val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
            } catch (_: Exception) { }
        }
        return verified
    }

    private fun loadLegacy(context: Context): StoredFcaSession? {
        val old = File(context.filesDir, "fca-session.enc")
        if (!old.isFile) return null
        val bytes = legacyFile(context).openRead().use { it.readBytes() }
        try {
            if (bytes.size < 2 + IV_LENGTH + 16 || bytes[0] != LEGACY_VERSION) return null
            val ivLength = bytes[1].toInt() and 0xff
            if (ivLength != IV_LENGTH || bytes.size <= 2 + ivLength) return null
            val iv = bytes.copyOfRange(2, 2 + ivLength)
            val ciphertext = bytes.copyOfRange(2 + ivLength, bytes.size)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, legacyKey(), GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(ciphertext)
                try {
                    val json = JSONObject(String(plain, Charsets.UTF_8))
                    val cookie = json.optString("cookie")
                    val userId = json.optString("userId")
                    if (json.optInt("version") != 1 || cookie.isBlank() || userId.isBlank()) return null
                    return StoredFcaSession(cookie, userId)
                } finally { plain.fill(0) }
            } finally { iv.fill(0); ciphertext.fill(0) }
        } finally { bytes.fill(0) }
    }

    @Synchronized
    fun clear(context: Context) {
        try { AppStorage.file(context, FILE_NAME).delete() } catch (_: Exception) { }
        try { legacyFile(context).delete() } catch (_: Exception) { }
        try {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(KEY_ALIAS)) store.deleteEntry(KEY_ALIAS)
        } catch (_: Exception) { }
    }
}
