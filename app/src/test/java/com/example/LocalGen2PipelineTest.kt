package com.example

import com.example.data.GlossaryEntry
import com.example.data.TargetLanguage
import com.example.data.TmOrigin
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.EscapeCodeValidator
import com.example.engine.LocalArabicRefiner
import com.example.engine.LocalSentenceSplitter
import com.example.engine.LocalTranslatorEngine
import com.example.engine.PostCorrectionRules
import com.example.data.LocalQualityRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalGen2PipelineTest {

    @Test
    fun normalizeKey_stripsBidiMarksAndOuterSpaces_preservesCase() {
        val raw = " \u200F\u200EHello   \t World\u202C  "
        val normalized = LocalSentenceSplitter.normalizeKey(raw)
        assertEquals("Hello World", normalized)

        assertTrue(
            LocalSentenceSplitter.normalizeKey("Hello") !=
                LocalSentenceSplitter.normalizeKey("hello")
        )
    }

    @Test
    fun sentenceSplitter_preservesDecimalsAbbreviationsEllipsisAndCodes() {
        val longLine =
            "Dr. Smith traveled 3.5 miles past the gate\\c[18]... Then he spoke with \\n<Captain> before returning to the camp. " +
                "Everyone in the eastern valley waited patiently for news from the border tower and prepared supplies for the road."

        val plan = LocalSentenceSplitter.splitIfLong(longLine, maxChars = 100)
        assertTrue(plan.wasSplit)
        assertTrue(plan.chunks.size >= 2)
        // Decimals & abbreviations must not be split apart
        assertTrue(plan.chunks.any { it.text.contains("Dr. Smith") && it.text.contains("3.5") })
        assertTrue(plan.chunks.any { it.text.contains("\\c[18]...") })

        val reassembled = LocalSentenceSplitter.reassemble(plan.chunks.map { it.text }, plan)
        assertTrue(reassembled.integrityOk)
        assertEquals(longLine, reassembled.text)

        val broken = LocalSentenceSplitter.reassemble(listOf("only one"), plan)
        assertFalse(broken.integrityOk)
    }

    @Test
    fun sentenceSplitter_handlesLongTextWithoutPunctuation() {
        val line = "alpha beta gamma delta epsilon zeta eta theta iota kappa lambda mu nu xi omicron pi rho sigma tau upsilon phi chi psi omega"
        val plan = LocalSentenceSplitter.splitIfLong(line, maxChars = 80)
        assertFalse(plan.wasSplit)
        assertEquals(1, plan.chunks.size)
    }

    @Test
    fun arabicRefiner_localizesDialoguePunctuationAndProtectsNumbersCodesUrls() {
        val sample = "مرحباً يا صديقي , معك 1,000 ذهب؟ \\c[18]https://example.com?a=1\\c[0] وتفاصيل img/faces/hero.png ; هل أنت مستعد ?"
        val refinedOn = LocalArabicRefiner.refine(sample, localizePunctuation = true)

        assertTrue(refinedOn.contains("،"))
        assertTrue(refinedOn.contains("1,000"))
        assertTrue(refinedOn.contains("https://example.com?a=1"))
        assertTrue(refinedOn.contains("img/faces/hero.png"))
        assertTrue(refinedOn.contains("\\c[18]"))
        assertTrue(refinedOn.contains("؛"))
        assertTrue(refinedOn.endsWith("؟"))

        val rawOff = "مرحباً, كيف حالك? تمام.."
        val refinedOff = LocalArabicRefiner.refine(rawOff, localizePunctuation = false)
        assertTrue(refinedOff.contains(","))
        assertTrue(refinedOff.contains("?"))
        assertTrue(refinedOff.endsWith("..."))

        val tag = "<Sprite Offset Y: -10>"
        assertEquals(tag, LocalArabicRefiner.refine(tag, localizePunctuation = true))
    }

    @Test
    fun postCorrectionRules_wordBoundariesLongestFirstNoChainingAndConflicts() {
        val rulesTxt = """
            # Sample correction rules
            قال = أجاب
            قال بسرعة = هتف مسرعاً
            أجاب = ردّ
        """.trimIndent()

        val parsed = PostCorrectionRules.parseTxt(rulesTxt)
        assertEquals(3, parsed.rules.size)
        assertTrue(parsed.conflicts.isNotEmpty())

        // Longest-first + single-pass (no chaining from أجاب -> ردّ) + Arabic boundary (مقالة untouched)
        val input = "قال بسرعة ثم قال في مقالة طويلة \\c[18]قال\\c[0] \\{قال\\} file_قال.png"
        val result = PostCorrectionRules.apply(input, parsed.rules)
        assertTrue(result.startsWith("هتف مسرعاً ثم أجاب في مقالة طويلة"))
        assertTrue(result.contains("\\{قال\\}"))
        assertTrue(result.contains("file_قال.png"))

        assertEquals(1, PostCorrectionRules.countAffectedEntries(listOf("قال", "مرحباً"), parsed.rules))
    }

    @Test
    fun builtInGlossary_has400PlusUniqueEntriesAndUserOverrideWorks() {
        val size = BuiltInRpgGlossary.entries.size
        assertTrue("Expected >= 400 unique RPG glossary entries, got $size", size >= 400)

        val user = listOf(GlossaryEntry(key = "Gold", originalName = "Gold", arabicName = "دينار"))
        val merged = BuiltInRpgGlossary.mergeWithUser(user, includeBuiltIn = true)
        assertEquals("دينار", BuiltInRpgGlossary.translateExactPhrase("Gold", merged))
    }

    @Test
    fun escapeCodeValidator_ignoreCaseOptionRespectsDefaults() {
        assertFalse(EscapeCodeValidator.validate("Hello \\N[1]", "مرحباً \\n[1]").isValid)
        assertTrue(EscapeCodeValidator.validate("Hello \\N[1]", "مرحباً \\n[1]", ignoreCase = true).isValid)
    }

    @Test
    fun localPipeline_tmFirst_glossarySecond_neverSavesWarnings_smartSplitAndRules() = runBlocking {
        val engine = LocalTranslatorEngine()
        var mlKitCalls = 0
        val savedToTm = mutableListOf<Pair<String, TmOrigin>>()
        var tmHits = 0
        var dictHits = 0
        var engHits = 0
        var warnHits = 0

        val rules = PostCorrectionRules.parseTxt("ضربة قوية = ضربة ساحقة").rules

        // 1) TM hit skips ML Kit completely
        val tmOutcome = engine.translateSingleLineForMlKit(
            original = "Welcome home!",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            tmLookup = { "أهلاً بك في المنزل!" },
            tmSave = { orig, _, origin -> savedToTm.add(orig to origin) },
            onStats = { t, d, e, w -> tmHits += t; dictHits += d; engHits += e; warnHits += w },
            translateFn = { mlKitCalls++; "UNUSED" }
        )
        assertTrue(tmOutcome is LocalTranslatorEngine.NeuralLineOutcome.Translated)
        assertEquals("أهلاً بك في المنزل!", (tmOutcome as LocalTranslatorEngine.NeuralLineOutcome.Translated).text)
        assertEquals(0, mlKitCalls)
        assertEquals(1, tmHits)

        // 2) Exact glossary hit skips ML Kit
        val dictOutcome = engine.translateSingleLineForMlKit(
            original = "New Game",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            tmSave = { orig, _, origin -> savedToTm.add(orig to origin) },
            onStats = { t, d, e, w -> tmHits += t; dictHits += d; engHits += e; warnHits += w },
            translateFn = { mlKitCalls++; "UNUSED" }
        )
        assertEquals("لعبة جديدة", (dictOutcome as LocalTranslatorEngine.NeuralLineOutcome.Translated).text)
        assertEquals(0, mlKitCalls)
        assertEquals(1, dictHits)

        // 3) Warning/mismatch MUST NOT be auto-written to TM
        val savedBefore = savedToTm.size
        val badOutcome = engine.translateSingleLineForMlKit(
            original = "Hello \\N[1]",
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            tmSave = { orig, _, origin -> savedToTm.add(orig to origin) },
            onStats = { t, d, e, w -> tmHits += t; dictHits += d; engHits += e; warnHits += w },
            translateFn = { "مرحباً \\C[99]" } // unexpected escape code triggers warning even after fallback
        )
        assertTrue(badOutcome is LocalTranslatorEngine.NeuralLineOutcome.MismatchFallback)
        assertEquals(savedBefore, savedToTm.size)
        assertEquals(1, warnHits)

        // 4) Clean long dialogue triggers smart split + refiner + post-correction rules + saves AUTO_MLKIT
        val longDialogue =
            "The brave knight crossed the quiet valley before sunrise and checked the northern gate. " +
                "The merchant prepared the lantern and warned everyone to stay alert near the old bridge."
        val okOutcome = engine.translateSingleLineForMlKit(
            original = longDialogue,
            targetLanguage = TargetLanguage.ARABIC,
            userGlossary = emptyList(),
            includeBuiltInExact = true,
            validateEscapeCodes = true,
            smartSplitEnabled = true,
            localizePunctuation = true,
            postRules = rules,
            tmSave = { orig, _, origin -> savedToTm.add(orig to origin) },
            onStats = { t, d, e, w -> tmHits += t; dictHits += d; engHits += e; warnHits += w },
            translateFn = { "تنفيذ ضربة قوية , جاهز؟" }
        )
        assertTrue(okOutcome is LocalTranslatorEngine.NeuralLineOutcome.Translated)
        val outText = (okOutcome as LocalTranslatorEngine.NeuralLineOutcome.Translated).text
        assertTrue(outText.contains("ضربة ساحقة"))
        assertTrue(outText.contains("،"))
        assertTrue(outText.contains("؟"))
        assertEquals(TmOrigin.AUTO_MLKIT, savedToTm.last().second)
        assertEquals(1, engHits)
    }

    @Test
    fun tsvEscapeRoundTrip_preservesTabsAndNewlines() {
        val sample = "Line 1\t\\c[1]Hero\\c[0]\nLine 2 \\ end"
        val escaped = LocalQualityRepository.escapeTsv(sample)
        assertFalse(escaped.contains('\t'))
        assertFalse(escaped.contains('\n'))
        assertEquals(sample, LocalQualityRepository.unescapeTsv(escaped))
    }

    @Test
    fun suspiciousLiteralHeuristic_flagsUntranslatedEnglish() {
        assertTrue(PostCorrectionRules.isSuspiciousLiteral("Welcome to the kingdom.", "Welcome to the kingdom."))
        assertFalse(PostCorrectionRules.isSuspiciousLiteral("Welcome to the kingdom.", "مرحباً بك في المملكة."))
    }

    @Test
    fun localPipeline_5000LinesStressCheck_completesCleanly() = runBlocking {
        val engine = LocalTranslatorEngine()
        var processed = 0
        for (i in 1..5000) {
            val line = if (i % 2 == 0) "New Game" else "Dialogue line number $i."
            val res = engine.translateSingleLineForMlKit(
                original = line,
                targetLanguage = TargetLanguage.ARABIC,
                userGlossary = emptyList(),
                includeBuiltInExact = true,
                validateEscapeCodes = true,
                smartSplitEnabled = true,
                localizePunctuation = true,
                translateFn = { "سطر حوار رقم $i." }
            )
            assertTrue(res is LocalTranslatorEngine.NeuralLineOutcome.Translated)
            processed++
        }
        assertEquals(5000, processed)
    }
}
