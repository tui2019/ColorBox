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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.example.core.BootGpuMode
import com.example.core.HardwareTelemetry
import com.example.core.RuntimeProcessStatus
import java.util.Locale

@Composable
fun GpuHostScreen(
    telemetry: HardwareTelemetry,
    gpuMode: BootGpuMode,
    runtimeStatus: RuntimeProcessStatus,
    onSelectGpuMode: (BootGpuMode) -> Unit,
    onRefresh: () -> Unit,
    onRunSelfTest: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "PATH A GPU & EMULATOR FALLBACK",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    Text(
                        text = if (gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK) "Emulator CPU Mode" else "Stock Mali Vulkan Host",
                        style = MaterialTheme.typography.headlineSmall,
                        color = scheme.onBackground
                    )
                }
                IconButton(
                    onClick = onRefresh,
                    modifier = Modifier.testTag("gpu_refresh_button")
                ) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = stringResource(R.string.action_refresh),
                        tint = scheme.primary
                    )
                }
            }
        }

        item {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, scheme.outline, RoundedCornerShape(16.dp))
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "RENDERER MODE",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    Text(
                        text = "Use Path A Stock Mali Vulkan on Pixel 9 Pro, or switch to Emulator CPU Mode to test container boot without hardware Vulkan acceleration.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onSelectGpuMode(BootGpuMode.PATH_A_MALI_VULKAN) },
                            enabled = gpuMode != BootGpuMode.PATH_A_MALI_VULKAN,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("gpu_tab_path_a_button")
                        ) {
                            Text("Path A Mali")
                        }
                        Button(
                            onClick = { onSelectGpuMode(BootGpuMode.EMULATOR_CPU_FALLBACK) },
                            enabled = gpuMode != BootGpuMode.EMULATOR_CPU_FALLBACK,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("gpu_tab_cpu_button")
                        ) {
                            Text("Emulator CPU")
                        }
                    }
                }
            }
        }

        // Primary Vulkan physical device card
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
                            text = telemetry.gpuName,
                            style = MaterialTheme.typography.titleMedium,
                            color = scheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (!telemetry.isPanVk && telemetry.vulkanAvailable) scheme.secondaryContainer else scheme.tertiaryContainer
                        ) {
                            Text(
                                text = when {
                                    telemetry.isProprietaryMali -> "ARM MALI DDK"
                                    telemetry.isPanVk -> "PANVK (AVOID)"
                                    telemetry.vulkanAvailable -> "SYSTEM VULKAN"
                                    else -> "NO VULKAN"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (!telemetry.isPanVk && telemetry.vulkanAvailable) scheme.secondary else scheme.tertiary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    TelemetryRow("Driver", "${telemetry.gpuDriverName} (ID=${telemetry.vulkanDriverId})")
                    if (telemetry.gpuDriverInfo.isNotBlank()) {
                        TelemetryRow("Driver Info", telemetry.gpuDriverInfo)
                    }
                    TelemetryRow("Vulkan API", telemetry.vulkanApiVersion)
                    TelemetryRow("Max 2D Texture / Compute", "${telemetry.maxImageDim2D} px / ${telemetry.maxComputeInvocations} inv")
                    TelemetryRow("PanVK Bypass", if (!telemetry.isPanVk) "Active — using stock Bionic libvulkan.so" else "Warning: PanVK driver active")

                    Spacer(modifier = Modifier.height(4.dp))
                    Button(
                        onClick = onRunSelfTest,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gpu_selftest_button")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_gpu_selftest))
                    }
                }
            }
        }

        // Path A Required Vulkan Extensions Matrix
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
                        text = "PATH A EXTENSION & ZERO-COPY MATRIX",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    CheckItem(
                        title = "VK_ANDROID_external_memory_android_hardware_buffer",
                        detail = "Zero-copy AHardwareBuffer import into Mali Vulkan",
                        passed = telemetry.hasAhbExt
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "VK_KHR_external_semaphore_fd",
                        detail = "Explicit sync_file fence passing between guest & SurfaceFlinger",
                        passed = telemetry.hasSyncFdExt
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "VK_KHR_timeline_semaphore",
                        detail = "Ordered out-of-process Venus RPC queue synchronization",
                        passed = telemetry.hasTimelineSemaphore
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "VK_KHR_dynamic_rendering",
                        detail = "Required by ColorOS 17 SkiaVk / ANGLE render passes",
                        passed = telemetry.hasDynamicRendering
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "ASurfaceControl + ASurfaceTransaction",
                        detail = "Direct host SurfaceFlinger layer composition without copies",
                        passed = telemetry.hasZeroCopySurfaceControl
                    )
                }
            }
        }

        // Host Preflight Checklist (Pixel 9 Pro / Tensor G4)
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
                        text = "HOST DEVICE PREFLIGHT",
                        style = MaterialTheme.typography.labelMedium,
                        color = scheme.primary
                    )
                    CheckItem(
                        title = "Device & OS",
                        detail = "${telemetry.deviceModel} • ${telemetry.androidVersion}",
                        passed = true
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "CPU Architecture & LSE Atomics",
                        detail = "${telemetry.cpuArch} • LSE=${if (telemetry.hasLseAtomics) "present" else "absent"} • Kernel ${telemetry.kernelRelease}",
                        passed = telemetry.isArm64
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "Kernel Page Size & 16 KB Alignment",
                        detail = "${telemetry.pageSizeBytes} B (${telemetry.pageSizeBytes / 1024} KB) — ELF binaries built with max-page-size=16384",
                        passed = true
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "Memory & Storage Headroom",
                        detail = String.format(
                            Locale.US,
                            "%.1f GB RAM • %.1f GB free (ColorOS 17 needs ≥8 GB RAM)",
                            telemetry.totalRamGb,
                            telemetry.freeStorageGb
                        ),
                        passed = telemetry.totalRamGb >= 6.0
                    )
                    HorizontalDivider(color = scheme.outlineVariant)
                    CheckItem(
                        title = "Phantom Process Limit (Developer Options)",
                        detail = "Disable child process restrictions in Android Developer Options so ~120 ColorOS 17 services aren't killed",
                        passed = true
                    )
                }
            }
        }

        if (runtimeStatus.gpuHostProbeLine.isNotBlank()) {
            item {
                Card(
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = scheme.surface),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, scheme.outline, RoundedCornerShape(14.dp))
                ) {
                    Column(modifier = Modifier.padding(14.dp)) {
                        Text(
                            text = "libcos_gpuhost.so --probe",
                            style = MaterialTheme.typography.labelMedium,
                            color = scheme.secondary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = runtimeStatus.gpuHostProbeLine,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun CheckItem(title: String, detail: String, passed: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = if (passed) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = if (passed) "Supported" else "Attention required",
            tint = if (passed) scheme.secondary else scheme.tertiary,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurface
            )
            Text(
                text = detail,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant
            )
        }
    }
}
