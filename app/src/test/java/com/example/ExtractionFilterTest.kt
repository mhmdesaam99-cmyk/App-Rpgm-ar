package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.ExtractionFilterConfig
import com.example.data.GlossaryEntry
import com.example.data.HideTagInlinePattern
import com.example.data.SecureApiKeyStore
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExtractionFilterTest {

    @Test
    fun maskWithFilter_hidesOnlySelectedTagCategoriesAndRestoresVerbatim() {
        val input = """\c[18]\n<Guard>\n[1] Wait..\! Next %1"""
        val onlyColorsAndVars = ExtractionFilterConfig(
            hideTags = true,
            inlinePattern = HideTagInlinePattern.SAFE_QX,
            hideNamesAndVars = true,
            hideColorsAndStyles = true,
            hideSpeakerTags = false,
            hideFlowAndWait = false,
            hidePluginAndPlaceholders = false,
            hideNewlineEscapes = false
        )

        val masked = EscapeCodeMasker.maskWithFilter(input, onlyColorsAndVars)
        assertFalse(masked.text.contains("""\c[18]"""))
        assertFalse(masked.text.contains("""\n[1]"""))
        assertTrue(masked.text.contains("""\n<Guard>"""))
        assertTrue(masked.text.contains("""\!"""))
        assertTrue(masked.text.contains("%1"))
        assertTrue(masked.text.contains("QX0XQ"))
        assertTrue(masked.text.contains("QX1XQ"))

        val unmasked = EscapeCodeMasker.unmaskWithFilter(
            translated = masked.text.replace("Wait", "انتظر"),
            tokens = masked.tokens,
            pattern = onlyColorsAndVars.inlinePattern
        )
        assertTrue(unmasked.isClean)
        assertEquals("""\c[18]\n<Guard>\n[1] انتظر..\! Next %1""", unmasked.text)
        assertTrue(EscapeCodeValidator.validate(input, unmasked.text).isValid)
    }

    @Test
    fun maskWithFilterAndGlossary_supportsCompactAtPatternWithoutTokenCollisions() {
        val filter = ExtractionFilterConfig(
            hideTags = true,
            inlinePattern = HideTagInlinePattern.COMPACT_AT
        )
        val glossary = listOf(
            GlossaryEntry("Sword", "Sword", "السيف")
        )
        val input = """\c[18]\n[1] took the Sword."""
        val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, filter, glossary)

        assertTrue(masked.text.contains("@@0@@"))
        assertTrue(masked.text.contains("@@1@@"))
        assertTrue(masked.text.contains("@@2@@"))
        assertFalse(masked.text.contains("Sword"))

        val simulated = masked.text.replace("took the", "أخذ")
        val restored = EscapeCodeMasker.unmaskWithFilter(simulated, masked.tokens, filter.inlinePattern)
        assertTrue(restored.isClean)
        assertEquals("""\c[18]\n[1] أخذ السيف.""", restored.text)
        assertTrue(EscapeCodeValidator.validate(input, restored.text).isValid)
    }

    @Test
    fun maskWithFilter_disabledHideTagsPassesTextUnchanged() {
        val filter = ExtractionFilterConfig(hideTags = false)
        val input = """\c[18]Hello \n[1]"""
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)
        assertEquals(input, masked.text)
        assertTrue(masked.tokens.isEmpty())
    }

    @Test
    fun isPureTagOnly_skipsCodeOnlyLinesAndKeepsDialogue() {
        val filter = ExtractionFilterConfig()
        assertTrue(filter.isPureTagOnly("""\c[18]\n[1]\!"""))
        assertTrue(filter.isPureTagOnly("   \n  "))
        assertTrue(filter.isPureTagOnly("%1 / %2"))
        assertFalse(filter.isPureTagOnly("""\c[18]Hello"""))
        assertFalse(filter.isPureTagOnly("""\n[1] مرحباً"""))
    }

    @Test
    fun formatTextSafely_cleansSpacesAndEllipsisWithoutDamagingNewlines() {
        val filter = ExtractionFilterConfig(fixLineFormatting = true)
        val formatted = filter.formatTextSafely("Wait..   now !\nNext  line..")
        assertEquals("Wait... now!\nNext line...", formatted)
    }

    @Test
    fun secureApiKeyStore_persistsAndRestoresExtractionFilterConfig() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SecureApiKeyStore(context)
        val custom = ExtractionFilterConfig(
            hideTags = true,
            inlinePattern = HideTagInlinePattern.COMPACT_AT,
            hideDuplicates = false,
            includeScripts = true,
            skipPureTagLines = false,
            fixLineFormatting = false,
            hideNamesAndVars = true,
            hideColorsAndStyles = false,
            hideFlowAndWait = true,
            hideSpeakerTags = false,
            hidePluginAndPlaceholders = true,
            hideNewlineEscapes = false
        )
        store.saveExtractionFilter(custom)
        assertEquals(custom, store.getExtractionFilter())
    }
}
