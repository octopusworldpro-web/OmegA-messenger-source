package com.omega.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class E2EEStoredState(
    val deviceData: String,
    val historyDeviceData: String
)

/**
 * Stores Signal device state and Meta Labyrinth history-device state encrypted
 * with an account-specific, non-exportable Android Keystore AES-GCM key.
 *
 * The PIN and Labyrinth recovery code are deliberately never stored here.
 */
object E2EEStateVault {
    private const val VERSION: Byte = 1
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128
    private const val MAX_STATE_BYTES = 16 * 1024 * 1024
    private const val KEY_PREFIX = "omega_messenger_e2ee_v1_"
    private const val DIRECTORY = "omega-e2ee"

    private fun accountHash(userId: String): String {
        require(userId.isNotBlank() && userId.length <= 64) { "Invalid Messenger account ID" }
        val digest = MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun alias(hash: String) = KEY_PREFIX + hash

    private fun stateFile(context: Context, hash: String): AtomicFile {
        val directory = File(context.noBackupFilesDir, "$DIRECTORY/$hash")
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Could not create private E2EE storage directory")
        }
        return AtomicFile(File(directory, "state.bin"))
    }

    private fun keyStore(): KeyStore =
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private fun createKey(keyAlias: String): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                keyAlias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    @Synchronized
    fun load(context: Context, userId: String): E2EEStoredState? {
        val hash = accountHash(userId)
        val file = stateFile(context.applicationContext, hash)
        val keyAlias = alias(hash)
        val store = keyStore()
        val hasFile = file.baseFile.isFile
        val hasKey = store.containsAlias(keyAlias)

        if (!hasFile && !hasKey) return null
        if (!hasFile || !hasKey) {
            throw IOException("Encrypted E2EE state and Android Keystore key do not match; restore with Messenger PIN")
        }

        val bytes = file.openRead().use { it.readBytes() }
        try {
            if (bytes.size < 2 + IV_LENGTH + 16 || bytes.size > MAX_STATE_BYTES + 64) {
                throw IOException("Encrypted E2EE state has an invalid size")
            }
            if (bytes[0] != VERSION) throw IOException("Unsupported encrypted E2EE state version")
            val ivLength = bytes[1].toInt() and 0xff
            if (ivLength != IV_LENGTH || bytes.size <= 2 + ivLength + 16) {
                throw IOException("Encrypted E2EE state header is invalid")
            }

            val iv = bytes.copyOfRange(2, 2 + ivLength)
            val ciphertext = bytes.copyOfRange(2 + ivLength, bytes.size)
            try {
                val key = store.getKey(keyAlias, null) as? SecretKey
                    ?: throw IOException("Android Keystore E2EE key is unavailable")
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
                cipher.updateAAD("com.omega.messenger/e2ee-state/v1/$hash".toByteArray(Charsets.UTF_8))
                val plaintext = cipher.doFinal(ciphertext)
                try {
                    val json = JSONObject(String(plaintext, Charsets.UTF_8))
                    if (json.optInt("version") != VERSION.toInt() || json.optString("accountHash") != hash) {
                        throw IOException("Encrypted E2EE state belongs to another account or version")
                    }
                    val deviceData = json.optString("deviceData")
                    val historyDeviceData = json.optString("historyDeviceData")
                    if (deviceData.isBlank()) throw IOException("Encrypted Signal device state is missing")
                    return E2EEStoredState(deviceData, historyDeviceData)
                } finally {
                    plaintext.fill(0)
                }
            } finally {
                iv.fill(0)
                ciphertext.fill(0)
            }
        } finally {
            bytes.fill(0)
        }
    }

    @Synchronized
    fun save(context: Context, userId: String, state: E2EEStoredState) {
        require(state.deviceData.isNotBlank()) { "Signal device state is empty" }
        val hash = accountHash(userId)
        val file = stateFile(context.applicationContext, hash)
        val keyAlias = alias(hash)
        val store = keyStore()
        val hasFile = file.baseFile.isFile
        val hasKey = store.containsAlias(keyAlias)
        if (hasFile != hasKey) {
            throw IOException("Refusing to overwrite inconsistent encrypted E2EE state; restore with Messenger PIN")
        }

        var createdKey = false
        val key = if (hasKey) {
            store.getKey(keyAlias, null) as? SecretKey
                ?: throw IOException("Android Keystore E2EE key is unavailable")
        } else {
            createdKey = true
            createKey(keyAlias)
        }

        val plaintext = JSONObject()
            .put("version", VERSION.toInt())
            .put("accountHash", hash)
            .put("deviceData", state.deviceData)
            .put("historyDeviceData", state.historyDeviceData)
            .toString()
            .toByteArray(Charsets.UTF_8)
        if (plaintext.size > MAX_STATE_BYTES) {
            if (createdKey) deleteKey(keyAlias)
            plaintext.fill(0)
            throw IOException("Encrypted E2EE state is too large")
        }

        var iv = ByteArray(0)
        var ciphertext = ByteArray(0)
        var output = ByteArray(0)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD("com.omega.messenger/e2ee-state/v1/$hash".toByteArray(Charsets.UTF_8))
            iv = cipher.iv
            ciphertext = cipher.doFinal(plaintext)
            output = ByteBuffer.allocate(2 + iv.size + ciphertext.size)
                .put(VERSION)
                .put(iv.size.toByte())
                .put(iv)
                .put(ciphertext)
                .array()

            val stream = file.startWrite()
            try {
                stream.write(output)
                stream.fd.sync()
                file.finishWrite(stream)
            } catch (error: Exception) {
                file.failWrite(stream)
                throw error
            }
        } catch (error: Exception) {
            if (createdKey && !file.baseFile.exists()) deleteKey(keyAlias)
            throw error
        } finally {
            plaintext.fill(0)
            iv.fill(0)
            ciphertext.fill(0)
            output.fill(0)
        }
    }

    /** Deletes only this account's local encrypted device state; call only after explicit confirmation. */
    @Synchronized
    fun clear(context: Context, userId: String) {
        val hash = accountHash(userId)
        try { stateFile(context.applicationContext, hash).delete() } catch (_: Exception) { }
        deleteKey(alias(hash))
    }

    private fun deleteKey(keyAlias: String) {
        try {
            val store = keyStore()
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        } catch (_: Exception) { }
    }
}
