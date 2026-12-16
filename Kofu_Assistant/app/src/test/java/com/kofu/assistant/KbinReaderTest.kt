package com.kofu.assistant

import com.kofu.assistant.data.rag.KbinException
import com.kofu.assistant.data.rag.KbinReader
import com.kofu.assistant.docs.TemplateCenterRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class KbinReaderTest {

    private fun resolveAsset(relPath: String): File {
        val candidates = listOf(
            File("src/main/assets/$relPath"),
            File("app/src/main/assets/$relPath")
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Asset not found: $relPath (checked ${candidates.map { it.absolutePath }})")
    }

    @Test
    fun `roundtrips KBIN v1 encode and decode with CRC32 validation`() {
        val sampleJson = """{"title":"Experimento Nori","items":[1,2,3]}""".toByteArray(Charsets.UTF_8)
        val encoded = KbinReader.encode(KbinReader.KBIN_KIND_JSON, sampleJson)

        val expectedCrc = KbinReader.computeCrc32(sampleJson)
        assertEquals(expectedCrc, KbinReader.readHeaderCrc32(encoded))

        val (decodedCrc, decodedJson) = KbinReader.decodeJsonString(encoded)
        assertEquals(expectedCrc, decodedCrc)
        assertEquals(String(sampleJson, Charsets.UTF_8), decodedJson)
    }

    @Test
    fun `rejects invalid magic, corrupted CRC32, and unexpected kind`() {
        val payload = "hola nori".toByteArray(Charsets.UTF_8)
        val encoded = KbinReader.encode(KbinReader.KBIN_KIND_TEXT, payload)

        // Corrupt magic
        val badMagic = encoded.copyOf()
        badMagic[0] = 'X'.code.toByte()
        try {
            KbinReader.decode(badMagic)
            fail("Expected InvalidMagic")
        } catch (_: KbinException.InvalidMagic) {
            // expected
        }

        // Corrupt CRC32 header field (bytes 10..13)
        val badCrc = encoded.copyOf()
        badCrc[10] = (badCrc[10].toInt() xor 0xFF).toByte()
        try {
            KbinReader.decode(badCrc)
            fail("Expected CrcMismatch")
        } catch (_: KbinException.CrcMismatch) {
            // expected
        }

        // Wrong expected kind
        try {
            KbinReader.decode(encoded, expectedKind = KbinReader.KBIN_KIND_JSON)
            fail("Expected UnexpectedKind")
        } catch (_: KbinException.UnexpectedKind) {
            // expected
        }

        // Truncated header
        try {
            KbinReader.decode(byteArrayOf('K'.code.toByte(), 'B'.code.toByte()))
            fail("Expected TruncatedHeader")
        } catch (_: KbinException.TruncatedHeader) {
            // expected
        }
    }

    @Test
    fun `decodes real bundled nori_pure_knowledge_rag_kbin with 2828 pure knowledge docs`() {
        val file = resolveAsset("rag/nori_pure_knowledge_rag.kbin")
        val raw = file.readBytes()
        val headerCrc = KbinReader.readHeaderCrc32(raw)
        val index = KbinReader.decodeRagIndex(raw)

        assertEquals(headerCrc, index.crc32)
        assertEquals("Bundled pure knowledge KBIN RAG must contain 2828 docs", 2828, index.docs.size)
        assertTrue("Inverted index must contain > 10,000 terms", index.terms.size > 10_000)
        assertTrue("Average document length must be positive", index.avgdl > 0f)
        assertTrue(index.docs.all { it.title.isNotBlank() && it.text.isNotBlank() })
        assertTrue(
            "Pure knowledge corpus must contain zero chat template tags",
            index.docs.none { it.text.contains("<start_of_turn>") || it.text.contains("<|im_start|>") }
        )
    }

    @Test
    fun `decodes real bundled style_guides_kbin and templates_catalog_kbin`() {
        val guidesFile = resolveAsset("rag/style_guides.kbin")
        val guides = TemplateCenterRepository.parseStyleGuidesKbin(guidesFile.readBytes())
        assertEquals("Expected 12 style guides", 12, guides.size)
        assertTrue("APA 7 style guide must be present", guides.any { it.id == "apa7" })

        val catalogFile = resolveAsset("templates/templates_catalog.kbin")
        val packages = TemplateCenterRepository.parseTemplatesCatalogKbin(catalogFile.readBytes())
        assertEquals("Expected 11 template packages", 11, packages.size)
        assertTrue(
            "Bundled Plantillas APA 7.zip must be marked isBundled",
            packages.any { it.isBundled && it.filename == TemplateCenterRepository.BUNDLED_APA7_FILENAME }
        )
    }
}
