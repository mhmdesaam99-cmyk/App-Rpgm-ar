package com.example

import com.example.data.ArabicDialect
import com.example.data.ExtractionFilterConfig
import com.example.data.HideTagInlinePattern
import com.example.data.ParseResult
import com.example.data.TargetLanguage
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import com.example.engine.InternalTranslationFilter
import com.example.engine.PlainTextParser
import com.example.engine.RpgmJsonParser
import com.example.engine.SpeakerGender
import com.example.engine.SpeakerGenderDetector
import com.example.engine.TranslationPromptHelper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RpgmMvSpecPipelineTest {

    @Test
    fun normalizeFaceName_stripsLeadingAndTrailingDigits() {
        assertEquals("jack", SpeakerGenderDetector.normalizeFaceName("4Jack1"))
        assertEquals("jack", SpeakerGenderDetector.normalizeFaceName("2Jack1"))
        assertEquals("athia", SpeakerGenderDetector.normalizeFaceName("3Athia81"))
        assertEquals("bianca", SpeakerGenderDetector.normalizeFaceName("3Bianca27"))
        assertEquals("tia", SpeakerGenderDetector.normalizeFaceName("Tia16"))
    }

    @Test
    fun genderDetector_usesActorsJsonPlusSpecFallbackAnd3TurnListenerWindow() {
        val actorsJson = JSONArray()
            .put(JSONObject.NULL)
            .put(JSONObject().put("id", 1).put("name", "Jack").put("faceName", "Jack1").put("profile", "He is the hero."))
            .put(JSONObject().put("id", 99).put("name", "Luna").put("faceName", "Luna2").put("profile", "She is a skilled mage."))
            .put(JSONObject().put("id", 100).put("name", "MiraClone").put("faceName", "Mira4").put("profile", ""))
            .toString()

        val registry = SpeakerGenderDetector.GenderRegistry.fromActorsJson(actorsJson)
        assertEquals(SpeakerGender.MALE, registry.lookupActorId(1))
        assertEquals(SpeakerGender.FEMALE, registry.lookupActorId(99))
        // Shared face alias inherits from spec dictionary fallback ("mira" -> FEMALE)
        assertEquals(SpeakerGender.FEMALE, registry.lookupActorId(100))
        assertEquals(SpeakerGender.FEMALE, registry.lookupFace("3Athia81"))

        val tracker = SpeakerGenderDetector.EventGenderTracker(registry)
        val turn1 = tracker.resolveDialogueTurn("\\n<\\n[99]>Hello!", "Hello!", "Luna2")
        assertEquals(SpeakerGender.FEMALE, turn1.speakerGender)
        assertEquals(SpeakerGender.UNKNOWN, turn1.listenerGender)

        val turn2 = tracker.resolveDialogueTurn("\\n<\\n[1]>Hi Luna!", "Hi Luna!", "4Jack1")
        assertEquals(SpeakerGender.MALE, turn2.speakerGender)
        assertEquals(SpeakerGender.FEMALE, turn2.listenerGender)

        // Choice defaults to male player voice while keeping distinct listener
        val choice = tracker.resolveChoiceGender()
        assertEquals(SpeakerGender.MALE, choice.speakerGender)
        assertEquals(SpeakerGender.FEMALE, choice.listenerGender)
    }

    @Test
    fun nestedControlCodes_maskAngleBeforeBracketAndLockIdSpeakerTagsCompletely() {
        val filterAi = ExtractionFilterConfig(hideTags = true, inlinePattern = HideTagInlinePattern.BRACKET_C)
        val sampleIdBox = "\\n<\\n[1]>Hello \\c[2]\\ii[5]\\iw[8]\\ia[1]\\is[5]\\m[1]\\BST[1,face]\\c %b"
        val maskedId = EscapeCodeMasker.maskWithFilter(sampleIdBox, filterAi)
        // Entire \n<\n[1]> ID-based speaker tag is locked in fixedPrefix — nothing inside translates
        assertTrue(maskedId.fixedPrefix.startsWith("\\n<\\n[1]>"))
        assertFalse(maskedId.text.contains("\\n[1]"))
        assertTrue(maskedId.text.contains("[[C0]]"))

        val simulatedAi = maskedId.text.replace("Hello", "مرحباً")
        val restored = EscapeCodeMasker.unmaskWithFilter(simulatedAi, maskedId, HideTagInlinePattern.BRACKET_C)
        assertTrue(restored.isClean)
        assertTrue(restored.text.startsWith("\\n<\\n[1]>مرحباً"))
        assertTrue(EscapeCodeMasker.verifyAllTokensRestored(sampleIdBox, restored.text))

        // \nd<\n[16]> and \nt<\n[16]> must also lock completely
        val maskedNd = EscapeCodeMasker.maskWithFilter("\\nd<\\n[16]>Wait!", filterAi)
        assertEquals("\\nd<\\n[16]>", maskedNd.fixedPrefix)
        assertEquals("Wait!", maskedNd.text)
        val maskedNt = EscapeCodeMasker.maskWithFilter("\\nt<\\n[16]>Look!", filterAi)
        assertEquals("\\nt<\\n[16]>", maskedNt.fixedPrefix)
        assertEquals("Look!", maskedNt.text)

        // Plain-word speaker tag \n<Guard> keeps wrapper protected and translates inner word only
        val maskedPlain = EscapeCodeMasker.maskWithFilter("\\n<Guard>Stop right there!", filterAi)
        assertEquals("", maskedPlain.fixedPrefix)
        assertTrue(maskedPlain.text.contains("Guard"))
        assertTrue(maskedPlain.tokens.contains("\\n<"))
        assertTrue(maskedPlain.tokens.contains(">"))
    }

    @Test
    fun dualPlaceholderTokens_bracketCForAiAndQxForFree() {
        val sample = "Take \\ii[5] and \\c[2]go\\c!"
        val aiMasked = EscapeCodeMasker.maskWithFilter(
            sample,
            ExtractionFilterConfig(hideTags = true, inlinePattern = HideTagInlinePattern.BRACKET_C)
        )
        assertTrue(aiMasked.text.contains("[[C0]]"))
        val aiRestored = EscapeCodeMasker.unmaskWithFilter(aiMasked.text, aiMasked, HideTagInlinePattern.BRACKET_C)
        assertTrue(aiRestored.isClean)
        assertEquals(sample, aiRestored.text)

        val freeMasked = EscapeCodeMasker.maskWithFilter(
            sample,
            ExtractionFilterConfig(hideTags = true, inlinePattern = HideTagInlinePattern.SAFE_QX)
        )
        assertTrue(freeMasked.text.contains("QX0XQ"))
        val freeRestored = EscapeCodeMasker.unmaskWithFilter(freeMasked.text, freeMasked, HideTagInlinePattern.SAFE_QX)
        assertTrue(freeRestored.isClean)
        assertEquals(sample, freeRestored.text)

        // Leftover [[C0]] fails EscapeCodeValidator
        val broken = EscapeCodeValidator.validate("\\c[2]Hi\\c", "مرحباً [[C0]]")
        assertFalse(broken.isValid)
        assertTrue(broken.corruptedTokens.isNotEmpty())
    }

    @Test
    fun grouped401_mergesAndSmartResplitsIntoExactSlotCount() {
        val mapJson = JSONObject()
            .put("displayName", "")
            .put(
                "events",
                JSONArray().put(JSONObject.NULL).put(
                    JSONObject().put(
                        "pages",
                        JSONArray().put(
                            JSONObject().put(
                                "list",
                                JSONArray()
                                    .put(JSONObject().put("code", 101).put("indent", 0).put("parameters", JSONArray().put("4Jack1").put(0).put(0).put(2)))
                                    .put(JSONObject().put("code", 401).put("indent", 0).put("parameters", JSONArray().put("\\n<\\n[1]>First line of")))
                                    .put(JSONObject().put("code", 401).put("indent", 0).put("parameters", JSONArray().put("a very long sentence")))
                                    .put(JSONObject().put("code", 401).put("indent", 0).put("parameters", JSONArray().put("ending right here.")))
                            )
                        )
                    )
                )
            )
            .toString()

        val parsed = RpgmJsonParser.parseEntries("Map001.json", mapJson) as ParseResult.Success
        assertEquals(1, parsed.entries.size)
        val entry = parsed.entries.first()
        assertEquals("male", entry.speakerGender)

        // Translator returns a single merged Arabic paragraph (1 line for 3 original 401 slots)
        val mergedArabic = "\\n<\\n[1]>السطر الأول من جملة طويلة جداً، تنتهي هنا بالضبط الآن."
        val injected = RpgmJsonParser.injectTranslations(mapJson, parsed.entries, mapOf(entry.id to mergedArabic))
        val outList = JSONObject(injected)
            .getJSONArray("events").getJSONObject(1)
            .getJSONArray("pages").getJSONObject(0)
            .getJSONArray("list")

        assertEquals(4, outList.length())
        val s1 = outList.getJSONObject(1).getJSONArray("parameters").getString(0)
        val s2 = outList.getJSONObject(2).getJSONArray("parameters").getString(0)
        val s3 = outList.getJSONObject(3).getJSONArray("parameters").getString(0)
        assertTrue("Speaker tag must stay on first slot", s1.startsWith("\\n<\\n[1]>"))
        assertTrue("All 3 slots must be populated without leaving blank lines", s1.isNotBlank() && s2.isNotBlank() && s3.isNotBlank())
    }

    @Test
    fun nineEngineJsonFiles_areAllSkipped() {
        val skipped = listOf(
            "Animations.json", "BattleHUD.json", "DataEX.json",
            "Doodads.json", "MapHUD.json", "Notes.json",
            "Tilesets.json", "Windows.json", "package.json"
        )
        for (name in skipped) {
            assertTrue("Expected $name to be skipped", RpgmJsonParser.shouldSkipFile(name))
            assertEquals(ParseResult.NoText, RpgmJsonParser.parseEntries(name, "{}"))
        }
    }

    @Test
    fun pluginCommands_forbiddenPrefixesIgnored_andPopUpIconExtractsWordOnly() {
        val mapJson = JSONObject()
            .put(
                "events",
                JSONArray().put(JSONObject.NULL).put(
                    JSONObject().put(
                        "pages",
                        JSONArray().put(
                            JSONObject().put(
                                "list",
                                JSONArray()
                                    .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("CallEvent 12")))
                                    .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("Quest Add 25")))
                                    .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("AUTOSAVE")))
                                    .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("Notify:: You found a key!")))
                                    .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon -1 189 Reading+1 0 1")))
                                    .put(JSONObject().put("code", 108).put("indent", 0).put("parameters", JSONArray().put("MOUSE NAME Sibling")))
                            )
                        )
                    )
                )
            )
            .toString()

        val parsed = RpgmJsonParser.parseEntries("Map002.json", mapJson) as ParseResult.Success
        val texts = parsed.entries.map { it.text }
        assertEquals(listOf("You found a key!", "Reading"), texts)

        val injected = RpgmJsonParser.injectTranslations(
            mapJson,
            parsed.entries,
            mapOf(
                parsed.entries[0].id to "وجدت مفتاحاً!",
                parsed.entries[1].id to "قراءة"
            )
        )
        val outList = JSONObject(injected)
            .getJSONArray("events").getJSONObject(1)
            .getJSONArray("pages").getJSONObject(0)
            .getJSONArray("list")

        assertEquals("Notify:: وجدت مفتاحاً!", outList.getJSONObject(3).getJSONArray("parameters").getString(0))
        assertEquals("PopUp Icon -1 189 قراءة+1 0 1", outList.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals("MOUSE NAME Sibling", outList.getJSONObject(5).getJSONArray("parameters").getString(0))

        assertTrue(InternalTranslationFilter.isForbiddenPluginPrefix("SwapPartyMembers 1 2"))
        assertTrue(InternalTranslationFilter.isForbiddenPluginPrefix("KultistenProduktion 5"))
        assertTrue(InternalTranslationFilter.isForbiddenPluginPrefix("Quest Set 10 2"))
        assertFalse(InternalTranslationFilter.isForbiddenPluginPrefix("Notify:: Hello"))
        assertFalse(InternalTranslationFilter.isForbiddenPluginPrefix("PopUp Icon -1 189 Reading+1 0 1"))
    }

    @Test
    fun noteHelpDescription_extractsOnlyInnerTextLeavingOtherNotetagsUntouched() {
        val itemsJson = JSONArray()
            .put(JSONObject.NULL)
            .put(
                JSONObject()
                    .put("id", 1)
                    .put("name", "Elixir")
                    .put("description", "Heals HP")
                    .put(
                        "note",
                        "<Synthesis Ingredients>\nitem 2: 1\n</Synthesis Ingredients>\n<Help Description>\nRestores full vitality.\n</Help Description>\n<Cannot Sell>"
                    )
            )
            .toString()

        val parsed = RpgmJsonParser.parseEntries("Items.json", itemsJson) as ParseResult.Success
        val helpEntry = parsed.entries.firstOrNull { it.contextTag == "items.helpDescription" }
        assertNotNull(helpEntry)
        assertEquals("Restores full vitality.", helpEntry!!.text)

        val injected = RpgmJsonParser.injectTranslations(
            itemsJson,
            parsed.entries,
            mapOf(helpEntry.id to "يعيد الحيوية كاملة.")
        )
        val noteOut = JSONArray(injected).getJSONObject(1).getString("note")
        assertTrue(noteOut.contains("<Synthesis Ingredients>\nitem 2: 1\n</Synthesis Ingredients>"))
        assertTrue(noteOut.contains("<Help Description>\nيعيد الحيوية كاملة.\n</Help Description>"))
        assertTrue(noteOut.contains("<Cannot Sell>"))
    }

    @Test
    fun choice402_syncsStrictlyByIndexEvenWithDuplicateLabels() {
        val mapJson = JSONObject()
            .put(
                "events",
                JSONArray().put(JSONObject.NULL).put(
                    JSONObject().put(
                        "pages",
                        JSONArray().put(
                            JSONObject().put(
                                "list",
                                JSONArray()
                                    .put(
                                        JSONObject().put("code", 102).put("indent", 0).put(
                                            "parameters",
                                            JSONArray().put(JSONArray().put("Continue").put("Continue").put("Back")).put(2)
                                        )
                                    )
                                    .put(JSONObject().put("code", 402).put("indent", 0).put("parameters", JSONArray().put(0).put("Continue")))
                                    .put(JSONObject().put("code", 402).put("indent", 0).put("parameters", JSONArray().put(1).put("DifferentOldLabel")))
                                    .put(JSONObject().put("code", 402).put("indent", 0).put("parameters", JSONArray().put(2).put("Back")))
                                    .put(JSONObject().put("code", 404).put("indent", 0).put("parameters", JSONArray()))
                            )
                        )
                    )
                )
            )
            .toString()

        val parsed = RpgmJsonParser.parseEntries("Map003.json", mapJson) as ParseResult.Success
        assertEquals(3, parsed.entries.size)
        val injected = RpgmJsonParser.injectTranslations(
            mapJson,
            parsed.entries,
            mapOf(
                parsed.entries[0].id to "متابعة 1",
                parsed.entries[1].id to "متابعة 2",
                parsed.entries[2].id to "رجوع"
            )
        )
        val outList = JSONObject(injected)
            .getJSONArray("events").getJSONObject(1)
            .getJSONArray("pages").getJSONObject(0)
            .getJSONArray("list")

        assertEquals("متابعة 1", outList.getJSONObject(1).getJSONArray("parameters").getString(1))
        assertEquals("متابعة 2", outList.getJSONObject(2).getJSONArray("parameters").getString(1))
        assertEquals("رجوع", outList.getJSONObject(3).getJSONArray("parameters").getString(1))
    }

    @Test
    fun shapedArabic_isDetectedAndStripped_andTxtSeparatorsAreCleaned() {
        val shaped = "ﻣﺮﺣﺒﺎ" // Arabic Presentation Forms-B
        assertTrue(InternalTranslationFilter.hasShapedArabic(shaped))
        assertEquals("", InternalTranslationFilter.stripShapedArabic(shaped))
        assertFalse(InternalTranslationFilter.hasShapedArabic("مرحباً"))

        val dirtyTxt = "Hello\n\t\n---------0\n---\n-\nWorld\n\n---------1\nEnd"
        val cleaned = PlainTextParser.cleanupTxtSeparators(dirtyTxt)
        assertEquals("Hello\n---------0\n===\n—\nWorld\n---------1\nEnd", cleaned)
    }

    @Test
    fun internalSkipFilter_andDialectPromptDifferences() {
        assertTrue(InternalTranslationFilter.shouldSkipInternally("HP"))
        assertTrue(InternalTranslationFilter.shouldSkipInternally("10TP"))
        assertTrue(InternalTranslationFilter.shouldSkipInternally("EndDialogue"))
        assertTrue(InternalTranslationFilter.shouldSkipInternally("myInternalVar"))
        assertTrue(InternalTranslationFilter.shouldSkipInternally("\\c[2]\\n[1]"))
        assertTrue(InternalTranslationFilter.shouldSkipInternally("مرحباً بك"))
        assertFalse(InternalTranslationFilter.shouldSkipInternally("اه، FUUUUCK!"))
        assertFalse(InternalTranslationFilter.shouldSkipInternally("Hello friend!"))

        val msaPrompt = TranslationPromptHelper.buildSystemInstruction(TargetLanguage.ARABIC, ArabicDialect.MSA)
        val iraqiPrompt = TranslationPromptHelper.buildSystemInstruction(TargetLanguage.ARABIC, ArabicDialect.IRAQI)
        assertTrue(msaPrompt.contains("[[C0]]"))
        assertTrue(msaPrompt.contains("\\uFE70-\\uFEFF"))
        assertTrue(msaPrompt.contains("الفصحى السلسة"))
        assertTrue(iraqiPrompt.contains("اللهجة العراقية"))
        assertTrue(iraqiPrompt.contains("آني رايح"))
        assertTrue(iraqiPrompt.contains("شنو تريدين؟"))
    }
}
