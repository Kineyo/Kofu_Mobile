package com.kofu.assistant.docs

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.UUID

/**
 * Formatos Office nativos soportados por el estudio documental Nori.
 */
enum class NoriDocFormat(val wireName: String, val extension: String, val mimeType: String, val displayLabel: String) {
    DOCX(
        wireName = "docx",
        extension = "docx",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        displayLabel = "Word APA 7 (.docx)"
    ),
    PPTX(
        wireName = "pptx",
        extension = "pptx",
        mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        displayLabel = "PowerPoint 16:9 (.pptx)"
    ),
    XLSX(
        wireName = "xlsx",
        extension = "xlsx",
        mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        displayLabel = "Excel (.xlsx)"
    );

    companion object {
        fun fromWireName(raw: String?): NoriDocFormat? {
            val low = raw?.trim()?.lowercase(Locale.US) ?: return null
            return when (low) {
                "docx", "word" -> DOCX
                "pptx", "powerpoint" -> PPTX
                "xlsx", "excel" -> XLSX
                else -> null
            }
        }
    }
}

class SnapshotTargetNotFoundException(val targetId: String) :
    IllegalArgumentException("Target element '$targetId' not found in snapshot")

class SnapshotPatchException(message: String) : IllegalArgumentException(message)

/**
 * Utilidades compartidas de fórmulas Excel y referencias A1 (port exacto de `excel_engine.rs`).
 */
object ExcelFormulaUtils {
    const val MAX_ROWS = 1_048_576
    const val MAX_COLS = 16_384

    fun isExcelFormula(s: String): Boolean {
        val trimmed = s.trim()
        if (!trimmed.startsWith("=")) return false
        val rest = trimmed.substring(1).trimStart()
        if (rest.isEmpty() || rest.startsWith("=")) return false
        val first = rest[0]
        return first.isLetterOrDigit() || first in charArrayOf('(', '+', '-', '"', '@', '$', '\'', '_')
    }

    fun normalizeFormula(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("=")) trimmed else "=$trimmed"
    }

    fun stripLeadingEquals(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("=")) trimmed.substring(1).trimStart() else trimmed
    }

    /**
     * Parsea una referencia A1 (`$?[A-Za-z]{1,3}$?[1-9][0-9]*`) a `(row0, col0)` base 0.
     */
    fun parseA1Ref(cellRef: String): Pair<Int, Int> {
        var s = cellRef.trim()
        if (s.startsWith("$")) s = s.substring(1)
        var colLen = 0
        while (colLen < s.length && ((s[colLen] in 'A'..'Z') || (s[colLen] in 'a'..'z'))) {
            colLen++
        }
        if (colLen !in 1..3) {
            throw SnapshotPatchException("Invalid A1 cell reference: '$cellRef'")
        }
        val colPart = s.substring(0, colLen).uppercase(Locale.US)
        var rest = s.substring(colLen)
        if (rest.startsWith("$")) rest = rest.substring(1)
        if (rest.isEmpty() || !rest.all { it.isDigit() } || rest[0] == '0') {
            throw SnapshotPatchException("Invalid A1 row in reference: '$cellRef'")
        }

        var colNum = 0
        for (ch in colPart) {
            colNum = colNum * 26 + (ch.code - 'A'.code + 1)
        }
        val col0 = colNum - 1
        val row0 = rest.toIntOrNull()?.minus(1)
            ?: throw SnapshotPatchException("Invalid A1 row overflow: '$cellRef'")
        if (col0 !in 0 until MAX_COLS || row0 !in 0 until MAX_ROWS) {
            throw SnapshotPatchException("Cell reference '$cellRef' out of Excel bounds")
        }
        return row0 to col0
    }

    fun formatA1Ref(row0: Int, col0: Int): String {
        var n = col0 + 1
        val colStr = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            colStr.insert(0, ('A'.code + rem).toChar())
            n = (n - 1) / 26
        }
        return "${colStr}${row0 + 1}"
    }

    fun uniqueSheetName(raw: String, idx: Int, usedLower: MutableSet<String>): String {
        val cleaned = raw.map { c ->
            when (c) {
                ':', '\\', '/', '?', '*', '[', ']' -> '_'
                else -> c
            }
        }.joinToString("").trim().trim('\'').trim()

        val base = when {
            cleaned.isEmpty() -> "Hoja${idx + 1}"
            cleaned.equals("history", ignoreCase = true) -> "History_1"
            else -> cleaned
        }

        val truncated = base.take(31)
        if (usedLower.add(truncated.lowercase(Locale.US))) {
            return truncated
        }
        var suffixNum = 2
        while (true) {
            val suffix = "_$suffixNum"
            val candidate = base.take((31 - suffix.length).coerceAtLeast(1)) + suffix
            if (usedLower.add(candidate.lowercase(Locale.US))) {
                return candidate
            }
            suffixNum++
        }
    }
}

enum class DocxBlockKind(val wireName: String) {
    DOCUMENT_TITLE("document_title"),
    DOCUMENT_SUBTITLE("document_subtitle"),
    HEADING("heading"),
    PARAGRAPH("paragraph"),
    BULLETS("bullets"),
    NUMBERED_LIST("numbered_list"),
    CODE("code"),
    QUOTE("quote"),
    TABLE("table"),
    IMAGE("image");

    companion object {
        fun fromWireName(raw: String?): DocxBlockKind {
            return when (raw?.trim()?.lowercase(Locale.US)) {
                "document_title", "documenttitle", "title" -> DOCUMENT_TITLE
                "document_subtitle", "documentsubtitle", "subtitle" -> DOCUMENT_SUBTITLE
                "heading", "h1", "h2", "h3", "h4", "h5" -> HEADING
                "bullets", "bullet_list", "bulletlist", "list" -> BULLETS
                "numbered_list", "numberedlist", "ordered_list" -> NUMBERED_LIST
                "code", "code_block" -> CODE
                "quote", "blockquote", "block_quote" -> QUOTE
                "table" -> TABLE
                "image", "figure" -> IMAGE
                else -> PARAGRAPH
            }
        }
    }
}

data class DocxCoverPage(
    val runningHead: String = "",
    val title: String = "",
    val authors: List<String> = emptyList(),
    val affiliation: String = "",
    val courseOrUnit: String = "",
    val date: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("running_head", runningHead)
        put("title", title)
        put("authors", JSONArray(authors))
        put("affiliation", affiliation)
        put("course_or_unit", courseOrUnit)
        put("date", date)
    }

    companion object {
        fun fromJson(obj: JSONObject?): DocxCoverPage? {
            if (obj == null) return null
            val authorsArr = obj.optJSONArray("authors")
            val authors = mutableListOf<String>()
            if (authorsArr != null) {
                for (i in 0 until authorsArr.length()) {
                    val a = authorsArr.optString(i, "").trim()
                    if (a.isNotEmpty()) authors.add(a)
                }
            }
            return DocxCoverPage(
                runningHead = obj.optString("running_head", ""),
                title = obj.optString("title", ""),
                authors = authors,
                affiliation = obj.optString("affiliation", ""),
                courseOrUnit = obj.optString("course_or_unit", ""),
                date = obj.optString("date", "")
            )
        }
    }
}

data class DocxAbstract(
    val text: String = "",
    val keywords: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("text", text)
        put("keywords", JSONArray(keywords))
    }

    companion object {
        fun fromJson(obj: JSONObject?): DocxAbstract? {
            if (obj == null) return null
            val text = obj.optString("text", "").trim()
            val kwArr = obj.optJSONArray("keywords")
            val kws = mutableListOf<String>()
            if (kwArr != null) {
                for (i in 0 until kwArr.length()) {
                    val k = kwArr.optString(i, "").trim()
                    if (k.isNotEmpty()) kws.add(k)
                }
            }
            if (text.isEmpty() && kws.isEmpty()) return null
            return DocxAbstract(text = text, keywords = kws)
        }
    }
}

/**
 * Bloque direccionable (`block_<i>`) dentro de un [DocxSnapshot].
 */
data class DocxBlock(
    val id: String = "",
    val kind: DocxBlockKind,
    val text: String? = null,
    val level: Int? = null,
    val items: List<String>? = null,
    val headers: List<String>? = null,
    val rows: List<List<String>>? = null,
    val tableNumber: String? = null,
    val tableNote: String? = null,
    val imagePath: String? = null,
    val caption: String? = null,
    val width: Double? = null,
    val citations: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("kind", kind.wireName)
        if (text != null) put("text", text)
        if (level != null) put("level", level)
        if (items != null) put("items", JSONArray(items))
        if (headers != null) put("headers", JSONArray(headers))
        if (rows != null) {
            val rowsArr = JSONArray()
            for (r in rows) rowsArr.put(JSONArray(r))
            put("rows", rowsArr)
        }
        if (tableNumber != null) put("table_number", tableNumber)
        if (tableNote != null) put("table_note", tableNote)
        if (imagePath != null) put("image_path", imagePath)
        if (caption != null) put("caption", caption)
        if (width != null) put("width", width)
        if (citations.isNotEmpty()) put("citations", JSONArray(citations))
    }

    companion object {
        fun fromJson(obj: JSONObject): DocxBlock {
            val kindStr = obj.optString("kind", obj.optString("type", "paragraph"))
            val kind = DocxBlockKind.fromWireName(kindStr)

            val rawItems = obj.optJSONArray("items")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotEmpty() }
            }
            val rawHeaders = obj.optJSONArray("headers")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it, "") }
            }
            val rawRows = obj.optJSONArray("rows")?.let { arr ->
                (0 until arr.length()).mapNotNull { rIdx ->
                    val rowArr = arr.optJSONArray(rIdx) ?: return@mapNotNull null
                    (0 until rowArr.length()).map { cIdx -> rowArr.opt(cIdx)?.toString() ?: "" }
                }
            }
            val rawCitations = obj.optJSONArray("citations")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it, "") }.filter { it.isNotBlank() }
            } ?: emptyList()

            val textVal = when {
                obj.has("text") && !obj.isNull("text") -> obj.optString("text")
                kind == DocxBlockKind.TABLE && obj.has("title") -> obj.optString("title")
                else -> null
            }
            val noteVal = when {
                obj.has("table_note") && !obj.isNull("table_note") -> obj.optString("table_note")
                obj.has("note") && !obj.isNull("note") -> obj.optString("note")
                else -> null
            }
            val tblNum = when {
                obj.has("table_number") && !obj.isNull("table_number") -> obj.optString("table_number")
                obj.has("apa_number") && !obj.isNull("apa_number") -> obj.optString("apa_number")
                else -> null
            }

            return DocxBlock(
                id = obj.optString("id", ""),
                kind = kind,
                text = textVal,
                level = if (obj.has("level") && !obj.isNull("level")) obj.optInt("level").coerceIn(1, 5) else null,
                items = rawItems,
                headers = rawHeaders,
                rows = rawRows,
                tableNumber = tblNum,
                tableNote = noteVal,
                imagePath = if (obj.has("image_path") && !obj.isNull("image_path")) obj.optString("image_path") else null,
                caption = if (obj.has("caption") && !obj.isNull("caption")) obj.optString("caption") else null,
                width = if (obj.has("width") && !obj.isNull("width")) obj.optDouble("width") else null,
                citations = rawCitations
            )
        }
    }
}

data class DocxSnapshot(
    val title: String,
    val style: String = "apa7",
    val templatePath: String? = null,
    val coverPage: DocxCoverPage? = null,
    val abstractSection: DocxAbstract? = null,
    val blocks: List<DocxBlock> = emptyList(),
    val referencesApa7: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("format", "docx")
        put("title", title)
        put("style", style)
        if (templatePath != null) put("template_path", templatePath)
        if (coverPage != null) put("cover_page", coverPage.toJson())
        if (abstractSection != null) put("abstract", abstractSection.toJson())
        val blocksArr = JSONArray()
        for (b in blocks) blocksArr.put(b.toJson())
        put("blocks", blocksArr)
        if (referencesApa7.isNotEmpty()) put("references_apa7", JSONArray(referencesApa7))
    }

    companion object {
        fun fromJson(obj: JSONObject): DocxSnapshot {
            val cover = DocxCoverPage.fromJson(obj.optJSONObject("cover_page"))
            val abs = DocxAbstract.fromJson(obj.optJSONObject("abstract"))
            val title = obj.optString("title", "").ifBlank { cover?.title ?: "Documento sin título" }
            val style = obj.optString("style", "apa7").ifBlank { "apa7" }
            val templatePath = if (obj.has("template_path") && !obj.isNull("template_path")) {
                obj.optString("template_path").takeIf { it.isNotBlank() }
            } else null

            val rawArr = obj.optJSONArray("blocks") ?: obj.optJSONArray("sections")
            val blocks = mutableListOf<DocxBlock>()
            if (rawArr != null) {
                for (i in 0 until rawArr.length()) {
                    val bObj = rawArr.optJSONObject(i) ?: continue
                    blocks.add(DocxBlock.fromJson(bObj))
                }
            }

            val refs = parseStringList(obj.optJSONArray("references_apa7"))
            return DocxSnapshot(
                title = title,
                style = style,
                templatePath = templatePath,
                coverPage = cover,
                abstractSection = abs,
                blocks = blocks,
                referencesApa7 = refs
            )
        }
    }
}

/**
 * Diapositiva direccionable (`slide_<i>`) dentro de un [PptxSnapshot].
 */
data class PptxSlide(
    val id: String = "",
    val index: Int = 0,
    val layout: String? = null,
    val title: String = "",
    val subtitle: String? = null,
    val body: String = "",
    val bullets: List<String> = emptyList(),
    val notes: String? = null,
    val imagePath: String? = null,
    val imagePosition: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("index", index)
        if (layout != null) put("layout", layout)
        put("title", title)
        if (subtitle != null) put("subtitle", subtitle)
        put("body", body)
        if (bullets.isNotEmpty()) put("bullets", JSONArray(bullets))
        if (notes != null) put("notes", notes)
        if (imagePath != null) put("image_path", imagePath)
        if (imagePosition != null) put("image_position", imagePosition)
    }

    companion object {
        fun fromJson(obj: JSONObject, fallbackIndex: Int = 0): PptxSlide {
            val bullets = mutableListOf<String>()
            val directBullets = obj.optJSONArray("bullets")
            if (directBullets != null) {
                for (i in 0 until directBullets.length()) {
                    val b = directBullets.optString(i, "").trim()
                    if (b.isNotEmpty()) bullets.add(b)
                }
            }
            val bodyBuilder = StringBuilder(obj.optString("body", ""))
            // Compatibilidad directa con esquema Modo Mudo `elements: [{type: "bullet_points", items: [...]}]`
            val elements = obj.optJSONArray("elements")
            if (elements != null) {
                for (i in 0 until elements.length()) {
                    val el = elements.optJSONObject(i) ?: continue
                    val elType = el.optString("type", "").lowercase(Locale.US)
                    when (elType) {
                        "bullet_points", "bullets", "bullet_list" -> {
                            val items = el.optJSONArray("items")
                            if (items != null) {
                                for (j in 0 until items.length()) {
                                    val txt = items.optString(j, "").trim()
                                    if (txt.isNotEmpty()) bullets.add(txt)
                                }
                            }
                        }
                        "kpi_cards" -> {
                            val cards = el.optJSONArray("cards")
                            if (cards != null) {
                                for (j in 0 until cards.length()) {
                                    val c = cards.optJSONObject(j) ?: continue
                                    val label = c.optString("label", "")
                                    val value = c.optString("value", "")
                                    if (label.isNotEmpty() || value.isNotEmpty()) {
                                        bullets.add("$label: $value".trim())
                                    }
                                }
                            }
                        }
                        "metadata_footer", "text", "paragraph" -> {
                            val t = el.optString("text", "").trim()
                            if (t.isNotEmpty()) {
                                if (bodyBuilder.isNotEmpty()) bodyBuilder.append('\n')
                                bodyBuilder.append(t)
                            }
                        }
                    }
                }
            }

            val notes = when {
                obj.has("notes") && !obj.isNull("notes") -> obj.optString("notes")
                obj.has("speaker_notes") && !obj.isNull("speaker_notes") -> obj.optString("speaker_notes")
                else -> null
            }

            return PptxSlide(
                id = obj.optString("id", ""),
                index = obj.optInt("index", obj.optInt("slide_number", fallbackIndex + 1) - 1).coerceAtLeast(0),
                layout = if (obj.has("layout") && !obj.isNull("layout")) obj.opt("layout")?.toString() else null,
                title = obj.optString("title", ""),
                subtitle = if (obj.has("subtitle") && !obj.isNull("subtitle")) obj.optString("subtitle") else null,
                body = bodyBuilder.toString().trim(),
                bullets = bullets,
                notes = notes?.takeIf { it.isNotBlank() },
                imagePath = if (obj.has("image_path") && !obj.isNull("image_path")) obj.optString("image_path") else null,
                imagePosition = if (obj.has("image_position") && !obj.isNull("image_position")) obj.optString("image_position") else null
            )
        }
    }
}

data class PptxSnapshot(
    val title: String,
    val theme: String = "professional",
    val templatePath: String? = null,
    val slides: List<PptxSlide> = emptyList(),
    val referencesApa7: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("format", "pptx")
        put("title", title)
        put("theme", theme)
        if (templatePath != null) put("template_path", templatePath)
        val slidesArr = JSONArray()
        for (s in slides) slidesArr.put(s.toJson())
        put("slides", slidesArr)
        if (referencesApa7.isNotEmpty()) put("references_apa7", JSONArray(referencesApa7))
    }

    companion object {
        fun fromJson(obj: JSONObject): PptxSnapshot {
            val setup = obj.optJSONObject("presentation_setup")
            val slidesArr = obj.optJSONArray("slides")
            val slides = mutableListOf<PptxSlide>()
            if (slidesArr != null) {
                for (i in 0 until slidesArr.length()) {
                    val sObj = slidesArr.optJSONObject(i) ?: continue
                    slides.add(PptxSlide.fromJson(sObj, fallbackIndex = i))
                }
            }
            val title = obj.optString("title", "").ifBlank {
                slides.firstOrNull()?.title ?: "Presentación Nori"
            }
            val theme = obj.optString("theme", setup?.optString("theme", "professional") ?: "professional")
            val templatePath = if (obj.has("template_path") && !obj.isNull("template_path")) {
                obj.optString("template_path").takeIf { it.isNotBlank() }
            } else null

            return PptxSnapshot(
                title = title,
                theme = theme,
                templatePath = templatePath,
                slides = slides,
                referencesApa7 = parseStringList(obj.optJSONArray("references_apa7"))
            )
        }
    }
}

/**
 * Hoja de cálculo direccionable (`sheet_<i>`) dentro de un [XlsxSnapshot].
 */
data class XlsxSheet(
    val id: String = "",
    val name: String,
    val headers: List<String> = emptyList(),
    val rows: List<List<Any?>> = emptyList(),
    val formulas: Map<String, String>? = null,
    val freezePanes: String? = "A2",
    val columnWidths: Map<String, Double> = emptyMap()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("headers", JSONArray(headers))
        val rowsArr = JSONArray()
        for (r in rows) {
            val rowJson = JSONArray()
            for (cell in r) {
                rowJson.put(cell ?: JSONObject.NULL)
            }
            rowsArr.put(rowJson)
        }
        put("rows", rowsArr)
        if (!formulas.isNullOrEmpty()) {
            val fObj = JSONObject()
            for ((k, v) in formulas) fObj.put(k, v)
            put("formulas", fObj)
        }
        if (freezePanes != null) put("freeze_panes", freezePanes)
        if (columnWidths.isNotEmpty()) {
            val cwObj = JSONObject()
            for ((k, v) in columnWidths) cwObj.put(k, v)
            put("column_widths", cwObj)
        }
    }

    companion object {
        fun fromJson(obj: JSONObject, fallbackIndex: Int = 0): XlsxSheet {
            val name = obj.optString("name", "Hoja${fallbackIndex + 1}").ifBlank { "Hoja${fallbackIndex + 1}" }
            var headers = parseStringList(obj.optJSONArray("headers"))
            val rows = mutableListOf<List<Any?>>()

            val directRows = obj.optJSONArray("rows")
            if (directRows != null) {
                appendRowsFromJsonArray(directRows, rows)
            }

            // Compatibilidad con esquema Modo Mudo `tables: [{headers, rows}]`
            val tables = obj.optJSONArray("tables")
            if (tables != null && tables.length() > 0) {
                val firstTable = tables.optJSONObject(0)
                if (firstTable != null) {
                    if (headers.isEmpty()) {
                        headers = parseStringList(firstTable.optJSONArray("headers"))
                    }
                    if (rows.isEmpty()) {
                        firstTable.optJSONArray("rows")?.let { appendRowsFromJsonArray(it, rows) }
                    }
                }
            }

            val formulasObj = obj.optJSONObject("formulas")
            val formulas = if (formulasObj != null && formulasObj.length() > 0) {
                val map = LinkedHashMap<String, String>()
                val keys = formulasObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = formulasObj.optString(k, "").trim()
                    if (v.isNotEmpty()) map[k] = v
                }
                map.takeIf { it.isNotEmpty() }
            } else null

            val cwMap = LinkedHashMap<String, Double>()
            obj.optJSONObject("column_widths")?.let { cwObj ->
                val keys = cwObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val w = cwObj.optDouble(k, -1.0)
                    if (w > 0.0) cwMap[k] = w
                }
            }

            val freeze = if (obj.has("freeze_panes") && !obj.isNull("freeze_panes")) {
                obj.optString("freeze_panes").takeIf { it.isNotBlank() }
            } else "A2"

            return XlsxSheet(
                id = obj.optString("id", ""),
                name = name,
                headers = headers,
                rows = rows,
                formulas = formulas,
                freezePanes = freeze,
                columnWidths = cwMap
            )
        }

        private fun appendRowsFromJsonArray(arr: JSONArray, target: MutableList<List<Any?>>) {
            for (i in 0 until arr.length()) {
                val rowArr = arr.optJSONArray(i) ?: continue
                val row = ArrayList<Any?>(rowArr.length())
                for (c in 0 until rowArr.length()) {
                    val v = rowArr.opt(c)
                    row.add(if (v == null || v === JSONObject.NULL) null else v)
                }
                target.add(row)
            }
        }
    }
}

data class XlsxSnapshot(
    val title: String,
    val sheets: List<XlsxSheet> = emptyList(),
    val referencesApa7: List<String> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("format", "xlsx")
        put("title", title)
        val arr = JSONArray()
        for (sh in sheets) arr.put(sh.toJson())
        put("sheets", arr)
        if (referencesApa7.isNotEmpty()) put("references_apa7", JSONArray(referencesApa7))
    }

    companion object {
        fun fromJson(obj: JSONObject): XlsxSnapshot {
            val setup = obj.optJSONObject("workbook_setup")
            val title = obj.optString("title", setup?.optString("title", "Libro Nori") ?: "Libro Nori")
                .ifBlank { "Libro Nori" }
            val sheetsArr = obj.optJSONArray("sheets")
            val sheets = mutableListOf<XlsxSheet>()
            if (sheetsArr != null) {
                for (i in 0 until sheetsArr.length()) {
                    val sObj = sheetsArr.optJSONObject(i) ?: continue
                    sheets.add(XlsxSheet.fromJson(sObj, fallbackIndex = i))
                }
            }
            return XlsxSnapshot(
                title = title,
                sheets = sheets,
                referencesApa7 = parseStringList(obj.optJSONArray("references_apa7"))
            )
        }
    }
}

/**
 * Snapshot unificado de documento Office (port directo de `office_snapshot.rs`) con IDs estables
 * (`block_<i>`, `slide_<i>`, `sheet_<i>`) y parcheo puntual [applyTargetPatch].
 */
sealed class NoriDocumentSnapshot {
    data class Docx(val doc: DocxSnapshot) : NoriDocumentSnapshot()
    data class Pptx(val deck: PptxSnapshot) : NoriDocumentSnapshot()
    data class Xlsx(val workbook: XlsxSnapshot) : NoriDocumentSnapshot()

    val format: NoriDocFormat
        get() = when (this) {
            is Docx -> NoriDocFormat.DOCX
            is Pptx -> NoriDocFormat.PPTX
            is Xlsx -> NoriDocFormat.XLSX
        }

    val title: String
        get() = when (this) {
            is Docx -> doc.title
            is Pptx -> deck.title
            is Xlsx -> workbook.title
        }

    val referencesApa7: List<String>
        get() = when (this) {
            is Docx -> doc.referencesApa7
            is Pptx -> deck.referencesApa7
            is Xlsx -> workbook.referencesApa7
        }

    /**
     * Asigna IDs deterministas `block_<i>`, `slide_<i>` o `sheet_<i>` donde falten.
     */
    fun ensureIds(): NoriDocumentSnapshot = when (this) {
        is Docx -> Docx(
            doc.copy(
                blocks = doc.blocks.mapIndexed { idx, b ->
                    if (b.id.isBlank()) b.copy(id = "block_$idx") else b
                }
            )
        )
        is Pptx -> Pptx(
            deck.copy(
                slides = deck.slides.mapIndexed { idx, s ->
                    s.copy(
                        id = if (s.id.isBlank()) "slide_$idx" else s.id,
                        index = if (s.index == 0 && idx > 0) idx else s.index
                    )
                }
            )
        )
        is Xlsx -> Xlsx(
            workbook.copy(
                sheets = workbook.sheets.mapIndexed { idx, sh ->
                    if (sh.id.isBlank()) sh.copy(id = "sheet_$idx") else sh
                }
            )
        )
    }

    fun withTitle(newTitle: String): NoriDocumentSnapshot = when (this) {
        is Docx -> Docx(doc.copy(title = newTitle))
        is Pptx -> Pptx(deck.copy(title = newTitle))
        is Xlsx -> Xlsx(workbook.copy(title = newTitle))
    }

    fun listTargetIds(): List<String> = when (this) {
        is Docx -> doc.blocks.map { it.id }
        is Pptx -> deck.slides.map { it.id }
        is Xlsx -> workbook.sheets.map { it.id }
    }

    fun getTargetElementJson(targetId: String): JSONObject? = when (this) {
        is Docx -> doc.blocks.firstOrNull { it.id == targetId }?.toJson()
        is Pptx -> deck.slides.firstOrNull { it.id == targetId }?.toJson()
        is Xlsx -> workbook.sheets.firstOrNull { it.id == targetId }?.toJson()
    }

    fun getNeighborContext(targetId: String): String = when (this) {
        is Docx -> {
            val idx = doc.blocks.indexOfFirst { it.id == targetId }
            if (idx < 0) ""
            else buildString {
                doc.blocks.getOrNull(idx - 1)?.let { prev ->
                    append("Anterior (${prev.id}): ${(prev.text ?: prev.items?.joinToString("; ") ?: "").take(220)}\n")
                }
                doc.blocks.getOrNull(idx + 1)?.let { next ->
                    append("Siguiente (${next.id}): ${(next.text ?: next.items?.joinToString("; ") ?: "").take(220)}")
                }
            }.trim()
        }
        is Pptx -> {
            val idx = deck.slides.indexOfFirst { it.id == targetId }
            if (idx < 0) ""
            else buildString {
                deck.slides.getOrNull(idx - 1)?.let { append("Diapositiva anterior: ${it.title}\n") }
                deck.slides.getOrNull(idx + 1)?.let { append("Diapositiva siguiente: ${it.title}") }
            }.trim()
        }
        is Xlsx -> "Hojas del libro: ${workbook.sheets.joinToString(", ") { it.name }}"
    }

    /**
     * Aplica un parche parcial JSON **ÚNICAMENTE** al elemento que coincide con `targetId`.
     * Todos los bloques/diapositivas/hojas hermanos y metadatos de nivel superior permanecen intactos.
     */
    fun applyTargetPatch(targetId: String, patch: JSONObject): NoriDocumentSnapshot {
        return when (this) {
            is Docx -> {
                val idx = doc.blocks.indexOfFirst { it.id == targetId }
                if (idx < 0) throw SnapshotTargetNotFoundException(targetId)
                val mergedJson = mergeJsonObject(doc.blocks[idx].toJson(), patch)
                val updated = DocxBlock.fromJson(mergedJson).copy(id = targetId)
                val newBlocks = doc.blocks.toMutableList().apply { set(idx, updated) }
                Docx(doc.copy(blocks = newBlocks))
            }
            is Pptx -> {
                val idx = deck.slides.indexOfFirst { it.id == targetId }
                if (idx < 0) throw SnapshotTargetNotFoundException(targetId)
                val mergedJson = mergeJsonObject(deck.slides[idx].toJson(), patch)
                val updated = PptxSlide.fromJson(mergedJson, fallbackIndex = idx).copy(id = targetId)
                val newSlides = deck.slides.toMutableList().apply { set(idx, updated) }
                Pptx(deck.copy(slides = newSlides))
            }
            is Xlsx -> {
                val idx = workbook.sheets.indexOfFirst { it.id == targetId }
                if (idx < 0) throw SnapshotTargetNotFoundException(targetId)
                val mergedJson = mergeJsonObject(workbook.sheets[idx].toJson(), patch)
                var updated = XlsxSheet.fromJson(mergedJson, fallbackIndex = idx).copy(id = targetId)
                updated = reconcileSheetFormulas(
                    sheet = updated,
                    rowsPatched = patch.has("rows"),
                    formulasPatched = patch.has("formulas")
                )
                val newSheets = workbook.sheets.toMutableList().apply { set(idx, updated) }
                Xlsx(workbook.copy(sheets = newSheets))
            }
        }
    }

    fun estimatedWordCount(): Int = when (this) {
        is Docx -> {
            var total = countWords(doc.title)
            doc.abstractSection?.let { total += countWords(it.text) }
            for (b in doc.blocks) {
                b.text?.let { total += countWords(it) }
                b.items?.forEach { total += countWords(it) }
                b.rows?.forEach { row -> row.forEach { total += countWords(it) } }
                b.tableNote?.let { total += countWords(it) }
            }
            doc.referencesApa7.forEach { total += countWords(it) }
            total
        }
        is Pptx -> deck.slides.sumOf { s ->
            countWords(s.title) + countWords(s.subtitle ?: "") + countWords(s.body) +
                s.bullets.sumOf(::countWords) + countWords(s.notes ?: "")
        }
        is Xlsx -> workbook.sheets.sumOf { sh ->
            sh.headers.sumOf(::countWords) + sh.rows.sumOf { r -> r.sumOf { countWords(it?.toString() ?: "") } }
        }
    }

    fun estimatedPageCount(): Int = when (this) {
        is Docx -> {
            val words = estimatedWordCount()
            // Estándar APA 7 doble espacio Times New Roman 12pt ≈ 250-300 palabras/página + portada
            val bodyPages = ((words + 274) / 275).coerceAtLeast(1)
            val coverExtra = if (doc.coverPage != null) 1 else 0
            bodyPages + coverExtra
        }
        is Pptx -> deck.slides.size.coerceAtLeast(1)
        is Xlsx -> workbook.sheets.size.coerceAtLeast(1)
    }

    fun toJson(): JSONObject = when (this) {
        is Docx -> doc.toJson()
        is Pptx -> deck.toJson()
        is Xlsx -> workbook.toJson()
    }

    companion object {
        fun fromJson(obj: JSONObject): NoriDocumentSnapshot {
            val fmt = NoriDocFormat.fromWireName(
                obj.optString("format", obj.optString("doc_type", "docx"))
            ) ?: NoriDocFormat.DOCX

            val snap = when (fmt) {
                NoriDocFormat.DOCX -> Docx(DocxSnapshot.fromJson(obj))
                NoriDocFormat.PPTX -> Pptx(PptxSnapshot.fromJson(obj))
                NoriDocFormat.XLSX -> Xlsx(XlsxSnapshot.fromJson(obj))
            }
            return snap.ensureIds()
        }

        /**
         * Deduplica y ordena alfabéticamente referencias APA 7 (sensible a acentos en español).
         */
        fun deduplicateAndSortApa7References(references: List<String>): List<String> {
            val seen = LinkedHashMap<String, String>()
            for (raw in references) {
                val cleaned = raw.trim().replace(Regex("\\s+"), " ")
                if (cleaned.isEmpty()) continue
                val key = cleaned.lowercase(Locale.US)
                if (!seen.containsKey(key)) seen[key] = cleaned
            }
            val collator = Collator.getInstance(Locale("es", "MX")).apply {
                strength = Collator.PRIMARY
            }
            return seen.values.sortedWith(Comparator { a, b -> collator.compare(a, b) })
        }

        private fun mergeJsonObject(base: JSONObject, patch: JSONObject): JSONObject {
            val merged = JSONObject(base.toString())
            val keys = patch.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (key == "id") continue
                val value = patch.opt(key)
                if (value == null || value === JSONObject.NULL) {
                    merged.remove(key)
                } else {
                    merged.put(key, value)
                }
            }
            return merged
        }

        private fun reconcileSheetFormulas(
            sheet: XlsxSheet,
            rowsPatched: Boolean,
            formulasPatched: Boolean
        ): XlsxSheet {
            val rawFormulas = sheet.formulas ?: return sheet
            val startRow = if (sheet.headers.isEmpty()) 0 else 1
            val reconciled = LinkedHashMap<String, String>()

            for ((cellRef, formulaVal) in rawFormulas) {
                val (row, col) = ExcelFormulaUtils.parseA1Ref(cellRef)
                if (row < startRow) {
                    reconciled[cellRef] = formulaVal
                    continue
                }
                val cell = sheet.rows.getOrNull(row - startRow)?.getOrNull(col)
                when {
                    cell == null -> reconciled[cellRef] = formulaVal
                    cell is String && cell.isBlank() -> reconciled[cellRef] = formulaVal
                    cell is String && ExcelFormulaUtils.isExcelFormula(cell) -> {
                        reconciled[cellRef] = if (rowsPatched && !formulasPatched) {
                            ExcelFormulaUtils.normalizeFormula(cell)
                        } else {
                            formulaVal
                        }
                    }
                    // Valor estático sobrescribe la fórmula anterior
                    else -> Unit
                }
            }
            return sheet.copy(formulas = reconciled.takeIf { it.isNotEmpty() })
        }

        private fun countWords(text: String): Int {
            val trimmed = text.trim()
            if (trimmed.isEmpty()) return 0
            return trimmed.split(Regex("\\s+")).size
        }
    }
}

private fun parseStringList(arr: JSONArray?): List<String> {
    if (arr == null) return emptyList()
    val out = ArrayList<String>(arr.length())
    for (i in 0 until arr.length()) {
        val s = arr.optString(i, "").trim()
        if (s.isNotEmpty()) out.add(s)
    }
    return out
}

/**
 * Pila de historial Undo/Redo inmutable para edición táctil y parcheo IA en `NoriEditorScreen`.
 */
class SnapshotHistoryStack(
    initial: NoriDocumentSnapshot,
    private val maxDepth: Int = 50
) {
    private val undoStack = ArrayDeque<NoriDocumentSnapshot>()
    private val redoStack = ArrayDeque<NoriDocumentSnapshot>()

    var current: NoriDocumentSnapshot = initial.ensureIds()
        private set

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
    val undoDepth: Int get() = undoStack.size

    fun push(next: NoriDocumentSnapshot) {
        val normalized = next.ensureIds()
        if (normalized == current) return
        undoStack.addLast(current)
        while (undoStack.size > maxDepth) {
            undoStack.removeFirst()
        }
        redoStack.clear()
        current = normalized
    }

    fun undo(): NoriDocumentSnapshot? {
        if (undoStack.isEmpty()) return null
        redoStack.addLast(current)
        current = undoStack.removeLast()
        return current
    }

    fun redo(): NoriDocumentSnapshot? {
        if (redoStack.isEmpty()) return null
        undoStack.addLast(current)
        current = redoStack.removeLast()
        return current
    }
}

/**
 * Metadatos indexados de un documento almacenado en `filesDir/nori_docs/<docId>/`.
 */
data class StoredDocumentMeta(
    val docId: String,
    val title: String,
    val format: NoriDocFormat,
    val wordCount: Int,
    val pageCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val ragSources: List<String> = emptyList(),
    val lastExportedPath: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("doc_id", docId)
        put("title", title)
        put("format", format.wireName)
        put("word_count", wordCount)
        put("page_count", pageCount)
        put("created_at_ms", createdAtMs)
        put("updated_at_ms", updatedAtMs)
        put("rag_sources", JSONArray(ragSources))
        if (lastExportedPath != null) put("last_exported_path", lastExportedPath)
    }

    companion object {
        fun fromJson(obj: JSONObject): StoredDocumentMeta {
            return StoredDocumentMeta(
                docId = obj.optString("doc_id", ""),
                title = obj.optString("title", "Sin título"),
                format = NoriDocFormat.fromWireName(obj.optString("format", "docx")) ?: NoriDocFormat.DOCX,
                wordCount = obj.optInt("word_count", 0),
                pageCount = obj.optInt("page_count", 1),
                createdAtMs = obj.optLong("created_at_ms", 0L),
                updatedAtMs = obj.optLong("updated_at_ms", 0L),
                ragSources = parseStringList(obj.optJSONArray("rag_sources")),
                lastExportedPath = obj.optString("last_exported_path", "").takeIf { it.isNotBlank() }
            )
        }
    }
}

/**
 * Administrador de biblioteca local en `filesDir/nori_docs/<docId>/snapshot.json` con escritura atómica.
 */
class NoriDocumentStore(private val rootDir: File) {
    constructor(context: Context) : this(File(context.filesDir, "nori_docs"))

    private val lock = Any()

    fun generateDocId(): String = "doc_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    fun save(
        docId: String,
        snapshot: NoriDocumentSnapshot,
        ragSources: List<String> = emptyList(),
        exportedPath: String? = null
    ): StoredDocumentMeta = synchronized(lock) {
        val safeId = sanitizeDocId(docId)
        val normalized = snapshot.ensureIds()
        val docDir = File(rootDir, safeId).apply { mkdirs() }
        val existingMeta = loadMetaLocked(docDir)
        val now = System.currentTimeMillis()

        val meta = StoredDocumentMeta(
            docId = safeId,
            title = normalized.title.ifBlank { "Documento Nori" },
            format = normalized.format,
            wordCount = normalized.estimatedWordCount(),
            pageCount = normalized.estimatedPageCount(),
            createdAtMs = existingMeta?.createdAtMs ?: now,
            updatedAtMs = now,
            ragSources = if (ragSources.isNotEmpty()) ragSources.distinct() else (existingMeta?.ragSources ?: emptyList()),
            lastExportedPath = exportedPath ?: existingMeta?.lastExportedPath
        )

        writeAtomicUtf8(File(docDir, "snapshot.json"), normalized.toJson().toString(2))
        writeAtomicUtf8(File(docDir, "meta.json"), meta.toJson().toString(2))
        meta
    }

    fun load(docId: String): NoriDocumentSnapshot? = synchronized(lock) {
        val docDir = File(rootDir, sanitizeDocId(docId))
        val snapFile = File(docDir, "snapshot.json")
        if (!snapFile.isFile) return null
        runCatching {
            val json = JSONObject(snapFile.readText(Charsets.UTF_8))
            NoriDocumentSnapshot.fromJson(json)
        }.getOrNull()
    }

    fun loadMeta(docId: String): StoredDocumentMeta? = synchronized(lock) {
        loadMetaLocked(File(rootDir, sanitizeDocId(docId)))
    }

    fun listAll(
        formatFilter: NoriDocFormat? = null,
        query: String? = null
    ): List<StoredDocumentMeta> = synchronized(lock) {
        if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
        val qLow = query?.trim()?.lowercase(Locale.US).orEmpty()
        rootDir.listFiles { f -> f.isDirectory }
            ?.mapNotNull { dir -> loadMetaLocked(dir) }
            ?.filter { meta -> formatFilter == null || meta.format == formatFilter }
            ?.filter { meta -> qLow.isEmpty() || meta.title.lowercase(Locale.US).contains(qLow) }
            ?.sortedByDescending { it.updatedAtMs }
            ?: emptyList()
    }

    fun rename(docId: String, newTitle: String): StoredDocumentMeta? = synchronized(lock) {
        val trimmed = newTitle.trim()
        if (trimmed.isEmpty()) return null
        val snap = load(docId) ?: return null
        val existingMeta = loadMeta(docId)
        save(
            docId = docId,
            snapshot = snap.withTitle(trimmed),
            ragSources = existingMeta?.ragSources ?: emptyList(),
            exportedPath = existingMeta?.lastExportedPath
        )
    }

    fun duplicate(docId: String): StoredDocumentMeta? = synchronized(lock) {
        val snap = load(docId) ?: return null
        val existingMeta = loadMeta(docId)
        val copyId = generateDocId()
        save(
            docId = copyId,
            snapshot = snap.withTitle("${snap.title} (Copia)"),
            ragSources = existingMeta?.ragSources ?: emptyList(),
            exportedPath = null
        )
    }

    fun delete(docId: String): Boolean = synchronized(lock) {
        val docDir = File(rootDir, sanitizeDocId(docId))
        if (!docDir.exists()) return false
        docDir.deleteRecursively()
    }

    fun updateExportedPath(docId: String, path: String): StoredDocumentMeta? = synchronized(lock) {
        val snap = load(docId) ?: return null
        val existingMeta = loadMeta(docId)
        save(
            docId = docId,
            snapshot = snap,
            ragSources = existingMeta?.ragSources ?: emptyList(),
            exportedPath = path
        )
    }

    private fun loadMetaLocked(docDir: File): StoredDocumentMeta? {
        val metaFile = File(docDir, "meta.json")
        if (metaFile.isFile) {
            return runCatching {
                StoredDocumentMeta.fromJson(JSONObject(metaFile.readText(Charsets.UTF_8)))
            }.getOrNull()
        }
        val snapFile = File(docDir, "snapshot.json")
        if (!snapFile.isFile) return null
        return runCatching {
            val snap = NoriDocumentSnapshot.fromJson(JSONObject(snapFile.readText(Charsets.UTF_8)))
            StoredDocumentMeta(
                docId = docDir.name,
                title = snap.title,
                format = snap.format,
                wordCount = snap.estimatedWordCount(),
                pageCount = snap.estimatedPageCount(),
                createdAtMs = snapFile.lastModified(),
                updatedAtMs = snapFile.lastModified()
            )
        }.getOrNull()
    }

    private fun sanitizeDocId(docId: String): String {
        val cleaned = docId.replace(Regex("[^A-Za-z0-9_\\-]"), "")
        require(cleaned.isNotEmpty()) { "Invalid docId: '$docId'" }
        return cleaned
    }

    private fun writeAtomicUtf8(target: File, content: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
    }
}
