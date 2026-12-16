package com.kofu.assistant

import com.kofu.assistant.service.JobStatus
import com.kofu.assistant.service.NoriCheckpointStore
import com.kofu.assistant.service.NoriJobCheckpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NoriCheckpointStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `atomic save, load, overwrite, and status transition roundtrip`() {
        val store = NoriCheckpointStore(tempFolder.newFolder("nori_jobs"))

        val job = NoriJobCheckpoint(
            jobId = "job_apa7_001",
            title = "Impacto de la IA Edge en Medicina",
            format = "docx",
            topic = "Edge AI en diagnóstico médico rural",
            status = JobStatus.IN_PROGRESS,
            currentSectionIndex = 4,
            totalSections = 14,
            blueprintJson = """{"title":"Impacto de la IA Edge","sections":["Intro","Marco"]}""",
            completedSectionsJson = listOf("""{"section_id":1,"heading":"Introducción"}"""),
            rollingSummary = "Resumen acumulado de las secciones 1-4.",
            referencesJson = listOf("Autor, A. (2025). Edge AI."),
            templateId = "APA7_Ensayo_Academico.dotx",
            attachedSourceIds = listOf("src_1", "src_2"),
            degradedContextLength = 2048
        )

        assertTrue(store.save(job))
        val loaded = store.load("job_apa7_001")
        assertNotNull(loaded)
        assertEquals(job.title, loaded!!.title)
        assertEquals(4, loaded.currentSectionIndex)
        assertEquals(14, loaded.totalSections)
        assertEquals(1, loaded.completedSectionsJson.size)
        assertEquals(listOf("src_1", "src_2"), loaded.attachedSourceIds)
        assertEquals(2048, loaded.degradedContextLength)

        // Update status on LMK / thermal pause
        assertTrue(store.markStatus("job_apa7_001", JobStatus.PAUSED_THERMAL, "Enfriamiento térmico"))
        val paused = store.load("job_apa7_001")!!
        assertEquals(JobStatus.PAUSED_THERMAL, paused.status)
        assertEquals("Enfriamiento térmico", paused.lastError)
    }

    @Test
    fun `listRecoverable excludes COMPLETED jobs and delete removes checkpoint`() {
        val store = NoriCheckpointStore(tempFolder.newFolder("nori_jobs_list"))

        store.save(
            NoriJobCheckpoint(
                jobId = "job_active",
                title = "Ensayo en progreso",
                format = "docx",
                topic = "Tema A",
                status = JobStatus.IN_PROGRESS,
                currentSectionIndex = 3,
                totalSections = 12
            )
        )
        store.save(
            NoriJobCheckpoint(
                jobId = "job_paused",
                title = "Tesis pausada",
                format = "docx",
                topic = "Tema B",
                status = JobStatus.PAUSED_MEMORY,
                currentSectionIndex = 8,
                totalSections = 15
            )
        )
        store.save(
            NoriJobCheckpoint(
                jobId = "job_done",
                title = "Presentación terminada",
                format = "pptx",
                topic = "Tema C",
                status = JobStatus.COMPLETED,
                currentSectionIndex = 10,
                totalSections = 10
            )
        )

        assertEquals(3, store.listAll().size)
        val recoverable = store.listRecoverable()
        assertEquals(2, recoverable.size)
        assertTrue(recoverable.none { it.jobId == "job_done" })

        assertTrue(store.delete("job_active"))
        assertNull(store.load("job_active"))
        assertEquals(1, store.listRecoverable().size)
        assertFalse(store.delete("non_existent_job"))
    }

    @Test
    fun `rejects empty or dot path-traversal jobIds`() {
        val store = NoriCheckpointStore(tempFolder.newFolder("nori_jobs_sec"))
        assertFalse(store.save(NoriJobCheckpoint(jobId = "..", title = "Bad", format = "docx", topic = "x")))
        assertFalse(store.save(NoriJobCheckpoint(jobId = "   ", title = "Bad", format = "docx", topic = "x")))
        assertNull(store.load(".."))
    }
}
