package com.antigravity.smartremote

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted storage for the Samsung pairing token and TV MAC.
 *
 * Values live in a dedicated preferences file ([PREFS_NAME]) that backup rules exclude, and
 * each value is AES-256-GCM encrypted with a key that never leaves Android Keystore.
 * Plaintext values from older versions are migrated on first read and then deleted.
 *
 * Failure policy is fail-closed and visible in behaviour, never silent plaintext: if the
 * keystore is unavailable or a value no longer decrypts (key invalidated, restored onto a
 * different device), the secret is dropped and the user simply pairs again. New secrets are
 * never written in plaintext as a fallback.
 */
class SecretStore(context: Context) {

    private val secrets: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val legacy: SharedPreferences =
        context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()
    @Volatile private var cachedKey: SecretKey? = null

    fun get(key: String): String {
        cache[key]?.let { return it }
        secrets.getString(encKey(key), null)?.let { stored ->
            val plain = decrypt(stored)
            if (plain != null) {
                cache[key] = plain
                return plain
            }
            // Undecryptable (key gone/invalidated): drop it rather than guess.
            secrets.edit().remove(encKey(key)).apply()
            return ""
        }
        val old = legacy.getString(key, null)
        if (!old.isNullOrEmpty()) {
            // Migrate plaintext from older versions, then delete the plaintext copy.
            if (put(key, old)) {
                legacy.edit().remove(key).apply()
                return old
            }
            // Encryption unavailable: do not keep serving plaintext forever.
            legacy.edit().remove(key).apply()
            return ""
        }
        return ""
    }

    /** Returns true when the value was stored encrypted. Empty value clears the secret. */
    fun put(key: String, value: String): Boolean {
        if (value.isEmpty()) {
            cache.remove(key)
            secrets.edit().remove(encKey(key)).apply()
            legacy.edit().remove(key).apply()
            return true
        }
        val stored = encrypt(value) ?: return false
        cache[key] = value
        secrets.edit().putString(encKey(key), stored).apply()
        legacy.edit().remove(key).apply()
        return true
    }

    fun clear(key: String) {
        cache.remove(key)
        secrets.edit().remove(encKey(key)).apply()
        legacy.edit().remove(key).apply()
    }

    private fun encKey(key: String) = "${key}_enc"

    private fun secretKey(): SecretKey? {
        cachedKey?.let { return it }
        return try {
            val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            val k = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                    .apply {
                        init(
                            KeyGenParameterSpec.Builder(
                                KEY_ALIAS,
                                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                            )
                                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                                .setKeySize(256)
                                .build()
                        )
                    }.generateKey()
            cachedKey = k
            k
        } catch (_: Exception) {
            null
        }
    }

    private fun encrypt(plain: String): String? {
        return try {
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
                Base64.encodeToString(body, Base64.NO_WRAP)
        } catch (_: Exception) {
            null
        }
    }

    private fun decrypt(stored: String): String? {
        return try {
            val parts = stored.split(":", limit = 2)
            if (parts.size != 2) return null
            val key = secretKey() ?: return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE, key,
                GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP))
            )
            String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val PREFS_NAME = "remote_secrets"
        const val LEGACY_PREFS_NAME = "remote_prefs"
        private const val KEY_ALIAS = "smart_remote_secrets"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}
