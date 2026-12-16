package com.kofu.assistant.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.kofu.assistant.MainActivity
import com.kofu.assistant.engine.ModelHeaderValidator
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.ModelOption
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

data class DownloadQueueItem(
    val modelId: String,
    val modelName: String,
    val fileName: String,
    val url: String,
    val role: ModelRole = ModelRole.CHAT,
    val minBytes: Long = 1_000_000L,
    val expectedSha256: String = ""
)

data class DownloadState(
    val isDownloading: Boolean = false,
    val isPaused: Boolean = false,
    val currentItem: DownloadQueueItem? = null,
    val pendingQueue: List<DownloadQueueItem> = emptyList(),
    val progress: Float = 0f,
    val statusText: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val lastError: String? = null
)

/**
 * Foreground Service for resumable sequential model downloads (single or dual-slot pair:
 * Chat slot first, then Document slot).
 *
 * Fixes PLAN Section 2 #8 & #14:
 * - Validates binary headers via [ModelHeaderValidator] (`LITERTLM` offset 0, `TFL3` offset 4,
 *   `PK\x03\x04` offset 0, `GGUF` offset 0) instead of treating `.litertlm` as `TFL3`.
 * - Never mutates Compose `mutableStateOf` on `Dispatchers.IO`: publishes thread-safe [StateFlow]
 *   and mirrors to [LlamaRepository] strictly on `Dispatchers.Main`.
 * - Implements `onTimeout` for Android 14/15 `dataSync` FGS compliance.
 */
class ModelDownloadService : Service() {

    companion object {
        private const val TAG = "ModelDownloadService"
        const val CHANNEL_ID = "nori_model_download_channel"
        const val NOTIFICATION_ID = 1001

        const val ACTION_START_DOWNLOAD = "com.kofu.nori.ACTION_START_DOWNLOAD"
        const val ACTION_ENQUEUE_QUEUE = "com.kofu.nori.ACTION_ENQUEUE_QUEUE"
        const val ACTION_CANCEL_DOWNLOAD = "com.kofu.nori.ACTION_CANCEL_DOWNLOAD"
        const val ACTION_PAUSE_DOWNLOAD = "com.kofu.nori.ACTION_PAUSE_DOWNLOAD"
        const val ACTION_RESUME_DOWNLOAD = "com.kofu.nori.ACTION_RESUME_DOWNLOAD"

        const val EXTRA_URL = "extra_download_url"
        const val EXTRA_FILE_NAME = "extra_file_name"
        const val EXTRA_MODEL_NAME = "extra_model_name"
        const val EXTRA_MODEL_ID = "extra_model_id"
        const val EXTRA_ROLE = "extra_model_role"
        const val EXTRA_MIN_BYTES = "extra_min_bytes"
        const val EXTRA_SHA256 = "extra_sha256"

        private val SUPPORTED_EXTENSIONS = listOf(".gguf", ".litertlm", ".tflite", ".task", ".bin")

        private val queueLock = Any()
        private val downloadQueue = ArrayDeque<DownloadQueueItem>()

        @Volatile
        private var lastActiveItem: DownloadQueueItem? = null

        private val _downloadState = MutableStateFlow(DownloadState())
        val downloadState: StateFlow<DownloadState> = _downloadState.asStateFlow()

        fun startDownload(
            context: Context,
            url: String,
            fileName: String,
            modelName: String,
            modelId: String = "",
            role: ModelRole = ModelRole.CHAT,
            minBytes: Long = 0L,
            sha256: String = ""
        ) {
            val intent = Intent(context.applicationContext, ModelDownloadService::class.java).apply {
                action = ACTION_START_DOWNLOAD
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_FILE_NAME, fileName)
                putExtra(EXTRA_MODEL_NAME, modelName)
                putExtra(EXTRA_MODEL_ID, modelId)
                putExtra(EXTRA_ROLE, role.name)
                putExtra(EXTRA_MIN_BYTES, minBytes)
                putExtra(EXTRA_SHA256, sha256)
            }
            startServiceCompat(context.applicationContext, intent)
        }

        /**
         * Enqueues the recommended dual-slot pair sequentially: Chat first (so user can chat
         * immediately once ready), then Document (Nori-Muda / LoRA).
         */
        fun enqueueRecommendedPair(
            context: Context,
            chatModel: ModelOption,
            documentModel: ModelOption
        ) {
            enqueueModels(context, listOf(chatModel, documentModel))
        }

        fun enqueueModels(context: Context, models: List<ModelOption>) {
            val items = models.map { option ->
                DownloadQueueItem(
                    modelId = option.id,
                    modelName = option.name,
                    fileName = option.fileName,
                    url = option.downloadUrl,
                    role = option.role,
                    minBytes = option.minBytes,
                    expectedSha256 = option.sha256
                )
            }
            if (items.isEmpty()) return

            synchronized(queueLock) {
                for (item in items) {
                    val alreadyQueued = downloadQueue.any { it.fileName == item.fileName }
                    val isCurrent = _downloadState.value.currentItem?.fileName == item.fileName &&
                        _downloadState.value.isDownloading
                    if (!alreadyQueued && !isCurrent) {
                        downloadQueue.addLast(item)
                    }
                }
                _downloadState.value = _downloadState.value.copy(
                    pendingQueue = downloadQueue.toList()
                )
            }

            val intent = Intent(context.applicationContext, ModelDownloadService::class.java).apply {
                action = ACTION_ENQUEUE_QUEUE
            }
            startServiceCompat(context.applicationContext, intent)
        }

        fun pauseDownload(context: Context) {
            val intent = Intent(context.applicationContext, ModelDownloadService::class.java).apply {
                action = ACTION_PAUSE_DOWNLOAD
            }
            context.applicationContext.startService(intent)
        }

        fun resumeDownload(context: Context, url: String, fileName: String, modelName: String) {
            startDownload(context, url, fileName, modelName)
        }

        fun cancelDownload(context: Context) {
            synchronized(queueLock) {
                downloadQueue.clear()
            }
            val intent = Intent(context.applicationContext, ModelDownloadService::class.java).apply {
                action = ACTION_CANCEL_DOWNLOAD
            }
            context.applicationContext.startService(intent)
        }

        private fun startServiceCompat(context: Context, intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var queueProcessorJob: Job? = null
    private lateinit var notificationManager: NotificationManager

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_DOWNLOAD, ACTION_RESUME_DOWNLOAD -> {
                val url = intent.getStringExtra(EXTRA_URL)
                    ?: lastActiveItem?.url
                    ?: LlamaRepository.currentDownloadingUrl.ifBlank { LlamaRepository.selectedModel.downloadUrl }
                val fileName = intent.getStringExtra(EXTRA_FILE_NAME)
                    ?: lastActiveItem?.fileName
                    ?: LlamaRepository.currentDownloadingFileName.ifBlank { LlamaRepository.selectedModel.fileName }
                val modelName = intent.getStringExtra(EXTRA_MODEL_NAME)
                    ?: lastActiveItem?.modelName
                    ?: LlamaRepository.currentDownloadingModelName.ifBlank { LlamaRepository.selectedModel.name }
                val modelId = intent.getStringExtra(EXTRA_MODEL_ID)
                    ?: lastActiveItem?.modelId
                    ?: LlamaRepository.AVAILABLE_MODELS.find { it.fileName == fileName }?.id
                    ?: ""
                val roleName = intent.getStringExtra(EXTRA_ROLE) ?: lastActiveItem?.role?.name ?: ModelRole.CHAT.name
                val role = runCatching { ModelRole.valueOf(roleName) }.getOrDefault(ModelRole.CHAT)
                val extraMinBytes = intent.getLongExtra(EXTRA_MIN_BYTES, 0L)
                val sha256 = intent.getStringExtra(EXTRA_SHA256) ?: lastActiveItem?.expectedSha256 ?: ""

                val matchedOption = LlamaRepository.AVAILABLE_MODELS.find { it.fileName == fileName }
                val resolvedMin = when {
                    extraMinBytes > 0L -> extraMinBytes
                    matchedOption != null -> LlamaRepository.getExpectedMinSize(matchedOption)
                    else -> LlamaRepository.getExpectedMinSize(LlamaRepository.selectedModel)
                }

                if (url.isNotBlank()) {
                    val item = DownloadQueueItem(
                        modelId = modelId,
                        modelName = modelName,
                        fileName = fileName,
                        url = url,
                        role = role,
                        minBytes = resolvedMin,
                        expectedSha256 = sha256.ifBlank { matchedOption?.sha256 ?: "" }
                    )
                    synchronized(queueLock) {
                        val isAlreadyCurrent = _downloadState.value.isDownloading &&
                            _downloadState.value.currentItem?.fileName == item.fileName
                        if (!isAlreadyCurrent && downloadQueue.none { it.fileName == item.fileName }) {
                            downloadQueue.addFirst(item)
                        }
                        _downloadState.value = _downloadState.value.copy(pendingQueue = downloadQueue.toList())
                    }
                    startForegroundNotification(modelName, (_downloadState.value.progress * 100).toInt())
                    ensureQueueProcessorRunning()
                }
            }

            ACTION_ENQUEUE_QUEUE -> {
                val next = synchronized(queueLock) { downloadQueue.peekFirst() } ?: lastActiveItem
                if (next != null) {
                    startForegroundNotification(next.modelName, 0)
                    ensureQueueProcessorRunning()
                }
            }

            ACTION_PAUSE_DOWNLOAD -> pauseDownloadProcess()
            ACTION_CANCEL_DOWNLOAD -> cancelDownloadProcess()
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        handleServiceTimeout()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        handleServiceTimeout()
    }

    private fun handleServiceTimeout() {
        Log.w(TAG, "ModelDownloadService onTimeout: pausing download cleanly before FGS limit")
        pauseDownloadProcess()
    }

    private fun ensureQueueProcessorRunning() {
        if (queueProcessorJob?.isActive == true) return
        queueProcessorJob = serviceScope.launch {
            while (isActive) {
                val nextItem = synchronized(queueLock) {
                    val item = downloadQueue.pollFirst()
                    _downloadState.value = _downloadState.value.copy(pendingQueue = downloadQueue.toList())
                    item
                } ?: break

                lastActiveItem = nextItem
                val ok = downloadSingleItem(nextItem)
                if (!ok) {
                    // Stop processing queue on hard error or pause/cancel
                    return@launch
                }
            }

            withContext(Dispatchers.Main) {
                val finalState = DownloadState(
                    isDownloading = false,
                    isPaused = false,
                    currentItem = null,
                    pendingQueue = emptyList(),
                    progress = 1f,
                    statusText = "Descargas completadas"
                )
                publishStateOnMain(finalState)
                ServiceCompat.stopForeground(this@ModelDownloadService, ServiceCompat.STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
    }

    private suspend fun downloadSingleItem(item: DownloadQueueItem): Boolean {
        if (!item.url.startsWith("https://", ignoreCase = true)) {
            notifyErrorOnMain("Solo se permiten descargas cifradas (HTTPS)")
            return false
        }

        val safeFileName = File(item.fileName).name.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        if (SUPPORTED_EXTENSIONS.none { safeFileName.endsWith(it, ignoreCase = true) }) {
            notifyErrorOnMain("Tipo de archivo de modelo no permitido: $safeFileName")
            return false
        }

        val externalDir = getExternalFilesDir(null)
        if (externalDir == null) {
            notifyErrorOnMain("Almacenamiento no disponible")
            return false
        }

        val targetFile = File(externalDir, safeFileName)
        val partFile = File(externalDir, "$safeFileName.part")
        if (!targetFile.canonicalPath.startsWith(externalDir.canonicalPath) ||
            !partFile.canonicalPath.startsWith(externalDir.canonicalPath)
        ) {
            notifyErrorOnMain("Ruta de archivo no permitida (Path Traversal)")
            return false
        }

        val expectedMin = item.minBytes.coerceAtLeast(16L)

        // Already downloaded & valid? Skip network and notify ready!
        if (targetFile.exists() &&
            targetFile.length() >= expectedMin &&
            ModelHeaderValidator.isValidModelHeader(targetFile, safeFileName)
        ) {
            onItemCompleted(targetFile, item)
            return true
        }

        if (targetFile.exists() && targetFile.length() in 1 until expectedMin && !partFile.exists()) {
            targetFile.renameTo(partFile)
        }

        val existingLen = if (partFile.exists()) partFile.length() else 0L
        val initialPct = if (existingLen > 0 && expectedMin > 0) {
            ((existingLen * 100) / expectedMin).toInt().coerceIn(0, 99)
        } else {
            0
        }

        val remainingCount = synchronized(queueLock) { downloadQueue.size }
        val queueSuffix = if (remainingCount > 0) " (+$remainingCount en cola)" else ""

        withContext(Dispatchers.Main) {
            publishStateOnMain(
                DownloadState(
                    isDownloading = true,
                    isPaused = false,
                    currentItem = item,
                    pendingQueue = synchronized(queueLock) { downloadQueue.toList() },
                    progress = initialPct / 100f,
                    statusText = if (existingLen > 0) {
                        "Reanudando ${item.modelName} ($initialPct%)$queueSuffix"
                    } else {
                        "Conectando: ${item.modelName}$queueSuffix"
                    },
                    downloadedBytes = existingLen,
                    totalBytes = expectedMin
                )
            )
            notificationManager.notify(NOTIFICATION_ID, buildNotification(item.modelName, initialPct, initialPct == 0))
        }

        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        var attempt = 0
        val maxAttempts = 3

        while (attempt < maxAttempts && currentCoroutineContext().isActive) {
            val existingLength = if (partFile.exists()) partFile.length() else 0L
            val requestBuilder = Request.Builder().url(item.url)
            if (existingLength > 0) {
                requestBuilder.header("Range", "bytes=$existingLength-")
            }

            try {
                client.newCall(requestBuilder.build()).execute().use { response ->
                    val code = response.code
                    val isResume = (code == 206)

                    if (code == 416) {
                        val headerCheck = ModelHeaderValidator.validateFile(partFile, safeFileName)
                        if (partFile.exists() &&
                            partFile.length() >= expectedMin &&
                            headerCheck.isValid &&
                            promotePartFile(partFile, targetFile)
                        ) {
                            onItemCompleted(targetFile, item)
                            return true
                        }
                        partFile.delete()
                        attempt++
                        return@use
                    }

                    if (code != 200 && code != 206) {
                        notifyErrorOnMain("Error del servidor: HTTP $code")
                        return false
                    }

                    val body = response.body
                    if (body == null) {
                        notifyErrorOnMain("Cuerpo de respuesta vacío")
                        return false
                    }

                    val contentLength = body.contentLength()
                    val totalLength = when {
                        contentLength <= 0L -> -1L
                        isResume -> existingLength + contentLength
                        else -> contentLength
                    }

                    val inputStream = body.byteStream()
                    val outputStream = FileOutputStream(partFile, isResume)
                    val buffer = ByteArray(32 * 1024)
                    var downloaded = if (isResume) existingLength else 0L
                    var lastProgressUpdate = 0L
                    var lastReportedPercent = -1

                    outputStream.use { out ->
                        inputStream.use { inp ->
                            while (currentCoroutineContext().isActive) {
                                val read = inp.read(buffer)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                val percent = if (totalLength > 0) {
                                    ((downloaded * 100) / totalLength).toInt().coerceIn(0, 100)
                                } else {
                                    0
                                }
                                if ((now - lastProgressUpdate >= 1_000L && percent != lastReportedPercent) ||
                                    (totalLength > 0 && downloaded == totalLength)
                                ) {
                                    withContext(Dispatchers.Main) {
                                        updateProgressOnMain(item, percent, downloaded, totalLength)
                                    }
                                    lastProgressUpdate = now
                                    lastReportedPercent = percent
                                }
                            }
                        }
                    }

                    if (!currentCoroutineContext().isActive) return false

                    val sizeComplete = (totalLength <= 0L || downloaded >= totalLength) &&
                        partFile.length() >= expectedMin
                    if (!sizeComplete) {
                        attempt++
                        Log.w(TAG, "Descarga incompleta ($downloaded / $totalLength bytes), reintentando...")
                        delay(1_500L * attempt)
                        return@use
                    }

                    val headerValidation = ModelHeaderValidator.validateFile(partFile, safeFileName)
                    if (!headerValidation.isValid) {
                        partFile.delete()
                        notifyErrorOnMain("Cabecera inválida ($safeFileName): ${headerValidation.reason}")
                        return false
                    }

                    if (item.expectedSha256.isNotBlank()) {
                        val actualSha = ModelHeaderValidator.computeSha256(partFile)
                        if (!actualSha.equals(item.expectedSha256, ignoreCase = true)) {
                            partFile.delete()
                            notifyErrorOnMain("SHA-256 no coincide para $safeFileName")
                            return false
                        }
                    }

                    if (!promotePartFile(partFile, targetFile)) {
                        notifyErrorOnMain("No se pudo guardar el modelo en almacenamiento")
                        return false
                    }

                    onItemCompleted(targetFile, item)
                    return true
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                attempt++
                Log.w(TAG, "Intento $attempt/$maxAttempts fallido: ${e.message}")
                if (attempt < maxAttempts && currentCoroutineContext().isActive) {
                    withContext(Dispatchers.Main) {
                        val cur = _downloadState.value
                        publishStateOnMain(
                            cur.copy(statusText = "Reconectando (intento $attempt/$maxAttempts)...")
                        )
                    }
                    delay(2_000L * attempt)
                } else if (currentCoroutineContext().isActive) {
                    Log.e(TAG, "Error definitivo descargando ${item.fileName}", e)
                    notifyErrorOnMain("Error de red tras $maxAttempts intentos: ${e.localizedMessage ?: "Conexión perdida"}")
                    return false
                }
            }
        }
        return false
    }

    private suspend fun onItemCompleted(targetFile: File, item: DownloadQueueItem) {
        withContext(Dispatchers.Main) {
            val remaining = synchronized(queueLock) { downloadQueue.toList() }
            val nextStatus = if (remaining.isNotEmpty()) {
                "${item.modelName} listo. Siguiente: ${remaining.first().modelName}..."
            } else {
                "Descarga completada: ${item.modelName}"
            }

            publishStateOnMain(
                DownloadState(
                    isDownloading = remaining.isNotEmpty(),
                    isPaused = false,
                    currentItem = if (remaining.isNotEmpty()) item else null,
                    pendingQueue = remaining,
                    progress = 1.0f,
                    statusText = nextStatus,
                    downloadedBytes = targetFile.length(),
                    totalBytes = targetFile.length()
                )
            )

            val doneNotif = NotificationCompat.Builder(this@ModelDownloadService, CHANNEL_ID)
                .setContentTitle("Modelo descargado")
                .setContentText(nextStatus)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setAutoCancel(remaining.isEmpty())
                .setOngoing(remaining.isNotEmpty())
                .build()
            notificationManager.notify(NOTIFICATION_ID, doneNotif)

            LlamaRepository.onDownloadedModelReady(this@ModelDownloadService, targetFile, item.role)
        }
    }

    private fun updateProgressOnMain(
        item: DownloadQueueItem,
        progressPercent: Int,
        downloadedBytes: Long,
        totalBytes: Long
    ) {
        val remaining = synchronized(queueLock) { downloadQueue.size }
        val suffix = if (remaining > 0) " (+$remaining)" else ""
        notificationManager.notify(
            NOTIFICATION_ID,
            buildNotification(item.modelName + suffix, progressPercent, false)
        )
        publishStateOnMain(
            DownloadState(
                isDownloading = true,
                isPaused = false,
                currentItem = item,
                pendingQueue = synchronized(queueLock) { downloadQueue.toList() },
                progress = (progressPercent / 100f).coerceIn(0f, 1f),
                statusText = "Descargando ${item.modelName} ($progressPercent%)$suffix",
                downloadedBytes = downloadedBytes,
                totalBytes = totalBytes.coerceAtLeast(downloadedBytes)
            )
        )
    }

    private suspend fun notifyErrorOnMain(errorMsg: String) {
        withContext(Dispatchers.Main) {
            queueProcessorJob?.cancel()
            queueProcessorJob = null

            val curItem = lastActiveItem
            val currentModel = curItem?.modelName ?: LlamaRepository.currentDownloadingModelName.ifBlank { "Modelo Nori" }
            val currentPercent = (_downloadState.value.progress * 100).toInt()

            publishStateOnMain(
                _downloadState.value.copy(
                    isDownloading = false,
                    isPaused = true,
                    statusText = "Descarga interrumpida: $errorMsg. Toca Reanudar.",
                    lastError = errorMsg
                )
            )

            val errorNotification = NotificationCompat.Builder(this@ModelDownloadService, CHANNEL_ID)
                .setContentTitle("Descarga interrumpida ($currentModel)")
                .setContentText(errorMsg)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setAutoCancel(true)
                .setOngoing(false)
                .setContentIntent(openAppPendingIntent())
                .setProgress(100, currentPercent, false)
                .addAction(android.R.drawable.ic_media_play, "Reanudar", resumePendingIntent())
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancelar", cancelPendingIntent())
                .build()

            notificationManager.notify(NOTIFICATION_ID, errorNotification)
            ServiceCompat.stopForeground(this@ModelDownloadService, ServiceCompat.STOP_FOREGROUND_DETACH)
            stopSelf()
        }
    }

    private fun pauseDownloadProcess() {
        queueProcessorJob?.cancel()
        queueProcessorJob = null

        val curItem = _downloadState.value.currentItem ?: lastActiveItem
        if (curItem != null) {
            synchronized(queueLock) {
                if (downloadQueue.none { it.fileName == curItem.fileName }) {
                    downloadQueue.addFirst(curItem)
                }
            }
        }

        val currentModel = curItem?.modelName ?: LlamaRepository.currentDownloadingModelName.ifBlank { "Modelo Nori" }
        val currentPercent = (_downloadState.value.progress * 100).toInt()

        publishStateOnMain(
            _downloadState.value.copy(
                isDownloading = false,
                isPaused = true,
                pendingQueue = synchronized(queueLock) { downloadQueue.toList() },
                statusText = "Descarga pausada ($currentPercent%)"
            )
        )

        val pausedNotification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Descarga en pausa: $currentModel")
            .setContentText("$currentPercent% descargado. Toca Reanudar para continuar.")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(openAppPendingIntent())
            .setProgress(100, currentPercent, false)
            .addAction(android.R.drawable.ic_media_play, "Reanudar", resumePendingIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancelar", cancelPendingIntent())
            .build()

        notificationManager.notify(NOTIFICATION_ID, pausedNotification)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        stopSelf()
    }

    private fun cancelDownloadProcess() {
        queueProcessorJob?.cancel()
        queueProcessorJob = null
        synchronized(queueLock) { downloadQueue.clear() }

        val externalDir = getExternalFilesDir(null)
        val targetName = _downloadState.value.currentItem?.fileName ?: LlamaRepository.currentDownloadingFileName
        if (externalDir != null && targetName.isNotBlank()) {
            val partFile = File(externalDir, "$targetName.part")
            if (partFile.exists()) partFile.delete()
        }
        lastActiveItem = null

        publishStateOnMain(
            DownloadState(
                isDownloading = false,
                isPaused = false,
                currentItem = null,
                pendingQueue = emptyList(),
                progress = 0f,
                statusText = "Descarga cancelada"
            )
        )

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun publishStateOnMain(state: DownloadState) {
        _downloadState.value = state
        LlamaRepository.applyDownloadStateOnMain(state)
    }

    private fun promotePartFile(partFile: File, targetFile: File): Boolean {
        if (targetFile.exists() && !targetFile.delete()) {
            Log.w(TAG, "No se pudo eliminar archivo previo ${targetFile.name}")
        }
        if (partFile.renameTo(targetFile)) {
            return true
        }
        return try {
            partFile.inputStream().use { inp ->
                FileOutputStream(targetFile).use { out ->
                    inp.copyTo(out)
                }
            }
            partFile.delete()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Fallo promoviendo archivo temporal ${partFile.name}", e)
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Descargas de Modelos Nori",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Progreso de descarga en segundo plano de modelos LLM"
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun pendingFlags(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
    }

    private fun openAppPendingIntent(): PendingIntent {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(this, 0, openAppIntent, pendingFlags())
    }

    private fun pausePendingIntent(): PendingIntent {
        val pauseIntent = Intent(this, ModelDownloadService::class.java).apply {
            action = ACTION_PAUSE_DOWNLOAD
        }
        return PendingIntent.getService(this, 2, pauseIntent, pendingFlags())
    }

    private fun resumePendingIntent(): PendingIntent {
        val resumeIntent = Intent(this, ModelDownloadService::class.java).apply {
            action = ACTION_RESUME_DOWNLOAD
        }
        return PendingIntent.getService(this, 3, resumeIntent, pendingFlags())
    }

    private fun cancelPendingIntent(): PendingIntent {
        val cancelIntent = Intent(this, ModelDownloadService::class.java).apply {
            action = ACTION_CANCEL_DOWNLOAD
        }
        return PendingIntent.getService(this, 1, cancelIntent, pendingFlags())
    }

    private fun buildNotification(modelName: String, progress: Int, isIndeterminate: Boolean = false): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Descargando $modelName")
            .setContentText(if (isIndeterminate) "Conectando con Hugging Face..." else "$progress% completado")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPendingIntent())
            .setProgress(100, progress, isIndeterminate)
            .addAction(android.R.drawable.ic_media_pause, "Pausar", pausePendingIntent())
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancelar", cancelPendingIntent())
            .build()
    }

    private fun startForegroundNotification(modelName: String, initialProgress: Int) {
        val notification = buildNotification(modelName, initialProgress, initialProgress == 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
