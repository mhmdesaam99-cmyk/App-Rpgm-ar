package com.example

import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiServerStatus
import com.example.data.LogLevel
import com.example.data.RamPerformanceTier
import com.example.data.TargetLanguage
import com.example.engine.GgufHeaderReader
import com.example.engine.GlossaryScanPayload
import com.example.engine.HyMt2InferenceConfig
import com.example.engine.LocalAiCompletionRuntime
import com.example.engine.LocalAiTranslatorEngine
import com.example.engine.LocalModelStorage
import com.example.engine.LocalServerLlamaRuntime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LocalAiTest {

    // --- GgufHeaderReader ---

    @Test
    fun ggufHeaderReader_parsesValidV3HunyuanDenseHeader() {
        val bytes = buildGgufHeader(
            version = 3,
            tensorCount = 240L,
            kvPairs = listOf(
                "general.architecture" to "hunyuan-dense",
                "general.name" to "Hy-MT2-1.8B"
            )
        )
        val result = GgufHeaderReader.readFromStream(ByteArrayInputStream(bytes))
        assertTrue(result.isSuccess)
        val meta = result.getOrThrow()
        assertEquals(3, meta.version)
        assertEquals("hunyuan-dense", meta.architecture)
        assertEquals("Hy-MT2-1.8B", meta.modelName)
        assertTrue(meta.isKnownSupported)
    }

    @Test
    fun ggufHeaderReader_marksUnknownArchitectureAsUnsupported() {
        val bytes = buildGgufHeader(
            version = 3,
            tensorCount = 10L,
            kvPairs = listOf(
                "general.architecture" to "experimental-future-arch",
                "general.name" to "MysteryModel"
            )
        )
        val meta = GgufHeaderReader.readFromStream(ByteArrayInputStream(bytes)).getOrThrow()
        assertEquals("experimental-future-arch", meta.architecture)
        assertFalse(meta.isKnownSupported)
    }

    @Test
    fun ggufHeaderReader_rejectsInvalidMagicAndTruncatedHeader() {
        val invalidMagic = "PK\u0003\u0004some_zip_bytes".toByteArray(Charsets.UTF_8)
        assertTrue(GgufHeaderReader.readFromStream(ByteArrayInputStream(invalidMagic)).isFailure)

        val truncated = "GGUF\u0003\u0000".toByteArray(Charsets.ISO_8859_1)
        assertTrue(GgufHeaderReader.readFromStream(ByteArrayInputStream(truncated)).isFailure)
    }

    // --- LocalModelStorage ---

    @Test
    fun computeRamProfile_selectsExpectedTierForLowBalancedFastDevices() {
        val low = LocalModelStorage.computeRamProfile(totalRamMb = 4_096L, availableRamMb = 1_500L, cpuCores = 8)
        assertEquals(RamPerformanceTier.LOW, low.tier)
        assertEquals(1024, low.contextLength)
        assertTrue(low.lowRamWarning)
        assertTrue(low.numThreads in 1..2)

        val balanced = LocalModelStorage.computeRamProfile(totalRamMb = 8_192L, availableRamMb = 3_800L, cpuCores = 8)
        assertEquals(RamPerformanceTier.BALANCED, balanced.tier)
        assertEquals(2048, balanced.contextLength)
        assertFalse(balanced.lowRamWarning)
        assertTrue(balanced.numThreads in 2..4)

        val fast = LocalModelStorage.computeRamProfile(totalRamMb = 12_288L, availableRamMb = 6_400L, cpuCores = 8)
        assertEquals(RamPerformanceTier.FAST, fast.tier)
        assertEquals(2048, fast.contextLength)
        assertEquals(512, fast.batchSize)
        assertFalse(fast.lowRamWarning)
        assertTrue(fast.numThreads in 4..6)

        val balancedLowAvail = LocalModelStorage.computeRamProfile(totalRamMb = 8_192L, availableRamMb = 1_200L, cpuCores = 8)
        assertTrue(balancedLowAvail.lowRamWarning)
    }

    @Test
    fun extractSafeGgufEntryName_rejectsZipSlipAndMetadataAndAcceptsValidModel() {
        assertEquals("Hy-MT2-1.8B-Q4_K_M.gguf", LocalModelStorage.extractSafeGgufEntryName("models/Hy-MT2-1.8B-Q4_K_M.gguf"))
        assertEquals("model.gguf", LocalModelStorage.extractSafeGgufEntryName("model.gguf"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("../evil.gguf"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("models/../../evil.gguf"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("/absolute/path/model.gguf"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("__MACOSX/._Hy-MT2.gguf"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("models/readme.txt"))
        assertNull(LocalModelStorage.extractSafeGgufEntryName("models/._hidden.gguf"))
    }

    @Test
    fun sanitizeGgufFileName_cleansSpecialCharsAndAppendsExtension() {
        assertEquals("my_model_1.8B.gguf", LocalModelStorage.sanitizeGgufFileName("my model 1.8B.zip"))
        assertEquals("Hy-MT2-1.8B-Q4_K_M.gguf", LocalModelStorage.sanitizeGgufFileName("folder\\Hy-MT2-1.8B-Q4_K_M.gguf"))
        assertEquals("local_model.gguf", LocalModelStorage.sanitizeGgufFileName("   "))
    }

    // --- LocalServerLlamaRuntime & HyMt2InferenceConfig ---

    @Test
    fun serverHelpers_normalizeUrlAndParseModelsAndCompletion() {
        assertEquals("http://127.0.0.1:8080", LocalServerLlamaRuntime.normalizeServerUrl(" 127.0.0.1:8080/ "))
        assertEquals("https://example.local:9000", LocalServerLlamaRuntime.normalizeServerUrl("https://example.local:9000///"))
        assertEquals("", LocalServerLlamaRuntime.normalizeServerUrl("   "))

        val modelsJson = """{"object":"list","data":[{"id":"Hy-MT2-1.8B-Q4_K_M.gguf"}]}"""
        assertEquals("Hy-MT2-1.8B-Q4_K_M.gguf", LocalServerLlamaRuntime.parseFirstModelName(modelsJson))

        val altModelsJson = """{"models":[{"name":"hy-mt2-local"}]}"""
        assertEquals("hy-mt2-local", LocalServerLlamaRuntime.parseFirstModelName(altModelsJson))

        val chatJson = """{"choices":[{"message":{"role":"assistant","content":"مرحباً يا بطل!<|im_end|>"}}]}"""
        val raw = LocalServerLlamaRuntime.parseChatCompletionText(chatJson)
        assertNotNull(raw)
        assertEquals("مرحباً يا بطل!", HyMt2InferenceConfig.cleanModelOutput(raw!!))
    }

    @Test
    fun cleanModelOutput_stripsStopStrings() {
        assertEquals("مرحباً", HyMt2InferenceConfig.cleanModelOutput("  مرحباً<|im_end|>extra"))
        assertEquals("السيف السحري", HyMt2InferenceConfig.cleanModelOutput("السيف السحري<|endoftext|>"))
        assertEquals("جاهز", HyMt2InferenceConfig.cleanModelOutput("جاهز</s>"))
    }

    // --- LocalAiTranslatorEngine ---

    @Test
    fun buildHyMt2Prompt_matchesOfficialTemplateWithoutSystemPrompt() {
        val prompt = LocalAiTranslatorEngine.buildHyMt2Prompt("Hello, brave hero!", TargetLanguage.ARABIC)
        assertEquals(
            "Translate the following text into Arabic. Note that you should only output the translated result without any additional explanation:\n\nHello, brave hero!",
            prompt
        )
    }

    @Test
    fun localAiEngine_protectsEscapeCodesAndSkipsGlossaryAndRefiner() = runBlocking {
        val capturedPrompts = mutableListOf<String>()
        val fakeRuntime = FakeRuntime(LocalAiRunMode.EMBEDDED) { prompt ->
            capturedPrompts.add(prompt)
            when {
                prompt.contains("QX0XQ") && prompt.contains("QX1XQ") && prompt.contains("QX2XQ") ->
                    "QX2XQ مرحباً يا QX0XQ، لونك هو QX1XQ!"
                else -> "ترجمة مباشرة"
            }
        }
        val engine = LocalAiTranslatorEngine(
            runModeProvider = { LocalAiRunMode.EMBEDDED },
            embeddedRuntime = fakeRuntime,
            serverRuntime = FakeRuntime(LocalAiRunMode.LOCAL_SERVER) { "" }
        )

        // Auto-glossary and proofread must be strict no-ops
        val emptyGlossary = engine.generateAutoGlossary(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            scanPayload = GlossaryScanPayload(
                actorHints = emptyList(),
                placeNames = emptyList(),
                speakerTags = listOf("Hero"),
                contextSnippets = emptyList()
            ),
            modelChain = engine.defaultModelChain,
            onLog = { _, _ -> }
        )
        assertTrue(emptyGlossary.isEmpty())

        val draft = mapOf(1 to "نص خام")
        val unchanged = engine.proofreadBatch(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            items = emptyList(),
            draftTranslations = draft,
            glossary = emptyList(),
            modelChain = engine.defaultModelChain,
            onLog = { _, _ -> }
        )
        assertEquals(draft, unchanged)

        // Escape codes MUST be protected; glossary MUST NOT be injected/masked
        val entry = ExtractedEntry(
            id = 1,
            text = "\\n<Hero> Hello \\N[1], your color is \\C[18]!",
            path = emptyList()
        )
        val glossary = listOf(GlossaryEntry(key = "hello", originalName = "Hello", arabicName = "أهلا_خاص"))
        val res = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = LocalAiTranslatorEngine.MODE_EMBEDDED,
            fallbackModels = emptyList(),
            glossary = glossary,
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        // Control codes are masked as QX0XQ/QX1XQ/QX2XQ, while "Hello" stays literal in prompt
        assertTrue(capturedPrompts.single().contains("Hello"))
        assertFalse(capturedPrompts.single().contains("أهلا_خاص"))
        assertEquals("\\C[18] مرحباً يا \\n<Hero>، لونك هو \\N[1]!", res.translated[1])
        assertTrue(res.keptOriginalIds.isEmpty())
    }

    @Test
    fun localAiEngine_retriesRawOnceThenKeepsOriginalIfCodesStayCorrupted() = runBlocking {
        // Case 1: first masked attempt loses token, raw retry succeeds with exact codes
        var calls = 0
        val retrySucceeds = FakeRuntime(LocalAiRunMode.EMBEDDED) {
            calls++
            if (calls == 1) "مرحباً بدون رموز" else "مرحباً يا \\N[1]!"
        }
        val engine1 = LocalAiTranslatorEngine(
            runModeProvider = { LocalAiRunMode.EMBEDDED },
            embeddedRuntime = retrySucceeds,
            serverRuntime = FakeRuntime(LocalAiRunMode.LOCAL_SERVER) { "" }
        )
        val entry = ExtractedEntry(id = 7, text = "Hello \\N[1]!", path = emptyList())
        val r1 = engine1.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = LocalAiTranslatorEngine.MODE_EMBEDDED,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )
        assertEquals(2, calls)
        assertEquals("مرحباً يا \\N[1]!", r1.translated[7])
        assertTrue(r1.keptOriginalIds.isEmpty())

        // Case 2: both attempts corrupt code -> keep original and mark keptOriginalIds
        val alwaysCorrupt = FakeRuntime(LocalAiRunMode.EMBEDDED) { "مرحباً فقط" }
        val engine2 = LocalAiTranslatorEngine(
            runModeProvider = { LocalAiRunMode.EMBEDDED },
            embeddedRuntime = alwaysCorrupt,
            serverRuntime = FakeRuntime(LocalAiRunMode.LOCAL_SERVER) { "" }
        )
        val r2 = engine2.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = LocalAiTranslatorEngine.MODE_EMBEDDED,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )
        assertEquals(entry.text, r2.translated[7])
        assertTrue(7 in r2.keptOriginalIds)
    }

    private class FakeRuntime(
        override val runMode: LocalAiRunMode,
        private val responder: (String) -> String
    ) : LocalAiCompletionRuntime {
        override suspend fun ensureReady(onLog: (LogLevel, String) -> Unit) = Unit
        override suspend fun complete(userPrompt: String, maxTokens: Int): String = responder(userPrompt)
        override suspend fun checkHealth(): LocalAiServerStatus =
            LocalAiServerStatus.Connected("fake", "fake-model")
        override fun release() = Unit
    }

    private fun buildGgufHeader(
        version: Int,
        tensorCount: Long,
        kvPairs: List<Pair<String, String>>
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("GGUF".toByteArray(Charsets.US_ASCII))
        out.write(leInt(version))
        out.write(leLong(tensorCount))
        out.write(leLong(kvPairs.size.toLong()))
        for ((k, v) in kvPairs) {
            writeGgufString(out, k)
            out.write(leInt(8)) // TYPE_STRING
            writeGgufString(out, v)
        }
        return out.toByteArray()
    }

    private fun writeGgufString(out: ByteArrayOutputStream, s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        out.write(leLong(bytes.size.toLong()))
        out.write(bytes)
    }

    private fun leInt(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()

    private fun leLong(v: Long): ByteArray =
        ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()
}
