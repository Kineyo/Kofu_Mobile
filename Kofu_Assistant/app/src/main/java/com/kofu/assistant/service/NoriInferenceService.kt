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
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.kofu.assistant.MainActivity
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.TurnMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

data class InferenceTaskStatus(
    val isRunning: Boolean = false,
    val isPaused: Boolean = false,
    val activeRole: ModelRole = ModelRole.CHAT,
    val statusLabel: String = "Listo",
    val currentSection: Int = 0,
    val totalSections: Int = 0,
    val decodeTps: Double = 0.0,
    val temperatureC: Float? = null,
    val thermalState: ThermalState = ThermalState.COOL,
    val activeJobId: String? = null,
    val streamedText: String = "",
    val errorMessage: String? = null
)

/**
 * Foreground Service (`specialUse`) protecting active LLM generation, hot-swaps, and multi-section
 * document jobs against Android LMK (`lmkd`) and UI lifecycle destruction (screen rotation, split-screen,
 * or screen-off operation).
 *
 * Key guarantees (PLAN Section 6.1 & 6.2):
 * - Owns an app-scoped [SupervisorJob] coroutine scope decoupled from Activity/Compose lifecycle.
 * - Acquires a bounded 45-minute [PowerManager.PARTIAL_WAKE_LOCK] released in `finally` / `onDestroy`.
 * - Hosts [ThermalGovernor] and forwards thermal transitions to [LlamaRepository.getModelPool].
 * - Throttles notification updates to <= 1/s with Pause and Cancel [PendingIntent] actions.
 * - Implements `onTimeout` to persist active checkpoint state and call `stopSelf()` cleanly.
 */
class NoriInferenceService : Service() {

    companion object {
        private const val TAG = "NoriService"
        const val CHANNEL_ID = "nori_inference_channel"
        const val NOTIFICATION_ID = 1002

        const val WAKE_LOCK_TIMEOUT_MS = 45L * 60L * 1000L // 45 minutes bounded
        private const val MIN_NOTIFY_INTERVAL_MS = 1_000L // <= 1 update/sec

        const val ACTION_START_TASK = "com.kofu.nori.ACTION_INFERENCE_START"
        const val ACTION_PAUSE_INFERENCE = "com.kofu.nori.ACTION_INFERENCE_PAUSE"
        const val ACTION_CANCEL_INFERENCE = "com.kofu.nori.ACTION_INFERENCE_CANCEL"
        const val ACTION_STOP_SERVICE = "com.kofu.nori.ACTION_INFERENCE_STOP"

        const val EXTRA_LABEL = "extra_label"
        const val EXTRA_JOB_ID = "extra_job_id"

        /** App-scoped SupervisorJob so rotation/backgrounding never cancels generation or swaps. */
        private val inferenceScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

        @Volatile
        private var activeServiceInstance: NoriInferenceService? = null

        @Volatile
        private var activeManagedJob: Job? = null

        @Volatile
        private var onPauseHandler: (() -> Unit)? = null

        @Volatile
        private var onCancelHandler: (() -> Unit)? = null

        private val lastNotificationUpdateMs = AtomicLong(0L)

        private val _taskStatus = MutableStateFlow(InferenceTaskStatus())
        val taskStatus: StateFlow<InferenceTaskStatus> = _taskStatus.asStateFlow()

        private val _thermalSnapshot = MutableStateFlow(ThermalSnapshot())
        val thermalSnapshot: StateFlow<ThermalSnapshot> = _thermalSnapshot.asStateFlow()

        private val _memorySnapshot = MutableStateFlow(MemorySnapshot())
        val memorySnapshot: StateFlow<MemorySnapshot> = _memorySnapshot.asStateFlow()

        fun getThermalGovernor(): ThermalGovernor? = activeServiceInstance?.thermalGovernor

        fun registerPauseCancelHandlers(
            onPause: (() -> Unit)?,
            onCancel: (() -> Unit)?
        ) {
            onPauseHandler = onPause
            onCancelHandler = onCancel
        }

        fun startForegroundForTask(context: Context, label: String, jobId: String? = null) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, NoriInferenceService::class.java).apply {
                action = ACTION_START_TASK
                putExtra(EXTRA_LABEL, label)
                if (jobId != null) putExtra(EXTRA_JOB_ID, jobId)
            }
            _taskStatus.value = _taskStatus.value.copy(
                isRunning = true,
                isPaused = false,
                statusLabel = label,
                activeJobId = jobId,
                errorMessage = null
            )
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    appCtx.startForegroundService(intent)
                } else {
                    appCtx.startService(intent)
                }
            }.onFailure {
                Log.w(TAG, "Unable to start NoriInferenceService foreground", it)
            }
        }

        fun updateProgress(
            label: String,
            role: ModelRole = _taskStatus.value.activeRole,
            currentSection: Int = _taskStatus.value.currentSection,
            totalSections: Int = _taskStatus.value.totalSections,
            decodeTps: Double = _taskStatus.value.decodeTps,
            jobId: String? = _taskStatus.value.activeJobId
        ) {
            val thermal = _thermalSnapshot.value
            val updated = _taskStatus.value.copy(
                isRunning = true,
                activeRole = role,
                statusLabel = label,
                currentSection = currentSection,
                totalSections = totalSections,
                decodeTps = decodeTps,
                temperatureC = thermal.temperatureC,
                thermalState = thermal.state,
                activeJobId = jobId
            )
            _taskStatus.value = updated
            activeServiceInstance?.notifyProgressThrottled(updated)
        }

        fun markTaskFinished(context: Context? = null, errorMessage: String? = null) {
            _taskStatus.value = _taskStatus.value.copy(
                isRunning = false,
                isPaused = false,
                statusLabel = if (errorMessage != null) "Error" else "Listo",
                errorMessage = errorMessage
            )
            activeServiceInstance?.releaseWakeLockSafely()
            if (context != null) {
                runCatching {
                    val intent = Intent(context.applicationContext, NoriInferenceService::class.java).apply {
                        action = ACTION_STOP_SERVICE
                    }
                    context.applicationContext.startService(intent)
                }
            } else {
                activeServiceInstance?.stopForegroundAndSelf()
            }
        }

        fun pauseActiveTask(context: Context) {
            val intent = Intent(context.applicationContext, NoriInferenceService::class.java).apply {
                action = ACTION_PAUSE_INFERENCE
            }
            runCatching { context.applicationContext.startService(intent) }
                .onFailure { handlePauseDirect(context.applicationContext) }
        }

        fun cancelActiveTask(context: Context) {
            val intent = Intent(context.applicationContext, NoriInferenceService::class.java).apply {
                action = ACTION_CANCEL_INFERENCE
            }
            runCatching { context.applicationContext.startService(intent) }
                .onFailure { handleCancelDirect(context.applicationContext) }
        }

        /**
         * Runs any long-lived generation or document orchestration job on the service-owned
         * [SupervisorJob] with foreground service protection and bounded WakeLock cleanup.
         */
        fun launchManagedJob(
            context: Context,
            label: String,
            role: ModelRole = ModelRole.DOCUMENT,
            jobId: String? = null,
            block: suspend CoroutineScope.() -> Unit
        ): Job {
            val appCtx = context.applicationContext
            activeManagedJob?.cancel(CancellationException("Replaced by new task: $label"))
            startForegroundForTask(appCtx, label, jobId)
            _taskStatus.value = _taskStatus.value.copy(activeRole = role)

            val job = inferenceScope.launch {
                try {
                    block()
                    markTaskFinished(appCtx)
                } catch (ce: CancellationException) {
                    markTaskFinished(appCtx)
                    throw ce
                } catch (e: Exception) {
                    Log.e(TAG, "Managed inference job failed: $label", e)
                    markTaskFinished(appCtx, errorMessage = e.localizedMessage ?: "Error de inferencia")
                } finally {
                    activeServiceInstance?.releaseWakeLockSafely()
                }
            }
            activeManagedJob = job
            return job
        }

        /**
         * Launches a chat streaming generation on the service's [SupervisorJob] so screen rotation
         * or switching apps never aborts generation.
         */
        fun launchChatGeneration(
            context: Context,
            history: List<TurnMessage>,
            maxTokensOverride: Int? = null,
            onToken: ((String) -> Unit)? = null,
            onComplete: ((String) -> Unit)? = null,
            onError: ((String) -> Unit)? = null
        ): Job {
            val appCtx = context.applicationContext
            return launchManagedJob(
                context = appCtx,
                label = "Generando respuesta (Chat)",
                role = ModelRole.CHAT
            ) {
                val acc = StringBuilder()
                _taskStatus.value = _taskStatus.value.copy(streamedText = "")
                try {
                    LlamaRepository.generateChatStream(
                        history = history,
                        maxTokensOverride = maxTokensOverride
                    ).collect { token ->
                        acc.append(token)
                        onToken?.invoke(token)
                        _taskStatus.value = _taskStatus.value.copy(
                            streamedText = acc.toString(),
                            decodeTps = LlamaRepository.debugMetrics.decodeTps
                        )
                        activeServiceInstance?.notifyProgressThrottled(_taskStatus.value)
                    }
                    onComplete?.invoke(acc.toString())
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    onError?.invoke(e.localizedMessage ?: "Error en generación")
                    throw e
                }
            }
        }

        private fun handlePauseDirect(appCtx: Context) {
            val jobId = _taskStatus.value.activeJobId
            if (!jobId.isNullOrBlank()) {
                NoriCheckpointStore(appCtx).markStatus(jobId, JobStatus.PAUSED_USER)
            }
            onPauseHandler?.invoke()
            LlamaRepository.cancelGeneration()
            activeManagedJob?.cancel(CancellationException("Paused by user"))
            _taskStatus.value = _taskStatus.value.copy(
                isRunning = false,
                isPaused = true,
                statusLabel = "Pausado"
            )
        }

        private fun handleCancelDirect(appCtx: Context) {
            onCancelHandler?.invoke()
            LlamaRepository.cancelGeneration()
            activeManagedJob?.cancel(CancellationException("Cancelled by user"))
            _taskStatus.value = _taskStatus.value.copy(
                isRunning = false,
                isPaused = false,
                statusLabel = "Cancelado"
            )
        }
    }

    private lateinit var notificationManager: NotificationManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var thermalGovernor: ThermalGovernor? = null
    private var telemetryPollJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        activeServiceInstance = this
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()

        val pool = LlamaRepository.ensurePoolInitialized(applicationContext)
        thermalGovernor = ThermalGovernor(applicationContext) { snap ->
            _thermalSnapshot.value = snap
            pool.onThermalStateChanged(snap.state)
            LlamaRepository.updateThermalTelemetry(snap)
            _taskStatus.value = _taskStatus.value.copy(
                temperatureC = snap.temperatureC,
                thermalState = snap.state
            )
            notifyProgressThrottled(_taskStatus.value)
        }.also { it.start() }

        // Periodic thermal + memory sampling while service is alive
        telemetryPollJob = inferenceScope.launch {
            while (isActive) {
                val tSnap = thermalGovernor?.pollNow()
                if (tSnap != null) {
                    _thermalSnapshot.value = tSnap
                    LlamaRepository.updateThermalTelemetry(tSnap)
                }
                val mSnap = MemoryGuard.sample(applicationContext)
                _memorySnapshot.value = mSnap
                delay(5_000L)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_TASK -> {
                val label = intent.getStringExtra(EXTRA_LABEL) ?: "Generando en segundo plano"
                val jobId = intent.getStringExtra(EXTRA_JOB_ID)
                _taskStatus.value = _taskStatus.value.copy(
                    isRunning = true,
                    isPaused = false,
                    statusLabel = label,
                    activeJobId = jobId ?: _taskStatus.value.activeJobId
                )
                acquireBoundedWakeLock()
                startForegroundCompat(buildNotification(_taskStatus.value))
            }
            ACTION_PAUSE_INFERENCE -> {
                handlePauseDirect(applicationContext)
                releaseWakeLockSafely()
                stopForegroundAndSelf()
            }
            ACTION_CANCEL_INFERENCE -> {
                handleCancelDirect(applicationContext)
                releaseWakeLockSafely()
                stopForegroundAndSelf()
            }
            ACTION_STOP_SERVICE -> {
                releaseWakeLockSafely()
                stopForegroundAndSelf()
            }
            else -> {
                if (_taskStatus.value.isRunning) {
                    startForegroundCompat(buildNotification(_taskStatus.value))
                }
            }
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
        Log.w(TAG, "ForegroundService onTimeout invoked: persisting checkpoint and stopping cleanly")
        val jobId = _taskStatus.value.activeJobId
        if (!jobId.isNullOrBlank()) {
            NoriCheckpointStore(applicationContext).markStatus(
                jobId = jobId,
                status = JobStatus.PAUSED_USER,
                error = "Pausado por límite de tiempo de servicio Android"
            )
        }
        onPauseHandler?.invoke()
        LlamaRepository.cancelGeneration()
        activeManagedJob?.cancel(CancellationException("FGS onTimeout"))
        _taskStatus.value = _taskStatus.value.copy(
            isRunning = false,
            isPaused = true,
            statusLabel = "Pausado (checkpoint guardado)"
        )
        releaseWakeLockSafely()
        stopForegroundAndSelf()
    }

    override fun onDestroy() {
        telemetryPollJob?.cancel()
        telemetryPollJob = null
        thermalGovernor?.stop()
        thermalGovernor = null
        releaseWakeLockSafely()
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireBoundedWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ExperimentoNori:InferenceWakeLock").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let { wl ->
                if (!wl.isHeld) {
                    wl.acquire(WAKE_LOCK_TIMEOUT_MS)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Unable to acquire PARTIAL_WAKE_LOCK", e)
        }
    }

    private fun releaseWakeLockSafely() {
        try {
            wakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing PARTIAL_WAKE_LOCK", e)
        }
    }

    private fun stopForegroundAndSelf() {
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        lastNotificationUpdateMs.set(System.currentTimeMillis())
    }

    private fun notifyProgressThrottled(status: InferenceTaskStatus) {
        if (!status.isRunning) return
        val now = System.currentTimeMillis()
        val prev = lastNotificationUpdateMs.get()
        if ((now - prev) < MIN_NOTIFY_INTERVAL_MS) return
        if (lastNotificationUpdateMs.compareAndSet(prev, now)) {
            runCatching {
                notificationManager.notify(NOTIFICATION_ID, buildNotification(status))
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Inferencia y Documentos Nori",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Generación offline de chat y documentos en segundo plano"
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

    private fun buildNotification(status: InferenceTaskStatus): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(this, 10, openAppIntent, pendingFlags())

        val pausePi = PendingIntent.getService(
            this,
            11,
            Intent(this, NoriInferenceService::class.java).apply { action = ACTION_PAUSE_INFERENCE },
            pendingFlags()
        )
        val cancelPi = PendingIntent.getService(
            this,
            12,
            Intent(this, NoriInferenceService::class.java).apply { action = ACTION_CANCEL_INFERENCE },
            pendingFlags()
        )

        val slotTag = if (status.activeRole == ModelRole.DOCUMENT) "Nori-Muda" else "Gemma IT"
        val secPart = if (status.totalSections > 0) "Sec ${status.currentSection}/${status.totalSections}" else status.statusLabel
        val tpsPart = if (status.decodeTps > 0.1) " · ${"%.1f".format(status.decodeTps)} t/s" else ""
        val tempPart = status.temperatureC?.let { " · ${"%.1f".format(it)}°C" } ?: ""
        val contentText = "$slotTag · $secPart$tpsPart$tempPart"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Experimento Nori activo")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPi)
            .addAction(android.R.drawable.ic_media_pause, "Pausar", pausePi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancelar", cancelPi)

        if (status.totalSections > 0) {
            builder.setProgress(status.totalSections, status.currentSection.coerceIn(0, status.totalSections), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        return builder.build()
    }
}
