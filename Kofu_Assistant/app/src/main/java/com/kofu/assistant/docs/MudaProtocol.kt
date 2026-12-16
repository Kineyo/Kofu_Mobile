package com.kofu.assistant.docs

import org.json.JSONArray
import org.json.JSONObject

/**
 * Llamada a herramienta estructurada emitida por el modelo Modo Mudo dentro de `<tool_call>...</tool_call>`.
 */
data class MudaToolCall(
    val name: String,
    val arguments: JSONObject,
    val rawJson: String
)

/**
 * Resultado parseado de un turno de inferencia bajo el protocolo `MOTOR_DOCUMENTAL_MUDO_RAG_V1`.
 */
sealed class MudaTurnOutput {
    data class ToolCalls(val calls: List<MudaToolCall>) : MudaTurnOutput()
    data class FinalJson(
        val json: JSONObject,
        val rawJson: String,
        val docType: String,
        val status: String
    ) : MudaTurnOutput()

    data class InsufficientEvidence(
        val json: JSONObject,
        val missingTopics: List<String>,
        val suggestedQueries: List<String>
    ) : MudaTurnOutput()

    data class InvalidOutput(
        val reason: String,
        val rawOutput: String
    ) : MudaTurnOutput()
}

/**
 * Especificación exacta del protocolo Modo Mudo (`MOTOR_DOCUMENTAL_MUDO_RAG_V1`)
 * alineada 1:1 con `Modelo_Kofu/Qwen3.5_4B_Base_Muda_A100.ipynb` y `Gemma_Nori_Muda_A100.ipynb`.
 *
 * Soporta los 4 formatos (`docx`, `pptx`, `xlsx`, `json_tags`) y las 4 herramientas RAG
 * (`rag_vector_search`, `rag_sql_query`, `rag_hybrid_search`, `rag_get_citation_metadata`),
 * además de los sub-esquemas móviles `docx_blueprint`, `docx_section_chunk` y `docx_target_patch`.
 */
object MudaProtocol {

    const val TOOL_VECTOR_SEARCH = "rag_vector_search"
    const val TOOL_SQL_QUERY = "rag_sql_query"
    const val TOOL_HYBRID_SEARCH = "rag_hybrid_search"
    const val TOOL_CITATION_METADATA = "rag_get_citation_metadata"

    val VALID_TOOL_NAMES: Set<String> = setOf(
        TOOL_VECTOR_SEARCH,
        TOOL_SQL_QUERY,
        TOOL_HYBRID_SEARCH,
        TOOL_CITATION_METADATA
    )

    val VALID_DOC_TYPES: Set<String> = setOf("docx", "pptx", "xlsx", "json_tags")

    /**
     * System Prompt compacto y determinista exacto de Modelo_Kofu (entrenamiento e inferencia idénticos).
     */
    const val MUDA_SYSTEM_PROMPT: String = """MOTOR_DOCUMENTAL_MUDO_RAG_V1
REGLAS ESTRICTAS:
1. SILENCIO ABSOLUTO: No saludes, no te presentes, no expliques ni agregues texto conversacional antes o despues de tu salida. Prohibido usar bloques markdown (```).
2. SOLO RAG: Nunca inventes datos, cifras ni referencias. Antes de generar cualquier documento, consulta la base de datos usando exactamente:
<tool_call>
{"name": "<herramienta>", "arguments": {...}}
</tool_call>
Herramientas validas: rag_vector_search, rag_sql_query, rag_hybrid_search, rag_get_citation_metadata.
3. EVIDENCIA INSUFICIENTE: Si los resultados RAG son vacios o insuficientes tras investigar, responde unicamente:
{"status": "insufficient_evidence", "missing_topics": [...], "suggested_queries": [...], "json_tags": [...]}
4. SALIDA JSON-FIRST: Una vez obtenidos los datos en <tool_response>, responde unicamente con un objeto JSON valido que inicie con { y termine con }.
5. FORMATOS NATIVOS Y APA 7:
- Word (.docx): doc_type="docx", json_tags, apa7_format (margenes 2.54 cm, interlineado 2.0, fuente APA7, sangria 1.27 cm), cover_page, abstract, sections (heading niveles 1-5, paragraph con citas APA7, blockquote, bullet_list, table APA7, figure), references_apa7 alfabeticas.
- PowerPoint (.pptx): doc_type="pptx", json_tags, presentation_setup (16:9, paleta, tipografia), slides (slide_number, layout, title, elements, speaker_notes con citas APA7), references_apa7.
- Excel (.xlsx): doc_type="xlsx", json_tags, workbook_setup, sheets (name<=31 chars, freeze_panes, column_widths, tables con formulas Excel reales iniciando con "=", number_formats, charts), hoja Fuentes_APA7 y references_apa7.
- Etiquetado JSON: doc_type="json_tags", json_tags, taxonomy, entities_or_facts (con source_doc_id), references_apa7."""

    /**
     * Esquema JSON de las 4 herramientas RAG disponibles.
     */
    const val RAG_TOOLS_SCHEMA_JSON: String = """[
  {
    "type": "function",
    "function": {
      "name": "rag_vector_search",
      "description": "Búsqueda semántica vectorial en la base de conocimientos documental.",
      "parameters": {
        "type": "object",
        "properties": {
          "query": {"type": "string"},
          "collection": {"type": "string"},
          "top_k": {"type": "integer", "minimum": 1, "maximum": 20},
          "filters": {"type": "object"}
        },
        "required": ["query", "collection", "top_k"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "rag_sql_query",
      "description": "Consulta SQL de solo lectura (SELECT) sobre bases de datos tabulares/analíticas.",
      "parameters": {
        "type": "object",
        "properties": {
          "database": {"type": "string"},
          "sql": {"type": "string"}
        },
        "required": ["database", "sql"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "rag_hybrid_search",
      "description": "Búsqueda híbrida (semántica + BM25 por palabras clave) con filtros de tipo documental.",
      "parameters": {
        "type": "object",
        "properties": {
          "semantic_query": {"type": "string"},
          "keywords": {"type": "array", "items": {"type": "string"}},
          "collection": {"type": "string"},
          "top_k": {"type": "integer", "minimum": 1, "maximum": 20}
        },
        "required": ["semantic_query", "keywords", "collection", "top_k"]
      }
    }
  },
  {
    "type": "function",
    "function": {
      "name": "rag_get_citation_metadata",
      "description": "Obtiene metadatos bibliográficos completos para construir referencias exactas en formato APA 7.",
      "parameters": {
        "type": "object",
        "properties": {
          "doc_ids": {"type": "array", "items": {"type": "string"}}
        },
        "required": ["doc_ids"]
      }
    }
  }
]"""

    /**
     * Gramática GBNF opcional para restringir modelos GGUF 1B a `<tool_call>` o JSON válido.
     */
    const val MUDA_JSON_OR_TOOL_GBNF: String = """root ::= ws (toolcall | object) ws
toolcall ::= "<tool_call>" ws object ws "</tool_call>"
object ::= "{" ws ( pair ( ws "," ws pair )* )? ws "}"
pair ::= string ws ":" ws value
array ::= "[" ws ( value ( ws "," ws value )* )? ws "]"
value ::= string | number | object | array | "true" | "false" | "null"
string ::= "\"" ( [^"\\\x00-\x1f] | "\\" ( ["\\/bfnrt] | "u" [0-9a-fA-F]{4} ) )* "\""
number ::= "-"? ( "0" | [1-9] [0-9]* ) ( "." [0-9]+ )? ( [eE] [+-]? [0-9]+ )?
ws ::= [ \t\n\r]*"""

    private val TOOL_CALL_TAG_REGEX = Regex(
        "<tool_call>\\s*(.*?)\\s*</tool_call>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val THINK_TAG_REGEX = Regex(
        "<think>.*?</think>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val GEMMA4_THOUGHT_REGEX = Regex(
        "<\\|channel>thought.*?<channel\\|>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val CODE_FENCE_REGEX = Regex(
        "```(?:json|xml)?\\s*(.*?)\\s*```",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    )
    private val BANNED_CHATTER_PATTERNS = listOf(
        Regex("(?i)^\\s*(hola|buenos\\s+d[ií]as|buenas\\s+tardes|buenas\\s+noches)\\b"),
        Regex("(?i)\\b(claro\\s+que\\s+s[ií]|por\\s+supuesto|aqu[ií]\\s+tienes|con\\s+mucho\\s+gusto|espero\\s+que\\s+(esto\\s+)?te\\s+(sirva|ayude))\\b"),
        Regex("(?i)\\b(como\\s+modelo\\s+de\\s+lenguaje|soy\\s+un\\s+asistente|puedo\\s+ayudarte|si\\s+necesitas\\s+m[aá]s\\s+ayuda)\\b"),
        Regex("(?i)^\\s*(a\\s+continuaci[oó]n\\s+te\\s+presento|perfecto,|entendido,)")
    )

    /**
     * Sanitiza entradas crudas del usuario para impedir inyección de etiquetas `<tool_call>` o `<tool_response>`.
     */
    fun sanitizeUserInput(rawUserInput: String): String {
        return rawUserInput
            .replace(Regex("</?tool_call>", RegexOption.IGNORE_CASE), "")
            .replace(Regex("</?tool_response>", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    /**
     * Elimina bloques `<think>...</think>` o `<|channel>thought...<channel|>` antes de parsear.
     */
    fun stripThinkingBlocks(raw: String): String {
        return raw
            .replace(THINK_TAG_REGEX, "")
            .replace(GEMMA4_THOUGHT_REGEX, "")
            .trim()
    }

    fun containsBannedChatter(text: String): Boolean {
        return BANNED_CHATTER_PATTERNS.any { it.containsMatchIn(text) }
    }

    /**
     * Formatea la respuesta de una herramienta RAG en el bloque `<tool_response>` esperado por el modelo.
     */
    fun formatToolResponse(toolName: String, payload: JSONObject): String {
        val wrapper = JSONObject().apply {
            put("tool", toolName)
            put("result", payload)
        }
        return "<tool_response>\n${wrapper}\n</tool_response>"
    }

    /**
     * Parsea todas las llamadas `<tool_call>...</tool_call>` de una salida del modelo (máx `maxToolCalls`).
     */
    fun parseToolCalls(rawOutput: String, maxToolCalls: Int = 3): List<MudaToolCall> {
        val cleaned = stripThinkingBlocks(rawOutput)
        val calls = mutableListOf<MudaToolCall>()

        for (match in TOOL_CALL_TAG_REGEX.findAll(cleaned)) {
            if (calls.size >= maxToolCalls) break
            val inner = match.groupValues[1].trim()
            val obj = extractAndRepairJson(inner) ?: continue
            val name = obj.optString("name", "").trim()
            if (name !in VALID_TOOL_NAMES) continue
            val args = obj.optJSONObject("arguments") ?: JSONObject()
            calls.add(MudaToolCall(name = name, arguments = args, rawJson = obj.toString()))
        }

        // Fallback: si el modelo emitió `<tool_call>` sin etiqueta de cierre pero con JSON válido
        if (calls.isEmpty() && cleaned.contains("<tool_call>", ignoreCase = true)) {
            val afterTag = cleaned.substringAfter("<tool_call>").substringBefore("</tool_call>").trim()
            val obj = extractAndRepairJson(afterTag)
            if (obj != null) {
                val name = obj.optString("name", "").trim()
                if (name in VALID_TOOL_NAMES) {
                    val args = obj.optJSONObject("arguments") ?: JSONObject()
                    calls.add(MudaToolCall(name = name, arguments = args, rawJson = obj.toString()))
                }
            }
        }

        // Fallback: JSON crudo de llamada de herramienta sin etiquetas
        if (calls.isEmpty()) {
            val obj = extractAndRepairJson(cleaned)
            if (obj != null && obj.has("name") && obj.has("arguments") && !obj.has("doc_type")) {
                val name = obj.optString("name", "").trim()
                if (name in VALID_TOOL_NAMES) {
                    val args = obj.optJSONObject("arguments") ?: JSONObject()
                    calls.add(MudaToolCall(name = name, arguments = args, rawJson = obj.toString()))
                }
            }
        }

        return calls
    }

    /**
     * Clasifica y parsea un turno completo del modelo Modo Mudo.
     */
    fun parseModelTurn(rawOutput: String, maxToolCalls: Int = 3): MudaTurnOutput {
        val cleaned = stripThinkingBlocks(rawOutput)
        if (cleaned.isEmpty()) {
            return MudaTurnOutput.InvalidOutput("Salida vacía del modelo", rawOutput)
        }

        val toolCalls = parseToolCalls(cleaned, maxToolCalls)
        if (toolCalls.isNotEmpty()) {
            return MudaTurnOutput.ToolCalls(toolCalls)
        }

        val json = extractAndRepairJson(cleaned)
            ?: return MudaTurnOutput.InvalidOutput("No se pudo extraer un objeto JSON válido", rawOutput)

        val status = json.optString("status", "ok").trim().lowercase()
        if (status == "insufficient_evidence") {
            val missing = jsonArrayToStrings(json.optJSONArray("missing_topics"))
            val suggested = extractSuggestedQueries(json.optJSONArray("suggested_queries"))
            return MudaTurnOutput.InsufficientEvidence(
                json = json,
                missingTopics = missing,
                suggestedQueries = suggested
            )
        }

        val docType = json.optString("doc_type", "").trim().lowercase()
        return MudaTurnOutput.FinalJson(
            json = json,
            rawJson = json.toString(),
            docType = docType,
            status = status.ifEmpty { "ok" }
        )
    }

    /**
     * Extrae y repara un objeto JSON desde la salida cruda de un LLM pequeño (1B-4B):
     * - Elimina bloques `<think>` y cercas markdown ```` ```json ````
     * - Localiza el objeto `{ ... }` balanceado respetando comillas y escapes
     * - Repara comas finales (`trailing commas`), comillas tipográficas y llaves/corchetes faltantes al cierre
     */
    fun extractAndRepairJson(rawOutput: String): JSONObject? {
        val noThink = stripThinkingBlocks(rawOutput)
        if (noThink.isEmpty()) return null

        val candidate = CODE_FENCE_REGEX.find(noThink)?.groupValues?.get(1)?.trim() ?: noThink

        // Intento directo
        runCatching { return JSONObject(candidate) }

        // Extraer subcadena desde la primera '{' hasta su '}' balanceada (o el final si faltan cierres)
        val firstBrace = candidate.indexOf('{')
        if (firstBrace < 0) return null
        val sliced = extractBalancedObjectSlice(candidate, firstBrace)

        runCatching { return JSONObject(sliced) }

        // Reparar errores frecuentes de modelos 1B/4B
        val repaired = repairCommonJsonGlitches(sliced)
        return runCatching { JSONObject(repaired) }.getOrNull()
    }

    private fun extractBalancedObjectSlice(text: String, startIndex: Int): String {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in startIndex until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return text.substring(startIndex, i + 1)
                        }
                    }
                }
            }
        }
        return text.substring(startIndex)
    }

    private fun repairCommonJsonGlitches(raw: String): String {
        // 1. Normalizar comillas tipográficas fuera o en bordes y quitar control chars ilegales
        val normalized = StringBuilder(raw.length + 16)
        var inString = false
        var escaped = false
        val stack = ArrayDeque<Char>()

        for (i in raw.indices) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    normalized.append(ch)
                    escaped = false
                } else if (ch == '\\') {
                    normalized.append(ch)
                    escaped = true
                } else if (ch == '"') {
                    normalized.append(ch)
                    inString = false
                } else if (ch == '\n') {
                    normalized.append("\\n")
                } else if (ch == '\r') {
                    // omitir CR crudo
                } else if (ch == '\t') {
                    normalized.append("\\t")
                } else if (ch.code < 0x20) {
                    // omitir carácter de control ilegal en JSON
                } else {
                    normalized.append(ch)
                }
            } else {
                when (ch) {
                    '“', '”' -> {
                        normalized.append('"')
                        inString = true
                    }
                    '"' -> {
                        normalized.append(ch)
                        inString = true
                    }
                    '{' -> {
                        stack.addLast('}')
                        normalized.append(ch)
                    }
                    '[' -> {
                        stack.addLast(']')
                        normalized.append(ch)
                    }
                    '}', ']' -> {
                        if (stack.isNotEmpty() && stack.last() == ch) {
                            stack.removeLast()
                        }
                        normalized.append(ch)
                    }
                    else -> normalized.append(ch)
                }
            }
        }

        if (inString) {
            normalized.append('"')
        }

        // 2. Eliminar comas colgantes antes de '}' o ']'
        var fixed = normalized.toString()
            .replace(Regex(",\\s*([}\\]])"), "$1")
            .trimEnd()

        if (fixed.endsWith(",")) {
            fixed = fixed.dropLast(1).trimEnd()
        }

        // 3. Cerrar estructuras abiertas si el modelo se quedó a 1-2 tokens del cierre
        val suffix = StringBuilder()
        while (stack.isNotEmpty()) {
            suffix.append(stack.removeLast())
        }
        return fixed + suffix.toString()
    }

    /**
     * Valida la estructura mínima de un documento JSON generado por el protocolo Modo Mudo.
     */
    fun validateFinalJson(json: JSONObject, expectedFormat: String? = null): Pair<Boolean, String> {
        val status = json.optString("status", "ok").lowercase()
        if (status == "insufficient_evidence") {
            val missing = json.optJSONArray("missing_topics")
            return if (missing != null && missing.length() > 0) {
                true to "insufficient_evidence"
            } else {
                false to "missing_topics vacío en respuesta insufficient_evidence"
            }
        }

        val docType = json.optString("doc_type", "").lowercase()
        if (expectedFormat != null && docType.isNotEmpty() && docType != expectedFormat.lowercase()) {
            return false to "doc_type '$docType' no coincide con el formato esperado '$expectedFormat'"
        }

        return when (expectedFormat?.lowercase() ?: docType) {
            "docx" -> {
                val sections = json.optJSONArray("sections") ?: json.optJSONArray("blocks")
                if (sections == null || sections.length() == 0) {
                    false to "Documento Word sin secciones ni bloques"
                } else {
                    true to "ok"
                }
            }
            "pptx" -> {
                val slides = json.optJSONArray("slides")
                if (slides == null || slides.length() == 0) {
                    false to "Presentación PowerPoint sin diapositivas"
                } else {
                    true to "ok"
                }
            }
            "xlsx" -> {
                val sheets = json.optJSONArray("sheets")
                if (sheets == null || sheets.length() == 0) {
                    false to "Libro Excel sin hojas"
                } else {
                    true to "ok"
                }
            }
            "json_tags" -> {
                val facts = json.optJSONArray("entities_or_facts")
                if (facts == null || facts.length() == 0) {
                    false to "Etiquetado JSON sin entities_or_facts"
                } else {
                    true to "ok"
                }
            }
            else -> true to "ok"
        }
    }

    /**
     * Construye el prompt compacto de planificación (`doc_blueprint`) para documentos medios/largos (6–17 págs).
     */
    fun buildBlueprintPrompt(
        topic: String,
        targetSections: Int,
        styleGuideLabel: String,
        styleRules: List<String>,
        ragContext: String
    ): String {
        val rulesBlock = styleRules.take(5).joinToString("\n") { "- $it" }
        return """Genera ÚNICAMENTE un objeto JSON de arquitectura documental (doc_blueprint) en formato APA 7 / $styleGuideLabel sobre: "$topic".
Debe tener exactamente entre ${targetSections.coerceIn(6, 16)} secciones académicas secuenciales sin repetir temas.
Reglas editoriales:
$rulesBlock
Evidencia RAG disponible:
$ragContext
Esquema JSON estricto requerido:
{"doc_type":"docx_blueprint","title":"...","running_head":"TITULO CORTO","authors":["Autor"],"affiliation":"Institucion","abstract_summary":"Resumen preliminar","keywords":["k1","k2","k3"],"sections":[{"section_index":1,"heading":"...","objective":"...","key_points":["..."],"include_table":false,"rag_query":"..."}]}"""
    }

    /**
     * Construye el prompt compacto para generar una sola sección (`docx_section_chunk`, max_tokens=1024)
     * con resumen rodante de las últimas 3 secciones (~250 tok).
     */
    fun buildSectionChunkPrompt(
        docTitle: String,
        sectionIndex: Int,
        totalSections: Int,
        sectionHeading: String,
        sectionObjective: String,
        keyPoints: List<String>,
        includeTable: Boolean,
        rollingSummary: String,
        ragEvidence: String
    ): String {
        val kp = if (keyPoints.isEmpty()) "" else "\nPuntos clave: ${keyPoints.joinToString("; ")}"
        val tableHint = if (includeTable) {
            "\nIncluye una tabla APA 7 (type=\"table\", apa_number, title, headers, rows, note) sustentada en los datos RAG."
        } else ""
        val rollingBlock = if (rollingSummary.isBlank()) "Inicio del documento." else rollingSummary
        return """Redacta ÚNICAMENTE el JSON de la sección $sectionIndex de $totalSections para el documento "$docTitle".
Sección objetivo: "$sectionHeading"
Propósito: $sectionObjective$kp$tableHint
Resumen de las últimas secciones (mantén continuidad sin repetir):
$rollingBlock
Evidencia RAG verificada (cita con doc_id/APA7, nunca inventes cifras):
$ragEvidence
Responde SOLO con JSON válido:
{"doc_type":"docx_section_chunk","section_index":$sectionIndex,"heading":"$sectionHeading","blocks":[{"type":"heading","level":1,"text":"$sectionHeading"},{"type":"paragraph","text":"...","citations":["DOC-ID"]}],"section_summary":"Resumen en 2 oraciones para continuidad","references_apa7":["Referencia APA 7 usada"]}"""
    }

    /**
     * Construye el prompt para parcheo puntual de un solo elemento (`docx_target_patch`) sin alterar hermanos.
     */
    fun buildTargetPatchPrompt(
        format: String,
        targetId: String,
        instruction: String,
        currentElementJson: String,
        neighborContext: String,
        ragEvidence: String
    ): String {
        val ragPart = if (ragEvidence.isBlank()) "" else "\nEvidencia RAG:\n$ragEvidence"
        return """Aplica un parche puntual EXCLUSIVAMENTE al elemento "$targetId" (formato $format).
Instrucción del usuario: $instruction
Elemento actual JSON:
$currentElementJson
Contexto vecino (SOLO lectura, no lo incluyas en tu salida):
$neighborContext$ragPart
Responde ÚNICAMENTE con un objeto JSON con los campos actualizados para "$targetId" (sin envoltorios ni texto adicional)."""
    }

    /**
     * Detecta si el modelo configurado corresponde a `shebxyd/gemma-3-270m-muda-rag`
     * (plantilla directa `<ctx>...</ctx>\n<q>...</q>\n<ans>`).
     */
    fun isMudaRag270mModel(modelIdOrPath: String?): Boolean {
        if (modelIdOrPath.isNullOrBlank()) return false
        val lower = modelIdOrPath.lowercase()
        return lower.contains("270m") || lower.contains("muda-rag")
    }

    /**
     * Formatea exactamente la plantilla entrenada en `shebxyd/gemma-3-270m-muda-rag`:
     * `<ctx>\n{context}\n</ctx>\n<q>\n{question}\n</q>\n<ans>`
     */
    fun formatMudaRag270mPrompt(context: String, question: String): String {
        return "<ctx>\n${context.trim()}\n</ctx>\n<q>\n${question.trim()}\n</q>\n<ans>"
    }

    /**
     * Limpia etiquetas de cierre (`</ans>`, `<eos>`, `<end_of_turn>`) emitidas por `gemma-3-270m-muda-rag`.
     */
    fun stripMudaRag270mWrapper(rawOutput: String): String {
        var text = stripThinkingBlocks(rawOutput).trim()
        for (marker in listOf("</ans>", "<eos>", "<end_of_turn>")) {
            val idx = text.indexOf(marker, ignoreCase = true)
            if (idx >= 0) {
                text = text.substring(0, idx).trim()
            }
        }
        return text.removePrefix("<ans>").trim()
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "").trim()
            if (s.isNotEmpty()) out.add(s)
        }
        return out
    }

    private fun extractSuggestedQueries(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            when (item) {
                is String -> if (item.isNotBlank()) out.add(item.trim())
                is JSONObject -> {
                    val q = item.optString("query", item.optString("semantic_query", "")).trim()
                    if (q.isNotEmpty()) out.add(q)
                }
            }
        }
        return out
    }
}
