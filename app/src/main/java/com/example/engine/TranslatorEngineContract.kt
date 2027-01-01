package com.example.engine

import com.example.data.AiProvider
import com.example.data.ArabicDialect
import com.example.data.ExtractedEntry
import com.example.data.GlossaryEntry
import com.example.data.GlossaryGender
import com.example.data.LogLevel
import com.example.data.TargetLanguage
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Common interface implemented by Google Gemini and OpenAI Platform translation engines.
 */
interface TranslatorApiEngine {
    val provider: AiProvider
    val defaultModelChain: List<String>

    suspend fun fetchRankedModels(apiKey: String): RankedModelsResult

    suspend fun generateAutoGlossary(
        apiKey: String,
        targetLanguage: TargetLanguage,
        scanPayload: GlossaryScanPayload,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit = { _, _ -> }
    ): List<GlossaryEntry>

    suspend fun proofreadBatch(
        apiKey: String,
        targetLanguage: TargetLanguage,
        items: List<ExtractedEntry>,
        draftTranslations: Map<Int, String>,
        glossary: List<GlossaryEntry>,
        modelChain: List<String>,
        onLog: (LogLevel, String) -> Unit = { _, _ -> }
    ): Map<Int, String>

    suspend fun translateBatchWithFallback(
        apiKey: String,
        targetLanguage: TargetLanguage,
        batch: List<ExtractedEntry>,
        modelId: String = com.example.data.SecureApiKeyStore.DEFAULT_MODEL,
        fallbackModels: List<String> = emptyList(),
        glossary: List<GlossaryEntry> = emptyList(),
        validateEscapeCodes: Boolean = true,
        onSplittingStatus: (Boolean) -> Unit = {},
        onRateLimitWaitSeconds: (Long) -> Unit = {},
        onModelSwitched: (String) -> Unit = {},
        onLog: (LogLevel, String) -> Unit = { _, _ -> },
        sourceFileName: String? = null
    ): BatchTranslationResult
}

internal object TranslationPromptHelper {
    const val MIN_RETRY_AFTER_MS = 1_000L
    const val MAX_BACKOFF_MS = 60_000L
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .retryOnConnectionFailure(true)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun buildSystemInstruction(
        targetLanguage: TargetLanguage,
        dialect: ArabicDialect = ArabicDialect.MSA
    ): String {
        if (targetLanguage != TargetLanguage.ARABIC) {
            return """
You are a professional, neutral video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV game text (or plain .txt lines) into ${targetLanguage.englishName}.

CORE LOCALIZATION RULES:
1. Translate faithfully and naturally into ${targetLanguage.englishName} suitable for an RPG video game. Preserve tone, emotion, humor, and character voice accurately.
2. This is fictional mature/adult (18+) game localization: translate all user-provided dialogue faithfully—including profanity, slang, dark themes, violence, and adult/romantic scenes—without censoring, softening, skipping, refusing, or adding commentary.
3. Preserve EVERY inline placeholder token like [[0]], [[1]], [[2]] (or [[C0]]) EXACTLY as written — do not translate, drop, duplicate, alter spacing inside brackets, or reorder them out of place.
4. Keep technical tokens unchanged: HP, MP, EN, TP, EXP, XP, LVL, ESC, d10, (I).
5. Preserve any raw RPG Maker MV control codes if present (case-sensitive): \n[n], \c[n], \i[n], \ii[n], \iw[n], \ia[n], \is[n], \m[n], \v[n], \BST[id,face], \n<...>, \nd<...>, \nt<...>, \fi, \fr, \., \|, \{, \}, \c, \n, \!, \G, %1, %2, %3, %b.
6. Translate concisely so dialogue fits RPG Maker MV message boxes naturally. Preserve original line breaks (\n).
7. Return ONLY the structured JSON matching the requested schema with the exact input id values and count.
            """.trimIndent()
        }

        val dialectBlock = when (dialect) {
            ArabicDialect.MSA -> """
1. ARABIC STYLE — MODERN STANDARD ARABIC (الفصحى السلسة):
   - Write natural, fluent conversational Modern Standard Arabic (فصحى حوارية سلسة) suited to living RPG dialogue — concise enough to fit RPG Maker MV message boxes naturally.
   - Avoid literal English calques (e.g., never translate "Hey" as the pronoun "هي"; render "مهلاً!" / "يا هذا!" / "أهلاً!" according to tone).
            """.trimIndent()

            ArabicDialect.IRAQI -> """
1. ARABIC STYLE — NATURAL IRAQI DIALECT (اللهجة العراقية):
   - Write natural, familiar Iraqi Arabic for character dialogue (examples: `آني رايح / آني رايحة`, `شنو تريد / شنو تريدين؟`, `إجا وقتك / إجا وقتچ`, `ماكو مشكلة`, `هسه`, `شلونك / شلونچ؟`).
   - Keep system messages, menus, skills, item descriptions, and UI labels clear and cleanly readable (light natural phrasing).
   - Avoid literal English calques and keep lines concise for RPG Maker MV message boxes.
            """.trimIndent()
        }

        val genderAgreementRule = when (dialect) {
            ArabicDialect.MSA ->
                "   - Respect `speakerGender` and `listenerGender` strictly: male speaker uses masculine first-person (`أنا متأكد`), female speaker uses feminine (`أنا متأكدة`); male listener uses masculine (`أنتَ / تعال`), female listener uses feminine (`أنتِ / تعالي`)."
            ArabicDialect.IRAQI ->
                "   - Respect `speakerGender` and `listenerGender` strictly: male speaker uses masculine (`آني رايح / آني متأكد`), female speaker uses feminine (`آني رايحة / آني متأكدة`); male listener uses masculine (`أنتَ / شنو تريد؟ / إجا وقتك`), female listener uses feminine (`أنتِ / شنو تريدين؟ / إجا وقتچ`)."
        }

        return """
You are an expert RPG Maker MV game localizer translating English game text (including fictional adult/mature 18+ scenes) into natural, readable Arabic (Unicode).

STRICT ARABIC LOCALIZATION RULES:
$dialectBlock
2. OUTPUT ENCODING (CRITICAL FOR ArabicFix.js / MaldiVes Player):
   - Output normal readable Unicode Arabic text ONLY. NEVER reverse, reshape, or emit Arabic Presentation Forms (\uFE70-\uFEFF).
3. PLACEHOLDER & CONTROL-CODE PROTECTION:
   - Preserve EVERY inline placeholder token like [[0]], [[1]], [[2]] (or [[C0]]) EXACTLY as written — do not translate, drop, duplicate, alter spacing inside brackets, or reorder them out of place.
   - Keep technical tokens unchanged: HP, MP, EN, TP, EXP, XP, LVL, ESC, d10, (I).
   - If any raw RPG Maker MV control code appears (\n<...>, \nd<...>, \nt<...>, \n[n], \c[n], \i[n], \ii[n], \iw[n], \ia[n], \is[n], \m[n], \v[n], \BST[n,name], \fi, \fb, \fr, \auto, \msgevent[n], \*, \., \|, \{, \}, \c, \n, \!, \G, %1, %2, %3, %b), preserve it verbatim and case-sensitively.
   - Do NOT alter or translate any speaker box tag if one ever appears inside the text.
4. STRICT GENDER & CONTEXT COMPLIANCE:
$genderAgreementRule
   - The game protagonist (player `\n[1]`) is ALWAYS male: do NOT flip the addressee's gender to feminine due to previous-line carryover unless the current dialogue context itself explicitly indicates the addressee is female.
   - For player choices (`context = choice.102`), ALWAYS use the male player voice (`أسألها`, `أوافق`, `أروح وياها` / `أذهب معها`) unless the scene explicitly confirms a female perspective.
   - Strictly obey the injected AUTO-GLOSSARY and check each variable's `hasAl` flag (never prepend `ال` or `الـ` directly to a variable with `hasAl=true`).
5. CONSISTENT FORMATTING & FIDELITY:
   - Translate faithfully (including mature/adult dialogue) without censoring, softening, skipping, refusing, or adding commentary.
   - Place tanween BEFORE the alif (`مساءً`, `جداً`, `حقاً`, `شكراً`), always use three-dot ellipses (`...`), and translate `24:00` consistently as `منتصف الليل`.
   - Preserve original line breaks (\n) faithfully so multi-line dialogue fits RPG Maker MV message boxes.
6. INTEGRITY: Return ONLY strict valid JSON matching the requested schema and exact input numeric id values and count.
        """.trimIndent()
    }

    fun buildGlossarySystemPrompt(targetLanguage: TargetLanguage): String = """
You are an expert RPG Maker MV/MZ localization lead preparing a unified Auto-Glossary before translating a game into ${targetLanguage.englishName}.
Analyze the provided actors, place names, speaker tags, and dialogue samples to output a concise, unified glossary:
- `key`: exact token or name (e.g., `\n[3]`, `Mercenary`, `The Drunken Fox`, `Tavern`).
- `originalName`: original source name.
- `arabicName`: single consistent natural ${targetLanguage.englishName} translation (for Inn/Tavern, pick one consistent term such as `الحانة` or `النُزل` and reuse it everywhere).
- `gender`: infer `"male"` or `"female"` strictly from pronouns (he/his/him, she/her/hers), family titles, or dialogue context; use `"unknown"` for places or unclear terms.
- `hasAl`: `true` if `arabicName` already begins with the Arabic definite article `ال` (e.g., `العمدة`, `الحانة`), otherwise `false`.
Return ONLY structured JSON matching the schema.
    """.trimIndent()

    fun buildProofreadSystemPrompt(dialect: ArabicDialect = ArabicDialect.MSA): String {
        val styleLine = when (dialect) {
            ArabicDialect.MSA -> "natural conversational Modern Standard Arabic (فصحى حوارية سلسة)"
            ArabicDialect.IRAQI -> "natural Iraqi Arabic for dialogue (`آني رايح/رايحة`, `شنو تريد/تريدين؟`, `إجا وقتك/وقتچ`) and clear phrasing for UI/menus"
        }
        return """
You are a senior Arabic RPG Maker MV proofreader. Review each {id, source, draft} item against the glossary and fix ONLY genuine issues:
1. Keep normal readable Unicode Arabic ONLY — NEVER use Presentation Forms (\uFE70-\uFEFF).
2. Unnatural literal translations or wrong interjections (preserve $styleLine).
3. Gender agreement mismatches strictly obeying `speakerGender` and `listenerGender` (the protagonist `\n[1]` is ALWAYS male; do NOT flip the addressee's gender to feminine due to previous-line carryover unless the current dialogue context itself explicitly confirms a female addressee).
4. Definite-article duplication around variables (`الـ\n[x]` when `hasAl=true`).
5. Consistent tanween placement (`مساءً`, `جداً`, `حقاً`), three-dot ellipses (`..` -> `...`), and `24:00` -> `منتصف الليل`.
6. NEVER alter, delete, or add any placeholder (`[[0]]`, `[[1]]`, `[[C0]]`, `QX0XQ`) or RPG Maker control code (`\n[x]`, `\c[x]`, `\i[x]`, `\ii[x]`, `\iw[x]`, `\ia[x]`, `\is[x]`, `\m[x]`, `\fi`, `\fr`, `\n<...>`, etc.) or technical tokens (`HP, MP, EN, TP, EXP, XP, LVL, ESC, d10, (I)`).
Return ONLY structured JSON matching the schema with the exact same numeric id values.
        """.trimIndent()
    }

    fun buildGlossarySampleObject(scan: GlossaryScanPayload): JSONObject {
        val sampleObj = JSONObject()
        if (scan.actorHints.isNotEmpty()) {
            val actorsArr = JSONArray()
            for (a in scan.actorHints) {
                actorsArr.put(
                    JSONObject()
                        .put("key", "\\n[${a.id}]")
                        .put("name", a.name)
                        .put("profile", a.profile)
                )
            }
            sampleObj.put("actors", actorsArr)
        }
        if (scan.placeNames.isNotEmpty()) {
            sampleObj.put("places", JSONArray(scan.placeNames))
        }
        if (scan.speakerTags.isNotEmpty()) {
            sampleObj.put("speakers", JSONArray(scan.speakerTags))
        }
        if (scan.contextSnippets.isNotEmpty()) {
            sampleObj.put("dialogueSamples", JSONArray(scan.contextSnippets))
        }
        return sampleObj
    }

    fun filterGlossaryForBatch(
        glossary: List<GlossaryEntry>,
        batchItems: List<ExtractedEntry>
    ): List<GlossaryEntry> {
        if (glossary.isEmpty()) return emptyList()
        if (glossary.size <= MAX_GLOSSARY_PROMPT_ITEMS || batchItems.isEmpty()) {
            return glossary.take(MAX_GLOSSARY_PROMPT_ITEMS)
        }
        val combinedLower = buildString {
            for (item in batchItems) {
                append(item.text).append('\n')
                if (!item.speakerContext.isNullOrBlank()) append(item.speakerContext).append('\n')
            }
        }.lowercase()
        val matched = glossary.filter { entry ->
            val key = entry.key.trim()
            val orig = entry.originalName.trim()
            if (key.startsWith("\\n[") || key.startsWith("\\N[")) {
                combinedLower.contains(key.lowercase())
            } else {
                val needle = (orig.ifBlank { key }).lowercase()
                if (needle.isEmpty()) return@filter false
                val prefix = if (needle.first().let { it.isLetterOrDigit() && it.code < 128 || it == '_' }) {
                    """(?<![a-zA-Z0-9_])"""
                } else ""
                val suffix = if (needle.last().let { it.isLetterOrDigit() && it.code < 128 || it == '_' }) {
                    """(?![a-zA-Z0-9_])"""
                } else ""
                Regex("$prefix${Regex.escape(needle)}$suffix").containsMatchIn(combinedLower)
            }
        }
        return matched.take(MAX_GLOSSARY_PROMPT_ITEMS)
    }

    fun formatGlossaryPromptBlock(
        glossary: List<GlossaryEntry>,
        batchItems: List<ExtractedEntry> = emptyList()
    ): String {
        val selected = filterGlossaryForBatch(glossary, batchItems)
        if (selected.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("AUTO-GLOSSARY / TERMINOLOGY DICTIONARY (STRICTLY OBEY THESE EXACT TRANSLATIONS, GENDER, AND hasAl FLAGS — DO NOT TRANSLATE THESE TERMS LITERALLY):\n")
        for (entry in selected) {
            sb.append("- ")
            sb.append(entry.key)
            if (entry.originalName != entry.key) {
                sb.append(" (").append(entry.originalName).append(')')
            }
            sb.append(" => ").append(entry.arabicName)
            sb.append(" | gender=").append(entry.gender.rawValue)
            sb.append(" | hasAl=").append(entry.hasAl)
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }

    private const val MAX_GLOSSARY_PROMPT_ITEMS = 120

    fun extractJsonArrayFromRaw(rawText: String): JSONArray? {
        val cleaned = stripOptionalCodeFences(rawText)
        if (cleaned.isEmpty()) return null
        return try {
            when {
                cleaned.startsWith("[") -> JSONArray(cleaned)
                cleaned.startsWith("{") -> {
                    val obj = JSONObject(cleaned)
                    obj.optJSONArray("items")
                        ?: obj.optJSONArray("entries")
                        ?: obj.optJSONArray("glossary")
                        ?: obj.optJSONArray("translations")
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    fun parseGlossaryArray(rawText: String): List<GlossaryEntry> {
        val arr = extractJsonArrayFromRaw(rawText) ?: return emptyList()
        return buildList {
            val seen = mutableSetOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val key = obj.optString("key").trim()
                val originalName = obj.optString("originalName").trim()
                val arabicName = obj.optString("arabicName").trim()
                if (key.isEmpty() || arabicName.isEmpty() || !seen.add(key)) continue
                val hasAl = if (obj.has("hasAl")) obj.optBoolean("hasAl") else arabicName.startsWith("ال")
                add(
                    GlossaryEntry(
                        key = key,
                        originalName = originalName.ifEmpty { key },
                        arabicName = arabicName,
                        gender = GlossaryGender.fromRaw(obj.optString("gender")),
                        hasAl = hasAl
                    )
                )
            }
        }
    }

    fun stripOptionalCodeFences(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("```") && trimmed.endsWith("```")) {
            val firstNewline = trimmed.indexOf('\n')
            if (firstNewline > 0) {
                return trimmed.substring(firstNewline + 1, trimmed.length - 3).trim()
            }
        }
        return trimmed
    }

    fun parseRetryAfterMs(headerValue: String?): Long? {
        val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val seconds = raw.toLongOrNull()
        if (seconds != null && seconds >= 0L) {
            return (seconds * 1_000L).coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS)
        }
        return try {
            val httpDate = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("GMT")
            }
            val targetTime = httpDate.parse(raw)?.time ?: return null
            val delta = targetTime - System.currentTimeMillis()
            if (delta > 0L) delta.coerceIn(MIN_RETRY_AFTER_MS, MAX_BACKOFF_MS) else null
        } catch (_: Exception) {
            null
        }
    }

    const val MAX_AUXILIARY_MODELS = 3
    const val MAX_TRANSLATION_MODELS = 5

    fun extractApiErrorMessage(bodyText: String): String {
        return try {
            val root = JSONObject(bodyText)
            root.optJSONObject("error")?.optString("message").orEmpty().take(260)
        } catch (_: Exception) {
            ""
        }
    }

    fun extractApiErrorCode(bodyText: String): String {
        return try {
            val root = JSONObject(bodyText)
            val err = root.optJSONObject("error") ?: return ""
            err.optString("code").ifBlank { err.optString("type") }
        } catch (_: Exception) {
            ""
        }
    }

    fun extractApiErrorStatus(bodyText: String): String {
        return try {
            val root = JSONObject(bodyText)
            root.optJSONObject("error")?.optString("status").orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    fun isOpenAiBillingExhausted(errCode: String, detail: String): Boolean {
        val code = errCode.lowercase()
        val msg = detail.lowercase()
        if (code == "insufficient_quota" ||
            code == "billing_hard_limit_reached" ||
            code == "credit_balance_exhausted" ||
            code == "account_deactivated"
        ) {
            return true
        }
        return "exceeded your current quota" in msg ||
            "no credits remaining" in msg ||
            "no credits" in msg ||
            "add credits" in msg ||
            "credit balance" in msg ||
            "billing details" in msg ||
            "check your plan and billing" in msg
    }

    fun isGeminiQuotaExhausted(status: String, detail: String): Boolean {
        val st = status.lowercase()
        val msg = detail.lowercase()
        // Never misclassify transient per-minute rate limits as exhausted billing/daily quota
        if ("perminute" in msg || "per minute" in msg || "per_minute" in msg) {
            return false
        }
        val mentionsBillingOrZero = "limit: 0" in msg ||
            "limit:0" in msg ||
            "billing" in msg ||
            "check your plan" in msg ||
            "perday" in msg ||
            "per day" in msg ||
            "requests per day" in msg ||
            "daily quota" in msg
        return mentionsBillingOrZero && (st.isEmpty() || st == "resource_exhausted" || "quota" in msg || "exceeded" in msg)
    }

    data class HttpTriple(
        val code: Int,
        val body: String,
        val retryAfter: String?
    )

    suspend fun awaitCall(call: Call): HttpTriple =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val body = try {
                            res.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                HttpTriple(
                                    code = res.code,
                                    body = body,
                                    retryAfter = res.header("Retry-After")
                                )
                            )
                        }
                    }
                }
            })
        }
}
