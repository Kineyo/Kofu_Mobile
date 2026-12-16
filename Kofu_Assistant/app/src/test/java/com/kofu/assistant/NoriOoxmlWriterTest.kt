package com.kofu.assistant

import com.kofu.assistant.data.rag.IngestOutcome
import com.kofu.assistant.data.rag.NoriFileIngest
import com.kofu.assistant.data.rag.NoriZipGuard
import com.kofu.assistant.data.rag.UnsafeArchiveException
import com.kofu.assistant.docs.DocxAbstract
import com.kofu.assistant.docs.DocxBlock
import com.kofu.assistant.docs.DocxBlockKind
import com.kofu.assistant.docs.DocxCoverPage
import com.kofu.assistant.docs.DocxSnapshot
import com.kofu.assistant.docs.NoriDocumentSnapshot
import com.kofu.assistant.docs.NoriOoxmlWriter
import com.kofu.assistant.docs.PptxSlide
import com.kofu.assistant.docs.PptxSnapshot
import com.kofu.assistant.docs.SnapshotHistoryStack
import com.kofu.assistant.docs.XlsxSheet
import com.kofu.assistant.docs.XlsxSnapshot
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory

class NoriOoxmlWriterTest {

    private fun readAllZipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val map = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                map[entry.name] = zis.readBytes()
                zis.closeEntry()
            }
        }
        return map
    }

    private fun assertAllXmlEntriesWellFormed(entries: Map<String, ByteArray>) {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        for ((name, raw) in entries) {
            if (name.endsWith(".xml") || name.endsWith(".rels")) {
                val xml = String(raw, Charsets.UTF_8)
                try {
                    dbf.newDocumentBuilder().parse(InputSource(StringReader(xml)))
                } catch (e: Exception) {
                    fail("Malformed XML in entry '$name': ${e.message}\n$xml")
                }
            }
        }
    }

    @Test
    fun `generates valid APA 7 docx with strict XML escaping and roundtrips ingest`() {
        val doc = DocxSnapshot(
            title = "IA Edge & Sistemas <Off-line>",
            coverPage = DocxCoverPage(
                runningHead = "IA EDGE EN ANDROID",
                title = "IA Edge & Sistemas <Off-line>",
                authors = listOf("Nori Researcher"),
                affiliation = "Laboratorio Edge AI",
                date = "2026-12-15"
            ),
            abstractSection = DocxAbstract(
                text = "Resumen técnico sobre inferencia móvil con LiteRT-LM y llama.cpp.",
                keywords = listOf("Edge AI", "APA 7", "Adreno")
            ),
            blocks = listOf(
                DocxBlock(id = "block_0", kind = DocxBlockKind.HEADING, level = 1, text = "Introducción"),
                DocxBlock(id = "block_1", kind = DocxBlockKind.PARAGRAPH, text = "El valor a < b & c > d se preserva sin romper XML."),
                DocxBlock(id = "block_2", kind = DocxBlockKind.QUOTE, text = "Cita en bloque con sangría izquierda de 1.27 cm según APA 7."),
                DocxBlock(id = "block_3", kind = DocxBlockKind.BULLETS, items = listOf("Punto 1", "Punto 2")),
                DocxBlock(
                    id = "block_4",
                    kind = DocxBlockKind.TABLE,
                    tableNumber = "Tabla 1",
                    text = "Comparativa de motores",
                    headers = listOf("Motor", "Latencia"),
                    rows = listOf(listOf("LiteRT GPU", "2.1 s"), listOf("LoRA GGUF", "35 ms")),
                    tableNote = "Medido en Snapdragon 8 Gen 2."
                )
            ),
            referencesApa7 = listOf(
                "Zapata, M. (2025). Edge Computing.",
                "Alvarez, A. (2024). Modelos cuantizados."
            )
        )

        val docxBytes = NoriOoxmlWriter.writeDocxToBytes(doc)
        val entries = readAllZipEntries(docxBytes)
        assertTrue(entries.containsKey("[Content_Types].xml"))
        assertTrue(entries.containsKey("word/document.xml"))
        assertTrue(entries.containsKey("word/styles.xml"))
        assertAllXmlEntriesWellFormed(entries)

        val docXml = String(entries["word/document.xml"]!!, Charsets.UTF_8)
        assertTrue("APA 7 margins 1440 twips", docXml.contains("""w:top="1440""""))
        assertTrue("APA 7 double spacing 480", docXml.contains("""w:line="480""""))
        assertTrue("APA 7 1.27cm indent 720 twips", docXml.contains("""w:firstLine="720""""))
        assertTrue("Times New Roman font", docXml.contains("Times New Roman"))
        assertTrue("Strict XML escaping", docXml.contains("a &lt; b &amp; c &gt; d"))
        assertTrue(
            "References sorted alphabetically (Alvarez before Zapata)",
            docXml.indexOf("Alvarez, A.") < docXml.indexOf("Zapata, M.")
        )

        // Verify NoriFileIngest can ingest our generated .docx cleanly
        val ingest = NoriFileIngest.ingestBytes("ensayo.docx", docxBytes)
        assertTrue("Generated .docx must ingest cleanly", ingest is IngestOutcome.Success)
        assertTrue((ingest as IngestOutcome.Success).extractedText.contains("Comparativa de motores"))
    }

    @Test
    fun `converts real bundled APA 7 dotx template to valid docx rewriting Content_Types`() {
        val zipCandidates = listOf(
            File("src/main/assets/templates/Plantillas APA 7.zip"),
            File("app/src/main/assets/templates/Plantillas APA 7.zip")
        )
        val bundle = zipCandidates.first { it.exists() }
        val bundleEntries = NoriZipGuard.validateAndReadEntries(bundle.readBytes())
        val dotxBytes = bundleEntries["word/APA7_Ensayo_Academico.dotx"]
        assertNotNull("Expected bundled APA7_Ensayo_Academico.dotx", dotxBytes)

        val snapshot = DocxSnapshot(
            title = "Ensayo desde Plantilla DOTX",
            blocks = listOf(
                DocxBlock(id = "block_0", kind = DocxBlockKind.HEADING, level = 1, text = "Desarrollo"),
                DocxBlock(id = "block_1", kind = DocxBlockKind.PARAGRAPH, text = "Contenido inyectado sobre la plantilla oficial APA 7.")
            )
        )

        val docxBytes = NoriOoxmlWriter.writeDocxFromTemplateToBytes(snapshot, dotxBytes!!)
        val outEntries = readAllZipEntries(docxBytes)
        assertAllXmlEntriesWellFormed(outEntries)

        val ctXml = String(outEntries["[Content_Types].xml"]!!, Charsets.UTF_8)
        assertTrue(ctXml.contains("wordprocessingml.document.main+xml"))
        assertFalse(ctXml.contains("wordprocessingml.template.main+xml"))
        assertTrue("styles.xml preserved from .dotx", outEntries.containsKey("word/styles.xml"))
        assertTrue(
            "Generated body injected",
            String(outEntries["word/document.xml"]!!, Charsets.UTF_8).contains("Contenido inyectado")
        )
    }

    @Test
    fun `generates valid xlsx with real formulas, sheet name at most 31 chars, freeze panes, and Fuentes_APA7`() {
        val workbook = XlsxSnapshot(
            title = "Presupuesto Nori",
            sheets = listOf(
                XlsxSheet(
                    id = "sheet_0",
                    name = "NombreDeHojaExtremadamenteLargoQueSuperaTreintaYUnCaracteres:2026",
                    headers = listOf("Concepto", "Costo"),
                    rows = listOf(
                        listOf("Hardware", 1200.5),
                        listOf("Energía", 350.0),
                        listOf("Total", "=SUM(B2:B3)")
                    ),
                    freezePanes = "A2"
                )
            ),
            referencesApa7 = listOf("Banco Mundial. (2025). Costos energéticos.")
        )

        val xlsxBytes = NoriOoxmlWriter.writeXlsxToBytes(workbook)
        val entries = readAllZipEntries(xlsxBytes)
        assertAllXmlEntriesWellFormed(entries)

        val wbXml = String(entries["xl/workbook.xml"]!!, Charsets.UTF_8)
        assertTrue("Fuentes_APA7 sheet must be added", wbXml.contains("Fuentes_APA7"))
        val nameRegex = Regex("""name="([^"]+)"""")
        for (m in nameRegex.findAll(wbXml)) {
            assertTrue("Sheet name must be <= 31 chars: ${m.groupValues[1]}", m.groupValues[1].length <= 31)
        }

        val sheet1Xml = String(entries["xl/worksheets/sheet1.xml"]!!, Charsets.UTF_8)
        assertTrue("Real formula tag <f>SUM(B2:B3)</f> expected", sheet1Xml.contains("<f>SUM(B2:B3)</f>"))
        assertTrue("Freeze panes expected", sheet1Xml.contains("""state="frozen""""))
    }

    @Test
    fun `generates valid 16_9 pptx with bullets and notesSlide`() {
        val deck = PptxSnapshot(
            title = "Defensa Nori",
            slides = listOf(
                PptxSlide(
                    id = "slide_0",
                    index = 0,
                    title = "Arquitectura Hot-Swap",
                    subtitle = "Experimento Nori v3",
                    notes = "Presentar objetivos y métricas de Adreno GPU."
                ),
                PptxSlide(
                    id = "slide_1",
                    index = 1,
                    title = "Resultados",
                    bullets = listOf("35-55 tok/s sostenidos", "< 50 ms LoRA hot-swap"),
                    notes = null
                )
            )
        )

        val pptxBytes = NoriOoxmlWriter.writePptxToBytes(deck)
        val entries = readAllZipEntries(pptxBytes)
        assertAllXmlEntriesWellFormed(entries)

        val presXml = String(entries["ppt/presentation.xml"]!!, Charsets.UTF_8)
        assertTrue("16:9 widescreen sldSz required", presXml.contains("""cx="12192000" cy="6858000" type="screen16x9""""))
        assertTrue(entries.containsKey("ppt/notesSlides/notesSlide1.xml"))
        assertFalse("Slide 2 has no notes so notesSlide2.xml should not be created", entries.containsKey("ppt/notesSlides/notesSlide2.xml"))
        val ctXml = String(entries["[Content_Types].xml"]!!, Charsets.UTF_8)
        assertFalse(
            "Content_Types must not contain dangling Override for absent notesSlide2.xml",
            ctXml.contains("/ppt/notesSlides/notesSlide2.xml")
        )
    }

    @Test
    fun `applyTargetPatch modifies ONLY targetId without altering siblings and supports Undo`() {
        val initial = NoriDocumentSnapshot.Docx(
            DocxSnapshot(
                title = "Estudio Nori",
                blocks = listOf(
                    DocxBlock(id = "block_0", kind = DocxBlockKind.HEADING, level = 1, text = "Sección 1"),
                    DocxBlock(id = "block_1", kind = DocxBlockKind.PARAGRAPH, text = "Texto original A"),
                    DocxBlock(id = "block_2", kind = DocxBlockKind.PARAGRAPH, text = "Texto original B")
                )
            )
        ).ensureIds()

        val history = SnapshotHistoryStack(initial)
        val patched = initial.applyTargetPatch(
            targetId = "block_1",
            patch = JSONObject().put("text", "Texto reescrito en formato APA 7.")
        )
        history.push(patched)

        val patchedDoc = (history.current as NoriDocumentSnapshot.Docx).doc
        assertEquals("Sección 1", patchedDoc.blocks[0].text)
        assertEquals("Texto reescrito en formato APA 7.", patchedDoc.blocks[1].text)
        assertEquals("Texto original B", patchedDoc.blocks[2].text)

        assertTrue(history.canUndo)
        val undone = history.undo() as NoriDocumentSnapshot.Docx
        assertEquals("Texto original A", undone.doc.blocks[1].text)
    }

    @Test
    fun `anti-ZIP-bomb guard rejects path traversal, excessive entries, and deferred PDF ingest`() {
        // 1. Zip Slip traversal ("../evil.txt")
        val slipBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("../evil.txt"))
                zos.write("pwn".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        try {
            NoriZipGuard.validateAndReadEntries(slipBytes)
            fail("Expected UnsafeArchiveException for path traversal")
        } catch (_: UnsafeArchiveException) {
            // expected
        }

        // 2. Backslash & absolute path & NUL
        for (badPath in listOf("/etc/passwd", "word\\document.xml", "bad\u0000name.xml")) {
            try {
                NoriZipGuard.validateEntryPath(badPath)
                fail("Expected UnsafeArchiveException for '$badPath'")
            } catch (_: UnsafeArchiveException) {
                // expected
            }
        }

        // 3. > 1000 ZIP entries
        val manyEntriesBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                for (i in 0..1005) {
                    zos.putNextEntry(ZipEntry("f_$i.txt"))
                    zos.write(byteArrayOf(65))
                    zos.closeEntry()
                }
            }
        }.toByteArray()
        try {
            NoriZipGuard.validateAndReadEntries(manyEntriesBytes)
            fail("Expected UnsafeArchiveException for > 1000 entries")
        } catch (_: UnsafeArchiveException) {
            // expected
        }

        // 4. Deferred PDF ingest (Decision 11.2 = 0 external deps)
        val pdfOutcome = NoriFileIngest.ingestBytes("articulo.pdf", "%PDF-1.7".toByteArray())
        assertTrue(pdfOutcome is IngestOutcome.UnsupportedDeferred)
        assertEquals("PDF_INGEST_DEFERRED", (pdfOutcome as IngestOutcome.UnsupportedDeferred).code)
    }
}
