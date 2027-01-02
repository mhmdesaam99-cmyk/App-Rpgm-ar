package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.AiProvider
import com.example.data.ExtractedEntry
import com.example.data.FileCheckpoint
import com.example.data.FileStatus
import com.example.data.GlossaryEntry
import com.example.data.LogLevel
import com.example.data.ParseResult
import com.example.data.SecureApiKeyStore
import com.example.data.TargetLanguage
import com.example.engine.FatalTranslationException
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.PlainTextParser
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
import com.example.engine.TranslatorApiEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import kotlin.coroutines.resume

/**
 * Android Foreground Service (type = dataSync) running the automatic localization pipeline:
 * 1. Model discovery (or honoring user-selected manual model)
 * 2. Automatic zero-input Pre-Pass Auto-Glossary & gender detection
 * 3. Per-file context-aware batched translation with deduplication & escape-code validation
 * 4. Optional second-pass Arabic proofreading
 * 5. Atomic per-batch checkpoints & optional SAF auto-save
 */
class TranslationForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var wakeHeartbeatJob: Job? = null
    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(NotificationManager::class.java)
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PAUSE -> {
                handlePauseAndStop()
                return START_NOT_STICKY
            }

            ACTION_RETRY_SINGLE -> {
                val targetPath = intent.getStringExtra(EXTRA_FILE_PATH)
                promoteToForeground(buildStartingNotification())
                startTranslationLoop(retryTargetPath = targetPath)
                return START_REDELIVER_INTENT
            }

            ACTION_START_ALL, null -> {
                promoteToForeground(buildStartingNotification())
                startTranslationLoop(retryTargetPath = null)
                return START_REDELIVER_INTENT
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep running in the foreground when the user leaves or swipes the app from Recents.
        if (activeJob?.isActive == true) {
            Log.i(TAG, "Task removed while translation is active; keeping foreground service alive.")
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground service timeout reached; pausing safely")
        AppRuntime.appendLog(LogLevel.WARN, "الخدمة", "تم إيقاف الترجمة مؤقتاً لحماية التقدم (حد التشغيل بالخلفية).")
        AppRuntime.emitMessage("تم إيقاف الترجمة مؤقتاً لحماية التقدم (حد التشغيل بالخلفية).")
        handlePauseAndStop()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopWakeHeartbeat()
        activeJob?.cancel()
        serviceScope.cancel()
        releaseBackgroundLocks()
        AppRuntime.releaseLocalAiRuntime()
        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = false,
                isSplittingFallback = false,
                isBuildingGlossary = false,
                isProofreading = false,
                activeFilePath = null,
                rateLimitWaitSeconds = null
            )
        }
        super.onDestroy()
    }

    private fun handlePauseAndStop() {
        stopWakeHeartbeat()
        activeJob?.cancel()
        activeJob = null
        releaseBackgroundLocks()
        AppRuntime.releaseLocalAiRuntime()
        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = false,
                isPaused = true,
                isSplittingFallback = false,
                isBuildingGlossary = false,
                isProofreading = false,
                activeFilePath = null,
                rateLimitWaitSeconds = null
            )
        }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startTranslationLoop(retryTargetPath: String?) {
        if (activeJob?.isActive == true) return

        val repository = AppRuntime.getRepository(applicationContext)
        AppRuntime.getLocalQualityRepository(applicationContext)
        val apiKeyStore = AppRuntime.getApiKeyStore(applicationContext)
        val provider = apiKeyStore.getActiveProvider()
        val engine = AppRuntime.engineFor(provider, applicationContext)

        val apiKey = apiKeyStore.getApiKey(provider)
        if (provider.requiresApiKey && apiKey.isBlank()) {
            AppRuntime.emitMessage(getString(R.string.api_key_required_error_fmt, provider.displayName))
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        if (provider == AiProvider.LOCAL) {
            AppRuntime.resetLocalStats()
        }
        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = true,
                isPaused = false,
                isBuildingGlossary = false,
                isProofreading = false,
                activeProvider = provider,
                rateLimitWaitSeconds = null
            )
        }

        if (apiKeyStore.isKeepAwakeInBackground()) {
            acquireOrRenewBackgroundLocks(needWifi = provider != AiProvider.LOCAL)
            AppRuntime.appendLog(
                LogLevel.INFO,
                "الخلفية",
                "تم تفعيل منع السكون (WakeLock) وإعادة المحاولة التلقائية لاستمرار الترجمة في الخلفية."
            )
        } else {
            releaseBackgroundLocks()
        }
        startWakeHeartbeat(apiKeyStore, needWifi = provider != AiProvider.LOCAL)

        activeJob = serviceScope.launch {
            try {
                // 1. Model discovery (respects manual dropdown selection when autoMode is OFF)
                val rankedResult = withTransientNetworkRetry(
                    label = provider.shortBadge,
                    allowRetry = provider != AiProvider.LOCAL && provider != AiProvider.LOCAL_AI,
                    onWaiting = { waitSec ->
                        AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = waitSec) }
                        updateWaitingNetworkNotification(provider.displayName, waitSec)
                    }
                ) {
                    engine.fetchRankedModels(apiKey)
                }
                AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = null) }
                val discoveredChain = (rankedResult.models + engine.defaultModelChain).distinct()
                val autoMode = apiKeyStore.isAutoModelEnabled(provider)
                val primaryModel = when {
                    provider == AiProvider.LOCAL_AI ->
                        com.example.engine.LocalAiTranslatorEngine.modelIdFor(apiKeyStore.getLocalAiRunMode())
                    autoMode -> rankedResult.models.firstOrNull() ?: SecureApiKeyStore.defaultModelFor(provider)
                    else -> apiKeyStore.getSelectedModel(provider)
                }
                val fallbackModels = discoveredChain.filter { it != primaryModel }
                var activeModelId = primaryModel

                apiKeyStore.saveSelectedModel(provider, primaryModel, autoMode && rankedResult.isFallback)
                AppRuntime.updateSnapshot {
                    it.copy(
                        activeProvider = provider,
                        selectedModel = primaryModel,
                        isModelFallback = autoMode && rankedResult.isFallback,
                        autoModelEnabled = autoMode,
                        availableModels = discoveredChain
                    )
                }
                AppRuntime.appendLog(
                    LogLevel.INFO,
                    provider.shortBadge,
                    when {
                        provider == AiProvider.LOCAL_AI -> {
                            val mode = apiKeyStore.getLocalAiRunMode()
                            if (mode == com.example.data.LocalAiRunMode.EMBEDDED) {
                                "وضع AI محلي (مدمج داخل التطبيق) — النموذج وحده مع حماية أكواد RPG Maker فقط."
                            } else {
                                "وضع AI محلي (خادم محلي: ${apiKeyStore.getLocalAiServerUrl()}) — النموذج وحده مع حماية أكواد RPG Maker فقط."
                            }
                        }
                        provider == AiProvider.LOCAL ->
                            if (primaryModel == com.example.engine.LocalTranslatorEngine.MODE_DICT_ONLY) {
                                "الوضع المحلي المستقل: المعجم المحلي فقط (بدون نت وبدون تحميل)."
                            } else {
                                "الوضع المحلي المستقل: ML Kit على الجهاز (المصدر: ${apiKeyStore.getLocalSourceLanguage().uppercase()})."
                            }
                        autoMode -> "النموذج المختار تلقائياً: $primaryModel"
                        else -> "النموذج المختار يدوياً: $primaryModel"
                    }
                )

                val meta = repository.getSessionMeta()
                val targetLanguage = TargetLanguage.fromCode(meta?.targetLanguage ?: TargetLanguage.ARABIC.code)
                val queue = repository.getAllFiles()

                // 2. Build active queue first so Auto-Glossary only runs when actually needed
                val orderedQueue = if (!retryTargetPath.isNullOrBlank()) {
                    val target = queue.firstOrNull { it.filePath == retryTargetPath }
                    listOfNotNull(target)
                } else {
                    queue.filter { it.isSelected }
                }
                val hasJsonInQueue = orderedQueue.any { it.isJson && FileStatus.fromRaw(it.status) != FileStatus.ERROR }
                val shouldBuildGlossary = provider.requiresApiKey &&
                    apiKeyStore.isAutoGlossaryEnabled(provider) &&
                    hasJsonInQueue &&
                    targetLanguage == TargetLanguage.ARABIC

                // Optional automatic Pre-Pass Auto-Glossary (AI API + RPG Maker JSON only; never for LOCAL_AI/LOCAL/STANDARD/.txt!)
                var glossary: List<GlossaryEntry> = if (provider == AiProvider.LOCAL_AI) emptyList() else repository.readGlossary()
                if (provider != AiProvider.LOCAL_AI && glossary.isEmpty() && shouldBuildGlossary) {
                    val jsonCandidates = queue.filter { it.isJson && FileStatus.fromRaw(it.status) != FileStatus.ERROR }
                        .filter {
                            val base = RpgmJsonParser.normalizeBaseName(it.fileName)
                            base == "actors" || base == "mapinfos" || base == "map"
                        }
                        .take(16)
                    if (jsonCandidates.isNotEmpty()) {
                        AppRuntime.updateSnapshot { it.copy(isBuildingGlossary = true) }
                        AppRuntime.appendLog(
                            LogLevel.INFO,
                            "القاموس التلقائي",
                            "جاري فحص ${jsonCandidates.size} ملفات لاستخراج الشخصيات والأماكن والنوع الاجتماعي تلقائياً…"
                        )
                        val filePairs = jsonCandidates.map { entity ->
                            entity.fileName to repository.readOriginalText(entity.originalFileRef)
                        }
                        val scanPayload = withContext(Dispatchers.Default) {
                            RpgmJsonParser.collectGlossarySamples(filePairs)
                        }
                        if (!scanPayload.isEmpty()) {
                            try {
                                glossary = withTransientNetworkRetry(
                                    label = "القاموس التلقائي",
                                    allowRetry = true,
                                    onWaiting = { waitSec ->
                                        AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = waitSec) }
                                        updateWaitingNetworkNotification("القاموس التلقائي", waitSec)
                                    }
                                ) {
                                    engine.generateAutoGlossary(
                                        apiKey = apiKey,
                                        targetLanguage = targetLanguage,
                                        scanPayload = scanPayload,
                                        modelChain = listOf(activeModelId) + fallbackModels,
                                        onLog = { lvl, msg -> AppRuntime.appendLog(lvl, "القاموس التلقائي", msg) }
                                    )
                                }
                                AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = null) }
                                if (glossary.isNotEmpty()) {
                                    repository.saveGlossary(glossary)
                                    AppRuntime.emitMessage(getString(R.string.glossary_built_toast_fmt, glossary.size))
                                }
                            } catch (e: FatalTranslationException) {
                                val msg = e.message ?: "توقف بناء القاموس التلقائي بسبب خطأ في المفتاح أو الرصيد."
                                AppRuntime.appendLog(LogLevel.ERROR, provider.shortBadge, msg)
                                AppRuntime.emitMessage(msg)
                                return@launch
                            }
                        }
                        AppRuntime.updateSnapshot { it.copy(isBuildingGlossary = false) }
                    }
                } else if (glossary.isEmpty() && orderedQueue.isNotEmpty()) {
                    val skipReason = when {
                        provider == AiProvider.LOCAL_AI -> "تخطي القاموس التلقائي وأدوات الجودة (AI محلي يعمل بالنموذج وحده مع حماية الأكواد فقط)."
                        provider == AiProvider.LOCAL -> "تخطي القاموس التلقائي (المترجم المحلي المستقل يعمل مباشرة بدون ذكاء اصطناعي خارجي)."
                        !provider.requiresApiKey -> "تخطي القاموس التلقائي (الوضع المجاني يستخدم قاموسك اليدوي .txt وقواعد التصحيح البعدي إن وُجدت)."
                        !hasJsonInQueue -> "تخطي القاموس التلقائي لترجمة ملفات TXT مباشرة."
                        !apiKeyStore.isAutoGlossaryEnabled(provider) -> "تم تعطيل بناء القاموس التلقائي من إعدادات ${provider.shortBadge}."
                        else -> null
                    }
                    if (skipReason != null) {
                        AppRuntime.appendLog(LogLevel.INFO, "النظام", skipReason)
                    }
                } else if (provider != AiProvider.LOCAL_AI && glossary.isNotEmpty()) {
                    AppRuntime.appendLog(
                        LogLevel.INFO,
                        "قاموس المصطلحات",
                        "سيتم تطبيق ${glossary.size} مصطلحاً من القاموس المحفوظ أثناء الترجمة."
                    )
                }

                val translatableTotal = orderedQueue.count {
                    val st = FileStatus.fromRaw(it.status)
                    st != FileStatus.SKIPPED
                }.coerceAtLeast(1)

                // Build dynamic speaker/listener gender registry from Actors.json + spec fallback
                val actorsFile = orderedQueue.firstOrNull {
                    !it.isTxt && RpgmJsonParser.normalizeBaseName(it.fileName) == "actors"
                }
                val sessionGenderRegistry = if (actorsFile != null) {
                    val rawActors = runCatching { repository.readOriginalText(actorsFile.originalFileRef) }.getOrNull()
                    com.example.engine.SpeakerGenderDetector.GenderRegistry.fromActorsJson(rawActors)
                } else {
                    com.example.engine.SpeakerGenderDetector.DEFAULT_REGISTRY
                }

                var processedIndex = 0
                for (entity in orderedQueue) {
                    val status = FileStatus.fromRaw(entity.status)
                    val isExplicitRetry = entity.filePath == retryTargetPath
                    if (!isExplicitRetry && (status == FileStatus.COMPLETED || status == FileStatus.SKIPPED)) {
                        continue
                    }

                    processedIndex++
                    if (apiKeyStore.isKeepAwakeInBackground()) {
                        acquireOrRenewBackgroundLocks(needWifi = provider != AiProvider.LOCAL)
                    } else {
                        releaseBackgroundLocks()
                    }
                    val ok = processSingleFile(
                        filePath = entity.filePath,
                        provider = provider,
                        engine = engine,
                        apiKey = apiKey,
                        modelId = activeModelId,
                        fallbackModels = fallbackModels.filter { it != activeModelId },
                        glossary = glossary,
                        genderRegistry = sessionGenderRegistry,
                        overallIndex = processedIndex.coerceAtMost(translatableTotal),
                        overallTotal = translatableTotal,
                        isExplicitRetry = isExplicitRetry,
                        onModelSwitched = { nextModel ->
                            activeModelId = nextModel
                            if (apiKeyStore.isAutoModelEnabled(provider)) {
                                apiKeyStore.saveSelectedModel(provider, nextModel, isFallback = false)
                            }
                            AppRuntime.updateSnapshot {
                                it.copy(selectedModel = nextModel, isModelFallback = false)
                            }
                            AppRuntime.emitMessage(getString(R.string.model_switched_toast, nextModel))
                        }
                    )
                    if (!ok) {
                        break
                    }
                }

                if (retryTargetPath.isNullOrBlank()) {
                    val finalQueue = repository.getAllFiles().filter { it.isSelected }
                    val anyRemaining = finalQueue.any {
                        val st = FileStatus.fromRaw(it.status)
                        st == FileStatus.PENDING || st == FileStatus.ERROR
                    }
                    if (!anyRemaining && finalQueue.isNotEmpty()) {
                        AppRuntime.emitMessage(getString(R.string.status_all_done))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                stopWakeHeartbeat()
                releaseBackgroundLocks()
                AppRuntime.updateSnapshot {
                    it.copy(
                        isRunning = false,
                        isSplittingFallback = false,
                        isBuildingGlossary = false,
                        isProofreading = false,
                        activeFilePath = null,
                        rateLimitWaitSeconds = null
                    )
                }
                ServiceCompat.stopForeground(
                    this@TranslationForegroundService,
                    ServiceCompat.STOP_FOREGROUND_REMOVE
                )
                stopSelf()
            }
        }
    }

    private fun startWakeHeartbeat(apiKeyStore: SecureApiKeyStore, needWifi: Boolean) {
        stopWakeHeartbeat()
        wakeHeartbeatJob = serviceScope.launch {
            while (isActive) {
                delay(WAKE_LOCK_RENEW_INTERVAL_MS)
                if (apiKeyStore.isKeepAwakeInBackground()) {
                    acquireOrRenewBackgroundLocks(needWifi = needWifi)
                } else {
                    releaseBackgroundLocks()
                }
            }
        }
    }

    private fun stopWakeHeartbeat() {
        wakeHeartbeatJob?.cancel()
        wakeHeartbeatJob = null
    }

    private fun acquireOrRenewBackgroundLocks(needWifi: Boolean) {
        runCatching {
            val pm = applicationContext.getSystemService(PowerManager::class.java)
            val wl = wakeLock ?: pm?.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "$packageName:TranslationWakeLock"
            )?.apply { setReferenceCounted(false) }?.also { wakeLock = it }
            // Renewable bounded timeout so translation keeps running reliably without leaking on crash.
            wl?.acquire(WAKE_LOCK_TIMEOUT_MS)
        }.onFailure {
            Log.w(TAG, "Unable to acquire WakeLock", it)
        }

        // Note: On Android 10+ (API 29+), WIFI_MODE_FULL_LOW_LATENCY is automatically disabled
        // whenever the app leaves the foreground or the screen turns off, and holding it triggers
        // aggressive OEM background-drain killers. Only acquire the legacy lock below API 29.
        if (needWifi && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            runCatching {
                val wm = applicationContext.getSystemService(WifiManager::class.java)
                @Suppress("DEPRECATION")
                val wfl = wifiLock ?: wm?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "$packageName:TranslationWifiLock"
                )?.apply { setReferenceCounted(false) }?.also { wifiLock = it }
                if (wfl != null && !wfl.isHeld) {
                    wfl.acquire()
                }
            }.onFailure {
                Log.w(TAG, "Unable to acquire WifiLock", it)
            }
        }
    }

    private fun releaseBackgroundLocks() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }.onFailure {
            Log.w(TAG, "Error releasing WakeLock", it)
        }
        wakeLock = null

        runCatching {
            wifiLock?.let { if (it.isHeld) it.release() }
        }.onFailure {
            Log.w(TAG, "Error releasing WifiLock", it)
        }
        wifiLock = null
    }

    private suspend fun <T> withTransientNetworkRetry(
        label: String,
        allowRetry: Boolean,
        onWaiting: (Long) -> Unit,
        block: suspend () -> T
    ): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!allowRetry || !isTransientNetworkOrServerError(e) || attempt >= MAX_CONSECUTIVE_TRANSIENT_RETRIES) {
                    throw e
                }
                val backoffMs = transientBackoffMs(attempt)
                val waitSec = ((backoffMs + 999L) / 1000L).coerceAtLeast(1L)
                attempt++
                val offline = !isNetworkConnected()
                val statusMsg = if (offline) {
                    "انقطع الاتصال بالإنترنت — بانتظار عودة الشبكة لإكمال الترجمة تلقائياً (محاولة $attempt/$MAX_CONSECUTIVE_TRANSIENT_RETRIES)."
                } else {
                    "تعثر مؤقت في الشبكة أثناء الخلفية — إعادة المحاولة خلال ${waitSec}ث ($attempt/$MAX_CONSECUTIVE_TRANSIENT_RETRIES)."
                }
                AppRuntime.appendLog(LogLevel.WARN, label, statusMsg)
                onWaiting(waitSec)
                if (offline) {
                    waitForNetworkAvailable(backoffMs.coerceAtLeast(OFFLINE_WAIT_SLICE_MS))
                } else {
                    delay(backoffMs)
                }
            }
        }
    }

    private fun isNetworkConnected(): Boolean = runCatching {
        val cm = applicationContext.getSystemService(ConnectivityManager::class.java) ?: return true
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }.getOrDefault(true)

    private suspend fun waitForNetworkAvailable(maxWaitMs: Long) {
        val cm = runCatching {
            applicationContext.getSystemService(ConnectivityManager::class.java)
        }.getOrNull()
        if (cm == null) {
            delay(maxWaitMs)
            return
        }
        withTimeoutOrNull(maxWaitMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                val callback = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(Unit)
                    }
                }
                val registered = runCatching {
                    val req = NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build()
                    cm.registerNetworkCallback(req, callback)
                    true
                }.getOrDefault(false)
                if (!registered) {
                    cont.resume(Unit)
                    return@suspendCancellableCoroutine
                }
                cont.invokeOnCancellation {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                }
                // Re-check immediately after registration to avoid missing an already-restored link.
                if (isNetworkConnected() && cont.isActive) {
                    runCatching { cm.unregisterNetworkCallback(callback) }
                    cont.resume(Unit)
                }
            }
        }
        // Small settle delay so DNS/TLS is ready right after the interface comes back up.
        delay(NETWORK_SETTLE_DELAY_MS)
    }

    private suspend fun processSingleFile(
        filePath: String,
        provider: AiProvider,
        engine: TranslatorApiEngine,
        apiKey: String,
        modelId: String,
        fallbackModels: List<String>,
        glossary: List<GlossaryEntry>,
        genderRegistry: com.example.engine.SpeakerGenderDetector.GenderRegistry = com.example.engine.SpeakerGenderDetector.DEFAULT_REGISTRY,
        overallIndex: Int,
        overallTotal: Int,
        isExplicitRetry: Boolean = false,
        onModelSwitched: (String) -> Unit
    ): Boolean {
        val repository = AppRuntime.getRepository(applicationContext)
        val localQualityRepo = AppRuntime.getLocalQualityRepository(applicationContext)
        val apiKeyStore = AppRuntime.getApiKeyStore(applicationContext)

        // Silent, always-on SaveEditOnline-style Hide Tags:
        // Leading/trailing tags stay verbatim in prefix/suffix, and only inline tags use [[0]].
        val extractionFilter = com.example.data.ExtractionFilterConfig(
            hideTags = true,
            inlinePattern = com.example.data.HideTagInlinePattern.BRACKET_NUM,
            hideDuplicates = true,
            includeScripts = false,
            skipPureTagLines = true,
            skipAlreadyArabic = true,
            fixLineFormatting = true,
            hideNamesAndVars = true,
            hideColorsAndStyles = true,
            hideFlowAndWait = true,
            hideSpeakerTags = true,
            hidePluginAndPlaceholders = true,
            hideNewlineEscapes = true
        )
        val meta = repository.getSessionMeta()
        val targetLanguage = TargetLanguage.fromCode(meta?.targetLanguage ?: TargetLanguage.ARABIC.code)
        val includeScriptSetNames = apiKeyStore.isScriptSetNameEnabled(provider)
        val enableProofreading = provider.requiresApiKey && apiKeyStore.isProofreadingEnabled(provider)
        val batchSize = if (provider == AiProvider.LOCAL_AI) 1 else apiKeyStore.getBatchSize(provider)

        val entity = repository.getFileByPath(filePath) ?: return true
        val originalContent = repository.readOriginalText(entity.originalFileRef)
        val parseResult = withContext(Dispatchers.Default) {
            if (entity.isTxt) {
                PlainTextParser.parseEntries(entity.fileName, originalContent)
            } else {
                RpgmJsonParser.parseEntries(
                    fileName = entity.fileName,
                    rawJson = originalContent,
                    includeScriptSetNames = includeScriptSetNames,
                    genderRegistry = genderRegistry
                )
            }
        }

        val entries = when (parseResult) {
            is ParseResult.Success -> parseResult.entries
            is ParseResult.NoText -> {
                repository.markFileStatus(
                    filePath,
                    FileStatus.SKIPPED,
                    errorMessage = "لا توجد نصوص قابلة للترجمة",
                    completedEntries = 0
                )
                AppRuntime.appendLog(LogLevel.INFO, entity.fileName, "لا توجد نصوص قابلة للترجمة في هذا الملف.")
                return true
            }

            is ParseResult.Error -> {
                val msg = "خطأ في تحليل الملف: ${parseResult.reason}"
                repository.markFileStatus(
                    filePath,
                    FileStatus.ERROR,
                    errorMessage = msg,
                    completedEntries = 0
                )
                AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, msg)
                return true
            }
        }

        val checkpoint: FileCheckpoint = repository.readCheckpoint(entity.checkpointFileRef)
        var latestCheckpointRef = entity.checkpointFileRef
        var currentModel = modelId

        AppRuntime.updateSnapshot {
            it.copy(activeFilePath = filePath, rateLimitWaitSeconds = null)
        }
        repository.markFileStatus(
            filePath = filePath,
            status = FileStatus.TRANSLATING,
            errorMessage = null,
            completedEntries = checkpoint.translatedMap.size,
            warningCount = checkpoint.warningIds.size
        )
        updateNotification(
            overallIndex = overallIndex,
            overallTotal = overallTotal,
            fileName = entity.fileName,
            doneEntries = checkpoint.translatedMap.size,
            totalEntries = entries.size
        )

        // Apply saved USER_EDITED fixes in one SQL query for all non-LOCAL_AI providers so
        // manual corrections from Review & Edit are NEVER lost on re-translation or retry.
        val userEditedByNormalized = if (provider != AiProvider.LOCAL_AI) {
            localQualityRepo.getUserEditedMapForTarget(targetLanguage.code)
        } else {
            emptyMap()
        }
        var appliedUserEditedCount = 0
        if (userEditedByNormalized.isNotEmpty()) {
            for (entry in entries) {
                if (entry.id in checkpoint.userEditedIds) continue
                val key = com.example.engine.LocalSentenceSplitter.normalizeKey(entry.text)
                val manual = userEditedByNormalized[key] ?: continue
                val leadingWs = entry.text.takeWhile { it.isWhitespace() }
                val trailingWs = entry.text.takeLastWhile { it.isWhitespace() }
                val restored = if (leadingWs.isNotEmpty() || trailingWs.isNotEmpty()) {
                    "$leadingWs${manual.trim()}$trailingWs"
                } else {
                    manual
                }
                val escapeOk = com.example.engine.EscapeCodeValidator
                    .validate(entry.text, restored, ignoreCase = true)
                    .isValid
                if (escapeOk && !com.example.engine.EscapeCodeMasker.hasUnrestoredSafeTokens(restored)) {
                    if (!checkpoint.autoOriginalMap.containsKey(entry.id)) {
                        checkpoint.autoOriginalMap[entry.id] = checkpoint.translatedMap[entry.id] ?: entry.text
                    }
                    checkpoint.translatedMap[entry.id] = restored
                    checkpoint.userEditedIds.add(entry.id)
                    checkpoint.warningIds.remove(entry.id)
                    appliedUserEditedCount++
                }
            }
            if (appliedUserEditedCount > 0) {
                AppRuntime.appendLog(
                    LogLevel.INFO,
                    entity.fileName,
                    "تم تطبيق $appliedUserEditedCount تعديلاً يدوياً محفوظاً وتثبيتها دون إعادة ترجمتها."
                )
            }
        }

        // On explicit single-file retry, re-queue only missing, warning, and untranslated English
        // lines while strictly preserving already-translated Arabic and user-edited entries.
        val pendingEntriesRaw = entries.filter { entry ->
            if (entry.id in checkpoint.userEditedIds && checkpoint.translatedMap.containsKey(entry.id)) {
                return@filter false
            }
            val existing = checkpoint.translatedMap[entry.id] ?: return@filter true
            if (!isExplicitRetry) return@filter false
            entry.id in checkpoint.warningIds ||
                (
                    targetLanguage == TargetLanguage.ARABIC &&
                        com.example.engine.PostCorrectionRules.isUntranslatedEnglishForRetry(entry.text, existing)
                    )
        }
        if (isExplicitRetry) {
            for (entry in pendingEntriesRaw) {
                checkpoint.warningIds.remove(entry.id)
            }
        }

        // Silent internal pre-filter: skip pure tags, technical tokens, JS identifiers,
        // non-Latin lines, and already-translated Arabic strings automatically.
        var pureTagSkippedCount = 0
        var arabicSkippedCount = 0
        val pendingEntries = mutableListOf<ExtractedEntry>()
        for (entry in pendingEntriesRaw) {
            val isAlreadyArabic = targetLanguage == TargetLanguage.ARABIC &&
                extractionFilter.isAlreadyTranslatedArabic(entry.text)
            if (isAlreadyArabic) {
                checkpoint.translatedMap[entry.id] = entry.text
                checkpoint.warningIds.remove(entry.id)
                arabicSkippedCount++
                continue
            }
            if (extractionFilter.isPureTagOnly(entry.text) ||
                (targetLanguage == TargetLanguage.ARABIC && com.example.engine.InternalTranslationFilter.shouldSkipInternally(entry.text))
            ) {
                checkpoint.translatedMap[entry.id] = entry.text
                pureTagSkippedCount++
                continue
            }
            pendingEntries.add(entry)
        }
        if (pureTagSkippedCount > 0) {
            AppRuntime.appendLog(
                LogLevel.INFO,
                entity.fileName,
                "تم تخطّي $pureTagSkippedCount سطراً تقنياً أو مكوناً من رموز فقط للحفاظ عليها دون تغيير."
            )
        }
        if (arabicSkippedCount > 0) {
            AppRuntime.appendLog(
                LogLevel.INFO,
                entity.fileName,
                "تم التعرّف على $arabicSkippedCount نصاً عربياً وتخطّيه — سيتم ترجمة ${pendingEntries.size} نصاً غير عربي فقط."
            )
        }

        // Gender-aware deduplication cache keyed by (text, speakerGender) so male/female versions
        // of the same line translate separately while exact matches reuse cached translations.
        fun dedupKey(entry: ExtractedEntry): String =
            "${entry.text}\u0000${entry.speakerGender.orEmpty()}"

        val unresolvedPending = mutableListOf<ExtractedEntry>()
        val knownByKey = mutableMapOf<String, String>()
        for (entry in entries) {
            val saved = checkpoint.translatedMap[entry.id] ?: continue
            val isUserEdited = entry.id in checkpoint.userEditedIds
            if (!isUserEdited) {
                if (entry.id in checkpoint.warningIds) continue
                if (targetLanguage == TargetLanguage.ARABIC &&
                    com.example.engine.PostCorrectionRules.isUntranslatedEnglishForRetry(entry.text, saved)
                ) continue
            }
            val key = dedupKey(entry)
            if (isUserEdited || !knownByKey.containsKey(key)) {
                knownByKey[key] = saved
            }
        }
        for (entry in pendingEntries) {
            val reused = knownByKey[dedupKey(entry)]
            if (reused != null) {
                checkpoint.translatedMap[entry.id] = reused
            } else {
                unresolvedPending.add(entry)
            }
        }

        val representatives = mutableListOf<ExtractedEntry>()
        val idsByKey = linkedMapOf<String, MutableList<Int>>()
        for (entry in unresolvedPending) {
            val key = dedupKey(entry)
            val existingIds = idsByKey[key]
            if (existingIds == null) {
                idsByKey[key] = mutableListOf(entry.id)
                representatives.add(entry)
            } else {
                existingIds.add(entry.id)
            }
        }
        val targetIdsByRepId: Map<Int, List<Int>> = representatives.associate { rep ->
            rep.id to (idsByKey[dedupKey(rep)] ?: listOf(rep.id))
        }
        val batches = GeminiTranslatorEngine.chunkEntriesForTranslation(
            entries = representatives,
            maxItems = batchSize
        )
        if (batches.isNotEmpty()) {
            val firstBatchSize = batches.first().size
            AppRuntime.appendLog(
                LogLevel.INFO,
                entity.fileName,
                "حجم الدفعة المعتمد: $batchSize نص/طلب — عدد الدفعات: ${batches.size} (الدفعة الأولى: $firstBatchSize نص)."
            )
        }

        val maskExternally = provider != AiProvider.STANDARD && provider != AiProvider.LOCAL

        if (isExplicitRetry) {
            if (pendingEntries.isNotEmpty()) {
                val msg = getString(R.string.retranslate_missing_started_fmt, pendingEntries.size, entity.fileName)
                AppRuntime.appendLog(LogLevel.INFO, entity.fileName, msg)
            } else {
                val msg = getString(R.string.retranslate_missing_none_toast_fmt, entity.fileName)
                AppRuntime.appendLog(LogLevel.INFO, entity.fileName, msg)
                AppRuntime.emitMessage(msg)
            }
        }

        try {
            if ((pureTagSkippedCount > 0 || arabicSkippedCount > 0 || unresolvedPending.size != pendingEntries.size) && unresolvedPending.isEmpty()) {
                latestCheckpointRef = repository.persistBatchCheckpoint(
                    filePath = filePath,
                    checkpoint = checkpoint,
                    status = FileStatus.TRANSLATING
                )
            }
            for ((batchIdx, batch) in batches.withIndex()) {
                if (apiKeyStore.isKeepAwakeInBackground()) {
                    acquireOrRenewBackgroundLocks(needWifi = provider != AiProvider.LOCAL)
                } else {
                    releaseBackgroundLocks()
                }
                val originalById = batch.associateBy { it.id }
                val masksById = if (maskExternally) {
                    batch.associate { it.id to com.example.engine.EscapeCodeMasker.maskWithFilter(it.text, extractionFilter) }
                } else {
                    emptyMap()
                }
                val outboundBatch = if (maskExternally) {
                    batch.mapNotNull { entry ->
                        val masked = masksById[entry.id]
                        if (masked != null && masked.text.isBlank()) null
                        else if (masked != null) entry.copy(text = masked.text) else entry
                    }
                } else {
                    batch
                }

                val outboundGlossary = if (maskExternally) {
                    com.example.engine.TranslationPromptHelper.filterGlossaryForBatch(glossary, batch)
                } else {
                    glossary
                }

                val result = if (outboundBatch.isEmpty()) {
                    com.example.engine.BatchTranslationResult(
                        translated = batch.associate { it.id to it.text },
                        keptOriginalIds = emptySet()
                    )
                } else {
                    withTransientNetworkRetry(
                        label = entity.fileName,
                        allowRetry = provider != AiProvider.LOCAL && provider != AiProvider.LOCAL_AI,
                        onWaiting = { waitSec ->
                            AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = waitSec) }
                            updateWaitingNetworkNotification(entity.fileName, waitSec)
                        }
                    ) {
                        engine.translateBatchWithFallback(
                            apiKey = apiKey,
                            targetLanguage = targetLanguage,
                            batch = outboundBatch,
                            modelId = currentModel,
                            fallbackModels = fallbackModels.filter { it != currentModel },
                            glossary = outboundGlossary,
                            validateEscapeCodes = !maskExternally,
                            onSplittingStatus = { splitting ->
                                AppRuntime.updateSnapshot { it.copy(isSplittingFallback = splitting) }
                            },
                            onRateLimitWaitSeconds = { waitSec ->
                                AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = waitSec) }
                                AppRuntime.emitMessage(getString(R.string.rate_limit_retrying_fmt, waitSec))
                            },
                            onModelSwitched = { nextModel ->
                                currentModel = nextModel
                                onModelSwitched(nextModel)
                            },
                            onLog = { lvl, msg -> AppRuntime.appendLog(lvl, entity.fileName, msg) },
                            sourceFileName = entity.fileName
                        )
                    }
                }
                AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = null) }

                // Restore masked tags, reject Arabic Presentation Forms (\uFE70-\uFEFF), and
                // validate token integrity BEFORE proofreading. If a token is lost or corrupted,
                // automatically retry that SINGLE line once before falling back to original text.
                val extraWarningRepIds = mutableSetOf<Int>()
                val safetyHandledRepIds = mutableSetOf<Int>()
                val unmaskedDraftMap = if (maskExternally) {
                    buildMap<Int, String> {
                        for (origEntry in batch) {
                            val repId = origEntry.id
                            val mask = masksById[repId]
                            if (mask != null && mask.text.isBlank()) {
                                put(repId, mask.fixedPrefix + mask.fixedSuffix)
                                continue
                            }
                            if (repId in result.safetyBlockedIds) {
                                safetyHandledRepIds.add(repId)
                                val blockReason = result.safetyBlockReasons[repId] ?: "SAFETY"
                                AppRuntime.appendLog(
                                    LogLevel.WARN,
                                    entity.fileName,
                                    "محتوى محظور من فلتر أمان Gemini في السطر #$repId ($blockReason) — جاري توجيهه تلقائياً إلى Google Translate المجاني."
                                )
                                val fallbackRes = try {
                                    AppRuntime.standardEngine.translateBatchWithFallback(
                                        apiKey = "",
                                        targetLanguage = targetLanguage,
                                        batch = listOf(origEntry),
                                        modelId = com.example.engine.StandardTranslatorEngine.ENGINE_GOOGLE,
                                        fallbackModels = com.example.engine.StandardTranslatorEngine.DEFAULT_ENGINE_CHAIN
                                            .filter { it != com.example.engine.StandardTranslatorEngine.ENGINE_GOOGLE },
                                        glossary = outboundGlossary,
                                        validateEscapeCodes = true,
                                        onSplittingStatus = {},
                                        onRateLimitWaitSeconds = {},
                                        onModelSwitched = {},
                                        onLog = { lvl, msg -> AppRuntime.appendLog(lvl, entity.fileName, msg) },
                                        sourceFileName = entity.fileName
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                                val fallbackText = fallbackRes?.translated?.get(repId)
                                val fallbackOk = fallbackText != null &&
                                    repId !in fallbackRes.keptOriginalIds &&
                                    repId !in fallbackRes.escapeMismatchIds &&
                                    com.example.engine.EscapeCodeValidator.validate(origEntry.text, fallbackText).isValid &&
                                    !com.example.engine.EscapeCodeMasker.hasUnrestoredSafeTokens(fallbackText)
                                if (fallbackOk && fallbackText != null) {
                                    AppRuntime.appendLog(
                                        LogLevel.INFO,
                                        entity.fileName,
                                        "تمت ترجمة السطر #$repId عبر Google Translate المجاني بعد حظره من فلتر أمان Gemini."
                                    )
                                    put(repId, fallbackText)
                                } else {
                                    AppRuntime.appendLog(
                                        LogLevel.WARN,
                                        entity.fileName,
                                        "محتوى محظور من فلتر أمان Gemini في السطر #$repId — تعذرت ترجمته عبر البديل المجاني، أُبقي النص الأصلي."
                                    )
                                    put(repId, origEntry.text)
                                    extraWarningRepIds.add(repId)
                                }
                                continue
                            }
                            val translatedText = result.translated[repId]
                            if (translatedText == null || mask == null || repId in result.keptOriginalIds) {
                                put(repId, origEntry.text)
                                continue
                            }

                            fun validateRestored(rawTranslated: String): Pair<Boolean, String> {
                                if (rawTranslated.isBlank() && mask.text.any { it.isLetter() }) {
                                    return false to origEntry.text
                                }
                                val rawHadShaped = com.example.engine.InternalTranslationFilter.hasShapedArabic(rawTranslated)
                                val cleanedRaw = if (rawHadShaped) {
                                    com.example.engine.InternalTranslationFilter.stripShapedArabic(rawTranslated)
                                } else rawTranslated
                                val unmasked = com.example.engine.EscapeCodeMasker.unmaskWithFilter(
                                    translated = cleanedRaw,
                                    masked = mask,
                                    pattern = extractionFilter.inlinePattern
                                )
                                val candidate = extractionFilter.formatTextSafely(unmasked.text)
                                val hasShaped = rawHadShaped || com.example.engine.InternalTranslationFilter.hasShapedArabic(candidate)
                                val tokensOk = com.example.engine.EscapeCodeMasker.verifyAllTokensRestored(origEntry.text, candidate)
                                val escapeValid = com.example.engine.EscapeCodeValidator.validate(origEntry.text, candidate).isValid
                                return (unmasked.isClean && tokensOk && escapeValid && !hasShaped) to candidate
                            }

                            val (firstOk, firstCandidate) = validateRestored(translatedText)
                            if (firstOk) {
                                put(repId, firstCandidate)
                            } else {
                                // Single-line automatic retry
                                val singleRetryRes = try {
                                    engine.translateBatchWithFallback(
                                        apiKey = apiKey,
                                        targetLanguage = targetLanguage,
                                        batch = listOf(origEntry.copy(text = mask.text)),
                                        modelId = currentModel,
                                        fallbackModels = fallbackModels.filter { it != currentModel },
                                        glossary = outboundGlossary,
                                        validateEscapeCodes = false,
                                        onSplittingStatus = {},
                                        onRateLimitWaitSeconds = {},
                                        onModelSwitched = {},
                                        onLog = { lvl, msg -> AppRuntime.appendLog(lvl, entity.fileName, msg) },
                                        sourceFileName = entity.fileName
                                    )
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    null
                                }
                                val retryText = singleRetryRes?.translated?.get(repId)
                                val (retryOk, retryCandidate) = if (retryText != null && repId !in singleRetryRes.keptOriginalIds) {
                                    validateRestored(retryText)
                                } else {
                                    false to origEntry.text
                                }
                                if (retryOk) {
                                    AppRuntime.appendLog(
                                        LogLevel.INFO,
                                        entity.fileName,
                                        "نجحت إعادة محاولة السطر #$repId واستعادة جميع رموز التحكم."
                                    )
                                    put(repId, retryCandidate)
                                } else {
                                    AppRuntime.appendLog(
                                        LogLevel.WARN,
                                        entity.fileName,
                                        "تعذر استعادة أحد الرموز المخفية في السطر #$repId بعد إعادة المحاولة — أُبقي النص الأصلي لحماية اللعبة."
                                    )
                                    put(repId, origEntry.text)
                                    extraWarningRepIds.add(repId)
                                }
                            }
                        }
                    }
                } else {
                    result.translated.mapValues { (repId, rawText) ->
                        if (rawText.isBlank()) {
                            val origText = originalById[repId]?.text
                            if (!origText.isNullOrBlank()) {
                                extraWarningRepIds.add(repId)
                                origText
                            } else {
                                rawText
                            }
                        } else if (com.example.engine.InternalTranslationFilter.hasShapedArabic(rawText)) {
                            extraWarningRepIds.add(repId)
                            com.example.engine.InternalTranslationFilter.stripShapedArabic(rawText)
                                .ifBlank { originalById[repId]?.text ?: rawText }
                        } else {
                            rawText
                        }
                    }
                }

                // Optional fast second-pass Arabic proofreading on clean translated entries
                val proofreadMap = if (enableProofreading && targetLanguage == TargetLanguage.ARABIC) {
                    val skippedIds = result.keptOriginalIds + extraWarningRepIds + safetyHandledRepIds
                    val cleanEntries = batch.filter { it.id !in skippedIds }
                    if (cleanEntries.isNotEmpty()) {
                        AppRuntime.updateSnapshot { it.copy(isProofreading = true) }
                        val proofed = engine.proofreadBatch(
                            apiKey = apiKey,
                            targetLanguage = targetLanguage,
                            items = cleanEntries,
                            draftTranslations = unmaskedDraftMap,
                            glossary = outboundGlossary,
                            modelChain = listOf(currentModel) + fallbackModels.filter { it != currentModel },
                            onLog = { lvl, msg -> AppRuntime.appendLog(lvl, "${entity.fileName} (تدقيق)", msg) }
                        )
                        AppRuntime.updateSnapshot { it.copy(isProofreading = false) }
                        if (maskExternally) {
                            proofed.mapValues { (repId, text) ->
                                val origEntry = originalById[repId]
                                val fallbackValid = unmaskedDraftMap[repId] ?: origEntry?.text ?: text
                                if (origEntry == null || repId in skippedIds) {
                                    fallbackValid
                                } else {
                                    val candidate = extractionFilter.formatTextSafely(text)
                                    val valid = com.example.engine.EscapeCodeValidator
                                        .validate(origEntry.text, candidate)
                                        .isValid && !com.example.engine.EscapeCodeMasker.hasUnrestoredSafeTokens(candidate)
                                    if (valid) candidate else fallbackValid
                                }
                            }
                        } else {
                            proofed
                        }
                    } else {
                        unmaskedDraftMap
                    }
                } else {
                    unmaskedDraftMap
                }

                val finalBatchMap = if (!maskExternally && extractionFilter.fixLineFormatting) {
                    proofreadMap.mapValues { (repId, text) ->
                        if (repId in result.keptOriginalIds) text else extractionFilter.formatTextSafely(text)
                    }
                } else {
                    proofreadMap
                }

                // Flag any lingering untranslated English echoes targeting Arabic so they never
                // pass silently as "completed" without a warning badge.
                val untranslatedEchoRepIds = mutableSetOf<Int>()
                if (targetLanguage == TargetLanguage.ARABIC) {
                    for ((repId, translatedText) in finalBatchMap) {
                        val origEntry = originalById[repId] ?: continue
                        if (repId in result.keptOriginalIds || repId in extraWarningRepIds) continue
                        if (com.example.engine.PostCorrectionRules.isUntranslatedLatinEcho(origEntry.text, translatedText)) {
                            untranslatedEchoRepIds.add(repId)
                            AppRuntime.appendLog(
                                LogLevel.WARN,
                                entity.fileName,
                                "السطر #$repId بقي بالإنجليزية دون ترجمة — تم تمييزه بتنبيه للمراجعة أو إعادة المحاولة."
                            )
                        } else {
                            val qualityWarnings = com.example.engine.LocalArabicRefiner.inspectQuality(origEntry.text, translatedText)
                            if (qualityWarnings.isNotEmpty()) {
                                AppRuntime.appendLog(
                                    LogLevel.WARN,
                                    entity.fileName,
                                    "تنبيه جودة في السطر #$repId: ${qualityWarnings.joinToString(" | ") { it.message }}"
                                )
                            }
                        }
                    }
                }

                val allWarningRepIds = result.keptOriginalIds + extraWarningRepIds + untranslatedEchoRepIds
                for ((repId, translatedText) in finalBatchMap) {
                    val targetIds = targetIdsByRepId[repId] ?: listOf(repId)
                    for (id in targetIds) {
                        if (id in checkpoint.userEditedIds) continue
                        checkpoint.translatedMap[id] = translatedText
                        if (repId !in allWarningRepIds) {
                            checkpoint.warningIds.remove(id)
                        }
                    }
                }
                for (repId in allWarningRepIds) {
                    val targetIds = targetIdsByRepId[repId] ?: listOf(repId)
                    for (id in targetIds) {
                        if (id !in checkpoint.userEditedIds) {
                            checkpoint.warningIds.add(id)
                        }
                    }
                }

                latestCheckpointRef = repository.persistBatchCheckpoint(
                    filePath = filePath,
                    checkpoint = checkpoint,
                    status = FileStatus.TRANSLATING
                )

                updateNotification(
                    overallIndex = overallIndex,
                    overallTotal = overallTotal,
                    fileName = entity.fileName,
                    doneEntries = checkpoint.translatedMap.size,
                    totalEntries = entries.size
                )

                if (batchIdx < batches.lastIndex && provider != AiProvider.LOCAL_AI && provider != AiProvider.LOCAL) {
                    val delayMs = apiKeyStore.getBatchDelayMs(provider)
                    if (delayMs > 0L) {
                        delay(delayMs)
                    }
                }
            }

            val rawInjectedContent = withContext(Dispatchers.Default) {
                if (entity.isTxt) {
                    PlainTextParser.injectTranslations(
                        originalText = originalContent,
                        entries = entries,
                        translatedMap = checkpoint.translatedMap
                    )
                } else {
                    RpgmJsonParser.injectTranslations(
                        originalJson = originalContent,
                        entries = entries,
                        translatedMap = checkpoint.translatedMap
                    )
                }
            }
            val translatedContent = if (rawInjectedContent.isBlank() && originalContent.isNotBlank()) {
                AppRuntime.appendLog(
                    LogLevel.ERROR,
                    entity.fileName,
                    "ظهر ناتج فارغ بعد حقن الترجمة — تم الحفاظ على محتوى الملف الأصلي."
                )
                originalContent
            } else {
                rawInjectedContent
            }

            // Ensure skipped lines (pure tags, blanks, already translated) are counted so progress always reaches 100%.
            var backfilledCount = 0
            for (entry in entries) {
                if (!checkpoint.translatedMap.containsKey(entry.id)) {
                    checkpoint.translatedMap[entry.id] = entry.text
                    backfilledCount++
                }
            }
            if (backfilledCount > 0) {
                latestCheckpointRef = repository.persistBatchCheckpoint(
                    filePath = filePath,
                    checkpoint = checkpoint,
                    status = FileStatus.TRANSLATING
                )
            }

            repository.markFileCompleted(
                filePath = filePath,
                translatedContent = translatedContent,
                checkpoint = checkpoint,
                checkpointRef = latestCheckpointRef
            )
            val localSnap = AppRuntime.snapshot.value
            val breakdownSuffix = if (provider == AiProvider.LOCAL &&
                (localSnap.tmHits > 0 || localSnap.dictHits > 0 || localSnap.engineHits > 0)
            ) {
                " [ذاكرة: ${localSnap.tmHits} · قاموس: ${localSnap.dictHits} · محرك: ${localSnap.engineHits}]"
            } else {
                ""
            }
            AppRuntime.appendLog(
                LogLevel.INFO,
                entity.fileName,
                "اكتملت الترجمة (${checkpoint.translatedMap.size}/${entries.size})$breakdownSuffix" +
                    if (checkpoint.warningIds.isNotEmpty()) " مع ${checkpoint.warningIds.size} تنبيه." else "."
            )

            maybeAutoSaveCompletedFile(
                fileName = entity.fileName,
                bytes = translatedContent.toByteArray(Charsets.UTF_8),
                originalContent = originalContent
            )

            if (!(isExplicitRetry && pendingEntries.isEmpty())) {
                val interFileDelay = apiKeyStore.getBatchDelayMs(provider)
                if (interFileDelay > 0L) {
                    delay(interFileDelay)
                }
            }
            return true
        } catch (e: CancellationException) {
            repository.persistBatchCheckpoint(
                filePath = filePath,
                checkpoint = checkpoint,
                status = FileStatus.PENDING
            )
            throw e
        } catch (e: FatalTranslationException) {
            Log.e(TAG, "Fatal error translating $filePath", e)
            repository.markFileStatus(
                filePath = filePath,
                status = FileStatus.ERROR,
                errorMessage = e.message ?: "حدث خطأ أثناء الترجمة.",
                completedEntries = checkpoint.translatedMap.size,
                warningCount = checkpoint.warningIds.size
            )
            AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, e.message ?: "توقف بسبب خطأ فادح.")
            AppRuntime.emitMessage(e.message ?: "توقفت الترجمة مؤقتاً بسبب خطأ في الخادم أو الاتصال.")
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error translating $filePath", e)
            val errMsg = e.localizedMessage ?: "خطأ غير متوقع."
            repository.markFileStatus(
                filePath = filePath,
                status = FileStatus.ERROR,
                errorMessage = errMsg,
                completedEntries = checkpoint.translatedMap.size,
                warningCount = checkpoint.warningIds.size
            )
            AppRuntime.appendLog(LogLevel.ERROR, entity.fileName, errMsg)
            AppRuntime.emitMessage("تعذر إكمال ملف ${entity.fileName}")
            return false
        }
    }

    private suspend fun maybeAutoSaveCompletedFile(
        fileName: String,
        bytes: ByteArray,
        originalContent: String? = null
    ) {
        val repository = AppRuntime.getRepository(applicationContext)
        val meta = repository.getSessionMeta() ?: return
        if (!meta.autoDownload) return
        val treeUriString = meta.outputTreeUri ?: return
        val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return
        if (originalContent != null && com.example.engine.PlainTextParser.isJsonFile(fileName)) {
            val audit = com.example.engine.RpgmStructuralAuditor.auditJson(
                fileName = fileName,
                originalJson = originalContent,
                translatedJson = bytes.toString(Charsets.UTF_8)
            )
            if (audit is com.example.engine.RpgmStructuralAuditor.AuditResult.Invalid) {
                AppRuntime.appendLog(
                    LogLevel.ERROR,
                    fileName,
                    "تم إيقاف الحفظ التلقائي للملف بسبب خلل بنيوي: ${audit.reason}"
                )
                return
            }
        }
        val ok = SafZipManager.saveFileToOutputTree(applicationContext, treeUri, fileName, bytes)
        if (ok) {
            AppRuntime.appendLog(LogLevel.INFO, fileName, "تم الحفظ التلقائي داخل مجلد الإخراج.")
            AppRuntime.emitMessage(getString(R.string.auto_saved_file_fmt, fileName))
        } else {
            AppRuntime.appendLog(LogLevel.WARN, fileName, "تعذر الحفظ التلقائي داخل مجلد الإخراج؛ الملف محفوظ داخل التطبيق.")
        }
    }

    private fun promoteToForeground(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
        }.onFailure {
            Log.e(TAG, "Unable to promote TranslationForegroundService to foreground", it)
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun buildStartingNotification(): Notification {
        return baseNotificationBuilder()
            .setContentTitle(getString(R.string.notif_title_starting))
            .setProgress(0, 0, true)
            .build()
    }

    private fun updateNotification(
        overallIndex: Int,
        overallTotal: Int,
        fileName: String,
        doneEntries: Int,
        totalEntries: Int
    ) {
        val notification = baseNotificationBuilder()
            .setContentTitle(getString(R.string.notif_title_translating, overallIndex, overallTotal))
            .setContentText(getString(R.string.notif_body_file, fileName, doneEntries, totalEntries))
            .setProgress(totalEntries.coerceAtLeast(1), doneEntries.coerceAtMost(totalEntries.coerceAtLeast(1)), false)
            .build()
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }.onFailure {
            Log.w(TAG, "Failed updating progress notification", it)
        }
    }

    private fun updateWaitingNetworkNotification(fileName: String, waitSec: Long) {
        val notification = baseNotificationBuilder()
            .setContentTitle(getString(R.string.notif_title_waiting_network))
            .setContentText(getString(R.string.notif_body_waiting_network, fileName, waitSec))
            .setProgress(0, 0, true)
            .build()
        runCatching {
            notificationManager.notify(NOTIFICATION_ID, notification)
        }.onFailure {
            Log.w(TAG, "Failed updating waiting-network notification", it)
        }
    }

    private fun baseNotificationBuilder(): NotificationCompat.Builder {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseIntent = Intent(this, TranslationForegroundService::class.java).apply {
            action = ACTION_PAUSE
        }
        val pausePending = PendingIntent.getService(
            this,
            1,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_translate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(
                0,
                getString(R.string.notif_action_pause),
                pausePending
            )
    }

    companion object {
        private const val TAG = "TranslationFgService"
        private const val CHANNEL_ID = "rpgm_translation_progress"
        private const val NOTIFICATION_ID = 4010
        private const val WAKE_LOCK_TIMEOUT_MS = 20L * 60L * 1000L // 20 min, renewed by heartbeat
        private const val WAKE_LOCK_RENEW_INTERVAL_MS = 5L * 60L * 1000L // renew every 5 min
        private const val MAX_CONSECUTIVE_TRANSIENT_RETRIES = 12
        private const val OFFLINE_WAIT_SLICE_MS = 20_000L
        private const val NETWORK_SETTLE_DELAY_MS = 1_500L

        const val ACTION_START_ALL = "com.example.action.START_TRANSLATION"
        const val ACTION_RETRY_SINGLE = "com.example.action.RETRY_SINGLE_FILE"
        const val ACTION_PAUSE = "com.example.action.PAUSE_TRANSLATION"
        const val EXTRA_FILE_PATH = "extra_file_path"

        internal fun transientBackoffMs(attempt: Int): Long = when {
            attempt <= 0 -> 5_000L
            attempt == 1 -> 10_000L
            attempt == 2 -> 20_000L
            attempt == 3 -> 30_000L
            attempt == 4 -> 45_000L
            else -> 60_000L
        }

        internal fun isTransientNetworkOrServerError(error: Throwable): Boolean {
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 6) {
                when (current) {
                    is UnknownHostException,
                    is SocketTimeoutException,
                    is ConnectException,
                    is SSLException,
                    is IOException -> {
                        val msg = current.message.orEmpty().lowercase()
                        if (!isPermanentConfigErrorMessage(msg)) return true
                    }
                }
                val msg = current.message.orEmpty().lowercase()
                if (isPermanentConfigErrorMessage(msg)) return false
                if (TRANSIENT_ERROR_MARKERS.any { msg.contains(it) }) return true
                current = current.cause
                depth++
            }
            return false
        }

        private fun isPermanentConfigErrorMessage(lowerMsg: String): Boolean =
            PERMANENT_ERROR_MARKERS.any { lowerMsg.contains(it) }

        private val PERMANENT_ERROR_MARKERS = listOf(
            "http 400", "http 401", "http 403", "http 404",
            "api key", "مفتاح", "غير صحيح", "غير صالح", "غير موجود",
            "gguf", "llama.cpp", "غير مهيأ", "غير محمّل"
        )

        private val TRANSIENT_ERROR_MARKERS = listOf(
            "تعذر الاتصال", "انتهت مهلة", "تجاوز حد الطلبات", "تجاوز مؤقت للطلبات",
            "ازدحام مؤقت", "فشل الاتصال", "خطأ شبكة مؤقت",
            "http 429", "http 500", "http 502", "http 503", "http 504",
            "failed to connect", "unable to resolve host", "timeout", "timed out",
            "connection reset", "connection aborted", "broken pipe", "network is unreachable",
            "software caused connection abort", "unexpected end of stream"
        )

        fun startAll(context: Context) {
            val intent = Intent(context, TranslationForegroundService::class.java).apply {
                action = ACTION_START_ALL
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun retryFile(context: Context, filePath: String) {
            val intent = Intent(context, TranslationForegroundService::class.java).apply {
                action = ACTION_RETRY_SINGLE
                putExtra(EXTRA_FILE_PATH, filePath)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun pause(context: Context) {
            val intent = Intent(context, TranslationForegroundService::class.java).apply {
                action = ACTION_PAUSE
            }
            context.startService(intent)
        }
    }
}
