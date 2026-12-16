package com.kofu.assistant.data.rag

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Xml
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import kotlin.math.ln

/**
 * Resultado unificado de búsqueda RAG (base KBIN + shards + adjuntos de sesión).
 */
data class RagSearchHit(
    val docId: String,
    val sourceKind: String,
    val title: String,
    val domain: String,
    val citation: String,
    val text: String,
    val score: Double
)

/**
 * Metadatos de una fuente adjunta ingerida en la sesión actual.
 */
data class AttachedSource(
    val id: String,
    val filename: String,
    val extension: String,
    val sizeBytes: Long,
    val charCount: Int,
    val chunkCount: Int,
    val textPreview: String,
    val ingestedAtMs: Long = System.currentTimeMillis()
)

/**
 * Resultado tipado de la ingesta de archivos del usuario.
 */
sealed class IngestOutcome {
    data class Success(
        val source: AttachedSource,
        val extractedText: String
    ) : IngestOutcome()

    /**
     * Formato diferido intencionalmente (ej. `.pdf` en fase 1 según decisión 11.2 para mantener 0 dependencias).
     */
    data class UnsupportedDeferred(
        val filename: String,
        val extension: String,
        val code: String = "PDF_INGEST_DEFERRED",
        val message: String
    ) : IngestOutcome()

    data class Error(
        val filename: String,
        val code: String,
        val message: String
    ) : IngestOutcome()
}

class UnsafeArchiveException(message: String) : IOException(message)

/**
 * Guardián reutilizable anti-ZIP-bomb y anti-Zip-Slip para OOXML y paquetes de plantillas.
 *
 * Límites estrictos:
 * - <= 1,000 entradas por archivo ZIP
 * - <= 50 MB totales descomprimidos reales (verificados en streaming, nunca confiando solo en `entry.size`)
 * - Rechaza `".."`, rutas absolutas que inicien con `"/"`, barras invertidas `"\\"`, y NUL `'\u0000'`
 */
object NoriZipGuard {
    const val MAX_ZIP_ENTRIES: Int = 1_000
    const val MAX_ZIP_UNCOMPRESSED_BYTES: Long = 50L * 1024L * 1024L

    private val ZIP_MAGIC = byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 0x03, 0x04)

    fun hasZipMagic(bytes: ByteArray): Boolean {
        return bytes.size >= 4 &&
            bytes[0] == ZIP_MAGIC[0] &&
            bytes[1] == ZIP_MAGIC[1] &&
            bytes[2] == ZIP_MAGIC[2] &&
            bytes[3] == ZIP_MAGIC[3]
    }

    /**
     * Valida una ruta de entrada ZIP contra Zip Slip / path traversal.
     * Rechaza `".."`, prefijo `"/"`, cualquier `"\\"`, `'\u0000'`, o letra de unidad Windows (`C:`).
     */
    fun validateEntryPath(rawName: String): String {
        if (rawName.isEmpty()) {
            throw UnsafeArchiveException("Entrada ZIP vacía rechazada")
        }
        if (rawName.indexOf('\u0000') >= 0) {
            throw UnsafeArchiveException("Entrada ZIP con carácter NUL rechazada")
        }
        if (rawName.startsWith("/") || rawName.contains("\\")) {
            throw UnsafeArchiveException("Ruta ZIP insegura (raíz o barra invertida): '$rawName'")
        }
        if (rawName.contains("..")) {
            throw UnsafeArchiveException("Ruta ZIP con path traversal ('..') rechazada: '$rawName'")
        }
        if (rawName.length >= 2 && rawName[1] == ':') {
            throw UnsafeArchiveException("Ruta ZIP con prefijo de unidad rechazada: '$rawName'")
        }
        val normalized = rawName.trim()
        if (normalized.isEmpty() || normalized.startsWith("/")) {
            throw UnsafeArchiveException("Ruta ZIP normalizada inválida: '$rawName'")
        }
        return normalized
    }

    /**
     * Valida un nombre de archivo simple (sin subdirectorios), rechazando `".."`, `"/"`, `"\\"`, `'\u0000'`.
     */
    fun sanitizeSingleFilename(rawName: String): String {
        if (rawName.indexOf('\u0000') >= 0) {
            throw UnsafeArchiveException("Nombre de archivo con carácter NUL rechazado")
        }
        val trimmed = rawName.trim()
        val base = trimmed.substringAfterLast('/').substringAfterLast('\\')
        if (base.isEmpty() || base == "." || base == ".." || base.contains("..")) {
            throw UnsafeArchiveException("Nombre de archivo inseguro: '$rawName'")
        }
        val cleaned = base.replace(Regex("[^A-Za-z0-9._\\- ()áéíóúÁÉÍÓÚñÑ]"), "_").trim()
        return cleaned.ifEmpty { "adjunto.txt" }
    }

    /**
     * Valida la seguridad de todo el archivo ZIP en streaming y retorna los bytes de las entradas
     * que cumplan `entryFilter` (o todas si es null).
     */
    fun validateAndReadEntries(
        bytes: ByteArray,
        requiredEntry: String? = null,
        entryFilter: ((String) -> Boolean)? = null
    ): Map<String, ByteArray> {
        if (!hasZipMagic(bytes)) {
            throw UnsafeArchiveException("Firma mágica ZIP inválida (esperado PK\\x03\\x04)")
        }
        return validateAndReadEntries(ByteArrayInputStream(bytes), requiredEntry, entryFilter)
    }

    fun validateAndReadEntries(
        inputStream: InputStream,
        requiredEntry: String? = null,
        entryFilter: ((String) -> Boolean)? = null
    ): Map<String, ByteArray> {
        val extracted = LinkedHashMap<String, ByteArray>()
        var entryCount = 0
        var totalUncompressed = 0L
        var foundRequired = requiredEntry == null
        val buffer = ByteArray(8192)

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw UnsafeArchiveException(
                        "Archivo ZIP excede el máximo de $MAX_ZIP_ENTRIES entradas permitidas"
                    )
                }

                val safeName = validateEntryPath(entry.name)
                if (safeName == requiredEntry) {
                    foundRequired = true
                }

                val declaredSize = entry.size
                if (declaredSize > 0 && totalUncompressed + declaredSize > MAX_ZIP_UNCOMPRESSED_BYTES) {
                    throw UnsafeArchiveException(
                        "Archivo ZIP supera el límite de 50 MB descomprimidos (declarado)"
                    )
                }

                if (!entry.isDirectory) {
                    val keep = entryFilter == null || entryFilter(safeName)
                    val out = if (keep) ByteArrayOutputStream() else null
                    while (true) {
                        val read = zis.read(buffer)
                        if (read < 0) break
                        totalUncompressed += read
                        if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_BYTES) {
                            throw UnsafeArchiveException(
                                "Bomba ZIP detectada: payload descomprimido excede 50 MB"
                            )
                        }
                        out?.write(buffer, 0, read)
                    }
                    if (out != null) {
                        extracted[safeName] = out.toByteArray()
                    }
                }
                zis.closeEntry()
            }
        }

        if (!foundRequired) {
            throw UnsafeArchiveException("Archivo OOXML incompleto: falta la entrada requerida '$requiredEntry'")
        }
        return extracted
    }

    /**
     * Descomprime un archivo ZIP en streaming hacia `destDir` aplicando límites anti-ZIP-bomb
     * y validación canónica de ruta destino.
     */
    fun unpackZipToDirectory(
        inputStream: InputStream,
        destDir: File,
        entryFilter: ((String) -> Boolean)? = null
    ): List<File> {
        if (!destDir.exists()) destDir.mkdirs()
        val canonicalDest = destDir.canonicalFile
        val written = mutableListOf<File>()
        var entryCount = 0
        var totalUncompressed = 0L
        val buffer = ByteArray(8192)

        ZipInputStream(inputStream).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                entryCount++
                if (entryCount > MAX_ZIP_ENTRIES) {
                    throw UnsafeArchiveException(
                        "Paquete ZIP excede el límite de $MAX_ZIP_ENTRIES entradas"
                    )
                }
                val safeName = validateEntryPath(entry.name)
                if (entry.isDirectory) {
                    zis.closeEntry()
                    continue
                }
                if (entryFilter != null && !entryFilter(safeName)) {
                    // Consumir igualmente para medir el tamaño real descomprimido
                    while (true) {
                        val r = zis.read(buffer)
                        if (r < 0) break
                        totalUncompressed += r
                        if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_BYTES) {
                            throw UnsafeArchiveException("Paquete ZIP excede 50 MB descomprimidos")
                        }
                    }
                    zis.closeEntry()
                    continue
                }

                val target = File(canonicalDest, safeName).canonicalFile
                val canonicalPrefix = canonicalDest.path + File.separator
                if (!target.path.startsWith(canonicalPrefix)) {
                    throw UnsafeArchiveException("Intento de escape de directorio detectado: '$safeName'")
                }
                target.parentFile?.mkdirs()

                FileOutputStream(target).use { fos ->
                    while (true) {
                        val read = zis.read(buffer)
                        if (read < 0) break
                        totalUncompressed += read
                        if (totalUncompressed > MAX_ZIP_UNCOMPRESSED_BYTES) {
                            fos.close()
                            target.delete()
                            throw UnsafeArchiveException("Bomba ZIP detectada al extraer paquete (> 50 MB)")
                        }
                        fos.write(buffer, 0, read)
                    }
                }
                written.add(target)
                zis.closeEntry()
            }
        }
        return written
    }
}

/**
 * Ingesta streaming en Kotlin puro (0 dependencias externas) para `.txt`, `.md`, `.csv`,
 * `.docx`, `.pptx` y `.xlsx`, con validación anti-ZIP-bomb y manejo estructurado para `.pdf`
 * (diferido según decisión 11.2).
 */
object NoriFileIngest {
    const val MAX_INGEST_BYTES: Long = 50L * 1024L * 1024L

    val SUPPORTED_TEXT_EXTENSIONS: Set<String> = setOf("txt", "md", "csv", "tsv", "json", "xml", "log")
    val SUPPORTED_OFFICE_EXTENSIONS: Set<String> = setOf("docx", "pptx", "xlsx")
    val SUPPORTED_EXTENSIONS: Set<String> = SUPPORTED_TEXT_EXTENSIONS + SUPPORTED_OFFICE_EXTENSIONS
    val DEFERRED_EXTENSIONS: Set<String> = setOf("pdf")

    private const val CHUNK_WORDS = 420
    private const val OVERLAP_WORDS = 75

    /**
     * Ingresa y extrae texto de un archivo en memoria.
     */
    fun ingestBytes(filename: String, bytes: ByteArray): IngestOutcome {
        val safeName = try {
            NoriZipGuard.sanitizeSingleFilename(filename)
        } catch (e: UnsafeArchiveException) {
            return IngestOutcome.Error(filename, "UNSAFE_FILENAME", e.message ?: "Nombre de archivo inválido")
        }

        val ext = safeName.substringAfterLast('.', "").lowercase()
        if (ext in DEFERRED_EXTENSIONS) {
            return IngestOutcome.UnsupportedDeferred(
                filename = safeName,
                extension = ext,
                code = "PDF_INGEST_DEFERRED",
                message = "La lectura de archivos PDF adjuntos está diferida en esta versión (0 dependencias externas). " +
                    "Convierte o adjunta el documento en formato .docx, .txt, .md, .csv, .pptx o .xlsx. " +
                    "Nota: la exportación a .pdf sí está disponible de forma nativa."
            )
        }

        if (ext !in SUPPORTED_EXTENSIONS) {
            return IngestOutcome.Error(
                filename = safeName,
                code = "UNSUPPORTED_EXTENSION",
                message = "Formato '.$ext' no soportado. Formatos permitidos: .txt, .md, .csv, .docx, .pptx, .xlsx."
            )
        }

        if (bytes.size.toLong() > MAX_INGEST_BYTES) {
            return IngestOutcome.Error(
                filename = safeName,
                code = "FILE_TOO_LARGE",
                message = "El archivo supera el límite máximo permitido de 50 MB."
            )
        }

        return try {
            val extracted = when (ext) {
                "docx" -> extractDocxText(bytes)
                "pptx" -> extractPptxText(bytes)
                "xlsx" -> extractXlsxText(bytes)
                "csv", "tsv" -> extractDelimitedText(bytes, delimiter = if (ext == "tsv") '\t' else ',')
                else -> extractPlainText(bytes)
            }.trim()

            if (extracted.isEmpty()) {
                return IngestOutcome.Error(
                    filename = safeName,
                    code = "EMPTY_CONTENT",
                    message = "No se encontró texto legible dentro de '$safeName'."
                )
            }

            val chunks = chunkWords(extracted, CHUNK_WORDS, OVERLAP_WORDS)
            val source = AttachedSource(
                id = "att_${UUID.randomUUID().toString().take(8)}",
                filename = safeName,
                extension = ext,
                sizeBytes = bytes.size.toLong(),
                charCount = extracted.length,
                chunkCount = chunks.size,
                textPreview = extracted.take(240)
            )
            IngestOutcome.Success(source = source, extractedText = extracted)
        } catch (e: UnsafeArchiveException) {
            IngestOutcome.Error(
                filename = safeName,
                code = "UNSAFE_ARCHIVE",
                message = e.message ?: "Archivo ZIP rechazado por seguridad."
            )
        } catch (e: Exception) {
            IngestOutcome.Error(
                filename = safeName,
                code = "EXTRACTION_FAILED",
                message = "Error al extraer contenido de '$safeName': ${e.message}"
            )
        }
    }

    /**
     * Lee un Uri seleccionado por SAF en streaming acotado (<= 50 MB) e ingesta su contenido.
     */
    fun ingestUri(context: Context, uri: Uri, displayName: String? = null): IngestOutcome {
        val resolvedName = displayName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(context, uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "documento.txt"

        val ext = resolvedName.substringAfterLast('.', "").lowercase()
        if (ext in DEFERRED_EXTENSIONS) {
            return ingestBytes(resolvedName, ByteArray(0))
        }

        val bytes = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                readStreamBounded(input, MAX_INGEST_BYTES)
            } ?: return IngestOutcome.Error(
                filename = resolvedName,
                code = "URI_UNREADABLE",
                message = "No se pudo abrir el archivo seleccionado."
            )
        } catch (e: UnsafeArchiveException) {
            return IngestOutcome.Error(resolvedName, "FILE_TOO_LARGE", e.message ?: "Archivo demasiado grande")
        } catch (e: Exception) {
            return IngestOutcome.Error(resolvedName, "IO_ERROR", "Error leyendo archivo: ${e.message}")
        }

        return ingestBytes(resolvedName, bytes)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
    }

    private fun readStreamBounded(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw UnsafeArchiveException("El archivo excede el límite máximo de 50 MB")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    fun extractPlainText(bytes: ByteArray): String {
        if (bytes.any { it == 0.toByte() }) {
            throw UnsafeArchiveException("Archivo de texto contiene bytes NUL (binario no válido)")
        }
        val raw = String(bytes, Charsets.UTF_8)
        return raw.removePrefix("\uFEFF")
    }

    fun extractDelimitedText(bytes: ByteArray, delimiter: Char = ','): String {
        val raw = extractPlainText(bytes)
        val out = StringBuilder()
        var rowNum = 0
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val cells = parseDelimitedRow(trimmed, delimiter).map { it.trim() }
            if (cells.all { it.isEmpty() }) continue
            if (rowNum > 0) out.append('\n')
            out.append(cells.joinToString(" | "))
            rowNum++
        }
        return out.toString()
    }

    private fun parseDelimitedRow(line: String, delimiter: Char): List<String> {
        val cells = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            when {
                ch == '"' -> {
                    if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                        current.append('"')
                        i++
                    } else {
                        inQuotes = !inQuotes
                    }
                }
                ch == delimiter && !inQuotes -> {
                    cells.add(current.toString())
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
            i++
        }
        cells.add(current.toString())
        return cells
    }

    /**
     * Extrae texto de `.docx` usando ZipInputStream + XmlPullParser (con fallback SAX en JVM unit tests).
     */
    fun extractDocxText(bytes: ByteArray): String {
        val entries = NoriZipGuard.validateAndReadEntries(
            bytes = bytes,
            requiredEntry = "word/document.xml",
            entryFilter = { name ->
                name == "word/document.xml" ||
                    ((name.startsWith("word/header") || name.startsWith("word/footer")) && name.endsWith(".xml"))
            }
        )

        val parts = mutableListOf<String>()
        val hfNames = entries.keys.filter { it != "word/document.xml" }.sorted()
        for (name in hfNames) {
            val xml = entries[name]?.toString(Charsets.UTF_8) ?: continue
            val text = parseWordprocessingXml(xml)
            if (text.isNotBlank()) parts.add(text)
        }

        val docXml = entries["word/document.xml"]?.toString(Charsets.UTF_8)
            ?: throw UnsafeArchiveException("Falta word/document.xml")
        val bodyText = parseWordprocessingXml(docXml)
        if (bodyText.isNotBlank()) parts.add(bodyText)

        return parts.joinToString("\n\n")
    }

    /**
     * Extrae diapositivas y notas del orador de `.pptx` en orden numérico.
     */
    fun extractPptxText(bytes: ByteArray): String {
        val entries = NoriZipGuard.validateAndReadEntries(
            bytes = bytes,
            requiredEntry = "ppt/presentation.xml",
            entryFilter = { name ->
                (name.startsWith("ppt/slides/slide") && name.endsWith(".xml")) ||
                    (name.startsWith("ppt/notesSlides/notesSlide") && name.endsWith(".xml"))
            }
        )

        val slideEntries = entries.keys.mapNotNull { name ->
            val numStr = name.removePrefix("ppt/slides/slide").removeSuffix(".xml")
            if (name.startsWith("ppt/slides/slide") && numStr.all { it.isDigit() } && numStr.isNotEmpty()) {
                numStr.toInt() to name
            } else {
                null
            }
        }.sortedBy { it.first }

        val slidesOut = mutableListOf<String>()
        for ((num, name) in slideEntries) {
            val xml = entries[name]?.toString(Charsets.UTF_8) ?: continue
            val lines = parseDrawingXml(xml).toMutableList()

            val notesXml = entries["ppt/notesSlides/notesSlide$num.xml"]?.toString(Charsets.UTF_8)
            if (notesXml != null) {
                val notes = parseDrawingXml(notesXml).joinToString(" ").trim()
                if (notes.isNotEmpty()) {
                    lines.add("[Notas del orador]: $notes")
                }
            }
            if (lines.isNotEmpty()) {
                slidesOut.add("--- Diapositiva $num ---\n${lines.joinToString("\n")}")
            }
        }

        return slidesOut.joinToString("\n\n")
    }

    /**
     * Extrae hojas y celdas de `.xlsx` usando ZipInputStream + XmlPullParser (0 Apache POI).
     */
    fun extractXlsxText(bytes: ByteArray): String {
        val entries = NoriZipGuard.validateAndReadEntries(
            bytes = bytes,
            requiredEntry = "xl/workbook.xml",
            entryFilter = { name ->
                name == "xl/workbook.xml" ||
                    name == "xl/_rels/workbook.xml.rels" ||
                    name == "xl/sharedStrings.xml" ||
                    (name.startsWith("xl/worksheets/sheet") && name.endsWith(".xml"))
            }
        )

        val sharedStrings = entries["xl/sharedStrings.xml"]?.let {
            parseSharedStringsXml(it.toString(Charsets.UTF_8))
        } ?: emptyList()

        val relMap = entries["xl/_rels/workbook.xml.rels"]?.let {
            parseWorkbookRelsXml(it.toString(Charsets.UTF_8))
        } ?: emptyMap()

        val sheetDescriptors = entries["xl/workbook.xml"]?.let {
            parseWorkbookSheetsXml(it.toString(Charsets.UTF_8))
        } ?: emptyList()

        val lines = mutableListOf<String>()
        if (sheetDescriptors.isNotEmpty()) {
            for ((idx, pair) in sheetDescriptors.withIndex()) {
                val (sheetName, rId) = pair
                val relTarget = relMap[rId]?.removePrefix("/")
                val entryPath = when {
                    relTarget == null -> "xl/worksheets/sheet${idx + 1}.xml"
                    relTarget.startsWith("xl/") -> relTarget
                    else -> "xl/$relTarget"
                }
                val sheetXml = entries[entryPath]?.toString(Charsets.UTF_8) ?: continue
                lines.add("--- Hoja: $sheetName ---")
                lines.addAll(parseWorksheetXml(sheetXml, sharedStrings))
            }
        } else {
            val fallbackSheets = entries.keys
                .filter { it.startsWith("xl/worksheets/sheet") && it.endsWith(".xml") }
                .sorted()
            for ((idx, path) in fallbackSheets.withIndex()) {
                val sheetXml = entries[path]?.toString(Charsets.UTF_8) ?: continue
                lines.add("--- Hoja: Hoja${idx + 1} ---")
                lines.addAll(parseWorksheetXml(sheetXml, sharedStrings))
            }
        }

        return lines.joinToString("\n")
    }

    /**
     * Fusión de rankings mediante Reciprocal Rank Fusion (RRF):
     * `score(d) = sum_i( weight_i / (k + rank_i(d)) )`
     */
    fun fuseWithRrf(
        attachmentHits: List<RagSearchHit>,
        baseHits: List<RagSearchHit>,
        topK: Int = 8,
        k: Double = 60.0,
        attachmentWeight: Double = 1.35,
        baseWeight: Double = 1.0
    ): List<RagSearchHit> {
        if (topK <= 0) return emptyList()
        val scoreMap = LinkedHashMap<String, Double>()
        val hitMap = LinkedHashMap<String, RagSearchHit>()

        attachmentHits.forEachIndexed { idx, hit ->
            val rank = idx + 1
            scoreMap[hit.docId] = (scoreMap[hit.docId] ?: 0.0) + (attachmentWeight / (k + rank))
            if (!hitMap.containsKey(hit.docId)) hitMap[hit.docId] = hit
        }
        baseHits.forEachIndexed { idx, hit ->
            val rank = idx + 1
            scoreMap[hit.docId] = (scoreMap[hit.docId] ?: 0.0) + (baseWeight / (k + rank))
            if (!hitMap.containsKey(hit.docId)) hitMap[hit.docId] = hit
        }

        return scoreMap.entries
            .sortedByDescending { it.value }
            .take(topK)
            .mapNotNull { (docId, fusedScore) ->
                hitMap[docId]?.copy(score = fusedScore)
            }
    }

    internal fun chunkWords(text: String, chunkSize: Int = CHUNK_WORDS, overlap: Int = OVERLAP_WORDS): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        if (words.size <= chunkSize) return listOf(words.joinToString(" "))

        val step = (chunkSize - overlap).coerceAtLeast(1)
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < words.size) {
            val end = (start + chunkSize).coerceAtMost(words.size)
            chunks.add(words.subList(start, end).joinToString(" "))
            if (end == words.size) break
            start += step
        }
        return chunks
    }

    // ---- Streaming XML helpers (XmlPullParser en Android + SAX fallback seguro en JVM unit tests) ----

    private interface XmlStreamListener {
        fun onStartTag(localName: String, attrs: Map<String, String>) {}
        fun onText(text: String) {}
        fun onEndTag(localName: String) {}
    }

    private fun parseXmlStreaming(xml: String, listener: XmlStreamListener) {
        val pullParser = runCatching { Xml.newPullParser() }.getOrNull()
        if (pullParser != null) {
            pullParser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
            runCatching {
                pullParser.setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false)
            }
            pullParser.setInput(StringReader(xml))
            var eventType = pullParser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        val local = stripPrefix(pullParser.name ?: "")
                        val attrCount = pullParser.attributeCount
                        val attrs = if (attrCount > 0) {
                            val map = HashMap<String, String>(attrCount)
                            for (i in 0 until attrCount) {
                                map[stripPrefix(pullParser.getAttributeName(i) ?: "")] =
                                    pullParser.getAttributeValue(i) ?: ""
                            }
                            map
                        } else {
                            emptyMap()
                        }
                        listener.onStartTag(local, attrs)
                    }
                    XmlPullParser.TEXT -> {
                        val txt = pullParser.text
                        if (!txt.isNullOrEmpty()) listener.onText(txt)
                    }
                    XmlPullParser.END_TAG -> {
                        listener.onEndTag(stripPrefix(pullParser.name ?: ""))
                    }
                }
                eventType = pullParser.next()
            }
            return
        }

        // Fallback SAX estándar de JDK (100% streaming, XXE deshabilitado) para JUnit JVM sin Robolectric
        val factory = SAXParserFactory.newInstance().apply {
            isNamespaceAware = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val saxParser = factory.newSAXParser()
        saxParser.parse(
            InputSource(StringReader(xml)),
            object : DefaultHandler() {
                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val name = stripPrefix(qName ?: localName ?: "")
                    val attrs = if (attributes != null && attributes.length > 0) {
                        val map = HashMap<String, String>(attributes.length)
                        for (i in 0 until attributes.length) {
                            map[stripPrefix(attributes.getQName(i))] = attributes.getValue(i) ?: ""
                        }
                        map
                    } else {
                        emptyMap()
                    }
                    listener.onStartTag(name, attrs)
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (length > 0) listener.onText(String(ch, start, length))
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    listener.onEndTag(stripPrefix(qName ?: localName ?: ""))
                }
            }
        )
    }

    private fun stripPrefix(name: String): String {
        val idx = name.indexOf(':')
        return if (idx >= 0) name.substring(idx + 1) else name
    }

    private fun parseWordprocessingXml(xml: String): String {
        val blocks = mutableListOf<String>()
        val currentPara = StringBuilder()
        val currentCell = StringBuilder()
        val rowCells = mutableListOf<String>()
        var inText = false
        var inTable = false

        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                when (localName) {
                    "tbl" -> inTable = true
                    "tr" -> if (inTable) rowCells.clear()
                    "tc" -> if (inTable) currentCell.setLength(0)
                    "p" -> currentPara.setLength(0)
                    "t" -> inText = true
                    "tab" -> currentPara.append('\t')
                    "br" -> currentPara.append('\n')
                }
            }

            override fun onText(text: String) {
                if (inText) currentPara.append(text)
            }

            override fun onEndTag(localName: String) {
                when (localName) {
                    "t" -> inText = false
                    "p" -> {
                        val trimmed = currentPara.toString().trim()
                        if (trimmed.isNotEmpty()) {
                            if (inTable) {
                                if (currentCell.isNotEmpty()) currentCell.append(' ')
                                currentCell.append(trimmed)
                            } else {
                                blocks.add(trimmed)
                            }
                        }
                        currentPara.setLength(0)
                    }
                    "tc" -> if (inTable) {
                        val cellText = currentCell.toString().trim()
                        if (cellText.isNotEmpty()) rowCells.add(cellText)
                        currentCell.setLength(0)
                    }
                    "tr" -> if (inTable && rowCells.isNotEmpty()) {
                        blocks.add(rowCells.joinToString(" | "))
                        rowCells.clear()
                    }
                    "tbl" -> inTable = false
                }
            }
        })

        return blocks.joinToString("\n\n")
    }

    private fun parseDrawingXml(xml: String): List<String> {
        val lines = mutableListOf<String>()
        val currentPara = StringBuilder()
        val currentCell = StringBuilder()
        val rowCells = mutableListOf<String>()
        var inText = false
        var inTable = false

        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                when (localName) {
                    "tbl" -> inTable = true
                    "tr" -> if (inTable) rowCells.clear()
                    "tc" -> if (inTable) currentCell.setLength(0)
                    "p" -> currentPara.setLength(0)
                    "t" -> inText = true
                    "br" -> currentPara.append('\n')
                }
            }

            override fun onText(text: String) {
                if (inText) currentPara.append(text)
            }

            override fun onEndTag(localName: String) {
                when (localName) {
                    "t" -> inText = false
                    "p" -> {
                        val trimmed = currentPara.toString().trim()
                        if (trimmed.isNotEmpty()) {
                            if (inTable) {
                                if (currentCell.isNotEmpty()) currentCell.append(' ')
                                currentCell.append(trimmed)
                            } else {
                                lines.add(trimmed)
                            }
                        }
                        currentPara.setLength(0)
                    }
                    "tc" -> if (inTable) {
                        val cellText = currentCell.toString().trim()
                        if (cellText.isNotEmpty()) rowCells.add(cellText)
                        currentCell.setLength(0)
                    }
                    "tr" -> if (inTable && rowCells.isNotEmpty()) {
                        lines.add(rowCells.joinToString(" | "))
                        rowCells.clear()
                    }
                    "tbl" -> inTable = false
                }
            }
        })

        return lines
    }

    private fun parseSharedStringsXml(xml: String): List<String> {
        val strings = mutableListOf<String>()
        val currentSi = StringBuilder()
        var inSi = false
        var inT = false

        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                when (localName) {
                    "si" -> {
                        inSi = true
                        currentSi.setLength(0)
                    }
                    "t" -> if (inSi) inT = true
                }
            }

            override fun onText(text: String) {
                if (inSi && inT) currentSi.append(text)
            }

            override fun onEndTag(localName: String) {
                when (localName) {
                    "t" -> inT = false
                    "si" -> {
                        strings.add(currentSi.toString())
                        inSi = false
                        currentSi.setLength(0)
                    }
                }
            }
        })
        return strings
    }

    private fun parseWorkbookRelsXml(xml: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                if (localName == "Relationship") {
                    val id = attrs["Id"] ?: return
                    val target = attrs["Target"] ?: return
                    map[id] = target
                }
            }
        })
        return map
    }

    private fun parseWorkbookSheetsXml(xml: String): List<Pair<String, String>> {
        val list = mutableListOf<Pair<String, String>>()
        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                if (localName == "sheet") {
                    val name = attrs["name"] ?: return
                    val rId = attrs["id"] ?: ""
                    list.add(name to rId)
                }
            }
        })
        return list
    }

    private fun parseWorksheetXml(xml: String, sharedStrings: List<String>): List<String> {
        val rowsOut = mutableListOf<String>()
        val currentRow = mutableListOf<String>()
        var cellType = ""
        val valueBuf = StringBuilder()
        val formulaBuf = StringBuilder()
        var inV = false
        var inT = false
        var inF = false

        parseXmlStreaming(xml, object : XmlStreamListener {
            override fun onStartTag(localName: String, attrs: Map<String, String>) {
                when (localName) {
                    "row" -> currentRow.clear()
                    "c" -> {
                        cellType = attrs["t"] ?: ""
                        valueBuf.setLength(0)
                        formulaBuf.setLength(0)
                    }
                    "v" -> inV = true
                    "t" -> inT = true
                    "f" -> inF = true
                }
            }

            override fun onText(text: String) {
                when {
                    inV -> valueBuf.append(text)
                    inT -> valueBuf.append(text)
                    inF -> formulaBuf.append(text)
                }
            }

            override fun onEndTag(localName: String) {
                when (localName) {
                    "v" -> inV = false
                    "t" -> inT = false
                    "f" -> inF = false
                    "c" -> {
                        val rawVal = valueBuf.toString().trim()
                        val rawFormula = formulaBuf.toString().trim()
                        val resolved = when {
                            cellType == "s" -> {
                                val idx = rawVal.toIntOrNull()
                                if (idx != null && idx in sharedStrings.indices) sharedStrings[idx] else rawVal
                            }
                            cellType == "b" -> if (rawVal == "1") "TRUE" else "FALSE"
                            rawVal.isNotEmpty() -> rawVal
                            rawFormula.isNotEmpty() -> "=$rawFormula"
                            else -> ""
                        }
                        if (resolved.isNotBlank()) currentRow.add(resolved.trim())
                    }
                    "row" -> {
                        if (currentRow.isNotEmpty()) {
                            rowsOut.add(currentRow.joinToString(" | "))
                            currentRow.clear()
                        }
                    }
                }
            }
        })

        return rowsOut
    }
}

/**
 * Índice BM25 acotado a la sesión actual para archivos adjuntos del usuario.
 * Se fusiona con la base RAG principal mediante RRF (`fuseWithRrf`).
 */
class SessionAttachmentIndex {
    private data class AttachmentChunk(
        val docId: String,
        val sourceId: String,
        val title: String,
        val citation: String,
        val text: String,
        val docLen: Int
    )

    private val lock = Any()
    private val sources = LinkedHashMap<String, AttachedSource>()
    private val chunks = mutableListOf<AttachmentChunk>()
    private val invertedIndex = HashMap<String, MutableMap<Int, Int>>() // term -> (chunkIdx -> tf)
    private var avgDocLen: Double = 1.0

    fun addAttachment(filename: String, bytes: ByteArray): IngestOutcome {
        val outcome = NoriFileIngest.ingestBytes(filename, bytes)
        if (outcome is IngestOutcome.Success) {
            indexSource(outcome.source, outcome.extractedText)
        }
        return outcome
    }

    fun addAttachment(context: Context, uri: Uri, displayName: String? = null): IngestOutcome {
        val outcome = NoriFileIngest.ingestUri(context, uri, displayName)
        if (outcome is IngestOutcome.Success) {
            indexSource(outcome.source, outcome.extractedText)
        }
        return outcome
    }

    fun addRawTextSource(filename: String, text: String): AttachedSource {
        val trimmed = text.trim()
        val rawChunks = NoriFileIngest.chunkWords(trimmed)
        val source = AttachedSource(
            id = "att_${UUID.randomUUID().toString().take(8)}",
            filename = filename,
            extension = filename.substringAfterLast('.', "txt").lowercase(),
            sizeBytes = trimmed.toByteArray(Charsets.UTF_8).size.toLong(),
            charCount = trimmed.length,
            chunkCount = rawChunks.size,
            textPreview = trimmed.take(240)
        )
        indexSource(source, trimmed)
        return source
    }

    private fun indexSource(source: AttachedSource, extractedText: String) {
        val rawChunks = NoriFileIngest.chunkWords(extractedText)
        synchronized(lock) {
            sources[source.id] = source
            val total = rawChunks.size
            rawChunks.forEachIndexed { i, chunkText ->
                val title = if (total > 1) "${source.filename} (parte ${i + 1}/$total)" else source.filename
                val docId = "${source.id}_c$i"
                val tokens = KbinReader.tokenizeEsEn("$title $chunkText")
                val chunkIdx = chunks.size
                chunks.add(
                    AttachmentChunk(
                        docId = docId,
                        sourceId = source.id,
                        title = title,
                        citation = "Archivo adjunto: ${source.filename}",
                        text = chunkText,
                        docLen = tokens.size.coerceAtLeast(1)
                    )
                )
                for (tok in tokens) {
                    val postings = invertedIndex.getOrPut(tok) { HashMap() }
                    postings[chunkIdx] = (postings[chunkIdx] ?: 0) + 1
                }
            }
            recomputeAvgLenLocked()
        }
    }

    fun removeAttachment(sourceId: String): Boolean = synchronized(lock) {
        if (sources.remove(sourceId) == null) return false
        val remaining = chunks.filter { it.sourceId != sourceId }
        chunks.clear()
        invertedIndex.clear()
        remaining.forEachIndexed { idx, chunk ->
            chunks.add(chunk)
            val tokens = KbinReader.tokenizeEsEn("${chunk.title} ${chunk.text}")
            for (tok in tokens) {
                val postings = invertedIndex.getOrPut(tok) { HashMap() }
                postings[idx] = (postings[idx] ?: 0) + 1
            }
        }
        recomputeAvgLenLocked()
        true
    }

    fun clear() = synchronized(lock) {
        sources.clear()
        chunks.clear()
        invertedIndex.clear()
        avgDocLen = 1.0
    }

    fun isEmpty(): Boolean = synchronized(lock) { chunks.isEmpty() }

    fun listAttachments(): List<AttachedSource> = synchronized(lock) { sources.values.toList() }

    fun getChunkByDocId(docId: String): RagSearchHit? = synchronized(lock) {
        val c = chunks.firstOrNull { it.docId == docId || it.sourceId == docId } ?: return null
        RagSearchHit(
            docId = c.docId,
            sourceKind = "USER_ATTACHMENT",
            title = c.title,
            domain = "user_attachment",
            citation = c.citation,
            text = c.text,
            score = 1.0
        )
    }

    fun retrieveBm25(query: String, topK: Int = 5): List<RagSearchHit> = synchronized(lock) {
        if (chunks.isEmpty() || topK <= 0) return emptyList()
        val qTokens = KbinReader.tokenizeEsEn(query).distinct()
        if (qTokens.isEmpty()) {
            return chunks.take(topK).map {
                RagSearchHit(it.docId, "USER_ATTACHMENT", it.title, "user_attachment", it.citation, it.text, 0.1)
            }
        }

        val n = chunks.size.toDouble()
        val k1 = 1.5
        val b = 0.75
        val scores = HashMap<Int, Double>()

        for (term in qTokens) {
            val postings = invertedIndex[term] ?: continue
            val df = postings.size.toDouble()
            val idf = ln(1.0 + (n - df + 0.5) / (df + 0.5))
            for ((idx, tf) in postings) {
                val dl = chunks[idx].docLen.toDouble()
                val denom = tf + k1 * (1.0 - b + b * (dl / avgDocLen))
                val s = idf * ((tf * (k1 + 1.0)) / denom.coerceAtLeast(1e-6))
                scores[idx] = (scores[idx] ?: 0.0) + s
            }
        }

        val ranked = scores.entries
            .sortedByDescending { it.value }
            .take(topK)
            .map { (idx, score) ->
                val c = chunks[idx]
                RagSearchHit(
                    docId = c.docId,
                    sourceKind = "USER_ATTACHMENT",
                    title = c.title,
                    domain = "user_attachment",
                    citation = c.citation,
                    text = c.text,
                    score = score
                )
            }

        if (ranked.isEmpty() && chunks.isNotEmpty()) {
            val first = chunks.first()
            return listOf(
                RagSearchHit(
                    docId = first.docId,
                    sourceKind = "USER_ATTACHMENT",
                    title = first.title,
                    domain = "user_attachment",
                    citation = first.citation,
                    text = first.text,
                    score = 0.1
                )
            )
        }
        ranked
    }

    private fun recomputeAvgLenLocked() {
        avgDocLen = if (chunks.isEmpty()) 1.0 else {
            chunks.sumOf { it.docLen }.toDouble() / chunks.size
        }.coerceAtLeast(1.0)
    }
}
