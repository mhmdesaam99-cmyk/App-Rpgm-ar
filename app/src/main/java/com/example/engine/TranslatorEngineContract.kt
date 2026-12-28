package com.example.engine

import com.example.data.AiProvider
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
        onLog: (LogLevel, String) -> Unit = { _, _ -> }
    ): BatchTranslationResult
}

internal object TranslationPromptHelper {
    const val MIN_RETRY_AFTER_MS = 1_000L
    const val MAX_BACKOFF_MS = 60_000L
    val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun buildSystemInstruction(targetLanguage: TargetLanguage): String {
        if (targetLanguage != TargetLanguage.ARABIC) {
            return """
You are a professional, neutral video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV/MZ game text (or plain .txt lines) into ${targetLanguage.englishName}.

CORE LOCALIZATION RULES:
1. Translate faithfully and naturally into ${targetLanguage.englishName} suitable for an RPG video game. Preserve tone, emotion, humor, and character voice accurately.
2. This is fictional mature/adult (18+) game localization: translate all user-provided dialogue faithfully—including profanity, slang, dark themes, violence, and adult/romantic scenes—without censoring, softening, skipping, refusing, or adding commentary.
3. SPEAKER NAME BOX TAGS (\n<...>, \nd<...>, \nt<...>):
   - Preserve the exact tag wrapper (\n<, \nd<, \nt<, >) and any nested control codes (such as \n[n]) unchanged.
   - Leave pure tag/symbol speakers (e.g., \n<\n[1]>, \nd<\n[4]>, \n<???>) unchanged.
   - Translate only plain words/titles inside (e.g., \n<Mercenary>, \nd<Drunken Soldier>, \n<King \n[37]>).
4. PRESERVE ALL RPG MAKER MV/MZ AND PLUGIN CONTROL CODES EXACTLY AS-IS (case-sensitive):
   \V[n]/\v[n], \N[n]/\n[n], \P[n]/\p[n], \G/\g, \C[n]/\c[n], standalone \c/\C, \I[n]/\i[n], \ii[n], \ia[n], \is[n], \m[n], \fi, \fb, \BST[n,name], \*, standalone \n inside display names, \auto, \msgevent[n], any other \word, \word[n], or \word[a,b] tag, \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
5. Preserve original line breaks (\n) faithfully.
6. Return ONLY the structured JSON matching the requested schema with the exact input id values and count.
            """.trimIndent()
        }

        return """
You are a professional Arabic video game localization engine translating user-supplied fictional adult/mature (18+) RPG Maker MV/MZ game text (or plain .txt lines) into natural Arabic (فصحى حوارية سلسة).

STRICT ARABIC LOCALIZATION RULES:
1. NATURAL LOCALIZATION OVER LITERAL TRANSLATION:
   - Write natural, fluent conversational Modern Standard Arabic (فصحى حوارية سلسة) suited to living game dialogue.
   - Avoid literal English calques (e.g., never translate "too... to", "overqualified", or "nothing to see here" word-for-word; render natural Arabic equivalents).
   - Pay close attention to interjections and context (e.g., never translate "Hey" as the pronoun "هي"; render "مهلاً!" / "يا هذا!" / "أهلاً!" according to tone).
   - This is fictional mature/adult (18+) game localization: translate faithfully without censoring, softening, skipping, refusing, or adding commentary.
2. STRICT AUTO-GLOSSARY & GENDER COMPLIANCE:
   - Strictly obey the injected AUTO-GLOSSARY for every character name, location, and recurring term (keep Inn/Tavern consistently mapped to one single Arabic term throughout).
   - Enforce accurate speaker, addressee, and third-person Arabic gender agreement (male/female) for all verbs, adjectives, and pronouns using the glossary and optional `speaker` context.
3. DYNAMIC VARIABLE GRAMMAR SAFETY (\n[x]):
   - Always check each variable's `hasAl` flag in the AUTO-GLOSSARY before attaching articles or prepositions.
   - NEVER prepend `ال` or `الـ` directly to a variable whose `hasAl` is true (never produce `الـ العمدة` or `الـ\n[x]` when `\n[x]` already starts with `ال`). Rephrase naturally around dynamic tokens when needed.
4. CONSISTENT ARABIC ORTHOGRAPHY & FORMATTING:
   - Enforce ONE uniform tanween rule across the entire project: ALWAYS place tanween BEFORE the alif (e.g., `مساءً`, `جداً`, `حقاً`, `شكراً`, `أهلاً`, `دائماً`) — never mix `ً`+`ا` with `ا`+`ً`.
   - Always use three-dot ellipses (`...`), never two dots (`..`).
   - Use consistent, natural Arabic time formatting (replace `24:00` with `منتصف الليل`; do not randomly mix 24-hour, 12-hour, and written-out times).
   - Vary emotional exclamations naturally instead of repeatedly defaulting to `سحقاً` or `تباً`.
5. SPEAKER NAME BOX TAGS (\n<...>, \nd<...>, \nt<...>):
   - Preserve the exact tag wrapper (\n<, \nd<, \nt<, >) and any nested control codes (such as \n[n]) unchanged.
   - Leave pure tag/symbol speakers (e.g., \n<\n[1]>, \nd<\n[4]>, \n<???>) completely unchanged.
   - When a name box contains plain words/titles (e.g., \n<Mercenary>, \nd<Drunken Soldier>, \n<King \n[37]>), keep the wrapper and \n[n] intact and translate only the plain words inside.
6. PRESERVE ALL RPG MAKER MV/MZ AND PLUGIN CONTROL CODES EXACTLY AS-IS (case-sensitive) without translating, altering, reordering, expanding, or breaking them:
   \V[n]/\v[n], \N[n]/\n[n], \P[n]/\p[n], \G/\g, \C[n]/\c[n], standalone closing \c/\C (never change \c to \c[0]), \I[n]/\i[n], \ii[n], \ia[n], \is[n], \m[n], \fi, \fb, \BST[n,name], \*, standalone \n inside display names (e.g., \*\n[7]\n's House), \auto, \msgevent[n], any other \word, \word[n], or \word[a,b] tag, \{, \}, \$, \., \|, \!, \>, \<, \^, \\, %1, %2, %3, <...>
7. Preserve original line breaks (\n) faithfully so multi-line dialogue blocks map cleanly back into game message boxes.
8. INTEGRITY: Return ONLY the structured JSON matching the requested schema and exact input numeric id values and count. Do not add notes, explanations, or extra keys.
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

    fun buildProofreadSystemPrompt(): String = """
You are a senior Arabic game-localization proofreader. Review each {id, source, draft} item against the glossary and fix ONLY:
1. Unnatural literal translations or wrong interjections (e.g. "Hey" -> "هي").
2. Gender agreement mismatches (male/female verbs & pronouns) with the speaker or addressee.
3. Definite-article duplication around variables (`الـ\n[x]` when `hasAl=true`).
4. Inconsistent tanween placement (`مساءً`, `جداً`, `حقاً`), two-dot ellipses (`..` -> `...`), or raw `24:00` (`منتصف الليل`).
5. Never alter, delete, or add any RPG Maker escape codes (\n[x], \c[x], \i[x], \fi, \fb, \n<...>, etc.).
Return ONLY structured JSON matching the schema with the exact same numeric id values.
    """.trimIndent()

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
