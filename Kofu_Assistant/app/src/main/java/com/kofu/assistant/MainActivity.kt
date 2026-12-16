package com.kofu.assistant

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Style
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import coil.Coil
import com.kofu.assistant.data.rag.KofuRagDatabase
import com.kofu.assistant.docs.NoriDocFormat
import com.kofu.assistant.docs.NoriDocumentOrchestrator
import com.kofu.assistant.docs.NoriDocumentSnapshot
import com.kofu.assistant.docs.NoriDocumentStore
import com.kofu.assistant.docs.NoriOoxmlWriter
import com.kofu.assistant.docs.NoriPdfExporter
import com.kofu.assistant.docs.TemplateCenterRepository
import com.kofu.assistant.repository.BackendMode
import com.kofu.assistant.repository.KofuNativeEngine
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.service.ExitReasonTracker
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.NoriCheckpointStore
import com.kofu.assistant.service.NoriInferenceService
import com.kofu.assistant.service.NoriJobCheckpoint
import com.kofu.assistant.service.ProcessExitReport
import com.kofu.assistant.ui.ChatScreen
import com.kofu.assistant.ui.DocumentsScreen
import com.kofu.assistant.ui.ModelsHubScreen
import com.kofu.assistant.ui.NoriEditorScreen
import com.kofu.assistant.ui.TemplatesScreen
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.KofuFontScale
import com.kofu.assistant.ui.theme.KofuTheme
import com.kofu.assistant.ui.theme.KofuThemeMode
import com.kofu.assistant.ui.theme.LocalKofuColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class NoriStudioTab(val label: String, val icon: ImageVector) {
    CHAT("Chat", Icons.Default.Chat),
    DOCUMENTS("Documentos", Icons.Default.Description),
    TEMPLATES("Plantillas", Icons.Default.Style),
    MODELS("Modelos", Icons.Default.Memory)
}

/**
 * Shared FileProvider, export, clipboard, and OEM battery guide helpers used across all Studio screens.
 */
object NoriFileActions {

    val fileProviderAuthority: String
        get() = "${BuildConfig.APPLICATION_ID}.fileprovider"

    fun getExportsDir(context: Context): File {
        val extBase = context.getExternalFilesDir(null)
        val dir = if (extBase != null) {
            File(extBase, "Documents/Nori")
        } else {
            File(context.filesDir, "exports")
        }
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun sanitizeFileStem(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[^A-Za-z0-9._\\- áéíóúÁÉÍÓÚñÑ]"), "_")
            .replace(Regex("\\s+"), "_")
            .trim('_')
        return cleaned.take(64).ifBlank { "documento_nori" }
    }

    fun getFileUri(context: Context, file: File): Uri {
        return FileProvider.getUriForFile(context, fileProviderAuthority, file)
    }

    fun mimeTypeForExtension(extension: String): String {
        return when (extension.lowercase(Locale.US).trimStart('.')) {
            "docx" -> NoriDocFormat.DOCX.mimeType
            "xlsx" -> NoriDocFormat.XLSX.mimeType
            "pptx" -> NoriDocFormat.PPTX.mimeType
            "pdf" -> "application/pdf"
            "md" -> "text/markdown"
            "json" -> "application/json"
            else -> "*/*"
        }
    }

    fun openFile(context: Context, file: File, mimeType: String = mimeTypeForExtension(file.extension)) {
        runCatching {
            val uri = getFileUri(context, file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, "Abrir ${file.name}"))
        }.onFailure { err ->
            Toast.makeText(
                context,
                "No se encontró visor para .${file.extension}: ${err.localizedMessage ?: "error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun shareFile(
        context: Context,
        file: File,
        mimeType: String = mimeTypeForExtension(file.extension),
        chooserTitle: String = "Compartir ${file.name}"
    ) {
        runCatching {
            val uri = getFileUri(context, file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.nameWithoutExtension)
                clipData = ClipData.newRawUri(file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, chooserTitle).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        }.onFailure { err ->
            Toast.makeText(
                context,
                "No se pudo compartir: ${err.localizedMessage ?: "error"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun copyToClipboard(context: Context, label: String, text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    /**
     * Opens system Battery Optimization settings cleanly (NEVER uses restricted
     * ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).
     */
    fun openBatteryOptimizationSettings(context: Context) {
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            val fallback = Intent(Settings.ACTION_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { context.startActivity(fallback) }
        }
    }

    /**
     * Exports a [NoriDocumentSnapshot] to the requested extension (docx/xlsx/pptx/pdf/md/json)
     * in the FileProvider-mapped exports directory and updates [NoriDocumentStore] when [docId] is set.
     */
    suspend fun exportSnapshotToFile(
        context: Context,
        snapshot: NoriDocumentSnapshot,
        extension: String,
        docId: String? = null
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val ext = extension.lowercase(Locale.US).trimStart('.')
            val dir = getExportsDir(context)
            val stem = sanitizeFileStem(snapshot.title)
            val outFile = File(dir, "${stem}.$ext")

            val exported = when (ext) {
                "pdf" -> NoriPdfExporter.exportToPdf(snapshot, outFile)
                "md" -> NoriPdfExporter.writeMarkdown(snapshot, outFile)
                "json" -> NoriPdfExporter.writeJson(snapshot, outFile)
                "docx" -> when (snapshot) {
                    is NoriDocumentSnapshot.Docx -> NoriOoxmlWriter.writeSnapshot(snapshot, outFile)
                    else -> NoriOoxmlWriter.writeDocx(convertAnyToDocxSnapshot(snapshot), outFile)
                }
                "xlsx" -> when (snapshot) {
                    is NoriDocumentSnapshot.Xlsx -> NoriOoxmlWriter.writeSnapshot(snapshot, outFile)
                    else -> NoriOoxmlWriter.writeXlsx(convertAnyToXlsxSnapshot(snapshot), outFile)
                }
                "pptx" -> when (snapshot) {
                    is NoriDocumentSnapshot.Pptx -> NoriOoxmlWriter.writeSnapshot(snapshot, outFile)
                    else -> NoriOoxmlWriter.writePptx(convertAnyToPptxSnapshot(snapshot), outFile)
                }
                else -> NoriOoxmlWriter.writeSnapshot(snapshot, outFile)
            }

            if (!docId.isNullOrBlank()) {
                NoriDocumentStore(context).updateExportedPath(docId, exported.absolutePath)
            }
            exported
        }
    }

    private fun convertAnyToDocxSnapshot(snapshot: NoriDocumentSnapshot): com.kofu.assistant.docs.DocxSnapshot {
        val md = NoriPdfExporter.exportToMarkdown(snapshot)
        val blocks = md.lines().filter { it.isNotBlank() }.mapIndexed { idx, line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#")) {
                val lvl = trimmed.takeWhile { it == '#' }.length.coerceIn(1, 5)
                com.kofu.assistant.docs.DocxBlock(
                    id = "block_$idx",
                    kind = com.kofu.assistant.docs.DocxBlockKind.HEADING,
                    level = lvl,
                    text = trimmed.trimStart('#').trim()
                )
            } else {
                com.kofu.assistant.docs.DocxBlock(
                    id = "block_$idx",
                    kind = com.kofu.assistant.docs.DocxBlockKind.PARAGRAPH,
                    text = trimmed
                )
            }
        }
        return com.kofu.assistant.docs.DocxSnapshot(
            title = snapshot.title,
            blocks = blocks,
            referencesApa7 = snapshot.referencesApa7
        )
    }

    private fun convertAnyToXlsxSnapshot(snapshot: NoriDocumentSnapshot): com.kofu.assistant.docs.XlsxSnapshot {
        val rows: List<List<Any?>> = when (snapshot) {
            is NoriDocumentSnapshot.Docx -> snapshot.doc.blocks.mapIndexed { idx, b ->
                listOf(idx + 1, b.kind.wireName, b.text ?: b.items?.joinToString("; ") ?: "")
            }
            is NoriDocumentSnapshot.Pptx -> snapshot.deck.slides.mapIndexed { idx, s ->
                listOf(idx + 1, s.title, s.bullets.joinToString("; ").ifBlank { s.body })
            }
            is NoriDocumentSnapshot.Xlsx -> return snapshot.workbook
        }
        return com.kofu.assistant.docs.XlsxSnapshot(
            title = snapshot.title,
            sheets = listOf(
                com.kofu.assistant.docs.XlsxSheet(
                    id = "sheet_0",
                    name = "Contenido",
                    headers = listOf("#", "Sección / Tipo", "Texto"),
                    rows = rows
                )
            ),
            referencesApa7 = snapshot.referencesApa7
        )
    }

    private fun convertAnyToPptxSnapshot(snapshot: NoriDocumentSnapshot): com.kofu.assistant.docs.PptxSnapshot {
        val slides = when (snapshot) {
            is NoriDocumentSnapshot.Docx -> {
                val list = mutableListOf<com.kofu.assistant.docs.PptxSlide>()
                var currentTitle = snapshot.doc.title
                val currentBullets = mutableListOf<String>()
                fun flush() {
                    if (currentBullets.isNotEmpty() || list.isEmpty()) {
                        list.add(
                            com.kofu.assistant.docs.PptxSlide(
                                id = "slide_${list.size}",
                                index = list.size,
                                title = currentTitle,
                                bullets = currentBullets.toList()
                            )
                        )
                        currentBullets.clear()
                    }
                }
                for (b in snapshot.doc.blocks) {
                    if (b.kind == com.kofu.assistant.docs.DocxBlockKind.HEADING) {
                        flush()
                        currentTitle = b.text.orEmpty().ifBlank { "Sección ${list.size + 1}" }
                    } else {
                        val txt = b.text ?: b.items?.firstOrNull()
                        if (!txt.isNullOrBlank()) currentBullets.add(txt.take(180))
                    }
                }
                flush()
                list
            }
            is NoriDocumentSnapshot.Xlsx -> snapshot.workbook.sheets.mapIndexed { idx, sh ->
                com.kofu.assistant.docs.PptxSlide(
                    id = "slide_$idx",
                    index = idx,
                    title = sh.name,
                    bullets = sh.rows.take(6).map { r -> r.joinToString(" · ") { it?.toString() ?: "" } }
                )
            }
            is NoriDocumentSnapshot.Pptx -> return snapshot.deck
        }
        return com.kofu.assistant.docs.PptxSnapshot(
            title = snapshot.title,
            slides = slides,
            referencesApa7 = snapshot.referencesApa7
        )
    }
}

class MainActivity : ComponentActivity() {

    companion object {
        private const val PREFS_NAME = "kofu_prefs"
        private const val KEY_THEME_MODE = "theme_mode"
        private const val KEY_FONT_SCALE = "font_scale"
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* La notificación se mostrará si el permiso fue concedido */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // NOTE: Permanent FLAG_KEEP_SCREEN_ON intentionally removed (PLAN Section 2 #2).
        // Screen can turn off freely while NoriInferenceService runs with bounded PARTIAL_WAKE_LOCK.

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val savedThemeName = prefs.getString(KEY_THEME_MODE, KofuThemeMode.OLED_BLACK.name)
        val initialThemeMode = runCatching {
            KofuThemeMode.valueOf(savedThemeName ?: KofuThemeMode.OLED_BLACK.name)
        }.getOrDefault(KofuThemeMode.OLED_BLACK)

        val savedFontScaleName = prefs.getString(KEY_FONT_SCALE, KofuFontScale.STANDARD.name)
        val initialFontScale = runCatching {
            KofuFontScale.valueOf(savedFontScaleName ?: KofuFontScale.STANDARD.name)
        }.getOrDefault(KofuFontScale.STANDARD)

        val repository = LlamaRepository
        repository.loadPreferences(this)
        val pool = repository.ensurePoolInitialized(applicationContext)

        // Check Android API 30+ exit reasons for LMK / excessive resource kill + recoverable checkpoints
        val exitReport: ProcessExitReport? = ExitReasonTracker.checkLastExitReason(this)
        val checkpointStore = NoriCheckpointStore(applicationContext)
        val initialRecoverable = checkpointStore.listRecoverable()
        if (exitReport?.wasKilledByLmkOrResource == true && initialRecoverable.isNotEmpty()) {
            // Degrade n_ctx to 2048 after LMK kill per PLAN Section 6.1 #5
            pool.setDegradedContextLength(2048)
        }

        // Background startup warmups (RAG KBIN index + bundled APA 7 templates)
        lifecycleScope.launch(Dispatchers.IO) {
            KofuRagDatabase.getInstance(applicationContext)
            TemplateCenterRepository(applicationContext).ensureBundledApa7Installed()
            MemoryGuard.sample(applicationContext)
        }

        // 100% offline by default; probe Ollama only when requested
        if (repository.backendMode != BackendMode.LOCAL_CPP) {
            repository.probeOllama(lifecycleScope)
        }

        // Preload local Chat model or start recommended download on app-scoped repositoryScope
        // (decoupled from Activity lifecycleScope so rotation never aborts loading)
        repository.startAutoDownloadIfNeeded(applicationContext)

        setContent {
            var themeMode by rememberSaveable { mutableStateOf(initialThemeMode) }
            var fontScale by rememberSaveable { mutableStateOf(initialFontScale) }

            KofuTheme(themeMode = themeMode, fontScale = fontScale) {
                NoriStudioRoot(
                    repository = repository,
                    initialExitReport = exitReport,
                    initialRecoveryCheckpoint = if (exitReport?.wasKilledByLmkOrResource == true) {
                        initialRecoverable.firstOrNull()
                    } else {
                        null
                    },
                    themeMode = themeMode,
                    onChangeThemeMode = { newMode ->
                        themeMode = newMode
                        prefs.edit().putString(KEY_THEME_MODE, newMode.name).apply()
                    },
                    fontScale = fontScale,
                    onChangeFontScale = { newScale ->
                        fontScale = newScale
                        prefs.edit().putString(KEY_FONT_SCALE, newScale.name).apply()
                    }
                )
            }
        }
    }

    /**
     * Fixed onTrimMemory (PLAN Section 2 #1 & 6.1):
     * - TRIM_MEMORY_UI_HIDDEN (20): ONLY clears visual image caches (Coil); NEVER cancels active
     *   inference or clears KV cache!
     * - Memory pressure levels (5/10/15/40/60/80): samples MemoryGuard and forwards cleanly
     *   to ModelPoolManager.onTrimMemory(level).
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            runCatching {
                Coil.imageLoader(applicationContext).memoryCache?.clear()
            }
            return
        }

        // Forward real memory pressure levels cleanly without killing active generation
        runCatching {
            Coil.imageLoader(applicationContext).memoryCache?.trimMemory(level)
        }
        MemoryGuard.sample(applicationContext)
        val pool = LlamaRepository.getModelPoolOrNull()
        if (pool != null) {
            pool.onTrimMemory(level)
        } else if (KofuNativeEngine.isNativeReady()) {
            KofuNativeEngine.nativeTrimMemory(level)
        }
    }
}

@Composable
private fun NoriStudioRoot(
    repository: LlamaRepository,
    initialExitReport: ProcessExitReport?,
    initialRecoveryCheckpoint: NoriJobCheckpoint?,
    themeMode: KofuThemeMode,
    onChangeThemeMode: (KofuThemeMode) -> Unit,
    fontScale: KofuFontScale,
    onChangeFontScale: (KofuFontScale) -> Unit
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current
    val orchestrator = remember(context) { NoriDocumentOrchestrator.getInstance(context) }

    var activeTab by rememberSaveable { mutableStateOf(NoriStudioTab.CHAT) }
    var editingDocId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTemplatePath by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTemplateName by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedStyleGuideId by rememberSaveable { mutableStateOf<String?>(null) }

    var recoveryCheckpoint by remember { mutableStateOf(initialRecoveryCheckpoint) }
    var dismissedBatteryBanner by rememberSaveable { mutableStateOf(false) }

    val activeJobProgress by orchestrator.progress.collectAsState()
    val serviceStatus by NoriInferenceService.taskStatus.collectAsState()

    val showOemBatteryBanner = !dismissedBatteryBanner && (
        (activeJobProgress?.totalSections ?: 0) > 5 ||
            serviceStatus.totalSections > 5
        )

    if (editingDocId != null) {
        BackHandler {
            editingDocId = null
        }
        NoriEditorScreen(
            docId = editingDocId!!,
            orchestrator = orchestrator,
            onClose = { editingDocId = null }
        )
        return
    }

    Scaffold(
        containerColor = colors.background,
        bottomBar = {
            Column {
                HorizontalDivider(color = colors.divider, thickness = 1.dp)
                NavigationBar(
                    containerColor = colors.surface,
                    tonalElevation = 0.dp,
                    modifier = Modifier.height(64.dp)
                ) {
                    NoriStudioTab.entries.forEach { tab ->
                        val selected = activeTab == tab
                        NavigationBarItem(
                            selected = selected,
                            onClick = { activeTab = tab },
                            icon = {
                                Icon(
                                    imageVector = tab.icon,
                                    contentDescription = tab.label,
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            label = {
                                Text(
                                    text = tab.label,
                                    fontSize = 10.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = colors.accent,
                                selectedTextColor = colors.accent,
                                indicatorColor = colors.accentSoft,
                                unselectedIconColor = colors.onSurfaceSecondary,
                                unselectedTextColor = colors.onSurfaceSecondary
                            )
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(colors.background)
                .padding(bottom = innerPadding.calculateBottomPadding())
        ) {
            // Startup LMK Recovery Banner (PLAN Section 6.1 #5)
            AnimatedVisibility(visible = recoveryCheckpoint != null) {
                val cp = recoveryCheckpoint
                if (cp != null) {
                    Surface(
                        color = colors.surfaceElevated,
                        shape = KofuDesignSystem.CardShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .statusBarsPadding()
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .clip(KofuDesignSystem.CardShape)
                            .border(1.dp, colors.warningAccent, KofuDesignSystem.CardShape)
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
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
                                    Column {
                                        Text(
                                            text = "Reanudar documento (Sección ${cp.currentSectionIndex}/${cp.totalSections})",
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${cp.title} · Cierre previo: ${initialExitReport?.reasonLabel ?: "LMK"} (n_ctx degradado a 2048)",
                                            fontSize = 10.sp,
                                            color = colors.onSurfaceSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = {
                                        initialExitReport?.let {
                                            ExitReasonTracker.acknowledgeExitReason(context, it.timestampMs)
                                        }
                                        recoveryCheckpoint = null
                                    },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Close,
                                        contentDescription = "Cerrar aviso",
                                        tint = colors.onSurfaceMuted,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Surface(
                                    color = colors.accent,
                                    shape = KofuDesignSystem.ButtonShape,
                                    modifier = Modifier
                                        .clip(KofuDesignSystem.ButtonShape)
                                        .clickable {
                                            initialExitReport?.let {
                                                ExitReasonTracker.acknowledgeExitReason(context, it.timestampMs)
                                            }
                                            val jobId = cp.jobId
                                            val jobTitle = cp.title
                                            recoveryCheckpoint = null
                                            activeTab = NoriStudioTab.CHAT
                                            com.kofu.assistant.ui.NoriChatHub.resumeCheckpoint(
                                                context = context,
                                                orchestrator = orchestrator,
                                                jobId = jobId,
                                                title = jobTitle
                                            )
                                        }
                                ) {
                                    Text(
                                        text = "Reanudar ahora",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.sendButtonText,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }

                                Surface(
                                    color = colors.surfaceVariant,
                                    shape = KofuDesignSystem.ButtonShape,
                                    modifier = Modifier
                                        .clip(KofuDesignSystem.ButtonShape)
                                        .border(1.dp, colors.divider, KofuDesignSystem.ButtonShape)
                                        .clickable {
                                            initialExitReport?.let {
                                                ExitReasonTracker.acknowledgeExitReason(context, it.timestampMs)
                                            }
                                            orchestrator.checkpoints.delete(cp.jobId)
                                            recoveryCheckpoint = null
                                        }
                                ) {
                                    Text(
                                        text = "Descartar",
                                        fontSize = 11.sp,
                                        color = colors.errorAccent,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Optional OEM Battery Optimization Guide banner for long (>5 section) docs
            AnimatedVisibility(visible = showOemBatteryBanner) {
                Surface(
                    color = colors.surfaceVariant,
                    shape = KofuDesignSystem.CardShape,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(KofuDesignSystem.CardShape)
                        .border(1.dp, colors.divider, KofuDesignSystem.CardShape)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.BatteryAlert,
                                contentDescription = null,
                                tint = colors.warningAccent,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                text = "Documento largo (>5 secciones): evita cierre OEM en batería.",
                                fontSize = 10.5.sp,
                                color = colors.onSurfaceSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "Guía OEM",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = colors.accent,
                                modifier = Modifier
                                    .clip(KofuDesignSystem.ButtonShape)
                                    .clickable {
                                        NoriFileActions.openBatteryOptimizationSettings(context)
                                    }
                                    .padding(horizontal = 6.dp, vertical = 3.dp)
                            )
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Ocultar",
                                tint = colors.onSurfaceMuted,
                                modifier = Modifier
                                    .size(14.dp)
                                    .clickable { dismissedBatteryBanner = true }
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (activeTab) {
                    NoriStudioTab.CHAT -> ChatScreen(
                        repository = repository,
                        orchestrator = orchestrator,
                        themeMode = themeMode,
                        onChangeThemeMode = onChangeThemeMode,
                        fontScale = fontScale,
                        onChangeFontScale = onChangeFontScale,
                        selectedTemplatePath = selectedTemplatePath,
                        selectedTemplateName = selectedTemplateName,
                        selectedStyleGuideId = selectedStyleGuideId,
                        onSelectTemplate = { path, name ->
                            selectedTemplatePath = path
                            selectedTemplateName = name
                        },
                        onSelectStyleGuide = { id -> selectedStyleGuideId = id },
                        onOpenEditor = { docId -> editingDocId = docId },
                        onNavigateToModels = { activeTab = NoriStudioTab.MODELS }
                    )

                    NoriStudioTab.DOCUMENTS -> DocumentsScreen(
                        orchestrator = orchestrator,
                        selectedTemplatePath = selectedTemplatePath,
                        selectedTemplateName = selectedTemplateName,
                        selectedStyleGuideId = selectedStyleGuideId,
                        onOpenEditor = { docId -> editingDocId = docId },
                        onNavigateToChat = { activeTab = NoriStudioTab.CHAT }
                    )

                    NoriStudioTab.TEMPLATES -> TemplatesScreen(
                        templateCenter = orchestrator.templates,
                        selectedTemplatePath = selectedTemplatePath,
                        selectedStyleGuideId = selectedStyleGuideId,
                        onSelectTemplate = { path, name ->
                            selectedTemplatePath = path
                            selectedTemplateName = name
                            activeTab = NoriStudioTab.DOCUMENTS
                        },
                        onSelectStyleGuide = { guideId ->
                            selectedStyleGuideId = guideId
                            activeTab = NoriStudioTab.DOCUMENTS
                        }
                    )

                    NoriStudioTab.MODELS -> ModelsHubScreen(
                        repository = repository
                    )
                }
            }
        }
    }
}
