package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.AiProvider
import com.example.data.LocalAiRunMode
import com.example.data.SecureApiKeyStore
import com.example.data.ExtractedEntry
import com.example.engine.GeminiTranslatorEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProviderConfigIsolationTest {

    private lateinit var context: Context
    private lateinit var store: SecureApiKeyStore

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SecureApiKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        store = SecureApiKeyStore(context)
    }

    @Test
    fun `provider settings are isolated across gemini openai and standard`() {
        store.saveBatchSize(AiProvider.GEMINI, 35)
        store.saveBatchDelayMs(AiProvider.GEMINI, 2_500L)
        store.setScriptSetNameEnabled(AiProvider.GEMINI, true)
        store.setProofreadingEnabled(AiProvider.GEMINI, true)
        store.setAutoGlossaryEnabled(AiProvider.GEMINI, false)

        store.saveBatchSize(AiProvider.OPENAI, 12)
        store.saveBatchDelayMs(AiProvider.OPENAI, 400L)
        store.setScriptSetNameEnabled(AiProvider.OPENAI, false)
        store.setProofreadingEnabled(AiProvider.OPENAI, false)
        store.setAutoGlossaryEnabled(AiProvider.OPENAI, true)

        store.saveBatchSize(AiProvider.STANDARD, 25)
        store.saveBatchDelayMs(AiProvider.STANDARD, 1_500L)
        store.setScriptSetNameEnabled(AiProvider.STANDARD, true)

        val gemini = store.getProviderConfig(AiProvider.GEMINI)
        val openAi = store.getProviderConfig(AiProvider.OPENAI)
        val standard = store.getProviderConfig(AiProvider.STANDARD)

        assertEquals(35, gemini.batchSize)
        assertEquals(2_500L, gemini.batchDelayMs)
        assertTrue(gemini.scriptSetNameEnabled)
        assertTrue(gemini.proofreadingEnabled)
        assertFalse(gemini.autoGlossaryEnabled)

        assertEquals(12, openAi.batchSize)
        assertEquals(400L, openAi.batchDelayMs)
        assertFalse(openAi.scriptSetNameEnabled)
        assertFalse(openAi.proofreadingEnabled)
        assertTrue(openAi.autoGlossaryEnabled)

        assertEquals(25, standard.batchSize)
        assertEquals(1_500L, standard.batchDelayMs)
        assertTrue(standard.scriptSetNameEnabled)
        assertFalse(standard.proofreadingEnabled)
        assertFalse(standard.autoGlossaryEnabled)
    }

    @Test
    fun `local and local_ai enforce unsupported option restrictions`() {
        store.saveBatchSize(AiProvider.LOCAL_AI, 30)
        store.saveBatchDelayMs(AiProvider.LOCAL_AI, 5_000L)
        store.setProofreadingEnabled(AiProvider.LOCAL_AI, true)
        store.setAutoGlossaryEnabled(AiProvider.LOCAL_AI, true)
        store.setScriptSetNameEnabled(AiProvider.LOCAL_AI, true)

        val localAi = store.getProviderConfig(AiProvider.LOCAL_AI)
        assertEquals(1, localAi.batchSize)
        assertEquals(0L, localAi.batchDelayMs)
        assertFalse(localAi.proofreadingEnabled)
        assertFalse(localAi.autoGlossaryEnabled)
        assertTrue(localAi.scriptSetNameEnabled)

        store.saveBatchDelayMs(AiProvider.LOCAL, 3_000L)
        store.setProofreadingEnabled(AiProvider.LOCAL, true)
        store.setAutoGlossaryEnabled(AiProvider.LOCAL, true)
        store.saveBatchSize(AiProvider.LOCAL, 40)

        val local = store.getProviderConfig(AiProvider.LOCAL)
        assertEquals(40, local.batchSize)
        assertEquals(0L, local.batchDelayMs)
        assertFalse(local.proofreadingEnabled)
        assertFalse(local.autoGlossaryEnabled)

        store.setProofreadingEnabled(AiProvider.STANDARD, true)
        store.setAutoGlossaryEnabled(AiProvider.STANDARD, true)
        val standard = store.getProviderConfig(AiProvider.STANDARD)
        assertFalse(standard.proofreadingEnabled)
        assertFalse(standard.autoGlossaryEnabled)
    }

    @Test
    fun `legacy shared preferences values are preserved via fallback`() {
        context.getSharedPreferences(SecureApiKeyStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt("batch_size", 32)
            .putLong("batch_delay_ms", 1_750L)
            .putBoolean("script_setname_enabled", true)
            .putBoolean("proofreading_enabled", true)
            .putBoolean("auto_glossary_enabled", false)
            .commit()

        val gemini = store.getProviderConfig(AiProvider.GEMINI)
        assertEquals(32, gemini.batchSize)
        assertEquals(1_750L, gemini.batchDelayMs)
        assertTrue(gemini.scriptSetNameEnabled)
        assertTrue(gemini.proofreadingEnabled)
        assertFalse(gemini.autoGlossaryEnabled)

        // Updating OpenAI must not overwrite Gemini's legacy fallback values
        store.saveBatchSize(AiProvider.OPENAI, 10)
        assertEquals(10, store.getBatchSize(AiProvider.OPENAI))
        assertEquals(32, store.getBatchSize(AiProvider.GEMINI))
    }

    @Test
    fun `isProviderConfigured reflects readiness for each provider`() {
        assertTrue(store.isProviderConfigured(AiProvider.LOCAL))
        assertTrue(store.isProviderConfigured(AiProvider.STANDARD))
        assertFalse(store.isProviderConfigured(AiProvider.GEMINI))
        assertFalse(store.isProviderConfigured(AiProvider.OPENAI))

        store.saveLocalAiRunMode(LocalAiRunMode.EMBEDDED)
        store.saveLocalAiModelPath(null)
        assertFalse(store.isProviderConfigured(AiProvider.LOCAL_AI))

        val tempModel = File.createTempFile("test_model_", ".gguf", context.cacheDir)
        try {
            store.saveLocalAiModelPath(tempModel.absolutePath)
            assertTrue(store.isProviderConfigured(AiProvider.LOCAL_AI))
        } finally {
            tempModel.delete()
        }
        assertFalse(store.isProviderConfigured(AiProvider.LOCAL_AI))

        store.saveLocalAiRunMode(LocalAiRunMode.LOCAL_SERVER)
        store.saveLocalAiServerUrl("http://127.0.0.1:8080")
        assertTrue(store.isProviderConfigured(AiProvider.LOCAL_AI))
    }

    @Test
    fun `batch size allows up to 100 clamps out of range and preserves local_ai lock`() {
        store.saveBatchSize(AiProvider.STANDARD, 60)
        assertEquals(60, store.getBatchSize(AiProvider.STANDARD))

        store.saveBatchSize(AiProvider.GEMINI, 100)
        assertEquals(100, store.getBatchSize(AiProvider.GEMINI))

        store.saveBatchSize(AiProvider.OPENAI, 150)
        assertEquals(SecureApiKeyStore.MAX_BATCH_SIZE, store.getBatchSize(AiProvider.OPENAI))

        store.saveBatchSize(AiProvider.STANDARD, 1)
        assertEquals(SecureApiKeyStore.MIN_BATCH_SIZE, store.getBatchSize(AiProvider.STANDARD))

        store.saveBatchSize(AiProvider.LOCAL_AI, 80)
        assertEquals(1, store.getBatchSize(AiProvider.LOCAL_AI))
    }

    @Test
    fun `recommendedMaxBatchSizeFor returns expected safe limits per provider`() {
        assertEquals(30, SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.STANDARD))
        assertEquals(30, SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.GEMINI))
        assertEquals(30, SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.OPENAI))
        assertEquals(50, SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.LOCAL))
        assertEquals(1, SecureApiKeyStore.recommendedMaxBatchSizeFor(AiProvider.LOCAL_AI))
    }

    @Test
    fun `chunkEntriesForTranslation honors large maxItems while still respecting maxChars`() {
        val shortEntries = (1..80).map { i ->
            ExtractedEntry(id = i, text = "Hi $i", path = emptyList())
        }
        val singleChunk = GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = shortEntries,
            maxItems = 80
        )
        assertEquals(1, singleChunk.size)
        assertEquals(80, singleChunk.first().size)

        val longEntries = (1..80).map { i ->
            ExtractedEntry(id = i, text = "Dialog line number $i: " + "A".repeat(80), path = emptyList())
        }
        val charSplitChunks = GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = longEntries,
            maxItems = 80
        )
        assertTrue(charSplitChunks.size > 1)
        assertEquals(80, charSplitChunks.sumOf { it.size })
    }

    @Test
    fun `batch size 45 persists across store instances and chunks 45 items per batch`() {
        store.saveBatchSize(AiProvider.GEMINI, 45)
        store.saveBatchSize(AiProvider.OPENAI, 45)
        store.saveBatchSize(AiProvider.STANDARD, 45)

        val reloaded = SecureApiKeyStore(context)
        assertEquals(45, reloaded.getBatchSize(AiProvider.GEMINI))
        assertEquals(45, reloaded.getBatchSize(AiProvider.OPENAI))
        assertEquals(45, reloaded.getBatchSize(AiProvider.STANDARD))

        val entries = (1..95).map { i ->
            ExtractedEntry(id = i, text = "Line $i", path = emptyList())
        }
        val chunks = GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = entries,
            maxItems = reloaded.getBatchSize(AiProvider.GEMINI)
        )
        assertEquals(listOf(45, 45, 5), chunks.map { it.size })
    }
}
