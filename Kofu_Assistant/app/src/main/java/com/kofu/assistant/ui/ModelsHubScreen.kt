package com.kofu.assistant.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.kofu.assistant.engine.HotSwapBenchmarkResult
import com.kofu.assistant.engine.ModelPoolManager
import com.kofu.assistant.engine.ModelRole
import com.kofu.assistant.engine.PoolState
import com.kofu.assistant.engine.SlotModelBinding
import com.kofu.assistant.engine.SwapStrategy
import com.kofu.assistant.repository.LlamaRepository
import com.kofu.assistant.repository.ModelOption
import com.kofu.assistant.service.MemoryGuard
import com.kofu.assistant.service.MemoryPressure
import com.kofu.assistant.service.MemorySnapshot
import com.kofu.assistant.service.ModelDownloadService
import com.kofu.assistant.service.NoriInferenceService
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.LocalKofuColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private object ModelsHubActions {
    private val appScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _isBenchmarkRunning = MutableStateFlow(false)
    val isBenchmarkRunning: StateFlow<Boolean> = _isBenchmarkRunning.asStateFlow()

    private val _lastBenchmark = MutableStateFlow<HotSwapBenchmarkResult?>(null)
    val lastBenchmark: StateFlow<HotSwapBenchmarkResult?> = _lastBenchmark.asStateFlow()

    fun runHotSwapBenchmark(context: android.content.Context, pool: ModelPoolManager) {
        if (_isBenchmarkRunning.value) return
        _isBenchmarkRunning.value = true
        NoriInferenceService.launchManagedJob(
            context = context.applicationContext,
            label = "Benchmark Hot-Swap Dual",
            role = ModelRole.CHAT
        ) {
            try {
                val res = pool.benchmarkHotSwap(cycles = 2)
                _lastBenchmark.value = res
            } finally {
                _isBenchmarkRunning.value = false
            }
        }
    }

    fun clearShadersAsync(context: android.content.Context, pool: ModelPoolManager) {
        val appCtx = context.applicationContext
        appScope.launch {
            val cleared = pool.clearShaderCache()
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    appCtx,
                    if (cleared) "Caché de shaders LiteRT/OpenCL limpiada" else "Sin caché de shaders para limpiar",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

@Composable
fun ModelsHubScreen(
    repository: LlamaRepository
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current

    val pool = remember(context) { repository.ensurePoolInitialized(context) }
    val poolState by pool.poolState.collectAsState()
    val bindings by pool.bindingsFlow.collectAsState()
    val requestedPolicy by pool.requestedPolicy.collectAsState()
    val effectiveStrategy by pool.effectiveStrategy.collectAsState()
    val swapCooldownSeconds by pool.swapCooldownSeconds.collectAsState()
    val downloadState by ModelDownloadService.downloadState.collectAsState()
    val memSnapshot by MemoryGuard.snapshot.collectAsState()

    val isBenchmarkRunning by ModelsHubActions.isBenchmarkRunning.collectAsState()
    val lastBenchmark by ModelsHubActions.lastBenchmark.collectAsState()

    var diskRevision by remember { mutableIntStateOf(0) }
    var importTargetRole by remember { mutableStateOf(ModelRole.CHAT) }

    // Periodically refresh live RAM meter while screen is active
    LaunchedEffect(Unit) {
        while (isActive) {
            withContext(Dispatchers.IO) {
                MemoryGuard.sample(context)
            }
            delay(3_000L)
        }
    }

    // Refresh disk badges when a download completes
    LaunchedEffect(downloadState.isDownloading) {
        if (!downloadState.isDownloading) {
            repository.scanAndBindLocalModels(context, pool)
            diskRevision++
        }
    }

    val importLocalModelLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            // Uses repository's app-scoped coroutine (never rememberCoroutineScope!)
            repository.loadModel(context, uri, role = importTargetRole)
            Toast.makeText(context, "Cargando modelo local en Slot ${importTargetRole.displayLabel}...", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        // Header
        Surface(color = colors.surface, modifier = Modifier.fillMaxWidth()) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "MODELOS & HOT-SWAP",
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.5.sp,
                            letterSpacing = 0.8.sp,
                            color = colors.onSurface
                        )
                        Text(
                            text = "Estrategia activa: ${effectiveStrategy.displayName}",
                            fontSize = 11.sp,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    IconButton(
                        onClick = {
                            repository.scanAndBindLocalModels(context, pool)
                            MemoryGuard.sample(context)
                            diskRevision++
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Reescanear modelos",
                            tint = colors.onSurfaceSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                HorizontalDivider(color = colors.divider, thickness = 1.dp)
            }
        }

        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // 1. Recommended Dual-Slot Pair Installer + Queue Progress
            item(key = "recommended_pair") {
                Surface(
                    color = colors.surfaceElevated,
                    shape = KofuDesignSystem.CardShape,
                    border = BorderStroke(1.dp, colors.accent.copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.Default.SwapHoriz, contentDescription = null, tint = colors.accent, modifier = Modifier.size(17.dp))
                            Text(
                                text = "PAR DUAL RECOMENDADO",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Black,
                                fontFamily = FontFamily.Monospace,
                                color = colors.onSurface
                            )
                        }
                        val recChat = repository.getRecommendedChatModel()
                        val recDoc = repository.getRecommendedDocumentModel()
                        Text(
                            text = "Slot 1 (Chat): ${recChat.shortName} (${recChat.sizeLabel})\nSlot 2 (Docs): ${recDoc.shortName} (${recDoc.sizeLabel})\nDescarga Chat primero para chatear al instante, luego Documentos.",
                            fontSize = 11.sp,
                            color = colors.onSurfaceSecondary,
                            lineHeight = 16.sp
                        )

                        Button(
                            onClick = {
                                repository.installRecommendedPair(context)
                                Toast.makeText(context, "Cola dual iniciada (Chat -> Documentos)", Toast.LENGTH_SHORT).show()
                            },
                            enabled = !downloadState.isDownloading,
                            shape = KofuDesignSystem.ButtonShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = colors.accent,
                                contentColor = colors.sendButtonText
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Instalar par recomendado", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }

                        // Dual-Slot Download Queue Progress
                        if (downloadState.isDownloading || downloadState.isPaused || downloadState.pendingQueue.isNotEmpty()) {
                            HorizontalDivider(color = colors.divider)
                            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = downloadState.currentItem?.let {
                                            "[${it.role.displayLabel}] ${it.modelName}"
                                        } ?: downloadState.statusText.ifBlank { "Cola de descarga" },
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        text = "${(downloadState.progress * 100).toInt()}%",
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.accent
                                    )
                                }

                                LinearProgressIndicator(
                                    progress = { downloadState.progress },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(4.dp),
                                    color = if (downloadState.isPaused && !downloadState.isDownloading) colors.warningAccent else colors.accent,
                                    trackColor = colors.inputBackground
                                )

                                if (downloadState.statusText.isNotBlank()) {
                                    Text(
                                        text = downloadState.statusText,
                                        fontSize = 10.sp,
                                        color = colors.onSurfaceSecondary
                                    )
                                }
                                if (downloadState.pendingQueue.isNotEmpty()) {
                                    Text(
                                        text = "En cola (${downloadState.pendingQueue.size}): ${downloadState.pendingQueue.joinToString(", ") { it.modelName }}",
                                        fontSize = 10.sp,
                                        color = colors.onSurfaceMuted,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }

                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (downloadState.isDownloading) {
                                        Text(
                                            text = "Pausar",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.onSurface,
                                            modifier = Modifier.clickable { repository.pauseDownload(context) }
                                        )
                                    } else {
                                        Text(
                                            text = "Reanudar",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.accent,
                                            modifier = Modifier.clickable { repository.resumeDownload(context) }
                                        )
                                    }
                                    Text(
                                        text = "Cancelar",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.errorAccent,
                                        modifier = Modifier.clickable { repository.cancelDownload(context) }
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 2. Slot 1 Card: Chat (Gemma IT)
            item(key = "slot_chat") {
                ModelSlotCard(
                    title = "SLOT 1 · CHAT (GEMMA IT)",
                    subtitle = "Conversación fluida, lluvia de ideas y revisión de documentos",
                    role = ModelRole.CHAT,
                    binding = bindings[ModelRole.CHAT],
                    poolState = poolState,
                    models = repository.modelsForRole(ModelRole.CHAT),
                    selectedModelId = repository.selectedChatModel.id,
                    repository = repository,
                    diskRevision = diskRevision,
                    onActivateOrDownload = { opt ->
                        repository.switchModel(context, opt) {
                            repository.downloadModel(context, opt)
                            Toast.makeText(context, "Descargando ${opt.shortName}...", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onDeleteModel = { opt ->
                        repository.deleteDownloadedModel(context, opt)
                        diskRevision++
                    },
                    onImportCustom = {
                        importTargetRole = ModelRole.CHAT
                        importLocalModelLauncher.launch(arrayOf("*/*"))
                    }
                )
            }

            // 3. Slot 2 Card: Documentos (Gemma Nori-Muda / LoRA)
            item(key = "slot_document") {
                ModelSlotCard(
                    title = "SLOT 2 · DOCUMENTOS (NORI-MUDA / LoRA)",
                    subtitle = "Modo Mudo RAG-Only, JSON-First, APA 7, Word/Excel/PowerPoint",
                    role = ModelRole.DOCUMENT,
                    binding = bindings[ModelRole.DOCUMENT],
                    poolState = poolState,
                    models = repository.modelsForRole(ModelRole.DOCUMENT),
                    selectedModelId = repository.selectedDocumentModel.id,
                    repository = repository,
                    diskRevision = diskRevision,
                    onActivateOrDownload = { opt ->
                        repository.switchModel(context, opt) {
                            repository.downloadModel(context, opt)
                            Toast.makeText(context, "Descargando ${opt.shortName}...", Toast.LENGTH_SHORT).show()
                        }
                    },
                    onDeleteModel = { opt ->
                        repository.deleteDownloadedModel(context, opt)
                        diskRevision++
                    },
                    onImportCustom = {
                        importTargetRole = ModelRole.DOCUMENT
                        importLocalModelLauncher.launch(arrayOf("*/*"))
                    }
                )
            }

            // 4. Hot-Swap Policy Selector & SwapCooldown Slider (30-120 s)
            item(key = "swap_policy") {
                Surface(
                    color = colors.surface,
                    shape = KofuDesignSystem.CardShape,
                    border = BorderStroke(1.dp, colors.divider),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "POLÍTICA DE HOT-SWAP",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceSecondary
                        )

                        val policyOptions = listOf(
                            SwapStrategy.AUTO to "Automático",
                            SwapStrategy.SEQUENTIAL_SWAP to "Secuencial LiteRT/GGUF",
                            SwapStrategy.LORA_HOT_SWAP to "LoRA Hot-Swap (<50 ms)",
                            SwapStrategy.SINGLE_MODEL_FALLBACK to "1 modelo"
                        )
                        policyOptions.forEach { (strategy, label) ->
                            val isSelected = requestedPolicy == strategy
                            Surface(
                                color = if (isSelected) colors.accentSoft else colors.surfaceVariant,
                                shape = KofuDesignSystem.ButtonShape,
                                border = BorderStroke(1.dp, if (isSelected) colors.accent else colors.divider),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(KofuDesignSystem.ButtonShape)
                                    .clickable {
                                        pool.setPolicy(strategy)
                                        repository.savePreferences(context)
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = label,
                                        fontSize = 12.sp,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = colors.onSurface
                                    )
                                    if (isSelected) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = colors.accent, modifier = Modifier.size(16.dp))
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = colors.divider)

                        // SwapCooldown slider (30 - 120 s)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Ventana SwapCooldown (anti-thrashing)",
                                fontSize = 11.5.sp,
                                color = colors.onSurface
                            )
                            Text(
                                text = "${swapCooldownSeconds} s",
                                fontSize = 11.5.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = colors.accent
                            )
                        }
                        Slider(
                            value = swapCooldownSeconds.toFloat(),
                            onValueChange = { pool.setSwapCooldownSeconds(it.toInt()) },
                            onValueChangeFinished = { repository.savePreferences(context) },
                            valueRange = ModelPoolManager.MIN_COOLDOWN_SECONDS.toFloat()..ModelPoolManager.MAX_COOLDOWN_SECONDS.toFloat(),
                            steps = 8,
                            colors = SliderDefaults.colors(
                                thumbColor = colors.accent,
                                activeTrackColor = colors.accent,
                                inactiveTrackColor = colors.divider
                            )
                        )
                    }
                }
            }

            // 5. Live RAM Meter (RssAnon, RssFile, MemAvailable)
            item(key = "ram_meter") {
                LiveRamMeterCard(snapshot = memSnapshot)
            }

            // 6. Benchmark Hot-Swap & Clear Shader Cache
            item(key = "benchmark_shaders") {
                Surface(
                    color = colors.surface,
                    shape = KofuDesignSystem.CardShape,
                    border = BorderStroke(1.dp, colors.divider),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "DIAGNÓSTICO & MANTENIMIENTO",
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceSecondary
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = { ModelsHubActions.runHotSwapBenchmark(context, pool) },
                                enabled = !isBenchmarkRunning,
                                shape = KofuDesignSystem.ButtonShape,
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = colors.accent,
                                    contentColor = colors.sendButtonText
                                ),
                                modifier = Modifier.weight(1f)
                            ) {
                                if (isBenchmarkRunning) {
                                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.sendButtonText)
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Midiendo...", fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                } else {
                                    Icon(Icons.Default.Speed, contentDescription = null, modifier = Modifier.size(15.dp))
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text("Benchmark Hot-Swap", fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }

                            OutlinedButton(
                                onClick = { ModelsHubActions.clearShadersAsync(context, pool) },
                                shape = KofuDesignSystem.ButtonShape,
                                border = BorderStroke(1.dp, colors.divider),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.CleaningServices, contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(15.dp))
                                Spacer(modifier = Modifier.width(5.dp))
                                Text("Limpiar caché de shaders", fontSize = 10.5.sp, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }

                        lastBenchmark?.let { res ->
                            Surface(
                                color = colors.surfaceVariant,
                                shape = KofuDesignSystem.ButtonShape,
                                border = BorderStroke(1.dp, if (res.success) colors.successAccent.copy(alpha = 0.5f) else colors.errorAccent.copy(alpha = 0.5f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(modifier = Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "Resultado (${res.strategyUsed.displayName}): ${if (res.success) "OK" else "AVISO"}",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (res.success) colors.successAccent else colors.warningAccent
                                    )
                                    Text(
                                        text = "CHAT->DOC: ${res.chatToDocMs}ms · DOC->CHAT: ${res.docToChatMs}ms · RSS: ${res.rssBeforeMb}->${res.rssAfterMb}MB",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = colors.onSurface
                                    )
                                    if (res.notes.isNotBlank()) {
                                        Text(text = res.notes, fontSize = 10.sp, color = colors.onSurfaceSecondary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelSlotCard(
    title: String,
    subtitle: String,
    role: ModelRole,
    binding: SlotModelBinding?,
    poolState: PoolState,
    models: List<ModelOption>,
    selectedModelId: String,
    repository: LlamaRepository,
    diskRevision: Int,
    onActivateOrDownload: (ModelOption) -> Unit,
    onDeleteModel: (ModelOption) -> Unit,
    onImportCustom: () -> Unit
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current

    val isActiveInPool = when (poolState) {
        is PoolState.Ready -> poolState.role == role
        is PoolState.Generating -> poolState.role == role
        is PoolState.Cooldown -> poolState.role == role
        else -> false
    }

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, if (isActiveInPool) colors.successAccent.copy(alpha = 0.6f) else colors.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        isActiveInPool -> colors.successAccent
                                        binding != null -> colors.warningAccent
                                        else -> colors.onSurfaceMuted
                                    }
                                )
                        )
                        Text(
                            text = title,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurface
                        )
                    }
                    Text(text = subtitle, fontSize = 10.5.sp, color = colors.onSurfaceSecondary)
                }

                Surface(
                    color = colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    border = BorderStroke(1.dp, colors.divider),
                    modifier = Modifier
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onImportCustom() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Icon(Icons.Default.FolderOpen, contentDescription = "Importar", tint = colors.onSurfaceSecondary, modifier = Modifier.size(13.dp))
                        Text("Local", fontSize = 10.sp, color = colors.onSurface)
                    }
                }
            }

            if (binding != null) {
                Surface(
                    color = colors.accentSoft,
                    shape = KofuDesignSystem.ButtonShape,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "Vinculado: ${binding.modelName} (${if (binding.isLiteRt) "LiteRT GPU" else if (binding.isLoraAdapter) "LoRA GGUF" else "GGUF"})",
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }
            }

            models.forEach { opt ->
                val downloadedSize = remember(opt.id, diskRevision) {
                    repository.getDownloadedModelSizeLabel(context, opt)
                }
                val isDownloaded = downloadedSize != null
                val isSelected = opt.id == selectedModelId || binding?.modelId == opt.id

                Surface(
                    color = if (isSelected) colors.accentSoft else colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    border = BorderStroke(1.dp, if (isSelected) colors.onSurfaceSecondary else colors.divider),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onActivateOrDownload(opt) }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 9.dp, vertical = 7.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Text(
                                    text = opt.shortName,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = colors.onSurface
                                )
                                if (opt.isRecommended) {
                                    Text(
                                        text = "REC",
                                        fontSize = 8.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.successAccent
                                    )
                                }
                                if (opt.isLoraAdapter) {
                                    Text(
                                        text = "LoRA",
                                        fontSize = 8.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.warningAccent
                                    )
                                }
                            }
                            Text(
                                text = opt.description,
                                fontSize = 10.sp,
                                color = colors.onSurfaceSecondary,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = if (isDownloaded) "Descargado ($downloadedSize) · Toca para activar" else "${opt.sizeLabel} · Toca para descargar",
                                fontSize = 9.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (isDownloaded) colors.successAccent else colors.onSurfaceMuted
                            )
                        }

                        if (isDownloaded) {
                            IconButton(
                                onClick = { onDeleteModel(opt) },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "Eliminar modelo",
                                    tint = colors.errorAccent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = "Descargar",
                                tint = colors.accent,
                                modifier = Modifier.size(17.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LiveRamMeterCard(snapshot: MemorySnapshot) {
    val colors = LocalKofuColors.current
    val pressureColor = when (snapshot.pressure) {
        MemoryPressure.NORMAL -> colors.successAccent
        MemoryPressure.MODERATE -> colors.accentSecondary
        MemoryPressure.CRITICAL -> colors.warningAccent
        MemoryPressure.LOW_MEMORY_KILL_RISK -> colors.errorAccent
    }
    val usedFraction = if (snapshot.totalRamMb > 0L) {
        ((snapshot.totalRamMb - snapshot.memAvailableMb).toFloat() / snapshot.totalRamMb.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, colors.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.Memory, contentDescription = null, tint = pressureColor, modifier = Modifier.size(16.dp))
                    Text(
                        text = "MEDIDOR DE RAM EN VIVO",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceSecondary
                    )
                }
                Text(
                    text = snapshot.pressure.name,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = FontFamily.Monospace,
                    color = pressureColor
                )
            }

            LinearProgressIndicator(
                progress = { usedFraction },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(5.dp),
                color = pressureColor,
                trackColor = colors.inputBackground
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                RamMetricItem(label = "RssAnon", value = "${snapshot.rssAnonMb} MB")
                RamMetricItem(label = "RssFile", value = "${snapshot.rssFileMb} MB")
                RamMetricItem(label = "MemAvailable", value = "${snapshot.memAvailableMb} MB")
            }

            Text(
                text = "Umbral seguro LMK: ${snapshot.minSafeRamMb} MB · n_ctx recomendado: ${snapshot.recommendedContextLength}",
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = colors.onSurfaceMuted
            )
        }
    }
}

@Composable
private fun RamMetricItem(label: String, value: String) {
    val colors = LocalKofuColors.current
    Column {
        Text(text = label, fontSize = 9.5.sp, fontFamily = FontFamily.Monospace, color = colors.onSurfaceMuted)
        Text(text = value, fontSize = 12.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = colors.onSurface)
    }
}
