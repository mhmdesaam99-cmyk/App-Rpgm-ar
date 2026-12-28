package com.example.engine

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.data.LocalAiRunMode
import com.example.data.LocalAiServerStatus
import com.example.data.LogLevel
import com.example.data.RamPerformanceProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.nehuatl.llamacpp.LlamaAndroid
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

interface LocalAiCompletionRuntime {
    val runMode: LocalAiRunMode
    suspend fun ensureReady(onLog: (LogLevel, String) -> Unit = { _, _ -> })
    suspend fun complete(userPrompt: String, maxTokens: Int): String
    suspend fun checkHealth(): LocalAiServerStatus
    fun release()
}

/**
 * Shared generation parameters recommended for Tencent Hy-MT2-1.8B.
 */
object HyMt2InferenceConfig {
    const val TEMPERATURE: Double = 0.7
    const val TOP_P: Double = 0.6
    const val TOP_K: Int = 20
    const val REPEAT_PENALTY: Double = 1.05
    val STOP_STRINGS: List<String> = listOf(
        "<|im_end|>",
        "<|endoftext|>",
        "<end_of_turn>",
        "<|eot_id|>",
        "</s>"
    )

    fun cleanModelOutput(raw: String): String {
        var text = raw.trim()
        for (stop in STOP_STRINGS) {
            val idx = text.indexOf(stop)
            if (idx >= 0) {
                text = text.substring(0, idx)
            }
        }
        return text.trim()
    }
}

/**
 * Embedded on-device runtime backed by `io.github.ljcamargo:llamacpp-kotlin` (`org.nehuatl.llamacpp`),
 * which bundles `llama.cpp` native libraries including `hunyuan-dense` architecture support.
 */
class EmbeddedLlamaRuntime(
    private val context: Context,
    private val modelPathProvider: () -> String?,
    private val ramProfileProvider: () -> RamPerformanceProfile,
    private val onLoadedChanged: (Boolean) -> Unit = {}
) : LocalAiCompletionRuntime {

    override val runMode: LocalAiRunMode = LocalAiRunMode.EMBEDDED

    private val mutex = Mutex()
    private val appContext = context.applicationContext

    @Volatile
    private var llamaAndroid: LlamaAndroid? = null

    @Volatile
    private var contextId: Int? = null

    @Volatile
    private var loadedModelPath: String? = null

    @Volatile
    private var loadedCtxLength: Int = 0

    override suspend fun ensureReady(onLog: (LogLevel, String) -> Unit) = mutex.withLock {
        val modelPath = modelPathProvider()?.trim().orEmpty()
        if (modelPath.isEmpty()) {
            throw FatalTranslationException(
                "لم يتم استيراد ملف نموذج GGUF بعد. افتح إعدادات «AI محلي» لاستيراد ملف .gguf أو .zip."
            )
        }
        val file = File(modelPath)
        if (!file.exists() || !file.isFile) {
            throw FatalTranslationException(
                "ملف النموذج غير موجود في التخزين الداخلي. أعد استيراد ملف .gguf أو .zip من إعدادات «AI محلي»."
            )
        }
        val profile = ramProfileProvider()
        if (contextId != null && loadedModelPath == file.absolutePath && loadedCtxLength == profile.contextLength) {
            return@withLock
        }

        releaseLocked()

        val header = GgufHeaderReader.readFromFile(file).getOrElse { err ->
            throw FatalTranslationException(
                "تعذر قراءة ترويسة ملف النموذج: ${err.message ?: "تنسيق غير صالح"}"
            )
        }

        onLog(
            LogLevel.INFO,
            "جاري تحميل ${file.name} (معمارية: ${header.architecture} · وضع: ${profile.tier.arabicLabel} · ${profile.numThreads} خيوط · سياق ${profile.contextLength})…"
        )

        withContext(Dispatchers.IO) {
            try {
                val engine = llamaAndroid ?: LlamaAndroid(appContext.contentResolver).also { llamaAndroid = it }
                val params = mapOf<String, Any>(
                    "model" to Uri.fromFile(file).toString(),
                    "n_ctx" to profile.contextLength,
                    "n_batch" to profile.batchSize,
                    "n_threads" to profile.numThreads,
                    "n_gpu_layers" to 0,
                    "use_mmap" to profile.useMmap,
                    "use_mlock" to false,
                    "embedding" to false
                )
                val result = engine.startEngine(params) { /* partial streaming disabled for batch reliability */ }
                val newId = (result?.get("contextId") as? Number)?.toInt()
                    ?: throw IllegalStateException("لم يُعد المحرك معرف سياق صالح.")
                contextId = newId
                loadedModelPath = file.absolutePath
                loadedCtxLength = profile.contextLength
                onLoadedChanged(true)
                onLog(LogLevel.INFO, "تم تحميل النموذج المدمج بنجاح وهو جاهز للترجمة أوفلاين.")
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Native llama.cpp library failed to load", e)
                releaseLocked()
                throw FatalTranslationException(
                    "تعذر تحميل المكتبة الأصلية لـ llama.cpp على هذا المعالج. بدّل إلى وضع «خادم محلي (Termux)» داخل إعدادات AI محلي."
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to load GGUF model embedded", e)
                releaseLocked()
                val detail = e.message?.take(180).orEmpty()
                val archHint = if (detail.contains("architecture", ignoreCase = true) ||
                    !header.isKnownSupported
                ) {
                    " المعمارية (${header.architecture}) قد تتطلب إصداراً أحدث من llama.cpp — استخدم وضع «خادم محلي (Termux llama-server)» داخل إعدادات AI محلي."
                } else {
                    ""
                }
                throw FatalTranslationException(
                    "تعذر تحميل النموذج داخل التطبيق ($detail).$archHint"
                )
            }
        }
    }

    override suspend fun complete(userPrompt: String, maxTokens: Int): String = mutex.withLock {
        val id = contextId ?: throw FatalTranslationException("النموذج المدمج غير محمّل في الذاكرة.")
        val engine = llamaAndroid ?: throw FatalTranslationException("محرك llama.cpp غير مهيأ.")
        val profile = ramProfileProvider()

        return@withLock withContext(Dispatchers.IO) {
            val formattedPrompt = try {
                val messages = listOf(
                    mapOf("role" to "user", "content" to userPrompt)
                )
                val formatted = engine.getFormattedChat(id, messages, "").firstOrNull().orEmpty()
                formatted.ifBlank { userPrompt }
            } catch (_: Exception) {
                userPrompt
            }

            val completionParams = mapOf<String, Any>(
                "prompt" to formattedPrompt,
                "temperature" to HyMt2InferenceConfig.TEMPERATURE,
                "top_p" to HyMt2InferenceConfig.TOP_P,
                "top_k" to HyMt2InferenceConfig.TOP_K,
                "penalty_repeat" to HyMt2InferenceConfig.REPEAT_PENALTY,
                "n_threads" to profile.numThreads,
                "n_predict" to maxTokens.coerceIn(32, 1024),
                "stop" to HyMt2InferenceConfig.STOP_STRINGS,
                "emit_partial_completion" to false
            )

            try {
                val response = engine.launchCompletion(id, completionParams)
                val err = response?.get("error") as? String
                if (!err.isNullOrBlank()) {
                    throw IOException(err)
                }
                val rawText = (response?.get("text") as? String)
                    ?: (response?.get("content") as? String)
                    ?: ""
                HyMt2InferenceConfig.cleanModelOutput(rawText)
            } catch (e: FatalTranslationException) {
                throw e
            } catch (e: Exception) {
                throw IOException("فشل التوليد في النموذج المدمج: ${e.message ?: "خطأ غير معروف"}", e)
            }
        }
    }

    override suspend fun checkHealth(): LocalAiServerStatus {
        val path = modelPathProvider()
        val file = if (!path.isNullOrBlank()) File(path) else null
        return if (file != null && file.exists()) {
            LocalAiServerStatus.Connected(file.absolutePath, file.name)
        } else {
            LocalAiServerStatus.Error("لم يتم استيراد ملف GGUF بعد.")
        }
    }

    override fun release() {
        val id = contextId
        val engine = llamaAndroid
        contextId = null
        loadedModelPath = null
        loadedCtxLength = 0
        onLoadedChanged(false)
        if (id != null && engine != null) {
            try {
                engine.releaseContext(id)
            } catch (_: Exception) {
                // Ignore native teardown races
            }
        }
    }

    private fun releaseLocked() {
        val id = contextId
        val engine = llamaAndroid
        contextId = null
        loadedModelPath = null
        loadedCtxLength = 0
        onLoadedChanged(false)
        if (id != null && engine != null) {
            try {
                engine.releaseContext(id)
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "EmbeddedLlamaRuntime"
    }
}

/**
 * Local HTTP runtime connecting to an OpenAI-compatible `llama-server` instance
 * (e.g. running inside Termux on `http://127.0.0.1:8080`). Requires zero API key.
 */
class LocalServerLlamaRuntime(
    private val serverUrlProvider: () -> String,
    private val client: OkHttpClient = defaultServerHttpClient(),
    private val healthClient: OkHttpClient = defaultHealthHttpClient()
) : LocalAiCompletionRuntime {

    override val runMode: LocalAiRunMode = LocalAiRunMode.LOCAL_SERVER

    override suspend fun ensureReady(onLog: (LogLevel, String) -> Unit) {
        val status = checkHealth()
        when (status) {
            is LocalAiServerStatus.Connected -> {
                onLog(LogLevel.INFO, "تم الاتصال بالخادم المحلي: ${status.serverUrl} (${status.modelName}).")
            }
            is LocalAiServerStatus.Error -> {
                throw FatalTranslationException(status.message)
            }
            else -> Unit
        }
    }

    override suspend fun complete(userPrompt: String, maxTokens: Int): String {
        val baseUrl = normalizeServerUrl(serverUrlProvider())
        val endpoint = "$baseUrl/v1/chat/completions"

        val messagesArr = JSONArray().put(
            JSONObject()
                .put("role", "user")
                .put("content", userPrompt)
        )
        val payload = JSONObject()
            .put("messages", messagesArr)
            .put("temperature", HyMt2InferenceConfig.TEMPERATURE)
            .put("top_p", HyMt2InferenceConfig.TOP_P)
            .put("top_k", HyMt2InferenceConfig.TOP_K)
            .put("repeat_penalty", HyMt2InferenceConfig.REPEAT_PENALTY)
            .put("max_tokens", maxTokens.coerceIn(32, 1024))
            .put("stream", false)
            .put("stop", JSONArray(HyMt2InferenceConfig.STOP_STRINGS))

        val request = Request.Builder()
            .url(endpoint)
            .post(payload.toString().toRequestBody(TranslationPromptHelper.JSON_MEDIA_TYPE))
            .build()

        val response = try {
            TranslationPromptHelper.awaitCall(client.newCall(request))
        } catch (e: IOException) {
            val detail = e.message?.take(140)?.let { " ($it)" }.orEmpty()
            throw FatalTranslationException(
                "تعذر الاتصال بالخادم المحلي ($baseUrl)$detail. تأكد من تشغيل llama-server في Termux وأن الرابط صحيح."
            )
        }

        if (response.code !in 200..299) {
            val detail = TranslationPromptHelper.extractApiErrorMessage(response.body)
                .ifBlank { response.body.take(180) }
            throw FatalTranslationException(
                "أعاد الخادم المحلي خطأ (${response.code}): $detail"
            )
        }

        val parsed = parseChatCompletionText(response.body)
            ?: throw IOException("استجابة غير متوقعة من الخادم المحلي.")
        return HyMt2InferenceConfig.cleanModelOutput(parsed)
    }

    override suspend fun checkHealth(): LocalAiServerStatus {
        val baseUrl = normalizeServerUrl(serverUrlProvider())
        if (baseUrl.isBlank()) {
            return LocalAiServerStatus.Error("أدخل رابط الخادم المحلي مثل http://127.0.0.1:8080.")
        }

        return try {
            val modelsReq = Request.Builder().url("$baseUrl/v1/models").get().build()
            val modelsRes = TranslationPromptHelper.awaitCall(healthClient.newCall(modelsReq))
            if (modelsRes.code in 200..299) {
                val modelName = parseFirstModelName(modelsRes.body) ?: "llama-server"
                return LocalAiServerStatus.Connected(baseUrl, modelName)
            }
            if (modelsRes.code == 503) {
                return LocalAiServerStatus.Error(
                    "الخادم المحلي يعمل لكن النموذج لا يزال قيد التحميل (HTTP 503). انتظر لحظة ثم أعد الفحص."
                )
            }

            val healthReq = Request.Builder().url("$baseUrl/health").get().build()
            val healthRes = TranslationPromptHelper.awaitCall(healthClient.newCall(healthReq))
            when {
                healthRes.code in 200..299 ->
                    LocalAiServerStatus.Connected(baseUrl, "llama-server (جاهز)")
                healthRes.code == 503 ->
                    LocalAiServerStatus.Error(
                        "الخادم المحلي يعمل لكن النموذج لا يزال قيد التحميل (HTTP 503). انتظر لحظة ثم أعد الفحص."
                    )
                else ->
                    LocalAiServerStatus.Error(
                        "الخادم المحلي استجاب برمز ${healthRes.code}. تأكد أن النموذج أنهى التحميل."
                    )
            }
        } catch (e: IOException) {
            val detail = e.message?.take(120)?.let { " ($it)" }.orEmpty()
            LocalAiServerStatus.Error(
                "لا يمكن الوصول إلى $baseUrl$detail — شغّل llama-server داخل Termux أولاً ثم أعد الفحص."
            )
        } catch (e: Exception) {
            LocalAiServerStatus.Error("فشل فحص الخادم المحلي: ${e.message ?: "خطأ غير معروف"}")
        }
    }

    override fun release() {
        // Stateless HTTP client; no persistent native memory to release
    }

    companion object {
        fun normalizeServerUrl(raw: String): String {
            var url = raw.trim().trimEnd('/')
            if (url.isEmpty()) return ""
            if (!url.startsWith("http://", ignoreCase = true) &&
                !url.startsWith("https://", ignoreCase = true)
            ) {
                url = "http://$url"
            }
            return url
        }

        fun parseFirstModelName(body: String): String? {
            return try {
                val root = JSONObject(body)
                val data = root.optJSONArray("data")
                val first = data?.optJSONObject(0)
                first?.optString("id")?.takeIf { it.isNotBlank() }
                    ?: root.optJSONArray("models")?.optJSONObject(0)?.optString("name")?.takeIf { it.isNotBlank() }
            } catch (_: Exception) {
                null
            }
        }

        fun parseChatCompletionText(body: String): String? {
            return try {
                val root = JSONObject(body)
                val choices = root.optJSONArray("choices") ?: return null
                val first = choices.optJSONObject(0) ?: return null
                first.optJSONObject("message")?.optString("content")
                    ?: first.optString("text").takeIf { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        }

        private fun defaultServerHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        private fun defaultHealthHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }
}
