package com.example

import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.TargetLanguage
import com.example.engine.BuiltInRpgGlossary
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.LocalArabicRefiner
import com.example.engine.LocalArabicRefiner.QualityWarningType
import com.example.engine.OpenAiTranslatorEngine
import com.example.engine.RpgmStructuralAuditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ArabicQualityAndAuditTest {

    @Test
    fun inspectQuality_detectsUnbalancedBracketsOnlyWhenSourceWasBalanced() {
        val unbalanced = LocalArabicRefiner.inspectQuality(
            source = "Defeat (3) slimes [easy].",
            translated = "اهزم (3 وحوش [سهل]."
        )
        assertTrue(unbalanced.any { it.type == QualityWarningType.UNBALANCED_BRACKETS && "()" in it.message })

        val cleanWithControlCodes = LocalArabicRefiner.inspectQuality(
            source = "\\n[1] gained (3) potions!",
            translated = "\\n[1] حصل على (3) جرعات!"
        )
        assertTrue(cleanWithControlCodes.none { it.type == QualityWarningType.UNBALANCED_BRACKETS })

        val sourceAlreadyBroken = LocalArabicRefiner.inspectQuality(
            source = "Wait (what",
            translated = "انتظر (ماذا"
        )
        assertTrue(sourceAlreadyBroken.none { it.type == QualityWarningType.UNBALANCED_BRACKETS })
    }

    @Test
    fun inspectQuality_detectsPunctuationInsideClosingParen() {
        val warnings = LocalArabicRefiner.inspectQuality(
            source = "Collect stones (5 / 5).",
            translated = "اجمع الحجارة (5 / 5.)"
        )
        assertTrue(warnings.any { it.type == QualityWarningType.PUNCTUATION_INSIDE_PAREN })

        val clean = LocalArabicRefiner.inspectQuality(
            source = "Collect stones (5 / 5).",
            translated = "اجمع الحجارة (5 / 5)."
        )
        assertTrue(clean.none { it.type == QualityWarningType.PUNCTUATION_INSIDE_PAREN })
    }

    @Test
    fun inspectQuality_detectsMisspelledAlifMaqsuraAndBrokenGlyphsWithoutFlaggingQuestionMark() {
        val misspelled = LocalArabicRefiner.inspectQuality(
            source = "Go to the town until morning.",
            translated = "اذهب الي المدينة حتي الصباح؟"
        )
        assertTrue(misspelled.any { it.type == QualityWarningType.ALIF_MAQSURA_OR_GLYPH && "الي" in it.message && "حتي" in it.message })

        val brokenGlyph = LocalArabicRefiner.inspectQuality(
            source = "Go to the town.",
            translated = "اذهب إل\u25A2 المدينة \uFFFD"
        )
        assertTrue(brokenGlyph.any { it.type == QualityWarningType.ALIF_MAQSURA_OR_GLYPH })

        val validArabicQuestion = LocalArabicRefiner.inspectQuality(
            source = "Where are you going?",
            translated = "إلى أين أنت ذاهب؟"
        )
        assertTrue(validArabicQuestion.isEmpty())
    }

    @Test
    fun inspectQuality_checksNumbersAndCountersIgnoringControlCodesAndAcceptingArabicDigits() {
        val missing = LocalArabicRefiner.inspectQuality(
            source = "\\c[18]Progress 5/5, Bonus +1, Time 30\\c",
            translated = "\\c[18]التقدم 5/4، مكافأة إضافية\\c"
        )
        val numWarning = missing.firstOrNull { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH }
        assertTrue(numWarning != null)
        assertTrue("5/5" in numWarning!!.message)
        assertTrue("+1" in numWarning.message)
        assertTrue("30" in numWarning.message)

        val arabicDigitsMatch = LocalArabicRefiner.inspectQuality(
            source = "Progress 5/5, Bonus +1, Time 30",
            translated = "التقدم ٥/٥، مكافأة +١، الوقت ٣٠"
        )
        assertTrue(arabicDigitsMatch.none { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH })

        val midnightRule = LocalArabicRefiner.inspectQuality(
            source = "Meet me at 24:00.",
            translated = "قابلني عند منتصف الليل."
        )
        assertTrue(midnightRule.none { it.type == QualityWarningType.NUMBER_COUNTER_MISMATCH })
    }

    @Test
    fun builtInGlossary_disambiguatesSystemTermsWithoutHijackingDialogue() {
        val merged = BuiltInRpgGlossary.entries
        assertEquals("حفظ", BuiltInRpgGlossary.translateExactPhrase("Save", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("تحميل", BuiltInRpgGlossary.translateExactPhrase("Load", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("استئناف", BuiltInRpgGlossary.translateExactPhrase("Continue", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("استئناف", BuiltInRpgGlossary.translateExactPhrase("Resume", merged, fileName = "System.json", contextTag = "ui.button"))
        assertEquals("رجوع", BuiltInRpgGlossary.translateExactPhrase("Back", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("إغلاق", BuiltInRpgGlossary.translateExactPhrase("Close", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("تجهيز", BuiltInRpgGlossary.translateExactPhrase("Equip", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("عنصر", BuiltInRpgGlossary.translateExactPhrase("Item", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("مهارة", BuiltInRpgGlossary.translateExactPhrase("Skill", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("هروب", BuiltInRpgGlossary.translateExactPhrase("Escape", merged, fileName = "System.json", contextTag = "system.terms.commands"))
        assertEquals("دفاع", BuiltInRpgGlossary.translateExactPhrase("Guard", merged, fileName = "System.json", contextTag = "system.terms.commands"))

        // Dialogue context must NOT force menu meaning on ambiguous words
        assertNull(BuiltInRpgGlossary.translateExactPhrase("Save", merged, fileName = "Map001.json", contextTag = "dialogue.401"))
        assertNull(BuiltInRpgGlossary.translateExactPhrase("Continue", merged, fileName = "Map001.json", contextTag = "dialogue.401"))
        assertEquals("أنقذني!", BuiltInRpgGlossary.translateExactPhrase("Save me!", merged, fileName = "Map001.json", contextTag = "dialogue.401"))

        // Explicit user override still wins even in dialogue
        val userOverride = listOf(GlossaryEntry("Save", "Save", "احفظ", GlossaryGender.UNKNOWN, false))
        assertEquals("احفظ", BuiltInRpgGlossary.translateExactPhrase("Save", userOverride, fileName = "Map001.json", contextTag = "dialogue.401"))
    }

    @Test
    fun aiPrompts_includeContextualDisambiguationGuidance() {
        val items = listOf(ExtractedEntry(1, "Save", emptyList(), contextTag = "system.terms.commands"))
        val geminiPayload = GeminiTranslatorEngine().buildRequestPayload(
            targetLanguage = TargetLanguage.ARABIC,
            items = items,
            sourceFileName = "System.json"
        ).replace("\\/", "/")
        assertTrue(geminiPayload.contains("Save = حفظ"))
        assertTrue(geminiPayload.contains("Continue/Resume = استئناف"))

        val openAiPayload = OpenAiTranslatorEngine().buildChatPayload(
            modelId = "gpt-4o-mini",
            targetLanguage = TargetLanguage.ARABIC,
            items = items,
            sourceFileName = "System.json"
        ).replace("\\/", "/")
        assertTrue(openAiPayload.contains("Save = حفظ"))
        assertTrue(openAiPayload.contains("Save me!"))
    }

    @Test
    fun structuralAuditor_validatesJsonParseabilityLengthsAndProtectedFields() {
        val origActors = """[null,{"id":1,"name":"Hero","note":"<tag:1>","characterName":"Actor1","faceName":"Actor1","battlerName":"Actor1_1"}]"""
        val validActors = """[null,{"id":1,"name":"البطل","note":"<tag:1>","characterName":"Actor1","faceName":"Actor1","battlerName":"Actor1_1"}]"""
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, validActors) is RpgmStructuralAuditor.AuditResult.Valid)

        // Broken JSON
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, "[broken") is RpgmStructuralAuditor.AuditResult.Invalid)

        // Root array length mismatch
        val shortActors = """[null]"""
        assertTrue(RpgmStructuralAuditor.auditJson("Actors.json", origActors, shortActors) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Protected field modified (note / characterName / faceName / battlerName / id)
        for (badActors in listOf(
            origActors.replace("\"id\":1", "\"id\":2"),
            origActors.replace("<tag:1>", "<tag:2>"),
            origActors.replace("\"characterName\":\"Actor1\"", "\"characterName\":\"Hero\""),
            origActors.replace("\"faceName\":\"Actor1\"", "\"faceName\":\"Changed\""),
            origActors.replace("\"battlerName\":\"Actor1_1\"", "\"battlerName\":\"Changed\"")
        )) {
            val res = RpgmStructuralAuditor.auditJson("Actors.json", origActors, badActors)
            assertTrue("Expected invalid for $badActors", res is RpgmStructuralAuditor.AuditResult.Invalid)
        }

        // Map events length & command code/indent protection
        val origMap = """{"displayName":"Town","events":[null,{"id":1,"pages":[{"list":[{"code":401,"indent":0,"parameters":["Hello"]}]}]}]}"""
        val validMap = """{"displayName":"المدينة","events":[null,{"id":1,"pages":[{"list":[{"code":401,"indent":0,"parameters":["مرحباً"]}]}]}]}"""
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, validMap) is RpgmStructuralAuditor.AuditResult.Valid)

        val badEventsLen = """{"displayName":"المدينة","events":[null]}"""
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badEventsLen) is RpgmStructuralAuditor.AuditResult.Invalid)

        val badCode = validMap.replace("\"code\":401", "\"code\":101")
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badCode) is RpgmStructuralAuditor.AuditResult.Invalid)

        val badIndent = validMap.replace("\"indent\":0", "\"indent\":1")
        assertTrue(RpgmStructuralAuditor.auditJson("Map001.json", origMap, badIndent) is RpgmStructuralAuditor.AuditResult.Invalid)

        // Non-JSON file is ignored
        assertFalse(RpgmStructuralAuditor.auditJson("dialogues.txt", "hello", "مرحباً") is RpgmStructuralAuditor.AuditResult.Invalid)
    }
}
