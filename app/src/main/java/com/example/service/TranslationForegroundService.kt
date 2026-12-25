package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.data.FileCheckpoint
import com.example.data.FileStatus
import com.example.data.TargetLanguage
import com.example.engine.FatalTranslationException
import com.example.engine.GeminiTranslatorEngine
import com.example.engine.RpgmJsonParser
import com.example.engine.SafZipManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Android Foreground Service (type = dataSync) running the sequential translation loop
 * reliably even when the screen turns off or the user switches apps.
 */
class TranslationForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private lateinit var notificationManager: NotificationManager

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
                return START_NOT_STICKY
            }

            ACTION_START_ALL, null -> {
                promoteToForeground(buildStartingNotification())
                startTranslationLoop(retryTargetPath = null)
                return START_NOT_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ dataSync runtime limit safeguard: pause cleanly with saved checkpoint
        Log.w(TAG, "Foreground service timeout reached; pausing safely")
        AppRuntime.emitMessage("تم إيقاف الترجمة مؤقتاً لحماية التقدم (حد التشغيل بالخلفية).")
        handlePauseAndStop()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        activeJob?.cancel()
        serviceScope.cancel()
        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = false,
                isSplittingFallback = false,
                activeFilePath = null,
                rateLimitWaitSeconds = null
            )
        }
        super.onDestroy()
    }

    private fun handlePauseAndStop() {
        activeJob?.cancel()
        activeJob = null
        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = false,
                isPaused = true,
                isSplittingFallback = false,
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
        val apiKeyStore = AppRuntime.getApiKeyStore(applicationContext)
        val engine = AppRuntime.translatorEngine

        val apiKey = apiKeyStore.getApiKey()
        if (apiKey.isBlank()) {
            AppRuntime.emitMessage(getString(R.string.api_key_required_error))
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        AppRuntime.updateSnapshot {
            it.copy(
                isRunning = true,
                isPaused = false,
                rateLimitWaitSeconds = null
            )
        }

        activeJob = serviceScope.launch {
            try {
                // Auto-fetch ranked chain of stable Flash models for automatic 503/429 failover
                val rankedResult = engine.fetchRankedFlashModels(apiKey)
                val primaryModel = rankedResult.models.firstOrNull()
                    ?: com.example.data.SecureApiKeyStore.DEFAULT_MODEL
                val fallbackModels = (rankedResult.models + GeminiTranslatorEngine.DEFAULT_MODEL_CHAIN)
                    .distinct()
                    .filter { it != primaryModel }
                var activeModelId = primaryModel

                apiKeyStore.saveSelectedModel(primaryModel, rankedResult.isFallback)
                AppRuntime.updateSnapshot {
                    it.copy(
                        selectedModel = primaryModel,
                        isModelFallback = rankedResult.isFallback
                    )
                }

                val queue = repository.getAllFiles()
                val orderedQueue = if (!retryTargetPath.isNullOrBlank()) {
                    val target = queue.firstOrNull { it.filePath == retryTargetPath }
                    val others = queue.filter { it.filePath != retryTargetPath }
                    listOfNotNull(target) + others
                } else {
                    queue
                }

                val translatableTotal = queue.count {
                    FileStatus.fromRaw(it.status) != FileStatus.SKIPPED
                }.coerceAtLeast(1)

                for (entity in orderedQueue) {
                    val status = FileStatus.fromRaw(entity.status)
                    val isExplicitRetry = entity.filePath == retryTargetPath
                    if (!isExplicitRetry && (status == FileStatus.COMPLETED || status == FileStatus.SKIPPED)) {
                        continue
                    }

                    val completedBefore = repository.getAllFiles().count {
                        FileStatus.fromRaw(it.status) == FileStatus.COMPLETED
                    }

                    val ok = processSingleFile(
                        filePath = entity.filePath,
                        apiKey = apiKey,
                        modelId = activeModelId,
                        fallbackModels = fallbackModels.filter { it != activeModelId },
                        overallIndex = (completedBefore + 1).coerceAtMost(translatableTotal),
                        overallTotal = translatableTotal,
                        onModelSwitched = { nextModel ->
                            activeModelId = nextModel
                            apiKeyStore.saveSelectedModel(nextModel, isFallback = false)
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

                val finalQueue = repository.getAllFiles()
                val anyRemaining = finalQueue.any {
                    val st = FileStatus.fromRaw(it.status)
                    st == FileStatus.PENDING || st == FileStatus.ERROR
                }
                if (!anyRemaining) {
                    AppRuntime.emitMessage(getString(R.string.status_all_done))
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                AppRuntime.updateSnapshot {
                    it.copy(
                        isRunning = false,
                        isSplittingFallback = false,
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

    private suspend fun processSingleFile(
        filePath: String,
        apiKey: String,
        modelId: String,
        fallbackModels: List<String>,
        overallIndex: Int,
        overallTotal: Int,
        onModelSwitched: (String) -> Unit
    ): Boolean {
        val repository = AppRuntime.getRepository(applicationContext)
        val apiKeyStore = AppRuntime.getApiKeyStore(applicationContext)
        val engine = AppRuntime.translatorEngine

        val meta = repository.getSessionMeta()
        val targetLanguage = TargetLanguage.fromCode(meta?.targetLanguage ?: TargetLanguage.ARABIC.code)
        val entity = repository.getFileByPath(filePath) ?: return true
        val originalJson = repository.readOriginalText(entity.originalFileRef)
        val entries = withContext(Dispatchers.Default) {
            RpgmJsonParser.extractEntries(entity.fileName, originalJson)
        }

        if (entries.isEmpty()) {
            repository.markFileStatus(filePath, FileStatus.SKIPPED, errorMessage = null, completedEntries = 0)
            return true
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

        val pendingEntries = entries.filter { !checkpoint.translatedMap.containsKey(it.id) }

        // Reuse already-translated identical strings from an earlier checkpoint when resuming
        val knownByText = mutableMapOf<String, String>()
        val knownWarningTexts = mutableSetOf<String>()
        for (entry in entries) {
            val saved = checkpoint.translatedMap[entry.id] ?: continue
            knownByText.putIfAbsent(entry.text, saved)
            if (entry.id in checkpoint.warningIds) {
                knownWarningTexts.add(entry.text)
            }
        }
        val unresolvedPending = mutableListOf<com.example.data.ExtractedEntry>()
        for (entry in pendingEntries) {
            val reused = knownByText[entry.text]
            if (reused != null) {
                checkpoint.translatedMap[entry.id] = reused
                if (entry.text in knownWarningTexts) {
                    checkpoint.warningIds.add(entry.id)
                }
            } else {
                unresolvedPending.add(entry)
            }
        }

        val deduped = GeminiTranslatorEngine.deduplicateEntries(unresolvedPending)
        val repTextById = deduped.representatives.associate { it.id to it.text }
        val batches = GeminiTranslatorEngine.chunkEntriesForTranslation(deduped.representatives)

        try {
            if (unresolvedPending.size != pendingEntries.size && unresolvedPending.isEmpty()) {
                latestCheckpointRef = repository.persistBatchCheckpoint(
                    filePath = filePath,
                    checkpoint = checkpoint,
                    status = FileStatus.TRANSLATING
                )
            }
            for ((batchIdx, batch) in batches.withIndex()) {
                val result = engine.translateBatchWithFallback(
                    apiKey = apiKey,
                    targetLanguage = targetLanguage,
                    batch = batch,
                    modelId = currentModel,
                    fallbackModels = fallbackModels.filter { it != currentModel },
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
                    }
                )
                AppRuntime.updateSnapshot { it.copy(rateLimitWaitSeconds = null) }

                for ((repId, translatedText) in result.translated) {
                    val originalText = repTextById[repId]
                    val targetIds = originalText?.let { deduped.idsByText[it] } ?: listOf(repId)
                    for (id in targetIds) {
                        checkpoint.translatedMap[id] = translatedText
                    }
                }
                for (repId in result.keptOriginalIds) {
                    val originalText = repTextById[repId]
                    val targetIds = originalText?.let { deduped.idsByText[it] } ?: listOf(repId)
                    checkpoint.warningIds.addAll(targetIds)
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

                // Configurable cooldown delay between batches to respect free-tier rate limits
                if (batchIdx < batches.lastIndex) {
                    val delayMs = apiKeyStore.getBatchDelayMs()
                    if (delayMs > 0L) {
                        delay(delayMs)
                    }
                }
            }

            val translatedJson = withContext(Dispatchers.Default) {
                RpgmJsonParser.injectTranslations(
                    originalJson = originalJson,
                    entries = entries,
                    translatedMap = checkpoint.translatedMap
                )
            }

            repository.markFileCompleted(
                filePath = filePath,
                translatedJson = translatedJson,
                checkpoint = checkpoint,
                checkpointRef = latestCheckpointRef
            )

            maybeAutoSaveCompletedFile(entity.fileName, translatedJson.toByteArray(Charsets.UTF_8))

            // Brief delay before starting the next file if auto-continuing
            val interFileDelay = apiKeyStore.getBatchDelayMs()
            if (interFileDelay > 0L) {
                delay(interFileDelay)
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
            AppRuntime.emitMessage(e.message ?: "توقفت الترجمة مؤقتاً بسبب خطأ في الخادم أو الاتصال.")
            return false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error translating $filePath", e)
            repository.markFileStatus(
                filePath = filePath,
                status = FileStatus.ERROR,
                errorMessage = e.localizedMessage ?: "خطأ غير متوقع.",
                completedEntries = checkpoint.translatedMap.size,
                warningCount = checkpoint.warningIds.size
            )
            AppRuntime.emitMessage("تعذر إكمال ملف ${entity.fileName}")
            return false
        }
    }

    private suspend fun maybeAutoSaveCompletedFile(fileName: String, bytes: ByteArray) {
        val repository = AppRuntime.getRepository(applicationContext)
        val meta = repository.getSessionMeta() ?: return
        if (!meta.autoDownload) return
        val treeUriString = meta.outputTreeUri ?: return
        val treeUri = runCatching { Uri.parse(treeUriString) }.getOrNull() ?: return
        val ok = SafZipManager.saveFileToOutputTree(applicationContext, treeUri, fileName, bytes)
        if (ok) {
            AppRuntime.emitMessage(getString(R.string.auto_saved_file_fmt, fileName))
        }
    }

    private fun promoteToForeground(notification: Notification) {
        val serviceType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceType)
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
        notificationManager.notify(NOTIFICATION_ID, notification)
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

        const val ACTION_START_ALL = "com.example.action.START_TRANSLATION"
        const val ACTION_RETRY_SINGLE = "com.example.action.RETRY_SINGLE_FILE"
        const val ACTION_PAUSE = "com.example.action.PAUSE_TRANSLATION"
        const val EXTRA_FILE_PATH = "extra_file_path"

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
