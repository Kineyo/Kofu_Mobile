package com.kofu.assistant.ui

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Style
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kofu.assistant.BuildConfig
import com.kofu.assistant.NoriFileActions
import com.kofu.assistant.R
import com.kofu.assistant.data.ChatCacheManager
import com.kofu.assistant.data.ChatMessageData
import com.kofu.assistant.data.ChatSession
import com.kofu.assistant.data.KofuEditionProfile
import com.kofu.assistant.data.rag.AttachedSource
import com.kofu.assistant.data.rag.IngestOutcome
import com.kofu.assistant.docs.DocumentGenerationRequest
import com.kofu.assistant.docs.DocumentJobProgress
import com.kofu.assistant.docs.DocumentLengthPreset
import com.kofu.assistant.docs.DocumentOrchestrationResult
import com.kofu.assistant.docs.NoriDocFormat
import com.kofu.assistant.docs.NoriDocumentOrchestrator
import com.kofu.assistant.docs.StyleGuide
import com.kofu.assistant.docs.TemplateItem
import com.kofu.assistant.engine.ComposerChip
import com.kofu.assistant.engine.DocumentFormat
import com.kofu.assistant.engine.DocumentLengthTier
import com.kofu.assistant.engine.IntentType
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.engine.NoriIntentRouter
import com.kofu.assistant.engine.PoolState
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.ModelDownloadService
import com.kofu.assistant.service.NoriInferenceService
import com.kofu.assistant.ui.components.DebugHud
import com.kofu.assistant.ui.components.SettingsDialog
import com.kofu.assistant.ui.components.TermsDialog
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.KofuFontScale
import com.kofu.assistant.ui.theme.KofuThemeMode
import com.kofu.assistant.ui.theme.LocalKofuColors
import com.kofu.assistant.ui.theme.LocalKofuFontScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID

enum class MessageSender { USER, KOFU }

data class ChatMessage(
    val id: String = UUID.randomUUID().toString(),
    val sender: MessageSender,
    val text: String,
    val isPending: Boolean = false,
    val isSystemNotice: Boolean = false
)

data class EmbeddedDocumentCardData(
    val id: String = UUID.randomUUID().toString(),
    val sessionId: String,
    val docId: String,
    val title: String,
    val format: NoriDocFormat,
    val pageCount: Int,
    val wordCount: Int,
    val ragSources: List<String> = emptyList(),
    val createdAtMs: Long = System.currentTimeMillis()
)

data class PendingHandoffPill(
    val sessionId: String,
    val label: String,
    val suggestedFormat: DocumentFormat,
    val sourcePrompt: String
)

private val NORI_QUICK_PROMPTS = listOf(
    "Redacta un informe APA 7 de 4 páginas sobre IA local y privacidad",
    "Crea una presentación PowerPoint sobre energías renovables en 8 diapositivas",
    "Genera un presupuesto anual en Excel con fórmulas SUM y totales",
    "Tengo una tarea sobre arquitectura de procesadores ARM móviles"
)

private const val WELCOME_MESSAGE =
    "Estudio Móvil Nori listo. Conversa con Gemma IT o crea documentos APA 7, Excel y PowerPoint 100% offline."

/**
 * App-scoped reactive chat & document hub completely decoupled from Compose `rememberCoroutineScope()`.
 *
 * Guarantees (PLAN Section 2 #3 & #4):
 * - Generation, model hot-swap, and document orchestration run inside [NoriInferenceService]
 *   on a process-wide [SupervisorJob], surviving screen rotation, split-screen, tab switches, and screen-off.
 * - Incoming tokens are buffered in a [StringBuilder] and coalesced to Compose UI every 65 ms (~15 fps),
 *   eliminating per-token list copies and scroll churn.
 */
object NoriChatHub {
    private const val COALESCE_INTERVAL_MS = 65L
    private val ioScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _sessions = MutableStateFlow<List<ChatSession>>(emptyList())
    val sessions: StateFlow<List<ChatSession>> = _sessions.asStateFlow()

    private val _activeSessionId = MutableStateFlow("")
    val activeSessionId: StateFlow<String> = _activeSessionId.asStateFlow()

    private val _isChatStreaming = MutableStateFlow(false)
    val isChatStreaming: StateFlow<Boolean> = _isChatStreaming.asStateFlow()

    private val _streamingSessionId = MutableStateFlow<String?>(null)
    val streamingSessionId: StateFlow<String?> = _streamingSessionId.asStateFlow()

    private val _streamingText = MutableStateFlow("")
    val streamingText: StateFlow<String> = _streamingText.asStateFlow()

    private val _embeddedDocCards = MutableStateFlow<List<EmbeddedDocumentCardData>>(emptyList())
    val embeddedDocCards: StateFlow<List<EmbeddedDocumentCardData>> = _embeddedDocCards.asStateFlow()

    private val _pendingHandoff = MutableStateFlow<PendingHandoffPill?>(null)
    val pendingHandoff: StateFlow<PendingHandoffPill?> = _pendingHandoff.asStateFlow()

    private val _attachmentsRevision = MutableStateFlow(0)
    val attachmentsRevision: StateFlow<Int> = _attachmentsRevision.asStateFlow()

    @Volatile
    private var initialized = false

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val loaded = ChatCacheManager.loadSessions(context.applicationContext)
            _sessions.value = loaded.map { it.copy(messages = it.messages.toMutableList()) }
            _activeSessionId.value = loaded.firstOrNull()?.id ?: ""
            initialized = true
        }
    }

    fun selectSession(sessionId: String) {
        _activeSessionId.value = sessionId
    }

    fun createNewSession(context: Context) {
        val fresh = ChatSession(
            title = "Nueva conversación",
            messages = mutableListOf(
                ChatMessageData(sender = "NORI", text = WELCOME_MESSAGE, isSystemNotice = true)
            )
        )
        val updated = listOf(fresh) + _sessions.value
        _sessions.value = updated
        _activeSessionId.value = fresh.id
        _pendingHandoff.value = null
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun clearActiveSession(context: Context) {
        val targetId = _activeSessionId.value
        val updated = _sessions.value.map { s ->
            if (s.id == targetId) {
                s.copy(
                    updatedAt = System.currentTimeMillis(),
                    messages = mutableListOf(
                        ChatMessageData(sender = "NORI", text = WELCOME_MESSAGE, isSystemNotice = true)
                    )
                )
            } else s
        }
        _sessions.value = updated
        _embeddedDocCards.value = _embeddedDocCards.value.filterNot { it.sessionId == targetId }
        if (_pendingHandoff.value?.sessionId == targetId) {
            _pendingHandoff.value = null
        }
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun togglePin(context: Context, sessionId: String) {
        val updated = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(isPinned = !s.isPinned, updatedAt = System.currentTimeMillis()) else s
        }
        _sessions.value = updated
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun toggleArchive(context: Context, sessionId: String) {
        val updated = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(isArchived = !s.isArchived, updatedAt = System.currentTimeMillis()) else s
        }
        _sessions.value = updated
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun renameSession(context: Context, sessionId: String, newTitle: String) {
        val trimmed = newTitle.trim()
        if (trimmed.isBlank()) return
        val updated = _sessions.value.map { s ->
            if (s.id == sessionId) s.copy(title = trimmed, updatedAt = System.currentTimeMillis()) else s
        }
        _sessions.value = updated
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun deleteSession(context: Context, sessionId: String) {
        val remaining = _sessions.value.filterNot { it.id == sessionId }.toMutableList()
        if (remaining.isEmpty()) {
            remaining.add(
                ChatSession(
                    title = "Nueva conversación",
                    messages = mutableListOf(
                        ChatMessageData(sender = "NORI", text = WELCOME_MESSAGE, isSystemNotice = true)
                    )
                )
            )
        }
        _sessions.value = remaining
        if (_activeSessionId.value == sessionId) {
            _activeSessionId.value = remaining.first().id
        }
        ChatCacheManager.saveSessionsAsync(context.applicationContext, remaining)
    }

    fun bumpAttachmentsRevision() {
        _attachmentsRevision.value = _attachmentsRevision.value + 1
    }

    fun dismissHandoff() {
        _pendingHandoff.value = null
    }

    fun appendMessageToSession(context: Context, sessionId: String, msg: ChatMessageData, maybeTitleFromUser: Boolean = false) {
        val updated = _sessions.value.map { s ->
            if (s.id == sessionId) {
                val nextTitle = if (maybeTitleFromUser &&
                    (s.title == "Conversación inicial" || s.title == "Nueva conversación")
                ) {
                    if (msg.text.length > 28) msg.text.take(28) + "..." else msg.text
                } else {
                    s.title
                }
                val nextMsgs = s.messages.toMutableList().apply { add(msg) }
                s.copy(title = nextTitle, updatedAt = System.currentTimeMillis(), messages = nextMsgs)
            } else s
        }
        _sessions.value = updated
        ChatCacheManager.saveSessionsAsync(context.applicationContext, updated)
    }

    fun sendUserInput(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        rawText: String,
        explicitChip: ComposerChip,
        templatePath: String?,
        templateName: String?,
        styleGuideId: String?
    ) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val trimmed = rawText.trim()
        if (trimmed.isBlank()) return
        if (_isChatStreaming.value || NoriInferenceService.taskStatus.value.isRunning) return

        val sessionId = _activeSessionId.value.ifBlank {
            _sessions.value.firstOrNull()?.id ?: run {
                createNewSession(appCtx)
                _activeSessionId.value
            }
        }

        appendMessageToSession(
            context = appCtx,
            sessionId = sessionId,
            msg = ChatMessageData(sender = "USER", text = trimmed),
            maybeTitleFromUser = true
        )
        _pendingHandoff.value = null

        val route = NoriIntentRouter.route(userText = trimmed, explicitChip = explicitChip)
        if (route.intent == IntentType.DOC_GEN) {
            val docFmt = mapRouterFormatToDocFormat(route.format)
            val lengthPreset = when (route.lengthTier) {
                DocumentLengthTier.SHORT -> DocumentLengthPreset.SHORT
                DocumentLengthTier.MEDIUM -> DocumentLengthPreset.MEDIUM
                DocumentLengthTier.LONG -> DocumentLengthPreset.LONG
            }
            launchDocumentGeneration(
                context = appCtx,
                orchestrator = orchestrator,
                sessionId = sessionId,
                topic = trimmed,
                format = docFmt,
                length = lengthPreset,
                templatePath = templatePath,
                templateName = templateName,
                styleGuideId = styleGuideId,
                targetSectionsOverride = route.requestedSlides ?: route.requestedPages
            )
            return
        }

        // CHAT path (with optional Layer 3 ambiguous handoff pill)
        val suggestedPill = if (!route.suggestedActionLabel.isNullOrBlank()) {
            PendingHandoffPill(
                sessionId = sessionId,
                label = route.suggestedActionLabel,
                suggestedFormat = route.suggestedFormat ?: DocumentFormat.DOCX,
                sourcePrompt = trimmed
            )
        } else null

        launchChatTurn(
            context = appCtx,
            sessionId = sessionId,
            handoffCandidate = suggestedPill
        )
    }

    fun triggerHandoffToDocument(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        pill: PendingHandoffPill,
        templatePath: String?,
        templateName: String?,
        styleGuideId: String?
    ) {
        _pendingHandoff.value = null
        launchDocumentGeneration(
            context = context.applicationContext,
            orchestrator = orchestrator,
            sessionId = pill.sessionId,
            topic = pill.sourcePrompt,
            format = mapRouterFormatToDocFormat(pill.suggestedFormat),
            length = DocumentLengthPreset.SHORT,
            templatePath = templatePath,
            templateName = templateName,
            styleGuideId = styleGuideId,
            targetSectionsOverride = null
        )
    }

    private fun launchChatTurn(
        context: Context,
        sessionId: String,
        handoffCandidate: PendingHandoffPill?
    ) {
        val appCtx = context.applicationContext
        val currentSession = _sessions.value.find { it.id == sessionId } ?: return
        val rawTurns = currentSession.messages
            .filter { !it.isSystemNotice && it.text.isNotBlank() }
            .map { TurnMessage(if (it.sender == "USER") "user" else "model", it.text) }
        val historyTurns = LlamaRepository.filterInferenceHistory(rawTurns, WELCOME_MESSAGE)

        _isChatStreaming.value = true
        _streamingSessionId.value = sessionId
        _streamingText.value = ""

        NoriInferenceService.registerPauseCancelHandlers(
            onPause = { LlamaRepository.cancelGeneration() },
            onCancel = { LlamaRepository.cancelGeneration() }
        )

        NoriInferenceService.launchManagedJob(
            context = appCtx,
            label = "Gemma IT · Chat",
            role = ModelRole.CHAT
        ) {
            val bufferLock = Any()
            val tokenBuffer = StringBuilder(256)
            var dirty = false

            // Token coalescing ticker: emits StringBuilder snapshot every 65 ms (~15 fps)
            val coalesceJob = launch {
                while (isActive) {
                    delay(COALESCE_INTERVAL_MS)
                    val snapshot = synchronized(bufferLock) {
                        if (dirty) {
                            dirty = false
                            tokenBuffer.toString()
                        } else null
                    }
                    if (snapshot != null) {
                        _streamingText.value = snapshot
                    }
                }
            }

            try {
                LlamaRepository.generateChatStream(
                    history = historyTurns,
                    role = ModelRole.CHAT
                ).collect { chunk ->
                    synchronized(bufferLock) {
                        tokenBuffer.append(chunk)
                        dirty = true
                    }
                }
                coalesceJob.cancel()
                val finalText = synchronized(bufferLock) { tokenBuffer.toString() }.trim()
                val committed = finalText.ifBlank { "Sin respuesta del motor." }
                appendMessageToSession(
                    context = appCtx,
                    sessionId = sessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = committed,
                        isSystemNotice = finalText.isBlank()
                    )
                )
                if (handoffCandidate != null && finalText.isNotBlank()) {
                    _pendingHandoff.value = handoffCandidate
                }
            } catch (_: CancellationException) {
                coalesceJob.cancel()
                val partial = synchronized(bufferLock) { tokenBuffer.toString() }.trim()
                appendMessageToSession(
                    context = appCtx,
                    sessionId = sessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = if (partial.isNotBlank()) partial else "[Generación detenida]",
                        isSystemNotice = partial.isBlank()
                    )
                )
            } catch (e: Exception) {
                coalesceJob.cancel()
                appendMessageToSession(
                    context = appCtx,
                    sessionId = sessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = "Error de motor: ${e.localizedMessage ?: "Fallo de inferencia"}",
                        isSystemNotice = true
                    )
                )
            } finally {
                _isChatStreaming.value = false
                _streamingSessionId.value = null
                _streamingText.value = ""
            }
        }
    }

    fun launchDocumentGeneration(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        sessionId: String = _activeSessionId.value,
        topic: String,
        format: NoriDocFormat,
        length: DocumentLengthPreset,
        templatePath: String? = null,
        templateName: String? = null,
        styleGuideId: String? = null,
        targetSectionsOverride: Int? = null
    ) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val effectiveSessionId = sessionId.ifBlank { _sessions.value.firstOrNull()?.id ?: "" }

        // Build compact chat briefing from recent turns for CHAT -> DOCUMENT handoff
        val pool = LlamaRepository.ensurePoolInitialized(appCtx)
        val recentTurns = _sessions.value.find { it.id == effectiveSessionId }
            ?.messages
            ?.filter { !it.isSystemNotice && it.text.isNotBlank() }
            ?.map { TurnMessage(if (it.sender == "USER") "user" else "model", it.text) }
            .orEmpty()
        val briefing = pool.buildChatBriefing(recentTurns, maxTurns = 4)

        NoriInferenceService.registerPauseCancelHandlers(
            onPause = { orchestrator.pauseActiveJob() },
            onCancel = { orchestrator.cancelActiveJob() }
        )

        NoriInferenceService.launchManagedJob(
            context = appCtx,
            label = "Nori-Muda · ${format.displayLabel}",
            role = ModelRole.DOCUMENT
        ) {
            val req = DocumentGenerationRequest(
                topic = topic,
                format = format,
                length = length,
                templatePath = templatePath,
                templateName = templateName,
                styleGuideId = styleGuideId,
                chatBriefing = briefing,
                targetSectionsOverride = targetSectionsOverride
            )
            val result = orchestrator.generateDocument(req)
            handleOrchestrationResult(appCtx, effectiveSessionId, result)
        }
    }

    fun resumeCheckpoint(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        jobId: String,
        title: String
    ) {
        val appCtx = context.applicationContext
        ensureInitialized(appCtx)
        val effectiveSessionId = _activeSessionId.value.ifBlank { _sessions.value.firstOrNull()?.id ?: "" }

        NoriInferenceService.registerPauseCancelHandlers(
            onPause = { orchestrator.pauseActiveJob() },
            onCancel = { orchestrator.cancelActiveJob() }
        )
        NoriInferenceService.launchManagedJob(
            context = appCtx,
            label = "Reanudando ${title.take(28)}",
            role = ModelRole.DOCUMENT,
            jobId = jobId
        ) {
            val result = orchestrator.resumeFromCheckpoint(jobId)
            handleOrchestrationResult(appCtx, effectiveSessionId, result)
        }
    }

    private fun handleOrchestrationResult(
        appCtx: Context,
        effectiveSessionId: String,
        result: DocumentOrchestrationResult
    ) {
        when (result) {
            is DocumentOrchestrationResult.Completed -> {
                val card = EmbeddedDocumentCardData(
                    sessionId = effectiveSessionId,
                    docId = result.docId,
                    title = result.meta.title,
                    format = result.meta.format,
                    pageCount = result.meta.pageCount,
                    wordCount = result.meta.wordCount,
                    ragSources = result.ragSources
                )
                _embeddedDocCards.value = _embeddedDocCards.value + card
                appendMessageToSession(
                    context = appCtx,
                    sessionId = effectiveSessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = "Documento generado: \"${result.meta.title}\" (${result.meta.format.displayLabel}, ${result.meta.pageCount} págs, ${result.meta.wordCount} palabras).",
                        isSystemNotice = false
                    )
                )
            }
            is DocumentOrchestrationResult.Paused -> {
                appendMessageToSession(
                    context = appCtx,
                    sessionId = effectiveSessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = "Documento pausado con checkpoint (${result.checkpoint.currentSectionIndex}/${result.checkpoint.totalSections}): ${result.reason}. Puedes reanudarlo en la pestaña Documentos.",
                        isSystemNotice = true
                    )
                )
            }
            is DocumentOrchestrationResult.InsufficientEvidence -> {
                appendMessageToSession(
                    context = appCtx,
                    sessionId = effectiveSessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = "Evidencia RAG insuficiente para completar sin inventar datos. Adjunta una fuente (.docx/.txt/.csv) sobre: ${result.missingTopics.joinToString(", ")}.",
                        isSystemNotice = true
                    )
                )
            }
            is DocumentOrchestrationResult.Failed -> {
                appendMessageToSession(
                    context = appCtx,
                    sessionId = effectiveSessionId,
                    msg = ChatMessageData(
                        sender = "NORI",
                        text = "Error generando documento: ${result.reason}",
                        isSystemNotice = true
                    )
                )
            }
        }
    }

    fun stopActiveGeneration(context: Context, orchestrator: NoriDocumentOrchestrator) {
        orchestrator.cancelActiveJob()
        NoriInferenceService.cancelActiveTask(context.applicationContext)
    }

    fun attachFileUriAsync(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        uri: android.net.Uri,
        onFeedback: (String) -> Unit
    ) {
        val appCtx = context.applicationContext
        ioScope.launch {
            val outcome = orchestrator.attachments.addAttachment(appCtx, uri)
            bumpAttachmentsRevision()
            val msg = when (outcome) {
                is IngestOutcome.Success ->
                    "Fuente adjuntada: ${outcome.source.filename} (${outcome.source.chunkCount} fragmentos RAG)"
                is IngestOutcome.UnsupportedDeferred -> outcome.message
                is IngestOutcome.Error -> outcome.message
            }
            withContext(Dispatchers.Main) {
                onFeedback(msg)
            }
        }
    }

    fun exportCardAndRun(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        docId: String,
        extension: String,
        share: Boolean
    ) {
        val appCtx = context.applicationContext
        ioScope.launch {
            val snap = orchestrator.documents.load(docId)
            if (snap == null) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(appCtx, "No se encontró el documento", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val res = NoriFileActions.exportSnapshotToFile(appCtx, snap, extension, docId)
            withContext(Dispatchers.Main) {
                res.fold(
                    onSuccess = { file ->
                        if (share) {
                            NoriFileActions.shareFile(context, file)
                        } else {
                            NoriFileActions.openFile(context, file)
                        }
                    },
                    onFailure = { err ->
                        Toast.makeText(appCtx, "Error exportando .$extension: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                )
            }
        }
    }

    private fun mapRouterFormatToDocFormat(fmt: DocumentFormat?): NoriDocFormat {
        return when (fmt) {
            DocumentFormat.XLSX -> NoriDocFormat.XLSX
            DocumentFormat.PPTX -> NoriDocFormat.PPTX
            else -> NoriDocFormat.DOCX
        }
    }
}

@Composable
fun ChatScreen(
    repository: LlamaRepository,
    orchestrator: NoriDocumentOrchestrator = NoriDocumentOrchestrator.getInstance(LocalContext.current),
    themeMode: KofuThemeMode = KofuThemeMode.OLED_BLACK,
    onChangeThemeMode: (KofuThemeMode) -> Unit = {},
    fontScale: KofuFontScale = KofuFontScale.STANDARD,
    onChangeFontScale: (KofuFontScale) -> Unit = {},
    selectedTemplatePath: String? = null,
    selectedTemplateName: String? = null,
    selectedStyleGuideId: String? = null,
    onSelectTemplate: (String?, String?) -> Unit = { _, _ -> },
    onSelectStyleGuide: (String?) -> Unit = {},
    onOpenEditor: (String) -> Unit = {},
    onNavigateToModels: () -> Unit = {}
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope() // Used ONLY for UI drawer animation, NEVER for model loading or inference!
    val listState = rememberLazyListState()
    val colors = LocalKofuColors.current
    val currentFontScale = LocalKofuFontScale.current
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)

    LaunchedEffect(Unit) {
        NoriChatHub.ensureInitialized(context)
    }

    val pool = remember(context) { repository.ensurePoolInitialized(context) }
    val poolState by pool.poolState.collectAsState()
    val poolBindings by pool.bindingsFlow.collectAsState()
    val debugMetrics by repository.debugMetricsFlow.collectAsState()
    val downloadState by ModelDownloadService.downloadState.collectAsState()
    val docProgress by orchestrator.progress.collectAsState()
    val serviceStatus by NoriInferenceService.taskStatus.collectAsState()

    val sessions by NoriChatHub.sessions.collectAsState()
    val activeSessionId by NoriChatHub.activeSessionId.collectAsState()
    val isChatStreaming by NoriChatHub.isChatStreaming.collectAsState()
    val streamingSessionId by NoriChatHub.streamingSessionId.collectAsState()
    val coalescedStreamText by NoriChatHub.streamingText.collectAsState()
    val allEmbeddedCards by NoriChatHub.embeddedDocCards.collectAsState()
    val pendingHandoff by NoriChatHub.pendingHandoff.collectAsState()
    val attachmentsRevision by NoriChatHub.attachmentsRevision.collectAsState()

    val attachedSources: List<AttachedSource> = remember(attachmentsRevision) {
        orchestrator.attachments.listAttachments()
    }

    val currentSession = remember(sessions, activeSessionId) {
        sessions.find { it.id == activeSessionId } ?: sessions.firstOrNull()
    }
    val sessionMessages = remember(currentSession) {
        currentSession?.messages?.map {
            ChatMessage(
                id = it.id,
                sender = if (it.sender == "USER") MessageSender.USER else MessageSender.KOFU,
                text = it.text,
                isSystemNotice = it.isSystemNotice || it.text == WELCOME_MESSAGE
            )
        } ?: listOf(ChatMessage(sender = MessageSender.KOFU, text = WELCOME_MESSAGE, isSystemNotice = true))
    }
    val sessionCards = remember(allEmbeddedCards, currentSession?.id) {
        allEmbeddedCards.filter { it.sessionId == currentSession?.id }
    }

    var inputText by rememberSaveable { mutableStateOf("") }
    var selectedChip by rememberSaveable { mutableStateOf(ComposerChip.AUTO) }
    var showSettingsDialog by remember { mutableStateOf(false) }
    var showTermsDialog by remember { mutableStateOf(false) }
    var showTemplatePickerDialog by remember { mutableStateOf(false) }

    val isGenerating = isChatStreaming || serviceStatus.isRunning
    val isCurrentSessionStreaming = isChatStreaming && streamingSessionId == currentSession?.id
    val hasActiveLiveDoc = docProgress != null && serviceStatus.isRunning && serviceStatus.activeRole == ModelRole.DOCUMENT

    val engineReady = repository.isModelLoaded ||
        poolState is PoolState.Ready ||
        poolState is PoolState.Cooldown ||
        poolState is PoolState.Generating ||
        poolBindings.isNotEmpty()

    val attachSourceLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            NoriChatHub.attachFileUriAsync(context, orchestrator, uri) { feedback ->
                Toast.makeText(context, feedback, Toast.LENGTH_LONG).show()
            }
        }
    }

    // Scroll only on new message / card count changes (never per token!)
    LaunchedEffect(sessionMessages.size, sessionCards.size, isCurrentSessionStreaming, hasActiveLiveDoc) {
        val totalItems = sessionMessages.size + sessionCards.size +
            (if (isCurrentSessionStreaming) 1 else 0) +
            (if (hasActiveLiveDoc) 1 else 0)
        if (totalItems > 1) {
            listState.scrollToItem((totalItems - 1).coerceAtLeast(0))
        }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = colors.surface,
                modifier = Modifier.width(305.dp)
            ) {
                ChatsDrawerContent(
                    sessions = sessions,
                    activeSessionId = currentSession?.id.orEmpty(),
                    onSelectSession = { s -> NoriChatHub.selectSession(s.id) },
                    onNewChat = { NoriChatHub.createNewSession(context) },
                    onTogglePin = { s -> NoriChatHub.togglePin(context, s.id) },
                    onToggleArchive = { s -> NoriChatHub.toggleArchive(context, s.id) },
                    onRenameSession = { s, title -> NoriChatHub.renameSession(context, s.id, title) },
                    onDeleteSession = { s -> NoriChatHub.deleteSession(context, s.id) },
                    onCloseDrawer = { uiScope.launch { drawerState.close() } }
                )
            }
        }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .statusBarsPadding()
        ) {
            // HEADER: Nori avatar, Active Slot Pill, DebugHud toggle, Settings
            NoriChatTopBar(
                poolState = poolState,
                isDebugVisible = repository.isDebugMode,
                onOpenDrawer = { uiScope.launch { drawerState.open() } },
                onClickSlotPill = onNavigateToModels,
                onToggleDebugHud = {
                    repository.isDebugMode = !repository.isDebugMode
                    repository.savePreferences(context)
                },
                onOpenSettings = { showSettingsDialog = true }
            )

            // Download progress banner (StateFlow-backed)
            if (downloadState.isDownloading || downloadState.isPaused) {
                Surface(
                    color = colors.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    shape = KofuDesignSystem.CardShape,
                    border = BorderStroke(
                        1.dp,
                        if (downloadState.isPaused && !downloadState.isDownloading) colors.warningAccent else colors.divider
                    )
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = downloadState.statusText.ifBlank {
                                    if (downloadState.isDownloading) "Descargando modelo..." else "Descarga pausada"
                                },
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "${(downloadState.progress * 100).toInt()}%",
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.accent
                                )
                                if (downloadState.isDownloading) {
                                    Text(
                                        text = "Pausar",
                                        fontSize = 10.sp,
                                        color = colors.onSurfaceSecondary,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clickable { repository.pauseDownload(context) }
                                    )
                                } else {
                                    Text(
                                        text = "Reanudar",
                                        fontSize = 10.sp,
                                        color = colors.accent,
                                        fontWeight = FontWeight.Bold,
                                        modifier = Modifier.clickable { repository.resumeDownload(context) }
                                    )
                                }
                                Text(
                                    text = "Cancelar",
                                    fontSize = 10.sp,
                                    color = colors.errorAccent,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.clickable { repository.cancelDownload(context) }
                                )
                            }
                        }
                        LinearProgressIndicator(
                            progress = { downloadState.progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(3.dp),
                            color = colors.accent,
                            trackColor = colors.inputBackground
                        )
                    }
                }
            }

            // Single-model fallback tip (PLAN Section 4)
            val fallbackNotice = remember(poolState, poolBindings) { pool.getSingleModelFallbackNotice() }
            if (fallbackNotice != null && !downloadState.isDownloading) {
                Surface(
                    color = colors.surfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onNavigateToModels() },
                    shape = KofuDesignSystem.ButtonShape
                ) {
                    Text(
                        text = "$fallbackNotice · Toca para abrir Modelos",
                        fontSize = 10.sp,
                        color = colors.onSurfaceSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            // Expanded Telemetry DebugHud
            if (repository.isDebugMode) {
                DebugHud(
                    metrics = debugMetrics,
                    isVisible = true,
                    onClose = {
                        repository.isDebugMode = false
                        repository.savePreferences(context)
                    }
                )
            }

            // MAIN CONVERSATION STREAM
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp),
                    contentPadding = PaddingValues(top = 8.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (sessionMessages.size <= 1 && sessionCards.isEmpty() && !isCurrentSessionStreaming && !hasActiveLiveDoc) {
                        item(key = "hero") {
                            NoriHeroCard(
                                onPromptSelected = { prompt ->
                                    if (engineReady) {
                                        NoriChatHub.sendUserInput(
                                            context = context,
                                            orchestrator = orchestrator,
                                            rawText = prompt,
                                            explicitChip = selectedChip,
                                            templatePath = selectedTemplatePath,
                                            templateName = selectedTemplateName,
                                            styleGuideId = selectedStyleGuideId
                                        )
                                    } else {
                                        inputText = prompt
                                    }
                                },
                                onOpenTerms = { showTermsDialog = true }
                            )
                        }
                    } else {
                        items(sessionMessages, key = { it.id }) { msg ->
                            FormalChatBubble(
                                message = msg,
                                userBubbleColor = colors.userBubble,
                                userBubbleText = colors.userBubbleText,
                                kofuBubbleColor = colors.kofuBubble,
                                kofuBubbleBorder = colors.kofuBubbleBorder,
                                kofuTextColor = colors.kofuText,
                                fontScale = currentFontScale
                            )
                        }
                    }

                    // Coalesced live chat streaming bubble (updated at ~15 fps, 0 list copies!)
                    if (isCurrentSessionStreaming) {
                        item(key = "active_chat_stream") {
                            FormalChatBubble(
                                message = ChatMessage(
                                    id = "active_stream",
                                    sender = MessageSender.KOFU,
                                    text = coalescedStreamText.ifBlank { "Generando respuesta..." },
                                    isPending = coalescedStreamText.isBlank(),
                                    isSystemNotice = false
                                ),
                                userBubbleColor = colors.userBubble,
                                userBubbleText = colors.userBubbleText,
                                kofuBubbleColor = colors.kofuBubble,
                                kofuBubbleBorder = colors.kofuBubbleBorder,
                                kofuTextColor = colors.kofuText,
                                fontScale = currentFontScale
                            )
                        }
                    }

                    // Live Document Generation Card embedded in chat stream
                    if (hasActiveLiveDoc && docProgress != null) {
                        item(key = "live_doc_card") {
                            LiveDocumentProgressCard(
                                progress = docProgress!!,
                                onPause = {
                                    orchestrator.pauseActiveJob()
                                    NoriInferenceService.pauseActiveTask(context)
                                },
                                onCancel = {
                                    NoriChatHub.stopActiveGeneration(context, orchestrator)
                                }
                            )
                        }
                    }

                    // Completed Embedded Document Cards in this session
                    items(sessionCards, key = { "card_${it.id}" }) { card ->
                        CompletedDocumentCard(
                            card = card,
                            onEdit = { onOpenEditor(card.docId) },
                            onOpen = {
                                NoriChatHub.exportCardAndRun(
                                    context = context,
                                    orchestrator = orchestrator,
                                    docId = card.docId,
                                    extension = card.format.extension,
                                    share = false
                                )
                            },
                            onPdf = {
                                NoriChatHub.exportCardAndRun(
                                    context = context,
                                    orchestrator = orchestrator,
                                    docId = card.docId,
                                    extension = "pdf",
                                    share = false
                                )
                            },
                            onShare = {
                                NoriChatHub.exportCardAndRun(
                                    context = context,
                                    orchestrator = orchestrator,
                                    docId = card.docId,
                                    extension = card.format.extension,
                                    share = true
                                )
                            }
                        )
                    }

                    // Layer 3 Ambiguous Handoff Action Pill ("Crear Word APA 7 con esto")
                    val handoff = pendingHandoff
                    if (handoff != null && handoff.sessionId == currentSession?.id && !isGenerating) {
                        item(key = "handoff_pill") {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Start
                            ) {
                                Surface(
                                    color = colors.accentSoft,
                                    shape = KofuDesignSystem.PillShape,
                                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.55f)),
                                    modifier = Modifier
                                        .clip(KofuDesignSystem.PillShape)
                                        .clickable {
                                            NoriChatHub.triggerHandoffToDocument(
                                                context = context,
                                                orchestrator = orchestrator,
                                                pill = handoff,
                                                templatePath = selectedTemplatePath,
                                                templateName = selectedTemplateName,
                                                styleGuideId = selectedStyleGuideId
                                            )
                                        }
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AutoAwesome,
                                            contentDescription = null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            text = handoff.label,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.onSurface
                                        )
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Descartar sugerencia",
                                            tint = colors.onSurfaceMuted,
                                            modifier = Modifier
                                                .size(13.dp)
                                                .clickable { NoriChatHub.dismissHandoff() }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // COMPOSER WITH QUICK FORMAT CHIPS + ATTACH + TEMPLATE PICKER
            Surface(
                color = colors.surface,
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            ) {
                Column {
                    HorizontalDivider(color = colors.divider, thickness = 1.dp)

                    // Attached sources & selected template chips row
                    if (attachedSources.isNotEmpty() || selectedTemplateName != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selectedTemplateName != null) {
                                Surface(
                                    color = colors.accentSoft,
                                    shape = KofuDesignSystem.PillShape,
                                    border = BorderStroke(1.dp, colors.divider)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.Style,
                                            contentDescription = null,
                                            tint = colors.accent,
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Text(
                                            text = selectedTemplateName,
                                            fontSize = 10.sp,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Quitar plantilla",
                                            tint = colors.onSurfaceMuted,
                                            modifier = Modifier
                                                .size(12.dp)
                                                .clickable { onSelectTemplate(null, null) }
                                        )
                                    }
                                }
                            }
                            attachedSources.forEach { src ->
                                Surface(
                                    color = colors.surfaceVariant,
                                    shape = KofuDesignSystem.PillShape,
                                    border = BorderStroke(1.dp, colors.divider)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Icon(
                                            imageVector = Icons.Default.AttachFile,
                                            contentDescription = null,
                                            tint = colors.accentSecondary,
                                            modifier = Modifier.size(12.dp)
                                        )
                                        Text(
                                            text = src.filename,
                                            fontSize = 10.sp,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Icon(
                                            imageVector = Icons.Default.Close,
                                            contentDescription = "Quitar fuente",
                                            tint = colors.onSurfaceMuted,
                                            modifier = Modifier
                                                .size(12.dp)
                                                .clickable {
                                                    orchestrator.attachments.removeAttachment(src.id)
                                                    NoriChatHub.bumpAttachmentsRevision()
                                                }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Quick format chips: Auto, Chat, Word APA7, Excel, PowerPoint, JSON
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ComposerChip.entries.forEach { chip ->
                            val isSelected = selectedChip == chip
                            Surface(
                                color = if (isSelected) colors.accentSoft else colors.surfaceVariant,
                                shape = KofuDesignSystem.PillShape,
                                border = BorderStroke(
                                    1.dp,
                                    if (isSelected) colors.accent else colors.divider
                                ),
                                modifier = Modifier
                                    .clip(KofuDesignSystem.PillShape)
                                    .clickable { selectedChip = chip }
                            ) {
                                Text(
                                    text = chip.label,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (isSelected) colors.onSurface else colors.onSurfaceSecondary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }

                    // Input row: Attach source, Template picker, TextField, Send/Stop
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 6.dp, end = 10.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        IconButton(
                            onClick = {
                                attachSourceLauncher.launch(
                                    arrayOf(
                                        "text/plain",
                                        "text/markdown",
                                        "text/csv",
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                        "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                                        "*/*"
                                    )
                                )
                            },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AttachFile,
                                contentDescription = "Adjuntar fuente",
                                tint = if (attachedSources.isNotEmpty()) colors.accent else colors.onSurfaceSecondary,
                                modifier = Modifier.size(19.dp)
                            )
                        }

                        IconButton(
                            onClick = { showTemplatePickerDialog = true },
                            modifier = Modifier.size(34.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Style,
                                contentDescription = "Elegir plantilla",
                                tint = if (selectedTemplateName != null) colors.accent else colors.onSurfaceSecondary,
                                modifier = Modifier.size(19.dp)
                            )
                        }

                        OutlinedTextField(
                            value = inputText,
                            onValueChange = { inputText = it },
                            enabled = engineReady || !isGenerating,
                            placeholder = {
                                Text(
                                    text = when {
                                        !engineReady -> "Descarga o activa un modelo en Modelos..."
                                        selectedChip != ComposerChip.AUTO && selectedChip != ComposerChip.CHAT ->
                                            "Tema para ${selectedChip.label}..."
                                        else -> "Pregunta o pide un documento..."
                                    },
                                    color = colors.onSurfaceSecondary,
                                    fontSize = currentFontScale.bodySp.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier.weight(1f),
                            singleLine = false,
                            maxLines = 4,
                            shape = KofuDesignSystem.InputShape,
                            textStyle = TextStyle(
                                color = colors.onSurface,
                                fontSize = currentFontScale.bodySp.sp,
                                lineHeight = (currentFontScale.bodySp + 4).sp
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = colors.inputBackground,
                                unfocusedContainerColor = colors.inputBackground,
                                disabledContainerColor = colors.inputBackground.copy(alpha = 0.5f),
                                focusedTextColor = colors.onSurface,
                                unfocusedTextColor = colors.onSurface,
                                disabledTextColor = colors.onSurfaceSecondary,
                                focusedBorderColor = colors.inputBorderFocused,
                                unfocusedBorderColor = colors.inputBorder,
                                disabledBorderColor = colors.inputBorder.copy(alpha = 0.4f),
                                cursorColor = colors.accent
                            )
                        )

                        val canSend = inputText.isNotBlank() && !isGenerating && engineReady
                        val currentBtnColor by animateColorAsState(
                            targetValue = if (isGenerating) colors.errorAccent else if (canSend) colors.sendButton else colors.sendButtonDisabled,
                            animationSpec = tween(150),
                            label = "sendBtnColor"
                        )

                        Surface(
                            shape = KofuDesignSystem.ButtonShape,
                            color = currentBtnColor,
                            modifier = Modifier
                                .size(40.dp)
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable(enabled = isGenerating || canSend) {
                                    if (isGenerating) {
                                        NoriChatHub.stopActiveGeneration(context, orchestrator)
                                    } else if (canSend) {
                                        val prompt = inputText
                                        inputText = ""
                                        NoriChatHub.sendUserInput(
                                            context = context,
                                            orchestrator = orchestrator,
                                            rawText = prompt,
                                            explicitChip = selectedChip,
                                            templatePath = selectedTemplatePath,
                                            templateName = selectedTemplateName,
                                            styleGuideId = selectedStyleGuideId
                                        )
                                    }
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isGenerating) Icons.Default.Stop else Icons.AutoMirrored.Filled.Send,
                                    contentDescription = if (isGenerating) "Detener" else "Enviar",
                                    tint = if (isGenerating) Color.White else if (canSend) colors.sendButtonText else colors.onSurfaceMuted,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    // Settings & Terms dialogs
    SettingsDialog(
        isOpen = showSettingsDialog,
        repository = repository,
        themeMode = themeMode,
        onChangeThemeMode = onChangeThemeMode,
        fontScale = fontScale,
        onChangeFontScale = onChangeFontScale,
        onOpenTerms = { showTermsDialog = true },
        onClearChat = { NoriChatHub.clearActiveSession(context) },
        onDismiss = { showSettingsDialog = false }
    )

    TermsDialog(
        isOpen = showTermsDialog,
        onDismiss = { showTermsDialog = false }
    )

    if (showTemplatePickerDialog) {
        TemplateQuickPickerDialog(
            templates = remember(showTemplatePickerDialog) { orchestrator.templates.listInstalledTemplates() },
            styleGuides = remember(showTemplatePickerDialog) { orchestrator.templates.loadStyleGuides() },
            selectedTemplatePath = selectedTemplatePath,
            selectedStyleGuideId = selectedStyleGuideId,
            onPickTemplate = { path, name ->
                onSelectTemplate(path, name)
                showTemplatePickerDialog = false
            },
            onPickGuide = { id ->
                onSelectStyleGuide(id)
                showTemplatePickerDialog = false
            },
            onDismiss = { showTemplatePickerDialog = false }
        )
    }
}

@Composable
private fun NoriChatTopBar(
    poolState: PoolState,
    isDebugVisible: Boolean,
    onOpenDrawer: () -> Unit,
    onClickSlotPill: () -> Unit,
    onToggleDebugHud: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val colors = LocalKofuColors.current

    val (slotText, dotColor) = when (poolState) {
        is PoolState.Ready -> when (poolState.role) {
            ModelRole.CHAT -> "Gemma IT · Chat" to colors.successAccent
            ModelRole.DOCUMENT -> "Nori-Muda · Docs" to colors.warningAccent
        }
        is PoolState.Generating -> when (poolState.role) {
            ModelRole.CHAT -> "Gemma IT · Chat" to colors.successAccent
            ModelRole.DOCUMENT -> "Nori-Muda · Docs" to colors.warningAccent
        }
        is PoolState.Cooldown -> "Nori-Muda · Docs" to colors.warningAccent
        is PoolState.Swapping, is PoolState.Loading -> "Cambiando…" to colors.accentSecondary
        is PoolState.Error -> "Error motor" to colors.errorAccent
        PoolState.Empty -> "Sin modelo" to colors.onSurfaceMuted
    }

    Surface(
        color = colors.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    IconButton(
                        onClick = onOpenDrawer,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Menu,
                            contentDescription = "Historial de chats",
                            tint = colors.onSurface,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Image(
                        painter = painterResource(id = R.drawable.nori_avatar),
                        contentDescription = "Nori",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .border(1.dp, colors.divider, CircleShape)
                    )

                    Text(
                        text = "NORI",
                        fontWeight = FontWeight.Black,
                        color = colors.onSurface,
                        fontSize = 15.sp,
                        letterSpacing = 1.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    Surface(
                        color = colors.surfaceVariant,
                        shape = KofuDesignSystem.PillShape,
                        border = BorderStroke(1.dp, colors.divider),
                        modifier = Modifier
                            .clip(KofuDesignSystem.PillShape)
                            .clickable { onClickSlotPill() }
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(6.dp)
                                    .clip(CircleShape)
                                    .background(dotColor)
                            )
                            Text(
                                text = slotText,
                                color = colors.onSurface,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(
                        onClick = onToggleDebugHud,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.BugReport,
                            contentDescription = "Alternar DebugHud",
                            tint = if (isDebugVisible) colors.successAccent else colors.onSurfaceSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.size(30.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Settings,
                            contentDescription = "Ajustes",
                            tint = colors.onSurfaceSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }
            }
            HorizontalDivider(color = colors.divider, thickness = 1.dp)
        }
    }
}

@Composable
private fun LiveDocumentProgressCard(
    progress: DocumentJobProgress,
    onPause: () -> Unit,
    onCancel: () -> Unit
) {
    val colors = LocalKofuColors.current
    val tpsStr = if (progress.decodeTps > 0.0) String.format(Locale.US, "%.1f tok/s", progress.decodeTps) else "-- tok/s"
    val tempStr = progress.temperatureC?.let { String.format(Locale.US, "%.1f°C", it) } ?: progress.thermalState.label

    Surface(
        color = colors.surfaceElevated,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.warningAccent.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = null,
                        tint = colors.warningAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = progress.title.ifBlank { "Generando documento..." },
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = progress.format.extension.uppercase(Locale.US),
                    fontSize = 9.5.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = colors.accent
                )
            }

            Text(
                text = "${progress.phase} ${if (progress.currentHeading.isNotBlank()) "· ${progress.currentHeading}" else ""}",
                fontSize = 11.sp,
                color = colors.onSurfaceSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            LinearProgressIndicator(
                progress = { progress.progressFraction.coerceIn(0.05f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
                color = colors.warningAccent,
                trackColor = colors.inputBackground
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Sección ${progress.currentSection}/${progress.totalSections} · $tpsStr · $tempStr",
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceSecondary
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                        modifier = Modifier
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onPause() }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Pause,
                            contentDescription = "Pausar",
                            tint = colors.onSurface,
                            modifier = Modifier.size(13.dp)
                        )
                        Text("Pausar", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                    }
                    Text(
                        text = "Cancelar",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.errorAccent,
                        modifier = Modifier
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onCancel() }
                            .padding(horizontal = 4.dp, vertical = 2.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CompletedDocumentCard(
    card: EmbeddedDocumentCardData,
    onEdit: () -> Unit,
    onOpen: () -> Unit,
    onPdf: () -> Unit,
    onShare: () -> Unit
) {
    val colors = LocalKofuColors.current

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.successAccent.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Description,
                        contentDescription = null,
                        tint = colors.successAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = card.title,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Surface(
                    color = colors.accentSoft,
                    shape = KofuDesignSystem.ButtonShape
                ) {
                    Text(
                        text = card.format.extension.uppercase(Locale.US),
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurface,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }

            Text(
                text = "${card.format.displayLabel} · ${card.pageCount} págs · ${card.wordCount} palabras",
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurfaceSecondary
            )

            if (card.ragSources.isNotEmpty()) {
                Text(
                    text = "Fuentes RAG (${card.ragSources.size}): ${card.ragSources.take(3).joinToString("; ")}",
                    fontSize = 10.sp,
                    color = colors.onSurfaceMuted,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                DocCardActionBtn(label = "Editar", icon = Icons.Default.Edit, onClick = onEdit, modifier = Modifier.weight(1f))
                DocCardActionBtn(label = "Abrir", icon = Icons.Default.OpenInNew, onClick = onOpen, modifier = Modifier.weight(1f))
                DocCardActionBtn(label = "PDF", icon = Icons.Default.PictureAsPdf, onClick = onPdf, modifier = Modifier.weight(1f))
                DocCardActionBtn(label = "Compartir", icon = Icons.Default.Share, onClick = onShare, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun DocCardActionBtn(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalKofuColors.current
    Surface(
        color = colors.surfaceVariant,
        shape = KofuDesignSystem.ButtonShape,
        border = BorderStroke(1.dp, colors.divider),
        modifier = modifier
            .clip(KofuDesignSystem.ButtonShape)
            .clickable { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = colors.onSurface,
                modifier = Modifier.size(13.dp)
            )
            Spacer(modifier = Modifier.width(3.dp))
            Text(
                text = label,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun TemplateQuickPickerDialog(
    templates: List<TemplateItem>,
    styleGuides: List<StyleGuide>,
    selectedTemplatePath: String?,
    selectedStyleGuideId: String?,
    onPickTemplate: (String?, String?) -> Unit,
    onPickGuide: (String?) -> Unit,
    onDismiss: () -> Unit
) {
    val colors = LocalKofuColors.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Plantilla y Guía Editorial",
                fontWeight = FontWeight.Bold,
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurface
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "PLANTILLAS INSTALADAS (.dotx / .potx)",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceSecondary
                )
                Surface(
                    color = if (selectedTemplatePath == null) colors.accentSoft else colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onPickTemplate(null, null) }
                ) {
                    Text(
                        text = "APA 7 Integrada (sin plantilla externa)",
                        fontSize = 11.5.sp,
                        color = colors.onSurface,
                        modifier = Modifier.padding(8.dp)
                    )
                }
                templates.forEach { item ->
                    val picked = selectedTemplatePath == item.localPath
                    Surface(
                        color = if (picked) colors.accentSoft else colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onPickTemplate(item.localPath, item.title) }
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(
                                text = item.title,
                                fontSize = 11.5.sp,
                                fontWeight = if (picked) FontWeight.Bold else FontWeight.Normal,
                                color = colors.onSurface
                            )
                            Text(
                                text = "${item.type.uppercase(Locale.US)} · ${item.filename}",
                                fontSize = 9.5.sp,
                                color = colors.onSurfaceSecondary
                            )
                        }
                    }
                }

                HorizontalDivider(color = colors.divider)
                Text(
                    text = "GUÍAS EDITORIALES (${styleGuides.size})",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceSecondary
                )
                styleGuides.forEach { guide ->
                    val picked = selectedStyleGuideId == guide.id
                    Surface(
                        color = if (picked) colors.accentSoft else colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onPickGuide(guide.id) }
                    ) {
                        Column(modifier = Modifier.padding(8.dp)) {
                            Text(
                                text = guide.label,
                                fontSize = 11.5.sp,
                                fontWeight = if (picked) FontWeight.Bold else FontWeight.Normal,
                                color = colors.onSurface
                            )
                            Text(
                                text = "${guide.format.uppercase(Locale.US)} · ${guide.requiredSections.size} secciones base",
                                fontSize = 9.5.sp,
                                color = colors.onSurfaceSecondary
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cerrar", color = colors.onSurface, fontSize = 12.sp)
            }
        },
        containerColor = colors.surface,
        shape = KofuDesignSystem.DialogShape
    )
}

@Composable
private fun NoriHeroCard(
    onPromptSelected: (String) -> Unit,
    onOpenTerms: () -> Unit
) {
    val colors = LocalKofuColors.current

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.nori_avatar),
                        contentDescription = "Nori Avatar",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .border(1.dp, colors.divider, CircleShape)
                    )
                    Column {
                        val edition = KofuEditionProfile.current
                        Text(
                            text = "Experimento Nori v${BuildConfig.VERSION_NAME}",
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface,
                            fontSize = 13.5.sp
                        )
                        Text(
                            text = "${edition.badgeLabel} · Hot-Swap Dual Gemma",
                            color = colors.onSurfaceSecondary,
                            fontSize = 10.5.sp
                        )
                    }
                }

                Surface(
                    color = colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    border = BorderStroke(1.dp, colors.divider),
                    modifier = Modifier
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onOpenTerms() }
                ) {
                    Text(
                        text = "Términos",
                        fontSize = 10.sp,
                        color = colors.onSurfaceSecondary,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                    )
                }
            }

            HorizontalDivider(color = colors.divider, thickness = 1.dp)

            Text(
                text = "ACCIONES RÁPIDAS DEL ESTUDIO",
                color = colors.onSurfaceMuted,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 0.5.sp
            )

            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                NORI_QUICK_PROMPTS.forEach { prompt ->
                    Surface(
                        color = colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        border = BorderStroke(1.dp, colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onPromptSelected(prompt) }
                    ) {
                        Text(
                            text = prompt,
                            color = colors.onSurface,
                            fontSize = 11.5.sp,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatsDrawerContent(
    sessions: List<ChatSession>,
    activeSessionId: String,
    onSelectSession: (ChatSession) -> Unit,
    onNewChat: () -> Unit,
    onTogglePin: (ChatSession) -> Unit,
    onToggleArchive: (ChatSession) -> Unit,
    onRenameSession: (ChatSession, String) -> Unit,
    onDeleteSession: (ChatSession) -> Unit,
    onCloseDrawer: () -> Unit
) {
    val colors = LocalKofuColors.current
    var selectedTab by remember { mutableStateOf(0) }
    var sessionToRename by remember { mutableStateOf<ChatSession?>(null) }
    var renameInput by remember { mutableStateOf("") }

    val filteredSessions by remember(sessions, selectedTab) {
        derivedStateOf {
            sessions
                .filter { if (selectedTab == 0) !it.isArchived else it.isArchived }
                .sortedWith(compareByDescending<ChatSession> { it.isPinned }.thenByDescending { it.updatedAt })
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "HISTORIAL",
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 14.sp,
                    letterSpacing = 1.sp,
                    color = colors.onSurface
                )
                Text(
                    text = "Persistencia local en caché",
                    fontSize = 11.sp,
                    color = colors.onSurfaceSecondary
                )
            }
            IconButton(onClick = onCloseDrawer, modifier = Modifier.size(28.dp)) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Cerrar",
                    tint = colors.onSurfaceSecondary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        HorizontalDivider(color = colors.divider, thickness = 1.dp)

        Button(
            onClick = {
                onNewChat()
                onCloseDrawer()
            },
            shape = KofuDesignSystem.ButtonShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accent,
                contentColor = colors.sendButtonText
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Icon(imageVector = Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(text = "Nueva Conversación", fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("Activos", "Archivados").forEachIndexed { index, tabTitle ->
                val isSelected = selectedTab == index
                Surface(
                    color = if (isSelected) colors.accentSoft else colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    border = BorderStroke(1.dp, if (isSelected) colors.onSurfaceSecondary else colors.divider),
                    modifier = Modifier
                        .weight(1f)
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { selectedTab = index }
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 6.dp)) {
                        Text(
                            text = tabTitle,
                            fontSize = 11.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface
                        )
                    }
                }
            }
        }

        if (filteredSessions.isEmpty()) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = if (selectedTab == 0) "Sin conversaciones activas" else "Sin conversaciones archivadas",
                    fontSize = 11.sp,
                    color = colors.onSurfaceMuted,
                    fontFamily = FontFamily.Monospace
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                items(filteredSessions, key = { it.id }) { session ->
                    val isActive = session.id == activeSessionId
                    var menuExpanded by remember { mutableStateOf(false) }

                    Surface(
                        color = if (isActive) colors.accentSoft else colors.surfaceVariant,
                        shape = KofuDesignSystem.CardShape,
                        border = BorderStroke(1.dp, if (isActive) colors.onSurfaceSecondary else colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.CardShape)
                            .clickable {
                                onSelectSession(session)
                                onCloseDrawer()
                            }
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    if (session.isPinned) {
                                        Icon(
                                            imageVector = Icons.Default.PushPin,
                                            contentDescription = "Fijado",
                                            tint = colors.warningAccent,
                                            modifier = Modifier.size(12.dp)
                                        )
                                    }
                                    Text(
                                        text = session.title,
                                        fontSize = 12.sp,
                                        fontWeight = if (isActive || session.isPinned) FontWeight.Bold else FontWeight.Normal,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                Text(
                                    text = session.messages.lastOrNull()?.text ?: "Sin mensajes",
                                    fontSize = 10.5.sp,
                                    color = colors.onSurfaceSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }

                            Box {
                                IconButton(
                                    onClick = { menuExpanded = true },
                                    modifier = Modifier.size(26.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.MoreVert,
                                        contentDescription = "Opciones",
                                        tint = colors.onSurfaceSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }

                                DropdownMenu(
                                    expanded = menuExpanded,
                                    onDismissRequest = { menuExpanded = false }
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Renombrar") },
                                        leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            renameInput = session.title
                                            sessionToRename = session
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (session.isPinned) "Desfijar" else "Fijar") },
                                        leadingIcon = { Icon(Icons.Default.PushPin, contentDescription = null) },
                                        onClick = {
                                            menuExpanded = false
                                            onTogglePin(session)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (session.isArchived) "Desarchivar" else "Archivar") },
                                        leadingIcon = {
                                            Icon(
                                                if (session.isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                                                contentDescription = null
                                            )
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onToggleArchive(session)
                                        }
                                    )
                                    HorizontalDivider()
                                    DropdownMenuItem(
                                        text = { Text("Eliminar", color = colors.errorAccent) },
                                        leadingIcon = {
                                            Icon(Icons.Default.Delete, contentDescription = null, tint = colors.errorAccent)
                                        },
                                        onClick = {
                                            menuExpanded = false
                                            onDeleteSession(session)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    sessionToRename?.let { target ->
        AlertDialog(
            onDismissRequest = { sessionToRename = null },
            title = { Text("Renombrar conversación", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = colors.onSurface) },
            text = {
                OutlinedTextField(
                    value = renameInput,
                    onValueChange = { renameInput = it },
                    singleLine = true,
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onRenameSession(target, renameInput)
                        sessionToRename = null
                    },
                    shape = KofuDesignSystem.ButtonShape
                ) {
                    Text("Guardar", fontSize = 12.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { sessionToRename = null }) {
                    Text("Cancelar", color = colors.onSurfaceSecondary, fontSize = 12.sp)
                }
            },
            containerColor = colors.surface,
            shape = KofuDesignSystem.DialogShape
        )
    }
}

@Composable
fun FormalChatBubble(
    message: ChatMessage,
    userBubbleColor: Color,
    userBubbleText: Color,
    kofuBubbleColor: Color,
    kofuBubbleBorder: Color,
    kofuTextColor: Color,
    fontScale: KofuFontScale
) {
    val isUser = message.sender == MessageSender.USER
    val colors = LocalKofuColors.current
    val context = LocalContext.current

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        if (isUser) {
            Surface(
                color = userBubbleColor,
                shape = KofuDesignSystem.UserBubbleShape,
                border = BorderStroke(1.dp, colors.divider),
                modifier = Modifier.widthIn(max = 300.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 11.dp, vertical = 8.dp)) {
                    Text(
                        text = "USUARIO",
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 9.sp,
                        color = colors.onSurfaceSecondary
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = message.text,
                        color = userBubbleText,
                        fontSize = fontScale.bodySp.sp,
                        lineHeight = (fontScale.bodySp + 4).sp
                    )
                }
            }
        } else {
            val infiniteTransition = rememberInfiniteTransition(label = "pulse")
            val pulseAlpha by infiniteTransition.animateFloat(
                initialValue = 0.5f,
                targetValue = 1.0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(600),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "alpha"
            )

            Surface(
                color = kofuBubbleColor,
                shape = KofuDesignSystem.KofuBubbleShape,
                border = BorderStroke(1.dp, kofuBubbleBorder),
                modifier = Modifier.widthIn(max = 340.dp)
            ) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "NORI",
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 9.sp,
                            color = colors.onSurfaceSecondary
                        )
                        Text(
                            text = "Copiar",
                            color = colors.onSurfaceMuted,
                            fontSize = 9.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable {
                                    NoriFileActions.copyToClipboard(context, "Nori", message.text)
                                    Toast.makeText(context, "Copiado", Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 3.dp, vertical = 1.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(4.dp))

                    FormalFormattedContent(
                        text = message.text,
                        textColor = kofuTextColor,
                        isPending = message.isPending,
                        pulseAlpha = pulseAlpha,
                        fontScale = fontScale
                    )
                }
            }
        }
    }
}

@Composable
fun FormalFormattedContent(
    text: String,
    textColor: Color,
    isPending: Boolean,
    pulseAlpha: Float,
    fontScale: KofuFontScale
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current
    val codeBlockRegex = remember { Regex("```([a-zA-Z0-9_-]*)\\n?([\\s\\S]*?)```") }

    val isUnclosedCodeBlock = text.contains("```") && (text.split("```").size % 2 == 0)
    val renderText = if (isUnclosedCodeBlock) "$text\n```" else text

    if (!renderText.contains("```")) {
        Text(
            text = text,
            fontSize = fontScale.bodySp.sp,
            color = textColor,
            lineHeight = (fontScale.bodySp + 5).sp,
            fontWeight = if (isPending) FontWeight.Light else FontWeight.Normal,
            modifier = if (isPending) Modifier.alpha(pulseAlpha) else Modifier
        )
        return
    }

    val matches = codeBlockRegex.findAll(renderText).toList()
    var lastIndex = 0

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (match in matches) {
            val preText = renderText.substring(lastIndex, match.range.first).trim()
            if (preText.isNotEmpty()) {
                Text(
                    text = preText,
                    fontSize = fontScale.bodySp.sp,
                    color = textColor,
                    lineHeight = (fontScale.bodySp + 5).sp
                )
            }
            val lang = match.groupValues[1].ifBlank { "CODE" }
            val code = match.groupValues[2].trimEnd()

            Surface(
                shape = KofuDesignSystem.ButtonShape,
                color = colors.codeBlockBackground,
                border = BorderStroke(1.dp, colors.codeBlockBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = lang.uppercase(Locale.US),
                            color = colors.onSurfaceSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "COPIAR",
                            color = colors.onSurface,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable {
                                    NoriFileActions.copyToClipboard(context, "Código", code)
                                    Toast.makeText(context, "Código copiado", Toast.LENGTH_SHORT).show()
                                }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = code,
                        color = colors.onSurface,
                        fontSize = fontScale.codeSp.sp,
                        lineHeight = (fontScale.codeSp + 4).sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
            lastIndex = match.range.last + 1
        }
        if (lastIndex < renderText.length) {
            val postText = renderText.substring(lastIndex).trim()
            if (postText.isNotEmpty() && (!isUnclosedCodeBlock || postText != "```")) {
                Text(
                    text = postText,
                    fontSize = fontScale.bodySp.sp,
                    color = textColor,
                    lineHeight = (fontScale.bodySp + 5).sp
                )
            }
        }
    }
}
