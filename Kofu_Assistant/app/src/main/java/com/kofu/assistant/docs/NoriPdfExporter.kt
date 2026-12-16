package com.kofu.assistant.docs

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import java.io.File
import java.io.FileOutputStream

/**
 * Exportador nativo Android a `.pdf` (usando `android.graphics.pdf.PdfDocument` y `PrintDocumentAdapter`,
 * 0 dependencias externas), además de ayudantes de exportación a `.md` y `.json`.
 */
object NoriPdfExporter {

    private const val LETTER_WIDTH_PT = 612
    private const val LETTER_HEIGHT_PT = 792
    private const val MARGIN_PT = 72f // 1 pulgada = 2.54 cm (APA 7)

    private const val SLIDE_WIDTH_PT = 792
    private const val SLIDE_HEIGHT_PT = 445 // 16:9

    private const val SHEET_WIDTH_PT = 792
    private const val SHEET_HEIGHT_PT = 612

    /**
     * Renderiza un [NoriDocumentSnapshot] directamente a un archivo `.pdf` usando `PdfDocument` nativo.
     */
    fun exportToPdf(snapshot: NoriDocumentSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        val pdf = buildPdfDocument(snapshot)
        try {
            FileOutputStream(outputFile).use { fos ->
                pdf.writeTo(fos)
            }
        } finally {
            pdf.close()
        }
        return outputFile
    }

    /**
     * Crea un [PrintDocumentAdapter] nativo de Android para imprimir o "Guardar como PDF" desde el sistema.
     */
    fun createPrintDocumentAdapter(
        snapshot: NoriDocumentSnapshot,
        documentName: String = "${sanitizeFilename(snapshot.title)}.pdf"
    ): PrintDocumentAdapter {
        return object : PrintDocumentAdapter() {
            private var totalPages = 1

            override fun onLayout(
                oldAttributes: PrintAttributes?,
                newAttributes: PrintAttributes,
                cancellationSignal: CancellationSignal?,
                callback: LayoutResultCallback,
                extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onLayoutCancelled()
                    return
                }
                totalPages = snapshot.estimatedPageCount().coerceAtLeast(1)
                val info = PrintDocumentInfo.Builder(documentName)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .setPageCount(totalPages)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>,
                destination: ParcelFileDescriptor,
                cancellationSignal: CancellationSignal?,
                callback: WriteResultCallback
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onWriteCancelled()
                    return
                }
                val pdf = buildPdfDocument(snapshot)
                try {
                    FileOutputStream(destination.fileDescriptor).use { fos ->
                        pdf.writeTo(fos)
                    }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (e: Exception) {
                    callback.onWriteFailed(e.message)
                } finally {
                    pdf.close()
                }
            }
        }
    }

    /**
     * Abre el diálogo nativo de impresión/PDF de Android.
     */
    fun launchSystemPrint(context: Context, snapshot: NoriDocumentSnapshot): Boolean {
        val printManager = context.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return false
        val jobName = "Nori - ${snapshot.title.take(40)}"
        val adapter = createPrintDocumentAdapter(snapshot, "${sanitizeFilename(snapshot.title)}.pdf")
        printManager.print(jobName, adapter, PrintAttributes.Builder().build())
        return true
    }

    /**
     * Exporta el snapshot a Markdown estructurado (`.md`).
     */
    fun exportToMarkdown(snapshot: NoriDocumentSnapshot): String {
        val sb = StringBuilder()
        when (snapshot) {
            is NoriDocumentSnapshot.Docx -> {
                val doc = snapshot.doc
                sb.append("# ").append(doc.title).append("\n\n")
                doc.coverPage?.let { cp ->
                    if (cp.authors.isNotEmpty()) sb.append("**Autores:** ").append(cp.authors.joinToString(", ")).append("\n")
                    if (cp.affiliation.isNotBlank()) sb.append("**Afiliación:** ").append(cp.affiliation).append("\n")
                    if (cp.date.isNotBlank()) sb.append("**Fecha:** ").append(cp.date).append("\n")
                    sb.append("\n")
                }
                doc.abstractSection?.let { abs ->
                    if (abs.text.isNotBlank()) {
                        sb.append("## Resumen\n\n").append(abs.text).append("\n\n")
                        if (abs.keywords.isNotEmpty()) {
                            sb.append("*Palabras clave:* ").append(abs.keywords.joinToString(", ")).append("\n\n")
                        }
                    }
                }
                for (b in doc.blocks) {
                    when (b.kind) {
                        DocxBlockKind.DOCUMENT_TITLE -> sb.append("# ").append(b.text.orEmpty()).append("\n\n")
                        DocxBlockKind.DOCUMENT_SUBTITLE -> sb.append("*").append(b.text.orEmpty()).append("*\n\n")
                        DocxBlockKind.HEADING -> {
                            val hashes = "#".repeat((b.level ?: 1).coerceIn(1, 5))
                            sb.append(hashes).append(' ').append(b.text.orEmpty()).append("\n\n")
                        }
                        DocxBlockKind.PARAGRAPH -> sb.append(b.text.orEmpty()).append("\n\n")
                        DocxBlockKind.QUOTE -> sb.append("> ").append(b.text.orEmpty()).append("\n\n")
                        DocxBlockKind.BULLETS -> {
                            b.items.orEmpty().forEach { sb.append("- ").append(it).append("\n") }
                            sb.append("\n")
                        }
                        DocxBlockKind.NUMBERED_LIST -> {
                            b.items.orEmpty().forEachIndexed { idx, it -> sb.append("${idx + 1}. ").append(it).append("\n") }
                            sb.append("\n")
                        }
                        DocxBlockKind.CODE -> sb.append("```\n").append(b.text.orEmpty()).append("\n```\n\n")
                        DocxBlockKind.TABLE -> {
                            if (!b.tableNumber.isNullOrBlank()) sb.append("**").append(b.tableNumber).append("**\n")
                            if (!b.text.isNullOrBlank()) sb.append("*").append(b.text).append("*\n\n")
                            val rows = buildList {
                                b.headers?.takeIf { it.isNotEmpty() }?.let { add(it) }
                                b.rows?.let { addAll(it) }
                            }
                            if (rows.isNotEmpty()) {
                                val header = rows.first()
                                sb.append("| ").append(header.joinToString(" | ")).append(" |\n")
                                sb.append("| ").append(header.joinToString(" | ") { "---" }).append(" |\n")
                                rows.drop(1).forEach { r ->
                                    sb.append("| ").append(r.joinToString(" | ")).append(" |\n")
                                }
                                sb.append("\n")
                            }
                            if (!b.tableNote.isNullOrBlank()) sb.append("*").append(b.tableNote).append("*\n\n")
                        }
                        DocxBlockKind.IMAGE -> sb.append("![${b.caption ?: "Figura"}](${b.imagePath.orEmpty()})\n\n")
                    }
                }
                val refs = NoriDocumentSnapshot.deduplicateAndSortApa7References(doc.referencesApa7)
                if (refs.isNotEmpty()) {
                    sb.append("## Referencias\n\n")
                    refs.forEach { sb.append("- ").append(it).append("\n") }
                }
            }
            is NoriDocumentSnapshot.Pptx -> {
                sb.append("# ").append(snapshot.deck.title).append("\n\n")
                snapshot.deck.slides.forEachIndexed { idx, s ->
                    sb.append("---\n\n## Diapositiva ${idx + 1}: ").append(s.title).append("\n\n")
                    if (!s.subtitle.isNullOrBlank()) sb.append("*").append(s.subtitle).append("*\n\n")
                    if (s.body.isNotBlank()) sb.append(s.body).append("\n\n")
                    s.bullets.forEach { sb.append("- ").append(it).append("\n") }
                    if (s.bullets.isNotEmpty()) sb.append("\n")
                    if (!s.notes.isNullOrBlank()) sb.append("> Notas del orador: ").append(s.notes).append("\n\n")
                }
            }
            is NoriDocumentSnapshot.Xlsx -> {
                sb.append("# ").append(snapshot.workbook.title).append("\n\n")
                for (sh in snapshot.workbook.sheets) {
                    sb.append("## ").append(sh.name).append("\n\n")
                    if (sh.headers.isNotEmpty()) {
                        sb.append("| ").append(sh.headers.joinToString(" | ")).append(" |\n")
                        sb.append("| ").append(sh.headers.joinToString(" | ") { "---" }).append(" |\n")
                    }
                    sh.rows.forEach { r ->
                        sb.append("| ").append(r.joinToString(" | ") { it?.toString() ?: "" }).append(" |\n")
                    }
                    sb.append("\n")
                }
            }
        }
        return sb.toString().trim() + "\n"
    }

    fun writeMarkdown(snapshot: NoriDocumentSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(exportToMarkdown(snapshot), Charsets.UTF_8)
        return outputFile
    }

    /**
     * Exporta el snapshot completo a JSON formateado (`.json`).
     */
    fun exportToJson(snapshot: NoriDocumentSnapshot): String = snapshot.ensureIds().toJson().toString(2)

    fun writeJson(snapshot: NoriDocumentSnapshot, outputFile: File): File {
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(exportToJson(snapshot), Charsets.UTF_8)
        return outputFile
    }

    // =========================================================================
    // Renderizado interno PdfDocument (APA 7 Word, Slides 16:9, Hojas Excel)
    // =========================================================================

    private fun buildPdfDocument(snapshot: NoriDocumentSnapshot): PdfDocument {
        val pdf = PdfDocument()
        when (snapshot) {
            is NoriDocumentSnapshot.Docx -> renderDocxPdf(pdf, snapshot.doc)
            is NoriDocumentSnapshot.Pptx -> renderPptxPdf(pdf, snapshot.deck)
            is NoriDocumentSnapshot.Xlsx -> renderXlsxPdf(pdf, snapshot.workbook)
        }
        return pdf
    }

    private fun renderDocxPdf(pdf: PdfDocument, doc: DocxSnapshot) {
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 11.5f
            typeface = Typeface.SERIF
        }
        val boldPaint = Paint(bodyPaint).apply {
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
        }
        val italicPaint = Paint(bodyPaint).apply {
            typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
        }
        val boldItalicPaint = Paint(bodyPaint).apply {
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC)
        }
        val codePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 41, 59)
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
        }
        val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.DKGRAY
            textSize = 9.5f
            typeface = Typeface.SERIF
        }
        val linePaint = Paint().apply {
            color = Color.BLACK
            strokeWidth = 0.8f
        }

        val runningHead = (doc.coverPage?.runningHead?.takeIf { it.isNotBlank() } ?: doc.title.take(45)).uppercase()
        val maxContentWidth = LETTER_WIDTH_PT - 2f * MARGIN_PT
        val maxY = LETTER_HEIGHT_PT - MARGIN_PT
        val lineHeight = 22f // Interlineado doble APA 7

        var pageNum = 0
        var currentPage: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var y = MARGIN_PT

        fun startNewPage() {
            currentPage?.let { pdf.finishPage(it) }
            pageNum++
            val info = PdfDocument.PageInfo.Builder(LETTER_WIDTH_PT, LETTER_HEIGHT_PT, pageNum).create()
            currentPage = pdf.startPage(info)
            canvas = currentPage!!.canvas
            // Encabezado APA 7 (running head izquierda, número de página derecha)
            canvas!!.drawText(runningHead, MARGIN_PT, 42f, headerPaint)
            val pText = pageNum.toString()
            canvas!!.drawText(pText, LETTER_WIDTH_PT - MARGIN_PT - headerPaint.measureText(pText), 42f, headerPaint)
            y = MARGIN_PT + 12f
        }

        fun ensureSpace(needed: Float) {
            if (currentPage == null || y + needed > maxY) {
                startNewPage()
            }
        }

        fun drawWrapped(
            text: String,
            paint: Paint,
            leftOffset: Float = 0f,
            firstLineIndent: Float = 0f,
            hangingIndent: Float = 0f,
            centered: Boolean = false,
            stepY: Float = lineHeight
        ) {
            val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (words.isEmpty()) return
            var lineIdx = 0
            val lineBuf = StringBuilder()

            fun flushLine(line: String) {
                ensureSpace(stepY)
                val xIndent = leftOffset + if (lineIdx == 0) firstLineIndent else hangingIndent
                val drawX = if (centered) {
                    val w = paint.measureText(line)
                    MARGIN_PT + ((maxContentWidth - w) / 2f).coerceAtLeast(0f)
                } else {
                    MARGIN_PT + xIndent
                }
                canvas!!.drawText(line, drawX, y, paint)
                y += stepY
                lineIdx++
            }

            for (word in words) {
                val xIndent = leftOffset + if (lineIdx == 0) firstLineIndent else hangingIndent
                val availWidth = (maxContentWidth - xIndent).coerceAtLeast(80f)
                val candidate = if (lineBuf.isEmpty()) word else "$lineBuf $word"
                if (paint.measureText(candidate) <= availWidth) {
                    lineBuf.clear()
                    lineBuf.append(candidate)
                } else {
                    if (lineBuf.isNotEmpty()) {
                        flushLine(lineBuf.toString())
                        lineBuf.clear()
                    }
                    lineBuf.append(word)
                }
            }
            if (lineBuf.isNotEmpty()) flushLine(lineBuf.toString())
        }

        startNewPage()

        // Portada
        val cover = doc.coverPage
        if (cover != null) {
            y = 220f
            drawWrapped(cover.title.ifBlank { doc.title }, boldPaint, centered = true)
            y += lineHeight
            if (cover.authors.isNotEmpty()) drawWrapped(cover.authors.joinToString(", "), bodyPaint, centered = true)
            if (cover.affiliation.isNotBlank()) drawWrapped(cover.affiliation, bodyPaint, centered = true)
            if (cover.courseOrUnit.isNotBlank()) drawWrapped(cover.courseOrUnit, bodyPaint, centered = true)
            if (cover.date.isNotBlank()) drawWrapped(cover.date, bodyPaint, centered = true)
            startNewPage()
        } else if (doc.title.isNotBlank()) {
            drawWrapped(doc.title, boldPaint, centered = true)
            y += 8f
        }

        // Resumen
        doc.abstractSection?.takeIf { it.text.isNotBlank() }?.let { abs ->
            drawWrapped("Resumen", boldPaint, centered = true)
            drawWrapped(abs.text, bodyPaint)
            if (abs.keywords.isNotEmpty()) {
                drawWrapped("Palabras clave: ${abs.keywords.joinToString(", ")}", italicPaint, firstLineIndent = 36f)
            }
            startNewPage()
        }

        // Bloques
        var tableNum = 1
        for (block in doc.blocks) {
            when (block.kind) {
                DocxBlockKind.DOCUMENT_TITLE -> drawWrapped(block.text.orEmpty(), boldPaint, centered = true)
                DocxBlockKind.DOCUMENT_SUBTITLE -> drawWrapped(block.text.orEmpty(), italicPaint, centered = true)
                DocxBlockKind.HEADING -> {
                    val lvl = (block.level ?: 1).coerceIn(1, 5)
                    y += 4f
                    when (lvl) {
                        1 -> drawWrapped(block.text.orEmpty(), boldPaint, centered = true)
                        2 -> drawWrapped(block.text.orEmpty(), boldPaint)
                        3 -> drawWrapped(block.text.orEmpty(), boldItalicPaint)
                        4 -> drawWrapped(block.text.orEmpty(), boldPaint, firstLineIndent = 36f)
                        else -> drawWrapped(block.text.orEmpty(), boldItalicPaint, firstLineIndent = 36f)
                    }
                }
                DocxBlockKind.PARAGRAPH -> drawWrapped(block.text.orEmpty(), bodyPaint, firstLineIndent = 36f)
                DocxBlockKind.QUOTE -> drawWrapped(block.text.orEmpty(), italicPaint, leftOffset = 36f)
                DocxBlockKind.BULLETS -> {
                    block.items.orEmpty().forEach { item ->
                        drawWrapped("• $item", bodyPaint, leftOffset = 24f, hangingIndent = 12f)
                    }
                }
                DocxBlockKind.NUMBERED_LIST -> {
                    block.items.orEmpty().forEachIndexed { i, item ->
                        drawWrapped("${i + 1}. $item", bodyPaint, leftOffset = 24f, hangingIndent = 14f)
                    }
                }
                DocxBlockKind.CODE -> {
                    block.text.orEmpty().lines().forEach { line ->
                        drawWrapped(line, codePaint, leftOffset = 18f, stepY = 14f)
                    }
                    y += 6f
                }
                DocxBlockKind.TABLE -> {
                    val lbl = block.tableNumber?.takeIf { it.isNotBlank() } ?: "Tabla $tableNum"
                    tableNum++
                    drawWrapped(lbl, boldPaint, stepY = 16f)
                    block.text?.takeIf { it.isNotBlank() }?.let { drawWrapped(it, italicPaint, stepY = 16f) }

                    val rows = buildList {
                        block.headers?.takeIf { it.isNotEmpty() }?.let { add(it) }
                        block.rows?.let { addAll(it) }
                    }
                    if (rows.isNotEmpty()) {
                        val cols = rows.maxOf { it.size }.coerceAtLeast(1)
                        val colW = maxContentWidth / cols
                        ensureSpace(24f)
                        canvas!!.drawLine(MARGIN_PT, y - 10f, MARGIN_PT + maxContentWidth, y - 10f, linePaint)
                        rows.forEachIndexed { rIdx, row ->
                            ensureSpace(18f)
                            val paint = if (rIdx == 0) boldPaint else bodyPaint
                            row.forEachIndexed { cIdx, cell ->
                                val x = MARGIN_PT + cIdx * colW + 2f
                                val clipped = clipTextToWidth(cell, paint, colW - 6f)
                                canvas!!.drawText(clipped, x, y, paint)
                            }
                            if (rIdx == 0) {
                                canvas!!.drawLine(MARGIN_PT, y + 4f, MARGIN_PT + maxContentWidth, y + 4f, linePaint)
                            }
                            y += 18f
                        }
                        canvas!!.drawLine(MARGIN_PT, y - 12f, MARGIN_PT + maxContentWidth, y - 12f, linePaint)
                    }
                    block.tableNote?.takeIf { it.isNotBlank() }?.let { note ->
                        val text = if (note.startsWith("Nota.", ignoreCase = true)) note else "Nota. $note"
                        drawWrapped(text, italicPaint, stepY = 16f)
                    }
                    y += 8f
                }
                DocxBlockKind.IMAGE -> {
                    drawWrapped("[Figura: ${block.caption ?: block.text ?: "Imagen"}]", italicPaint, centered = true)
                }
            }
        }

        // Referencias APA 7
        val sortedRefs = NoriDocumentSnapshot.deduplicateAndSortApa7References(doc.referencesApa7)
        if (sortedRefs.isNotEmpty()) {
            startNewPage()
            drawWrapped("Referencias", boldPaint, centered = true)
            for (ref in sortedRefs) {
                drawWrapped(ref, bodyPaint, hangingIndent = 36f)
            }
        }

        currentPage?.let { pdf.finishPage(it) }
    }

    private fun renderPptxPdf(pdf: PdfDocument, deck: PptxSnapshot) {
        val slides = deck.slides.ifEmpty { listOf(PptxSlide(id = "slide_0", title = deck.title)) }
        val bannerPaint = Paint().apply { color = Color.rgb(27, 54, 93) }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 20f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(31, 41, 55)
            textSize = 13f
            typeface = Typeface.SANS_SERIF
        }
        val notesPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(75, 85, 99)
            textSize = 9.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.ITALIC)
        }
        val notesBg = Paint().apply { color = Color.rgb(243, 244, 246) }

        slides.forEachIndexed { idx, slide ->
            val info = PdfDocument.PageInfo.Builder(SLIDE_WIDTH_PT, SLIDE_HEIGHT_PT, idx + 1).create()
            val page = pdf.startPage(info)
            val canvas = page.canvas

            canvas.drawRect(0f, 0f, SLIDE_WIDTH_PT.toFloat(), 66f, bannerPaint)
            canvas.drawText(clipTextToWidth(slide.title, titlePaint, SLIDE_WIDTH_PT - 64f), 32f, 42f, titlePaint)

            var y = 100f
            if (!slide.subtitle.isNullOrBlank()) {
                canvas.drawText(clipTextToWidth(slide.subtitle, notesPaint, SLIDE_WIDTH_PT - 64f), 32f, y, notesPaint)
                y += 24f
            }
            if (slide.body.isNotBlank()) {
                for (line in wrapLines(slide.body, bodyPaint, SLIDE_WIDTH_PT - 64f).take(6)) {
                    canvas.drawText(line, 32f, y, bodyPaint)
                    y += 20f
                }
            }
            for (bullet in slide.bullets) {
                for (line in wrapLines("• $bullet", bodyPaint, SLIDE_WIDTH_PT - 76f)) {
                    if (y > 350f) break
                    canvas.drawText(line, 40f, y, bodyPaint)
                    y += 20f
                }
            }

            if (!slide.notes.isNullOrBlank()) {
                canvas.drawRect(RectF(24f, 368f, SLIDE_WIDTH_PT - 24f, 430f), notesBg)
                var ny = 384f
                for (line in wrapLines("Notas: ${slide.notes}", notesPaint, SLIDE_WIDTH_PT - 64f).take(3)) {
                    canvas.drawText(line, 32f, ny, notesPaint)
                    ny += 14f
                }
            }
            pdf.finishPage(page)
        }
    }

    private fun renderXlsxPdf(pdf: PdfDocument, workbook: XlsxSnapshot) {
        val sheets = workbook.sheets.ifEmpty { listOf(XlsxSheet(id = "sheet_0", name = workbook.title)) }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(30, 58, 95)
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val headerBg = Paint().apply { color = Color.rgb(30, 58, 95) }
        val headerText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 10f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        val cellText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            textSize = 9.5f
            typeface = Typeface.SANS_SERIF
        }
        val borderPaint = Paint().apply {
            color = Color.LTGRAY
            style = Paint.Style.STROKE
            strokeWidth = 0.6f
        }

        var pageNum = 0
        for (sh in sheets) {
            pageNum++
            val info = PdfDocument.PageInfo.Builder(SHEET_WIDTH_PT, SHEET_HEIGHT_PT, pageNum).create()
            val page = pdf.startPage(info)
            val canvas = page.canvas

            canvas.drawText("${workbook.title} — ${sh.name}", 36f, 40f, titlePaint)
            val allRows = buildList {
                if (sh.headers.isNotEmpty()) add(sh.headers)
                sh.rows.forEach { r -> add(r.map { it?.toString() ?: "" }) }
            }
            val cols = (allRows.maxOfOrNull { it.size } ?: 1).coerceAtLeast(1)
            val availW = SHEET_WIDTH_PT - 72f
            val colW = availW / cols
            var y = 60f
            val rowH = 20f

            for ((rIdx, row) in allRows.take(25).withIndex()) {
                val isHeader = rIdx == 0 && sh.headers.isNotEmpty()
                for (c in 0 until cols) {
                    val left = 36f + c * colW
                    val rect = RectF(left, y, left + colW, y + rowH)
                    if (isHeader) canvas.drawRect(rect, headerBg)
                    canvas.drawRect(rect, borderPaint)
                    val paint = if (isHeader) headerText else cellText
                    val text = clipTextToWidth(row.getOrNull(c).orEmpty(), paint, colW - 6f)
                    canvas.drawText(text, left + 3f, y + 13.5f, paint)
                }
                y += rowH
            }
            pdf.finishPage(page)
        }
    }

    private fun wrapLines(text: String, paint: Paint, maxWidth: Float): List<String> {
        val words = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val lines = mutableListOf<String>()
        val cur = StringBuilder()
        for (w in words) {
            val cand = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(cand) <= maxWidth) {
                cur.clear()
                cur.append(cand)
            } else {
                if (cur.isNotEmpty()) lines.add(cur.toString())
                cur.clear()
                cur.append(w)
            }
        }
        if (cur.isNotEmpty()) lines.add(cur.toString())
        return lines
    }

    private fun clipTextToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        var end = text.length
        while (end > 1 && paint.measureText(text.substring(0, end) + "…") > maxWidth) {
            end--
        }
        return text.substring(0, end) + "…"
    }

    private fun sanitizeFilename(raw: String): String {
        return raw.replace(Regex("[^A-Za-z0-9._\\- ]"), "_").trim().ifEmpty { "documento_nori" }
    }
}
