package com.kofu.assistant.engine

import java.text.Normalizer

enum class DocumentFormat(
    val extension: String,
    val displayName: String,
    val mimeType: String
) {
    DOCX(
        extension = "docx",
        displayName = "Word APA 7",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    ),
    XLSX(
        extension = "xlsx",
        displayName = "Excel",
        mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    ),
    PPTX(
        extension = "pptx",
        displayName = "PowerPoint",
        mimeType = "application/vnd.presentationml.presentation"
    ),
    PDF(
        extension = "pdf",
        displayName = "PDF",
        mimeType = "application/pdf"
    ),
    JSON(
        extension = "json",
        displayName = "JSON",
        mimeType = "application/json"
    )
}

enum class ComposerChip(val label: String, val format: DocumentFormat?) {
    AUTO("Auto", null),
    CHAT("Chat", null),
    WORD_APA7("Word APA7", DocumentFormat.DOCX),
    EXCEL("Excel", DocumentFormat.XLSX),
    POWERPOINT("PowerPoint", DocumentFormat.PPTX),
    JSON("JSON", DocumentFormat.JSON)
}

enum class IntentType {
    CHAT,
    DOC_GEN,
    DOC_PATCH
}

enum class DocumentLengthTier(
    val label: String,
    val targetSections: IntRange,
    val pageRange: IntRange
) {
    SHORT("Corto (2-4 págs)", 3..5, 2..4),
    MEDIUM("Medio (6-10 págs)", 6..10, 6..10),
    LONG("Largo (15-17 págs)", 12..16, 15..17)
}

data class IntentRouteResult(
    val intent: IntentType,
    val targetRole: ModelRole,
    val format: DocumentFormat? = null,
    val requestedPages: Int? = null,
    val requestedSlides: Int? = null,
    val lengthTier: DocumentLengthTier = DocumentLengthTier.SHORT,
    val targetPatchId: String? = null,
    val confidence: Float = 1.0f,
    val routingLayer: Int = 2,
    val suggestedActionLabel: String? = null,
    val suggestedFormat: DocumentFormat? = null,
    val reason: String = ""
)

/**
 * 3-layer zero-extra-model dynamic intent router (PLAN Section 4):
 * - Layer 1: Explicit composer chip or editor targetPatchId override (absolute priority).
 * - Layer 2: O(1) lexical classifier detecting creation verbs + document artifacts + page/slide counts.
 * - Layer 3: Ambiguous academic/work queries routed to CHAT with a quick-action handoff pill
 *            (e.g., "Crear Word APA 7 con esto").
 */
object NoriIntentRouter {

    private val DIACRITICS_REGEX = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9_]+")
    private val PAGES_REGEX = Regex("\\b(\\d{1,3})\\s*(?:paginas?|pags?|cuartillas?|hojas?)\\b")
    private val SLIDES_REGEX = Regex("\\b(\\d{1,3})\\s*(?:diapositivas?|slides?|laminas?)\\b")

    private val CREATION_VERBS = setOf(
        "crea", "crear", "creame",
        "genera", "generar", "generame",
        "redacta", "redactar", "redactame",
        "elabora", "elaborar", "elaborame",
        "arma", "armar", "armame",
        "escribe", "escribir", "escribeme",
        "prepara", "preparar", "preparame",
        "disena", "disenar",
        "exporta", "exportar",
        "convierte", "convertir", "conviertelo",
        "haz", "hazme", "hacer",
        "produce", "producir",
        "construye", "construir",
        "maqueta", "maquetar",
        "compila", "compilar"
    )

    private val DOCX_ARTIFACTS = setOf(
        "documento", "documentos", "word", "docx", "dotx",
        "informe", "ensayo", "tesis", "tesina", "monografia",
        "reporte", "articulo", "memoria", "protocolo", "investigacion",
        "apa", "apa7", "resumen"
    )

    private val DOCX_PHRASES = listOf(
        "apa 7", "formato apa", "normas apa", "resumen ejecutivo", "marco teorico", "documento word"
    )

    private val PPTX_ARTIFACTS = setOf(
        "presentacion", "presentaciones", "pptx", "potx",
        "diapositiva", "diapositivas", "slide", "slides",
        "powerpoint", "deck", "ponencia"
    )

    private val PPTX_PHRASES = listOf(
        "power point", "presentacion ejecutiva", "en powerpoint"
    )

    private val XLSX_ARTIFACTS = setOf(
        "excel", "xlsx", "spreadsheet", "presupuesto", "cotizacion", "cronograma"
    )

    private val XLSX_PHRASES = listOf(
        "hoja de calculo", "hojas de calculo", "libro de excel",
        "tabla financiera", "tabla en excel", "planilla de calculo", "en excel"
    )

    private val PDF_ARTIFACTS = setOf("pdf")

    private val JSON_ARTIFACTS = setOf("json", "json_tags")
    private val JSON_PHRASES = listOf("esquema json", "etiquetas json", "en json", "formato json")

    private val AMBIGUOUS_WORK_PHRASES = listOf(
        "tengo una tarea", "tengo un trabajo", "tengo un proyecto",
        "trabajo final", "tarea de", "exposicion sobre", "exposicion de",
        "necesito investigar", "ayudame con mi ensayo", "ayudame con mi tesis",
        "ayudame con mi informe", "ayudame con mi tarea", "ayudame con mi presentacion",
        "para entregar", "para la universidad", "para mi clase"
    )

    fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        return DIACRITICS_REGEX.replace(decomposed, "").trim()
    }

    fun tokenize(normalized: String): Set<String> {
        if (normalized.isBlank()) return emptySet()
        return normalized.split(TOKEN_SPLIT_REGEX).filterTo(HashSet()) { it.isNotEmpty() }
    }

    fun route(
        userText: String,
        explicitChip: ComposerChip = ComposerChip.AUTO,
        targetPatchId: String? = null
    ): IntentRouteResult {
        val normalized = normalize(userText)
        val requestedPages = extractCount(PAGES_REGEX, normalized)
        val requestedSlides = extractCount(SLIDES_REGEX, normalized)
        val lengthTier = inferLengthTier(requestedPages, requestedSlides)

        // Layer 1: Explicit target patch or composer chip override
        if (!targetPatchId.isNullOrBlank()) {
            val fmt = explicitChip.format ?: detectFormat(normalized, tokenize(normalized)) ?: DocumentFormat.DOCX
            return IntentRouteResult(
                intent = IntentType.DOC_PATCH,
                targetRole = ModelRole.DOCUMENT,
                format = fmt,
                requestedPages = requestedPages,
                requestedSlides = requestedSlides,
                lengthTier = lengthTier,
                targetPatchId = targetPatchId,
                confidence = 1.0f,
                routingLayer = 1,
                reason = "Explicit editor target patch ($targetPatchId)"
            )
        }

        if (explicitChip == ComposerChip.CHAT) {
            return IntentRouteResult(
                intent = IntentType.CHAT,
                targetRole = ModelRole.CHAT,
                confidence = 1.0f,
                routingLayer = 1,
                reason = "Explicit Chat chip selected"
            )
        }

        if (explicitChip != ComposerChip.AUTO && explicitChip.format != null) {
            return IntentRouteResult(
                intent = IntentType.DOC_GEN,
                targetRole = ModelRole.DOCUMENT,
                format = explicitChip.format,
                requestedPages = requestedPages,
                requestedSlides = requestedSlides,
                lengthTier = lengthTier,
                confidence = 1.0f,
                routingLayer = 1,
                reason = "Explicit format chip: ${explicitChip.label}"
            )
        }

        // Layer 2: O(1) lexical classification
        val tokens = tokenize(normalized)
        val hasCreationVerb = tokens.any { it in CREATION_VERBS }
        val detectedFormat = detectFormat(normalized, tokens)
        val hasLengthSpec = requestedPages != null || requestedSlides != null

        var score = 0f
        if (hasCreationVerb) score += 0.45f
        if (detectedFormat != null) score += 0.40f
        if (hasLengthSpec) score += 0.25f

        val resolvedFormat = when {
            detectedFormat != null -> detectedFormat
            requestedSlides != null -> DocumentFormat.PPTX
            requestedPages != null -> DocumentFormat.DOCX
            else -> null
        }

        // Strong match: creation verb + artifact OR artifact + explicit length
        if (resolvedFormat != null && score >= 0.70f && (hasCreationVerb || hasLengthSpec)) {
            return IntentRouteResult(
                intent = IntentType.DOC_GEN,
                targetRole = ModelRole.DOCUMENT,
                format = resolvedFormat,
                requestedPages = requestedPages,
                requestedSlides = requestedSlides,
                lengthTier = lengthTier,
                confidence = score.coerceAtMost(0.98f),
                routingLayer = 2,
                reason = "Lexical match (verb=$hasCreationVerb, format=${resolvedFormat.extension}, len=$hasLengthSpec)"
            )
        }

        // Layer 3: Ambiguous academic/document intent -> CHAT with quick-action handoff pill
        val hasAmbiguousCue = AMBIGUOUS_WORK_PHRASES.any { normalized.contains(it) }
        if (hasAmbiguousCue || (detectedFormat != null && !hasCreationVerb)) {
            val suggestedFmt = resolvedFormat ?: DocumentFormat.DOCX
            val pillLabel = when (suggestedFmt) {
                DocumentFormat.PPTX -> "Crear PowerPoint con esto"
                DocumentFormat.XLSX -> "Crear Excel con esto"
                DocumentFormat.PDF -> "Crear PDF con esto"
                DocumentFormat.JSON -> "Generar JSON con esto"
                DocumentFormat.DOCX -> "Crear Word APA 7 con esto"
            }
            return IntentRouteResult(
                intent = IntentType.CHAT,
                targetRole = ModelRole.CHAT,
                format = null,
                requestedPages = requestedPages,
                requestedSlides = requestedSlides,
                lengthTier = lengthTier,
                confidence = 0.55f,
                routingLayer = 3,
                suggestedActionLabel = pillLabel,
                suggestedFormat = suggestedFmt,
                reason = "Ambiguous document query; offering handoff pill"
            )
        }

        return IntentRouteResult(
            intent = IntentType.CHAT,
            targetRole = ModelRole.CHAT,
            confidence = 0.90f,
            routingLayer = 2,
            reason = "Conversational chat query"
        )
    }

    private fun detectFormat(normalized: String, tokens: Set<String>): DocumentFormat? {
        // Check most specific formats first (PPTX, XLSX, JSON, PDF, then DOCX)
        if (tokens.any { it in PPTX_ARTIFACTS } || PPTX_PHRASES.any { normalized.contains(it) }) {
            return DocumentFormat.PPTX
        }
        if (tokens.any { it in XLSX_ARTIFACTS } || XLSX_PHRASES.any { normalized.contains(it) }) {
            return DocumentFormat.XLSX
        }
        if (tokens.any { it in JSON_ARTIFACTS } || JSON_PHRASES.any { normalized.contains(it) }) {
            return DocumentFormat.JSON
        }
        if (tokens.any { it in PDF_ARTIFACTS }) {
            return DocumentFormat.PDF
        }
        if (tokens.any { it in DOCX_ARTIFACTS } || DOCX_PHRASES.any { normalized.contains(it) }) {
            return DocumentFormat.DOCX
        }
        return null
    }

    private fun extractCount(regex: Regex, normalized: String): Int? {
        val match = regex.find(normalized) ?: return null
        return match.groupValues.getOrNull(1)?.toIntOrNull()?.takeIf { it in 1..200 }
    }

    private fun inferLengthTier(pages: Int?, slides: Int?): DocumentLengthTier {
        if (pages != null) {
            return when {
                pages >= 11 -> DocumentLengthTier.LONG
                pages >= 5 -> DocumentLengthTier.MEDIUM
                else -> DocumentLengthTier.SHORT
            }
        }
        if (slides != null) {
            return when {
                slides >= 15 -> DocumentLengthTier.LONG
                slides >= 9 -> DocumentLengthTier.MEDIUM
                else -> DocumentLengthTier.SHORT
            }
        }
        return DocumentLengthTier.SHORT
    }
}
