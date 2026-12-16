package com.kofu.assistant.data.rag

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import com.kofu.assistant.data.KofuEditionProfile
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.text.Normalizer
import java.util.Locale
import kotlin.math.ln

enum class RagDomain(val id: String, val displayName: String) {
    CHITCHAT("CHITCHAT", "Conversación Directa"),
    CS_PROGRAMMING("CS_PROGRAMMING", "Ingeniería de Software & Sistemas"),
    MATH_SCIENCE("MATH_SCIENCE", "Matemáticas & Ciencias Exactas"),
    AI_EDGE("AI_EDGE", "IA Edge & Arquitectura Snapdragon"),
    GENERAL_FACTS_ES("GENERAL_FACTS_ES", "Conocimiento General Verificado"),
    KOFU_SYSTEM("KOFU_SYSTEM", "Sistema & Autonomía Nori")
}

data class RagDocument(
    val id: String,
    val domain: RagDomain,
    val title: String,
    val keywords: String,
    val content: String,
    val citation: String = "",
    val sourceKind: String = "SHARD"
)

data class RagRetrievalResult(
    val domain: RagDomain,
    val matchedChunks: List<RagDocument>,
    val formattedContext: String,
    val lookupTimeMs: Long,
    val estimatedTokens: Int,
    val topScore: Double = 0.0
)

/**
 * Metadatos bibliográficos para la herramienta `rag_get_citation_metadata` (APA 7).
 */
data class CitationMetadata(
    val docId: String,
    val title: String,
    val domain: String,
    val sourceKind: String,
    val citation: String,
    val apa7Reference: String,
    val snippet: String
)

/**
 * Resultado de una consulta SQL estrictamente de solo lectura (`rag_sql_query`).
 */
data class ReadOnlySqlResult(
    val columns: List<String>,
    val rows: List<List<String>>,
    val rowCount: Int,
    val truncated: Boolean,
    val error: String? = null
) {
    val isSuccess: Boolean get() = error == null

    fun toJson(): JSONObject = JSONObject().apply {
        put("status", if (isSuccess) "ok" else "error")
        if (error != null) put("error", error)
        put("columns", JSONArray(columns))
        val rowsArr = JSONArray()
        for (row in rows) {
            rowsArr.put(JSONArray(row))
        }
        put("rows", rowsArr)
        put("row_count", rowCount)
        put("truncated", truncated)
    }
}

/**
 * Validador estricto de lista blanca SELECT para `executeReadOnlySql`.
 * Rechaza PRAGMA, ATTACH, DETACH, INSERT, UPDATE, DELETE, DROP, ALTER, CREATE,
 * múltiples sentencias (`;`), comentarios SQL de línea o bloque y tablas fuera de lista blanca.
 */
object ReadOnlySqlValidator {
    private val FORBIDDEN_KEYWORDS = Regex(
        "\\b(PRAGMA|ATTACH|DETACH|INSERT|UPDATE|DELETE|DROP|ALTER|CREATE|REPLACE|VACUUM|REINDEX|" +
            "TRANSACTION|BEGIN|COMMIT|ROLLBACK|SAVEPOINT|RELEASE|TRIGGER|EXPLAIN|LOAD_EXTENSION|" +
            "EXEC|EXECUTE|TRUNCATE|GRANT|REVOKE|MERGE|INTO)\\b",
        RegexOption.IGNORE_CASE
    )
    private val LEADING_SELECT = Regex("^SELECT\\b", RegexOption.IGNORE_CASE)
    private val TABLE_REF_REGEX = Regex("\\b(?:FROM|JOIN)\\s+([A-Za-z_][A-Za-z0-9_]*)", RegexOption.IGNORE_CASE)
    val ALLOWED_TABLES: Set<String> = setOf("rag_documents", "rag_documents_fts", "rag_meta")

    fun validate(rawSql: String): Result<String> {
        val trimmed = rawSql.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Consulta SQL vacía"))
        }
        if (trimmed.indexOf('\u0000') >= 0) {
            return Result.failure(IllegalArgumentException("Consulta SQL contiene carácter NUL"))
        }
        // Prohibir comentarios SQL para evitar ofuscación de sentencias
        if (trimmed.contains("--") || trimmed.contains("/*") || trimmed.contains("*/")) {
            return Result.failure(IllegalArgumentException("Comentarios SQL no permitidos en consultas de solo lectura"))
        }

        // Permitir como máximo un ';' final; rechazar cualquier otro ';' (múltiples sentencias)
        val withoutTrailingSemi = trimmed.removeSuffix(";").trim()
        if (withoutTrailingSemi.contains(';')) {
            return Result.failure(IllegalArgumentException("Múltiples sentencias SQL rechazadas"))
        }

        // Verificar que no exista ningún literal de cadena que oculte ';' o palabras prohibidas fuera de comillas
        val withoutStringLiterals = stripSingleQuotedLiterals(withoutTrailingSemi)
        if (!LEADING_SELECT.containsMatchIn(withoutStringLiterals)) {
            return Result.failure(IllegalArgumentException("Solo se permiten consultas SELECT de solo lectura"))
        }
        val forbiddenMatch = FORBIDDEN_KEYWORDS.find(withoutStringLiterals)
        if (forbiddenMatch != null) {
            return Result.failure(
                IllegalArgumentException("Palabra clave SQL prohibida en modo solo lectura: ${forbiddenMatch.value.uppercase(Locale.US)}")
            )
        }

        for (match in TABLE_REF_REGEX.findAll(withoutStringLiterals)) {
            val tableName = match.groupValues[1].lowercase(Locale.US)
            if (tableName !in ALLOWED_TABLES) {
                return Result.failure(
                    IllegalArgumentException("Tabla no autorizada '$tableName'. Permitidas: ${ALLOWED_TABLES.joinToString(", ")}")
                )
            }
        }

        return Result.success(withoutTrailingSemi)
    }

    private fun stripSingleQuotedLiterals(sql: String): String {
        val sb = StringBuilder(sql.length)
        var inSingle = false
        var i = 0
        while (i < sql.length) {
            val ch = sql[i]
            if (ch == '\'') {
                if (inSingle && i + 1 < sql.length && sql[i + 1] == '\'') {
                    i += 2
                    continue
                }
                inSingle = !inSingle
                sb.append(' ')
            } else if (!inSingle) {
                sb.append(ch)
            }
            i++
        }
        return sb.toString()
    }
}

/**
 * Clasificador léxico de dominio O(1) para asignar dinámicamente el shard de base de datos
 * apropiado o evitar inyectar contexto RAG en saludos/charla casual (maximizando tokens/s).
 */
object DynamicDomainRouter {
    private val STOPWORDS = setOf(
        "de", "la", "que", "el", "en", "y", "a", "los", "del", "se", "las", "por", "un", "para",
        "con", "no", "una", "su", "al", "lo", "como", "mas", "pero", "sus", "le", "ya", "o",
        "este", "si", "porque", "esta", "entre", "cuando", "muy", "sin", "sobre", "tambien",
        "me", "hasta", "hay", "donde", "quien", "desde", "todo", "nos", "durante", "todos",
        "uno", "les", "ni", "contra", "otros", "ese", "eso", "ante", "ellos", "e", "esto",
        "mi", "antes", "algunos", "unos", "yo", "otro", "otras", "otra", "el", "cual", "es",
        "son", "fue", "ser", "tiene", "como", "cual", "cuales", "cuanto", "cuantos", "explica",
        "dime", "que", "significa", "puedes", "porfavor", "favor", "hola"
    )

    private val CHITCHAT_EXACT = setOf(
        "hola", "buenos dias", "buenas tardes", "buenas noches", "hey", "hi", "hello",
        "que tal", "como estas", "gracias", "muchas gracias", "ok", "vale", "perfecto",
        "adios", "hasta luego", "nos vemos", "genial", "excelente", "buen dia"
    )

    private val DOMAIN_TRIGGERS: Map<RagDomain, Set<String>> = mapOf(
        RagDomain.KOFU_SYSTEM to setOf(
            "kofu", "nori", "quien eres", "modo avion", "privacidad", "offline", "autonomo",
            "internet", "clima hoy", "noticias hoy", "tiempo real", "bolsa hoy", "nube"
        ),
        RagDomain.AI_EDGE to setOf(
            "llama", "llamacpp", "ggml", "gguf", "litert", "npu", "hexagon", "adreno",
            "kryo", "snapdragon", "armv8", "arm64", "cuantizacion", "q4", "q8", "kv",
            "cache", "prefill", "ttft", "tokens", "token", "rag", "fts4", "bm25", "alucinacion",
            "alucinaciones", "temperatura", "top_p", "top_k", "repeat_penalty", "gemma", "transformer",
            "atencion", "flashattention", "prompt", "prompts", "injection", "oom", "lmk", "ontrimmemory",
            "context", "shifting", "iswa", "kleidiai", "repack", "vulkan", "opencl",
            "sampler", "greedy", "htp", "swa", "full", "turno", "bienvenida", "2b", "4b", "q4_k_m"
        ),
        RagDomain.CS_PROGRAMMING to setOf(
            "c++", "cpp", "puntero", "punteros", "referencia", "referencias", "nullptr",
            "unique_ptr", "shared_ptr", "unique", "shared", "ptr", "raii", "mutex", "scoped",
            "atomic", "deadlock", "kotlin", "coroutine", "corrutina", "coroutines", "corrutinas",
            "dispatcher", "dispatchers", "flow", "stateflow", "callbackflow", "awaitclose",
            "android", "ndk", "jni", "fdsan", "sigabrt", "descriptor", "compose", "recomposicion",
            "recomposiciones", "lazycolumn", "derivedstateof", "python", "gil", "recursiva",
            "lru", "algoritmo", "algoritmos", "complejidad", "big", "quicksort", "mergesort",
            "binaria", "hash", "grafo", "arbol", "bfs", "dfs", "sqlite", "sql", "linux",
            "posix", "mmap", "meminfo", "statm", "tcp", "udp", "http", "tls", "git",
            "rebase", "merge", "revert", "solid", "seguridad", "traversal", "canonicalpath",
            "hilo", "hilos", "proceso", "procesos", "compilar", "cmake", "16kb", "coffman",
            "sched_setaffinity", "setaffinity"
        ),
        RagDomain.MATH_SCIENCE to setOf(
            "matematica", "matematicas", "ecuacion", "cuadratica", "derivada", "integral",
            "calculo", "algebra", "matriz", "vector", "determinante", "logaritmo", "pitagoras",
            "bayes", "probabilidad", "varianza", "desviacion", "normal", "sigma", "primo",
            "sucesion", "fibonacci", "euler", "pi", "aureo", "razon", "aurea", "phi",
            "geometria", "area", "volumen", "esfera", "circulo", "cilindro", "cono", "triangulo",
            "fisica", "newton", "fuerza", "inercia", "cinetica", "termodinamica", "entropia",
            "entalpia", "absoluto", "ohm", "voltaje", "resistencia", "maxwell", "electromagnetismo",
            "electricidad", "magnetismo", "luz", "planck", "avogadro", "gravedad", "quimica",
            "atomo", "atomico", "proton", "protones", "ph", "acido", "enlace", "covalente",
            "ionico", "biologia", "adn", "arn", "mitocondria", "atp", "fotosintesis", "astronomia",
            "sol", "tierra", "planeta", "planetas", "unidad", "astronomica", "celsius", "fahrenheit"
        ),
        RagDomain.GENERAL_FACTS_ES to setOf(
            "geografia", "continente", "continentes", "oceano", "oceanos", "everest",
            "amazonas", "nilo", "africa", "caudal", "capital", "capitales", "mexico", "espana",
            "colombia", "argentina", "peru", "chile", "brasil", "japon", "francia", "historia",
            "imprenta", "gutenberg", "revolucion", "guerra", "mundial", "apolo", "luna",
            "independencia", "tenochtitlan", "colon", "america", "salud", "temperatura", "corporal", "presion",
            "arterial", "frecuencia", "cardiaca", "spo2", "primeros", "auxilios", "reposo",
            "literatura", "quijote", "cervantes", "garcia", "marquez", "soledad", "rae",
            "tilde", "agudas", "economia", "pib", "inflacion", "derechos", "humanos", "onu",
            "nutricion", "proteina", "proteinas", "carbohidrato", "carbohidratos", "lipido",
            "lipidos", "kilocalorias", "gramo", "milla", "kilometro", "kilometros", "kilogramo",
            "libra", "libras", "pulgada", "centimetros", "litro", "litros", "agua", "web"
        )
    )

    fun normalize(text: String): String {
        val decomposed = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        return decomposed
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9_+.#\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    fun tokenize(text: String): List<String> {
        val norm = normalize(text)
        if (norm.isBlank()) return emptyList()
        val out = ArrayList<String>(16)
        for (raw in norm.split(' ')) {
            if (raw.length < 2 || raw in STOPWORDS) continue
            out.add(raw)
            if ('_' in raw || '.' in raw) {
                for (part in raw.split('_', '.')) {
                    if (part.length >= 2 && part !in STOPWORDS && part != raw) {
                        out.add(part)
                    }
                }
            }
        }
        return out
    }

    fun classify(rawQuery: String): RagDomain {
        val norm = normalize(rawQuery)
        if (norm.isBlank()) return RagDomain.CHITCHAT
        val chitchatWithoutBrand = norm.removeSuffix(" kofu").removeSuffix(" nori").trim()
        if (chitchatWithoutBrand in CHITCHAT_EXACT ||
            (chitchatWithoutBrand.length <= 18 && CHITCHAT_EXACT.any {
                chitchatWithoutBrand == it || chitchatWithoutBrand.startsWith("$it ")
            })
        ) {
            val nonBrandTokens = tokenize(chitchatWithoutBrand).filter { it != "kofu" && it != "nori" }
            if (nonBrandTokens.size <= 2 && DOMAIN_TRIGGERS.values.flatten().none { it in nonBrandTokens }) {
                return RagDomain.CHITCHAT
            }
        }

        val tokens = tokenize(rawQuery)
        if (tokens.isEmpty()) return RagDomain.CHITCHAT

        var bestDomain = RagDomain.GENERAL_FACTS_ES
        var bestScore = 0

        for ((domain, triggers) in DOMAIN_TRIGGERS) {
            var score = 0
            for (t in tokens) {
                if (t in triggers) score += 2
            }
            for (trig in triggers) {
                if (' ' in trig && norm.contains(trig)) score += 3
            }
            if (score > bestScore) {
                bestScore = score
                bestDomain = domain
            }
        }

        return if (bestScore > 0) bestDomain else RagDomain.GENERAL_FACTS_ES
    }
}

/**
 * Motor RAG 100% offline respaldado por:
 * 1. `nori_pure_knowledge_rag.kbin` (2,828 documentos de conocimiento puro de `shebxyd/pure-knowledge-distilled` en contenedor KBIN v1)
 * 2. `kofu_knowledge_shards.json` (53 shards de conocimiento técnico y factual)
 * 3. Caché SQLite FTS4 + tabla relacional `rag_documents` indexada por CRC32 (evita reescritura en cada arranque)
 * 4. Consultas SQL estrictamente de solo lectura (`executeReadOnlySql`) y metadatos APA 7 (`getCitationMetadata`)
 * 5. Fusión RRF con adjuntos de sesión (`SessionAttachmentIndex`).
 */
class KofuRagDatabase private constructor(
    context: Context?
) {
    private val dbHelper: RagSqliteHelper? = context?.let { RagSqliteHelper(it.applicationContext) }
    private val documents = mutableListOf<RagDocument>()
    private val docById = HashMap<String, RagDocument>()
    private val invertedIndex = mutableMapOf<String, MutableMap<Int, Int>>() // term -> (docIdx -> tf)
    private val docLengths = mutableListOf<Int>()
    private var avgDocLength: Double = 1.0
    private var kbinIndex: KbinRagIndex? = null
    private var lastCorpusCrc32: String = ""
    private val lock = Any()

    companion object {
        private const val TAG = "KofuRAG"
        private const val SHARDS_ASSET_PATH = "rag/kofu_knowledge_shards.json"
        private const val KBIN_ASSET_PATH = "rag/nori_pure_knowledge_rag.kbin"
        private const val MAX_CONTEXT_CHARS = 480

        @Volatile
        private var instance: KofuRagDatabase? = null

        fun getInstance(context: Context): KofuRagDatabase {
            return instance ?: synchronized(this) {
                instance ?: KofuRagDatabase(context.applicationContext).also {
                    it.initializeFromAssetsAndDisk(context.applicationContext)
                    instance = it
                }
            }
        }

        fun createInMemoryForTest(jsonStream: InputStream): KofuRagDatabase {
            return createInMemoryForTest(jsonStream = jsonStream, kbinStream = null)
        }

        fun createInMemoryForTest(
            jsonStream: InputStream?,
            kbinStream: InputStream?
        ): KofuRagDatabase {
            return KofuRagDatabase(null).apply {
                val combined = mutableListOf<RagDocument>()
                if (jsonStream != null) {
                    val jsonText = jsonStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    combined.addAll(parseShardsJson(jsonText))
                }
                if (kbinStream != null) {
                    val parsedKbin = KbinReader.decodeRagIndex(kbinStream)
                    kbinIndex = parsedKbin
                    combined.addAll(kbinDocsToRagDocuments(parsedKbin))
                }
                rebuildInMemoryIndexLocked(combined)
            }
        }
    }

    fun getDocumentCount(): Int = synchronized(lock) { documents.size }

    fun getKbinDocumentCount(): Int = synchronized(lock) { kbinIndex?.docs?.size ?: 0 }

    fun getCorpusCrc32(): String = synchronized(lock) { lastCorpusCrc32 }

    fun getDomainCounts(): Map<RagDomain, Int> = synchronized(lock) {
        documents.groupingBy { it.domain }.eachCount()
    }

    private fun initializeFromAssetsAndDisk(appContext: Context) {
        val loaded = mutableListOf<RagDocument>()
        val crcComponents = StringBuilder()

        // 1. Cargar shards base (53 docs)
        try {
            appContext.assets.open(SHARDS_ASSET_PATH).use { stream ->
                val rawBytes = stream.readBytes()
                val shardsCrc = KbinReader.computeCrc32(rawBytes)
                crcComponents.append("shards:").append(shardsCrc.toString(16))
                val jsonText = String(rawBytes, Charsets.UTF_8)
                loaded.addAll(parseShardsJson(jsonText))
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error leyendo shards RAG base desde assets", e)
        }

        // 2. Cargar índice binario KBIN v1 (conocimiento puro shebxyd/pure-knowledge-distilled)
        var parsedKbin: KbinRagIndex? = null
        try {
            appContext.assets.open(KBIN_ASSET_PATH).use { stream ->
                val rawKbin = stream.readBytes()
                parsedKbin = KbinReader.decodeRagIndex(rawKbin)
                crcComponents.append("|kbin:").append(parsedKbin!!.crc32.toString(16))
                loaded.addAll(kbinDocsToRagDocuments(parsedKbin!!))
            }
        } catch (e: Exception) {
            Log.w(TAG, "nori_pure_knowledge_rag.kbin no disponible o inválido: ${e.message}")
        }

        // 3. Enriquecimiento externo opcional (/files/rag/*.json)
        val externalRagDir = appContext.getExternalFilesDir("rag")
        if (externalRagDir != null && externalRagDir.exists() && externalRagDir.isDirectory) {
            externalRagDir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }
                ?.sortedBy { it.name }
                ?.forEach { extraFile ->
                    runCatching {
                        val rawBytes = extraFile.readBytes()
                        val extCrc = KbinReader.computeCrc32(rawBytes)
                        crcComponents.append("|ext:").append(extraFile.name).append(':').append(extCrc.toString(16))
                        loaded.addAll(parseShardsJson(String(rawBytes, Charsets.UTF_8)))
                        Log.i(TAG, "Shard RAG externo cargado: ${extraFile.name}")
                    }.onFailure { err ->
                        Log.w(TAG, "No se pudo cargar shard externo ${extraFile.name}: ${err.message}")
                    }
                }
        }

        val combinedFingerprint = KbinReader.computeCrc32(crcComponents.toString().toByteArray(Charsets.UTF_8))
            .toString(16)
            .padStart(8, '0')

        synchronized(lock) {
            kbinIndex = parsedKbin
            lastCorpusCrc32 = combinedFingerprint

            // Caché SQLite por CRC32: solo reescribir la tabla FTS4 si el fingerprint cambió
            val helper = dbHelper
            if (helper != null) {
                val cachedCrc = helper.getMeta("corpus_crc32")
                val cachedCount = helper.getMeta("doc_count")?.toIntOrNull() ?: -1
                if (cachedCrc != combinedFingerprint || cachedCount != loaded.size) {
                    helper.replaceDocuments(loaded, combinedFingerprint)
                    Log.i(TAG, "SQLite FTS4 actualizado (crc=$combinedFingerprint, docs=${loaded.size})")
                } else {
                    Log.i(TAG, "SQLite FTS4 en caché vigente (crc=$combinedFingerprint, docs=${loaded.size}); 0 escrituras")
                }
            }
            rebuildInMemoryIndexLocked(loaded)
        }
        Log.i(TAG, "Base RAG lista: ${loaded.size} docs (KBIN=${parsedKbin?.docs?.size ?: 0})")
    }

    /**
     * Permite inyectar o actualizar dinámicamente documentos en tiempo de ejecución sin reiniciar.
     */
    fun upsertDynamicDocuments(newDocs: List<RagDocument>) {
        if (newDocs.isEmpty()) return
        synchronized(lock) {
            val mapById = documents.associateBy { it.id }.toMutableMap()
            newDocs.forEach { mapById[it.id] = it }
            val merged = mapById.values.toList()
            val dynamicCrc = KbinReader.computeCrc32(
                merged.joinToString("|") { "${it.id}:${it.title.length}:${it.content.length}" }
                    .toByteArray(Charsets.UTF_8)
            ).toString(16).padStart(8, '0')
            lastCorpusCrc32 = dynamicCrc
            dbHelper?.replaceDocuments(merged, dynamicCrc)
            rebuildInMemoryIndexLocked(merged)
        }
    }

    fun retrieveDynamicContext(
        rawQuery: String,
        maxChunks: Int = KofuEditionProfile.current.maxRagChunks,
        maxContextChars: Int = KofuEditionProfile.current.maxRagContextChars
    ): RagRetrievalResult {
        val startNs = System.nanoTime()
        val domain = DynamicDomainRouter.classify(rawQuery)

        if (domain == RagDomain.CHITCHAT) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            return RagRetrievalResult(
                domain = RagDomain.CHITCHAT,
                matchedChunks = emptyList(),
                formattedContext = "",
                lookupTimeMs = elapsedMs,
                estimatedTokens = 0,
                topScore = 0.0
            )
        }

        val queryTokens = DynamicDomainRouter.tokenize(rawQuery)
        if (queryTokens.isEmpty()) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            return RagRetrievalResult(
                domain = domain,
                matchedChunks = emptyList(),
                formattedContext = "",
                lookupTimeMs = elapsedMs,
                estimatedTokens = 0,
                topScore = 0.0
            )
        }

        val ranked = synchronized(lock) {
            val domainResults = scoreCandidatesLocked(queryTokens, domainFilter = domain, limit = maxChunks)
            if (domainResults.isNotEmpty() && domainResults.first().second >= 1.2) {
                domainResults
            } else {
                scoreCandidatesLocked(queryTokens, domainFilter = null, limit = maxChunks)
            }
        }

        val selected = ranked.filter { it.second >= 1.0 }.map { it.first }
        val topScore = ranked.firstOrNull()?.second ?: 0.0

        val formatted = buildCompactContext(selected, maxContextChars)
        val estTokens = if (formatted.isBlank()) 0 else (formatted.length / 4).coerceAtLeast(1)
        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

        return RagRetrievalResult(
            domain = domain,
            matchedChunks = selected,
            formattedContext = formatted,
            lookupTimeMs = elapsedMs,
            estimatedTokens = estTokens,
            topScore = topScore
        )
    }

    /**
     * Búsqueda BM25 sobre toda la base (KBIN + shards) para herramientas del protocolo Modo Mudo.
     */
    fun searchBm25(
        query: String,
        topK: Int = 6,
        domainFilter: String? = null
    ): List<RagSearchHit> {
        if (topK <= 0) return emptyList()
        val kbinHits = searchKbinIndex(query, topK * 2, domainFilter)
        val memHits = synchronized(lock) {
            val tokens = DynamicDomainRouter.tokenize(query)
            if (tokens.isEmpty()) emptyList()
            else {
                val filterEnum = domainFilter?.let { runCatching { RagDomain.valueOf(it.uppercase(Locale.US)) }.getOrNull() }
                scoreCandidatesLocked(tokens, domainFilter = filterEnum, limit = topK * 2).map { (doc, score) ->
                    RagSearchHit(
                        docId = doc.id,
                        sourceKind = doc.sourceKind,
                        title = doc.title,
                        domain = doc.domain.id,
                        citation = doc.citation.ifBlank { "${doc.title} (${doc.domain.displayName})" },
                        text = doc.content,
                        score = score
                    )
                }
            }
        }

        if (kbinHits.isEmpty()) return memHits.take(topK)
        if (memHits.isEmpty()) return kbinHits.take(topK)
        return NoriFileIngest.fuseWithRrf(
            attachmentHits = kbinHits,
            baseHits = memHits,
            topK = topK,
            attachmentWeight = 1.0,
            baseWeight = 1.0
        )
    }

    /**
     * Búsqueda semántica/vectorial (en dispositivo offline combina BM25 + bigramas + fusión RRF con adjuntos).
     */
    fun searchVector(
        query: String,
        topK: Int = 6,
        attachmentIndex: SessionAttachmentIndex? = null,
        collection: String? = null
    ): List<RagSearchHit> {
        val domainHint = mapCollectionToDomain(collection)
        val baseHits = searchBm25(query, topK = topK * 2, domainFilter = domainHint)
        val attHits = attachmentIndex?.retrieveBm25(query, topK = topK) ?: emptyList()
        if (attHits.isEmpty()) return baseHits.take(topK)
        return NoriFileIngest.fuseWithRrf(
            attachmentHits = attHits,
            baseHits = baseHits,
            topK = topK
        )
    }

    /**
     * Búsqueda híbrida (consulta semántica + palabras clave + adjuntos de sesión con fusión RRF).
     */
    fun searchHybrid(
        query: String,
        keywords: List<String> = emptyList(),
        topK: Int = 6,
        attachmentIndex: SessionAttachmentIndex? = null,
        domainFilter: String? = null
    ): List<RagSearchHit> {
        val combinedQuery = if (keywords.isEmpty()) query else "$query ${keywords.joinToString(" ")}"
        val semanticHits = searchBm25(query, topK = topK * 2, domainFilter = domainFilter)
        val keywordHits = if (keywords.isNotEmpty()) {
            searchBm25(keywords.joinToString(" "), topK = topK * 2, domainFilter = domainFilter)
        } else {
            emptyList()
        }
        val baseMerged = if (keywordHits.isEmpty()) {
            semanticHits
        } else {
            NoriFileIngest.fuseWithRrf(semanticHits, keywordHits, topK = topK * 2, attachmentWeight = 1.0, baseWeight = 1.0)
        }

        val attHits = attachmentIndex?.retrieveBm25(combinedQuery, topK = topK) ?: emptyList()
        if (attHits.isEmpty()) return baseMerged.take(topK)
        return NoriFileIngest.fuseWithRrf(
            attachmentHits = attHits,
            baseHits = baseMerged,
            topK = topK
        )
    }

    /**
     * Ejecuta una consulta SQL estrictamente de solo lectura (`SELECT` únicamente) sobre las tablas RAG.
     * Rechaza PRAGMA, ATTACH, INSERT, UPDATE, DELETE, DROP, ALTER, comentarios y múltiples sentencias.
     */
    fun executeReadOnlySql(query: String, maxRows: Int = 50): ReadOnlySqlResult {
        val validated = ReadOnlySqlValidator.validate(query)
        val cleanSql = validated.getOrElse { err ->
            return ReadOnlySqlResult(
                columns = emptyList(),
                rows = emptyList(),
                rowCount = 0,
                truncated = false,
                error = err.message ?: "Consulta SQL rechazada por política de solo lectura"
            )
        }

        val safeMaxRows = maxRows.coerceIn(1, 200)
        val helper = dbHelper
        if (helper != null) {
            return try {
                val db = helper.readableDatabase
                db.rawQuery(cleanSql, null).use { cursor ->
                    val cols = cursor.columnNames.toList()
                    val rows = ArrayList<List<String>>()
                    var truncated = false
                    while (cursor.moveToNext()) {
                        if (rows.size >= safeMaxRows) {
                            truncated = true
                            break
                        }
                        val row = ArrayList<String>(cols.size)
                        for (c in cols.indices) {
                            row.add(cursor.getString(c) ?: "")
                        }
                        rows.add(row)
                    }
                    ReadOnlySqlResult(
                        columns = cols,
                        rows = rows,
                        rowCount = rows.size,
                        truncated = truncated,
                        error = null
                    )
                }
            } catch (e: Exception) {
                ReadOnlySqlResult(
                    columns = emptyList(),
                    rows = emptyList(),
                    rowCount = 0,
                    truncated = false,
                    error = "Error ejecutando SELECT: ${e.message}"
                )
            }
        }

        // Evaluador en memoria para entorno de pruebas JVM sin SQLite Android
        return evaluateReadOnlySqlInMemory(cleanSql, safeMaxRows)
    }

    /**
     * Obtiene metadatos bibliográficos APA 7 verificables para un `docId`.
     */
    fun getCitationMetadata(
        docId: String,
        attachmentIndex: SessionAttachmentIndex? = null
    ): CitationMetadata? {
        val trimmed = docId.trim()
        if (trimmed.isEmpty()) return null

        attachmentIndex?.getChunkByDocId(trimmed)?.let { att ->
            return CitationMetadata(
                docId = att.docId,
                title = att.title,
                domain = att.domain,
                sourceKind = att.sourceKind,
                citation = att.citation,
                apa7Reference = "Documento adjunto del usuario. (s.f.). ${att.title}. Archivo local de sesión.",
                snippet = att.text.take(240)
            )
        }

        val doc = synchronized(lock) {
            docById[trimmed]
                ?: trimmed.toIntOrNull()?.let { num -> docById["KBIN-$num"] }
                ?: documents.firstOrNull { it.id.equals(trimmed, ignoreCase = true) }
        } ?: return null

        val ref = formatApa7Reference(doc)
        return CitationMetadata(
            docId = doc.id,
            title = doc.title,
            domain = doc.domain.id,
            sourceKind = doc.sourceKind,
            citation = doc.citation.ifBlank { doc.title },
            apa7Reference = ref,
            snippet = doc.content.take(240)
        )
    }

    fun getCitationMetadata(
        docIds: List<String>,
        attachmentIndex: SessionAttachmentIndex? = null
    ): List<CitationMetadata> {
        return docIds.distinct().mapNotNull { getCitationMetadata(it, attachmentIndex) }
    }

    private fun formatApa7Reference(doc: RagDocument): String {
        val cit = doc.citation.trim()
        if (cit.isNotEmpty() && (cit.contains("(") && cit.contains(")"))) {
            return cit
        }
        return when (doc.sourceKind) {
            "WIKIPEDIA_ES" -> {
                val label = cit.ifBlank { doc.title }
                "Wikipedia en español. (s.f.). $label. Enciclopedia libre (Base offline KBIN)."
            }
            "ALPACA_ES" -> {
                "Corpus Alpaca ES. (s.f.). ${doc.title}. Colección instruccional verificada offline."
            }
            else -> {
                "Base de Conocimiento Nori. (s.f.). ${doc.title}. Dominio ${doc.domain.displayName}."
            }
        }
    }

    private fun searchKbinIndex(query: String, topK: Int, domainFilter: String?): List<RagSearchHit> {
        val idx = synchronized(lock) { kbinIndex } ?: return emptyList()
        if (idx.docs.isEmpty() || topK <= 0) return emptyList()
        val qTokens = KbinReader.tokenizeEsEn(query).distinct()
        if (qTokens.isEmpty()) return emptyList()

        val n = idx.docs.size.toDouble()
        val avgdl = if (idx.avgdl > 0f) idx.avgdl.toDouble() else 1.0
        val k1 = 1.5
        val b = 0.75
        val scores = HashMap<Int, Double>()

        for (term in qTokens) {
            val entry = idx.terms[term] ?: continue
            val df = entry.df.toDouble()
            val idf = ln(1.0 + (n - df + 0.5) / (df + 0.5))
            for (posting in entry.postings) {
                val doc = idx.docs.getOrNull(posting.docId) ?: continue
                if (!domainFilter.isNullOrBlank() && !doc.domain.equals(domainFilter, ignoreCase = true)) {
                    continue
                }
                val dl = doc.docLen.toDouble().coerceAtLeast(1.0)
                val tf = posting.tf.toDouble()
                val denom = tf + k1 * (1.0 - b + b * (dl / avgdl))
                scores[posting.docId] = (scores[posting.docId] ?: 0.0) + idf * ((tf * (k1 + 1.0)) / denom.coerceAtLeast(1e-6))
            }
        }

        return scores.entries
            .sortedByDescending { it.value }
            .take(topK)
            .mapNotNull { (docIdx, score) ->
                val doc = idx.docs.getOrNull(docIdx) ?: return@mapNotNull null
                RagSearchHit(
                    docId = "KBIN-${doc.id}",
                    sourceKind = doc.sourceKind.label,
                    title = doc.title,
                    domain = doc.domain,
                    citation = doc.citation.ifBlank { doc.title },
                    text = doc.text,
                    score = score
                )
            }
    }

    private fun evaluateReadOnlySqlInMemory(cleanSql: String, maxRows: Int): ReadOnlySqlResult {
        val upper = cleanSql.uppercase(Locale.US)
        return synchronized(lock) {
            when {
                upper.contains("COUNT(*)") -> {
                    val domainMatch = Regex("DOMAIN\\s*=\\s*'([^']+)'", RegexOption.IGNORE_CASE).find(cleanSql)
                    val count = if (domainMatch != null) {
                        val dom = domainMatch.groupValues[1]
                        documents.count { it.domain.id.equals(dom, ignoreCase = true) }
                    } else {
                        documents.size
                    }
                    ReadOnlySqlResult(
                        columns = listOf("count"),
                        rows = listOf(listOf(count.toString())),
                        rowCount = 1,
                        truncated = false
                    )
                }
                else -> {
                    val domainMatch = Regex("DOMAIN\\s*=\\s*'([^']+)'", RegexOption.IGNORE_CASE).find(cleanSql)
                    val likeMatch = Regex("LIKE\\s*'%([^'%]+)%'", RegexOption.IGNORE_CASE).find(cleanSql)
                    val limitMatch = Regex("LIMIT\\s+(\\d+)", RegexOption.IGNORE_CASE).find(cleanSql)
                    val limit = (limitMatch?.groupValues?.get(1)?.toIntOrNull() ?: maxRows).coerceIn(1, maxRows)

                    val filtered = documents.asSequence()
                        .filter { doc ->
                            domainMatch == null || doc.domain.id.equals(domainMatch.groupValues[1], ignoreCase = true)
                        }
                        .filter { doc ->
                            val needle = likeMatch?.groupValues?.get(1)?.lowercase(Locale.US) ?: return@filter true
                            doc.title.lowercase(Locale.US).contains(needle) ||
                                doc.content.lowercase(Locale.US).contains(needle) ||
                                doc.keywords.lowercase(Locale.US).contains(needle)
                        }
                        .toList()

                    val rows = filtered.take(limit).map { doc ->
                        listOf(doc.id, doc.domain.id, doc.title, doc.citation.ifBlank { doc.title }, doc.content.take(200))
                    }
                    ReadOnlySqlResult(
                        columns = listOf("doc_id", "domain", "title", "citation", "content"),
                        rows = rows,
                        rowCount = rows.size,
                        truncated = filtered.size > limit
                    )
                }
            }
        }
    }

    private fun mapCollectionToDomain(collection: String?): String? {
        if (collection.isNullOrBlank()) return null
        val low = collection.lowercase(Locale.US)
        return when {
            low.contains("cs") || low.contains("ingenieria") || low.contains("software") -> RagDomain.CS_PROGRAMMING.id
            low.contains("math") || low.contains("ciencia") -> RagDomain.MATH_SCIENCE.id
            low.contains("ai") || low.contains("edge") -> RagDomain.AI_EDGE.id
            else -> null
        }
    }

    private fun kbinDocsToRagDocuments(index: KbinRagIndex): List<RagDocument> {
        return index.docs.map { kd ->
            RagDocument(
                id = "KBIN-${kd.id}",
                domain = mapKbinDomain(kd.domain),
                title = kd.title,
                keywords = kd.domain,
                content = kd.text,
                citation = kd.citation,
                sourceKind = kd.sourceKind.label
            )
        }
    }

    private fun mapKbinDomain(rawDomain: String): RagDomain {
        val low = rawDomain.lowercase(Locale.US)
        return when {
            low.contains("prog") || low.contains("tech") || low.contains("software") || low.contains("comp") ->
                RagDomain.CS_PROGRAMMING
            low.contains("math") || low.contains("cienc") || low.contains("fisic") || low.contains("biol") ->
                RagDomain.MATH_SCIENCE
            low.contains("ia") || low.contains("ai") || low.contains("ml") ->
                RagDomain.AI_EDGE
            else -> RagDomain.GENERAL_FACTS_ES
        }
    }

    private fun buildCompactContext(docs: List<RagDocument>, maxChars: Int = MAX_CONTEXT_CHARS): String {
        if (docs.isEmpty()) return ""
        val sb = StringBuilder()
        for (doc in docs) {
            val entry = "- ${doc.title}: ${doc.content}"
            if (sb.length + entry.length + 1 <= maxChars) {
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(entry)
            } else if (sb.isEmpty()) {
                sb.append(entry.take((maxChars - 3).coerceAtLeast(16))).append("...")
                break
            } else {
                break
            }
        }
        return sb.toString()
    }

    private fun scoreCandidatesLocked(
        queryTokens: List<String>,
        domainFilter: RagDomain?,
        limit: Int
    ): List<Pair<RagDocument, Double>> {
        if (documents.isEmpty()) return emptyList()
        val totalDocs = documents.size.toDouble()
        val k1 = 1.5
        val b = 0.75

        val candidateScores = HashMap<Int, Double>()
        val uniqueTokens = queryTokens.distinct()

        for (term in uniqueTokens) {
            val postings = invertedIndex[term] ?: continue
            val df = postings.size.toDouble()
            val idf = ln(1.0 + (totalDocs - df + 0.5) / (df + 0.5))

            for ((docIdx, tf) in postings) {
                val doc = documents[docIdx]
                if (domainFilter != null && doc.domain != domainFilter) continue

                val dl = docLengths[docIdx].toDouble().coerceAtLeast(1.0)
                val tfNorm = (tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * (dl / avgDocLength)))
                candidateScores[docIdx] = (candidateScores[docIdx] ?: 0.0) + (idf * tfNorm)
            }
        }

        val bigrams = queryTokens.zipWithNext { a, bTok -> "$a $bTok" }
        val scored = candidateScores.entries.map { (idx, baseScore) ->
            val doc = documents[idx]
            val normTitle = DynamicDomainRouter.normalize(doc.title)
            val normKw = DynamicDomainRouter.normalize(doc.keywords)
            var boost = 0.0
            for (tok in uniqueTokens) {
                if (normTitle.contains(tok)) boost += 0.6
                if (normKw.contains(tok)) boost += 0.35
            }
            for (bg in bigrams) {
                if (normTitle.contains(bg) || normKw.contains(bg)) boost += 0.8
            }
            doc to (baseScore + boost)
        }

        return scored.sortedByDescending { it.second }.take(limit)
    }

    private fun rebuildInMemoryIndexLocked(docs: List<RagDocument>) {
        documents.clear()
        documents.addAll(docs)
        docById.clear()
        invertedIndex.clear()
        docLengths.clear()

        var totalLen = 0L
        docs.forEachIndexed { idx, doc ->
            docById[doc.id] = doc
            val combined = "${doc.title} ${doc.keywords} ${doc.content}"
            val tokens = DynamicDomainRouter.tokenize(combined)
            docLengths.add(tokens.size)
            totalLen += tokens.size

            for (tok in tokens) {
                val postings = invertedIndex.getOrPut(tok) { HashMap() }
                postings[idx] = (postings[idx] ?: 0) + 1
            }
        }

        avgDocLength = if (docs.isNotEmpty()) (totalLen.toDouble() / docs.size).coerceAtLeast(1.0) else 1.0
    }

    private fun parseShardsJson(jsonText: String): List<RagDocument> {
        val result = mutableListOf<RagDocument>()
        val root = JSONObject(jsonText)
        val shardsObj = root.optJSONObject("shards") ?: return result

        val keys = shardsObj.keys()
        while (keys.hasNext()) {
            val domainKey = keys.next()
            val domain = runCatching { RagDomain.valueOf(domainKey) }.getOrNull() ?: RagDomain.GENERAL_FACTS_ES
            val arr: JSONArray = shardsObj.optJSONArray(domainKey) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val id = item.optString("id", "${domain.id}_$i")
                val title = item.optString("title", "").trim()
                val keywords = item.optString("keywords", "").trim()
                val content = item.optString("content", "").trim()
                val citation = item.optString("citation", "").trim()
                if (title.isNotEmpty() && content.isNotEmpty()) {
                    result.add(
                        RagDocument(
                            id = id,
                            domain = domain,
                            title = title,
                            keywords = keywords,
                            content = content,
                            citation = citation.ifBlank { title },
                            sourceKind = "SHARD"
                        )
                    )
                }
            }
        }
        return result
    }

    private class RagSqliteHelper(context: Context) :
        SQLiteOpenHelper(context, "kofu_rag_offline.db", null, 2) {

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                """
                CREATE VIRTUAL TABLE IF NOT EXISTS rag_documents_fts USING fts4(
                    doc_id,
                    domain,
                    title,
                    keywords,
                    content,
                    tokenize=unicode61
                );
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS rag_documents (
                    doc_id TEXT PRIMARY KEY,
                    source_kind TEXT,
                    domain TEXT,
                    title TEXT,
                    citation TEXT,
                    keywords TEXT,
                    content TEXT,
                    doc_len INTEGER
                );
                """.trimIndent()
            )
            db.execSQL(
                """
                CREATE TABLE IF NOT EXISTS rag_meta (
                    key TEXT PRIMARY KEY,
                    value TEXT
                );
                """.trimIndent()
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            db.execSQL("DROP TABLE IF EXISTS rag_documents_fts")
            db.execSQL("DROP TABLE IF EXISTS rag_documents")
            db.execSQL("DROP TABLE IF EXISTS rag_meta")
            onCreate(db)
        }

        fun getMeta(key: String): String? {
            return runCatching {
                readableDatabase.rawQuery("SELECT value FROM rag_meta WHERE key = ?", arrayOf(key)).use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
        }

        fun replaceDocuments(docs: List<RagDocument>, corpusCrc32: String) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM rag_documents_fts")
                db.execSQL("DELETE FROM rag_documents")
                for (doc in docs) {
                    val ftsValues = ContentValues().apply {
                        put("doc_id", doc.id)
                        put("domain", doc.domain.id)
                        put("title", doc.title)
                        put("keywords", doc.keywords)
                        put("content", doc.content)
                    }
                    db.insert("rag_documents_fts", null, ftsValues)

                    val relValues = ContentValues().apply {
                        put("doc_id", doc.id)
                        put("source_kind", doc.sourceKind)
                        put("domain", doc.domain.id)
                        put("title", doc.title)
                        put("citation", doc.citation)
                        put("keywords", doc.keywords)
                        put("content", doc.content)
                        put("doc_len", doc.content.length)
                    }
                    db.insertWithOnConflict("rag_documents", null, relValues, SQLiteDatabase.CONFLICT_REPLACE)
                }

                val countMeta = ContentValues().apply {
                    put("key", "doc_count")
                    put("value", docs.size.toString())
                }
                db.insertWithOnConflict("rag_meta", null, countMeta, SQLiteDatabase.CONFLICT_REPLACE)

                val crcMeta = ContentValues().apply {
                    put("key", "corpus_crc32")
                    put("value", corpusCrc32)
                }
                db.insertWithOnConflict("rag_meta", null, crcMeta, SQLiteDatabase.CONFLICT_REPLACE)

                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }
}
