package com.kofu.assistant.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kofu.assistant.repository.DebugMetrics
import com.kofu.assistant.ui.theme.KofuDesignSystem
import com.kofu.assistant.ui.theme.LocalKofuColors
import java.util.Locale

@Composable
fun DebugHud(
    metrics: DebugMetrics,
    isVisible: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = LocalKofuColors.current
    var showRawInspector by remember { mutableStateOf(false) }

    AnimatedVisibility(
        visible = isVisible,
        enter = fadeIn() + expandVertically(),
        exit = fadeOut() + shrinkVertically(),
        modifier = modifier
    ) {
        Surface(
            color = colors.surface,
            shape = KofuDesignSystem.CardShape,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 4.dp)
                .clip(KofuDesignSystem.CardShape)
                .border(1.dp, colors.divider, KofuDesignSystem.CardShape)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                // Row 0: Header + SLOT + SWAP + RAW + Close
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val slotColor = when (metrics.activeSlot.uppercase(Locale.US)) {
                            "DOCUMENT" -> colors.warningAccent
                            "CHAT" -> colors.successAccent
                            else -> colors.accentSecondary
                        }
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(KofuDesignSystem.ButtonShape)
                                .background(slotColor)
                        )
                        Text(
                            text = "SLOT:${metrics.activeSlot.ifBlank { "CHAT" }}",
                            color = colors.onSurface,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "SWAP:${if (metrics.swapMs > 0) "${metrics.swapMs}ms" else "--"}",
                            color = colors.accentSecondary,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val secText = if (metrics.totalSections > 0) {
                            "Sec ${metrics.currentSection}/${metrics.totalSections}"
                        } else {
                            "Sec --"
                        }
                        Text(
                            text = secText,
                            color = if (metrics.totalSections > 0) colors.accent else colors.onSurfaceMuted,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )

                        Text(
                            text = "RAW",
                            color = colors.onSurfaceSecondary,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier
                                .clip(KofuDesignSystem.ButtonShape)
                                .clickable { showRawInspector = true }
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        )

                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cerrar HUD",
                            tint = colors.onSurfaceMuted,
                            modifier = Modifier
                                .size(14.dp)
                                .clickable { onClose() }
                        )
                    }
                }

                // Row 1: DEC/PRE t/s • TTFT • KV reused • Tokens
                val effectiveDecode = if (metrics.decodeTps > 0.0) metrics.decodeTps else metrics.tokensPerSec
                val decLabel = if (effectiveDecode > 0.0) String.format(Locale.US, "%.1f", effectiveDecode) else "--"
                val preLabel = if (metrics.prefillTps > 0.0) String.format(Locale.US, "%.0f", metrics.prefillTps) else "--"
                val ttftLabel = if (metrics.latencyFirstTokenMs > 0L) "${metrics.latencyFirstTokenMs}ms" else "--"

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "DEC/PRE:$decLabel/$preLabel t/s",
                        color = colors.onSurface,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "TTFT:$ttftLabel",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "KV:${metrics.kvReusedTokens}",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "${metrics.tokensGenerated}t",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }

                // Row 2: HEADROOM/°C • AnonRSS/Avail • HW
                val headroomStr = metrics.thermalHeadroom?.let { String.format(Locale.US, "%.2f", it) } ?: "--"
                val tempStr = metrics.temperatureC?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"
                val thermalColor = when (metrics.thermalState.uppercase(Locale.US)) {
                    "CRITICAL", "CRITICAL_COOLDOWN" -> colors.errorAccent
                    "HOT", "HOT_PACING" -> colors.warningAccent
                    "WARM", "WARM_SUSTAINED" -> colors.accentSecondary
                    else -> colors.successAccent
                }
                val anonStr = if (metrics.rssAnonMb > 0L) "${metrics.rssAnonMb}M" else "${metrics.memoryRssMb}M"
                val availStr = if (metrics.availableRamMb > 0L) "${metrics.availableRamMb}M" else "--"

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "THR:${metrics.thermalState} $headroomStr/$tempStr",
                        color = thermalColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "Anon/Avail:$anonStr/$availStr",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Row 3: HW Tier • RAG • Active Model
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "HW:${metrics.hardwareTier}",
                        color = colors.successAccent,
                        fontSize = 9.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        text = "RAG:${metrics.activeRagDomain}(${metrics.ragLookupMs}ms)",
                        color = colors.onSurfaceSecondary,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = metrics.activeModel.ifEmpty { "Inactivo" },
                        color = colors.accentSecondary,
                        fontSize = 9.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }

    if (showRawInspector) {
        AlertDialog(
            onDismissRequest = { showRawInspector = false },
            title = {
                Text(
                    text = "Inspección Raw & Telemetría",
                    fontWeight = FontWeight.Bold,
                    color = colors.onSurface,
                    fontSize = 15.sp,
                    fontFamily = FontFamily.Monospace
                )
            },
            text = {
                val scroll = rememberScrollState()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(340.dp)
                        .verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "SLOT=${metrics.activeSlot} | SWAP=${metrics.swapMs}ms | DEC=${String.format(Locale.US, "%.1f", metrics.decodeTps)} | PRE=${String.format(Locale.US, "%.1f", metrics.prefillTps)} | KV=${metrics.kvReusedTokens} | AnonRSS=${metrics.rssAnonMb}MB | FileRSS=${metrics.rssFileMb}MB | Avail=${metrics.availableRamMb}MB",
                        color = colors.accentSecondary,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )

                    Text(
                        text = "PROMPT ENVIADO",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Surface(
                        color = colors.codeBlockBackground,
                        shape = KofuDesignSystem.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.codeBlockBorder, KofuDesignSystem.ButtonShape)
                    ) {
                        Text(
                            text = metrics.lastRawPrompt.ifEmpty { "(Sin prompt registrado)" },
                            color = colors.onSurface,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(8.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(6.dp))

                    Text(
                        text = "RESPUESTA RAW",
                        color = colors.onSurfaceSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                    Surface(
                        color = colors.codeBlockBackground,
                        shape = KofuDesignSystem.ButtonShape,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.codeBlockBorder, KofuDesignSystem.ButtonShape)
                    ) {
                        Text(
                            text = metrics.lastRawResponse.ifEmpty { "(Sin respuesta registrada)" },
                            color = colors.onSurface,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.padding(8.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRawInspector = false }) {
                    Text("Cerrar", color = colors.onSurface, fontSize = 12.sp)
                }
            },
            containerColor = colors.surface,
            shape = KofuDesignSystem.DialogShape
        )
    }
}
