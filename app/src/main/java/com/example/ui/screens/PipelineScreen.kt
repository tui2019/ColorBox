package com.example.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.HardwareTelemetry
import com.example.core.PatchScanResult
import com.example.core.RuntimeProcessStatus

@Composable
fun PipelineScreen(
    telemetry: HardwareTelemetry,
    runtimeStatus: RuntimeProcessStatus,
    lastPatchScan: PatchScanResult?,
    onScanBionic: () -> Unit,
    onRefreshBinder: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column {
                Text(
                    text = "USERSPACE KERNEL & PATH A STACK",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.primary
                )
                Text(
                    text = "Runtime Pipeline",
                    style = MaterialTheme.typography.headlineSmall,
                    color = scheme.onBackground
                )
            }
        }

        // Visual Path A Architecture Chain
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, scheme.outline, RoundedCornerShape(18.dp))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    PipelineNode(
                        badge = "GUEST PROCESS",
                        title = "ColorOS 17 / Android 17 (Bionic + Patched svc #0)",
                        detail = "SkiaVk / ANGLE / SurfaceFlinger -> vulkan.cos.so + gralloc.cos.so + hwc3.cos.so"
                    )
                    Icon(
                        Icons.Default.ArrowDownward,
                        contentDescription = null,
                        tint = scheme.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    PipelineNode(
                        badge = "IPC & KERNEL EMU",
                        title = "libcos_runtime.so (RT_BASE 0x2000000000)",
                        detail = "3-Domain Binder (binder / hwbinder / vndbinder + Scatter-Gather) • BPF seccomp net • gpu.sock"
                    )
                    Icon(
                        Icons.Default.ArrowDownward,
                        contentDescription = null,
                        tint = scheme.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                    PipelineNode(
                        badge = "PATH A GPU HOST",
                        title = "libcos_gpuhost.so (Normal Host Android Process)",
                        detail = "Stock ${telemetry.gpuName} (${telemetry.vulkanApiVersion}, NO PanVK) • AHardwareBuffer -> ASurfaceTransaction"
                    )
                }
            }
        }

        // Bionic ELF svc #0 Fast-Path Patcher Tool
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, scheme.outline, RoundedCornerShape(18.dp))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "BIONIC ELF64 SVC #0 FAST-PATH SCANNER",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    Text(
                        text = "Scans ARM64 Bionic libc.so / linker64 executable segments for intercepted syscalls (`mov x8, #nr; svc #0`) that ColorBox rewrites into ~2 ns direct jumps to `.stubs`.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                    Button(
                        onClick = onScanBionic,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("scan_bionic_button")
                    ) {
                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_scan_bionic))
                    }

                    if (lastPatchScan != null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = scheme.surface,
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = lastPatchScan.path,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = scheme.primary
                                )
                                if (lastPatchScan.error != null) {
                                    Text(
                                        text = lastPatchScan.error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.tertiary
                                    )
                                } else {
                                    Text(
                                        text = "Exec text: ${lastPatchScan.execSegmentBytes / 1024} KiB • Total svc #0: ${lastPatchScan.totalSvcSites}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurface
                                    )
                                    Text(
                                        text = "Fast-path patchable: ${lastPatchScan.patchableFastPathSites} • Seccomp fallback: ${lastPatchScan.seccompFallbackSites}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.secondary
                                    )
                                    if (lastPatchScan.matchedSyscallNumbers.isNotEmpty()) {
                                        Text(
                                            text = "Matched NRs: ${lastPatchScan.matchedSyscallNumbers.take(16).joinToString(", ")}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 3-Domain Scatter-Gather Binder Live Inspector
        item {
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, scheme.outline, RoundedCornerShape(18.dp))
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "3-DOMAIN SCATTER-GATHER BINDER",
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.primary
                        )
                        FilledTonalButton(
                            onClick = onRefreshBinder,
                            modifier = Modifier.testTag("refresh_binder_button")
                        ) {
                            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Dump -b")
                        }
                    }

                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = scheme.surface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Text(
                                text = runtimeStatus.runtimeBinaryInfo.ifBlank { "Probing libcos_runtime.so..." },
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.secondary
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = runtimeStatus.binderDumpOutput.ifBlank {
                                    "Start a container or tap 'Dump -b' to inspect /dev/binder, /dev/hwbinder, and /dev/vndbinder shared arena."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PipelineNode(badge: String, title: String, detail: String) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = scheme.surface,
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, scheme.outlineVariant, RoundedCornerShape(12.dp))
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall,
                color = scheme.primary
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = scheme.onSurface
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
        }
    }
}
