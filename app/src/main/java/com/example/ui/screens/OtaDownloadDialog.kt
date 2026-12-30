package com.example.ui.screens

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.FirmwareDownloader
import com.example.core.OplusOtaClient
import com.example.core.OplusRegion
import com.example.core.OtaQueryResult
import com.example.core.ResolvedOtaPackage

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OtaDownloadDialog(
    queryResult: OtaQueryResult?,
    isQuerying: Boolean,
    onQueryOplus: (
        model: String,
        otaVersion: String,
        region: OplusRegion,
        nvCarrier: String
    ) -> Unit,
    onDownloadResolved: (ResolvedOtaPackage, String) -> Unit,
    onDownloadDirectUrl: (url: String, fileName: String) -> Unit,
    onDismiss: () -> Unit
) {
    var modeTab by remember { mutableIntStateOf(0) } // 0 = OPLUS Official Server, 1 = Direct / downloadCheck URL

    val defaultPreset = OplusOtaClient.devicePresets.first()
    var selectedPresetId by remember { mutableStateOf(defaultPreset.id) }
    var model by remember { mutableStateOf(defaultPreset.model) }
    var otaVersion by remember { mutableStateOf(defaultPreset.otaVersion) }
    var region by remember { mutableStateOf(defaultPreset.region) }
    var nvCarrier by remember { mutableStateOf(defaultPreset.nvCarrier) }

    var directUrl by remember { mutableStateOf("") }
    var directFileName by remember { mutableStateOf("") }

    val scheme = MaterialTheme.colorScheme

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.ota_download_title),
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilterChip(
                        selected = modeTab == 0,
                        onClick = { modeTab = 0 },
                        label = { Text("OPLUS Server") },
                        leadingIcon = { Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("ota_tab_oplus")
                    )
                    FilterChip(
                        selected = modeTab == 1,
                        onClick = { modeTab = 1 },
                        label = { Text("Direct URL") },
                        leadingIcon = { Icon(Icons.Default.Link, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("ota_tab_direct")
                    )
                }

                if (modeTab == 0) {
                    Text(
                        text = "Gateway: https://${region.host}/update/v5 (RSA-OAEP + AES-256-CTR built-in)",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.secondary
                    )

                    Text(
                        text = "COLOROS 17 PRESETS (MALI / DIMENSITY)",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary
                    )

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OplusOtaClient.devicePresets.forEach { preset ->
                            FilterChip(
                                selected = selectedPresetId == preset.id,
                                onClick = {
                                    selectedPresetId = preset.id
                                    model = preset.model
                                    otaVersion = preset.otaVersion
                                    region = preset.region
                                    nvCarrier = preset.nvCarrier
                                },
                                label = { Text(preset.displayName, style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.testTag("preset_${preset.id}")
                            )
                        }
                    }

                    Text(
                        text = "REGION",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OplusRegion.entries.forEach { r ->
                            FilterChip(
                                selected = region == r,
                                onClick = {
                                    region = r
                                    nvCarrier = r.nvCarrier
                                },
                                label = { Text(r.code) },
                                modifier = Modifier.testTag("region_${r.code.lowercase()}")
                            )
                        }
                    }

                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Device Model (e.g. CPH2659EEA, PKB110)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_model_input")
                    )
                    OutlinedTextField(
                        value = otaVersion,
                        onValueChange = { otaVersion = it },
                        label = { Text("Base OTA Version") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_version_input")
                    )
                    OutlinedTextField(
                        value = nvCarrier,
                        onValueChange = { nvCarrier = it },
                        label = { Text("NV Carrier ID") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_nvcarrier_input")
                    )

                    Button(
                        onClick = { onQueryOplus(model, otaVersion, region, nvCarrier) },
                        enabled = !isQuerying && model.isNotBlank() && otaVersion.isNotBlank(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_query_button")
                    ) {
                        if (isQuerying) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = scheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Querying ${region.host}...")
                        } else {
                            Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.action_check_oplus_ota))
                        }
                    }

                    if (queryResult != null) {
                        val pkg = queryResult.pkg
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (pkg != null) scheme.secondaryContainer.copy(alpha = 0.4f) else scheme.errorContainer.copy(alpha = 0.4f),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(
                                    1.dp,
                                    if (pkg != null) scheme.secondary else scheme.error,
                                    RoundedCornerShape(12.dp)
                                )
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (pkg != null) {
                                    Text(
                                        text = "RESOLVED: ${pkg.versionName}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = scheme.secondary
                                    )
                                    Text(
                                        text = "${pkg.realOsVersion} • ${pkg.realAndroidVersion} • ${FirmwareDownloader.formatBytes(pkg.sizeBytes)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurface
                                    )
                                    if (pkg.securityPatch.isNotBlank()) {
                                        Text(
                                            text = "Security patch: ${pkg.securityPatch}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                    if (pkg.md5.isNotBlank()) {
                                        Text(
                                            text = "MD5: ${pkg.md5}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = scheme.onSurfaceVariant
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Button(
                                        onClick = {
                                            onDownloadResolved(pkg, nvCarrier)
                                            onDismiss()
                                        },
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .testTag("ota_download_resolved_button")
                                    ) {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Download Full OTA (${FirmwareDownloader.formatBytes(pkg.sizeBytes)})")
                                    }
                                } else {
                                    Text(
                                        text = "SERVER RESPONSE (${queryResult.serverCode})",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = scheme.error
                                    )
                                    Text(
                                        text = queryResult.error ?: "No OTA package returned.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = scheme.onSurface
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        text = "Paste any official ColorOS 17 OTA .zip, OPLUS /downloadCheck URL (automatically resolves oplus-ota CDN redirects), AOSP 17 GSI .zip, or payload.bin URL. Supports HTTP Range pause & resume.",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = directUrl,
                        onValueChange = { directUrl = it },
                        label = { Text("OTA / downloadCheck / GSI URL") },
                        placeholder = { Text("https://component-ota-eu.allawnos.com/downloadCheck?...") },
                        maxLines = 3,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_direct_url_input")
                    )

                    OutlinedTextField(
                        value = directFileName,
                        onValueChange = { directFileName = it },
                        label = { Text("Save as filename (optional)") },
                        placeholder = { Text("coloros17_findx8_ota.zip") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_direct_filename_input")
                    )

                    Button(
                        onClick = {
                            onDownloadDirectUrl(directUrl, directFileName)
                            onDismiss()
                        },
                        enabled = directUrl.trim().startsWith("http://") || directUrl.trim().startsWith("https://"),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ota_start_direct_download_button")
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.action_start_download))
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("ota_dialog_close")
            ) {
                Text("Close")
            }
        }
    )
}
