package com.kofu.assistant.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.kofu.assistant.NoriFileActions
import com.kofu.assistant.docs.DocumentLengthPreset
import com.kofu.assistant.docs.NoriDocFormat
import com.kofu.assistant.docs.NoriDocumentOrchestrator
import com.kofu.assistant.docs.StoredDocumentMeta
import com.kofu.assistant.service.NoriJobCheckpoint
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.LocalKofuColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DocumentsScreen(
    orchestrator: NoriDocumentOrchestrator,
    selectedTemplatePath: String? = null,
    selectedTemplateName: String? = null,
    selectedStyleGuideId: String? = null,
    onOpenEditor: (String) -> Unit,
    onNavigateToChat: () -> Unit = {}
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var formatFilter by rememberSaveable { mutableStateOf<NoriDocFormat?>(null) }
    var refreshTrigger by remember { mutableIntStateOf(0) }
    var showWizardModal by remember { mutableStateOf(false) }

    var renameTarget by remember { mutableStateOf<StoredDocumentMeta?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<StoredDocumentMeta?>(null) }

    val activeProgress by orchestrator.progress.collectAsState()
    val lastResult by orchestrator.lastResult.collectAsState()

    // Refresh library whenever a document job finishes
    LaunchedEffect(lastResult) {
        refreshTrigger++
    }

    val recoverableCheckpoints: List<NoriJobCheckpoint> = remember(refreshTrigger, activeProgress) {
        orchestrator.checkpoints.listRecoverable()
    }
    val documents: List<StoredDocumentMeta> = remember(refreshTrigger, formatFilter, searchQuery) {
        orchestrator.documents.listAll(formatFilter = formatFilter, query = searchQuery)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top Header
            Surface(color = colors.surface, modifier = Modifier.fillMaxWidth()) {
                Column {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "DOCUMENTOS",
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                fontSize = 15.sp,
                                letterSpacing = 1.sp,
                                color = colors.onSurface
                            )
                            Text(
                                text = "${documents.size} en biblioteca · ${recoverableCheckpoints.size} recuperable(s)",
                                fontSize = 11.sp,
                                color = colors.onSurfaceSecondary
                            )
                        }
                        IconButton(onClick = { refreshTrigger++ }, modifier = Modifier.size(32.dp)) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Actualizar",
                                tint = colors.onSurfaceSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = colors.divider, thickness = 1.dp)
                }
            }

            // Search bar & Format filter chips
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    singleLine = true,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Default.Search,
                            contentDescription = null,
                            tint = colors.onSurfaceSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }, modifier = Modifier.size(24.dp)) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Limpiar búsqueda",
                                    tint = colors.onSurfaceMuted,
                                    modifier = Modifier.size(15.dp)
                                )
                            }
                        }
                    },
                    placeholder = {
                        Text("Buscar por título...", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                    },
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = colors.inputBackground,
                        unfocusedContainerColor = colors.inputBackground,
                        focusedTextColor = colors.onSurface,
                        unfocusedTextColor = colors.onSurface,
                        focusedBorderColor = colors.inputBorderFocused,
                        unfocusedBorderColor = colors.inputBorder
                    )
                )

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FormatFilterChip(
                        label = "Todos",
                        selected = formatFilter == null,
                        onClick = { formatFilter = null }
                    )
                    NoriDocFormat.entries.forEach { fmt ->
                        FormatFilterChip(
                            label = fmt.displayLabel,
                            selected = formatFilter == fmt,
                            onClick = { formatFilter = fmt }
                        )
                    }
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 84.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // SECTION 1: Recuperables / En progreso (from NoriCheckpointStore)
                if (recoverableCheckpoints.isNotEmpty()) {
                    item(key = "header_recoverable") {
                        Text(
                            text = "RECUPERABLES / EN PROGRESO",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 0.8.sp,
                            color = colors.warningAccent
                        )
                    }

                    items(recoverableCheckpoints, key = { "cp_${it.jobId}" }) { cp ->
                        CheckpointRecoveryCard(
                            checkpoint = cp,
                            onResume = {
                                NoriChatHub.resumeCheckpoint(
                                    context = context,
                                    orchestrator = orchestrator,
                                    jobId = cp.jobId,
                                    title = cp.title
                                )
                                onNavigateToChat()
                            },
                            onDiscard = {
                                orchestrator.checkpoints.delete(cp.jobId)
                                refreshTrigger++
                            }
                        )
                    }

                    item(key = "divider_rec") {
                        HorizontalDivider(color = colors.divider, thickness = 1.dp)
                    }
                }

                // SECTION 2: Local Library
                item(key = "header_library") {
                    Text(
                        text = "BIBLIOTECA LOCAL",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 0.8.sp,
                        color = colors.onSurfaceSecondary
                    )
                }

                if (documents.isEmpty()) {
                    item(key = "empty_library") {
                        Surface(
                            color = colors.surface,
                            shape = KofuDesignSystem.CardShape,
                            border = BorderStroke(1.dp, colors.divider),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Description,
                                    contentDescription = null,
                                    tint = colors.onSurfaceMuted,
                                    modifier = Modifier.size(28.dp)
                                )
                                Text(
                                    text = "Sin documentos guardados todavía",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface
                                )
                                Text(
                                    text = "Pulsa \"+ Nuevo documento\" o pídelo directamente en el Chat.",
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceSecondary
                                )
                            }
                        }
                    }
                } else {
                    items(documents, key = { it.docId }) { meta ->
                        LibraryDocumentCard(
                            meta = meta,
                            onOpenEditor = { onOpenEditor(meta.docId) },
                            onRename = {
                                renameTarget = meta
                                renameText = meta.title
                            },
                            onDuplicate = {
                                orchestrator.documents.duplicate(meta.docId)
                                refreshTrigger++
                                Toast.makeText(context, "Documento duplicado", Toast.LENGTH_SHORT).show()
                            },
                            onShare = {
                                NoriChatHub.exportCardAndRun(
                                    context = context,
                                    orchestrator = orchestrator,
                                    docId = meta.docId,
                                    extension = meta.format.extension,
                                    share = true
                                )
                            },
                            onDelete = { deleteTarget = meta }
                        )
                    }
                }
            }
        }

        // FAB "+ Nuevo documento"
        ExtendedFloatingActionButton(
            onClick = { showWizardModal = true },
            containerColor = colors.accent,
            contentColor = colors.sendButtonText,
            shape = KofuDesignSystem.CardShape,
            icon = { Icon(Icons.Default.Add, contentDescription = null) },
            text = { Text("Nuevo documento", fontWeight = FontWeight.Bold, fontSize = 12.sp) },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        )
    }

    // Rename Dialog
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Renombrar documento", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = colors.onSurface) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        orchestrator.documents.rename(target.docId, renameText)
                        renameTarget = null
                        refreshTrigger++
                    },
                    shape = KofuDesignSystem.ButtonShape
                ) {
                    Text("Guardar", fontSize = 12.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) {
                    Text("Cancelar", color = colors.onSurfaceSecondary, fontSize = 12.sp)
                }
            },
            containerColor = colors.surface,
            shape = KofuDesignSystem.DialogShape
        )
    }

    // Delete Confirmation Dialog
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Eliminar documento", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = colors.onSurface) },
            text = {
                Text(
                    text = "¿Eliminar \"${target.title}\" permanentemente de la biblioteca local?",
                    fontSize = 12.sp,
                    color = colors.onSurfaceSecondary
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        orchestrator.documents.delete(target.docId)
                        deleteTarget = null
                        refreshTrigger++
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorAccent),
                    shape = KofuDesignSystem.ButtonShape
                ) {
                    Text("Eliminar", fontSize = 12.sp)
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) {
                    Text("Cancelar", color = colors.onSurfaceSecondary, fontSize = 12.sp)
                }
            },
            containerColor = colors.surface,
            shape = KofuDesignSystem.DialogShape
        )
    }

    // Quick Document Wizard Modal
    if (showWizardModal) {
        NewDocumentWizardDialog(
            orchestrator = orchestrator,
            initialTemplatePath = selectedTemplatePath,
            initialTemplateName = selectedTemplateName,
            initialStyleGuideId = selectedStyleGuideId,
            onDismiss = { showWizardModal = false },
            onStartGeneration = { fmt, topic, length, tplPath, tplName, guideId ->
                showWizardModal = false
                NoriChatHub.launchDocumentGeneration(
                    context = context,
                    orchestrator = orchestrator,
                    topic = topic,
                    format = fmt,
                    length = length,
                    templatePath = tplPath,
                    templateName = tplName,
                    styleGuideId = guideId
                )
                onNavigateToChat()
            }
        )
    }
}

@Composable
private fun FormatFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val colors = LocalKofuColors.current
    Surface(
        color = if (selected) colors.accentSoft else colors.surfaceVariant,
        shape = KofuDesignSystem.PillShape,
        border = BorderStroke(1.dp, if (selected) colors.accent else colors.divider),
        modifier = Modifier
            .clip(KofuDesignSystem.PillShape)
            .clickable { onClick() }
    ) {
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) colors.onSurface else colors.onSurfaceSecondary,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
        )
    }
}

@Composable
private fun CheckpointRecoveryCard(
    checkpoint: NoriJobCheckpoint,
    onResume: () -> Unit,
    onDiscard: () -> Unit
) {
    val colors = LocalKofuColors.current
    val fraction = if (checkpoint.totalSections > 0) {
        (checkpoint.currentSectionIndex.toFloat() / checkpoint.totalSections.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Surface(
        color = colors.surfaceElevated,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.warningAccent.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.Restore,
                        contentDescription = null,
                        tint = colors.warningAccent,
                        modifier = Modifier.size(16.dp)
                    )
                    Text(
                        text = checkpoint.title,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = checkpoint.status.name,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    color = colors.warningAccent
                )
            }

            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp),
                color = colors.warningAccent,
                trackColor = colors.inputBackground
            )

            Text(
                text = "Sección ${checkpoint.currentSectionIndex}/${checkpoint.totalSections} · ${checkpoint.format.uppercase(Locale.US)}${checkpoint.lastError?.let { " · $it" } ?: ""}",
                fontSize = 10.5.sp,
                color = colors.onSurfaceSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onResume,
                    shape = KofuDesignSystem.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.sendButtonText
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    modifier = Modifier.height(32.dp)
                ) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Reanudar", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }

                TextButton(
                    onClick = onDiscard,
                    modifier = Modifier.height(32.dp)
                ) {
                    Text("Descartar", fontSize = 11.sp, color = colors.errorAccent)
                }
            }
        }
    }
}

@Composable
private fun LibraryDocumentCard(
    meta: StoredDocumentMeta,
    onOpenEditor: () -> Unit,
    onRename: () -> Unit,
    onDuplicate: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = LocalKofuColors.current
    var menuExpanded by remember { mutableStateOf(false) }
    val dateLabel = remember(meta.updatedAtMs) {
        SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(meta.updatedAtMs))
    }

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.divider),
        modifier = Modifier
            .fillMaxWidth()
            .clip(KofuDesignSystem.CardShape)
            .clickable { onOpenEditor() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Surface(
                        color = colors.accentSoft,
                        shape = KofuDesignSystem.ButtonShape
                    ) {
                        Text(
                            text = meta.format.extension.uppercase(Locale.US),
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                    Text(
                        text = meta.title,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = "${meta.pageCount} págs · ${meta.wordCount} palabras · $dateLabel",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    color = colors.onSurfaceSecondary
                )
                if (meta.ragSources.isNotEmpty()) {
                    Text(
                        text = "${meta.ragSources.size} fuente(s) RAG verificadas",
                        fontSize = 10.sp,
                        color = colors.onSurfaceMuted
                    )
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onShare, modifier = Modifier.size(30.dp)) {
                    Icon(
                        imageVector = Icons.Default.Share,
                        contentDescription = "Compartir",
                        tint = colors.onSurfaceSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                Box {
                    IconButton(onClick = { menuExpanded = true }, modifier = Modifier.size(30.dp)) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Más opciones",
                            tint = colors.onSurfaceSecondary,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text("Abrir en Editor") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onOpenEditor()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Renombrar") },
                            leadingIcon = { Icon(Icons.Default.Description, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Duplicar") },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onDuplicate()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Compartir") },
                            leadingIcon = { Icon(Icons.Default.Share, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onShare()
                            }
                        )
                        HorizontalDivider()
                        DropdownMenuItem(
                            text = { Text("Eliminar", color = colors.errorAccent) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = colors.errorAccent)
                            },
                            onClick = {
                                menuExpanded = false
                                onDelete()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NewDocumentWizardDialog(
    orchestrator: NoriDocumentOrchestrator,
    initialTemplatePath: String?,
    initialTemplateName: String?,
    initialStyleGuideId: String?,
    onDismiss: () -> Unit,
    onStartGeneration: (
        format: NoriDocFormat,
        topic: String,
        length: DocumentLengthPreset,
        templatePath: String?,
        templateName: String?,
        styleGuideId: String?
    ) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current

    var format by remember { mutableStateOf(NoriDocFormat.DOCX) }
    var topic by remember { mutableStateOf("") }
    var length by remember { mutableStateOf(DocumentLengthPreset.SHORT) }
    var pickedTemplatePath by remember { mutableStateOf(initialTemplatePath) }
    var pickedTemplateName by remember { mutableStateOf(initialTemplateName) }
    var pickedStyleGuideId by remember { mutableStateOf(initialStyleGuideId) }

    val attachRevision by NoriChatHub.attachmentsRevision.collectAsState()
    val attachments = remember(attachRevision) { orchestrator.attachments.listAttachments() }
    val installedTemplates = remember(format) { orchestrator.templates.listInstalledTemplates(format) }
    val styleGuides = remember { orchestrator.templates.loadStyleGuides() }

    val attachLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            NoriChatHub.attachFileUriAsync(context, orchestrator, uri) { msg ->
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = colors.surface,
            shape = KofuDesignSystem.DialogShape,
            border = BorderStroke(1.dp, colors.divider),
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 20.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(14.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "NUEVO DOCUMENTO",
                        fontWeight = FontWeight.Black,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 14.sp,
                        color = colors.onSurface
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Cerrar", tint = colors.onSurfaceSecondary)
                    }
                }

                HorizontalDivider(color = colors.divider)

                // 1. Format
                Text("1. FORMATO", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    NoriDocFormat.entries.forEach { fmt ->
                        val selected = format == fmt
                        Surface(
                            color = if (selected) colors.accentSoft else colors.surfaceVariant,
                            shape = KofuDesignSystem.ButtonShape,
                            border = BorderStroke(1.dp, if (selected) colors.accent else colors.divider),
                            modifier = Modifier
                                .weight(1f)
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable {
                                    format = fmt
                                    pickedTemplatePath = null
                                    pickedTemplateName = null
                                }
                        ) {
                            Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 7.dp)) {
                                Text(
                                    text = fmt.extension.uppercase(Locale.US),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = colors.onSurface
                                )
                            }
                        }
                    }
                }

                // 2. Topic
                Text("2. TEMA / INSTRUCCIÓN", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    placeholder = { Text("Ej. Impacto de la IA generativa en educación superior (APA 7)...", fontSize = 12.sp) },
                    minLines = 2,
                    maxLines = 4,
                    shape = KofuDesignSystem.InputShape,
                    modifier = Modifier.fillMaxWidth()
                )

                // 3. Length (Corto 2-4p / Medio 6-10p / Largo 15-17p)
                Text("3. EXTENSIÓN", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DocumentLengthPreset.entries.forEach { preset ->
                        val selected = length == preset
                        Surface(
                            color = if (selected) colors.accentSoft else colors.surfaceVariant,
                            shape = KofuDesignSystem.ButtonShape,
                            border = BorderStroke(1.dp, if (selected) colors.accent else colors.divider),
                            modifier = Modifier
                                .weight(1f)
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable { length = preset }
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(vertical = 6.dp, horizontal = 4.dp)
                            ) {
                                Text(preset.displayLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = colors.onSurface)
                                Text(preset.pageRangeLabel, fontSize = 9.5.sp, color = colors.onSurfaceSecondary)
                            }
                        }
                    }
                }

                // OEM Battery guide hint for long (>5 section) docs
                if (length != DocumentLengthPreset.SHORT) {
                    Surface(
                        color = colors.surfaceVariant,
                        shape = KofuDesignSystem.ButtonShape,
                        border = BorderStroke(1.dp, colors.warningAccent.copy(alpha = 0.5f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable { NoriFileActions.openBatteryOptimizationSettings(context) }
                    ) {
                        Row(
                            modifier = Modifier.padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.BatteryAlert, contentDescription = null, tint = colors.warningAccent, modifier = Modifier.size(15.dp))
                            Text(
                                text = "Documento largo (>5 secciones): toca aquí para revisar optimización de batería OEM.",
                                fontSize = 10.sp,
                                color = colors.onSurfaceSecondary
                            )
                        }
                    }
                }

                // 4. Template & Style Guide
                Text("4. PLANTILLA Y GUÍA EDITORIAL", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, color = colors.onSurfaceSecondary)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FormatFilterChip(
                        label = "APA 7 Integrada",
                        selected = pickedTemplatePath == null,
                        onClick = {
                            pickedTemplatePath = null
                            pickedTemplateName = null
                        }
                    )
                    installedTemplates.forEach { tpl ->
                        FormatFilterChip(
                            label = tpl.title,
                            selected = pickedTemplatePath == tpl.localPath,
                            onClick = {
                                pickedTemplatePath = tpl.localPath
                                pickedTemplateName = tpl.title
                            }
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    styleGuides.take(8).forEach { guide ->
                        FormatFilterChip(
                            label = guide.label,
                            selected = pickedStyleGuideId == guide.id,
                            onClick = { pickedStyleGuideId = guide.id }
                        )
                    }
                }

                // 5. Attached Sources
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "5. FUENTES ADJUNTAS (${attachments.size})",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceSecondary
                    )
                    TextButton(
                        onClick = { attachLauncher.launch(arrayOf("*/*")) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) {
                        Icon(Icons.Default.AttachFile, contentDescription = null, modifier = Modifier.size(14.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Adjuntar", fontSize = 11.sp)
                    }
                }
                if (attachments.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        attachments.forEach { src ->
                            Surface(
                                color = colors.surfaceVariant,
                                shape = KofuDesignSystem.PillShape,
                                border = BorderStroke(1.dp, colors.divider)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(src.filename, fontSize = 10.sp, color = colors.onSurface)
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Quitar",
                                        tint = colors.onSurfaceMuted,
                                        modifier = Modifier
                                            .size(12.dp)
                                            .clickable {
                                                orchestrator.attachments.removeAttachment(src.id)
                                                NoriChatHub.bumpAttachmentsRevision()
                                            }
                                    )
                                }
                            }
                        }
                    }
                }

                HorizontalDivider(color = colors.divider)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancelar", color = colors.onSurfaceSecondary, fontSize = 12.sp)
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        enabled = topic.isNotBlank(),
                        onClick = {
                            onStartGeneration(
                                format,
                                topic.trim(),
                                length,
                                pickedTemplatePath,
                                pickedTemplateName,
                                pickedStyleGuideId
                            )
                        },
                        shape = KofuDesignSystem.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = colors.sendButtonText
                        )
                    ) {
                        Text("Generar con Nori-Muda", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}
