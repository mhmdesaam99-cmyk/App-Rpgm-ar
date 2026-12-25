package com.example.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the user-entered Gemini API key encrypted at rest with Android Keystore (AES-GCM).
 * The preferences file is excluded from Android cloud backup and device transfers.
 */
class SecureApiKeyStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun saveApiKey(rawKey: String) {
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey()
            return
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            prefs.edit()
                .putString(KEY_CIPHERTEXT, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(KEY_IV, Base64.encodeToString(iv, Base64.NO_WRAP))
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt API key", e)
            throw IllegalStateException("تعذر تشفير وحفظ مفتاح API محلياً.", e)
        }
    }

    fun getApiKey(): String {
        val ciphertextB64 = prefs.getString(KEY_CIPHERTEXT, null) ?: return ""
        val ivB64 = prefs.getString(KEY_IV, null) ?: return ""
        return try {
            val secretKey = getOrCreateSecretKey()
            val ciphertext = Base64.decode(ciphertextB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8).trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt API key; clearing unreadable entry", e)
            clearApiKey()
            ""
        }
    }

    fun hasApiKey(): Boolean = getApiKey().isNotBlank()

    fun clearApiKey() {
        prefs.edit()
            .remove(KEY_CIPHERTEXT)
            .remove(KEY_IV)
            .commit()
    }

    fun getSelectedModel(): String =
        prefs.getString(KEY_SELECTED_MODEL, DEFAULT_MODEL).orEmpty().ifBlank { DEFAULT_MODEL }

    fun saveSelectedModel(modelId: String, isFallback: Boolean) {
        val clean = modelId.trim().removePrefix("models/").ifBlank { DEFAULT_MODEL }
        prefs.edit()
            .putString(KEY_SELECTED_MODEL, clean)
            .putBoolean(KEY_MODEL_IS_FALLBACK, isFallback)
            .commit()
    }

    fun isModelFallback(): Boolean = prefs.getBoolean(KEY_MODEL_IS_FALLBACK, false)

    fun getBatchDelayMs(): Long =
        prefs.getLong(KEY_BATCH_DELAY_MS, DEFAULT_BATCH_DELAY_MS).coerceIn(0L, 10_000L)

    fun saveBatchDelayMs(delayMs: Long) {
        prefs.edit()
            .putLong(KEY_BATCH_DELAY_MS, delayMs.coerceIn(0L, 10_000L))
            .commit()
    }

    fun getBatchSize(): Int =
        prefs.getInt(KEY_BATCH_SIZE, DEFAULT_BATCH_SIZE).coerceIn(5, 50)

    fun saveBatchSize(batchSize: Int) {
        prefs.edit()
            .putInt(KEY_BATCH_SIZE, batchSize.coerceIn(5, 50))
            .commit()
    }

    fun isAutoModelEnabled(): Boolean =
        prefs.getBoolean(KEY_AUTO_MODEL_ENABLED, true)

    fun setAutoModelEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_AUTO_MODEL_ENABLED, enabled)
            .commit()
    }

    fun isScriptSetNameEnabled(): Boolean =
        prefs.getBoolean(KEY_SCRIPT_SETNAME_ENABLED, false)

    fun setScriptSetNameEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_SCRIPT_SETNAME_ENABLED, enabled)
            .commit()
    }

    fun isProofreadingEnabled(): Boolean =
        prefs.getBoolean(KEY_PROOFREADING_ENABLED, false)

    fun setProofreadingEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_PROOFREADING_ENABLED, enabled)
            .commit()
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            ANDROID_KEYSTORE
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val TAG = "SecureApiKeyStore"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "rpgm_gemini_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_LENGTH = 128
        const val PREFS_NAME = "secure_rpgm_prefs"
        const val DEFAULT_MODEL = "gemini-2.5-flash"
        const val DEFAULT_BATCH_DELAY_MS = 1_000L
        const val DEFAULT_BATCH_SIZE = 20
        private const val KEY_CIPHERTEXT = "encrypted_api_key"
        private const val KEY_IV = "encrypted_api_key_iv"
        private const val KEY_SELECTED_MODEL = "selected_gemini_model"
        private const val KEY_MODEL_IS_FALLBACK = "selected_gemini_model_fallback"
        private const val KEY_BATCH_DELAY_MS = "batch_delay_ms"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_AUTO_MODEL_ENABLED = "auto_model_enabled"
        private const val KEY_SCRIPT_SETNAME_ENABLED = "script_setname_enabled"
        private const val KEY_PROOFREADING_ENABLED = "proofreading_enabled"
    }
}
