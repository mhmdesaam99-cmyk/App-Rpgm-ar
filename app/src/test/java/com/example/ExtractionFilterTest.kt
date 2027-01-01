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
        assertEquals("""\c[18]""", masked.fixedPrefix)
        assertFalse(masked.text.contains("""\c[18]"""))
        assertFalse(masked.text.contains("""\n[1]"""))
        assertTrue(masked.text.contains("""\n<Guard>"""))
        assertTrue(masked.text.contains("""\!"""))
        assertTrue(masked.text.contains("%1"))
        assertTrue(masked.text.contains("QX0XQ"))

        val unmasked = EscapeCodeMasker.unmaskWithFilter(
            translated = masked.text.replace("Wait", "انتظر"),
            masked = masked,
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

        assertEquals("""\c[18]\n[1] """, masked.fixedPrefix)
        assertTrue(masked.text.contains("@@0@@"))
        assertFalse(masked.text.contains("Sword"))

        val simulated = masked.text.replace("took the", "أخذ")
        val restored = EscapeCodeMasker.unmaskWithFilter(simulated, masked, filter.inlinePattern)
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

    @Test
    fun defaultConfig_preservesRealNewlinesInDialogueBlocks() {
        val defaults = ExtractionFilterConfig()
        assertFalse(defaults.hideNewlineEscapes)
        val input = "First line.\nSecond line."
        val masked = EscapeCodeMasker.maskWithFilter(input, defaults)
        assertEquals(input, masked.text)
        assertTrue(masked.tokens.isEmpty())
    }

    @Test
    fun uncheckingNamesAndVars_doesNotGetSwallowedByPlugins() {
        val input = """\n[1] \v[2] \p[3] \BST[1,foo] <color=red>Hi</color> %1"""
        val filter = ExtractionFilterConfig(
            hideNamesAndVars = false,
            hideColorsAndStyles = false,
            hideSpeakerTags = false,
            hideFlowAndWait = false,
            hideNewlineEscapes = false,
            hidePluginAndPlaceholders = true
        )
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)
        assertTrue(masked.text.contains("""\n[1]"""))
        assertTrue(masked.text.contains("""\v[2]"""))
        assertTrue(masked.text.contains("""\p[3]"""))
        assertFalse(masked.text.contains("""\BST[1,foo]"""))
        assertFalse(masked.text.contains("<color=red>"))
        assertFalse(masked.text.contains("</color>"))
        assertFalse(masked.text.contains("%1"))
        val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text, masked, filter.inlinePattern)
        assertTrue(unmasked.isClean)
        assertEquals(input, unmasked.text)
    }

    @Test
    fun uncheckingColorsAndStyles_doesNotGetSwallowedByPlugins_butNewpluginDoes() {
        val input = """\c[18] \i[5] \ii[2] \IA[1] \is[1] \m[3] \newplugin[1]"""
        val filter = ExtractionFilterConfig(
            hideNamesAndVars = false,
            hideColorsAndStyles = false,
            hideSpeakerTags = false,
            hideFlowAndWait = false,
            hideNewlineEscapes = false,
            hidePluginAndPlaceholders = true
        )
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)
        assertTrue(masked.text.contains("""\c[18]"""))
        assertTrue(masked.text.contains("""\i[5]"""))
        assertTrue(masked.text.contains("""\ii[2]"""))
        assertTrue(masked.text.contains("""\IA[1]"""))
        assertTrue(masked.text.contains("""\is[1]"""))
        assertTrue(masked.text.contains("""\m[3]"""))
        assertFalse(masked.text.contains("""\newplugin[1]"""))
        val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text, masked, filter.inlinePattern)
        assertTrue(unmasked.isClean)
        assertEquals(input, unmasked.text)
    }

    @Test
    fun uncheckingSpeakerTags_doesNotGetSwallowedByPlugins() {
        val input = """\n<Guard> \nd<Soldier> \nt<King> <color=gold>Hey</color>"""
        val filter = ExtractionFilterConfig(
            hideNamesAndVars = false,
            hideColorsAndStyles = false,
            hideSpeakerTags = false,
            hideFlowAndWait = false,
            hideNewlineEscapes = false,
            hidePluginAndPlaceholders = true
        )
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)
        assertTrue(masked.text.contains("""\n<Guard>"""))
        assertTrue(masked.text.contains("""\nd<Soldier>"""))
        assertTrue(masked.text.contains("""\nt<King>"""))
        assertFalse(masked.text.contains("<color=gold>"))
        assertFalse(masked.text.contains("</color>"))
        val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text, masked, filter.inlinePattern)
        assertTrue(unmasked.isClean)
        assertEquals(input, unmasked.text)
    }

    @Test
    fun filterGlossaryForBatch_matchesActorEscapeKeysFromOriginalEntriesWhenLargeGlossary() {
        val glossary = buildList {
            add(GlossaryEntry("""\n[1]""", "Hero", "البطل"))
            repeat(150) { i ->
                add(GlossaryEntry("term_$i", "term_$i", "مصطلح_$i"))
            }
        }
        val originalBatch = listOf(
            com.example.data.ExtractedEntry(id = 1, text = """\n[1] said hello!""", path = emptyList())
        )
        val filtered = com.example.engine.TranslationPromptHelper.filterGlossaryForBatch(glossary, originalBatch)
        assertEquals(1, filtered.size)
        assertEquals("""\n[1]""", filtered.first().key)
    }

    @Test
    fun pureTagOnly_skipsHtmlPluginOnlyLinesEvenWhenHideTagsDisabled() {
        val filter = ExtractionFilterConfig(hideTags = false)
        assertTrue(filter.isPureTagOnly("<color=red></color>"))
        assertTrue(filter.isPureTagOnly("""\c[18]\n[1]"""))
        assertFalse(filter.isPureTagOnly("<color=red>Hello</color>"))
    }

    @Test
    fun realGameLine_leadingSpeakerAndColorHeldOutsideTranslatorAndRestoredVerbatim() {
        val input = """\n<\n[9]>I'm still here you know?"""
        val filter = ExtractionFilterConfig()
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)

        assertEquals("""\n<\n[9]>""", masked.fixedPrefix)
        assertEquals("I'm still here you know?", masked.text)
        assertTrue(masked.tokens.isEmpty())

        val unmasked = EscapeCodeMasker.unmaskWithFilter("ما زلت هنا كما تعلم؟", masked, filter.inlinePattern)
        assertTrue(unmasked.isClean)
        assertEquals("""\n<\n[9]>ما زلت هنا كما تعلم؟""", unmasked.text)
        assertTrue(EscapeCodeValidator.validate(input, unmasked.text).isValid)
    }

    @Test
    fun realGameLine_inlineTokenAdjacentToApostropheIsPaddedThenRestoredWithoutExtraSpace() {
        val input = """\n<\n[1]>That's it... I just give the horse some of \n[17]'s \ii[4]."""
        val filter = ExtractionFilterConfig(inlinePattern = HideTagInlinePattern.SAFE_QX)
        val masked = EscapeCodeMasker.maskWithFilter(input, filter)

        assertEquals("""\n<\n[1]>""", masked.fixedPrefix)
        assertTrue(masked.text.contains("QX0XQ 's QX1XQ."))
        assertFalse(masked.text.contains("QX0XQ's"))

        val unmasked = EscapeCodeMasker.unmaskWithFilter(
            masked.text.replace("That's it...", "هذا هو..."),
            masked,
            filter.inlinePattern
        )
        assertTrue(unmasked.isClean)
        assertEquals("""\n<\n[1]>هذا هو... I just give the horse some of \n[17]'s \ii[4].""", unmasked.text)
        assertTrue(EscapeCodeValidator.validate(input, unmasked.text).isValid)
    }

    @Test
    fun reviewDisplay_hidesTagsWhenEnabledAndIsolatesLtrWhenShown() {
        val text = """\n<\n[1]>\c[1]ماذا... لقد فقدت المفتاح...\|"""
        val filter = ExtractionFilterConfig()

        val hidden = EscapeCodeMasker.formatForReviewDisplay(text, hideTags = true, filter = filter)
        assertEquals("ماذا... لقد فقدت المفتاح...", hidden)

        val shown = EscapeCodeMasker.formatForReviewDisplay(text, hideTags = false, filter = filter)
        assertTrue(shown.contains("\u2066\\n<\\n[1]>\u2069"))
        assertTrue(shown.contains("\u2066\\c[1]\u2069"))
        assertTrue(shown.contains("\u2066\\|\u2069"))
    }
}
