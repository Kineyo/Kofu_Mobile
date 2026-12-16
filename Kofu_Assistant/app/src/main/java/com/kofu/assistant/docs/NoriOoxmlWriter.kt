package com.kofu.assistant.docs

import com.kofu.assistant.data.rag.NoriZipGuard
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Escritor OOXML 100% Kotlin puro sobre `ZipOutputStream` (CERO Apache POI / CERO dependencias externas).
 *
 * Soporta:
 * - `.docx` desde cero con formato APA 7 estricto (márgenes 2.54 cm / 1440 twips, interlineado 2.0 / 480,
 *   sangría 1.27 cm / 720 twips, Times New Roman 12pt, portada, resumen, H1-H5, citas en bloque, listas,
 *   tablas APA 7 con nota, referencias alfabéticas con sangría francesa y escape XML estricto).
 * - `.docx` desde plantilla `.dotx` (copia streaming de styles, theme, header/footer, fontTable, settings, _rels;
 *   reescritura de `[Content_Types].xml` `template.main -> document.main` e inyección de `word/document.xml`).
 * - `.xlsx` (nombres de hoja <= 31 chars, tipos texto/número/booleano, fórmulas reales `<f>SUM(...)</f>`,
 *   `freeze_panes`, anchos de columna y hoja automática `Fuentes_APA7`).
 * - `.pptx` 16:9 desde cero o preservando `slideMasters`/`theme` de una plantilla `.potx`, con diapositivas,
 *   viñetas y `notesSlide`.
 */
object NoriOoxmlWriter {

    private const val DOTX_MAIN_CT =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.template.main+xml"
    private const val DOCX_MAIN_CT =
        "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
    private const val POTX_MAIN_CT =
        "application/vnd.openxmlformats-officedocument.presentationml.template.main+xml"
    private const val PPTX_MAIN_CT =
        "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"

    /**
     * Escapa estrictamente texto XML 1.0 y elimina caracteres de control ilegales.
     */
    fun escapeXml(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (ch in raw) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\t', '\n', '\r' -> sb.append(ch)
                else -> {
                    val code = ch.code
                    if (code >= 0x20 && code != 0xFFFE && code != 0xFFFF) {
                        sb.append(ch)
                    }
                }
            }
        }
        return sb.toString()
    }

    /**
     * Despachador de conveniencia para exportar cualquier [NoriDocumentSnapshot] a disco.
     */
    fun writeSnapshot(
        snapshot: NoriDocumentSnapshot,
        outputFile: File,
        templateFile: File? = null
    ): File {
        outputFile.parentFile?.mkdirs()
        return when (snapshot) {
            is NoriDocumentSnapshot.Docx -> {
                val tpl = templateFile?.takeIf { it.isFile }
                    ?: snapshot.doc.templatePath?.let { File(it) }?.takeIf { it.isFile }
                if (tpl != null) {
                    writeDocxFromTemplate(snapshot.doc, tpl.readBytes(), outputFile)
                } else {
                    writeDocx(snapshot.doc, outputFile)
                }
            }
            is NoriDocumentSnapshot.Xlsx -> writeXlsx(snapshot.workbook, outputFile)
            is NoriDocumentSnapshot.Pptx -> {
                val tpl = templateFile?.takeIf { it.isFile }
                    ?: snapshot.deck.templatePath?.let { File(it) }?.takeIf { it.isFile }
                if (tpl != null) {
                    writePptxFromTemplate(snapshot.deck, tpl.readBytes(), outputFile)
                } else {
                    writePptx(snapshot.deck, outputFile)
                }
            }
        }
    }

    // =========================================================================
    // 1. WORD (.docx) — APA 7 DESDE CERO
    // =========================================================================

    fun writeDocx(snapshot: DocxSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            writeDocxToStream(snapshot, fos)
        }
        return outputFile
    }

    fun writeDocxToBytes(snapshot: DocxSnapshot): ByteArray {
        val baos = ByteArrayOutputStream()
        writeDocxToStream(snapshot, baos)
        return baos.toByteArray()
    }

    fun writeDocxToStream(snapshot: DocxSnapshot, output: OutputStream) {
        val isoNow = currentIsoTimestamp()
        val runningHead = (snapshot.coverPage?.runningHead?.takeIf { it.isNotBlank() }
            ?: snapshot.title.take(50)).uppercase(Locale.US)

        ZipOutputStream(output).use { zos ->
            putUtf8Entry(zos, "[Content_Types].xml", buildDocxContentTypes())
            putUtf8Entry(zos, "_rels/.rels", buildRootRels("word/document.xml"))
            putUtf8Entry(zos, "docProps/core.xml", buildCorePropsXml(snapshot.title, isoNow))
            putUtf8Entry(zos, "docProps/app.xml", buildDocxAppPropsXml())
            putUtf8Entry(zos, "word/_rels/document.xml.rels", buildDocxDocumentRels())
            putUtf8Entry(zos, "word/styles.xml", buildApa7StylesXml())
            putUtf8Entry(zos, "word/numbering.xml", buildDocxNumberingXml())
            putUtf8Entry(zos, "word/settings.xml", buildDocxSettingsXml())
            putUtf8Entry(zos, "word/header1.xml", buildApa7HeaderXml(runningHead))
            putUtf8Entry(
                zos,
                "word/document.xml",
                buildWordDocumentXml(snapshot, customSectPr = null, headerRelId = "rId3")
            )
        }
    }

    // =========================================================================
    // 2. WORD (.docx) DESDE PLANTILLA (.dotx -> .docx)
    // =========================================================================

    fun writeDocxFromTemplate(snapshot: DocxSnapshot, templateBytes: ByteArray, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        val bytes = writeDocxFromTemplateToBytes(snapshot, templateBytes)
        outputFile.writeBytes(bytes)
        return outputFile
    }

    fun writeDocxFromTemplateToBytes(snapshot: DocxSnapshot, templateBytes: ByteArray): ByteArray {
        // Validación estricta anti-ZIP-bomb sobre la plantilla .dotx
        val entries = NoriZipGuard.validateAndReadEntries(
            bytes = templateBytes,
            requiredEntry = "word/document.xml"
        )

        val originalDocXml = entries["word/document.xml"]?.toString(Charsets.UTF_8).orEmpty()
        val preservedSectPr = extractSectPr(originalDocXml)
        val hasNumbering = entries.containsKey("word/numbering.xml")

        val generatedDocXml = buildWordDocumentXml(
            snapshot = snapshot,
            customSectPr = preservedSectPr,
            headerRelId = null,
            useNumbering = hasNumbering
        )

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            val writtenNames = HashSet<String>()

            for ((entryName, entryBytes) in entries) {
                when (entryName) {
                    "word/document.xml" -> {
                        putUtf8Entry(zos, "word/document.xml", generatedDocXml)
                        writtenNames.add("word/document.xml")
                    }
                    "[Content_Types].xml" -> {
                        val originalCt = entryBytes.toString(Charsets.UTF_8)
                        val rewrittenCt = originalCt.replace(DOTX_MAIN_CT, DOCX_MAIN_CT)
                        putUtf8Entry(zos, "[Content_Types].xml", rewrittenCt)
                        writtenNames.add("[Content_Types].xml")
                    }
                    else -> {
                        // Preserva styles.xml, theme1.xml, header*/footer*, fontTable.xml, settings.xml, _rels/, etc.
                        putRawEntry(zos, entryName, entryBytes)
                        writtenNames.add(entryName)
                    }
                }
            }

            if ("word/document.xml" !in writtenNames) {
                putUtf8Entry(zos, "word/document.xml", generatedDocXml)
            }
            if ("[Content_Types].xml" !in writtenNames) {
                putUtf8Entry(zos, "[Content_Types].xml", buildDocxContentTypes())
            }
        }
        return baos.toByteArray()
    }

    private fun extractSectPr(documentXml: String): String? {
        val start = documentXml.lastIndexOf("<w:sectPr")
        if (start < 0) return null
        val end = documentXml.indexOf("</w:sectPr>", start)
        if (end < 0) return null
        return documentXml.substring(start, end + "</w:sectPr>".length)
    }

    private fun buildWordDocumentXml(
        snapshot: DocxSnapshot,
        customSectPr: String?,
        headerRelId: String?,
        useNumbering: Boolean = true
    ): String {
        val body = StringBuilder(8192)

        // Portada APA 7 (si existe)
        val cover = snapshot.coverPage
        if (cover != null) {
            val coverTitle = cover.title.ifBlank { snapshot.title }
            body.append(wordEmptyParagraph())
            body.append(wordEmptyParagraph())
            body.append(wordParagraph(coverTitle, bold = true, align = "center", firstLineIndent = 0))
            body.append(wordEmptyParagraph())
            if (cover.authors.isNotEmpty()) {
                body.append(wordParagraph(cover.authors.joinToString(", "), align = "center", firstLineIndent = 0))
            }
            if (cover.affiliation.isNotBlank()) {
                body.append(wordParagraph(cover.affiliation, align = "center", firstLineIndent = 0))
            }
            if (cover.courseOrUnit.isNotBlank()) {
                body.append(wordParagraph(cover.courseOrUnit, align = "center", firstLineIndent = 0))
            }
            if (cover.date.isNotBlank()) {
                body.append(wordParagraph(cover.date, align = "center", firstLineIndent = 0))
            }
            body.append(wordPageBreakParagraph())
        } else if (snapshot.title.isNotBlank() &&
            snapshot.blocks.none { it.kind == DocxBlockKind.DOCUMENT_TITLE }
        ) {
            body.append(wordParagraph(snapshot.title, bold = true, align = "center", firstLineIndent = 0, styleId = "Heading1"))
        }

        // Resumen / Abstract APA 7 (si existe)
        val abs = snapshot.abstractSection
        if (abs != null && abs.text.isNotBlank()) {
            body.append(wordParagraph("Resumen", bold = true, align = "center", firstLineIndent = 0, styleId = "Heading1"))
            body.append(wordParagraph(abs.text, firstLineIndent = 0))
            if (abs.keywords.isNotEmpty()) {
                body.append(
                    wordKeywordsParagraph("Palabras clave: ", abs.keywords.joinToString(", "))
                )
            }
            body.append(wordPageBreakParagraph())
        }

        // Bloques del documento
        var tableCounter = 1
        for (block in snapshot.blocks) {
            when (block.kind) {
                DocxBlockKind.DOCUMENT_TITLE -> {
                    val t = block.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        body.append(wordParagraph(t, bold = true, align = "center", firstLineIndent = 0, styleId = "Heading1"))
                    }
                }
                DocxBlockKind.DOCUMENT_SUBTITLE -> {
                    val t = block.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        body.append(wordParagraph(t, italic = true, align = "center", firstLineIndent = 0))
                    }
                }
                DocxBlockKind.HEADING -> {
                    val lvl = (block.level ?: 1).coerceIn(1, 5)
                    val t = block.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        body.append(wordApa7Heading(t, lvl))
                    }
                }
                DocxBlockKind.PARAGRAPH -> {
                    val t = block.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        // Párrafo APA 7: sangría primera línea 1.27 cm (720 twips), interlineado 2.0 (480)
                        body.append(wordParagraph(t, firstLineIndent = 720))
                    }
                }
                DocxBlockKind.QUOTE -> {
                    val t = block.text?.trim().orEmpty()
                    if (t.isNotEmpty()) {
                        // Cita en bloque APA 7 (>40 palabras): sangría izquierda 1.27 cm (720 twips)
                        body.append(wordParagraph(t, leftIndent = 720, firstLineIndent = 0))
                    }
                }
                DocxBlockKind.BULLETS -> {
                    val items = block.items.orEmpty()
                    for (item in items) {
                        val cleaned = item.trim()
                        if (cleaned.isNotEmpty()) {
                            if (useNumbering) {
                                body.append(wordListItem(cleaned, numId = 1))
                            } else {
                                body.append(wordParagraph("• $cleaned", leftIndent = 720, firstLineIndent = 0))
                            }
                        }
                    }
                }
                DocxBlockKind.NUMBERED_LIST -> {
                    val items = block.items.orEmpty()
                    items.forEachIndexed { idx, item ->
                        val cleaned = item.trim()
                        if (cleaned.isNotEmpty()) {
                            if (useNumbering) {
                                body.append(wordListItem(cleaned, numId = 2))
                            } else {
                                body.append(wordParagraph("${idx + 1}. $cleaned", leftIndent = 720, firstLineIndent = 0))
                            }
                        }
                    }
                }
                DocxBlockKind.CODE -> {
                    val t = block.text.orEmpty()
                    if (t.isNotBlank()) {
                        for (line in t.lines()) {
                            body.append(wordCodeParagraph(line))
                        }
                    }
                }
                DocxBlockKind.TABLE -> {
                    val label = block.tableNumber?.takeIf { it.isNotBlank() } ?: "Tabla $tableCounter"
                    tableCounter++
                    body.append(wordApa7Table(block, label))
                }
                DocxBlockKind.IMAGE -> {
                    val cap = block.caption ?: block.text ?: block.imagePath ?: "Figura"
                    body.append(wordParagraph("[Figura: $cap]", italic = true, align = "center", firstLineIndent = 0))
                }
            }
        }

        // Referencias APA 7 alfabéticas con sangría francesa (720 twips)
        val sortedRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(snapshot.referencesApa7)
        if (sortedRefs.isNotEmpty()) {
            body.append(wordPageBreakParagraph())
            body.append(wordParagraph("Referencias", bold = true, align = "center", firstLineIndent = 0, styleId = "Heading1"))
            for (ref in sortedRefs) {
                body.append(wordHangingParagraph(ref))
            }
        }

        val sectPr = customSectPr ?: buildApa7SectPr(headerRelId)
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<w:body>
$body
$sectPr
</w:body>
</w:document>"""
    }

    private fun buildApa7SectPr(headerRelId: String?): String {
        val headerTag = if (headerRelId != null) {
            """<w:headerReference w:type="default" r:id="$headerRelId"/>"""
        } else ""
        // Letter 8.5 x 11 in (12240 x 15840 twips), márgenes APA 7 exactos 2.54 cm = 1440 twips
        return """<w:sectPr>$headerTag<w:pgSz w:w="12240" w:h="15840"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="720" w:footer="720" w:gutter="0"/></w:sectPr>"""
    }

    private fun wordApa7Heading(text: String, level: Int): String {
        return when (level) {
            1 -> wordParagraph(text, bold = true, italic = false, align = "center", firstLineIndent = 0, styleId = "Heading1")
            2 -> wordParagraph(text, bold = true, italic = false, align = "left", firstLineIndent = 0, styleId = "Heading2")
            3 -> wordParagraph(text, bold = true, italic = true, align = "left", firstLineIndent = 0, styleId = "Heading3")
            4 -> wordParagraph(text, bold = true, italic = false, align = "left", firstLineIndent = 720, styleId = "Heading4")
            else -> wordParagraph(text, bold = true, italic = true, align = "left", firstLineIndent = 720, styleId = "Heading5")
        }
    }

    private fun wordParagraph(
        text: String,
        bold: Boolean = false,
        italic: Boolean = false,
        align: String = "left",
        leftIndent: Int = 0,
        firstLineIndent: Int = 0,
        styleId: String? = null
    ): String {
        val pPr = StringBuilder("<w:pPr>")
        if (styleId != null) pPr.append("""<w:pStyle w:val="$styleId"/>""")
        if (align != "left") pPr.append("""<w:jc w:val="$align"/>""")
        pPr.append("""<w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/>""")
        if (leftIndent > 0 || firstLineIndent > 0) {
            pPr.append("<w:ind")
            if (leftIndent > 0) pPr.append(" w:left=\"$leftIndent\"")
            if (firstLineIndent > 0) pPr.append(" w:firstLine=\"$firstLineIndent\"")
            pPr.append("/>")
        }
        pPr.append("</w:pPr>")

        val rPr = buildRunProps(bold = bold, italic = italic, font = "Times New Roman", halfPt = 24)
        return """<w:p>$pPr<w:r>$rPr<w:t xml:space="preserve">${escapeXml(text)}</w:t></w:r></w:p>"""
    }

    private fun wordKeywordsParagraph(label: String, keywords: String): String {
        val labelRpr = buildRunProps(bold = false, italic = true, font = "Times New Roman", halfPt = 24)
        val kwRpr = buildRunProps(bold = false, italic = false, font = "Times New Roman", halfPt = 24)
        return """<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/><w:ind w:firstLine="720"/></w:pPr><w:r>$labelRpr<w:t xml:space="preserve">${escapeXml(label)}</w:t></w:r><w:r>$kwRpr<w:t xml:space="preserve">${escapeXml(keywords)}</w:t></w:r></w:p>"""
    }

    private fun wordHangingParagraph(text: String): String {
        val rPr = buildRunProps(bold = false, italic = false, font = "Times New Roman", halfPt = 24)
        return """<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/><w:ind w:left="720" w:hanging="720"/></w:pPr><w:r>$rPr<w:t xml:space="preserve">${escapeXml(text)}</w:t></w:r></w:p>"""
    }

    private fun wordListItem(text: String, numId: Int): String {
        val rPr = buildRunProps(bold = false, italic = false, font = "Times New Roman", halfPt = 24)
        return """<w:p><w:pPr><w:numPr><w:ilvl w:val="0"/><w:numId w:val="$numId"/></w:numPr><w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/></w:pPr><w:r>$rPr<w:t xml:space="preserve">${escapeXml(text)}</w:t></w:r></w:p>"""
    }

    private fun wordCodeParagraph(line: String): String {
        val rPr = buildRunProps(bold = false, italic = false, font = "Courier New", halfPt = 20)
        return """<w:p><w:pPr><w:shd w:val="clear" w:color="auto" w:fill="F3F4F6"/><w:spacing w:before="0" w:after="0" w:line="276" w:lineRule="auto"/><w:ind w:left="360"/></w:pPr><w:r>$rPr<w:t xml:space="preserve">${escapeXml(line)}</w:t></w:r></w:p>"""
    }

    private fun wordEmptyParagraph(): String =
        """<w:p><w:pPr><w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/></w:pPr></w:p>"""

    private fun wordPageBreakParagraph(): String =
        """<w:p><w:r><w:br w:type="page"/></w:r></w:p>"""

    private fun wordApa7Table(block: DocxBlock, tableLabel: String): String {
        val sb = StringBuilder()
        sb.append(wordParagraph(tableLabel, bold = true, firstLineIndent = 0))
        val title = block.text?.takeIf { it.isNotBlank() } ?: block.caption
        if (!title.isNullOrBlank()) {
            sb.append(wordParagraph(title, italic = true, firstLineIndent = 0))
        }

        val allRows = mutableListOf<List<String>>()
        val headers = block.headers
        if (!headers.isNullOrEmpty()) {
            allRows.add(headers)
        }
        block.rows?.let { allRows.addAll(it) }

        if (allRows.isNotEmpty()) {
            val colCount = allRows.maxOf { it.size }.coerceAtLeast(1)
            val colWidth = 9360 / colCount
            // Estilo APA 7: borde superior e inferior horizontal, sin bordes verticales
            sb.append("""<w:tbl><w:tblPr><w:tblW w:w="9360" w:type="dxa"/><w:tblBorders><w:top w:val="single" w:sz="8" w:space="0" w:color="000000"/><w:bottom w:val="single" w:sz="8" w:space="0" w:color="000000"/><w:left w:val="none"/><w:right w:val="none"/><w:insideH w:val="none"/><w:insideV w:val="none"/></w:tblBorders></w:tblPr>""")
            sb.append("<w:tblGrid>")
            repeat(colCount) { sb.append("""<w:gridCol w:w="$colWidth"/>""") }
            sb.append("</w:tblGrid>")

            allRows.forEachIndexed { rIdx, row ->
                val isHeader = rIdx == 0
                sb.append("<w:tr>")
                for (cIdx in 0 until colCount) {
                    val cellText = row.getOrNull(cIdx).orEmpty()
                    val cellBorder = if (isHeader) {
                        """<w:tcBorders><w:bottom w:val="single" w:sz="6" w:space="0" w:color="000000"/></w:tcBorders>"""
                    } else ""
                    val rPr = buildRunProps(bold = isHeader, italic = false, font = "Times New Roman", halfPt = 22)
                    sb.append("""<w:tc><w:tcPr><w:tcW w:w="$colWidth" w:type="dxa"/>$cellBorder</w:tcPr><w:p><w:pPr><w:spacing w:before="40" w:after="40" w:line="276" w:lineRule="auto"/></w:pPr><w:r>$rPr<w:t xml:space="preserve">${escapeXml(cellText)}</w:t></w:r></w:p></w:tc>""")
                }
                sb.append("</w:tr>")
            }
            sb.append("</w:tbl>")
        }

        val note = block.tableNote?.trim().orEmpty()
        if (note.isNotEmpty()) {
            val formattedNote = if (note.startsWith("Nota.", ignoreCase = true)) note else "Nota. $note"
            sb.append(wordParagraph(formattedNote, italic = true, firstLineIndent = 0))
        }
        return sb.toString()
    }

    private fun buildRunProps(bold: Boolean, italic: Boolean, font: String, halfPt: Int): String {
        val sb = StringBuilder("<w:rPr>")
        sb.append("""<w:rFonts w:ascii="$font" w:hAnsi="$font" w:cs="$font"/>""")
        if (bold) sb.append("<w:b/>")
        if (italic) sb.append("<w:i/>")
        sb.append("""<w:sz w:val="$halfPt"/><w:szCs w:val="$halfPt"/>""")
        sb.append("</w:rPr>")
        return sb.toString()
    }

    private fun buildDocxContentTypes(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/word/document.xml" ContentType="$DOCX_MAIN_CT"/>
  <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
  <Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/>
  <Override PartName="/word/settings.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml"/>
  <Override PartName="/word/header1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>
  <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
  <Override PartName="/docProps/app.xml" ContentType="application/vnd.openxmlformats-officedocument.extended-properties+xml"/>
</Types>"""

    private fun buildDocxDocumentRels(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering" Target="numbering.xml"/>
  <Relationship Id="rId3" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>
  <Relationship Id="rId4" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings" Target="settings.xml"/>
</Relationships>"""

    private fun buildApa7StylesXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:docDefaults>
    <w:rPrDefault><w:rPr><w:rFonts w:ascii="Times New Roman" w:hAnsi="Times New Roman" w:cs="Times New Roman"/><w:sz w:val="24"/><w:szCs w:val="24"/></w:rPr></w:rPrDefault>
    <w:pPrDefault><w:pPr><w:spacing w:before="0" w:after="0" w:line="480" w:lineRule="auto"/></w:pPr></w:pPrDefault>
  </w:docDefaults>
  <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
  <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:jc w:val="center"/><w:outlineLvl w:val="0"/></w:pPr><w:rPr><w:b/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="1"/></w:pPr><w:rPr><w:b/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Heading3"><w:name w:val="heading 3"/><w:basedOn w:val="Normal"/><w:pPr><w:outlineLvl w:val="2"/></w:pPr><w:rPr><w:b/><w:i/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Heading4"><w:name w:val="heading 4"/><w:basedOn w:val="Normal"/><w:pPr><w:ind w:firstLine="720"/><w:outlineLvl w:val="3"/></w:pPr><w:rPr><w:b/></w:rPr></w:style>
  <w:style w:type="paragraph" w:styleId="Heading5"><w:name w:val="heading 5"/><w:basedOn w:val="Normal"/><w:pPr><w:ind w:firstLine="720"/><w:outlineLvl w:val="4"/></w:pPr><w:rPr><w:b/><w:i/></w:rPr></w:style>
</w:styles>"""

    private fun buildDocxNumberingXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:abstractNum w:abstractNumId="0">
    <w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="bullet"/><w:lvlText w:val="•"/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl>
  </w:abstractNum>
  <w:abstractNum w:abstractNumId="1">
    <w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/><w:lvlJc w:val="left"/><w:pPr><w:ind w:left="720" w:hanging="360"/></w:pPr></w:lvl>
  </w:abstractNum>
  <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
  <w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num>
</w:numbering>"""

    private fun buildDocxSettingsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:settings xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:zoom w:percent="100"/>
  <w:defaultTabStop w:val="720"/>
</w:settings>"""

    private fun buildApa7HeaderXml(runningHead: String): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:hdr xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
  <w:p>
    <w:pPr><w:tabs><w:tab w:val="right" w:pos="9360"/></w:tabs></w:pPr>
    <w:r><w:rPr><w:rFonts w:ascii="Times New Roman" w:hAnsi="Times New Roman"/><w:sz w:val="24"/></w:rPr><w:t xml:space="preserve">${escapeXml(runningHead)}</w:t></w:r>
    <w:r><w:tab/></w:r>
    <w:r><w:fldChar w:fldCharType="begin"/></w:r>
    <w:r><w:instrText xml:space="preserve"> PAGE </w:instrText></w:r>
    <w:r><w:fldChar w:fldCharType="separate"/></w:r>
    <w:r><w:t>1</w:t></w:r>
    <w:r><w:fldChar w:fldCharType="end"/></w:r>
  </w:p>
</w:hdr>"""

    // =========================================================================
    // 3. EXCEL (.xlsx) — KOTLIN PURO CON FÓRMULAS REALES, FREEZE PANES Y FUENTES_APA7
    // =========================================================================

    fun writeXlsx(snapshot: XlsxSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            writeXlsxToStream(snapshot, fos)
        }
        return outputFile
    }

    fun writeXlsxToBytes(snapshot: XlsxSnapshot): ByteArray {
        val baos = ByteArrayOutputStream()
        writeXlsxToStream(snapshot, baos)
        return baos.toByteArray()
    }

    fun writeXlsxToStream(snapshot: XlsxSnapshot, output: OutputStream) {
        val isoNow = currentIsoTimestamp()
        val sheets = snapshot.sheets.toMutableList()
        if (sheets.isEmpty()) {
            sheets.add(XlsxSheet(id = "sheet_0", name = snapshot.title.ifBlank { "Hoja1" }))
        }

        // Garantizar hoja Fuentes_APA7 si existen referencias y no está presente ya
        val sortedRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(snapshot.referencesApa7)
        if (sortedRefs.isNotEmpty() && sheets.none { it.name.equals("Fuentes_APA7", ignoreCase = true) }) {
            sheets.add(
                XlsxSheet(
                    id = "sheet_refs",
                    name = "Fuentes_APA7",
                    headers = listOf("ID_Fuente", "Referencia_APA7"),
                    rows = sortedRefs.mapIndexed { idx, ref -> listOf("REF-${idx + 1}", ref) },
                    freezePanes = "A2",
                    columnWidths = mapOf("A" to 16.0, "B" to 85.0)
                )
            )
        }

        val usedNames = HashSet<String>()
        val sanitizedNames = sheets.mapIndexed { idx, sh ->
            ExcelFormulaUtils.uniqueSheetName(sh.name, idx, usedNames)
        }

        val sharedStrings = ArrayList<String>()
        val sharedIndex = HashMap<String, Int>()
        fun internString(value: String): Int {
            return sharedIndex.getOrPut(value) {
                val idx = sharedStrings.size
                sharedStrings.add(value)
                idx
            }
        }

        val sheetXmlList = sheets.map { sh -> buildWorksheetXml(sh, ::internString) }

        ZipOutputStream(output).use { zos ->
            putUtf8Entry(zos, "[Content_Types].xml", buildXlsxContentTypes(sheets.size))
            putUtf8Entry(zos, "_rels/.rels", buildRootRels("xl/workbook.xml"))
            putUtf8Entry(zos, "docProps/core.xml", buildCorePropsXml(snapshot.title, isoNow))
            putUtf8Entry(zos, "xl/workbook.xml", buildWorkbookXml(sanitizedNames))
            putUtf8Entry(zos, "xl/_rels/workbook.xml.rels", buildWorkbookRelsXml(sheets.size))
            putUtf8Entry(zos, "xl/styles.xml", buildXlsxStylesXml())
            sheetXmlList.forEachIndexed { idx, xml ->
                putUtf8Entry(zos, "xl/worksheets/sheet${idx + 1}.xml", xml)
            }
            putUtf8Entry(zos, "xl/sharedStrings.xml", buildSharedStringsXml(sharedStrings))
        }
    }

    private fun buildWorksheetXml(
        sheet: XlsxSheet,
        internString: (String) -> Int
    ): String {
        val hasHeaders = sheet.headers.isNotEmpty()
        val startRow = if (hasHeaders) 1 else 0

        // Construir grilla combinada (fila 0-based -> col 0-based -> celda)
        val grid = sortedMapOf<Int, MutableMap<Int, Any?>>()
        if (hasHeaders) {
            val headerRow = sortedMapOf<Int, Any?>()
            sheet.headers.forEachIndexed { c, h -> headerRow[c] = h }
            grid[0] = headerRow
        }

        sheet.rows.forEachIndexed { rIdx, row ->
            val excelRow = startRow + rIdx
            val rowMap = grid.getOrPut(excelRow) { sortedMapOf() }
            row.forEachIndexed { cIdx, cell ->
                rowMap[cIdx] = cell
            }
        }

        // Aplicar mapa explícito de fórmulas (solo si no lo sobrescribe un valor estático)
        sheet.formulas?.forEach { (cellRef, rawFormula) ->
            val (r, c) = runCatching { ExcelFormulaUtils.parseA1Ref(cellRef) }.getOrNull() ?: return@forEach
            val existing = grid[r]?.get(c)
            val overwrittenByStatic = existing != null &&
                !(existing is String && (existing.isBlank() || ExcelFormulaUtils.isExcelFormula(existing)))
            if (!overwrittenByStatic) {
                val rowMap = grid.getOrPut(r) { sortedMapOf() }
                rowMap[c] = ExcelFormulaUtils.normalizeFormula(rawFormula)
            }
        }

        // Calcular anchos de columna
        val maxCol = grid.values.maxOfOrNull { it.keys.maxOrNull() ?: 0 } ?: 0
        val colsXml = StringBuilder("<cols>")
        for (c in 0..maxCol) {
            val colLetters = ExcelFormulaUtils.formatA1Ref(0, c).takeWhile { it.isLetter() }
            val explicitWidth = sheet.columnWidths[colLetters]
            val autoWidth = if (explicitWidth != null) {
                explicitWidth.coerceIn(8.0, 100.0)
            } else {
                var longest = 10
                for (rowMap in grid.values) {
                    val len = rowMap[c]?.toString()?.length ?: 0
                    if (len > longest) longest = len
                }
                (longest + 4).coerceIn(10, 48).toDouble()
            }
            val colNum1 = c + 1
            colsXml.append("""<col min="$colNum1" max="$colNum1" width="$autoWidth" customWidth="1"/>""")
        }
        colsXml.append("</cols>")

        // Freeze panes (por defecto A2)
        val freezeXml = buildFreezePanesXml(sheet.freezePanes)

        val rowsXml = StringBuilder("<sheetData>")
        for ((r0, rowMap) in grid) {
            val r1 = r0 + 1
            val isHeaderRow = hasHeaders && r0 == 0
            val styleIdx = if (isHeaderRow) 1 else 2
            rowsXml.append("""<row r="$r1">""")
            for ((c0, rawCell) in rowMap) {
                val a1 = ExcelFormulaUtils.formatA1Ref(r0, c0)
                when (rawCell) {
                    null -> rowsXml.append("""<c r="$a1" s="$styleIdx"/>""")
                    is Boolean -> {
                        val bv = if (rawCell) "1" else "0"
                        rowsXml.append("""<c r="$a1" t="b" s="$styleIdx"><v>$bv</v></c>""")
                    }
                    is Number -> {
                        val dv = rawCell.toDouble()
                        if (dv.isFinite()) {
                            rowsXml.append("""<c r="$a1" s="$styleIdx"><v>$rawCell</v></c>""")
                        } else {
                            val idx = internString(rawCell.toString())
                            rowsXml.append("""<c r="$a1" t="s" s="$styleIdx"><v>$idx</v></c>""")
                        }
                    }
                    is String -> {
                        if (!isHeaderRow && ExcelFormulaUtils.isExcelFormula(rawCell)) {
                            val expr = ExcelFormulaUtils.stripLeadingEquals(rawCell)
                            rowsXml.append("""<c r="$a1" s="$styleIdx"><f>${escapeXml(expr)}</f></c>""")
                        } else {
                            val idx = internString(rawCell)
                            rowsXml.append("""<c r="$a1" t="s" s="$styleIdx"><v>$idx</v></c>""")
                        }
                    }
                    else -> {
                        val idx = internString(rawCell.toString())
                        rowsXml.append("""<c r="$a1" t="s" s="$styleIdx"><v>$idx</v></c>""")
                    }
                }
            }
            rowsXml.append("</row>")
        }
        rowsXml.append("</sheetData>")

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
$freezeXml
$colsXml
$rowsXml
</worksheet>"""
    }

    private fun buildFreezePanesXml(freezeRef: String?): String {
        val ref = freezeRef?.trim()?.uppercase(Locale.US) ?: return """<sheetViews><sheetView workbookViewId="0"/></sheetViews>"""
        val (row0, col0) = runCatching { ExcelFormulaUtils.parseA1Ref(ref) }.getOrNull()
            ?: return """<sheetViews><sheetView workbookViewId="0"/></sheetViews>"""
        if (row0 == 0 && col0 == 0) {
            return """<sheetViews><sheetView workbookViewId="0"/></sheetViews>"""
        }
        val attrs = StringBuilder()
        if (col0 > 0) attrs.append(" xSplit=\"$col0\"")
        if (row0 > 0) attrs.append(" ySplit=\"$row0\"")
        val activePane = when {
            col0 > 0 && row0 > 0 -> "bottomRight"
            row0 > 0 -> "bottomLeft"
            else -> "topRight"
        }
        return """<sheetViews><sheetView workbookViewId="0"><pane$attrs topLeftCell="$ref" activePane="$activePane" state="frozen"/></sheetView></sheetViews>"""
    }

    private fun buildXlsxContentTypes(sheetCount: Int): String {
        val overrides = StringBuilder()
        for (i in 1..sheetCount) {
            overrides.append("""  <Override PartName="/xl/worksheets/sheet$i.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" + "\n")
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
  <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
  <Override PartName="/xl/sharedStrings.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml"/>
$overrides  <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
</Types>"""
    }

    private fun buildWorkbookXml(sheetNames: List<String>): String {
        val sheetsXml = StringBuilder()
        sheetNames.forEachIndexed { idx, name ->
            val id = idx + 1
            sheetsXml.append("""    <sheet name="${escapeXml(name)}" sheetId="$id" r:id="rId$id"/>""" + "\n")
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
  <sheets>
$sheetsXml  </sheets>
</workbook>"""
    }

    private fun buildWorkbookRelsXml(sheetCount: Int): String {
        val sb = StringBuilder()
        for (i in 1..sheetCount) {
            sb.append("""  <Relationship Id="rId$i" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$i.xml"/>""" + "\n")
        }
        val stylesId = sheetCount + 1
        val ssId = sheetCount + 2
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
$sb  <Relationship Id="rId$stylesId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
  <Relationship Id="rId$ssId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings" Target="sharedStrings.xml"/>
</Relationships>"""
    }

    private fun buildXlsxStylesXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
  <fonts count="2">
    <font><sz val="11"/><name val="Calibri"/></font>
    <font><b/><sz val="11"/><color rgb="FFFFFFFF"/><name val="Calibri"/></font>
  </fonts>
  <fills count="3">
    <fill><patternFill patternType="none"/></fill>
    <fill><patternFill patternType="gray125"/></fill>
    <fill><patternFill patternType="solid"><fgColor rgb="FF1E3A5F"/><bgColor indexed="64"/></patternFill></fill>
  </fills>
  <borders count="2">
    <border><left/><right/><top/><bottom/><diagonal/></border>
    <border><left style="thin"/><right style="thin"/><top style="thin"/><bottom style="thin"/><diagonal/></border>
  </borders>
  <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
  <cellXfs count="3">
    <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
    <xf numFmtId="0" fontId="1" fillId="2" borderId="1" xfId="0" applyFont="1" applyFill="1" applyBorder="1" applyAlignment="1"><alignment horizontal="center" vertical="center" wrapText="1"/></xf>
    <xf numFmtId="0" fontId="0" fillId="0" borderId="1" xfId="0" applyBorder="1" applyAlignment="1"><alignment vertical="top" wrapText="1"/></xf>
  </cellXfs>
</styleSheet>"""

    private fun buildSharedStringsXml(strings: List<String>): String {
        val sb = StringBuilder()
        sb.append("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        sb.append("""<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="${strings.size}" uniqueCount="${strings.size}">""")
        for (s in strings) {
            sb.append("""<si><t xml:space="preserve">${escapeXml(s)}</t></si>""")
        }
        sb.append("</sst>")
        return sb.toString()
    }

    // =========================================================================
    // 4. POWERPOINT (.pptx) — 16:9 DESDE CERO Y DESDE PLANTILLA (.potx)
    // =========================================================================

    fun writePptx(snapshot: PptxSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        FileOutputStream(outputFile).use { fos ->
            writePptxToStream(snapshot, fos)
        }
        return outputFile
    }

    fun writePptxToBytes(snapshot: PptxSnapshot): ByteArray {
        val baos = ByteArrayOutputStream()
        writePptxToStream(snapshot, baos)
        return baos.toByteArray()
    }

    fun writePptxToStream(snapshot: PptxSnapshot, output: OutputStream) {
        val isoNow = currentIsoTimestamp()
        val slides = effectivePptxSlides(snapshot)

        ZipOutputStream(output).use { zos ->
            putUtf8Entry(zos, "[Content_Types].xml", buildPptxContentTypes(slides))
            putUtf8Entry(zos, "_rels/.rels", buildRootRels("ppt/presentation.xml"))
            putUtf8Entry(zos, "docProps/core.xml", buildCorePropsXml(snapshot.title, isoNow))
            putUtf8Entry(zos, "ppt/presentation.xml", buildPresentationXml(slides.size))
            putUtf8Entry(zos, "ppt/_rels/presentation.xml.rels", buildPresentationRelsXml(slides.size))
            putUtf8Entry(zos, "ppt/theme/theme1.xml", buildPptxThemeXml())
            putUtf8Entry(zos, "ppt/slideMasters/slideMaster1.xml", buildSlideMasterXml())
            putUtf8Entry(zos, "ppt/slideMasters/_rels/slideMaster1.xml.rels", buildSlideMasterRelsXml())
            putUtf8Entry(zos, "ppt/slideLayouts/slideLayout1.xml", buildSlideLayoutXml())
            putUtf8Entry(zos, "ppt/slideLayouts/_rels/slideLayout1.xml.rels", buildSlideLayoutRelsXml())

            slides.forEachIndexed { idx, slide ->
                val num = idx + 1
                putUtf8Entry(zos, "ppt/slides/slide$num.xml", buildSlideXml(slide, isTitleSlide = idx == 0))
                val hasNotes = !slide.notes.isNullOrBlank()
                putUtf8Entry(zos, "ppt/slides/_rels/slide$num.xml.rels", buildSlideRelsXml(num, hasNotes))
                if (hasNotes) {
                    putUtf8Entry(zos, "ppt/notesSlides/notesSlide$num.xml", buildNotesSlideXml(slide.notes!!))
                    putUtf8Entry(zos, "ppt/notesSlides/_rels/notesSlide$num.xml.rels", buildNotesSlideRelsXml(num))
                }
            }
        }
    }

    fun writePptxFromTemplate(snapshot: PptxSnapshot, templateBytes: ByteArray, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        val bytes = writePptxFromTemplateToBytes(snapshot, templateBytes)
        outputFile.writeBytes(bytes)
        return outputFile
    }

    /**
     * Genera `.pptx` preservando `slideMasters/`, `slideLayouts/`, `theme/` y estilos de una plantilla `.potx`.
     */
    fun writePptxFromTemplateToBytes(snapshot: PptxSnapshot, templateBytes: ByteArray): ByteArray {
        val entries = NoriZipGuard.validateAndReadEntries(
            bytes = templateBytes,
            requiredEntry = "ppt/presentation.xml"
        )
        val slides = effectivePptxSlides(snapshot)

        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            // 1. Copiar todos los assets de la plantilla excepto slides viejos, presentation.xml y Content_Types
            for ((name, bytes) in entries) {
                val skip = name == "[Content_Types].xml" ||
                    name == "ppt/presentation.xml" ||
                    name == "ppt/_rels/presentation.xml.rels" ||
                    name.startsWith("ppt/slides/") ||
                    name.startsWith("ppt/notesSlides/")
                if (!skip) {
                    putRawEntry(zos, name, bytes)
                }
            }

            // 2. Reescribir [Content_Types].xml cambiando template.main -> presentation.main y registrando slides nuevos
            val rawCt = entries["[Content_Types].xml"]?.toString(Charsets.UTF_8) ?: buildPptxContentTypes(slides)
            val cleanedCt = rawCt
                .replace(POTX_MAIN_CT, PPTX_MAIN_CT)
                .replace(Regex("""<Override\s+PartName="/ppt/(?:slides|notesSlides)/[^"]*"[^/]*/>"""), "")
            val extraOverrides = StringBuilder()
            slides.forEachIndexed { idx, s ->
                val num = idx + 1
                extraOverrides.append("""<Override PartName="/ppt/slides/slide$num.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""")
                if (!s.notes.isNullOrBlank()) {
                    extraOverrides.append("""<Override PartName="/ppt/notesSlides/notesSlide$num.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>""")
                }
            }
            val finalCt = cleanedCt.replace("</Types>", "$extraOverrides</Types>")
            putUtf8Entry(zos, "[Content_Types].xml", finalCt)

            // 3. Reescribir ppt/_rels/presentation.xml.rels conservando master/theme/presProps y añadiendo los nuevos slides
            val rawPresRels = entries["ppt/_rels/presentation.xml.rels"]?.toString(Charsets.UTF_8)
                ?: buildPresentationRelsXml(0)
            val keptRels = rawPresRels.replace(
                Regex("""<Relationship[^>]*Type="http://schemas\.openxmlformats\.org/officeDocument/2006/relationships/slide"[^/]*/>"""),
                ""
            )
            val newSlideRels = StringBuilder()
            val slideRelIds = mutableListOf<String>()
            slides.forEachIndexed { idx, _ ->
                val num = idx + 1
                val rId = "rIdNoriSlide$num"
                slideRelIds.add(rId)
                newSlideRels.append("""<Relationship Id="$rId" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide$num.xml"/>""")
            }
            putUtf8Entry(
                zos,
                "ppt/_rels/presentation.xml.rels",
                keptRels.replace("</Relationships>", "$newSlideRels</Relationships>")
            )

            // 4. Actualizar <p:sldIdLst> en ppt/presentation.xml
            val rawPres = entries["ppt/presentation.xml"]?.toString(Charsets.UTF_8) ?: buildPresentationXml(slides.size)
            val sldIdLst = buildString {
                append("<p:sldIdLst>")
                slideRelIds.forEachIndexed { idx, rId ->
                    append("""<p:sldId id="${256 + idx}" r:id="$rId"/>""")
                }
                append("</p:sldIdLst>")
            }
            val updatedPres = if (rawPres.contains("<p:sldIdLst")) {
                rawPres.replace(Regex("<p:sldIdLst>.*?</p:sldIdLst>", RegexOption.DOT_MATCHES_ALL), sldIdLst)
            } else {
                rawPres.replace("</p:presentation>", "$sldIdLst</p:presentation>")
            }
            putUtf8Entry(zos, "ppt/presentation.xml", updatedPres)

            // 5. Escribir slides y notesSlides apuntando a slideLayout1.xml preservado del .potx
            val targetLayout = if (entries.containsKey("ppt/slideLayouts/slideLayout2.xml")) {
                "../slideLayouts/slideLayout2.xml"
            } else {
                "../slideLayouts/slideLayout1.xml"
            }
            slides.forEachIndexed { idx, slide ->
                val num = idx + 1
                val layoutPath = if (idx == 0) "../slideLayouts/slideLayout1.xml" else targetLayout
                putUtf8Entry(zos, "ppt/slides/slide$num.xml", buildSlideXml(slide, isTitleSlide = idx == 0))
                val hasNotes = !slide.notes.isNullOrBlank()
                putUtf8Entry(
                    zos,
                    "ppt/slides/_rels/slide$num.xml.rels",
                    buildSlideRelsXml(num, hasNotes, layoutTarget = layoutPath)
                )
                if (hasNotes) {
                    putUtf8Entry(zos, "ppt/notesSlides/notesSlide$num.xml", buildNotesSlideXml(slide.notes!!))
                    putUtf8Entry(zos, "ppt/notesSlides/_rels/notesSlide$num.xml.rels", buildNotesSlideRelsXml(num))
                }
            }
        }
        return baos.toByteArray()
    }

    private fun effectivePptxSlides(snapshot: PptxSnapshot): List<PptxSlide> {
        val list = snapshot.slides.toMutableList()
        if (list.isEmpty()) {
            list.add(PptxSlide(id = "slide_0", index = 0, title = snapshot.title.ifBlank { "Presentación Nori" }))
        }
        val sortedRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(snapshot.referencesApa7)
        if (sortedRefs.isNotEmpty() && list.none { it.title.contains("Referencia", ignoreCase = true) }) {
            list.add(
                PptxSlide(
                    id = "slide_refs",
                    index = list.size,
                    layout = "references",
                    title = "Referencias (APA 7)",
                    bullets = sortedRefs,
                    notes = "Referencias verificadas del repositorio RAG."
                )
            )
        }
        return list
    }

    private fun buildPptxContentTypes(slides: List<PptxSlide>): String {
        val overrides = StringBuilder()
        slides.forEachIndexed { idx, slide ->
            val num = idx + 1
            overrides.append("""  <Override PartName="/ppt/slides/slide$num.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""" + "\n")
            if (!slide.notes.isNullOrBlank()) {
                overrides.append("""  <Override PartName="/ppt/notesSlides/notesSlide$num.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.notesSlide+xml"/>""" + "\n")
            }
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
  <Default Extension="xml" ContentType="application/xml"/>
  <Override PartName="/ppt/presentation.xml" ContentType="$PPTX_MAIN_CT"/>
  <Override PartName="/ppt/slideMasters/slideMaster1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml"/>
  <Override PartName="/ppt/slideLayouts/slideLayout1.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml"/>
  <Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>
$overrides  <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>
</Types>"""
    }

    private fun buildPresentationXml(slideCount: Int): String {
        val sldIds = StringBuilder()
        for (i in 1..slideCount) {
            sldIds.append("""    <p:sldId id="${255 + i}" r:id="rId${i + 1}"/>""" + "\n")
        }
        // 16:9 widescreen: 12192000 x 6858000 EMUs (13.333" x 7.5")
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:presentation xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst>
  <p:sldIdLst>
$sldIds  </p:sldIdLst>
  <p:sldSz cx="12192000" cy="6858000" type="screen16x9"/>
  <p:notesSz cx="6858000" cy="9144000"/>
</p:presentation>"""
    }

    private fun buildPresentationRelsXml(slideCount: Int): String {
        val sb = StringBuilder()
        sb.append("""  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="slideMasters/slideMaster1.xml"/>""" + "\n")
        for (i in 1..slideCount) {
            sb.append("""  <Relationship Id="rId${i + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="slides/slide$i.xml"/>""" + "\n")
        }
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
$sb</Relationships>"""
    }

    private fun buildSlideXml(slide: PptxSlide, isTitleSlide: Boolean): String {
        val titleSize = if (isTitleSlide) 4000 else 2800
        val titleY = if (isTitleSlide) 2000000 else 450000
        val bodyY = if (isTitleSlide) 3500000 else 1550000

        val bodyParas = StringBuilder()
        if (!slide.subtitle.isNullOrBlank()) {
            bodyParas.append("""<a:p><a:r><a:rPr lang="es-MX" sz="2200" i="1"/><a:t>${escapeXml(slide.subtitle)}</a:t></a:r></a:p>""")
        }
        if (slide.body.isNotBlank()) {
            for (line in slide.body.lines()) {
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    bodyParas.append("""<a:p><a:r><a:rPr lang="es-MX" sz="1800"/><a:t>${escapeXml(trimmed)}</a:t></a:r></a:p>""")
                }
            }
        }
        for (bullet in slide.bullets) {
            val trimmed = bullet.trim()
            if (trimmed.isNotEmpty()) {
                bodyParas.append("""<a:p><a:pPr marL="342900" indent="-228600"><a:buChar char="•"/></a:pPr><a:r><a:rPr lang="es-MX" sz="1800"/><a:t>${escapeXml(trimmed)}</a:t></a:r></a:p>""")
            }
        }
        if (bodyParas.isEmpty()) {
            bodyParas.append("""<a:p><a:endParaRPr lang="es-MX"/></a:p>""")
        }

        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Title"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr><a:xfrm><a:off x="685800" y="$titleY"/><a:ext cx="10820400" cy="950000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
        <p:txBody><a:bodyPr wrap="square"/><a:lstStyle/><a:p><a:r><a:rPr lang="es-MX" sz="$titleSize" b="1"><a:solidFill><a:srgbClr val="1B365D"/></a:solidFill></a:rPr><a:t>${escapeXml(slide.title)}</a:t></a:r></a:p></p:txBody>
      </p:sp>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="3" name="Content"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>
        <p:spPr><a:xfrm><a:off x="685800" y="$bodyY"/><a:ext cx="10820400" cy="4800000"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>
        <p:txBody><a:bodyPr wrap="square"/><a:lstStyle/>$bodyParas</p:txBody>
      </p:sp>
    </p:spTree>
  </p:cSld>
</p:sld>"""
    }

    private fun buildSlideRelsXml(
        slideNum: Int,
        hasNotes: Boolean,
        layoutTarget: String = "../slideLayouts/slideLayout1.xml"
    ): String {
        val notesRel = if (hasNotes) {
            """  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/notesSlide" Target="../notesSlides/notesSlide$slideNum.xml"/>"""
        } else ""
        return """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="$layoutTarget"/>
$notesRel
</Relationships>"""
    }

    private fun buildNotesSlideXml(notesText: String): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:notes xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld>
    <p:spTree>
      <p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>
      <p:grpSpPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="0" cy="0"/><a:chOff x="0" y="0"/><a:chExt cx="0" cy="0"/></a:xfrm></p:grpSpPr>
      <p:sp>
        <p:nvSpPr><p:cNvPr id="2" name="Notes"/><p:cNvSpPr/><p:nvPr><p:ph type="body" idx="1"/></p:nvPr></p:nvSpPr>
        <p:spPr/>
        <p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr lang="es-MX" sz="1200"/><a:t>${escapeXml(notesText)}</a:t></a:r></a:p></p:txBody>
      </p:sp>
    </p:spTree>
  </p:cSld>
</p:notes>"""

    private fun buildNotesSlideRelsXml(slideNum: Int): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide" Target="../slides/slide$slideNum.xml"/>
</Relationships>"""

    private fun buildSlideMasterXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldMaster xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">
  <p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill><a:effectLst/></p:bgPr></p:bg><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld>
  <p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>
  <p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst>
</p:sldMaster>"""

    private fun buildSlideMasterRelsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout" Target="../slideLayouts/slideLayout1.xml"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme" Target="../theme/theme1.xml"/>
</Relationships>"""

    private fun buildSlideLayoutXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sldLayout xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" type="blank">
  <p:cSld name="Blank"><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree></p:cSld>
</p:sldLayout>"""

    private fun buildSlideLayoutRelsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster" Target="../slideMasters/slideMaster1.xml"/>
</Relationships>"""

    private fun buildPptxThemeXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<a:theme xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" name="NoriTheme">
  <a:themeElements>
    <a:clrScheme name="Nori">
      <a:dk1><a:srgbClr val="1F2937"/></a:dk1>
      <a:lt1><a:srgbClr val="FFFFFF"/></a:lt1>
      <a:dk2><a:srgbClr val="1B365D"/></a:dk2>
      <a:lt2><a:srgbClr val="F3F4F6"/></a:lt2>
      <a:accent1><a:srgbClr val="1B365D"/></a:accent1>
      <a:accent2><a:srgbClr val="4A777A"/></a:accent2>
      <a:accent3><a:srgbClr val="D97706"/></a:accent3>
      <a:accent4><a:srgbClr val="C894AC"/></a:accent4>
      <a:accent5><a:srgbClr val="2563EB"/></a:accent5>
      <a:accent6><a:srgbClr val="16A34A"/></a:accent6>
      <a:hlink><a:srgbClr val="2563EB"/></a:hlink>
      <a:folHlink><a:srgbClr val="7C3AED"/></a:folHlink>
    </a:clrScheme>
    <a:fontScheme name="NoriFonts">
      <a:majorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:majorFont>
      <a:minorFont><a:latin typeface="Calibri"/><a:ea typeface=""/><a:cs typeface=""/></a:minorFont>
    </a:fontScheme>
    <a:fmtScheme name="NoriFmt">
      <a:fillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:fillStyleLst>
      <a:lnStyleLst><a:ln w="9525"><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:ln></a:lnStyleLst>
      <a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst>
      <a:bgFillStyleLst><a:solidFill><a:schemeClr val="phClr"/></a:solidFill></a:bgFillStyleLst>
    </a:fmtScheme>
  </a:themeElements>
</a:theme>"""

    // =========================================================================
    // Helpers comunes OOXML / ZIP
    // =========================================================================

    private fun buildRootRels(officeDocumentTarget: String): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="$officeDocumentTarget"/>
  <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
</Relationships>"""

    private fun buildCorePropsXml(title: String, isoNow: String): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">
  <dc:title>${escapeXml(title)}</dc:title>
  <dc:creator>Experimento Nori</dc:creator>
  <dcterms:created xsi:type="dcterms:W3CDTF">$isoNow</dcterms:created>
  <dcterms:modified xsi:type="dcterms:W3CDTF">$isoNow</dcterms:modified>
</cp:coreProperties>"""

    private fun buildDocxAppPropsXml(): String = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Properties xmlns="http://schemas.openxmlformats.org/officeDocument/2006/extended-properties">
  <Application>Experimento Nori Mobile Document Studio</Application>
</Properties>"""

    private fun putUtf8Entry(zos: ZipOutputStream, name: String, content: String) {
        putRawEntry(zos, name, content.toByteArray(Charsets.UTF_8))
    }

    private fun putRawEntry(zos: ZipOutputStream, name: String, bytes: ByteArray) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(bytes)
        zos.closeEntry()
    }

    private fun currentIsoTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
