package com.kofu.assistant.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kofu.assistant.NoriFileActions
import com.kofu.assistant.docs.DocxBlock
import com.kofu.assistant.docs.DocxBlockKind
import com.kofu.assistant.docs.NoriDocumentOrchestrator
import com.kofu.assistant.docs.NoriDocumentSnapshot
import com.kofu.assistant.docs.NoriPdfExporter
import com.kofu.assistant.docs.PptxSlide
import com.kofu.assistant.docs.SnapshotHistoryStack
import com.kofu.assistant.docs.XlsxSheet
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.service.NoriInferenceService
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.LocalKofuColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private data class EditorPatchEvent(
    val docId: String,
    val targetId: String,
    val patchedSnapshot: NoriDocumentSnapshot?,
    val errorMessage: String? = null,
    val eventId: Long = System.currentTimeMillis()
)

private object NoriEditorPatchHub {
    private val _patchingTargetId = MutableStateFlow<String?>(null)
    val patchingTargetId: StateFlow<String?> = _patchingTargetId.asStateFlow()

    private val _patchEvent = MutableStateFlow<EditorPatchEvent?>(null)
    val patchEvent: StateFlow<EditorPatchEvent?> = _patchEvent.asStateFlow()

    fun launchTargetPatch(
        context: Context,
        orchestrator: NoriDocumentOrchestrator,
        docId: String,
        snapshot: NoriDocumentSnapshot,
        targetId: String,
        instruction: String
    ) {
        if (_patchingTargetId.value != null) return
        _patchingTargetId.value = targetId
        NoriInferenceService.launchManagedJob(
            context = context.applicationContext,
            label = "Parche IA ($targetId)",
            role = ModelRole.DOCUMENT
        ) {
            try {
                val res = orchestrator.applyTargetPatch(
                    docId = docId,
                    snapshot = snapshot,
                    targetId = targetId,
                    instruction = instruction
                )
                res.fold(
                    onSuccess = { updated ->
                        _patchEvent.value = EditorPatchEvent(
                            docId = docId,
                            targetId = targetId,
                            patchedSnapshot = updated
                        )
                    },
                    onFailure = { err ->
                        _patchEvent.value = EditorPatchEvent(
                            docId = docId,
                            targetId = targetId,
                            patchedSnapshot = null,
                            errorMessage = err.localizedMessage ?: "Error aplicando parche IA"
                        )
                    }
                )
            } finally {
                _patchingTargetId.value = null
            }
        }
    }

    fun consumeEvent() {
        _patchEvent.value = null
    }
}

@Composable
fun NoriEditorScreen(
    docId: String,
    orchestrator: NoriDocumentOrchestrator,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current
    val ioScope = rememberCoroutineScope()

    val loadedInitial = remember(docId) { orchestrator.documents.load(docId)?.ensureIds() }
    if (loadedInitial == null) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .statusBarsPadding()
                .padding(20.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("No se pudo cargar el documento ($docId)", color = colors.onSurface, fontWeight = FontWeight.Bold)
            Spacer(modifier = Modifier.height(10.dp))
            Button(onClick = onClose, shape = KofuDesignSystem.ButtonShape) {
                Text("Volver")
            }
        }
        return
    }

    val history = remember(docId) { SnapshotHistoryStack(loadedInitial) }
    var historyRevision by remember { mutableIntStateOf(0) }
    val currentSnapshot = remember(historyRevision) { history.current }

    var editingTitleDialog by remember { mutableStateOf(false) }
    var titleDraft by remember { mutableStateOf(currentSnapshot.title) }

    var editingDocxBlock by remember { mutableStateOf<DocxBlock?>(null) }
    var editingPptxSlide by remember { mutableStateOf<PptxSlide?>(null) }
    var editingXlsxSheet by remember { mutableStateOf<XlsxSheet?>(null) }

    var patchTargetId by remember { mutableStateOf<String?>(null) }
    var exportedFileBanner by remember { mutableStateOf<File?>(null) }
    var isExporting by remember { mutableStateOf(false) }

    val patchingTargetId by NoriEditorPatchHub.patchingTargetId.collectAsState()
    val patchEvent by NoriEditorPatchHub.patchEvent.collectAsState()

    fun commitSnapshot(next: NoriDocumentSnapshot) {
        history.push(next)
        historyRevision++
        orchestrator.documents.save(docId, history.current)
    }

    // Consume completed AI patch events safely even across recompositions/rotations
    LaunchedEffect(patchEvent) {
        val evt = patchEvent
        if (evt != null && evt.docId == docId) {
            if (evt.patchedSnapshot != null) {
                history.push(evt.patchedSnapshot)
                historyRevision++
                Toast.makeText(context, "Parche aplicado a ${evt.targetId}", Toast.LENGTH_SHORT).show()
            } else if (!evt.errorMessage.isNullOrBlank()) {
                Toast.makeText(context, evt.errorMessage, Toast.LENGTH_LONG).show()
            }
            NoriEditorPatchHub.consumeEvent()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        // Editor Top Bar: Back, Editable Title, Undo, Redo, Save
        Surface(color = colors.surface, modifier = Modifier.fillMaxWidth()) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.weight(1f)
                    ) {
                        IconButton(onClick = onClose, modifier = Modifier.size(34.dp)) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Volver",
                                tint = colors.onSurface,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable {
                                    titleDraft = currentSnapshot.title
                                    editingTitleDialog = true
                                }
                                .padding(horizontal = 4.dp)
                        ) {
                            Text(
                                text = currentSnapshot.title,
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${currentSnapshot.format.displayLabel} · ${currentSnapshot.estimatedPageCount()} págs · ${currentSnapshot.estimatedWordCount()} pal",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurfaceSecondary
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = {
                                if (history.undo() != null) {
                                    historyRevision++
                                    orchestrator.documents.save(docId, history.current)
                                }
                            },
                            enabled = history.canUndo,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Undo,
                                contentDescription = "Deshacer",
                                tint = if (history.canUndo) colors.onSurface else colors.onSurfaceMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = {
                                if (history.redo() != null) {
                                    historyRevision++
                                    orchestrator.documents.save(docId, history.current)
                                }
                            },
                            enabled = history.canRedo,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.Redo,
                                contentDescription = "Rehacer",
                                tint = if (history.canRedo) colors.onSurface else colors.onSurfaceMuted,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        IconButton(
                            onClick = {
                                orchestrator.documents.save(docId, currentSnapshot)
                                Toast.makeText(context, "Guardado", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Save,
                                contentDescription = "Guardar",
                                tint = colors.successAccent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
                HorizontalDivider(color = colors.divider, thickness = 1.dp)

                // EXPORT TOOLBAR: .docx, .xlsx, .pptx, .pdf, .md, .json + Print
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "EXPORTAR:",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceMuted
                    )
                    listOf("docx", "xlsx", "pptx", "pdf", "md", "json").forEach { ext ->
                        val isPrimary = ext == currentSnapshot.format.extension
                        Surface(
                            color = if (isPrimary) colors.accentSoft else colors.surfaceVariant,
                            shape = KofuDesignSystem.ButtonShape,
                            border = BorderStroke(1.dp, if (isPrimary) colors.accent else colors.divider),
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable(enabled = !isExporting) {
                                    isExporting = true
                                    ioScope.launch {
                                        val res = NoriFileActions.exportSnapshotToFile(
                                            context = context,
                                            snapshot = currentSnapshot,
                                            extension = ext,
                                            docId = docId
                                        )
                                        withContext(Dispatchers.Main) {
                                            isExporting = false
                                            res.fold(
                                                onSuccess = { file ->
                                                    exportedFileBanner = file
                                                    Toast.makeText(context, "Exportado: ${file.name}", Toast.LENGTH_SHORT).show()
                                                },
                                                onFailure = { err ->
                                                    Toast.makeText(context, "Error exportando .$ext: ${err.message}", Toast.LENGTH_LONG).show()
                                                }
                                            )
                                        }
                                    }
                                }
                        ) {
                            Text(
                                text = ".$ext",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurface,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Surface(
                        color = colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        border = BorderStroke(1.dp, colors.divider),
                        modifier = Modifier
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable {
                                NoriPdfExporter.launchSystemPrint(context, currentSnapshot)
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Icon(Icons.Default.Print, contentDescription = "Imprimir PDF", tint = colors.onSurfaceSecondary, modifier = Modifier.size(13.dp))
                            Text("Imprimir", fontSize = 10.sp, color = colors.onSurfaceSecondary)
                        }
                    }
                }
                HorizontalDivider(color = colors.divider, thickness = 1.dp)
            }
        }

        // Exported file Open / Share banner via FileProvider
        exportedFileBanner?.let { exportedFile ->
            Surface(
                color = colors.surfaceElevated,
                shape = KofuDesignSystem.CardShape,
                border = BorderStroke(1.dp, colors.successAccent.copy(alpha = 0.6f)),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = exportedFile.name,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            color = colors.accent,
                            shape = KofuDesignSystem.ButtonShape,
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable { NoriFileActions.openFile(context, exportedFile) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Default.OpenInNew, contentDescription = null, tint = colors.sendButtonText, modifier = Modifier.size(12.dp))
                                Text("Abrir", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = colors.sendButtonText)
                            }
                        }
                        Surface(
                            color = colors.surfaceVariant,
                            shape = KofuDesignSystem.ButtonShape,
                            border = BorderStroke(1.dp, colors.divider),
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable { NoriFileActions.shareFile(context, exportedFile) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(12.dp))
                                Text("Compartir", fontSize = 10.sp, color = colors.onSurface)
                            }
                        }
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cerrar",
                            tint = colors.onSurfaceMuted,
                            modifier = Modifier
                                .size(15.dp)
                                .clickable { exportedFileBanner = null }
                        )
                    }
                }
            }
        }

        // Active AI Patch progress indicator
        if (patchingTargetId != null) {
            Surface(
                color = colors.accentSoft,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                shape = KofuDesignSystem.ButtonShape
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.accent)
                    Text(
                        text = "Nori-Muda parcheando $patchingTargetId sin alterar hermanos...",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurface
                    )
                }
            }
        }

        // MAIN VISUAL EDITOR BODY BY SNAPSHOT TYPE
        when (currentSnapshot) {
            is NoriDocumentSnapshot.Docx -> {
                val blocks = currentSnapshot.doc.blocks
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Add block button
                    item(key = "add_block_row") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            listOf(
                                DocxBlockKind.HEADING to "+ Encabezado",
                                DocxBlockKind.PARAGRAPH to "+ Párrafo",
                                DocxBlockKind.BULLETS to "+ Lista",
                                DocxBlockKind.QUOTE to "+ Cita",
                                DocxBlockKind.TABLE to "+ Tabla"
                            ).forEach { (kind, label) ->
                                Surface(
                                    color = colors.surfaceVariant,
                                    shape = KofuDesignSystem.ButtonShape,
                                    border = BorderStroke(1.dp, colors.divider),
                                    modifier = Modifier
                                        .clip(KofuDesignSystem.ButtonShape)
                                        .clickable {
                                            val newId = "block_${System.currentTimeMillis() % 100000}"
                                            val newBlock = when (kind) {
                                                DocxBlockKind.HEADING -> DocxBlock(id = newId, kind = kind, level = 2, text = "Nuevo encabezado")
                                                DocxBlockKind.BULLETS -> DocxBlock(id = newId, kind = kind, items = listOf("Elemento 1", "Elemento 2"))
                                                DocxBlockKind.TABLE -> DocxBlock(
                                                    id = newId,
                                                    kind = kind,
                                                    tableNumber = "Tabla ${blocks.count { it.kind == DocxBlockKind.TABLE } + 1}",
                                                    text = "Título de la tabla",
                                                    headers = listOf("Columna A", "Columna B"),
                                                    rows = listOf(listOf("Dato 1", "Dato 2")),
                                                    tableNote = "Nota. Fuente propia."
                                                )
                                                else -> DocxBlock(id = newId, kind = kind, text = "Nuevo contenido...")
                                            }
                                            commitSnapshot(
                                                NoriDocumentSnapshot.Docx(
                                                    currentSnapshot.doc.copy(blocks = blocks + newBlock)
                                                )
                                            )
                                        }
                                ) {
                                    Text(
                                        text = label,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = colors.onSurface,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }

                    itemsIndexed(blocks, key = { idx, b -> "${b.id}_$idx" }) { index, block ->
                        DocxBlockEditorCard(
                            block = block,
                            canMoveUp = index > 0,
                            canMoveDown = index < blocks.lastIndex,
                            isPatching = patchingTargetId == block.id,
                            onEdit = { editingDocxBlock = block },
                            onMoveUp = {
                                val list = blocks.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index - 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Docx(currentSnapshot.doc.copy(blocks = list)))
                            },
                            onMoveDown = {
                                val list = blocks.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index + 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Docx(currentSnapshot.doc.copy(blocks = list)))
                            },
                            onDelete = {
                                val list = blocks.toMutableList().apply { removeAt(index) }
                                commitSnapshot(NoriDocumentSnapshot.Docx(currentSnapshot.doc.copy(blocks = list)))
                            },
                            onAiPatch = { patchTargetId = block.id }
                        )
                    }

                    if (currentSnapshot.doc.referencesApa7.isNotEmpty()) {
                        item(key = "refs_apa7") {
                            Surface(
                                color = colors.surface,
                                shape = KofuDesignSystem.CardShape,
                                border = BorderStroke(1.dp, colors.divider),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        text = "REFERENCIAS APA 7 (${currentSnapshot.doc.referencesApa7.size})",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        fontFamily = FontFamily.Monospace,
                                        color = colors.onSurfaceSecondary
                                    )
                                    currentSnapshot.doc.referencesApa7.forEach { ref ->
                                        Text(text = "• $ref", fontSize = 10.5.sp, color = colors.onSurfaceSecondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            is NoriDocumentSnapshot.Pptx -> {
                val slides = currentSnapshot.deck.slides
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "add_slide_btn") {
                        Button(
                            onClick = {
                                val newSlide = PptxSlide(
                                    id = "slide_${System.currentTimeMillis() % 100000}",
                                    index = slides.size,
                                    title = "Diapositiva ${slides.size + 1}",
                                    bullets = listOf("Punto clave 1", "Punto clave 2"),
                                    notes = "Notas del orador..."
                                )
                                commitSnapshot(NoriDocumentSnapshot.Pptx(currentSnapshot.deck.copy(slides = slides + newSlide)))
                            },
                            shape = KofuDesignSystem.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.surfaceVariant,
                                contentColor = colors.onSurface
                            )
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("Agregar diapositiva", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    itemsIndexed(slides, key = { idx, s -> "${s.id}_$idx" }) { index, slide ->
                        PptxSlideEditorCard(
                            slide = slide,
                            slideNumber = index + 1,
                            canMoveUp = index > 0,
                            canMoveDown = index < slides.lastIndex,
                            isPatching = patchingTargetId == slide.id,
                            onEdit = { editingPptxSlide = slide },
                            onMoveUp = {
                                val list = slides.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index - 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Pptx(currentSnapshot.deck.copy(slides = list)))
                            },
                            onMoveDown = {
                                val list = slides.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index + 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Pptx(currentSnapshot.deck.copy(slides = list)))
                            },
                            onDelete = {
                                val list = slides.toMutableList().apply { removeAt(index) }
                                commitSnapshot(NoriDocumentSnapshot.Pptx(currentSnapshot.deck.copy(slides = list)))
                            },
                            onAiPatch = { patchTargetId = slide.id }
                        )
                    }
                }
            }

            is NoriDocumentSnapshot.Xlsx -> {
                val sheets = currentSnapshot.workbook.sheets
                LazyColumn(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item(key = "add_sheet_btn") {
                        Button(
                            onClick = {
                                val newSheet = XlsxSheet(
                                    id = "sheet_${System.currentTimeMillis() % 100000}",
                                    name = "Hoja_${sheets.size + 1}",
                                    headers = listOf("Concepto", "Valor"),
                                    rows = listOf(listOf("Ítem 1", 100), listOf("Total", "=SUM(B2:B2)"))
                                )
                                commitSnapshot(NoriDocumentSnapshot.Xlsx(currentSnapshot.workbook.copy(sheets = sheets + newSheet)))
                            },
                            shape = KofuDesignSystem.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.surfaceVariant,
                                contentColor = colors.onSurface
                            )
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("Agregar hoja Excel", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                        }
                    }

                    itemsIndexed(sheets, key = { idx, sh -> "${sh.id}_$idx" }) { index, sheet ->
                        XlsxSheetEditorCard(
                            sheet = sheet,
                            canMoveUp = index > 0,
                            canMoveDown = index < sheets.lastIndex,
                            isPatching = patchingTargetId == sheet.id,
                            onEdit = { editingXlsxSheet = sheet },
                            onMoveUp = {
                                val list = sheets.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index - 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Xlsx(currentSnapshot.workbook.copy(sheets = list)))
                            },
                            onMoveDown = {
                                val list = sheets.toMutableList()
                                val item = list.removeAt(index)
                                list.add(index + 1, item)
                                commitSnapshot(NoriDocumentSnapshot.Xlsx(currentSnapshot.workbook.copy(sheets = list)))
                            },
                            onDelete = {
                                val list = sheets.toMutableList().apply { removeAt(index) }
                                commitSnapshot(NoriDocumentSnapshot.Xlsx(currentSnapshot.workbook.copy(sheets = list)))
                            },
                            onAiPatch = { patchTargetId = sheet.id }
                        )
                    }
                }
            }
        }
    }

    // Rename Title Dialog
    if (editingTitleDialog) {
        AlertDialog(
            onDismissRequest = { editingTitleDialog = false },
            title = { Text("Título del documento", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = colors.onSurface) },
            text = {
                OutlinedTextField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it },
                    singleLine = true,
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (titleDraft.isNotBlank()) {
                            commitSnapshot(currentSnapshot.withTitle(titleDraft.trim()))
                        }
                        editingTitleDialog = false
                    },
                    shape = KofuDesignSystem.ButtonShape
                ) { Text("Aplicar", fontSize = 12.sp) }
            },
            dismissButton = {
                TextButton(onClick = { editingTitleDialog = false }) { Text("Cancelar", fontSize = 12.sp) }
            },
            containerColor = colors.surface,
            shape = KofuDesignSystem.DialogShape
        )
    }

    // Edit DocxBlock Dialog (text, heading levels 1-5, lists, table cells)
    editingDocxBlock?.let { block ->
        if (currentSnapshot is NoriDocumentSnapshot.Docx) {
            DocxBlockEditDialog(
                block = block,
                onDismiss = { editingDocxBlock = null },
                onSave = { updatedBlock ->
                    val updatedList = currentSnapshot.doc.blocks.map { if (it.id == block.id) updatedBlock else it }
                    commitSnapshot(NoriDocumentSnapshot.Docx(currentSnapshot.doc.copy(blocks = updatedList)))
                    editingDocxBlock = null
                }
            )
        }
    }

    // Edit PptxSlide Dialog (title, subtitle, body, bullets, speaker notes)
    editingPptxSlide?.let { slide ->
        if (currentSnapshot is NoriDocumentSnapshot.Pptx) {
            PptxSlideEditDialog(
                slide = slide,
                onDismiss = { editingPptxSlide = null },
                onSave = { updatedSlide ->
                    val updatedList = currentSnapshot.deck.slides.map { if (it.id == slide.id) updatedSlide else it }
                    commitSnapshot(NoriDocumentSnapshot.Pptx(currentSnapshot.deck.copy(slides = updatedList)))
                    editingPptxSlide = null
                }
            )
        }
    }

    // Edit XlsxSheet Dialog (name, headers, table cells & formulas)
    editingXlsxSheet?.let { sheet ->
        if (currentSnapshot is NoriDocumentSnapshot.Xlsx) {
            XlsxSheetEditDialog(
                sheet = sheet,
                onDismiss = { editingXlsxSheet = null },
                onSave = { updatedSheet ->
                    val updatedList = currentSnapshot.workbook.sheets.map { if (it.id == sheet.id) updatedSheet else it }
                    commitSnapshot(NoriDocumentSnapshot.Xlsx(currentSnapshot.workbook.copy(sheets = updatedList)))
                    editingXlsxSheet = null
                }
            )
        }
    }

    // Per-block AI Patch Dialog ("Reescribir / Expandir / Corregir a APA 7")
    patchTargetId?.let { targetId ->
        AiPatchPromptDialog(
            targetId = targetId,
            onDismiss = { patchTargetId = null },
            onApplyInstruction = { instruction ->
                patchTargetId = null
                NoriEditorPatchHub.launchTargetPatch(
                    context = context,
                    orchestrator = orchestrator,
                    docId = docId,
                    snapshot = currentSnapshot,
                    targetId = targetId,
                    instruction = instruction
                )
            }
        )
    }
}

@Composable
private fun DocxBlockEditorCard(
    block: DocxBlock,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isPatching: Boolean,
    onEdit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onAiPatch: () -> Unit
) {
    val colors = LocalKofuColors.current
    val kindBadge = when (block.kind) {
        DocxBlockKind.HEADING -> "H${block.level ?: 1}"
        else -> block.kind.wireName.uppercase(Locale.US)
    }

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, if (isPatching) colors.warningAccent else colors.divider),
        modifier = Modifier
            .fillMaxWidth()
            .clip(KofuDesignSystem.CardShape)
            .clickable { onEdit() }
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = colors.accentSoft, shape = KofuDesignSystem.ButtonShape) {
                        Text(
                            text = kindBadge,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = block.id,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceMuted
                    )
                }

                ElementActionStrip(
                    canMoveUp = canMoveUp,
                    canMoveDown = canMoveDown,
                    onEdit = onEdit,
                    onMoveUp = onMoveUp,
                    onMoveDown = onMoveDown,
                    onDelete = onDelete
                )
            }

            // Preview content
            when (block.kind) {
                DocxBlockKind.BULLETS, DocxBlockKind.NUMBERED_LIST -> {
                    block.items.orEmpty().forEachIndexed { i, it ->
                        val prefix = if (block.kind == DocxBlockKind.NUMBERED_LIST) "${i + 1}." else "•"
                        Text("$prefix $it", fontSize = 11.5.sp, color = colors.onSurface)
                    }
                }
                DocxBlockKind.TABLE -> {
                    if (!block.tableNumber.isNullOrBlank() || !block.text.isNullOrBlank()) {
                        Text(
                            text = listOfNotNull(block.tableNumber, block.text).joinToString(" — "),
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface
                        )
                    }
                    val headers = block.headers.orEmpty()
                    if (headers.isNotEmpty()) {
                        Text(
                            text = headers.joinToString(" | "),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = colors.accentSecondary
                        )
                    }
                    block.rows.orEmpty().take(5).forEach { r ->
                        Text(
                            text = r.joinToString(" | "),
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    if (!block.tableNote.isNullOrBlank()) {
                        Text(block.tableNote, fontSize = 9.5.sp, color = colors.onSurfaceMuted)
                    }
                }
                else -> {
                    val fontSize = if (block.kind == DocxBlockKind.HEADING) {
                        when (block.level ?: 1) {
                            1 -> 15.sp
                            2 -> 14.sp
                            else -> 13.sp
                        }
                    } else 12.sp
                    Text(
                        text = block.text.orEmpty().ifBlank { "(Vacío — toca para editar)" },
                        fontSize = fontSize,
                        fontWeight = if (block.kind == DocxBlockKind.HEADING || block.kind == DocxBlockKind.DOCUMENT_TITLE) FontWeight.Bold else FontWeight.Normal,
                        color = colors.onSurface,
                        lineHeight = (fontSize.value + 5).sp
                    )
                }
            }

            // Per-block AI Patch CTA
            AiPatchButtonRow(isPatching = isPatching, onClick = onAiPatch)
        }
    }
}

@Composable
private fun PptxSlideEditorCard(
    slide: PptxSlide,
    slideNumber: Int,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isPatching: Boolean,
    onEdit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onAiPatch: () -> Unit
) {
    val colors = LocalKofuColors.current

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, if (isPatching) colors.warningAccent else colors.divider),
        modifier = Modifier
            .fillMaxWidth()
            .clip(KofuDesignSystem.CardShape)
            .clickable { onEdit() }
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = colors.accentSoft, shape = KofuDesignSystem.ButtonShape) {
                        Text(
                            text = "SLIDE $slideNumber",
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                    Text(slide.id, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceMuted)
                }
                ElementActionStrip(canMoveUp, canMoveDown, onEdit, onMoveUp, onMoveDown, onDelete)
            }

            Text(text = slide.title.ifBlank { "(Sin título)" }, fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
            if (!slide.subtitle.isNullOrBlank()) {
                Text(text = slide.subtitle, fontSize = 11.sp, color = colors.onSurfaceSecondary)
            }
            if (slide.body.isNotBlank()) {
                Text(text = slide.body, fontSize = 11.5.sp, color = colors.onSurface)
            }
            slide.bullets.forEach { b ->
                Text(text = "• $b", fontSize = 11.sp, color = colors.onSurface)
            }
            if (!slide.notes.isNullOrBlank()) {
                Surface(color = colors.surfaceVariant, shape = KofuDesignSystem.ButtonShape, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = "Notas del orador: ${slide.notes}",
                        fontSize = 10.sp,
                        color = colors.onSurfaceSecondary,
                        modifier = Modifier.padding(6.dp)
                    )
                }
            }

            AiPatchButtonRow(isPatching = isPatching, onClick = onAiPatch)
        }
    }
}

@Composable
private fun XlsxSheetEditorCard(
    sheet: XlsxSheet,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    isPatching: Boolean,
    onEdit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
    onAiPatch: () -> Unit
) {
    val colors = LocalKofuColors.current

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, if (isPatching) colors.warningAccent else colors.divider),
        modifier = Modifier
            .fillMaxWidth()
            .clip(KofuDesignSystem.CardShape)
            .clickable { onEdit() }
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = colors.accentSoft, shape = KofuDesignSystem.ButtonShape) {
                        Text(
                            text = sheet.name,
                            fontSize = 9.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Text(sheet.id, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceMuted)
                }
                ElementActionStrip(canMoveUp, canMoveDown, onEdit, onMoveUp, onMoveDown, onDelete)
            }

            if (sheet.headers.isNotEmpty()) {
                Text(
                    text = sheet.headers.joinToString(" | "),
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    color = colors.accentSecondary
                )
            }
            sheet.rows.take(8).forEach { r ->
                Text(
                    text = r.joinToString(" | ") { it?.toString() ?: "" },
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (!sheet.formulas.isNullOrEmpty()) {
                Text(
                    text = "Fórmulas: ${sheet.formulas.entries.joinToString(", ") { "${it.key}=${it.value}" }}",
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = colors.successAccent
                )
            }

            AiPatchButtonRow(isPatching = isPatching, onClick = onAiPatch)
        }
    }
}

@Composable
private fun ElementActionStrip(
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onEdit: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalKofuColors.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onEdit, modifier = Modifier.size(26.dp)) {
            Icon(Icons.Default.Edit, contentDescription = "Editar", tint = colors.onSurfaceSecondary, modifier = Modifier.size(14.dp))
        }
        IconButton(onClick = onMoveUp, enabled = canMoveUp, modifier = Modifier.size(26.dp)) {
            Icon(
                Icons.Default.ArrowUpward,
                contentDescription = "Subir",
                tint = if (canMoveUp) colors.onSurfaceSecondary else colors.onSurfaceMuted,
                modifier = Modifier.size(14.dp)
            )
        }
        IconButton(onClick = onMoveDown, enabled = canMoveDown, modifier = Modifier.size(26.dp)) {
            Icon(
                Icons.Default.ArrowDownward,
                contentDescription = "Bajar",
                tint = if (canMoveDown) colors.onSurfaceSecondary else colors.onSurfaceMuted,
                modifier = Modifier.size(14.dp)
            )
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(26.dp)) {
            Icon(Icons.Default.Delete, contentDescription = "Eliminar", tint = colors.errorAccent, modifier = Modifier.size(14.dp))
        }
    }
}

@Composable
private fun AiPatchButtonRow(
    isPatching: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalKofuColors.current
    Surface(
        color = colors.surfaceVariant,
        shape = KofuDesignSystem.ButtonShape,
        border = BorderStroke(1.dp, colors.divider),
        modifier = Modifier
            .clip(KofuDesignSystem.ButtonShape)
            .clickable(enabled = !isPatching) { onClick() }
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Icon(Icons.Default.AutoAwesome, contentDescription = null, tint = colors.accent, modifier = Modifier.size(13.dp))
            Text(
                text = if (isPatching) "Aplicando parche IA..." else "Reescribir / Expandir / Corregir a APA 7",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = colors.onSurface
            )
        }
    }
}

@Composable
private fun DocxBlockEditDialog(
    block: DocxBlock,
    onDismiss: () -> Unit,
    onSave: (DocxBlock) -> Unit
) {
    val colors = LocalKofuColors.current
    val kind = block.kind
    var text by remember { mutableStateOf(block.text.orEmpty()) }
    var level by remember { mutableIntStateOf(block.level ?: 1) }
    var listText by remember { mutableStateOf(block.items.orEmpty().joinToString("\n")) }
    var tableNumber by remember { mutableStateOf(block.tableNumber.orEmpty()) }
    var tableNote by remember { mutableStateOf(block.tableNote.orEmpty()) }
    var headersText by remember { mutableStateOf(block.headers.orEmpty().joinToString(" | ")) }
    val tableRows = remember {
        mutableStateListOf<List<String>>().apply {
            addAll(block.rows.orEmpty())
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("Editar ${block.id}", fontWeight = FontWeight.Bold, fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = colors.onSurface)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Heading levels 1-5 selector
                if (kind == DocxBlockKind.HEADING) {
                    Text("NIVEL DE ENCABEZADO (APA 7 · 1–5)", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        (1..5).forEach { lvl ->
                            val selected = level == lvl
                            Surface(
                                color = if (selected) colors.accentSoft else colors.surfaceVariant,
                                shape = KofuDesignSystem.ButtonShape,
                                border = BorderStroke(1.dp, if (selected) colors.accent else colors.divider),
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(KofuDesignSystem.ButtonShape)
                                    .clickable { level = lvl }
                            ) {
                                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 6.dp)) {
                                    Text("H$lvl", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                                }
                            }
                        }
                    }
                }

                when (kind) {
                    DocxBlockKind.BULLETS, DocxBlockKind.NUMBERED_LIST -> {
                        Text("ELEMENTOS (1 por línea)", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                        OutlinedTextField(
                            value = listText,
                            onValueChange = { listText = it },
                            minLines = 5,
                            maxLines = 10,
                            shape = KofuDesignSystem.InputShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    DocxBlockKind.TABLE -> {
                        OutlinedTextField(
                            value = tableNumber,
                            onValueChange = { tableNumber = it },
                            label = { Text("Número (ej. Tabla 1)", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("Título de tabla", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = headersText,
                            onValueChange = { headersText = it },
                            label = { Text("Encabezados (separados por |)", fontSize = 10.sp) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Text("CELDAS DE FILAS", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                        tableRows.forEachIndexed { rIdx, rowCells ->
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                rowCells.forEachIndexed { cIdx, cellVal ->
                                    OutlinedTextField(
                                        value = cellVal,
                                        onValueChange = { newVal ->
                                            val updatedRow = rowCells.toMutableList().apply { set(cIdx, newVal) }
                                            tableRows[rIdx] = updatedRow
                                        },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                        }
                        TextButton(onClick = {
                            val colCount = headersText.split("|").size.coerceAtLeast(2)
                            tableRows.add(List(colCount) { "" })
                        }) {
                            Text("+ Agregar fila", fontSize = 11.sp)
                        }
                        OutlinedTextField(
                            value = tableNote,
                            onValueChange = { tableNote = it },
                            label = { Text("Nota APA 7", fontSize = 10.sp) },
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    else -> {
                        OutlinedTextField(
                            value = text,
                            onValueChange = { text = it },
                            label = { Text("Texto", fontSize = 10.sp) },
                            minLines = 4,
                            maxLines = 10,
                            shape = KofuDesignSystem.InputShape,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val updated = when (kind) {
                        DocxBlockKind.HEADING -> block.copy(kind = kind, level = level.coerceIn(1, 5), text = text)
                        DocxBlockKind.BULLETS, DocxBlockKind.NUMBERED_LIST -> block.copy(
                            kind = kind,
                            items = listText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                        )
                        DocxBlockKind.TABLE -> block.copy(
                            kind = kind,
                            tableNumber = tableNumber.ifBlank { null },
                            text = text.ifBlank { null },
                            headers = headersText.split("|").map { it.trim() }.filter { it.isNotEmpty() },
                            rows = tableRows.toList(),
                            tableNote = tableNote.ifBlank { null }
                        )
                        else -> block.copy(kind = kind, text = text)
                    }
                    onSave(updated)
                },
                shape = KofuDesignSystem.ButtonShape
            ) { Text("Guardar", fontSize = 12.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", fontSize = 12.sp) }
        },
        containerColor = colors.surface,
        shape = KofuDesignSystem.DialogShape
    )
}

@Composable
private fun PptxSlideEditDialog(
    slide: PptxSlide,
    onDismiss: () -> Unit,
    onSave: (PptxSlide) -> Unit
) {
    val colors = LocalKofuColors.current
    var title by remember { mutableStateOf(slide.title) }
    var subtitle by remember { mutableStateOf(slide.subtitle.orEmpty()) }
    var body by remember { mutableStateOf(slide.body) }
    var bulletsText by remember { mutableStateOf(slide.bullets.joinToString("\n")) }
    var notes by remember { mutableStateOf(slide.notes.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Editar ${slide.id}", fontWeight = FontWeight.Bold, fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = colors.onSurface) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Título", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = subtitle, onValueChange = { subtitle = it }, label = { Text("Subtítulo", fontSize = 10.sp) }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = body, onValueChange = { body = it }, label = { Text("Cuerpo", fontSize = 10.sp) }, minLines = 2, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = bulletsText,
                    onValueChange = { bulletsText = it },
                    label = { Text("Viñetas (1 por línea)", fontSize = 10.sp) },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notas del orador", fontSize = 10.sp) },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(
                        slide.copy(
                            title = title.trim(),
                            subtitle = subtitle.trim().ifBlank { null },
                            body = body.trim(),
                            bullets = bulletsText.lines().map { it.trim() }.filter { it.isNotEmpty() },
                            notes = notes.trim().ifBlank { null }
                        )
                    )
                },
                shape = KofuDesignSystem.ButtonShape
            ) { Text("Guardar", fontSize = 12.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", fontSize = 12.sp) }
        },
        containerColor = colors.surface,
        shape = KofuDesignSystem.DialogShape
    )
}

@Composable
private fun XlsxSheetEditDialog(
    sheet: XlsxSheet,
    onDismiss: () -> Unit,
    onSave: (XlsxSheet) -> Unit
) {
    val colors = LocalKofuColors.current
    var name by remember { mutableStateOf(sheet.name) }
    var headersText by remember { mutableStateOf(sheet.headers.joinToString(" | ")) }
    val editableRows = remember {
        mutableStateListOf<List<String>>().apply {
            sheet.rows.forEach { r -> add(r.map { it?.toString() ?: "" }) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Editar hoja ${sheet.id}", fontWeight = FontWeight.Bold, fontSize = 14.sp, fontFamily = FontFamily.Monospace, color = colors.onSurface) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(340.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nombre de hoja (<=31)", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = headersText, onValueChange = { headersText = it }, label = { Text("Encabezados (|)", fontSize = 10.sp) }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("CELDAS (admite números y fórmulas =SUM(...))", fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                editableRows.forEachIndexed { rIdx, rowCells ->
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        rowCells.forEachIndexed { cIdx, cellText ->
                            OutlinedTextField(
                                value = cellText,
                                onValueChange = { newVal ->
                                    val updatedRow = rowCells.toMutableList().apply { set(cIdx, newVal) }
                                    editableRows[rIdx] = updatedRow
                                },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }
                TextButton(onClick = {
                    val cols = headersText.split("|").size.coerceAtLeast(2)
                    editableRows.add(List(cols) { "" })
                }) {
                    Text("+ Agregar fila", fontSize = 11.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val typedRows: List<List<Any?>> = editableRows.map { row ->
                        row.map { raw ->
                            val t = raw.trim()
                            when {
                                t.isEmpty() -> ""
                                t.startsWith("=") -> t
                                t.toLongOrNull() != null -> t.toLong()
                                t.toDoubleOrNull() != null -> t.toDouble()
                                else -> t
                            }
                        }
                    }
                    onSave(
                        sheet.copy(
                            name = name.trim().take(31).ifBlank { sheet.name },
                            headers = headersText.split("|").map { it.trim() }.filter { it.isNotEmpty() },
                            rows = typedRows
                        )
                    )
                },
                shape = KofuDesignSystem.ButtonShape
            ) { Text("Guardar", fontSize = 12.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", fontSize = 12.sp) }
        },
        containerColor = colors.surface,
        shape = KofuDesignSystem.DialogShape
    )
}

@Composable
private fun AiPatchPromptDialog(
    targetId: String,
    onDismiss: () -> Unit,
    onApplyInstruction: (String) -> Unit
) {
    val colors = LocalKofuColors.current
    var customInstruction by remember { mutableStateOf("") }
    val presets = listOf(
        "Reescribir con mayor claridad y precisión técnica",
        "Expandir con mayor profundidad analítica y evidencia RAG",
        "Corregir a estilo académico APA 7 (tercera persona y citas formales)"
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Parche IA puntual ($targetId)",
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurface
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Nori-Muda regenerará únicamente $targetId sin modificar bloques hermanos. Puedes deshacer el cambio con Undo.",
                    fontSize = 11.sp,
                    color = colors.onSurfaceSecondary
                )
                presets.forEach { preset ->
                    Surface(
                        color = colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        border = BorderStroke(1.dp, colors.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { onApplyInstruction(preset) }
                    ) {
                        Text(
                            text = preset,
                            fontSize = 11.5.sp,
                            color = colors.onSurface,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)
                        )
                    }
                }
                OutlinedTextField(
                    value = customInstruction,
                    onValueChange = { customInstruction = it },
                    placeholder = { Text("O escribe una instrucción personalizada...", fontSize = 11.5.sp) },
                    minLines = 2,
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                enabled = customInstruction.isNotBlank(),
                onClick = { onApplyInstruction(customInstruction.trim()) },
                shape = KofuDesignSystem.ButtonShape
            ) { Text("Aplicar", fontSize = 12.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancelar", fontSize = 12.sp) }
        },
        containerColor = colors.surface,
        shape = KofuDesignSystem.DialogShape
    )
}
