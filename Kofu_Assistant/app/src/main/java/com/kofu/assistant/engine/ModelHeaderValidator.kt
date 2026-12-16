package com.kofu.assistant.engine

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

enum class ModelFormat {
    LITERTLM,
    TFLITE,
    TASK,
    GGUF,
    BIN,
    UNKNOWN
}

data class HeaderValidationResult(
    val isValid: Boolean,
    val format: ModelFormat,
    val reason: String = ""
)

/**
 * Pure Kotlin model header & integrity validator (JVM unit-testable, zero Android dependencies).
 *
 * Magic bytes verified per format:
 * - .litertlm: "LITERTLM" (4C 49 54 45 52 54 4C 4D) at offset 0
 * - .tflite:   "TFL3"     (54 46 4C 33)             at offset 4
 * - .task:     "PK\x03\x04" (50 4B 03 04)           at offset 0 (ZIP bundle)
 * - .gguf:     "GGUF"     (47 47 55 46)             at offset 0
 */
object ModelHeaderValidator {

    private val MAGIC_LITERTLM = byteArrayOf(0x4C, 0x49, 0x54, 0x45, 0x52, 0x54, 0x4C, 0x4D) // "LITERTLM"
    private val MAGIC_TFL3 = byteArrayOf(0x54, 0x46, 0x4C, 0x33)                             // "TFL3"
    private val MAGIC_PK_ZIP = byteArrayOf(0x50, 0x4B, 0x03, 0x04)                           // "PK\x03\x04"
    private val MAGIC_GGUF = byteArrayOf(0x47, 0x47, 0x55, 0x46)                             // "GGUF"

    const val MIN_HEADER_BYTES = 8
    const val MIN_VALID_FILE_BYTES = 16L

    fun detectFormat(header: ByteArray): ModelFormat {
        if (header.size >= 8 && matchesAt(header, 0, MAGIC_LITERTLM)) {
            return ModelFormat.LITERTLM
        }
        if (header.size >= 8 && matchesAt(header, 4, MAGIC_TFL3)) {
            return ModelFormat.TFLITE
        }
        if (header.size >= 4 && matchesAt(header, 0, MAGIC_GGUF)) {
            return ModelFormat.GGUF
        }
        if (header.size >= 4 && matchesAt(header, 0, MAGIC_PK_ZIP)) {
            return ModelFormat.TASK
        }
        return ModelFormat.UNKNOWN
    }

    fun validateHeader(header: ByteArray, fileName: String): HeaderValidationResult {
        if (header.size < MIN_HEADER_BYTES) {
            return HeaderValidationResult(
                isValid = false,
                format = ModelFormat.UNKNOWN,
                reason = "Header too short (${header.size} bytes, need >= $MIN_HEADER_BYTES)"
            )
        }

        val lower = fileName.lowercase()
        val detected = detectFormat(header)

        return when {
            lower.endsWith(".litertlm") -> {
                if (detected == ModelFormat.LITERTLM) {
                    HeaderValidationResult(true, ModelFormat.LITERTLM)
                } else {
                    HeaderValidationResult(
                        isValid = false,
                        format = detected,
                        reason = "Expected LITERTLM magic at offset 0 for $fileName (detected=$detected)"
                    )
                }
            }
            lower.endsWith(".tflite") -> {
                if (detected == ModelFormat.TFLITE) {
                    HeaderValidationResult(true, ModelFormat.TFLITE)
                } else {
                    HeaderValidationResult(
                        isValid = false,
                        format = detected,
                        reason = "Expected TFL3 magic at offset 4 for $fileName (detected=$detected)"
                    )
                }
            }
            lower.endsWith(".task") -> {
                if (detected == ModelFormat.TASK) {
                    HeaderValidationResult(true, ModelFormat.TASK)
                } else {
                    HeaderValidationResult(
                        isValid = false,
                        format = detected,
                        reason = "Expected PK\\x03\\x04 ZIP magic at offset 0 for $fileName (detected=$detected)"
                    )
                }
            }
            lower.endsWith(".gguf") -> {
                if (detected == ModelFormat.GGUF) {
                    HeaderValidationResult(true, ModelFormat.GGUF)
                } else {
                    HeaderValidationResult(
                        isValid = false,
                        format = detected,
                        reason = "Expected GGUF magic at offset 0 for $fileName (detected=$detected)"
                    )
                }
            }
            lower.endsWith(".bin") -> {
                val fmt = if (detected != ModelFormat.UNKNOWN) detected else ModelFormat.BIN
                HeaderValidationResult(true, fmt)
            }
            else -> {
                HeaderValidationResult(
                    isValid = false,
                    format = detected,
                    reason = "Unsupported model extension for $fileName"
                )
            }
        }
    }

    fun validateFile(file: File, fileName: String = file.name): HeaderValidationResult {
        if (!file.exists() || !file.isFile) {
            return HeaderValidationResult(false, ModelFormat.UNKNOWN, "File does not exist: ${file.name}")
        }
        if (file.length() < MIN_VALID_FILE_BYTES) {
            return HeaderValidationResult(
                false,
                ModelFormat.UNKNOWN,
                "File too small (${file.length()} bytes)"
            )
        }
        val header = ByteArray(MIN_HEADER_BYTES)
        val read = try {
            FileInputStream(file).use { it.read(header) }
        } catch (e: Exception) {
            return HeaderValidationResult(false, ModelFormat.UNKNOWN, "Failed reading header: ${e.message}")
        }
        if (read < MIN_HEADER_BYTES) {
            return HeaderValidationResult(false, ModelFormat.UNKNOWN, "Short header read ($read bytes)")
        }
        return validateHeader(header, fileName)
    }

    fun isValidModelHeader(file: File, fileName: String = file.name): Boolean =
        validateFile(file, fileName).isValid

    fun isValidModelHeader(header: ByteArray, fileName: String): Boolean =
        validateHeader(header, fileName).isValid

    fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buffer)
                if (n <= 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun matchesAt(data: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (offset + magic.size > data.size) return false
        for (i in magic.indices) {
            if (data[offset + i] != magic[i]) return false
        }
        return true
    }
}
