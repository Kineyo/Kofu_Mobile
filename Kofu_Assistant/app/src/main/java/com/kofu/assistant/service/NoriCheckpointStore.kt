package com.kofu.assistant.service

import android.content.Context
import android.util.Log
import androidx.core.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

enum class JobStatus {
    IN_PROGRESS,
    PAUSED_USER,
    PAUSED_THERMAL,
    PAUSED_MEMORY,
    FAILED,
    COMPLETED
}

data class NoriJobCheckpoint(
    val jobId: String,
    val title: String,
    val format: String,
    val topic: String,
    val status: JobStatus = JobStatus.IN_PROGRESS,
    val currentSectionIndex: Int = 0,
    val totalSections: Int = 1,
    val blueprintJson: String = "",
    val completedSectionsJson: List<String> = emptyList(),
    val rollingSummary: String = "",
    val referencesJson: List<String> = emptyList(),
    val templateId: String? = null,
    val attachedSourceIds: List<String> = emptyList(),
    val snapshotDocId: String? = null,
    val lastError: String? = null,
    val degradedContextLength: Int? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("jobId", jobId)
        put("title", title)
        put("format", format)
        put("topic", topic)
        put("status", status.name)
        put("currentSectionIndex", currentSectionIndex)
        put("totalSections", totalSections)
        put("blueprintJson", blueprintJson)
        put("completedSectionsJson", JSONArray(completedSectionsJson))
        put("rollingSummary", rollingSummary)
        put("referencesJson", JSONArray(referencesJson))
        if (templateId != null) put("templateId", templateId)
        put("attachedSourceIds", JSONArray(attachedSourceIds))
        if (snapshotDocId != null) put("snapshotDocId", snapshotDocId)
        if (lastError != null) put("lastError", lastError)
        if (degradedContextLength != null) put("degradedContextLength", degradedContextLength)
        put("createdAtMs", createdAtMs)
        put("updatedAtMs", updatedAtMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): NoriJobCheckpoint {
            val statusStr = obj.optString("status", JobStatus.IN_PROGRESS.name)
            val status = runCatching { JobStatus.valueOf(statusStr) }.getOrDefault(JobStatus.IN_PROGRESS)
            return NoriJobCheckpoint(
                jobId = obj.getString("jobId"),
                title = obj.optString("title", "Documento sin título"),
                format = obj.optString("format", "docx"),
                topic = obj.optString("topic", ""),
                status = status,
                currentSectionIndex = obj.optInt("currentSectionIndex", 0),
                totalSections = obj.optInt("totalSections", 1).coerceAtLeast(1),
                blueprintJson = obj.optString("blueprintJson", ""),
                completedSectionsJson = obj.optJSONArray("completedSectionsJson").toStringList(),
                rollingSummary = obj.optString("rollingSummary", ""),
                referencesJson = obj.optJSONArray("referencesJson").toStringList(),
                templateId = obj.optString("templateId", "").ifBlank { null },
                attachedSourceIds = obj.optJSONArray("attachedSourceIds").toStringList(),
                snapshotDocId = obj.optString("snapshotDocId", "").ifBlank { null },
                lastError = obj.optString("lastError", "").ifBlank { null },
                degradedContextLength = if (obj.has("degradedContextLength") && !obj.isNull("degradedContextLength")) {
                    obj.optInt("degradedContextLength")
                } else {
                    null
                },
                createdAtMs = obj.optLong("createdAtMs", System.currentTimeMillis()),
                updatedAtMs = obj.optLong("updatedAtMs", System.currentTimeMillis())
            )
        }

        private fun JSONArray?.toStringList(): List<String> {
            if (this == null) return emptyList()
            val list = ArrayList<String>(length())
            for (i in 0 until length()) {
                list.add(optString(i, ""))
            }
            return list
        }
    }
}

/**
 * Atomic JSON checkpoint persistence store backed by androidx.core.util.AtomicFile
 * inside filesDir/nori_jobs/<jobId>.json (also accepts a direct File directory for JVM unit tests).
 */
class NoriCheckpointStore(private val jobsDir: File) {

    constructor(context: Context) : this(File(context.filesDir, DIR_NAME))

    companion object {
        private const val TAG = "NoriCheckpointStore"
        const val DIR_NAME = "nori_jobs"
        private val SAFE_ID_REGEX = Regex("[^a-zA-Z0-9._-]")
    }

    init {
        if (!jobsDir.exists()) {
            jobsDir.mkdirs()
        }
    }

    private fun resolveJobFile(jobId: String): File? {
        val sanitized = jobId.trim().replace(SAFE_ID_REGEX, "_")
        if (sanitized.isBlank() || sanitized == "." || sanitized == "..") return null
        if (!jobsDir.exists()) jobsDir.mkdirs()
        val file = File(jobsDir, "$sanitized.json")
        if (!file.canonicalPath.startsWith(jobsDir.canonicalPath)) {
            return null
        }
        return file
    }

    @Synchronized
    fun save(checkpoint: NoriJobCheckpoint): Boolean {
        val target = resolveJobFile(checkpoint.jobId) ?: return false
        val stamped = checkpoint.copy(updatedAtMs = System.currentTimeMillis())
        val payload = stamped.toJson().toString(2).toByteArray(Charsets.UTF_8)
        val atomicFile = AtomicFile(target)
        var fos: FileOutputStream? = null
        return try {
            fos = atomicFile.startWrite()
            fos.write(payload)
            fos.flush()
            atomicFile.finishWrite(fos)
            true
        } catch (e: Exception) {
            if (fos != null) {
                runCatching { atomicFile.failWrite(fos) }
            }
            runCatching { Log.e(TAG, "Failed saving checkpoint ${checkpoint.jobId}", e) }
            false
        }
    }

    @Synchronized
    fun load(jobId: String): NoriJobCheckpoint? {
        val target = resolveJobFile(jobId) ?: return null
        if (!target.exists() && !File("${target.path}.bak").exists()) return null
        return try {
            val raw = String(AtomicFile(target).readFully(), Charsets.UTF_8)
            NoriJobCheckpoint.fromJson(JSONObject(raw))
        } catch (e: Exception) {
            runCatching { Log.e(TAG, "Failed loading checkpoint $jobId", e) }
            null
        }
    }

    @Synchronized
    fun listAll(): List<NoriJobCheckpoint> {
        if (!jobsDir.exists()) return emptyList()
        val files = jobsDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?: return emptyList()
        return files.mapNotNull { file ->
            try {
                val raw = String(AtomicFile(file).readFully(), Charsets.UTF_8)
                NoriJobCheckpoint.fromJson(JSONObject(raw))
            } catch (e: Exception) {
                runCatching { Log.w(TAG, "Skipping corrupt checkpoint ${file.name}", e) }
                null
            }
        }.sortedByDescending { it.updatedAtMs }
    }

    @Synchronized
    fun listRecoverable(): List<NoriJobCheckpoint> {
        return listAll().filter { it.status != JobStatus.COMPLETED }
    }

    @Synchronized
    fun delete(jobId: String): Boolean {
        val target = resolveJobFile(jobId) ?: return false
        val atomicFile = AtomicFile(target)
        val existed = target.exists() || File("${target.path}.bak").exists()
        atomicFile.delete()
        return existed
    }

    @Synchronized
    fun markStatus(jobId: String, status: JobStatus, error: String? = null): Boolean {
        val existing = load(jobId) ?: return false
        return save(existing.copy(status = status, lastError = error ?: existing.lastError))
    }
}
