package com.omega.messenger

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypts app snapshots before they reach the existing app-specific storage root.
 * AES keys are non-exportable and protected by Android Keystore.
 */
object EncryptedAppStorage {
    private const val KEY_ALIAS = "omega_messenger_app_storage_v1"
    private const val IV_LENGTH = 12
    private const val TAG_BITS = 128
    private val MAGIC = "OMEGAENC1".toByteArray(Charsets.US_ASCII)

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun encrypt(name: String, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        // Android Keystore generates the IV when randomized encryption is required.
        // Supplying our own GCMParameterSpec here throws "Caller-provided IV not permitted".
        cipher.init(Cipher.ENCRYPT_MODE, key())
        cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
        val iv = cipher.iv ?: throw IOException("Android Keystore did not return an AES-GCM IV")
        if (iv.size != IV_LENGTH) {
            iv.fill(0)
            throw IOException("Android Keystore returned an invalid AES-GCM IV")
        }
        val encrypted = cipher.doFinal(plain)
        try {
            return ByteBuffer.allocate(MAGIC.size + IV_LENGTH + encrypted.size)
                .put(MAGIC).put(iv).put(encrypted).array()
        } finally {
            iv.fill(0)
            encrypted.fill(0)
        }
    }

    private fun decrypt(name: String, stored: ByteArray): ByteArray {
        if (stored.size < MAGIC.size + IV_LENGTH + 16) {
            throw IOException("Encrypted app data is incomplete")
        }
        for (index in MAGIC.indices) {
            if (stored[index] != MAGIC[index]) throw IOException("Stored app data is not encrypted")
        }
        val iv = stored.copyOfRange(MAGIC.size, MAGIC.size + IV_LENGTH)
        val ciphertext = stored.copyOfRange(MAGIC.size + IV_LENGTH, stored.size)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv))
            cipher.updateAAD(name.toByteArray(Charsets.UTF_8))
            return cipher.doFinal(ciphertext)
        } finally {
            iv.fill(0)
            ciphertext.fill(0)
        }
    }

    @Synchronized
    fun write(context: Context, name: String, plain: ByteArray) {
        val encrypted = encrypt(name, plain)
        try {
            val verified = decrypt(name, encrypted)
            try {
                if (!verified.contentEquals(plain)) throw IOException("Encrypted storage verification failed")
            } finally {
                verified.fill(0)
            }
            AppStorage.write(context, name, encrypted)
        } finally {
            encrypted.fill(0)
        }
    }

    /**
     * Reads encrypted files and safely upgrades older plaintext snapshots in place.
     * The original bytes are retained until an encrypted replacement has been decrypted
     * and compared successfully; AppStorage then atomically replaces the file.
     */
    @Synchronized
    fun read(context: Context, name: String, maxBytes: Int): ByteArray? {
        val stored = AppStorage.read(context, name, maxBytes + MAGIC.size + IV_LENGTH + 16) ?: return null
        try {
            val encrypted = stored.size >= MAGIC.size && MAGIC.indices.all { stored[it] == MAGIC[it] }
            if (encrypted) {
                val plain = decrypt(name, stored)
                if (plain.size > maxBytes) {
                    plain.fill(0)
                    throw IOException("Decrypted app data exceeds the allowed size")
                }
                return plain
            }

            if (stored.size > maxBytes) throw IOException("Legacy app data exceeds the allowed size")
            val replacement = encrypt(name, stored)
            try {
                val verified = decrypt(name, replacement)
                try {
                    if (!verified.contentEquals(stored)) throw IOException("Legacy storage migration verification failed")
                } finally {
                    verified.fill(0)
                }
                AppStorage.write(context, name, replacement)
                return stored.copyOf()
            } finally {
                replacement.fill(0)
            }
        } finally {
            stored.fill(0)
        }
    }
}
