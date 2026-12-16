package com.kofu.assistant.data.rag

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Excepciones tipadas para la lectura y validación de contenedores KBIN v1.
 */
sealed class KbinException(message: String, cause: Throwable? = null) : IOException(message, cause) {
    class TruncatedHeader(val actualBytes: Int) :
        KbinException("KBIN data too short ($actualBytes bytes, need at least ${KbinReader.KBIN_HEADER_LEN})")

    class InvalidMagic : KbinException("Invalid KBIN magic header (expected 'KBIN')")

    class UnsupportedVersion(val version: Int) :
        KbinException("Unsupported KBIN version: $version (expected ${KbinReader.KBIN_VERSION})")

    class InvalidKind(val kind: Int) :
        KbinException("Invalid KBIN kind: $kind")

    class UnexpectedKind(val expected: Int, val actual: Int) :
        KbinException("Unexpected KBIN kind: expected $expected, got $actual")

    class PayloadTooLarge(val bytes: Long) :
        KbinException("KBIN uncompressed length $bytes exceeds maximum ${KbinReader.KBIN_MAX_UNCOMPRESSED_BYTES} bytes")

    class LengthMismatch(val expected: Long, val actual: Long) :
        KbinException("KBIN uncompressed length mismatch: header=$expected, actual=$actual")

    class CrcMismatch(val expected: Long, val actual: Long) :
        KbinException(
            "KBIN CRC32 mismatch: expected=0x${expected.toString(16).padStart(8, '0')}, " +
                "actual=0x${actual.toString(16).padStart(8, '0')}"
        )

    class CorruptLayout(detail: String, cause: Throwable? = null) :
        KbinException("KBIN binary layout error: $detail", cause)
}

/**
 * Contenedor KBIN v1 ya validado y descomprimido.
 */
data class KbinContainer(
    val version: Int,
    val kind: Int,
    val crc32: Long,
    val payload: ByteArray
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is KbinContainer) return false
        return version == other.version &&
            kind == other.kind &&
            crc32 == other.crc32 &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = version
        result = 31 * result + kind
        result = 31 * result + crc32.hashCode()
        result = 31 * result + payload.contentHashCode()
        return result
    }
}

enum class KbinRagSourceKind(val code: Int, val label: String) {
    WIKIPEDIA_ES(1, "WIKIPEDIA_ES"),
    ALPACA_ES(2, "ALPACA_ES"),
    USER_ATTACHMENT(3, "USER_ATTACHMENT");

    companion object {
        fun fromCode(code: Int): KbinRagSourceKind = entries.firstOrNull { it.code == code }
            ?: throw KbinException.CorruptLayout("Invalid RagSourceKind byte: $code")
    }
}

data class KbinRagDoc(
    val id: Int,
    val sourceKind: KbinRagSourceKind,
    val docLen: Int,
    val title: String,
    val domain: String,
    val citation: String,
    val text: String
)

data class KbinRagPosting(
    val docId: Int,
    val tf: Int
)

data class KbinRagTermEntry(
    val df: Int,
    val postings: List<KbinRagPosting>
)

data class KbinRagIndex(
    val crc32: Long,
    val docs: List<KbinRagDoc>,
    val avgdl: Float,
    val terms: Map<String, KbinRagTermEntry>
)

/**
 * Lector y codificador exacto del formato binario KBIN v1 de Proyecto_Kofu.
 *
 * Cabecera de 14 bytes (Little-Endian) + payload zlib:
 * - Bytes `0..3`:  "KBIN"
 * - Byte  `4`:     version (`1`)
 * - Byte  `5`:     kind (`1` = RAG index, `2` = JSON, `3` = UTF-8 text)
 * - Bytes `6..9`:  uncompressed_len (`u32` LE)
 * - Bytes `10..13`: crc32 (`u32` LE) del payload descomprimido
 * - Bytes `14..`:  payload comprimido con zlib
 */
object KbinReader {
    val KBIN_MAGIC: ByteArray = byteArrayOf('K'.code.toByte(), 'B'.code.toByte(), 'I'.code.toByte(), 'N'.code.toByte())
    const val KBIN_VERSION: Int = 1
    const val KBIN_HEADER_LEN: Int = 14
    const val KBIN_MAX_UNCOMPRESSED_BYTES: Long = 64L * 1024L * 1024L

    const val KBIN_KIND_RAG_INDEX: Int = 1
    const val KBIN_KIND_JSON: Int = 2
    const val KBIN_KIND_TEXT: Int = 3

    private const val MAX_RAG_DOCS = 500_000
    private const val MAX_RAG_TERMS = 5_000_000

    private val STOPWORDS_ES_EN: Set<String> = setOf(
        "de", "la", "que", "el", "en", "y", "a", "los", "del", "se", "las", "por", "un", "para",
        "con", "no", "una", "su", "al", "lo", "como", "mas", "pero", "sus", "le", "ya", "o", "este",
        "si", "porque", "esta", "entre", "cuando", "muy", "sin", "sobre", "tambien", "me", "hasta",
        "hay", "donde", "quien", "desde", "todo", "nos", "durante", "todos", "uno", "les", "ni",
        "contra", "otros", "ese", "eso", "ante", "ellos", "esto", "mi", "antes", "algunos", "unos",
        "yo", "otro", "otras", "otra", "tanto", "esa", "estos", "mucho", "quienes", "nada", "muchos",
        "cual", "poco", "ella", "estar", "estas", "algunas", "algo", "nosotros", "the", "and", "for",
        "that", "with", "this", "from", "are", "was", "were", "have", "has", "had", "not", "but",
        "you", "your", "can", "will", "into", "its", "they", "their", "them"
    )

    private fun isValidKind(kind: Int): Boolean =
        kind == KBIN_KIND_RAG_INDEX || kind == KBIN_KIND_JSON || kind == KBIN_KIND_TEXT

    /**
     * Calcula el CRC32 sin signo (32 bits en un Long) de un arreglo de bytes.
     */
    fun computeCrc32(bytes: ByteArray): Long {
        val crc = CRC32()
        crc.update(bytes)
        return crc.value and 0xFFFFFFFFL
    }

    /**
     * Lee únicamente el CRC32 declarado en la cabecera KBIN v1 sin descomprimir el payload.
     * Útil para verificar si la caché SQLite FTS4 está actualizada.
     */
    fun readHeaderCrc32(bytes: ByteArray): Long {
        validateHeader(bytes, expectedKind = null)
        return readU32Le(bytes, 10)
    }

    /**
     * Lee únicamente el CRC32 desde un InputStream leyendo los primeros 14 bytes.
     */
    fun readHeaderCrc32(stream: InputStream): Long {
        val header = ByteArray(KBIN_HEADER_LEN)
        var offset = 0
        while (offset < KBIN_HEADER_LEN) {
            val read = stream.read(header, offset, KBIN_HEADER_LEN - offset)
            if (read < 0) break
            offset += read
        }
        if (offset < KBIN_HEADER_LEN) {
            throw KbinException.TruncatedHeader(offset)
        }
        validateHeader(header, expectedKind = null)
        return readU32Le(header, 10)
    }

    /**
     * Codifica un payload binario en un contenedor KBIN v1 con zlib nivel 9 y CRC32.
     */
    fun encode(kind: Int, payload: ByteArray): ByteArray {
        if (!isValidKind(kind)) throw KbinException.InvalidKind(kind)
        val payloadLen = payload.size.toLong()
        if (payloadLen > KBIN_MAX_UNCOMPRESSED_BYTES) {
            throw KbinException.PayloadTooLarge(payloadLen)
        }

        val crc = computeCrc32(payload)
        val compressedOut = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_COMPRESSION)
        try {
            DeflaterOutputStream(compressedOut, deflater).use { dos ->
                dos.write(payload)
            }
        } finally {
            deflater.end()
        }
        val compressed = compressedOut.toByteArray()

        val header = ByteBuffer.allocate(KBIN_HEADER_LEN).order(ByteOrder.LITTLE_ENDIAN)
        header.put(KBIN_MAGIC)
        header.put(KBIN_VERSION.toByte())
        header.put(kind.toByte())
        header.putInt(payload.size)
        header.putInt(crc.toInt())

        val result = ByteArray(KBIN_HEADER_LEN + compressed.size)
        System.arraycopy(header.array(), 0, result, 0, KBIN_HEADER_LEN)
        System.arraycopy(compressed, 0, result, KBIN_HEADER_LEN, compressed.size)
        return result
    }

    /**
     * Decodifica un contenedor KBIN v1 desde bytes, validando magic, versión, tipo, longitud máxima y CRC32.
     */
    fun decode(bytes: ByteArray, expectedKind: Int? = null): KbinContainer {
        val (kind, expectedLen, expectedCrc) = validateHeader(bytes, expectedKind)

        val inflater = Inflater(false)
        val payload = try {
            InflaterInputStream(
                ByteArrayInputStream(bytes, KBIN_HEADER_LEN, bytes.size - KBIN_HEADER_LEN),
                inflater
            ).use { iis ->
                readBounded(iis, expectedLen)
            }
        } catch (e: KbinException) {
            throw e
        } catch (e: Exception) {
            throw KbinException.CorruptLayout("zlib decompression failed: ${e.message}", e)
        } finally {
            inflater.end()
        }

        val actualLen = payload.size.toLong()
        if (actualLen != expectedLen) {
            throw KbinException.LengthMismatch(expected = expectedLen, actual = actualLen)
        }

        val actualCrc = computeCrc32(payload)
        if (actualCrc != expectedCrc) {
            throw KbinException.CrcMismatch(expected = expectedCrc, actual = actualCrc)
        }

        return KbinContainer(
            version = KBIN_VERSION,
            kind = kind,
            crc32 = actualCrc,
            payload = payload
        )
    }

    fun decode(stream: InputStream, expectedKind: Int? = null): KbinContainer {
        val bytes = stream.readBytes()
        return decode(bytes, expectedKind)
    }

    /**
     * Decodifica un KBIN de tipo JSON (kind = 2) devolviendo `(crc32, jsonString)`.
     */
    fun decodeJsonString(bytes: ByteArray): Pair<Long, String> {
        val container = decode(bytes, expectedKind = KBIN_KIND_JSON)
        return container.crc32 to String(container.payload, Charsets.UTF_8)
    }

    fun decodeJsonString(stream: InputStream): Pair<Long, String> {
        return decodeJsonString(stream.readBytes())
    }

    /**
     * Decodifica un KBIN de tipo texto UTF-8 (kind = 3) devolviendo `(crc32, text)`.
     */
    fun decodeText(bytes: ByteArray): Pair<Long, String> {
        val container = decode(bytes, expectedKind = KBIN_KIND_TEXT)
        return container.crc32 to String(container.payload, Charsets.UTF_8)
    }

    /**
     * Decodifica un KBIN de tipo índice RAG (kind = 1), exacto al layout binario de
     * `Proyecto_Kofu/rust/kofu-core/src/rag_engine.rs` (`kofu_rag_wiki_alpaca.kbin`).
     */
    fun decodeRagIndex(bytes: ByteArray): KbinRagIndex {
        val container = decode(bytes, expectedKind = KBIN_KIND_RAG_INDEX)
        val cursor = BinaryCursor(container.payload)

        val docCountLong = cursor.readU32()
        if (docCountLong > MAX_RAG_DOCS) {
            throw KbinException.CorruptLayout("Unreasonable doc_count: $docCountLong")
        }
        val docCount = docCountLong.toInt()
        val avgdl = cursor.readF32()

        val docs = ArrayList<KbinRagDoc>(docCount)
        for (id in 0 until docCount) {
            val sourceKind = KbinRagSourceKind.fromCode(cursor.readU8())
            val docLen = cursor.readU32().toInt()
            val title = cursor.readStrU16()
            val domain = cursor.readStrU16()
            val citation = cursor.readStrU16()
            val text = cursor.readStrU32()
            docs.add(
                KbinRagDoc(
                    id = id,
                    sourceKind = sourceKind,
                    docLen = docLen,
                    title = title,
                    domain = domain,
                    citation = citation,
                    text = text
                )
            )
        }

        val termCountLong = cursor.readU32()
        if (termCountLong > MAX_RAG_TERMS) {
            throw KbinException.CorruptLayout("Unreasonable term_count: $termCountLong")
        }
        val termCount = termCountLong.toInt()
        val terms = HashMap<String, KbinRagTermEntry>(termCount.coerceAtMost(65536))

        for (i in 0 until termCount) {
            val term = cursor.readStrU16()
            val df = cursor.readU32().toInt()
            val postingsLenLong = cursor.readU32()
            if (postingsLenLong > docCountLong) {
                throw KbinException.CorruptLayout(
                    "postings_len $postingsLenLong exceeds doc_count $docCountLong for term '$term'"
                )
            }
            val postingsLen = postingsLenLong.toInt()
            val postings = ArrayList<KbinRagPosting>(postingsLen)
            for (p in 0 until postingsLen) {
                val docIdLong = cursor.readU32()
                val tf = cursor.readU16()
                if (docIdLong >= docCountLong) {
                    throw KbinException.CorruptLayout(
                        "posting doc_id $docIdLong out of range (doc_count=$docCountLong)"
                    )
                }
                postings.add(KbinRagPosting(docId = docIdLong.toInt(), tf = tf))
            }
            terms[term] = KbinRagTermEntry(df = df, postings = postings)
        }

        return KbinRagIndex(
            crc32 = container.crc32,
            docs = docs,
            avgdl = avgdl,
            terms = terms
        )
    }

    fun decodeRagIndex(stream: InputStream): KbinRagIndex {
        return decodeRagIndex(stream.readBytes())
    }

    /**
     * Tokenizador ES/EN exacto de `rag_engine.rs` (`fold_latin_char`, `len >= 3`, stopwords).
     * Garantiza coincidencia exacta con los términos precalculados en `kofu_rag_wiki_alpaca.kbin`.
     */
    fun tokenizeEsEn(text: String): List<String> {
        val tokens = ArrayList<String>(16)
        val current = StringBuilder()

        for (ch in text) {
            val mapped = foldLatinChar(ch) ?: continue
            if ((mapped in 'a'..'z') || (mapped in '0'..'9')) {
                current.append(mapped)
            } else if (current.isNotEmpty()) {
                if (current.length >= 3) {
                    val word = current.toString()
                    if (word !in STOPWORDS_ES_EN) {
                        tokens.add(word)
                    }
                }
                current.setLength(0)
            }
        }

        if (current.length >= 3) {
            val word = current.toString()
            if (word !in STOPWORDS_ES_EN) {
                tokens.add(word)
            }
        }
        return tokens
    }

    fun foldLatinChar(ch: Char): Char? {
        if (ch in '\u0300'..'\u036F') return null
        return when (ch) {
            in 'a'..'z', in '0'..'9' -> ch
            in 'A'..'Z' -> (ch.code + 32).toChar()
            'á', 'à', 'ä', 'â', 'ã', 'å', 'Á', 'À', 'Ä', 'Â', 'Ã', 'Å' -> 'a'
            'é', 'è', 'ë', 'ê', 'É', 'È', 'Ë', 'Ê' -> 'e'
            'í', 'ì', 'ï', 'î', 'Í', 'Ì', 'Ï', 'Î' -> 'i'
            'ó', 'ò', 'ö', 'ô', 'õ', 'Ó', 'Ò', 'Ö', 'Ô', 'Õ' -> 'o'
            'ú', 'ù', 'ü', 'û', 'Ú', 'Ù', 'Ü', 'Û' -> 'u'
            'ñ', 'Ñ' -> 'n'
            'ç', 'Ç' -> 'c'
            'ý', 'ÿ', 'Ý', 'Ÿ' -> 'y'
            else -> ' '
        }
    }

    private data class HeaderInfo(val kind: Int, val expectedLen: Long, val expectedCrc: Long)

    private fun validateHeader(bytes: ByteArray, expectedKind: Int?): HeaderInfo {
        if (bytes.size < KBIN_HEADER_LEN) {
            throw KbinException.TruncatedHeader(bytes.size)
        }
        if (bytes[0] != KBIN_MAGIC[0] ||
            bytes[1] != KBIN_MAGIC[1] ||
            bytes[2] != KBIN_MAGIC[2] ||
            bytes[3] != KBIN_MAGIC[3]
        ) {
            throw KbinException.InvalidMagic()
        }
        val version = bytes[4].toInt() and 0xFF
        if (version != KBIN_VERSION) {
            throw KbinException.UnsupportedVersion(version)
        }
        val kind = bytes[5].toInt() and 0xFF
        if (!isValidKind(kind)) {
            throw KbinException.InvalidKind(kind)
        }
        if (expectedKind != null && kind != expectedKind) {
            throw KbinException.UnexpectedKind(expected = expectedKind, actual = kind)
        }
        val expectedLen = readU32Le(bytes, 6)
        if (expectedLen > KBIN_MAX_UNCOMPRESSED_BYTES) {
            throw KbinException.PayloadTooLarge(expectedLen)
        }
        val expectedCrc = readU32Le(bytes, 10)
        return HeaderInfo(kind, expectedLen, expectedCrc)
    }

    private fun readBounded(stream: InputStream, expectedLen: Long): ByteArray {
        val maxRead = expectedLen + 1L
        val out = ByteArrayOutputStream(expectedLen.coerceAtMost(1024L * 1024L).toInt())
        val buffer = ByteArray(8192)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxRead) {
                throw KbinException.LengthMismatch(expected = expectedLen, actual = total)
            }
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun readU32Le(bytes: ByteArray, offset: Int): Long {
        val b0 = bytes[offset].toLong() and 0xFFL
        val b1 = bytes[offset + 1].toLong() and 0xFFL
        val b2 = bytes[offset + 2].toLong() and 0xFFL
        val b3 = bytes[offset + 3].toLong() and 0xFFL
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private class BinaryCursor(private val buf: ByteArray) {
        private var pos: Int = 0

        private fun ensureAvailable(n: Int) {
            if (n < 0 || pos + n > buf.size) {
                throw KbinException.CorruptLayout("Unexpected EOF at offset $pos (need $n bytes, size=${buf.size})")
            }
        }

        fun readU8(): Int {
            ensureAvailable(1)
            return buf[pos++].toInt() and 0xFF
        }

        fun readU16(): Int {
            ensureAvailable(2)
            val b0 = buf[pos].toInt() and 0xFF
            val b1 = buf[pos + 1].toInt() and 0xFF
            pos += 2
            return b0 or (b1 shl 8)
        }

        fun readU32(): Long {
            ensureAvailable(4)
            val b0 = buf[pos].toLong() and 0xFFL
            val b1 = buf[pos + 1].toLong() and 0xFFL
            val b2 = buf[pos + 2].toLong() and 0xFFL
            val b3 = buf[pos + 3].toLong() and 0xFFL
            pos += 4
            return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
        }

        fun readF32(): Float {
            val bits = readU32().toInt()
            return Float.fromBits(bits)
        }

        fun readStrU16(): String {
            val len = readU16()
            ensureAvailable(len)
            val s = String(buf, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }

        fun readStrU32(): String {
            val lenLong = readU32()
            if (lenLong > KBIN_MAX_UNCOMPRESSED_BYTES) {
                throw KbinException.PayloadTooLarge(lenLong)
            }
            val len = lenLong.toInt()
            ensureAvailable(len)
            val s = String(buf, pos, len, Charsets.UTF_8)
            pos += len
            return s
        }
    }
}
