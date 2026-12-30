package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.BootGpuMode
import com.example.core.ContainerConfig
import com.example.core.DownloadPhase
import com.example.core.DownloadState
import com.example.core.FirmwareDownloader
import com.example.core.HardwareTelemetry
import com.example.core.OplusRegion
import com.example.core.OtaQueryResult
import com.example.core.ResolvedOtaPackage
import com.example.core.RuntimeProcessStatus
import com.example.core.UnpackState
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ContainersScreen(
    telemetry: HardwareTelemetry,
    gpuMode: BootGpuMode,
    containers: List<ContainerConfig>,
    runtimeStatus: RuntimeProcessStatus,
    downloadState: DownloadState,
    unpackState: UnpackState,
    lastOtaError: String?,
    otaQueryResult: OtaQueryResult?,
    isQueryingOta: Boolean,
    onSelectGpuMode: (BootGpuMode) -> Unit,
    onQueryOplus: (String, String, OplusRegion, String) -> Unit,
    onDownloadResolvedOta: (ResolvedOtaPackage, String) -> Unit,
    onDownloadDirectUrl: (String, String) -> Unit,
    onPauseDownload: () -> Unit,
    onResumeDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDismissDownloadCard: () -> Unit,
    onDismissOtaError: () -> Unit,
    onImportOta: () -> Unit,
    onCreateSandbox: (String, String) -> Unit,
    onUnpackContainer: (ContainerConfig) -> Unit,
    onBootContainer: (ContainerConfig) -> Unit,
    onStopContainer: () -> Unit,
    onDeleteContainer: (String) -> Unit
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var showDownloadDialog by remember { mutableStateOf(false) }

    if (showCreateDialog) {
        CreateContainerDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { name, profile ->
                showCreateDialog = false
                onCreateSandbox(name, profile)
            }
        )
    }

    if (showDownloadDialog) {
        OtaDownloadDialog(
            queryResult = otaQueryResult,
            isQuerying = isQueryingOta,
            onQueryOplus = onQueryOplus,
            onDownloadResolved = onDownloadResolvedOta,
            onDownloadDirectUrl = onDownloadDirectUrl,
            onDismiss = { showDownloadDialog = false }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Atmospheric Hero Telemetry & Firmware Actions Card
        item {
            val scheme = MaterialTheme.colorScheme
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                scheme.primaryContainer.copy(alpha = 0.65f),
                                scheme.surfaceVariant,
                                scheme.surface
                            )
                        )
                    )
                    .border(1.dp, scheme.outline, RoundedCornerShape(22.dp))
                    .padding(20.dp)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "COLORBOX RUNTIME",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.primary
                            )
                            Text(
                                text = "ColorOS 17 Host",
                                style = MaterialTheme.typography.headlineLarge,
                                color = scheme.onBackground
                            )
                        }
                        val isRunning = runtimeStatus.activeContainerId != null
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (isRunning) scheme.secondaryContainer else scheme.surface,
                            modifier = Modifier.border(
                                1.dp,
                                if (isRunning) scheme.secondary else scheme.outline,
                                RoundedCornerShape(50)
                            )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isRunning) scheme.secondary
                                            else scheme.onSurfaceVariant
                                        )
                                )
                                Text(
                                    text = if (isRunning) runtimeStatus.bootStage.take(18) else "IDLE",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isRunning) scheme.secondary else scheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    Text(
                        text = "Unrooted userspace container with Path A stock Mali Vulkan (no PanVK), CrAU v2 + EROFS ColorOS 17 unpacker, and in-app OPLUS OTA downloader.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        StatusChip(
                            label = telemetry.gpuName.take(26),
                            ok = telemetry.vulkanAvailable && !telemetry.isPanVk
                        )
                        StatusChip(
                            label = "Vulkan ${telemetry.vulkanApiVersion}",
                            ok = telemetry.vulkanAvailable
                        )
                        StatusChip(
                            label = "${telemetry.pageSizeBytes / 1024} KB Pages",
                            ok = true
                        )
                        StatusChip(
                            label = if (telemetry.isArm64) "ARM64 Host" else "x86_64 Emulator",
                            ok = telemetry.isArm64
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChip(
                            selected = gpuMode == BootGpuMode.PATH_A_MALI_VULKAN,
                            onClick = { onSelectGpuMode(BootGpuMode.PATH_A_MALI_VULKAN) },
                            label = {
                                Text(
                                    text = "Path A Mali Vulkan",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mode_path_a_chip")
                        )
                        FilterChip(
                            selected = gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK,
                            onClick = { onSelectGpuMode(BootGpuMode.EMULATOR_CPU_FALLBACK) },
                            label = {
                                Text(
                                    text = "Emulator CPU Mode",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("mode_emulator_cpu_chip")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { showDownloadDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("download_ota_button")
                        ) {
                            Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_download_ota),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        FilledTonalButton(
                            onClick = onImportOta,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("import_ota_button")
                        ) {
                            Icon(Icons.Default.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.action_import_firmware),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { showCreateDialog = true },
                            modifier = Modifier
                                .border(1.dp, scheme.outline, RoundedCornerShape(12.dp))
                                .testTag("create_container_button")
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = stringResource(R.string.action_create_sandbox),
                                tint = scheme.primary
                            )
                        }
                    }
                }
            }
        }

        // Only show DownloadProgressCard while actively downloading, paused, or failed
        // (once completed, the firmware is represented directly on its ContainerCard below)
        if (downloadState.phase != DownloadPhase.IDLE && downloadState.phase != DownloadPhase.COMPLETED) {
            item {
                DownloadProgressCard(
                    state = downloadState,
                    onPause = onPauseDownload,
                    onResume = onResumeDownload,
                    onCancel = onCancelDownload,
                    onDismiss = onDismissDownloadCard
                )
            }
        }

        // Only show OTA error banner if an import/inspection failed
        if (lastOtaError != null) {
            item {
                val scheme = MaterialTheme.colorScheme
                Card(
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = scheme.errorContainer.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, scheme.error, RoundedCornerShape(16.dp))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "FIRMWARE ERROR",
                                style = MaterialTheme.typography.labelMedium,
                                color = scheme.error
                            )
                            Text(
                                text = lastOtaError,
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurface
                            )
                        }
                        IconButton(onClick = onDismissOtaError) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = scheme.error)
                        }
                    }
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "CONTAINERS (${containers.size})",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (runtimeStatus.activeContainerId != null) {
                    TextButton(
                        onClick = onStopContainer,
                        modifier = Modifier.testTag("stop_all_button")
                    ) {
                        Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.action_stop_container))
                    }
                }
            }
        }

        if (containers.isEmpty()) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Outlined.Layers,
                            contentDescription = null,
                            modifier = Modifier.size(40.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "No firmware containers yet",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "Tap Download OTA above to fetch ColorOS 17 directly from OPPO, or Import Local to pick a downloaded OTA archive.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(containers, key = { it.id }) { container ->
                val isActive = runtimeStatus.activeContainerId == container.id
                val thisUnpack = if (unpackState.containerId == container.id) unpackState else null
                ContainerCard(
                    container = container,
                    isActive = isActive,
                    unpackState = thisUnpack,
                    anyUnpacking = unpackState.isUnpacking,
                    onUnpack = { onUnpackContainer(container) },
                    onBoot = { onBootContainer(container) },
                    onStop = onStopContainer,
                    onDelete = { onDeleteContainer(container.id) }
                )
            }
        }
    }
}

@Composable
private fun DownloadProgressCard(
    state: DownloadState,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val borderColor = when (state.phase) {
        DownloadPhase.FAILED -> scheme.error
        DownloadPhase.PAUSED -> scheme.tertiary
        else -> scheme.primary
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, borderColor, RoundedCornerShape(16.dp))
            .testTag("download_progress_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "OTA DOWNLOAD • ${state.phase.name}",
                        style = MaterialTheme.typography.labelMedium,
                        color = borderColor
                    )
                    Text(
                        text = state.fileName.ifBlank { "Resolving OTA image..." },
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row {
                    if (state.phase == DownloadPhase.DOWNLOADING) {
                        IconButton(
                            onClick = onPause,
                            modifier = Modifier.testTag("download_pause_button")
                        ) {
                            Icon(
                                Icons.Default.Pause,
                                contentDescription = stringResource(R.string.action_pause_download),
                                tint = scheme.primary
                            )
                        }
                    } else if (state.phase == DownloadPhase.PAUSED || state.phase == DownloadPhase.FAILED) {
                        IconButton(
                            onClick = onResume,
                            modifier = Modifier.testTag("download_resume_button")
                        ) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.action_resume_download),
                                tint = scheme.secondary
                            )
                        }
                    }
                    IconButton(
                        onClick = if (state.phase == DownloadPhase.FAILED) onDismiss else onCancel,
                        modifier = Modifier.testTag("download_cancel_button")
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = stringResource(R.string.action_cancel_download),
                            tint = scheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (state.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = { state.progressFraction },
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (state.isActive) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            val speedMb = state.speedBytesPerSec / (1024.0 * 1024.0)
            val statsLine = buildString {
                append(FirmwareDownloader.formatBytes(state.downloadedBytes))
                if (state.totalBytes > 0L) {
                    append(" / ")
                    append(FirmwareDownloader.formatBytes(state.totalBytes))
                }
                if (speedMb > 0.01) {
                    append(String.format(Locale.US, " • %.2f MB/s", speedMb))
                }
                if (state.etaSeconds > 0L) {
                    val m = state.etaSeconds / 60L
                    val s = state.etaSeconds % 60L
                    append(" • ETA ${m}m ${s}s")
                }
            }

            Text(
                text = state.error ?: state.statusDetail.ifBlank { statsLine },
                style = MaterialTheme.typography.bodySmall,
                color = if (state.error != null) scheme.error else scheme.onSurfaceVariant
            )
            if (state.error == null && state.downloadedBytes > 0L) {
                Text(
                    text = statsLine,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.primary
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ContainerCard(
    container: ContainerConfig,
    isActive: Boolean,
    unpackState: UnpackState?,
    anyUnpacking: Boolean,
    onUnpack: () -> Unit,
    onBoot: () -> Unit,
    onStop: () -> Unit,
    onDelete: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val isUnpackingThis = unpackState?.isUnpacking == true
    val hasOtaFile = container.firmwareFilePath.isNotBlank()

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = scheme.surfaceVariant),
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = 1.dp,
                color = when {
                    isActive -> scheme.secondary
                    isUnpackingThis -> scheme.primary
                    container.hasGuestInit -> scheme.secondary.copy(alpha = 0.6f)
                    else -> scheme.outline
                },
                shape = RoundedCornerShape(18.dp)
            )
            .testTag("container_card_${container.id}")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = container.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = scheme.onSurface
                    )
                    Text(
                        text = container.profile,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onDelete,
                    enabled = !isUnpackingThis,
                    modifier = Modifier.testTag("delete_container_${container.id}")
                ) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = stringResource(R.string.action_delete),
                        tint = scheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = "Archive: ${container.firmwareSource}",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.primary
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    Icons.Outlined.Memory,
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                    tint = if (container.hasGuestInit) scheme.secondary else scheme.tertiary
                )
                Text(
                    text = when {
                        isUnpackingThis -> unpackState.stage.ifBlank { "Unpacking ColorOS 17..." }
                        container.hasGuestInit -> "Rootfs unpacked • /system/bin/init ready • ${container.patchedSyscallCount} svc #0 patched"
                        hasOtaFile -> "OTA downloaded • Tap Unpack Firmware to extract /system/bin/init"
                        else -> "${container.binderDomains} Binder domains • No OTA archive attached"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = if (container.hasGuestInit) scheme.secondary else scheme.onSurfaceVariant
                )
            }

            if (isUnpackingThis) {
                LinearProgressIndicator(
                    progress = { unpackState.progress },
                    modifier = Modifier.fillMaxWidth()
                )
            } else if (unpackState?.error != null) {
                Text(
                    text = unpackState.error,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.error
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                container.partitionsDetected.take(7).forEach { part ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = scheme.surface
                    ) {
                        Text(
                            text = "/$part",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!container.hasGuestInit && hasOtaFile) {
                    Button(
                        onClick = onUnpack,
                        enabled = !anyUnpacking,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("unpack_container_${container.id}")
                    ) {
                        Icon(Icons.Default.Unarchive, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isUnpackingThis) "Unpacking..." else stringResource(R.string.action_unpack_firmware),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(
                        onClick = onBoot,
                        enabled = !isUnpackingThis,
                        modifier = Modifier.testTag("boot_container_${container.id}")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (isActive) "Display" else "Test")
                    }
                } else {
                    Button(
                        onClick = onBoot,
                        enabled = !isUnpackingThis,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("boot_container_${container.id}")
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isActive) "Open Live Display" else stringResource(R.string.action_boot_container))
                    }
                    if (isActive) {
                        OutlinedButton(
                            onClick = onStop,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.error),
                            modifier = Modifier.testTag("stop_container_${container.id}")
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Stop")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusChip(label: String, ok: Boolean) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = if (ok) scheme.surface.copy(alpha = 0.9f) else scheme.tertiaryContainer.copy(alpha = 0.7f),
        modifier = Modifier.border(
            1.dp,
            if (ok) scheme.outline else scheme.tertiary,
            RoundedCornerShape(8.dp)
        )
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) scheme.onSurface else scheme.tertiary,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun CreateContainerDialog(
    onDismiss: () -> Unit,
    onConfirm: (String, String) -> Unit
) {
    var name by remember { mutableStateOf("ColorOS 17 Find X8") }
    var profile by remember { mutableStateOf("ColorOS 17 (Dimensity/Mali) • Path A Vulkan") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.action_create_sandbox)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Container Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("container_name_input")
                )
                OutlinedTextField(
                    value = profile,
                    onValueChange = { profile = it },
                    label = { Text("Target Firmware Profile") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("container_profile_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name, profile) },
                modifier = Modifier.testTag("confirm_create_container")
            ) {
                Text("Stage Container")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
