package com.kofu.assistant.docs

import android.content.Context
import android.util.Log
import com.kofu.assistant.data.rag.KofuRagDatabase
import com.kofu.assistant.data.rag.RagSearchHit
import com.kofu.assistant.data.rag.SessionAttachmentIndex
import com.kofu.assistant.engine.GenerationRequest
import com.kofu.assistant.engine.ModelPoolManager
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.TurnMessage
import com.kofu.assistant.service.JobStatus
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.MemoryPressure
import com.kofu.assistant.service.NoriCheckpointStore
import com.kofu.assistant.service.NoriInferenceService
import com.kofu.assistant.service.NoriJobCheckpoint
import com.kofu.assistant.service.ThermalGovernor
import com.kofu.assistant.service.ThermalState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Extensión objetivo del documento a generar.
 */
enum class DocumentLengthPreset(
    val displayLabel: String,
    val pageRangeLabel: String,
    val defaultSectionCount: Int,
    val isSinglePass: Boolean
) {
    SHORT("Corto", "2–4 págs", 4, true),
    MEDIUM("Medio", "6–10 págs", 8, false),
    LONG("Largo", "15–17 págs", 14, false)
}

/**
 * Solicitud de generación documental enviada desde `ChatScreen` o `DocumentsScreen`.
 */
data class DocumentGenerationRequest(
    val topic: String,
    val format: NoriDocFormat = NoriDocFormat.DOCX,
    val length: DocumentLengthPreset = DocumentLengthPreset.SHORT,
    val templatePath: String? = null,
    val templateName: String? = null,
    val styleGuideId: String? = null,
    val chatBriefing: String = "",
    val targetSectionsOverride: Int? = null,
    val useGbnfGrammar: Boolean = false
)

/**
 * Progreso observable en tiempo real para tarjetas de documento en `ChatScreen`,
 * notificación de `NoriInferenceService` y `DebugHud`.
 */
data class DocumentJobProgress(
    val jobId: String,
    val title: String,
    val format: NoriDocFormat,
    val phase: String,
    val currentSection: Int,
    val totalSections: Int,
    val currentHeading: String = "",
    val decodeTps: Double = 0.0,
    val temperatureC: Float? = null,
    val thermalState: ThermalState = ThermalState.COOL,
    val status: JobStatus = JobStatus.IN_PROGRESS,
    val message: String = ""
) {
    val progressFraction: Float
        get() = if (totalSections <= 0) 0f else (currentSection.toFloat() / totalSections.toFloat()).coerceIn(0f, 1f)
}

/**
 * Resultado final de una ejecución de [NoriDocumentOrchestrator].
 */
sealed class DocumentOrchestrationResult {
    data class Completed(
        val jobId: String,
        val docId: String,
        val snapshot: NoriDocumentSnapshot,
        val meta: StoredDocumentMeta,
        val ragSources: List<String>,
        val exportedFile: File? = null
    ) : DocumentOrchestrationResult()

    data class Paused(
        val checkpoint: NoriJobCheckpoint,
        val reason: String
    ) : DocumentOrchestrationResult()

    data class InsufficientEvidence(
        val jobId: String,
        val missingTopics: List<String>,
        val suggestedQueries: List<String>
    ) : DocumentOrchestrationResult()

    data class Failed(
        val jobId: String,
        val reason: String,
        val checkpoint: NoriJobCheckpoint? = null
    ) : DocumentOrchestrationResult()
}

/**
 * Orquestador documental Modo Mudo (`MOTOR_DOCUMENTAL_MUDO_RAG_V1`) para generación offline
 * de documentos cortos (2–4 págs) y largos (6–17 págs, 12–16 secciones) con:
 * - Bucle multi-turno `<tool_call>` RAG (máx 3 llamadas por turno) sobre [KofuRagDatabase] + [SessionAttachmentIndex]
 * - Generación secuencial por sección (`max_tokens = 1024`) con *rolling summary* de las últimas 3 secciones (~250 tok)
 * - Validación/reparación JSON con 1 reintento máximo por sección
 * - *Checkpointing* atómico por sección mediante [NoriCheckpointStore]
 * - Control térmico ([ThermalGovernor]) y de memoria ([MemoryGuard]) entre secciones
 * - Deduplicación alfabética de referencias APA 7, ensamblado de [NoriDocumentSnapshot] y parcheo puntual [applyTargetPatch].
 */
class NoriDocumentOrchestrator(
    private val modelPool: ModelPoolManager,
    private val ragDatabase: KofuRagDatabase,
    private val documentStore: NoriDocumentStore,
    private val checkpointStore: NoriCheckpointStore,
    private val templateCenter: TemplateCenterRepository,
    private val thermalGovernor: ThermalGovernor,
    private val attachmentIndex: SessionAttachmentIndex = SessionAttachmentIndex(),
    private val appContext: Context? = null
) {
    companion object {
        private const val TAG = "NoriDocOrch"
        const val MAX_TOOL_CALLS_PER_TURN = 3
        const val MAX_TOOL_ROUNDS = 3
        const val SHORT_MODE_MAX_TOKENS = 2048
        const val SECTION_MAX_TOKENS = 1024
        const val PATCH_MAX_TOKENS = 768
        private const val ROLLING_SUMMARY_WINDOW = 3
        private const val ROLLING_SUMMARY_MAX_CHARS = 1000 // ~250 tokens
        private const val RAG_SECTION_CHAR_BUDGET = 1600

        @Volatile
        private var sharedInstance: NoriDocumentOrchestrator? = null

        /**
         * Instancia compartida a nivel aplicación para que ChatScreen, DocumentsScreen y NoriEditorScreen
         * compartan adjuntos de sesión, estado de progreso y orquestación sin depender de rememberCoroutineScope.
         */
        fun getInstance(context: Context): NoriDocumentOrchestrator {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: run {
                    val appCtx = context.applicationContext
                    val pool = LlamaRepository.ensurePoolInitialized(appCtx)
                    val rag = KofuRagDatabase.getInstance(appCtx)
                    val docStore = NoriDocumentStore(appCtx)
                    val cpStore = NoriCheckpointStore(appCtx)
                    val tplCenter = TemplateCenterRepository(appCtx)
                    val thermal = NoriInferenceService.getThermalGovernor() ?: ThermalGovernor(appCtx)
                    NoriDocumentOrchestrator(
                        modelPool = pool,
                        ragDatabase = rag,
                        documentStore = docStore,
                        checkpointStore = cpStore,
                        templateCenter = tplCenter,
                        thermalGovernor = thermal,
                        attachmentIndex = SessionAttachmentIndex(),
                        appContext = appCtx
                    ).also { sharedInstance = it }
                }
            }
        }
    }

    private data class SectionPlan(
        val index: Int,
        val heading: String,
        val objective: String,
        val keyPoints: List<String>,
        val includeTable: Boolean,
        val ragQuery: String
    )

    private data class DocumentBlueprint(
        val title: String,
        val runningHead: String,
        val authors: List<String>,
        val affiliation: String,
        val abstractSummary: String,
        val keywords: List<String>,
        val sections: List<SectionPlan>
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("title", title)
            put("running_head", runningHead)
            put("authors", JSONArray(authors))
            put("affiliation", affiliation)
            put("abstract_summary", abstractSummary)
            put("keywords", JSONArray(keywords))
            val secArr = JSONArray()
            for (s in sections) {
                secArr.put(
                    JSONObject().apply {
                        put("section_index", s.index)
                        put("heading", s.heading)
                        put("objective", s.objective)
                        put("key_points", JSONArray(s.keyPoints))
                        put("include_table", s.includeTable)
                        put("rag_query", s.ragQuery)
                    }
                )
            }
            put("sections", secArr)
        }

        companion object {
            fun fromJson(obj: JSONObject, fallbackTopic: String): DocumentBlueprint {
                val title = obj.optString("title", fallbackTopic).ifBlank { fallbackTopic }
                val runningHead = obj.optString("running_head", title.take(45)).uppercase()
                val authors = jsonStringList(obj.optJSONArray("authors")).ifEmpty { listOf("Autor") }
                val affiliation = obj.optString("affiliation", "Experimento Nori")
                val abs = obj.optString("abstract_summary", obj.optString("abstract", ""))
                val keywords = jsonStringList(obj.optJSONArray("keywords"))
                val secArr = obj.optJSONArray("sections")
                val sections = mutableListOf<SectionPlan>()
                if (secArr != null) {
                    for (i in 0 until secArr.length()) {
                        val s = secArr.optJSONObject(i) ?: continue
                        val heading = s.optString("heading", s.optString("title", "Sección ${i + 1}")).trim()
                        if (heading.isEmpty()) continue
                        sections.add(
                            SectionPlan(
                                index = s.optInt("section_index", i + 1),
                                heading = heading,
                                objective = s.optString("objective", "Desarrollar análisis fundamentado sobre $heading."),
                                keyPoints = jsonStringList(s.optJSONArray("key_points")),
                                includeTable = s.optBoolean("include_table", false),
                                ragQuery = s.optString("rag_query", "$fallbackTopic $heading")
                            )
                        )
                    }
                }
                return DocumentBlueprint(title, runningHead, authors, affiliation, abs, keywords, sections)
            }
        }
    }

    private val pauseRequested = AtomicBoolean(false)
    private val cancelRequested = AtomicBoolean(false)

    private val _progress = MutableStateFlow<DocumentJobProgress?>(null)
    val progress: StateFlow<DocumentJobProgress?> = _progress.asStateFlow()

    private val _lastResult = MutableStateFlow<DocumentOrchestrationResult?>(null)
    val lastResult: StateFlow<DocumentOrchestrationResult?> = _lastResult.asStateFlow()

    val attachments: SessionAttachmentIndex get() = attachmentIndex
    val documents: NoriDocumentStore get() = documentStore
    val checkpoints: NoriCheckpointStore get() = checkpointStore
    val templates: TemplateCenterRepository get() = templateCenter

    fun pauseActiveJob() {
        pauseRequested.set(true)
        modelPool.stopGeneration()
    }

    fun cancelActiveJob() {
        cancelRequested.set(true)
        modelPool.stopGeneration()
    }

    fun clearProgress() {
        _progress.value = null
    }

    fun clearLastResult() {
        _lastResult.value = null
    }

    /**
     * Genera un documento nuevo en modo Corto (2–4 págs, 1 JSON) o Medio/Largo (6–17 págs,
     * arquitectura blueprint + bucle por sección con checkpoints atómicos).
     */
    suspend fun generateDocument(
        request: DocumentGenerationRequest,
        onProgress: ((DocumentJobProgress) -> Unit)? = null
    ): DocumentOrchestrationResult {
        pauseRequested.set(false)
        cancelRequested.set(false)

        val jobId = "job_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val sanitizedTopic = MudaProtocol.sanitizeUserInput(request.topic)
        val styleGuide = request.styleGuideId?.let { templateCenter.findStyleGuideById(it) }
            ?: templateCenter.detectStyleGuide(request.templateName, sanitizedTopic, request.format.wireName)

        // Modo Corto (o formatos PPTX/XLSX en 1 pasada)
        val useSinglePass = request.length.isSinglePass || request.format != NoriDocFormat.DOCX
        val result = if (useSinglePass) {
            runShortMode(
                jobId = jobId,
                request = request.copy(topic = sanitizedTopic),
                styleGuide = styleGuide,
                onProgress = onProgress
            )
        } else {
            // Modo Medio / Largo (6–17 págs -> 6–16 secciones)
            val targetSections = (request.targetSectionsOverride ?: request.length.defaultSectionCount).coerceIn(6, 16)
            runLongDocumentPipeline(
                jobId = jobId,
                request = request.copy(topic = sanitizedTopic),
                styleGuide = styleGuide,
                targetSections = targetSections,
                existingCheckpoint = null,
                onProgress = onProgress
            )
        }
        _lastResult.value = result
        return result
    }

    /**
     * Reanuda un trabajo interrumpido (por pausa térmica, memoria o muerte `lmkd`) desde su último checkpoint atómico.
     */
    suspend fun resumeFromCheckpoint(
        jobId: String,
        onProgress: ((DocumentJobProgress) -> Unit)? = null
    ): DocumentOrchestrationResult {
        pauseRequested.set(false)
        cancelRequested.set(false)

        val cp = checkpointStore.load(jobId)
            ?: return DocumentOrchestrationResult.Failed(jobId, "No se encontró checkpoint para '$jobId'")
                .also { _lastResult.value = it }

        if (cp.degradedContextLength != null) {
            modelPool.setDegradedContextLength(cp.degradedContextLength)
        }

        val format = NoriDocFormat.fromWireName(cp.format) ?: NoriDocFormat.DOCX
        val styleGuide = templateCenter.detectStyleGuide(cp.templateId, cp.topic, format.wireName)
        val req = DocumentGenerationRequest(
            topic = cp.topic,
            format = format,
            length = if (cp.totalSections >= 11) DocumentLengthPreset.LONG else DocumentLengthPreset.MEDIUM,
            templatePath = cp.templateId,
            targetSectionsOverride = cp.totalSections
        )
        return runLongDocumentPipeline(
            jobId = cp.jobId,
            request = req,
            styleGuide = styleGuide,
            targetSections = cp.totalSections,
            existingCheckpoint = cp,
            onProgress = onProgress
        ).also { _lastResult.value = it }
    }

    /**
     * Parcheo puntual con IA (`applyTargetPatch`): adquiere `ModelRole.DOCUMENT`, regenera EXCLUSIVAMENTE
     * el elemento `targetId` (`block_<i>`, `slide_<i>`, `sheet_<i>`) sin tocar hermanos, actualiza
     * el snapshot en [NoriDocumentStore] y devuelve el snapshot parcheado.
     */
    suspend fun applyTargetPatch(
        docId: String,
        snapshot: NoriDocumentSnapshot,
        targetId: String,
        instruction: String,
        useGbnfGrammar: Boolean = false
    ): Result<NoriDocumentSnapshot> = runCatching {
        val normalized = snapshot.ensureIds()
        val elementJson = normalized.getTargetElementJson(targetId)
            ?: throw SnapshotTargetNotFoundException(targetId)

        val sanitizedInstruction = MudaProtocol.sanitizeUserInput(instruction)
        val neighborCtx = normalized.getNeighborContext(targetId)
        val ragHits = ragDatabase.searchHybrid(
            query = "${normalized.title} $sanitizedInstruction",
            topK = 3,
            attachmentIndex = attachmentIndex
        )
        val ragBlock = formatHitsCompact(ragHits, 900)

        val prompt = MudaProtocol.buildTargetPatchPrompt(
            format = normalized.format.wireName,
            targetId = targetId,
            instruction = sanitizedInstruction,
            currentElementJson = elementJson.toString(),
            neighborContext = neighborCtx,
            ragEvidence = ragBlock
        )

        var patchObj: JSONObject? = null
        var lastRaw = ""
        for (attempt in 0..1) {
            val userMsg = if (attempt == 0) {
                prompt
            } else {
                "$prompt\nIMPORTANTE: Tu respuesta anterior no fue JSON válido. Devuelve SOLO un objeto JSON {...} para $targetId."
            }
            val raw = runSingleModelTurn(
                history = listOf(TurnMessage("user", userMsg)),
                maxTokens = PATCH_MAX_TOKENS,
                temperature = 0.2f,
                useGbnfGrammar = useGbnfGrammar
            )
            lastRaw = raw
            val parsed = MudaProtocol.extractAndRepairJson(raw)
            if (parsed != null && parsed.length() > 0) {
                patchObj = parsed
                break
            }
        }

        val finalPatch = patchObj ?: error("El modelo no devolvió un parche JSON válido para $targetId: ${lastRaw.take(160)}")
        val patched = normalized.applyTargetPatch(targetId, finalPatch)
        documentStore.save(docId, patched)
        modelPool.markDocumentTurnCompleted()
        patched
    }

    // =========================================================================
    // MODO CORTO (2–4 págs: bucle <tool_call> RAG + 1 JSON completo max_tokens=2048)
    // =========================================================================

    private suspend fun runShortMode(
        jobId: String,
        request: DocumentGenerationRequest,
        styleGuide: StyleGuide,
        onProgress: ((DocumentJobProgress) -> Unit)?
    ): DocumentOrchestrationResult {
        emitProgress(
            DocumentJobProgress(
                jobId = jobId,
                title = request.topic.take(60),
                format = request.format,
                phase = "Investigando fuentes RAG",
                currentSection = 0,
                totalSections = 1,
                message = "Consultando base KBIN y adjuntos..."
            ),
            onProgress
        )

        val ragSources = LinkedHashSet<String>()
        val initialHits = ragDatabase.searchHybrid(
            query = request.topic,
            topK = 5,
            attachmentIndex = attachmentIndex
        )
        initialHits.forEach { ragSources.add(it.citation) }

        val userPrompt = buildString {
            append("Genera un documento en formato ${request.format.wireName.uppercase()} (estilo ${styleGuide.label}) sobre: \"${request.topic}\".\n")
            if (request.chatBriefing.isNotBlank()) {
                append("Contexto previo de la conversación:\n${request.chatBriefing}\n")
            }
            if (attachmentIndex.listAttachments().isNotEmpty()) {
                val names = attachmentIndex.listAttachments().joinToString(", ") { it.filename }
                append("Archivos adjuntos indexados en RAG: $names.\n")
            }
            append("Consulta primero las herramientas RAG y devuelve únicamente el JSON final válido.")
        }

        val outcome = try {
            runMultiTurnToolLoop(
                initialUserMessage = userPrompt,
                maxTokens = SHORT_MODE_MAX_TOKENS,
                expectedFormat = request.format.wireName,
                ragSourcesOut = ragSources,
                useGbnfGrammar = request.useGbnfGrammar,
                onToolStep = { toolName ->
                    emitProgress(
                        DocumentJobProgress(
                            jobId = jobId,
                            title = request.topic.take(60),
                            format = request.format,
                            phase = "Tool RAG: $toolName",
                            currentSection = 0,
                            totalSections = 1,
                            decodeTps = modelPool.lastTelemetry.value.decodeTps,
                            temperatureC = thermalGovernor.snapshot.value.temperatureC,
                            thermalState = thermalGovernor.snapshot.value.state
                        ),
                        onProgress
                    )
                }
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            return DocumentOrchestrationResult.Failed(jobId, e.message ?: "Error generando documento")
        }

        return when (outcome) {
            is MudaTurnOutput.InsufficientEvidence -> {
                DocumentOrchestrationResult.InsufficientEvidence(
                    jobId = jobId,
                    missingTopics = outcome.missingTopics,
                    suggestedQueries = outcome.suggestedQueries
                )
            }
            is MudaTurnOutput.FinalJson -> {
                val snapshot = assembleSnapshotFromJson(
                    json = outcome.json,
                    format = request.format,
                    fallbackTitle = request.topic,
                    templatePath = request.templatePath,
                    extraReferences = ragSources.toList()
                )
                val docId = documentStore.generateDocId()
                val meta = documentStore.save(docId, snapshot, ragSources = ragSources.toList())
                modelPool.recordDocumentSummary(
                    title = snapshot.title,
                    format = snapshot.format.wireName,
                    sections = extractSectionTitles(snapshot),
                    ragSources = ragSources.toList()
                )
                modelPool.markDocumentTurnCompleted()
                emitProgress(
                    DocumentJobProgress(
                        jobId = jobId,
                        title = snapshot.title,
                        format = snapshot.format,
                        phase = "Completado",
                        currentSection = 1,
                        totalSections = 1,
                        decodeTps = modelPool.lastTelemetry.value.decodeTps,
                        temperatureC = thermalGovernor.snapshot.value.temperatureC,
                        thermalState = thermalGovernor.snapshot.value.state,
                        status = JobStatus.COMPLETED,
                        message = "Documento listo (${meta.pageCount} págs, ${meta.wordCount} palabras)"
                    ),
                    onProgress
                )
                DocumentOrchestrationResult.Completed(
                    jobId = jobId,
                    docId = docId,
                    snapshot = snapshot,
                    meta = meta,
                    ragSources = ragSources.toList()
                )
            }
            is MudaTurnOutput.InvalidOutput -> {
                DocumentOrchestrationResult.Failed(jobId, "Salida JSON inválida: ${outcome.reason}")
            }
            is MudaTurnOutput.ToolCalls -> {
                DocumentOrchestrationResult.Failed(jobId, "El modelo excedió el límite de llamadas de herramientas sin emitir JSON final")
            }
        }
    }

    // =========================================================================
    // MODO MEDIO / LARGO (6–17 págs: Blueprint -> Secciones 1..N con Checkpoints)
    // =========================================================================

    private suspend fun runLongDocumentPipeline(
        jobId: String,
        request: DocumentGenerationRequest,
        styleGuide: StyleGuide,
        targetSections: Int,
        existingCheckpoint: NoriJobCheckpoint?,
        onProgress: ((DocumentJobProgress) -> Unit)?
    ): DocumentOrchestrationResult {
        val ragSources = LinkedHashSet<String>()
        existingCheckpoint?.referencesJson?.forEach { ragSources.add(it) }

        // 1. Obtener o restaurar Blueprint (Turno 1)
        val blueprint: DocumentBlueprint = if (existingCheckpoint != null && existingCheckpoint.blueprintJson.isNotBlank()) {
            val bpObj = runCatching { JSONObject(existingCheckpoint.blueprintJson) }.getOrNull()
            if (bpObj != null) {
                DocumentBlueprint.fromJson(bpObj, request.topic)
            } else {
                createFallbackBlueprint(request.topic, styleGuide, targetSections)
            }
        } else {
            emitProgress(
                DocumentJobProgress(
                    jobId = jobId,
                    title = request.topic.take(60),
                    format = request.format,
                    phase = "Planificando arquitectura ($targetSections secciones)",
                    currentSection = 0,
                    totalSections = targetSections,
                    temperatureC = thermalGovernor.snapshot.value.temperatureC,
                    thermalState = thermalGovernor.snapshot.value.state
                ),
                onProgress
            )
            generateBlueprint(request, styleGuide, targetSections, ragSources)
        }

        val totalSections = blueprint.sections.size.coerceAtLeast(1)
        val completedSectionsJson = existingCheckpoint?.completedSectionsJson?.toMutableList() ?: mutableListOf()
        val rollingSummaries = ArrayDeque<String>()
        if (!existingCheckpoint?.rollingSummary.isNullOrBlank()) {
            existingCheckpoint!!.rollingSummary.lines().filter { it.isNotBlank() }.takeLast(ROLLING_SUMMARY_WINDOW)
                .forEach { rollingSummaries.addLast(it) }
        }
        val collectedRefs = LinkedHashSet<String>()
        existingCheckpoint?.referencesJson?.forEach { collectedRefs.add(it) }

        var checkpoint = (existingCheckpoint ?: NoriJobCheckpoint(
            jobId = jobId,
            title = blueprint.title,
            format = request.format.wireName,
            topic = request.topic,
            status = JobStatus.IN_PROGRESS,
            currentSectionIndex = 0,
            totalSections = totalSections,
            blueprintJson = blueprint.toJson().toString(),
            templateId = request.templatePath,
            attachedSourceIds = attachmentIndex.listAttachments().map { it.id }
        )).copy(status = JobStatus.IN_PROGRESS, totalSections = totalSections)

        checkpointStore.save(checkpoint)

        // 2. Bucle Turnos 2..N: 1 sección por turno + RAG local + rolling summary 3 secciones + checkpoint atómico
        val startIdx = completedSectionsJson.size
        for (secIdx in startIdx until totalSections) {
            if (cancelRequested.get()) {
                checkpoint = checkpoint.copy(status = JobStatus.PAUSED_USER, lastError = "Cancelado por el usuario")
                checkpointStore.save(checkpoint)
                return DocumentOrchestrationResult.Paused(checkpoint, "Generación cancelada por el usuario")
            }
            if (pauseRequested.get()) {
                checkpoint = checkpoint.copy(status = JobStatus.PAUSED_USER)
                checkpointStore.save(checkpoint)
                return DocumentOrchestrationResult.Paused(checkpoint, "Pausado en sección $secIdx/$totalSections")
            }

            // Control de memoria ANTES de lanzar la siguiente sección
            val memSnap = MemoryGuard.sample(appContext)
            if (memSnap.pressure == MemoryPressure.LOW_MEMORY_KILL_RISK) {
                checkpoint = checkpoint.copy(
                    status = JobStatus.PAUSED_MEMORY,
                    degradedContextLength = 2048,
                    lastError = "RAM baja (${memSnap.memAvailableMb} MB disp.); guardado para reanudar"
                )
                checkpointStore.save(checkpoint)
                return DocumentOrchestrationResult.Paused(checkpoint, checkpoint.lastError!!)
            }

            // Control térmico ANTES de lanzar la sección
            val thermalSnap = thermalGovernor.pollNow()
            if (thermalSnap.state == ThermalState.CRITICAL_COOLDOWN) {
                emitProgress(
                    DocumentJobProgress(
                        jobId = jobId,
                        title = blueprint.title,
                        format = request.format,
                        phase = "Enfriamiento térmico (${thermalSnap.temperatureC?.let { "%.1f°C".format(it) } ?: "CRÍTICO"})",
                        currentSection = secIdx,
                        totalSections = totalSections,
                        thermalState = thermalSnap.state,
                        temperatureC = thermalSnap.temperatureC,
                        status = JobStatus.PAUSED_THERMAL,
                        message = "Esperando enfriamiento seguro..."
                    ),
                    onProgress
                )
                delay(thermalSnap.interSectionPauseMs)
                val afterCool = thermalGovernor.pollNow()
                if (afterCool.state == ThermalState.CRITICAL_COOLDOWN) {
                    checkpoint = checkpoint.copy(
                        status = JobStatus.PAUSED_THERMAL,
                        lastError = "Pausa térmica preventiva en sección ${secIdx + 1}/$totalSections"
                    )
                    checkpointStore.save(checkpoint)
                    return DocumentOrchestrationResult.Paused(checkpoint, checkpoint.lastError!!)
                }
            }

            val plan = blueprint.sections[secIdx]
            emitProgress(
                DocumentJobProgress(
                    jobId = jobId,
                    title = blueprint.title,
                    format = request.format,
                    phase = "Redactando sección ${secIdx + 1}/$totalSections",
                    currentSection = secIdx,
                    totalSections = totalSections,
                    currentHeading = plan.heading,
                    decodeTps = modelPool.lastTelemetry.value.decodeTps,
                    temperatureC = thermalSnap.temperatureC,
                    thermalState = thermalSnap.state,
                    message = plan.heading
                ),
                onProgress
            )

            // RAG local específico para esta sección
            val localHits = ragDatabase.searchHybrid(
                query = "${plan.ragQuery} ${plan.heading}",
                keywords = plan.keyPoints,
                topK = 5,
                attachmentIndex = attachmentIndex
            )
            localHits.forEach { hit ->
                ragSources.add(hit.citation)
                ragDatabase.getCitationMetadata(hit.docId, attachmentIndex)?.let { meta ->
                    collectedRefs.add(meta.apa7Reference)
                }
            }

            val rollingText = buildRollingSummaryText(rollingSummaries)
            val ragEvidence = formatHitsCompact(localHits, RAG_SECTION_CHAR_BUDGET)
            val sectionPrompt = MudaProtocol.buildSectionChunkPrompt(
                docTitle = blueprint.title,
                sectionIndex = secIdx + 1,
                totalSections = totalSections,
                sectionHeading = plan.heading,
                sectionObjective = plan.objective,
                keyPoints = plan.keyPoints,
                includeTable = plan.includeTable,
                rollingSummary = rollingText,
                ragEvidence = ragEvidence
            )

            // Generación con validación/reparación JSON + máx 1 reintento (max_tokens = 1024)
            val sectionJson = generateSingleSectionWithRetry(
                prompt = sectionPrompt,
                plan = plan,
                useGbnfGrammar = request.useGbnfGrammar
            )

            completedSectionsJson.add(sectionJson.toString())

            // Actualizar rolling summary (últimas 3 secciones, <= ~250 tok)
            val secSummary = sectionJson.optString("section_summary", "").trim()
                .ifEmpty { summarizeSectionBlocks(sectionJson.optJSONArray("blocks"), plan.heading) }
            rollingSummaries.addLast("Sec ${secIdx + 1} (${plan.heading}): ${secSummary.take(280)}")
            while (rollingSummaries.size > ROLLING_SUMMARY_WINDOW) {
                rollingSummaries.removeFirst()
            }

            // Recolectar referencias APA 7 declaradas por la sección
            sectionJson.optJSONArray("references_apa7")?.let { refsArr ->
                for (r in 0 until refsArr.length()) {
                    val ref = refsArr.optString(r, "").trim()
                    if (ref.isNotEmpty()) collectedRefs.add(ref)
                }
            }

            // Checkpoint atómico inmediato tras completar la sección
            checkpoint = checkpoint.copy(
                currentSectionIndex = secIdx + 1,
                completedSectionsJson = completedSectionsJson.toList(),
                rollingSummary = rollingSummaries.joinToString("\n"),
                referencesJson = collectedRefs.toList(),
                status = JobStatus.IN_PROGRESS
            )
            checkpointStore.save(checkpoint)

            // Pausa inter-sección guiada por ThermalGovernor (200 ms / 1 s / 3.5 s)
            if (secIdx + 1 < totalSections) {
                val postThermal = thermalGovernor.pollNow()
                if (postThermal.interSectionPauseMs > 0L) {
                    delay(postThermal.interSectionPauseMs)
                }
            }
        }

        // 3. Turno final: deduplicación alfabética APA 7 + ensamblado de NoriDocumentSnapshot
        val allBlocks = mutableListOf<DocxBlock>()
        for (rawSec in completedSectionsJson) {
            val secObj = runCatching { JSONObject(rawSec) }.getOrNull() ?: continue
            val blocksArr = secObj.optJSONArray("blocks") ?: continue
            for (i in 0 until blocksArr.length()) {
                val bObj = blocksArr.optJSONObject(i) ?: continue
                allBlocks.add(DocxBlock.fromJson(bObj))
            }
        }

        val dedupRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(collectedRefs.toList())
        val docxSnapshot = NoriDocumentSnapshot.Docx(
            DocxSnapshot(
                title = blueprint.title,
                style = styleGuide.id,
                templatePath = request.templatePath,
                coverPage = DocxCoverPage(
                    runningHead = blueprint.runningHead,
                    title = blueprint.title,
                    authors = blueprint.authors,
                    affiliation = blueprint.affiliation,
                    date = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                ),
                abstractSection = if (blueprint.abstractSummary.isNotBlank()) {
                    DocxAbstract(text = blueprint.abstractSummary, keywords = blueprint.keywords)
                } else null,
                blocks = allBlocks,
                referencesApa7 = dedupRefs
            )
        ).ensureIds()

        val docId = checkpoint.snapshotDocId ?: documentStore.generateDocId()
        val meta = documentStore.save(docId, docxSnapshot, ragSources = ragSources.toList())
        checkpoint = checkpoint.copy(
            status = JobStatus.COMPLETED,
            currentSectionIndex = totalSections,
            snapshotDocId = docId,
            referencesJson = dedupRefs
        )
        checkpointStore.save(checkpoint)

        modelPool.recordDocumentSummary(
            title = docxSnapshot.title,
            format = "docx",
            sections = blueprint.sections.map { it.heading },
            ragSources = ragSources.toList()
        )
        modelPool.markDocumentTurnCompleted()

        emitProgress(
            DocumentJobProgress(
                jobId = jobId,
                title = docxSnapshot.title,
                format = NoriDocFormat.DOCX,
                phase = "Completado",
                currentSection = totalSections,
                totalSections = totalSections,
                decodeTps = modelPool.lastTelemetry.value.decodeTps,
                temperatureC = thermalGovernor.snapshot.value.temperatureC,
                thermalState = thermalGovernor.snapshot.value.state,
                status = JobStatus.COMPLETED,
                message = "Documento ensamblado (${meta.pageCount} págs, ${meta.wordCount} palabras)"
            ),
            onProgress
        )

        return DocumentOrchestrationResult.Completed(
            jobId = jobId,
            docId = docId,
            snapshot = docxSnapshot,
            meta = meta,
            ragSources = ragSources.toList()
        )
    }

    // =========================================================================
    // Bucle multi-turno <tool_call> RAG (máx 3 llamadas por turno)
    // =========================================================================

    private fun isMudaRag270mActive(): Boolean {
        val docBinding = modelPool.getSlotBinding(ModelRole.DOCUMENT)
        return MudaProtocol.isMudaRag270mModel(docBinding?.modelId) ||
            MudaProtocol.isMudaRag270mModel(docBinding?.filePath) ||
            MudaProtocol.isMudaRag270mModel(docBinding?.modelName)
    }

    private suspend fun runMultiTurnToolLoop(
        initialUserMessage: String,
        maxTokens: Int,
        expectedFormat: String?,
        ragSourcesOut: MutableSet<String>,
        useGbnfGrammar: Boolean,
        onToolStep: ((String) -> Unit)? = null
    ): MudaTurnOutput {
        if (isMudaRag270mActive()) {
            return runMudaRag270mLoop(
                initialUserMessage = initialUserMessage,
                maxTokens = maxTokens,
                expectedFormat = expectedFormat,
                ragSourcesOut = ragSourcesOut,
                useGbnfGrammar = useGbnfGrammar,
                onToolStep = onToolStep
            )
        }

        val history = mutableListOf(TurnMessage("user", initialUserMessage))

        for (round in 0..(MAX_TOOL_ROUNDS + 1)) {
            val rawOut = runSingleModelTurn(
                history = history,
                maxTokens = maxTokens,
                temperature = 0.25f,
                useGbnfGrammar = useGbnfGrammar
            )
            val parsed = MudaProtocol.parseModelTurn(rawOut, maxToolCalls = MAX_TOOL_CALLS_PER_TURN)

            when (parsed) {
                is MudaTurnOutput.ToolCalls -> {
                    if (round > MAX_TOOL_ROUNDS) {
                        return parsed
                    }
                    if (round == MAX_TOOL_ROUNDS) {
                        // Pedir cierre JSON inmediato y ejecutar 1 turno final en la siguiente iteración
                        history.add(TurnMessage("model", rawOut))
                        history.add(
                            TurnMessage(
                                "user",
                                "Ya tienes evidencia RAG suficiente. Emite AHORA únicamente el objeto JSON final válido sin más tool_call."
                            )
                        )
                        continue
                    }
                    history.add(TurnMessage("model", rawOut))
                    val toolResponses = StringBuilder()
                    for (call in parsed.calls.take(MAX_TOOL_CALLS_PER_TURN)) {
                        onToolStep?.invoke(call.name)
                        val toolResultJson = executeRagTool(call, ragSourcesOut)
                        if (toolResponses.isNotEmpty()) toolResponses.append('\n')
                        toolResponses.append(MudaProtocol.formatToolResponse(call.name, toolResultJson))
                    }
                    history.add(TurnMessage("tool", toolResponses.toString()))
                }
                is MudaTurnOutput.FinalJson -> {
                    val (valid, reason) = MudaProtocol.validateFinalJson(parsed.json, expectedFormat)
                    if (valid || round >= MAX_TOOL_ROUNDS) {
                        return parsed
                    }
                    // 1 reintento correctivo si la estructura JSON estaba incompleta
                    history.add(TurnMessage("model", rawOut))
                    history.add(
                        TurnMessage(
                            "user",
                            "El JSON omitió campos requeridos ($reason). Corrige y responde SOLO con el JSON completo válido."
                        )
                    )
                }
                is MudaTurnOutput.InsufficientEvidence -> return parsed
                is MudaTurnOutput.InvalidOutput -> {
                    if (round >= 1) return parsed
                    history.add(TurnMessage("model", rawOut))
                    history.add(
                        TurnMessage(
                            "user",
                            "Formato inválido (${parsed.reason}). Responde ÚNICAMENTE con <tool_call> o con un objeto JSON válido que inicie con { y termine con }."
                        )
                    )
                }
            }
        }

        return MudaTurnOutput.InvalidOutput("Límite de rondas alcanzado", "")
    }

    private suspend fun runMudaRag270mLoop(
        initialUserMessage: String,
        maxTokens: Int,
        expectedFormat: String?,
        ragSourcesOut: MutableSet<String>,
        useGbnfGrammar: Boolean,
        onToolStep: ((String) -> Unit)? = null
    ): MudaTurnOutput {
        onToolStep?.invoke(MudaProtocol.TOOL_HYBRID_SEARCH)
        val hits = ragDatabase.searchHybrid(
            query = initialUserMessage,
            topK = 6,
            attachmentIndex = attachmentIndex
        )
        hits.forEach { ragSourcesOut.add(it.citation) }
        val contextText = formatHitsCompact(hits, 2400)
            .ifBlank { "Sin documentos locales adicionales; usa conocimiento verificado del usuario." }

        var lastRaw = ""
        for (attempt in 0..1) {
            val question = if (attempt == 0) {
                initialUserMessage
            } else {
                "$initialUserMessage\nIMPORTANTE: Responde ÚNICAMENTE con un objeto JSON válido que inicie con { y termine con }."
            }
            val prompt270 = MudaProtocol.formatMudaRag270mPrompt(context = contextText, question = question)
            val rawOut = runSingleModelTurn(
                history = listOf(TurnMessage("user", prompt270)),
                maxTokens = maxTokens,
                temperature = 0.20f,
                useGbnfGrammar = useGbnfGrammar,
                systemPromptOverride = "",
                stopSequences = listOf("</ans>", "<eos>", "<end_of_turn>")
            )
            lastRaw = MudaProtocol.stripMudaRag270mWrapper(rawOut)
            if (lastRaw.equals("NO_DATA", ignoreCase = true)) {
                return MudaTurnOutput.InsufficientEvidence(
                    json = JSONObject().put("status", "insufficient_evidence"),
                    missingTopics = listOf(initialUserMessage.take(80)),
                    suggestedQueries = emptyList()
                )
            }
            val parsed = MudaProtocol.parseModelTurn(lastRaw, maxToolCalls = 0)
            if (parsed is MudaTurnOutput.FinalJson) {
                val (valid, _) = MudaProtocol.validateFinalJson(parsed.json, expectedFormat)
                if (valid || attempt == 1) return parsed
            } else if (parsed is MudaTurnOutput.InsufficientEvidence) {
                return parsed
            }
        }
        return MudaProtocol.parseModelTurn(lastRaw, maxToolCalls = 0)
    }

    /**
     * Ejecuta una de las 4 herramientas oficiales del protocolo Modo Mudo sobre [KofuRagDatabase] y [SessionAttachmentIndex].
     */
    fun executeRagTool(call: MudaToolCall, ragSourcesOut: MutableSet<String>? = null): JSONObject {
        val args = call.arguments
        return when (call.name) {
            MudaProtocol.TOOL_VECTOR_SEARCH -> {
                val query = args.optString("query", "").trim()
                val collection = args.optString("collection", "").takeIf { it.isNotBlank() }
                val topK = args.optInt("top_k", 5).coerceIn(1, 20)
                val hits = ragDatabase.searchVector(
                    query = query,
                    topK = topK,
                    attachmentIndex = attachmentIndex,
                    collection = collection
                )
                hits.forEach { ragSourcesOut?.add(it.citation) }
                hitsToToolJson(hits)
            }
            MudaProtocol.TOOL_HYBRID_SEARCH -> {
                val semQuery = args.optString("semantic_query", args.optString("query", "")).trim()
                val keywords = jsonStringList(args.optJSONArray("keywords"))
                val topK = args.optInt("top_k", 6).coerceIn(1, 20)
                val hits = ragDatabase.searchHybrid(
                    query = semQuery,
                    keywords = keywords,
                    topK = topK,
                    attachmentIndex = attachmentIndex
                )
                hits.forEach { ragSourcesOut?.add(it.citation) }
                hitsToToolJson(hits)
            }
            MudaProtocol.TOOL_SQL_QUERY -> {
                val sql = args.optString("sql", "")
                ragDatabase.executeReadOnlySql(sql, maxRows = 30).toJson()
            }
            MudaProtocol.TOOL_CITATION_METADATA -> {
                val docIds = jsonStringList(args.optJSONArray("doc_ids"))
                val metas = ragDatabase.getCitationMetadata(docIds, attachmentIndex)
                val arr = JSONArray()
                for (m in metas) {
                    ragSourcesOut?.add(m.apa7Reference)
                    arr.put(
                        JSONObject().apply {
                            put("doc_id", m.docId)
                            put("title", m.title)
                            put("domain", m.domain)
                            put("source_kind", m.sourceKind)
                            put("citation", m.citation)
                            put("apa7_reference", m.apa7Reference)
                        }
                    )
                }
                JSONObject().apply {
                    put("status", "ok")
                    put("citations", arr)
                }
            }
            else -> JSONObject().apply {
                put("status", "error")
                put("error", "Herramienta no reconocida: ${call.name}")
            }
        }
    }

    // =========================================================================
    // Helpers de Blueprint, Secciones y Ensamblado
    // =========================================================================

    private suspend fun generateBlueprint(
        request: DocumentGenerationRequest,
        styleGuide: StyleGuide,
        targetSections: Int,
        ragSourcesOut: MutableSet<String>
    ): DocumentBlueprint {
        val initialHits = ragDatabase.searchHybrid(
            query = request.topic,
            topK = 6,
            attachmentIndex = attachmentIndex
        )
        initialHits.forEach { ragSourcesOut.add(it.citation) }
        val ragContext = formatHitsCompact(initialHits, 1400)

        val prompt = MudaProtocol.buildBlueprintPrompt(
            topic = request.topic,
            targetSections = targetSections,
            styleGuideLabel = styleGuide.label,
            styleRules = styleGuide.rules,
            ragContext = ragContext
        )

        for (attempt in 0..1) {
            val raw = runSingleModelTurn(
                history = listOf(TurnMessage("user", prompt)),
                maxTokens = SECTION_MAX_TOKENS,
                temperature = 0.25f,
                useGbnfGrammar = request.useGbnfGrammar
            )
            val parsed = MudaProtocol.extractAndRepairJson(raw)
            if (parsed != null) {
                val bp = DocumentBlueprint.fromJson(parsed, request.topic)
                if (bp.sections.size >= 4) {
                    return bp
                }
            }
        }

        Log.w(TAG, "Usando blueprint determinista basado en StyleGuide (${styleGuide.id})")
        return createFallbackBlueprint(request.topic, styleGuide, targetSections)
    }

    private suspend fun generateSingleSectionWithRetry(
        prompt: String,
        plan: SectionPlan,
        useGbnfGrammar: Boolean
    ): JSONObject {
        var lastRaw = ""
        for (attempt in 0..1) {
            val msg = if (attempt == 0) {
                prompt
            } else {
                "$prompt\nIMPORTANTE: Corrige el formato y devuelve ÚNICAMENTE un objeto JSON válido con la clave \"blocks\"."
            }
            val raw = runSingleModelTurn(
                history = listOf(TurnMessage("user", msg)),
                maxTokens = SECTION_MAX_TOKENS,
                temperature = 0.25f,
                useGbnfGrammar = useGbnfGrammar
            )
            lastRaw = raw
            val parsed = MudaProtocol.extractAndRepairJson(raw)
            if (parsed != null) {
                val blocks = parsed.optJSONArray("blocks") ?: parsed.optJSONArray("sections")
                if (blocks != null && blocks.length() > 0) {
                    if (!parsed.has("blocks")) parsed.put("blocks", blocks)
                    return parsed
                }
            }
        }

        // Respaldo limpio si el modelo devolvió prosa en vez de JSON tras 1 reintento
        val cleanedProse = MudaProtocol.stripThinkingBlocks(lastRaw).trim()
            .ifEmpty { "Desarrollo analítico de la sección ${plan.heading} basado en el plan editorial." }
        return JSONObject().apply {
            put("doc_type", "docx_section_chunk")
            put("section_index", plan.index)
            put("heading", plan.heading)
            put(
                "blocks",
                JSONArray().apply {
                    put(JSONObject().apply {
                        put("type", "heading")
                        put("level", 1)
                        put("text", plan.heading)
                    })
                    put(JSONObject().apply {
                        put("type", "paragraph")
                        put("text", cleanedProse)
                    })
                }
            )
            put("section_summary", cleanedProse.take(240))
            put("references_apa7", JSONArray())
        }
    }

    private suspend fun runSingleModelTurn(
        history: List<TurnMessage>,
        maxTokens: Int,
        temperature: Float,
        useGbnfGrammar: Boolean,
        systemPromptOverride: String? = null,
        stopSequences: List<String> = emptyList()
    ): String {
        val is270m = isMudaRag270mActive()
        val effectiveHistory = if (is270m && history.size == 1 && !history[0].content.trimStart().startsWith("<ctx>")) {
            val hits = ragDatabase.searchHybrid(
                query = history[0].content.take(240),
                topK = 4,
                attachmentIndex = attachmentIndex
            )
            val ctx = formatHitsCompact(hits, 1600).ifBlank { "Contexto del proyecto Nori." }
            listOf(TurnMessage("user", MudaProtocol.formatMudaRag270mPrompt(ctx, history[0].content)))
        } else {
            history
        }
        val effectiveSystem = systemPromptOverride ?: if (is270m) "" else MudaProtocol.MUDA_SYSTEM_PROMPT
        val effectiveStops = if (stopSequences.isNotEmpty()) {
            stopSequences
        } else if (is270m) {
            listOf("</ans>", "<eos>", "<end_of_turn>")
        } else {
            emptyList()
        }

        val req = GenerationRequest(
            systemPrompt = effectiveSystem,
            history = effectiveHistory,
            temperature = temperature,
            topP = 0.9f,
            repeatPenalty = 1.08f,
            maxTokens = maxTokens,
            grammarGbnf = if (useGbnfGrammar) MudaProtocol.MUDA_JSON_OR_TOOL_GBNF else null,
            stopSequences = effectiveStops
        )
        val out = StringBuilder()
        modelPool.generateStream(ModelRole.DOCUMENT, req).collect { token ->
            out.append(token)
        }
        val raw = out.toString()
        return if (is270m) MudaProtocol.stripMudaRag270mWrapper(raw) else raw
    }

    private fun createFallbackBlueprint(
        topic: String,
        styleGuide: StyleGuide,
        targetSections: Int
    ): DocumentBlueprint {
        val baseSpecs = styleGuide.requiredSections
        val sections = mutableListOf<SectionPlan>()
        if (baseSpecs.isNotEmpty()) {
            for (i in 0 until targetSections) {
                val spec = baseSpecs[i % baseSpecs.size]
                val heading = if (i < baseSpecs.size) spec.title else "${spec.title} — Parte ${(i / baseSpecs.size) + 1}"
                sections.add(
                    SectionPlan(
                        index = i + 1,
                        heading = heading,
                        objective = spec.objective,
                        keyPoints = listOf(topic, heading),
                        includeTable = spec.includeTable && i < baseSpecs.size,
                        ragQuery = "$topic $heading"
                    )
                )
            }
        } else {
            for (i in 1..targetSections) {
                sections.add(
                    SectionPlan(
                        index = i,
                        heading = "Sección $i: Análisis de $topic",
                        objective = "Desarrollar la dimensión $i del tema con sustento RAG.",
                        keyPoints = listOf(topic),
                        includeTable = i == 3,
                        ragQuery = topic
                    )
                )
            }
        }
        return DocumentBlueprint(
            title = topic,
            runningHead = topic.take(45).uppercase(),
            authors = listOf("Autor"),
            affiliation = "Experimento Nori",
            abstractSummary = "Documento estructurado sobre $topic generado offline con respaldo RAG.",
            keywords = topic.split(Regex("\\s+")).filter { it.length >= 4 }.take(5),
            sections = sections
        )
    }

    private fun assembleSnapshotFromJson(
        json: JSONObject,
        format: NoriDocFormat,
        fallbackTitle: String,
        templatePath: String?,
        extraReferences: List<String>
    ): NoriDocumentSnapshot {
        val copy = JSONObject(json.toString())
        copy.put("format", format.wireName)
        if (copy.optString("title", "").isBlank()) {
            val coverTitle = copy.optJSONObject("cover_page")?.optString("title", "").orEmpty()
            copy.put("title", coverTitle.ifBlank { fallbackTitle })
        }
        if (templatePath != null && !copy.has("template_path")) {
            copy.put("template_path", templatePath)
        }

        val combinedRefs = mutableListOf<String>()
        copy.optJSONArray("references_apa7")?.let { arr ->
            for (i in 0 until arr.length()) {
                val s = arr.optString(i, "").trim()
                if (s.isNotEmpty()) combinedRefs.add(s)
            }
        }
        combinedRefs.addAll(extraReferences)
        val sortedRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(combinedRefs)
        copy.put("references_apa7", JSONArray(sortedRefs))

        return NoriDocumentSnapshot.fromJson(copy).ensureIds()
    }

    private fun extractSectionTitles(snapshot: NoriDocumentSnapshot): List<String> = when (snapshot) {
        is NoriDocumentSnapshot.Docx -> snapshot.doc.blocks
            .filter { it.kind == DocxBlockKind.HEADING }
            .mapNotNull { it.text?.takeIf { t -> t.isNotBlank() } }
        is NoriDocumentSnapshot.Pptx -> snapshot.deck.slides.map { it.title }.filter { it.isNotBlank() }
        is NoriDocumentSnapshot.Xlsx -> snapshot.workbook.sheets.map { it.name }
    }

    private fun hitsToToolJson(hits: List<RagSearchHit>): JSONObject {
        val arr = JSONArray()
        for (h in hits) {
            arr.put(
                JSONObject().apply {
                    put("doc_id", h.docId)
                    put("source_kind", h.sourceKind)
                    put("title", h.title)
                    put("domain", h.domain)
                    put("citation", h.citation)
                    put("score", h.score)
                    put("text", h.text.take(650))
                }
            )
        }
        return JSONObject().apply {
            put("status", "ok")
            put("count", hits.size)
            put("results", arr)
        }
    }

    private fun formatHitsCompact(hits: List<RagSearchHit>, maxChars: Int): String {
        if (hits.isEmpty()) return "Sin resultados RAG directos."
        val sb = StringBuilder()
        for (h in hits) {
            val block = "[${h.docId} | ${h.citation}]\n${h.text.take(500)}\n"
            if (sb.length + block.length > maxChars && sb.isNotEmpty()) break
            sb.append(block)
        }
        return sb.toString().trim()
    }

    private fun buildRollingSummaryText(summaries: ArrayDeque<String>): String {
        if (summaries.isEmpty()) return ""
        return summaries.joinToString("\n").take(ROLLING_SUMMARY_MAX_CHARS)
    }

    private fun summarizeSectionBlocks(blocks: JSONArray?, heading: String): String {
        if (blocks == null) return heading
        for (i in 0 until blocks.length()) {
            val obj = blocks.optJSONObject(i) ?: continue
            val type = obj.optString("type", obj.optString("kind", ""))
            if (type == "paragraph") {
                val txt = obj.optString("text", "").trim()
                if (txt.isNotEmpty()) return txt.take(240)
            }
        }
        return heading
    }

    private fun emitProgress(p: DocumentJobProgress, callback: ((DocumentJobProgress) -> Unit)?) {
        _progress.value = p
        if (appContext != null) {
            runCatching {
                LlamaRepository.updateSectionTelemetry(p.currentSection, p.totalSections)
                NoriInferenceService.updateProgress(
                    label = p.phase,
                    role = ModelRole.DOCUMENT,
                    currentSection = p.currentSection,
                    totalSections = p.totalSections,
                    decodeTps = p.decodeTps,
                    jobId = p.jobId
                )
            }
        }
        callback?.invoke(p)
    }
}

private fun jsonStringList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val s = arr.optString(i, "").trim()
        if (s.isNotEmpty()) out.add(s)
    }
    return out
}
