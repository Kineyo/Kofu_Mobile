package com.kofu.assistant

import com.kofu.assistant.engine.ModelFormat
import com.kofu.assistant.engine.ModelHeaderValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ModelHeaderValidatorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `detects LITERTLM magic at offset 0`() {
        val header = byteArrayOf(0x4C, 0x49, 0x54, 0x45, 0x52, 0x54, 0x4C, 0x4D, 0x01, 0x00)
        assertEquals(ModelFormat.LITERTLM, ModelHeaderValidator.detectFormat(header))

        val res = ModelHeaderValidator.validateHeader(header, "nori-gemma3-1b-muda-int4.litertlm")
        assertTrue("LITERTLM header should validate for .litertlm", res.isValid)
        assertEquals(ModelFormat.LITERTLM, res.format)
    }

    @Test
    fun `rejects TFL3 header for litertlm file (Audit 14 regression check)`() {
        val tfl3Header = byteArrayOf(0x18, 0x00, 0x00, 0x00, 0x54, 0x46, 0x4C, 0x33, 0x00, 0x00)
        assertEquals(ModelFormat.TFLITE, ModelHeaderValidator.detectFormat(tfl3Header))

        val resLiteRtLm = ModelHeaderValidator.validateHeader(tfl3Header, "model.litertlm")
        assertFalse(".litertlm must require LITERTLM magic at offset 0, not TFL3", resLiteRtLm.isValid)

        val resTflite = ModelHeaderValidator.validateHeader(tfl3Header, "model.tflite")
        assertTrue(".tflite must accept TFL3 at offset 4", resTflite.isValid)
        assertEquals(ModelFormat.TFLITE, resTflite.format)
    }

    @Test
    fun `detects PK zip magic at offset 0 for task bundles`() {
        val pkHeader = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0x00, 0x00, 0x00)
        assertEquals(ModelFormat.TASK, ModelHeaderValidator.detectFormat(pkHeader))

        val res = ModelHeaderValidator.validateHeader(pkHeader, "gemma-3-1b-it.task")
        assertTrue(".task must accept PK\\x03\\x04 ZIP header", res.isValid)
        assertEquals(ModelFormat.TASK, res.format)
    }

    @Test
    fun `detects GGUF magic at offset 0 for base models and LoRA adapters`() {
        val ggufHeader = byteArrayOf(0x47, 0x47, 0x55, 0x46, 0x03, 0x00, 0x00, 0x00)
        assertEquals(ModelFormat.GGUF, ModelHeaderValidator.detectFormat(ggufHeader))

        val resBase = ModelHeaderValidator.validateHeader(ggufHeader, "gemma-3-1b-it-q4_k_m.gguf")
        assertTrue(resBase.isValid)
        assertEquals(ModelFormat.GGUF, resBase.format)

        val resLora = ModelHeaderValidator.validateHeader(ggufHeader, "nori-muda-lora-f16.gguf")
        assertTrue(resLora.isValid)
        assertEquals(ModelFormat.GGUF, resLora.format)
    }

    @Test
    fun `rejects HTML error page, short headers, and mismatched extensions`() {
        val htmlBytes = "<html>404 Not Found</html>".toByteArray(Charsets.UTF_8)
        assertEquals(ModelFormat.UNKNOWN, ModelHeaderValidator.detectFormat(htmlBytes))
        assertFalse(ModelHeaderValidator.isValidModelHeader(htmlBytes, "model.gguf"))
        assertFalse(ModelHeaderValidator.isValidModelHeader(htmlBytes, "model.litertlm"))
        assertFalse(ModelHeaderValidator.isValidModelHeader(htmlBytes, "model.task"))

        val shortBytes = byteArrayOf(0x47, 0x47, 0x55, 0x46)
        assertFalse("Headers shorter than 8 bytes must fail validation", ModelHeaderValidator.isValidModelHeader(shortBytes, "model.gguf"))

        val ggufBytes = byteArrayOf(0x47, 0x47, 0x55, 0x46, 0x03, 0x00, 0x00, 0x00)
        assertFalse("GGUF bytes must not validate as .litertlm", ModelHeaderValidator.isValidModelHeader(ggufBytes, "fake.litertlm"))
        assertFalse("Unsupported extension must be rejected", ModelHeaderValidator.isValidModelHeader(ggufBytes, "model.exe"))
    }

    @Test
    fun `validateFile checks existence, minimum size, magic, and computeSha256`() {
        val missing = File(tempFolder.root, "missing.litertlm")
        assertFalse(ModelHeaderValidator.validateFile(missing).isValid)

        val tiny = tempFolder.newFile("tiny.gguf")
        tiny.writeBytes(byteArrayOf(0x47, 0x47, 0x55, 0x46, 0x03, 0x00, 0x00, 0x00))
        assertFalse("Files smaller than 16 bytes must be rejected", ModelHeaderValidator.validateFile(tiny).isValid)

        val validLiteRt = tempFolder.newFile("gemma3-1b-it-int4.litertlm")
        val payload = "LITERTLM".toByteArray(Charsets.US_ASCII) + ByteArray(64) { it.toByte() }
        validLiteRt.writeBytes(payload)

        val result = ModelHeaderValidator.validateFile(validLiteRt)
        assertTrue(result.isValid)
        assertEquals(ModelFormat.LITERTLM, result.format)

        val sha = ModelHeaderValidator.computeSha256(validLiteRt)
        assertEquals(64, sha.length)
        assertTrue(sha.all { it in '0'..'9' || it in 'a'..'f' })
    }
}
