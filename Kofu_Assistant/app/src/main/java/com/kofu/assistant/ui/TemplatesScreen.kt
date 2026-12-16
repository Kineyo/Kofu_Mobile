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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Style
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import com.kofu.assistant.docs.StyleGuide
import com.kofu.assistant.docs.TemplateCenterRepository
import com.kofu.assistant.docs.TemplateItem
import com.kofu.assistant.docs.TemplatePackage
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.LocalKofuColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

private enum class TemplatesSectionTab(val label: String) {
    PACKAGES("Paquetes"),
    CUSTOM("Mis Plantillas"),
    GUIDES("Guías Editoriales")
}

@Composable
fun TemplatesScreen(
    templateCenter: TemplateCenterRepository,
    selectedTemplatePath: String? = null,
    selectedStyleGuideId: String? = null,
    onSelectTemplate: (String?, String?) -> Unit = { _, _ -> },
    onSelectStyleGuide: (String) -> Unit = {}
) {
    val context = LocalContext.current
    val colors = LocalKofuColors.current
    val ioScope = rememberCoroutineScope()

    var currentTab by rememberSaveable { mutableStateOf(TemplatesSectionTab.PACKAGES) }
    var refreshRevision by remember { mutableIntStateOf(0) }
    var downloadingPkgFilename by remember { mutableStateOf<String?>(null) }

    var packages by remember { mutableStateOf<List<TemplatePackage>>(emptyList()) }
    var customTemplates by remember { mutableStateOf<List<TemplateItem>>(emptyList()) }
    var styleGuides by remember { mutableStateOf<List<StyleGuide>>(emptyList()) }

    LaunchedEffect(refreshRevision) {
        withContext(Dispatchers.IO) {
            templateCenter.ensureBundledApa7Installed()
            val loadedPackages = templateCenter.listPackages()
            val loadedCustom = templateCenter.listCustomTemplates()
            val loadedGuides = templateCenter.loadStyleGuides()
            withContext(Dispatchers.Main) {
                packages = loadedPackages
                customTemplates = loadedCustom
                styleGuides = loadedGuides
            }
        }
    }

    val importTemplateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            ioScope.launch(Dispatchers.IO) {
                val res = templateCenter.importUserTemplate(uri)
                withContext(Dispatchers.Main) {
                    res.fold(
                        onSuccess = { item ->
                            refreshRevision++
                            currentTab = TemplatesSectionTab.CUSTOM
                            Toast.makeText(context, "Plantilla importada: ${item.title}", Toast.LENGTH_LONG).show()
                        },
                        onFailure = { err ->
                            Toast.makeText(
                                context,
                                "Error importando plantilla: ${err.localizedMessage ?: "archivo inválido"}",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    )
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .statusBarsPadding()
    ) {
        // Header + Import .dotx/.potx CTA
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
                            text = "CENTRO DE PLANTILLAS",
                            fontWeight = FontWeight.Black,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.5.sp,
                            letterSpacing = 0.8.sp,
                            color = colors.onSurface
                        )
                        Text(
                            text = "APA 7 offline + catálogo .kbin + guías (${styleGuides.size})",
                            fontSize = 11.sp,
                            color = colors.onSurfaceSecondary
                        )
                    }
                    Surface(
                        color = colors.accent,
                        shape = KofuDesignSystem.ButtonShape,
                        modifier = Modifier
                            .clip(KofuDesignSystem.ButtonShape)
                            .clickable {
                                importTemplateLauncher.launch(
                                    arrayOf(
                                        "application/vnd.openxmlformats-officedocument.wordprocessingml.template",
                                        "application/vnd.openxmlformats-officedocument.presentationml.template",
                                        "*/*"
                                    )
                                )
                            }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.UploadFile,
                                contentDescription = "Importar plantilla",
                                tint = colors.sendButtonText,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = ".dotx/.potx",
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.sendButtonText
                            )
                        }
                    }
                }
                HorizontalDivider(color = colors.divider, thickness = 1.dp)
            }
        }

        // Sub-tabs
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            TemplatesSectionTab.entries.forEach { tab ->
                val isSelected = currentTab == tab
                Surface(
                    color = if (isSelected) colors.accentSoft else colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    border = BorderStroke(1.dp, if (isSelected) colors.accent else colors.divider),
                    modifier = Modifier
                        .weight(1f)
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { currentTab = tab }
                ) {
                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(vertical = 7.dp)) {
                        Text(
                            text = tab.label,
                            fontSize = 10.5.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) colors.onSurface else colors.onSurfaceSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }

        // Content List
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when (currentTab) {
                TemplatesSectionTab.PACKAGES -> {
                    items(packages, key = { it.filename }) { pkg ->
                        TemplatePackageCard(
                            pkg = pkg,
                            isBusy = downloadingPkgFilename == pkg.filename,
                            selectedTemplatePath = selectedTemplatePath,
                            onUnpackOrDownload = {
                                if (downloadingPkgFilename != null) return@TemplatePackageCard
                                downloadingPkgFilename = pkg.filename
                                ioScope.launch(Dispatchers.IO) {
                                    val result = if (pkg.isBundled) {
                                        runCatching { templateCenter.ensureBundledApa7Installed() }
                                    } else {
                                        templateCenter.downloadAndInstallPackage(pkg)
                                    }
                                    withContext(Dispatchers.Main) {
                                        downloadingPkgFilename = null
                                        result.fold(
                                            onSuccess = { files ->
                                                refreshRevision++
                                                Toast.makeText(
                                                    context,
                                                    "${pkg.title}: ${files.size} plantilla(s) instaladas",
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            },
                                            onFailure = { err ->
                                                Toast.makeText(
                                                    context,
                                                    "Error instalando ${pkg.title}: ${err.localizedMessage ?: "sin conexión"}",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        )
                                    }
                                }
                            },
                            onSelectItem = { item ->
                                onSelectTemplate(item.localPath, item.title)
                                Toast.makeText(context, "Plantilla seleccionada: ${item.title}", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }

                TemplatesSectionTab.CUSTOM -> {
                    if (customTemplates.isEmpty()) {
                        item(key = "empty_custom") {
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
                                        imageVector = Icons.Default.Style,
                                        contentDescription = null,
                                        tint = colors.onSurfaceMuted,
                                        modifier = Modifier.size(28.dp)
                                    )
                                    Text(
                                        text = "Sin plantillas personalizadas",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = colors.onSurface
                                    )
                                    Text(
                                        text = "Importa tus propias plantillas .dotx (Word) o .potx (PowerPoint) desde el almacenamiento con validación anti-ZIP-bomb.",
                                        fontSize = 11.sp,
                                        color = colors.onSurfaceSecondary
                                    )
                                }
                            }
                        }
                    } else {
                        items(customTemplates, key = { it.filename }) { item ->
                            val isSelected = selectedTemplatePath == item.localPath
                            Surface(
                                color = if (isSelected) colors.accentSoft else colors.surface,
                                shape = KofuDesignSystem.CardShape,
                                border = BorderStroke(1.dp, if (isSelected) colors.accent else colors.divider),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(KofuDesignSystem.CardShape)
                                    .clickable {
                                        onSelectTemplate(item.localPath, item.title)
                                        Toast.makeText(context, "Usando plantilla: ${item.title}", Toast.LENGTH_SHORT).show()
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = item.title,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = colors.onSurface
                                        )
                                        Text(
                                            text = "${item.type.uppercase(Locale.US)} · ${item.filename} · ${String.format(Locale.US, "%.1f KB", item.sizeKb)}",
                                            fontSize = 10.5.sp,
                                            fontFamily = FontFamily.Monospace,
                                            color = colors.onSurfaceSecondary
                                        )
                                    }
                                    if (isSelected) {
                                        Icon(Icons.Default.Check, contentDescription = null, tint = colors.successAccent, modifier = Modifier.size(18.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                TemplatesSectionTab.GUIDES -> {
                    items(styleGuides, key = { it.id }) { guide ->
                        StyleGuideCard(
                            guide = guide,
                            isSelected = selectedStyleGuideId == guide.id,
                            onSelect = {
                                onSelectStyleGuide(guide.id)
                                Toast.makeText(context, "Guía activa: ${guide.label}", Toast.LENGTH_SHORT).show()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TemplatePackageCard(
    pkg: TemplatePackage,
    isBusy: Boolean,
    selectedTemplatePath: String?,
    onUnpackOrDownload: () -> Unit,
    onSelectItem: (TemplateItem) -> Unit
) {
    val colors = LocalKofuColors.current
    var expanded by remember { mutableStateOf(pkg.isBundled) }

    Surface(
        color = colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(
            1.dp,
            if (pkg.isInstalled) colors.successAccent.copy(alpha = 0.45f) else colors.divider
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(text = pkg.icon, fontSize = 14.sp)
                        Text(
                            text = pkg.title,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text(
                        text = pkg.description,
                        fontSize = 11.sp,
                        color = colors.onSurfaceSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val pkgStatusText = when {
                        pkg.isInstalled && pkg.isBundled -> "Incluido offline"
                        pkg.isInstalled -> "Instalado"
                        pkg.isBundled -> "Listo para desempaquetar"
                        else -> "Disponible para descarga"
                    }
                    Text(
                        text = "${pkg.templateCount} plantillas · ${String.format(Locale.US, "%.0f KB", pkg.sizeKb)} · $pkgStatusText",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (pkg.isInstalled) colors.successAccent else colors.onSurfaceMuted
                    )
                }

                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = null,
                    tint = colors.onSurfaceSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }

            if (!pkg.isInstalled) {
                Button(
                    onClick = onUnpackOrDownload,
                    enabled = !isBusy,
                    shape = KofuDesignSystem.ButtonShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = colors.accent,
                        contentColor = colors.sendButtonText
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = colors.sendButtonText)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Procesando...", fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                    } else {
                        Icon(Icons.Default.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (pkg.isBundled) "Desempaquetar paquete APA 7" else "Descargar e instalar (${String.format(Locale.US, "%.0f KB", pkg.sizeKb)})",
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (expanded && pkg.items.isNotEmpty()) {
                HorizontalDivider(color = colors.divider)
                Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    pkg.items.forEach { item ->
                        val isPicked = item.localPath != null && selectedTemplatePath == item.localPath
                        Surface(
                            color = if (isPicked) colors.accentSoft else colors.surfaceVariant,
                            shape = KofuDesignSystem.ButtonShape,
                            border = BorderStroke(1.dp, if (isPicked) colors.accent else colors.divider),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable(enabled = item.isInstalled) { onSelectItem(item) }
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 9.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = item.title,
                                        fontSize = 11.5.sp,
                                        fontWeight = if (isPicked) FontWeight.Bold else FontWeight.Medium,
                                        color = colors.onSurface
                                    )
                                    Text(
                                        text = "${item.type.uppercase(Locale.US)} · ${item.filename}",
                                        fontSize = 9.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = colors.onSurfaceSecondary
                                    )
                                }
                                Text(
                                    text = if (isPicked) "ACTIVA" else if (item.isInstalled) "USAR" else "PENDIENTE",
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = if (isPicked) colors.successAccent else if (item.isInstalled) colors.accent else colors.onSurfaceMuted
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StyleGuideCard(
    guide: StyleGuide,
    isSelected: Boolean,
    onSelect: () -> Unit
) {
    val colors = LocalKofuColors.current
    var expanded by remember { mutableStateOf(false) }

    Surface(
        color = if (isSelected) colors.accentSoft else colors.surface,
        shape = KofuDesignSystem.CardShape,
        border = BorderStroke(1.dp, if (isSelected) colors.accent else colors.divider),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded },
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = guide.label,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                    Text(
                        text = "${guide.format.uppercase(Locale.US)} · ${guide.requiredSections.size} secciones · ${guide.rules.size} reglas",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceSecondary
                    )
                }
                Surface(
                    color = if (isSelected) colors.successAccent else colors.surfaceVariant,
                    shape = KofuDesignSystem.ButtonShape,
                    modifier = Modifier
                        .clip(KofuDesignSystem.ButtonShape)
                        .clickable { onSelect() }
                ) {
                    Text(
                        text = if (isSelected) "ACTIVA" else "USAR",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = if (isSelected) colors.sendButtonText else colors.onSurface,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                    )
                }
            }

            if (guide.tone.isNotBlank()) {
                Text(
                    text = guide.tone,
                    fontSize = 11.sp,
                    color = colors.onSurfaceSecondary,
                    maxLines = if (expanded) 6 else 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (expanded) {
                HorizontalDivider(color = colors.divider)
                if (guide.requiredSections.isNotEmpty()) {
                    Text(
                        text = "SECCIONES REQUERIDAS",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceMuted
                    )
                    guide.requiredSections.forEachIndexed { idx, sec ->
                        Text(
                            text = "${idx + 1}. ${sec.title} — ${sec.objective}",
                            fontSize = 10.5.sp,
                            color = colors.onSurfaceSecondary
                        )
                    }
                }
                if (guide.rules.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "REGLAS EDITORIALES",
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = colors.onSurfaceMuted
                    )
                    guide.rules.forEach { rule ->
                        Text(
                            text = "• $rule",
                            fontSize = 10.5.sp,
                            color = colors.onSurfaceSecondary
                        )
                    }
                }
            }
        }
    }
}
