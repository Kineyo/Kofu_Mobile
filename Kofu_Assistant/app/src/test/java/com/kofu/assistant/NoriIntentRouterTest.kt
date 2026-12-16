package com.kofu.assistant

import com.kofu.assistant.engine.ComposerChip
import com.kofu.assistant.engine.DocumentFormat
import com.kofu.assistant.engine.DocumentLengthTier
import com.kofu.assistant.engine.IntentType
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.engine.NoriIntentRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoriIntentRouterTest {

    @Test
    fun `layer 1 explicit chip overrides lexical heuristics`() {
        val forcedChat = NoriIntentRouter.route(
            userText = "Crea un ensayo Word APA 7 de 15 páginas sobre inteligencia artificial",
            explicitChip = ComposerChip.CHAT
        )
        assertEquals(IntentType.CHAT, forcedChat.intent)
        assertEquals(ModelRole.CHAT, forcedChat.targetRole)
        assertEquals(1, forcedChat.routingLayer)

        val forcedExcel = NoriIntentRouter.route(
            userText = "Presupuesto mensual del laboratorio",
            explicitChip = ComposerChip.EXCEL
        )
        assertEquals(IntentType.DOC_GEN, forcedExcel.intent)
        assertEquals(ModelRole.DOCUMENT, forcedExcel.targetRole)
        assertEquals(DocumentFormat.XLSX, forcedExcel.format)
        assertEquals(1, forcedExcel.routingLayer)

        val forcedPatch = NoriIntentRouter.route(
            userText = "Reescribe esta sección con citas APA 7",
            explicitChip = ComposerChip.AUTO,
            targetPatchId = "block_4"
        )
        assertEquals(IntentType.DOC_PATCH, forcedPatch.intent)
        assertEquals(ModelRole.DOCUMENT, forcedPatch.targetRole)
        assertEquals("block_4", forcedPatch.targetPatchId)
        assertEquals(1, forcedPatch.routingLayer)
    }

    @Test
    fun `layer 2 classifies explicit document generation requests with format and length`() {
        val longDocx = NoriIntentRouter.route(
            "Redacta un informe en formato APA 7 de 15 páginas sobre redes neuronales en Edge AI"
        )
        assertEquals(IntentType.DOC_GEN, longDocx.intent)
        assertEquals(ModelRole.DOCUMENT, longDocx.targetRole)
        assertEquals(DocumentFormat.DOCX, longDocx.format)
        assertEquals(15, longDocx.requestedPages)
        assertEquals(DocumentLengthTier.LONG, longDocx.lengthTier)
        assertEquals(2, longDocx.routingLayer)

        val pptx = NoriIntentRouter.route("Crea una presentación de 10 diapositivas sobre energías renovables")
        assertEquals(IntentType.DOC_GEN, pptx.intent)
        assertEquals(ModelRole.DOCUMENT, pptx.targetRole)
        assertEquals(DocumentFormat.PPTX, pptx.format)
        assertEquals(10, pptx.requestedSlides)
        assertEquals(DocumentLengthTier.MEDIUM, pptx.lengthTier)

        val xlsx = NoriIntentRouter.route("Genera una hoja de cálculo en Excel con el presupuesto trimestral")
        assertEquals(IntentType.DOC_GEN, xlsx.intent)
        assertEquals(ModelRole.DOCUMENT, xlsx.targetRole)
        assertEquals(DocumentFormat.XLSX, xlsx.format)

        val json = NoriIntentRouter.route("Exporta los metadatos en formato json")
        assertEquals(IntentType.DOC_GEN, json.intent)
        assertEquals(DocumentFormat.JSON, json.format)
    }

    @Test
    fun `layer 3 routes ambiguous academic prompts to CHAT with handoff action pill`() {
        val ambiguous = NoriIntentRouter.route("Tengo una tarea de IA sobre aprendizaje profundo")
        assertEquals(IntentType.CHAT, ambiguous.intent)
        assertEquals(ModelRole.CHAT, ambiguous.targetRole)
        assertEquals(3, ambiguous.routingLayer)
        assertEquals("Crear Word APA 7 con esto", ambiguous.suggestedActionLabel)
        assertEquals(DocumentFormat.DOCX, ambiguous.suggestedFormat)

        val pptxAmbiguous = NoriIntentRouter.route("Ayúdame con mi presentación sobre energía solar")
        assertEquals(IntentType.CHAT, pptxAmbiguous.intent)
        assertEquals(3, pptxAmbiguous.routingLayer)
        assertNotNull(pptxAmbiguous.suggestedActionLabel)
        assertEquals(DocumentFormat.PPTX, pptxAmbiguous.suggestedFormat)
    }

    @Test
    fun `plain conversational chat routes to CHAT without handoff pill`() {
        val hi = NoriIntentRouter.route("Hola Nori, ¿cómo estás hoy?")
        assertEquals(IntentType.CHAT, hi.intent)
        assertEquals(ModelRole.CHAT, hi.targetRole)
        assertNull(hi.suggestedActionLabel)
        assertTrue(hi.confidence >= 0.85f)
    }
}
