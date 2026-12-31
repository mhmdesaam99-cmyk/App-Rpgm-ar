package com.example

import com.example.data.ExtractionFilterConfig
import com.example.data.GlossaryEntry
import com.example.data.HideTagInlinePattern
import com.example.data.TargetLanguage
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import com.example.engine.GlossaryTxtParser
import com.example.engine.PostCorrectionRules
import com.example.engine.RpgmJsonParser
import com.example.engine.StandardTranslatorEngine
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImprovementPlanVerificationTest {

    @Test
    fun speakerNameBox_protectsWrapperAndTranslatesInnerName() {
        val filter = ExtractionFilterConfig(inlinePattern = HideTagInlinePattern.SAFE_QX)
        val input = "\\n<Guard>Halt, traveler!"
        val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, filter, emptyList())

        assertTrue("Inner speaker name 'Guard' must remain translatable in: ${masked.text}", masked.text.contains("Guard"))
        assertFalse("Raw \\n< must not remain unmasked in: ${masked.text}", masked.text.contains("\\n<"))

        val fakeTranslated = masked.text.replace("Guard", "حارس").replace("Halt, traveler!", "توقف أيها المسافر!")
        val unmasked = EscapeCodeMasker.unmaskWithFilter(fakeTranslated, masked, HideTagInlinePattern.SAFE_QX)

        assertTrue(unmasked.isClean)
        assertEquals("\\n<حارس>توقف أيها المسافر!", unmasked.text)
        assertTrue(EscapeCodeValidator.validate(input, unmasked.text, ignoreCase = false).isValid)
    }

    @Test
    fun speakerNameBox_withNestedActorCode_preservesNestedCode() {
        val filter = ExtractionFilterConfig(inlinePattern = HideTagInlinePattern.SAFE_QX)
        val input = "\\nd<Soldier \\n[122]>Ready!"
        val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, filter, emptyList())

        assertTrue("Inner role word 'Soldier' must stay translatable in: ${masked.text}", masked.text.contains("Soldier"))
        assertTrue("Ready! must stay translatable in: ${masked.text}", masked.text.contains("Ready!"))
        assertFalse("Wrapper \\nd< must be masked in: ${masked.text}", masked.text.contains("\\nd<"))
        assertFalse("Nested \\n[122] must be masked in: ${masked.text}", masked.text.contains("\\n[122]"))

        val fakeTranslated = masked.text.replace("Soldier", "جندي").replace("Ready!", "جاهز!")
        val unmasked = EscapeCodeMasker.unmaskWithFilter(fakeTranslated, masked, HideTagInlinePattern.SAFE_QX)

        assertTrue(unmasked.isClean)
        assertEquals("\\nd<جندي \\n[122]>جاهز!", unmasked.text)
        assertTrue(EscapeCodeValidator.validate(input, unmasked.text, ignoreCase = false).isValid)
    }

    @Test
    fun displayName_preservesPrefixAndTrailingNewline() {
        val filter = ExtractionFilterConfig(inlinePattern = HideTagInlinePattern.SAFE_QX)
        val input = "\\*House \\n[68]\\n"
        val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, filter, emptyList())

        assertTrue("Expected prefix \\* in fixedPrefix: '${masked.fixedPrefix}'", masked.fixedPrefix.contains("\\*"))
        assertTrue("Expected trailing \\n in fixedSuffix: '${masked.fixedSuffix}'", masked.fixedSuffix.endsWith("\\n"))
        assertTrue("Expected House in translatable body: '${masked.text}'", masked.text.contains("House"))

        val fakeTranslated = masked.text.replace("House", "منزل")
        val unmasked = EscapeCodeMasker.unmaskWithFilter(fakeTranslated, masked, HideTagInlinePattern.SAFE_QX)
        assertTrue(unmasked.isClean)
        assertEquals("\\*منزل \\n[68]\\n", unmasked.text)
    }

    @Test
    fun validator_isCaseSensitiveAndFlagsCorruptedTokens() {
        val caseMismatch = EscapeCodeValidator.validate("\\c[1]Hi", "\\C[1]مرحباً", ignoreCase = false)
        assertFalse("Case mismatch \\c[1] vs \\C[1] must fail validation", caseMismatch.isValid)

        val leftoverToken = EscapeCodeValidator.validate("\\c[1]Hi", "QX0XQ مرحباً", ignoreCase = false)
        assertFalse("Leftover QX0XQ must fail validation", leftoverToken.isValid)
        assertTrue(leftoverToken.corruptedTokens.isNotEmpty())

        val missingBackslash = EscapeCodeValidator.validate("\\n[1] Hi", "n[1] مرحباً", ignoreCase = false)
        assertFalse("Broken tag missing backslash n[1] must fail validation", missingBackslash.isValid)

        val brokenSpeaker = EscapeCodeValidator.validate("\\n<\\n[31]>Hi", "/n</n[31]> مرحباً", ignoreCase = false)
        assertFalse("Broken speaker tag /n</n[31]> must fail validation", brokenSpeaker.isValid)
    }

    @Test
    fun glossaryParser_sanitizesTrailingNotesAndExamples() {
        val raw = """
            Slut = عاهرة (Slut/Shameless slut = عاهرة/عارية)
            Orc = أورك # enemy race
            Guild = نقابة [English note]
        """.trimIndent()

        val entries = GlossaryTxtParser.parse(raw)
        val byKey = entries.associateBy { it.key }

        assertEquals("عاهرة", byKey["Slut"]?.arabicName)
        assertEquals("أورك", byKey["Orc"]?.arabicName)
        assertEquals("نقابة", byKey["Guild"]?.arabicName)
    }

    @Test
    fun postCorrection_ellipsisSpacingAndPresetsWork() {
        val prepared = PostCorrectionRules.prepareEllipsisForMt("Fine...I think! Wait...it's here.")
        assertEquals("Fine ... I think! Wait ... it's here.", prepared)

        val restored = PostCorrectionRules.restoreEllipsisAfterMt("حسناً ... أعتقد ذلك ...")
        assertEquals("حسناً... أعتقد ذلك...", restored)

        val presets = PostCorrectionRules.RPG_MT_PRESETS
        assertEquals("شرب المني", PostCorrectionRules.apply("شرب نائب الرئيس", presets))
        assertEquals("قاتل الأورك الآن", PostCorrectionRules.apply("قاتل شركة مصفاة نفط عمان الآن", presets))
        assertEquals("زعيم الأورك", PostCorrectionRules.apply("زعيم مصفاة نفط عمان", presets))
    }

    @Test
    fun parser_extractsNotifyPopUpJsAndSyncs102With402_preservingValidJsonAndEventLength() {
        val mapJson = JSONObject()
            .put("displayName", "Village")
            .put(
                "events",
                JSONArray()
                    .put(JSONObject.NULL)
                    .put(
                        JSONObject()
                            .put("id", 1)
                            .put("name", "Test")
                            .put(
                                "pages",
                                JSONArray().put(
                                    JSONObject().put(
                                        "list",
                                        JSONArray()
                                            .put(
                                                JSONObject()
                                                    .put("code", 101)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("").put(0).put(0).put(2))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 401)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("\\n<Guard>Halt!"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 356)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("Notify: \\c[11]You gained 100 XP!"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 356)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("PopUp Icon 10 20 Potion"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 355)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("var text = \"Hello player\";"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 655)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put("Notification.add(\"Quest updated\")"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 102)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put(JSONArray().put("Yes ").put("No")).put(1).put(0).put(2).put(0))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 402)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray().put(0).put("Yes"))
                                            )
                                            .put(
                                                JSONObject()
                                                    .put("code", 404)
                                                    .put("indent", 0)
                                                    .put("parameters", JSONArray())
                                            )
                                    )
                                )
                            )
                    )
            )
            .toString()

        val entries = RpgmJsonParser.extractEntries("Map001.json", mapJson, includeScriptSetNames = true)
        val byText = entries.associateBy { it.text }

        assertTrue("Expected Notify: entry", byText.containsKey("\\c[11]You gained 100 XP!"))
        assertTrue("Expected PopUp Icon entry", byText.containsKey("Potion"))
        assertTrue("Expected JS var text entry", byText.containsKey("Hello player"))
        assertTrue("Expected Notification.add entry", byText.containsKey("Quest updated"))

        val translations = entries.associate { entry ->
            val translated = when (entry.text) {
                "\\n<Guard>Halt!" -> "\\n<حارس>توقف!"
                "\\c[11]You gained 100 XP!" -> "\\c[11]حصلت على 100 خبرة!"
                "Potion" -> "جرعة"
                "Hello player" -> "مرحباً أيها اللاعب"
                "Quest updated" -> "تم تحديث المهمة"
                "Yes " -> "نعم "
                "No" -> "لا"
                else -> entry.text
            }
            entry.id to translated
        }

        val outJsonStr = RpgmJsonParser.injectTranslations(mapJson, entries, translations)
        val outObj = JSONObject(outJsonStr)
        assertEquals(2, outObj.getJSONArray("events").length())

        val list = outObj.getJSONArray("events").getJSONObject(1)
            .getJSONArray("pages").getJSONObject(0)
            .getJSONArray("list")
        assertEquals("Notify: \\c[11]حصلت على 100 خبرة!", list.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals("PopUp Icon 10 20 جرعة", list.getJSONObject(3).getJSONArray("parameters").getString(0))
        assertEquals("var text = \"مرحباً أيها اللاعب\";", list.getJSONObject(4).getJSONArray("parameters").getString(0))
        assertEquals("Notification.add(\"تم تحديث المهمة\")", list.getJSONObject(5).getJSONArray("parameters").getString(0))
        assertEquals("نعم ", list.getJSONObject(6).getJSONArray("parameters").getJSONArray(0).getString(0))
        assertEquals("نعم ", list.getJSONObject(7).getJSONArray("parameters").getString(1))
    }

    @Test
    fun standardEngine_appliesGlossaryEllipsisAndPostCorrectionInFreeMode() = runBlocking {
        var capturedQuery = ""
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val bodyBuf = okio.Buffer()
            req.body?.writeTo(bodyBuf)
            capturedQuery = java.net.URLDecoder.decode(bodyBuf.readUtf8(), "UTF-8").removePrefix("q=")
            val responseJson = JSONArray()
                .put(
                    JSONArray().put(
                        JSONArray()
                            .put("حسناً ... أنا قاتلت مصفاة نفط عمان QX0XQ")
                            .put(capturedQuery)
                    )
                )
                .toString()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(responseJson.toResponseBody("application/json".toMediaType()))
                .build()
        }
        val engine = StandardTranslatorEngine(
            httpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            extractionFilterProvider = { ExtractionFilterConfig(inlinePattern = HideTagInlinePattern.SAFE_QX) },
            postCorrectionRulesProvider = { PostCorrectionRules.RPG_MT_PRESETS }
        )
        val entry = com.example.data.ExtractedEntry(
            id = 0,
            text = "Fine...I fought the Slut",
            path = emptyList()
        )
        val glossary = listOf(
            GlossaryEntry(key = "Slut", originalName = "Slut", arabicName = "عاهرة (Slut/Shameless slut = عاهرة/عارية)")
        )

        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = glossary,
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        assertTrue("Expected ellipsis to be spaced in outbound MT text: $capturedQuery", capturedQuery.contains("Fine ... I"))
        assertEquals("حسناً... أنا قاتلت الأورك عاهرة", result.translated[0])
    }
}
