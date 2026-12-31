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
 * Stores user-entered API keys (Google Gemini & OpenAI Platform) encrypted at rest with
 * Android Keystore (AES-256-GCM). Preferences are excluded from cloud backup/transfers.
 */
class SecureApiKeyStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun getActiveProvider(): AiProvider =
        AiProvider.fromRaw(prefs.getString(KEY_ACTIVE_PROVIDER, AiProvider.LOCAL.rawValue))

    fun saveActiveProvider(provider: AiProvider) {
        prefs.edit()
            .putString(KEY_ACTIVE_PROVIDER, provider.rawValue)
            .commit()
    }

    fun saveApiKey(rawKey: String) = saveApiKey(getActiveProvider(), rawKey)

    fun saveApiKey(provider: AiProvider, rawKey: String) {
        if (!provider.requiresApiKey) return
        val trimmed = rawKey.trim()
        if (trimmed.isEmpty()) {
            clearApiKey(provider)
            return
        }
        val (cipherKey, ivKey) = keyPrefsFor(provider)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val encrypted = cipher.doFinal(trimmed.toByteArray(Charsets.UTF_8))
            val iv = cipher.iv
            prefs.edit()
                .putString(cipherKey, Base64.encodeToString(encrypted, Base64.NO_WRAP))
                .putString(ivKey, Base64.encodeToString(iv, Base64.NO_WRAP))
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to encrypt API key for ${provider.rawValue}", e)
            throw IllegalStateException("تعذر تشفير وحفظ مفتاح API محلياً.", e)
        }
    }

    fun getApiKey(): String = getApiKey(getActiveProvider())

    fun getApiKey(provider: AiProvider): String {
        if (!provider.requiresApiKey) return ""
        val (cipherKey, ivKey) = keyPrefsFor(provider)
        val ciphertextB64 = prefs.getString(cipherKey, null) ?: return ""
        val ivB64 = prefs.getString(ivKey, null) ?: return ""
        return try {
            val secretKey = getOrCreateSecretKey()
            val ciphertext = Base64.decode(ciphertextB64, Base64.NO_WRAP)
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_LENGTH, iv))
            String(cipher.doFinal(ciphertext), Charsets.UTF_8).trim()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to decrypt API key for ${provider.rawValue}; clearing unreadable entry", e)
            clearApiKey(provider)
            ""
        }
    }

    fun hasApiKey(): Boolean = hasApiKey(getActiveProvider())

    fun hasApiKey(provider: AiProvider): Boolean =
        if (!provider.requiresApiKey) true else getApiKey(provider).isNotBlank()

    fun clearApiKey() = clearApiKey(getActiveProvider())

    fun clearApiKey(provider: AiProvider) {
        if (!provider.requiresApiKey) return
        val (cipherKey, ivKey) = keyPrefsFor(provider)
        prefs.edit()
            .remove(cipherKey)
            .remove(ivKey)
            .commit()
    }

    fun getSelectedModel(): String = getSelectedModel(getActiveProvider())

    fun getSelectedModel(provider: AiProvider): String {
        val key = modelPrefFor(provider)
        val fallbackDefault = defaultModelFor(provider)
        return prefs.getString(key, fallbackDefault).orEmpty().ifBlank { fallbackDefault }
    }

    fun saveSelectedModel(modelId: String, isFallback: Boolean) =
        saveSelectedModel(getActiveProvider(), modelId, isFallback)

    fun saveSelectedModel(provider: AiProvider, modelId: String, isFallback: Boolean) {
        val clean = modelId.trim()
            .let { if (provider == AiProvider.GEMINI) it.removePrefix("models/") else it }
            .ifBlank { defaultModelFor(provider) }
        prefs.edit()
            .putString(modelPrefFor(provider), clean)
            .putBoolean(modelFallbackPrefFor(provider), isFallback)
            .commit()
    }

    fun isModelFallback(): Boolean = isModelFallback(getActiveProvider())

    fun isModelFallback(provider: AiProvider): Boolean =
        prefs.getBoolean(modelFallbackPrefFor(provider), false)

    fun isAutoModelEnabled(): Boolean = isAutoModelEnabled(getActiveProvider())

    fun isAutoModelEnabled(provider: AiProvider): Boolean =
        prefs.getBoolean(autoModelPrefFor(provider), true)

    fun setAutoModelEnabled(enabled: Boolean) = setAutoModelEnabled(getActiveProvider(), enabled)

    fun setAutoModelEnabled(provider: AiProvider, enabled: Boolean) {
        prefs.edit()
            .putBoolean(autoModelPrefFor(provider), enabled)
            .commit()
    }

    fun getBatchDelayMs(): Long = getBatchDelayMs(getActiveProvider())

    fun getBatchDelayMs(provider: AiProvider): Long = when (provider) {
        AiProvider.LOCAL, AiProvider.LOCAL_AI -> 0L
        else -> prefs.getLong(
            batchDelayPrefFor(provider),
            prefs.getLong(KEY_BATCH_DELAY_MS, DEFAULT_BATCH_DELAY_MS)
        ).coerceIn(0L, 10_000L)
    }

    fun saveBatchDelayMs(delayMs: Long) = saveBatchDelayMs(getActiveProvider(), delayMs)

    fun saveBatchDelayMs(provider: AiProvider, delayMs: Long) {
        if (provider == AiProvider.LOCAL || provider == AiProvider.LOCAL_AI) return
        val clamped = delayMs.coerceIn(0L, 10_000L)
        prefs.edit()
            .putLong(batchDelayPrefFor(provider), clamped)
            .commit()
    }

    fun getBatchSize(): Int = getBatchSize(getActiveProvider())

    fun getBatchSize(provider: AiProvider): Int = when (provider) {
        AiProvider.LOCAL_AI -> 1
        else -> prefs.getInt(
            batchSizePrefFor(provider),
            prefs.getInt(KEY_BATCH_SIZE, DEFAULT_BATCH_SIZE)
        ).coerceIn(MIN_BATCH_SIZE, MAX_BATCH_SIZE)
    }

    fun saveBatchSize(batchSize: Int) = saveBatchSize(getActiveProvider(), batchSize)

    fun saveBatchSize(provider: AiProvider, batchSize: Int) {
        if (provider == AiProvider.LOCAL_AI) return
        val clamped = batchSize.coerceIn(MIN_BATCH_SIZE, MAX_BATCH_SIZE)
        prefs.edit()
            .putInt(batchSizePrefFor(provider), clamped)
            .commit()
    }

    fun isScriptSetNameEnabled(): Boolean = isScriptSetNameEnabled(getActiveProvider())

    fun isScriptSetNameEnabled(provider: AiProvider): Boolean =
        prefs.getBoolean(
            scriptSetNamePrefFor(provider),
            prefs.getBoolean(KEY_SCRIPT_SETNAME_ENABLED, false)
        )

    fun setScriptSetNameEnabled(enabled: Boolean) = setScriptSetNameEnabled(getActiveProvider(), enabled)

    fun setScriptSetNameEnabled(provider: AiProvider, enabled: Boolean) {
        prefs.edit()
            .putBoolean(scriptSetNamePrefFor(provider), enabled)
            .commit()
    }

    fun isProofreadingEnabled(): Boolean = isProofreadingEnabled(getActiveProvider())

    fun isProofreadingEnabled(provider: AiProvider): Boolean =
        if (!provider.requiresApiKey) false
        else prefs.getBoolean(
            proofreadingPrefFor(provider),
            prefs.getBoolean(KEY_PROOFREADING_ENABLED, false)
        )

    fun setProofreadingEnabled(enabled: Boolean) = setProofreadingEnabled(getActiveProvider(), enabled)

    fun setProofreadingEnabled(provider: AiProvider, enabled: Boolean) {
        if (!provider.requiresApiKey) return
        prefs.edit()
            .putBoolean(proofreadingPrefFor(provider), enabled)
            .commit()
    }

    fun isAutoGlossaryEnabled(): Boolean = isAutoGlossaryEnabled(getActiveProvider())

    fun isAutoGlossaryEnabled(provider: AiProvider): Boolean =
        if (!provider.requiresApiKey) false
        else prefs.getBoolean(
            autoGlossaryPrefFor(provider),
            prefs.getBoolean(KEY_AUTO_GLOSSARY_ENABLED, true)
        )

    fun setAutoGlossaryEnabled(enabled: Boolean) = setAutoGlossaryEnabled(getActiveProvider(), enabled)

    fun setAutoGlossaryEnabled(provider: AiProvider, enabled: Boolean) {
        if (!provider.requiresApiKey) return
        prefs.edit()
            .putBoolean(autoGlossaryPrefFor(provider), enabled)
            .commit()
    }

    fun getArabicDialect(): ArabicDialect =
        ArabicDialect.fromRaw(prefs.getString(KEY_ARABIC_DIALECT, ArabicDialect.MSA.rawValue))

    fun setArabicDialect(dialect: ArabicDialect) {
        prefs.edit()
            .putString(KEY_ARABIC_DIALECT, dialect.rawValue)
            .commit()
    }

    fun isKeepAwakeInBackground(): Boolean =
        prefs.getBoolean(KEY_KEEP_AWAKE_IN_BACKGROUND, true)

    fun setKeepAwakeInBackground(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_KEEP_AWAKE_IN_BACKGROUND, enabled)
            .commit()
    }

    fun getExtractionFilter(): ExtractionFilterConfig = ExtractionFilterConfig(
        hideTags = prefs.getBoolean(KEY_FILTER_HIDE_TAGS, true),
        inlinePattern = HideTagInlinePattern.fromRaw(
            prefs.getString(KEY_FILTER_INLINE_PATTERN, HideTagInlinePattern.SAFE_QX.rawValue)
        ),
        hideDuplicates = prefs.getBoolean(KEY_FILTER_HIDE_DUPLICATES, true),
        includeScripts = prefs.getBoolean(
            KEY_FILTER_INCLUDE_SCRIPTS,
            prefs.getBoolean(KEY_SCRIPT_SETNAME_ENABLED, false)
        ),
        skipPureTagLines = prefs.getBoolean(KEY_FILTER_SKIP_PURE_TAGS, true),
        skipAlreadyArabic = prefs.getBoolean(KEY_FILTER_SKIP_ARABIC, true),
        fixLineFormatting = prefs.getBoolean(KEY_FILTER_FIX_FORMATTING, true),
        hideNamesAndVars = prefs.getBoolean(KEY_FILTER_HIDE_NAMES_VARS, true),
        hideColorsAndStyles = prefs.getBoolean(KEY_FILTER_HIDE_COLORS_STYLES, true),
        hideFlowAndWait = prefs.getBoolean(KEY_FILTER_HIDE_FLOW_WAIT, true),
        hideSpeakerTags = prefs.getBoolean(KEY_FILTER_HIDE_SPEAKER_TAGS, true),
        hidePluginAndPlaceholders = prefs.getBoolean(KEY_FILTER_HIDE_PLUGINS, true),
        hideNewlineEscapes = prefs.getBoolean(KEY_FILTER_HIDE_NEWLINES, false)
    )

    fun saveExtractionFilter(config: ExtractionFilterConfig) {
        prefs.edit()
            .putBoolean(KEY_FILTER_HIDE_TAGS, config.hideTags)
            .putString(KEY_FILTER_INLINE_PATTERN, config.inlinePattern.rawValue)
            .putBoolean(KEY_FILTER_HIDE_DUPLICATES, config.hideDuplicates)
            .putBoolean(KEY_FILTER_INCLUDE_SCRIPTS, config.includeScripts)
            .putBoolean(KEY_FILTER_SKIP_PURE_TAGS, config.skipPureTagLines)
            .putBoolean(KEY_FILTER_SKIP_ARABIC, config.skipAlreadyArabic)
            .putBoolean(KEY_FILTER_FIX_FORMATTING, config.fixLineFormatting)
            .putBoolean(KEY_FILTER_HIDE_NAMES_VARS, config.hideNamesAndVars)
            .putBoolean(KEY_FILTER_HIDE_COLORS_STYLES, config.hideColorsAndStyles)
            .putBoolean(KEY_FILTER_HIDE_FLOW_WAIT, config.hideFlowAndWait)
            .putBoolean(KEY_FILTER_HIDE_SPEAKER_TAGS, config.hideSpeakerTags)
            .putBoolean(KEY_FILTER_HIDE_PLUGINS, config.hidePluginAndPlaceholders)
            .putBoolean(KEY_FILTER_HIDE_NEWLINES, config.hideNewlineEscapes)
            .commit()
    }

    fun isProviderConfigured(provider: AiProvider): Boolean = when (provider) {
        AiProvider.GEMINI, AiProvider.OPENAI -> hasApiKey(provider)
        AiProvider.LOCAL_AI -> when (getLocalAiRunMode()) {
            LocalAiRunMode.EMBEDDED -> {
                val path = getLocalAiModelPath()
                !path.isNullOrBlank() && java.io.File(path).exists()
            }
            LocalAiRunMode.LOCAL_SERVER -> getLocalAiServerUrl().isNotBlank()
        }
        AiProvider.LOCAL, AiProvider.STANDARD -> true
    }

    fun getProviderConfig(provider: AiProvider): ProviderConfig = ProviderConfig(
        provider = provider,
        isConfigured = isProviderConfigured(provider),
        selectedModel = getSelectedModel(provider),
        autoModelEnabled = isAutoModelEnabled(provider),
        isModelFallback = isModelFallback(provider),
        batchSize = getBatchSize(provider),
        batchDelayMs = getBatchDelayMs(provider),
        scriptSetNameEnabled = isScriptSetNameEnabled(provider),
        proofreadingEnabled = isProofreadingEnabled(provider),
        autoGlossaryEnabled = isAutoGlossaryEnabled(provider)
    )

    fun getAllProviderConfigs(): Map<AiProvider, ProviderConfig> =
        AiProvider.entries.associateWith { getProviderConfig(it) }

    fun getLocalSourceLanguage(): String =
        prefs.getString(KEY_LOCAL_SOURCE_LANG, DEFAULT_LOCAL_SOURCE_LANG).orEmpty().ifBlank { DEFAULT_LOCAL_SOURCE_LANG }

    fun saveLocalSourceLanguage(code: String) {
        val clean = code.trim().lowercase().ifBlank { DEFAULT_LOCAL_SOURCE_LANG }
        prefs.edit()
            .putString(KEY_LOCAL_SOURCE_LANG, clean)
            .commit()
    }

    fun isBuiltInRpgGlossaryEnabled(): Boolean =
        prefs.getBoolean(KEY_BUILTIN_RPG_GLOSSARY_ENABLED, true)

    fun setBuiltInRpgGlossaryEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_BUILTIN_RPG_GLOSSARY_ENABLED, enabled)
            .commit()
    }

    fun isLocalSmartSplitEnabled(): Boolean =
        prefs.getBoolean(KEY_LOCAL_SMART_SPLIT_ENABLED, true)

    fun setLocalSmartSplitEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_LOCAL_SMART_SPLIT_ENABLED, enabled)
            .commit()
    }

    fun isLocalArabicRefinerEnabled(): Boolean =
        prefs.getBoolean(KEY_LOCAL_ARABIC_REFINER_ENABLED, true)

    fun setLocalArabicRefinerEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_LOCAL_ARABIC_REFINER_ENABLED, enabled)
            .commit()
    }

    fun isLocalTmEnabled(): Boolean =
        prefs.getBoolean(KEY_LOCAL_TM_ENABLED, true)

    fun setLocalTmEnabled(enabled: Boolean) {
        prefs.edit()
            .putBoolean(KEY_LOCAL_TM_ENABLED, enabled)
            .commit()
    }

    fun getLocalTmScope(): String =
        prefs.getString(KEY_LOCAL_TM_SCOPE, DEFAULT_LOCAL_TM_SCOPE).orEmpty().ifBlank { DEFAULT_LOCAL_TM_SCOPE }

    fun getLocalAiRunMode(): LocalAiRunMode =
        LocalAiRunMode.fromRaw(prefs.getString(KEY_LOCAL_AI_RUN_MODE, LocalAiRunMode.EMBEDDED.rawValue))

    fun saveLocalAiRunMode(mode: LocalAiRunMode) {
        prefs.edit()
            .putString(KEY_LOCAL_AI_RUN_MODE, mode.rawValue)
            .commit()
    }

    fun getLocalAiModelPath(): String? =
        prefs.getString(KEY_LOCAL_AI_MODEL_PATH, null)?.takeIf { it.isNotBlank() }

    fun saveLocalAiModelPath(path: String?) {
        prefs.edit()
            .apply {
                if (path.isNullOrBlank()) remove(KEY_LOCAL_AI_MODEL_PATH)
                else putString(KEY_LOCAL_AI_MODEL_PATH, path)
            }
            .commit()
    }

    fun getLocalAiServerUrl(): String =
        prefs.getString(KEY_LOCAL_AI_SERVER_URL, LocalAiUiState.DEFAULT_LOCAL_AI_SERVER_URL)
            .orEmpty()
            .ifBlank { LocalAiUiState.DEFAULT_LOCAL_AI_SERVER_URL }

    fun saveLocalAiServerUrl(url: String) {
        val clean = url.trim().ifBlank { LocalAiUiState.DEFAULT_LOCAL_AI_SERVER_URL }
        prefs.edit()
            .putString(KEY_LOCAL_AI_SERVER_URL, clean)
            .commit()
    }

    private fun keyPrefsFor(provider: AiProvider): Pair<String, String> = when (provider) {
        AiProvider.GEMINI -> KEY_CIPHERTEXT to KEY_IV
        AiProvider.OPENAI -> KEY_OPENAI_CIPHERTEXT to KEY_OPENAI_IV
        AiProvider.STANDARD, AiProvider.LOCAL, AiProvider.LOCAL_AI ->
            error("Provider ${provider.rawValue} does not store an API key")
    }

    private fun modelPrefFor(provider: AiProvider): String = when (provider) {
        AiProvider.GEMINI -> KEY_SELECTED_MODEL
        AiProvider.OPENAI -> KEY_OPENAI_SELECTED_MODEL
        AiProvider.STANDARD -> KEY_STANDARD_SELECTED_MODEL
        AiProvider.LOCAL -> KEY_LOCAL_SELECTED_MODEL
        AiProvider.LOCAL_AI -> KEY_LOCAL_AI_SELECTED_MODEL
    }

    private fun modelFallbackPrefFor(provider: AiProvider): String = when (provider) {
        AiProvider.GEMINI -> KEY_MODEL_IS_FALLBACK
        AiProvider.OPENAI -> KEY_OPENAI_MODEL_IS_FALLBACK
        AiProvider.STANDARD -> KEY_STANDARD_MODEL_IS_FALLBACK
        AiProvider.LOCAL -> KEY_LOCAL_MODEL_IS_FALLBACK
        AiProvider.LOCAL_AI -> KEY_LOCAL_AI_MODEL_IS_FALLBACK
    }

    private fun autoModelPrefFor(provider: AiProvider): String = when (provider) {
        AiProvider.GEMINI -> KEY_AUTO_MODEL_ENABLED
        AiProvider.OPENAI -> KEY_OPENAI_AUTO_MODEL_ENABLED
        AiProvider.STANDARD -> KEY_STANDARD_AUTO_MODEL_ENABLED
        AiProvider.LOCAL -> KEY_LOCAL_AUTO_MODEL_ENABLED
        AiProvider.LOCAL_AI -> KEY_LOCAL_AI_AUTO_MODEL_ENABLED
    }

    private fun batchSizePrefFor(provider: AiProvider): String = "provider_${provider.rawValue}_batch_size"
    private fun batchDelayPrefFor(provider: AiProvider): String = "provider_${provider.rawValue}_batch_delay_ms"
    private fun scriptSetNamePrefFor(provider: AiProvider): String = "provider_${provider.rawValue}_script_setname"
    private fun proofreadingPrefFor(provider: AiProvider): String = "provider_${provider.rawValue}_proofreading"
    private fun autoGlossaryPrefFor(provider: AiProvider): String = "provider_${provider.rawValue}_auto_glossary"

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
        const val DEFAULT_OPENAI_MODEL = "gpt-4o-mini"
        const val DEFAULT_STANDARD_MODEL = "google_translate"
        const val DEFAULT_LOCAL_MODEL = "local_mlkit"
        const val DEFAULT_LOCAL_AI_MODEL = "local_ai_embedded"
        const val DEFAULT_LOCAL_SOURCE_LANG = "en"
        const val DEFAULT_BATCH_DELAY_MS = 1_000L
        const val DEFAULT_BATCH_SIZE = 20
        const val MIN_BATCH_SIZE = 5
        const val MAX_BATCH_SIZE = 100

        private const val KEY_ACTIVE_PROVIDER = "active_ai_provider"
        private const val KEY_CIPHERTEXT = "encrypted_api_key"
        private const val KEY_IV = "encrypted_api_key_iv"
        private const val KEY_SELECTED_MODEL = "selected_gemini_model"
        private const val KEY_MODEL_IS_FALLBACK = "selected_gemini_model_fallback"
        private const val KEY_AUTO_MODEL_ENABLED = "auto_model_enabled"

        private const val KEY_OPENAI_CIPHERTEXT = "encrypted_openai_api_key"
        private const val KEY_OPENAI_IV = "encrypted_openai_api_key_iv"
        private const val KEY_OPENAI_SELECTED_MODEL = "selected_openai_model"
        private const val KEY_OPENAI_MODEL_IS_FALLBACK = "selected_openai_model_fallback"
        private const val KEY_OPENAI_AUTO_MODEL_ENABLED = "openai_auto_model_enabled"

        private const val KEY_STANDARD_SELECTED_MODEL = "selected_standard_engine"
        private const val KEY_STANDARD_MODEL_IS_FALLBACK = "selected_standard_engine_fallback"
        private const val KEY_STANDARD_AUTO_MODEL_ENABLED = "standard_auto_engine_enabled"

        private const val KEY_LOCAL_SELECTED_MODEL = "selected_local_mode"
        private const val KEY_LOCAL_MODEL_IS_FALLBACK = "selected_local_mode_fallback"
        private const val KEY_LOCAL_AUTO_MODEL_ENABLED = "local_auto_mode_enabled"
        private const val KEY_LOCAL_SOURCE_LANG = "local_source_language"
        private const val KEY_BUILTIN_RPG_GLOSSARY_ENABLED = "builtin_rpg_glossary_enabled"
        private const val KEY_LOCAL_SMART_SPLIT_ENABLED = "local_smart_split_enabled"
        private const val KEY_LOCAL_ARABIC_REFINER_ENABLED = "local_arabic_refiner_enabled"
        private const val KEY_LOCAL_TM_ENABLED = "local_tm_enabled"
        private const val KEY_LOCAL_TM_SCOPE = "local_tm_scope"
        const val DEFAULT_LOCAL_TM_SCOPE = "global"

        private const val KEY_LOCAL_AI_SELECTED_MODEL = "selected_local_ai_mode"
        private const val KEY_LOCAL_AI_MODEL_IS_FALLBACK = "selected_local_ai_mode_fallback"
        private const val KEY_LOCAL_AI_AUTO_MODEL_ENABLED = "local_ai_auto_mode_enabled"
        private const val KEY_LOCAL_AI_RUN_MODE = "local_ai_run_mode"
        private const val KEY_LOCAL_AI_MODEL_PATH = "local_ai_model_path"
        private const val KEY_LOCAL_AI_SERVER_URL = "local_ai_server_url"

        private const val KEY_BATCH_DELAY_MS = "batch_delay_ms"
        private const val KEY_BATCH_SIZE = "batch_size"
        private const val KEY_SCRIPT_SETNAME_ENABLED = "script_setname_enabled"
        private const val KEY_PROOFREADING_ENABLED = "proofreading_enabled"
        private const val KEY_AUTO_GLOSSARY_ENABLED = "auto_glossary_enabled"
        private const val KEY_ARABIC_DIALECT = "arabic_dialect"
        private const val KEY_KEEP_AWAKE_IN_BACKGROUND = "keep_awake_in_background"

        private const val KEY_FILTER_HIDE_TAGS = "extract_filter_hide_tags"
        private const val KEY_FILTER_INLINE_PATTERN = "extract_filter_inline_pattern"
        private const val KEY_FILTER_HIDE_DUPLICATES = "extract_filter_hide_duplicates"
        private const val KEY_FILTER_INCLUDE_SCRIPTS = "extract_filter_include_scripts"
        private const val KEY_FILTER_SKIP_PURE_TAGS = "extract_filter_skip_pure_tags"
        private const val KEY_FILTER_SKIP_ARABIC = "extract_filter_skip_arabic"
        private const val KEY_FILTER_FIX_FORMATTING = "extract_filter_fix_formatting"
        private const val KEY_FILTER_HIDE_NAMES_VARS = "extract_filter_hide_names_vars"
        private const val KEY_FILTER_HIDE_COLORS_STYLES = "extract_filter_hide_colors_styles"
        private const val KEY_FILTER_HIDE_FLOW_WAIT = "extract_filter_hide_flow_wait"
        private const val KEY_FILTER_HIDE_SPEAKER_TAGS = "extract_filter_hide_speaker_tags"
        private const val KEY_FILTER_HIDE_PLUGINS = "extract_filter_hide_plugins"
        private const val KEY_FILTER_HIDE_NEWLINES = "extract_filter_hide_newlines"

        fun defaultModelFor(provider: AiProvider): String = when (provider) {
            AiProvider.GEMINI -> DEFAULT_MODEL
            AiProvider.OPENAI -> DEFAULT_OPENAI_MODEL
            AiProvider.STANDARD -> DEFAULT_STANDARD_MODEL
            AiProvider.LOCAL -> DEFAULT_LOCAL_MODEL
            AiProvider.LOCAL_AI -> DEFAULT_LOCAL_AI_MODEL
        }

        fun recommendedMaxBatchSizeFor(provider: AiProvider): Int = when (provider) {
            AiProvider.STANDARD -> 30
            AiProvider.GEMINI -> 30
            AiProvider.OPENAI -> 30
            AiProvider.LOCAL -> 50
            AiProvider.LOCAL_AI -> 1
        }
    }
}
