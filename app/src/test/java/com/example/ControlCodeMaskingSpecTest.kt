package com.example

import com.example.data.ExtractedEntry
import com.example.data.ExtractionFilterConfig
import com.example.data.HideTagInlinePattern
import com.example.data.TargetLanguage
import com.example.engine.EscapeCodeMasker
import com.example.engine.EscapeCodeValidator
import com.example.engine.RpgmJsonParser
import com.example.engine.SpeakerGender
import com.example.engine.SpeakerGenderDetector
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
class ControlCodeMaskingSpecTest {

    private val autoFilter = ExtractionFilterConfig(
        hideTags = true,
        inlinePattern = HideTagInlinePattern.SAFE_QX,
        hideNamesAndVars = true,
        hideColorsAndStyles = true,
        hideFlowAndWait = true,
        hideSpeakerTags = true,
        hidePluginAndPlaceholders = true,
        hideNewlineEscapes = true
    )

    @Test
    fun priority1_allLeadingSpeakerTagsStayInPrefixAndOnlyCleanBodyIsTranslated() {
        val cases = listOf(
            "\\n<\\n[50]>Hello!" to Pair("\\n<\\n[50]>", "Hello!"),
            "\\nd<\\n[3]>Wait!" to Pair("\\nd<\\n[3]>", "Wait!"),
            "\\nt<\\n[15]>Think." to Pair("\\nt<\\n[15]>", "Think."),
            "\\n<???>Who?" to Pair("\\n<???>", "Who?"),
            "\\n<Queen \\n[122]>Kneel!" to Pair("\\n<Queen \\n[122]>", "Kneel!"),
            "\\n<King \\n[37]>Rise!" to Pair("\\n<King \\n[37]>", "Rise!"),
            "\\n<Soldier>Halt!" to Pair("\\n<Soldier>", "Halt!"),
            "\\nd<Brigand>Gold!" to Pair("\\nd<Brigand>", "Gold!"),
            "\\n<Goblin scout>Help! Humans come!\nInform the others!" to
                Pair("\\n<Goblin scout>", "Help! Humans come!\nInform the others!"),
            "\\n<Brute>Umi! Umi here?!" to Pair("\\n<Brute>", "Umi! Umi here?!"),
            "\\nd<Bandit>That's what I wanted to hear!" to
                Pair("\\nd<Bandit>", "That's what I wanted to hear!")
        )
        for ((input, expected) in cases) {
            val (expectedPrefix, expectedBody) = expected
            val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, autoFilter, emptyList())
            assertEquals("Speaker tag must stay in fixedPrefix for $input", expectedPrefix, masked.fixedPrefix)
            assertEquals("Only cleanBody must be sent for $input", expectedBody, masked.text)
            assertEquals("", masked.fixedSuffix)
            assertTrue("No inline tokens expected for $input", masked.tokens.isEmpty())

            val fakeTranslated = "ترجمة تجريبية"
            val unmasked = EscapeCodeMasker.unmaskWithFilter(fakeTranslated, masked, HideTagInlinePattern.SAFE_QX)
            assertTrue("Unmask should be clean for $input", unmasked.isClean)
            assertEquals(expectedPrefix + fakeTranslated, unmasked.text)
            assertTrue(EscapeCodeValidator.validate(input, unmasked.text, ignoreCase = false).isValid)
        }
    }

    @Test
    fun saveEditOnlineStyle_prefixSuffixAndFlexibleBracketNumTokensWork() {
        val bracketFilter = autoFilter.copy(inlinePattern = HideTagInlinePattern.BRACKET_NUM)

        val notify = EscapeCodeMasker.maskWithFilter("Notify: \\c[11]You gained XP", bracketFilter)
        assertEquals("Notify: \\c[11]", notify.fixedPrefix)
        assertEquals("You gained XP", notify.text)
        assertEquals("", notify.fixedSuffix)

        val esc = EscapeCodeMasker.maskWithFilter("\\c[10]ESC\\c", bracketFilter)
        assertEquals("\\c[10]", esc.fixedPrefix)
        assertEquals("ESC", esc.text)
        assertEquals("\\c", esc.fixedSuffix)

        val glued = EscapeCodeMasker.maskWithFilter("\\fiyou've", bracketFilter)
        assertEquals("\\fi", glued.fixedPrefix)
        assertEquals("you've", glued.text)
        assertEquals("", glued.fixedSuffix)
        assertTrue(glued.tokens.isEmpty())

        val pureTags = EscapeCodeMasker.maskWithFilter("\\n<\\n[50]>\\c[1]\\|\\.", bracketFilter)
        assertEquals("", pureTags.text)
        assertEquals("\\n<\\n[50]>\\c[1]\\|\\.", pureTags.fixedPrefix + pureTags.fixedSuffix)

        // Inline tag with temporary padding and space-tolerant [[0]] restoration
        val inlineInput = "You return to \\n[68]'s house..."
        val inlineMasked = EscapeCodeMasker.maskWithFilter(inlineInput, bracketFilter)
        assertEquals("", inlineMasked.fixedPrefix)
        assertEquals("", inlineMasked.fixedSuffix)
        assertEquals("You return to [[0]] 's house...", inlineMasked.text)

        for (spacedToken in listOf("[[0]]", "[[ 0 ]]", "[ [ 0 ] ]", "[ [0] ]")) {
            val simulated = "تعود إلى $spacedToken 's منزل..."
            val restored = EscapeCodeMasker.unmaskWithFilter(simulated, inlineMasked, HideTagInlinePattern.BRACKET_NUM)
            assertTrue("Restore must be clean for $spacedToken", restored.isClean)
            assertEquals("تعود إلى \\n[68]'s منزل...", restored.text)
            assertTrue(EscapeCodeValidator.validate(inlineInput, restored.text, ignoreCase = false).isValid)
        }

        // Leftover [[0]] or [ [ 0 ] ] must fail validation
        assertFalse(EscapeCodeValidator.validate("Hi \\n[1]", "مرحباً [[0]]").isValid)
        assertFalse(EscapeCodeValidator.validate("Hi \\n[1]", "مرحباً [ [ 0 ] ]").isValid)
    }

    @Test
    fun geminiSafetyBlock_isClassifiedSeparatelyFromEscapeErrors() = runBlocking {
        val safetyBody = JSONObject()
            .put("candidates", JSONArray().put(
                JSONObject().put("finishReason", "PROHIBITED_CONTENT")
            )).toString()
        val engine = com.example.engine.GeminiTranslatorEngine(
            httpClient = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(safetyBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }.build()
        )
        val entry = ExtractedEntry(id = 2767, text = "Some mature line", path = emptyList())
        val result = engine.translateBatchWithFallback(
            apiKey = "test-key",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = "gemini-2.5-flash",
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        assertTrue(2767 in result.safetyBlockedIds)
        assertTrue(result.safetyBlockReasons[2767]?.contains("PROHIBITED_CONTENT") == true)
        assertTrue(result.escapeMismatchIds.isEmpty())
        assertTrue(2767 in result.keptOriginalIds)
    }

    @Test
    fun edgeNamesVarsAndDefaultBracketNum_andGlossaryLessRetryWork() = runBlocking {
        // Default inlinePattern is BRACKET_NUM in both constructor and fromRaw
        assertEquals(HideTagInlinePattern.BRACKET_NUM, ExtractionFilterConfig().inlinePattern)
        assertEquals(HideTagInlinePattern.BRACKET_NUM, HideTagInlinePattern.fromRaw(null))
        assertEquals(HideTagInlinePattern.BRACKET_NUM, HideTagInlinePattern.fromRaw("unknown_value"))

        // Leading/trailing \n[x], \v[x], \p[x] strip to fixedPrefix / fixedSuffix when hideNamesAndVars is true
        val defaults = ExtractionFilterConfig()
        val leadN = EscapeCodeMasker.maskWithFilter("\\n[1] Hello!", defaults)
        assertEquals("\\n[1] ", leadN.fixedPrefix)
        assertEquals("Hello!", leadN.text)

        val trailV = EscapeCodeMasker.maskWithFilter("Gold: \\v[12]", defaults)
        assertEquals("Gold:", trailV.bodyOrEmpty())
        assertEquals(" \\v[12]", trailV.fixedSuffix)

        val leadP = EscapeCodeMasker.maskWithFilter("\\p[2] Ready?", defaults)
        assertEquals("\\p[2] ", leadP.fixedPrefix)
        assertEquals("Ready?", leadP.text)

        // When hideNamesAndVars is false, \n[x], \v[x], \p[x] are NOT stripped
        val noNamesVars = defaults.copy(hideNamesAndVars = false)
        val keepN = EscapeCodeMasker.maskWithFilter("\\n[1] Hello!", noNamesVars)
        assertEquals("", keepN.fixedPrefix)
        assertTrue(keepN.text.contains("\\n[1]"))

        // StandardTranslatorEngine retries without glossary placeholders if unmask fails on plain line
        val queries = mutableListOf<String>()
        var call = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buf = okio.Buffer()
            chain.request().body?.writeTo(buf)
            val q = java.net.URLDecoder.decode(buf.readUtf8(), "UTF-8").removePrefix("q=")
            queries.add(q)
            call++
            val reply = if (call == 1) {
                // Deliberately drop [[0]] placeholder to simulate MT corrupting a glossary token
                "أخذ السحري"
            } else {
                "أخذ سيف النار"
            }
            val body = JSONArray().put(JSONArray().put(JSONArray().put(reply).put(q))).toString()
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }.build()

        val engine = StandardTranslatorEngine(
            httpClient = client,
            extractionFilterProvider = { defaults }
        )
        val glossary = listOf(com.example.data.GlossaryEntry("Fire Sword", "Fire Sword", "سيف النار"))
        val res = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(ExtractedEntry(id = 42, text = "Take the Fire Sword", path = emptyList())),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = glossary,
            validateEscapeCodes = true
        )
        assertEquals(2, queries.size)
        assertTrue("First attempt should contain [[0]]: ${queries[0]}", queries[0].contains("[[0]]"))
        assertEquals("Take the Fire Sword", queries[1])
        assertEquals("أخذ سيف النار", res.translated[42])
        assertTrue(res.keptOriginalIds.isEmpty())
        assertTrue(res.escapeMismatchIds.isEmpty())
    }

    private fun EscapeCodeMasker.MaskedText.bodyOrEmpty(): String = text

    @Test
    fun priorities2To7_maskAllRealGameCodesAndKeepGluedWordsSafe() {
        val gluedTokens = listOf(
            "\\fiyou've" to "\\fi",
            "\\figift\\fr" to "\\fi",
            "\\fibut..." to "\\fi",
            "\\nState" to "\\n",
            "\\nShe" to "\\n",
            "\\nher" to "\\n"
        )
        for ((input, code) in gluedTokens) {
            val segments = EscapeCodeMasker.splitAroundControlCodes(input)
            assertTrue("Expected $code to be split cleanly from $input: $segments",
                segments.any { it is EscapeCodeMasker.Segment.Code && it.value == code })
        }

        val allTokens = listOf(
            "\\n[1]", "\\N[1]", "\\c[18]", "\\C[1]", "\\i[250]", "\\I[1461]",
            "\\ii[45]", "\\II[33]", "\\m[2]", "\\v[14]", "\\V[44]",
            "\\ia[20]", "\\iw[5]", "\\is[11]", "\\nt[15]",
            "\\fi", "\\fb", "\\fr", "\\BST",
            "\\{", "\\}", "\\.", "\\|", "\\*", "\\G", "\\!",
            "%1", "%2", "%3", "%10"
        )
        for (tok in allTokens) {
            val input = "Say $tok now"
            val masked = EscapeCodeMasker.maskWithFilterAndGlossary(input, autoFilter, emptyList())
            assertFalse("Token $tok must be masked in: ${masked.text}", masked.text.contains(tok))
            val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text.replace("Say", "قل").replace("now", "الآن"), masked, HideTagInlinePattern.SAFE_QX)
            assertTrue("Token $tok unmask must be clean", unmasked.isClean)
            assertEquals("قل $tok الآن", unmasked.text)
            assertTrue("Validator must pass for $tok", EscapeCodeValidator.validate(input, unmasked.text, ignoreCase = false).isValid)
        }

        // Standalone \c and \v resets (no bracket or following letter)
        val colorResetInput = "\\c[10]ESC\\c and \\c[11]Talents\\c and \\c[27]He's taken off his pants?\\c"
        val resetMasked = EscapeCodeMasker.maskWithFilterAndGlossary(colorResetInput, autoFilter, emptyList())
        assertFalse("Raw \\c must not remain unmasked in: ${resetMasked.text}", resetMasked.text.contains("\\c"))
        val resetUnmasked = EscapeCodeMasker.unmaskWithFilter(resetMasked.text, resetMasked, HideTagInlinePattern.SAFE_QX)
        assertTrue(resetUnmasked.isClean)
        assertEquals(colorResetInput, resetUnmasked.text)
    }

    @Test
    fun spacePaddingAroundGluedTokens_isAddedOutboundAndStrippedOnUnmask() {
        val giftInput = "Take this \\figift\\fr now."
        val giftMasked = EscapeCodeMasker.maskWithFilterAndGlossary(giftInput, autoFilter, emptyList())
        assertTrue("Expected padded space before/after placeholder in: '${giftMasked.text}'",
            giftMasked.text.contains(" QX0XQ gift QX1XQ "))
        val giftRestored = EscapeCodeMasker.unmaskWithFilter(
            giftMasked.text.replace("Take this", "خذ هذه").replace("gift", "هدية").replace("now.", "الآن."),
            giftMasked,
            HideTagInlinePattern.SAFE_QX
        )
        assertTrue(giftRestored.isClean)
        assertEquals("خذ هذه \\fiهدية\\fr الآن.", giftRestored.text)
        assertTrue(EscapeCodeValidator.validate(giftInput, giftRestored.text, ignoreCase = false).isValid)

        val newlineInput = "Hello\\nState changed."
        val nlMasked = EscapeCodeMasker.maskWithFilterAndGlossary(newlineInput, autoFilter, emptyList())
        assertTrue("Expected padded space around \\n placeholder in: '${nlMasked.text}'",
            nlMasked.text.contains(" QX0XQ "))
        val nlRestored = EscapeCodeMasker.unmaskWithFilter(
            nlMasked.text.replace("Hello", "مرحباً").replace("State changed.", "تغيرت الحالة."),
            nlMasked,
            HideTagInlinePattern.SAFE_QX
        )
        assertTrue(nlRestored.isClean)
        assertEquals("مرحباً\\nتغيرت الحالة.", nlRestored.text)
    }

    @Test
    fun pluginCommands_extractsOnlyNotifyAndAllPopUpIcons_skipsEmpty401AndIgnoredCommands() {
        val cmds = JSONArray()
            .put(JSONObject().put("code", 101).put("indent", 0).put("parameters", JSONArray().put("").put(0).put(0).put(2)))
            .put(JSONObject().put("code", 401).put("indent", 0).put("parameters", JSONArray().put("")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("Notify: \\c[11]\\i[1394]\\n[7] joined!")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Affection+1 0 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Reading+1 0 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Corruption+1 0 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Acceptance+1 0 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Hunting+1 0 -1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Strength+1 0 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 Gold 5 1")))
            .put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put("PopUp Icon 10 20 XP 80 1")))

        val ignored = listOf(
            "CallEvent 12", "Quest Add 4", "TALENT Unlock 3", "HideChoice 2", "DisableChoice 1",
            "clear_all_weathers", "weather rain 5", "AllowEventMovement", "StopEventMovement",
            "TurnFollower 1 down", "StealthMode on", "MC Button hide", "MC Joystick show",
            "erase_bgs", "clear_aex", "BUST show 1"
        )
        for (cmd in ignored) {
            cmds.put(JSONObject().put("code", 356).put("indent", 0).put("parameters", JSONArray().put(cmd)))
        }

        val mapJson = JSONObject()
            .put("displayName", "")
            .put("events", JSONArray().put(JSONObject.NULL).put(
                JSONObject().put("id", 1).put("name", "E1").put("pages", JSONArray().put(
                    JSONObject().put("list", cmds)
                ))
            )).toString()

        val entries = RpgmJsonParser.extractEntries("Map001.json", mapJson)
        val texts = entries.map { it.text }

        assertTrue(texts.contains("\\c[11]\\i[1394]\\n[7] joined!"))
        assertTrue(texts.contains("Affection"))
        assertTrue(texts.contains("Reading"))
        assertTrue(texts.contains("Corruption"))
        assertTrue(texts.contains("Acceptance"))
        assertTrue(texts.contains("Hunting"))
        assertTrue(texts.contains("Strength"))
        assertTrue(texts.contains("Gold"))
        assertTrue(texts.contains("XP"))
        assertEquals("Only Notify + 8 PopUp Icon labels should be extracted (empty 401 and all ignored 356 skipped)", 9, entries.size)
    }

    @Test
    fun speakerGenderDetector_usesMergedDictionaryAndMixedSpeakerTags() {
        val tracker = SpeakerGenderDetector.EventGenderTracker()
        assertEquals(SpeakerGender.MALE, SpeakerGenderDetector.DEFAULT_REGISTRY.lookupActorId(66))
        assertEquals(SpeakerGender.FEMALE, tracker.resolveDialogueTurn("\\n<Queen \\n[122]>Speak.", "\\n<Queen \\n[122]>Speak.", "").speakerGender)
        assertEquals(SpeakerGender.MALE, tracker.resolveDialogueTurn("\\n<King \\n[37]>Halt.", "\\n<King \\n[37]>Halt.", "").speakerGender)
        assertEquals(SpeakerGender.FEMALE, tracker.resolveDialogueTurn("\\n<Vilina>Come.", "\\n<Vilina>Come.", "").speakerGender)
        assertEquals(SpeakerGender.MALE, tracker.resolveDialogueTurn("\\nd<Brigand>Give me gold.", "\\nd<Brigand>Give me gold.", "").speakerGender)
    }

    @Test
    fun standardEngine_recoversBySplittingAroundCodesWhenTokenDroppedOrEchoed() = runBlocking {
        val seenQueries = mutableListOf<String>()
        var callCount = 0
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            val buf = okio.Buffer()
            req.body?.writeTo(buf)
            val query = java.net.URLDecoder.decode(buf.readUtf8(), "UTF-8").removePrefix("q=")
            seenQueries.add(query)
            callCount++

            val reply = when {
                // First call drops the placeholder QX0XQ deliberately to trigger recovery
                callCount == 1 -> "لقد وجدت هدية الآن"
                // Recovery sends plain-text segments without any QX placeholders
                query.contains("You found a") -> "لقد وجدت"
                query.contains("gift") -> "هدية"
                else -> "الآن"
            }
            val body = JSONArray().put(JSONArray().put(JSONArray().put(reply).put(query))).toString()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val engine = StandardTranslatorEngine(
            httpClient = OkHttpClient.Builder().addInterceptor(interceptor).build(),
            extractionFilterProvider = { autoFilter }
        )
        val entry = ExtractedEntry(id = 0, text = "You found a \\figift\\fr now", path = emptyList())
        val result = engine.translateBatchWithFallback(
            apiKey = "",
            targetLanguage = TargetLanguage.ARABIC,
            batch = listOf(entry),
            modelId = StandardTranslatorEngine.ENGINE_GOOGLE,
            fallbackModels = emptyList(),
            glossary = emptyList(),
            validateEscapeCodes = true,
            onSplittingStatus = {},
            onRateLimitWaitSeconds = {},
            onModelSwitched = {},
            onLog = { _, _ -> }
        )

        assertTrue("Expected segmented recovery to clear keptOriginalIds", result.keptOriginalIds.isEmpty())
        assertTrue("Expected escapeMismatchIds to be empty", result.escapeMismatchIds.isEmpty())
        assertEquals("لقد وجدت \\fiهدية\\fr الآن", result.translated[0])
        assertTrue("Expected zero-placeholder segment request during retry: $seenQueries",
            seenQueries.drop(1).all { !it.contains("QX") })
    }

    @Test
    fun all35RealGameCodes_nestedAndUppercase_maskAndValidateCleanly() {
        val nestedSamples = listOf(
            "\\n<\\n[1]>\\c[1]\\n[\\v[4882]] probably is his real father." to "\\n[\\v[4882]]",
            "That \\n[\\V[60]] agreed to..." to "\\n[\\V[60]]",
            "\\n<\\n[1]>Everything is fine with \\v[\\n[1142]]." to "\\v[\\n[1142]]"
        )
        for ((src, expectedToken) in nestedSamples) {
            val masked = EscapeCodeMasker.maskWithFilter(src, autoFilter)
            val protectedByPrefixOrSuffix = masked.fixedPrefix.contains(expectedToken) || masked.fixedSuffix.contains(expectedToken)
            assertTrue(
                "Expected nested token $expectedToken in tokens=${masked.tokens}, prefix='${masked.fixedPrefix}', suffix='${masked.fixedSuffix}' (body='${masked.text}')",
                expectedToken in masked.tokens || protectedByPrefixOrSuffix
            )
            assertFalse("Trailing ']' leaked outside token in '${masked.text}'", masked.text.contains(']'))
            assertFalse("Nested token leaked raw into body '${masked.text}'", masked.text.contains(expectedToken))
            val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text, masked, autoFilter.inlinePattern)
            assertTrue(unmasked.isClean)
            assertEquals(src, unmasked.text)
            assertTrue(EscapeCodeValidator.validate(src, unmasked.text).isValid)
            assertFalse(
                "Validator must reject dropped nested token $expectedToken",
                EscapeCodeValidator.validate(src, unmasked.text.replace(expectedToken, "")).isValid
            )
            // Also verify ExtractionFilterConfig.isPureTagOnly treats the standalone nested token as pure tag
            assertTrue(autoFilter.isPureTagOnly(expectedToken))
            // And verify splitAroundControlCodes keeps it as a single Code segment
            val segments = EscapeCodeMasker.splitAroundControlCodes(expectedToken)
            assertEquals(listOf(EscapeCodeMasker.Segment.Code(expectedToken)), segments)
        }

        // Uppercase \II[33] must be masked AND strictly validated (including case sensitivity)
        val upperIiSrc = "Notify: You open a \\II[33] and hand it to \\n[19]"
        val upperIiMasked = EscapeCodeMasker.maskWithFilter(upperIiSrc, autoFilter)
        assertTrue("\\II[33]" in upperIiMasked.tokens)
        assertFalse("Validator must catch dropped \\II[33]", EscapeCodeValidator.validate(upperIiSrc, "Notify: فتحت وأعطيته لـ \\n[19]").isValid)
        assertFalse("Validator must catch case change \\II[33] -> \\ii[33]", EscapeCodeValidator.validate(upperIiSrc, "Notify: فتحت \\ii[33] وأعطيته لـ \\n[19]").isValid)
        assertTrue(EscapeCodeValidator.validate(upperIiSrc, "Notify: فتحت \\II[33] وأعطيته لـ \\n[19]").isValid)

        // All remaining tricky game samples round-trip cleanly through mask/unmask + validator
        val trickySamples = listOf(
            "Sadly, you are \\nt[15], so it's harder to hit the deer. (\\c[10]+5\\c)",
            "\\n<\\n[3]>\\n[1], you're back... Do you feel better now?\\|\n.\\...\\...\\BST[3,Mira3]Stupid question... Sorry!",
            "\\n<\\n[1]>Let's check.\n\\BST[3,Jack1]I will show them! \\BST[8,Jack1]Ready!",
            "\\m[2]What...\\|\nHuh?!\\!",
            "\\nd<\\n[73]>Good! It's \\fi*huff*\\fr starting to feel good!",
            "\\n<\\n[8]>\\fbwe\\fb are the ones!",
            "\\n<\\n[1]>\\c[1]But no sign of \\n[\\V[86]...\nThey must have taken her.",
            "Notify: \\n[5] gives you \\V[44]\\I[1461]\\V[45]\\I[1462]\\V[58]\\I[163].",
            "\\*\\n[2]\\n's Hut",
            "Smelt \\iw[5]s into \\ii[68]s? \\ia[66] \\is[45] \\{Hey\\} \\."
        )
        for (sample in trickySamples) {
            val masked = EscapeCodeMasker.maskWithFilter(sample, autoFilter)
            val unmasked = EscapeCodeMasker.unmaskWithFilter(masked.text, masked, autoFilter.inlinePattern)
            assertTrue("Unmask not clean for: $sample -> $unmasked", unmasked.isClean)
            assertEquals("Round-trip mismatch for: $sample", sample, unmasked.text)
            assertTrue("Validator rejected identical round-trip for: $sample", EscapeCodeValidator.validate(sample, unmasked.text).isValid)
        }
    }
}
