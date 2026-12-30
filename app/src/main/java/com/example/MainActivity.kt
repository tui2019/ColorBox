package com.example

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeveloperBoard
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.outlined.DeveloperBoard
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.ContainerConfig
import com.example.ui.ColorBoxViewModel
import com.example.ui.ConsoleTab
import com.example.ui.screens.ContainersScreen
import com.example.ui.screens.GpuHostScreen
import com.example.ui.screens.LogsScreen
import com.example.ui.screens.PipelineScreen
import com.example.ui.theme.ColorBoxTheme

class MainActivity : ComponentActivity() {
    private val viewModel: ColorBoxViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            ColorBoxTheme {
                ColorBoxApp(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun ColorBoxApp(viewModel: ColorBoxViewModel) {
    val context = LocalContext.current
    val selectedTab by viewModel.selectedTab.collectAsStateWithLifecycle()
    val telemetry by viewModel.telemetry.collectAsStateWithLifecycle()
    val gpuMode by viewModel.gpuMode.collectAsStateWithLifecycle()
    val containers by viewModel.containers.collectAsStateWithLifecycle()
    val runtimeStatus by viewModel.runtimeStatus.collectAsStateWithLifecycle()
    val downloadState by viewModel.downloadState.collectAsStateWithLifecycle()
    val unpackState by viewModel.unpackState.collectAsStateWithLifecycle()
    val logs by viewModel.logs.collectAsStateWithLifecycle()
    val lastOtaError by viewModel.lastOtaError.collectAsStateWithLifecycle()
    val otaQueryResult by viewModel.otaQueryResult.collectAsStateWithLifecycle()
    val isQueryingOta by viewModel.isQueryingOta.collectAsStateWithLifecycle()
    val lastPatchScan by viewModel.lastPatchScan.collectAsStateWithLifecycle()
    val logFilter by viewModel.logFilter.collectAsStateWithLifecycle()
    val busyMessage by viewModel.busyMessage.collectAsStateWithLifecycle()
    val toastMessage by viewModel.toastMessage.collectAsStateWithLifecycle()

    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(toastMessage) {
        val msg = toastMessage
        if (msg != null) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearToast()
        }
    }

    val otaPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importFirmware(uri)
        }
    }

    val saveLogsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            viewModel.saveLogsToUri(uri)
        }
    }

    fun launchDisplayFor(container: ContainerConfig) {
        viewModel.startContainer(container) { sock, isCpuMode, bootStage, bootLogs ->
            val intent = Intent(context, DisplayActivity::class.java).apply {
                putExtra(DisplayActivity.EXTRA_CONTAINER_NAME, container.name)
                putExtra(DisplayActivity.EXTRA_GPU_SOCKET, sock)
                putExtra(DisplayActivity.EXTRA_GPU_NAME, telemetry.gpuName)
                putExtra(DisplayActivity.EXTRA_IS_CPU_MODE, isCpuMode)
                putExtra(DisplayActivity.EXTRA_BOOT_STAGE, bootStage)
                putStringArrayListExtra(DisplayActivity.EXTRA_BOOT_LOGS, ArrayList(bootLogs))
            }
            context.startActivity(intent)
        }
    }

    val navItems = listOf(
        Triple(ConsoleTab.CONTAINERS, stringResource(R.string.nav_containers), Icons.Filled.Layers to Icons.Outlined.Layers),
        Triple(ConsoleTab.GPU_HOST, stringResource(R.string.nav_gpu), Icons.Filled.Memory to Icons.Outlined.Memory),
        Triple(ConsoleTab.PIPELINE, stringResource(R.string.nav_pipeline), Icons.Filled.DeveloperBoard to Icons.Outlined.DeveloperBoard),
        Triple(ConsoleTab.LOGS, stringResource(R.string.nav_logs), Icons.Filled.Terminal to Icons.Outlined.Terminal)
    )

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 840.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        navItems.forEach { (tab, label, icons) ->
                            val selected = selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("nav_${tab.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        navItems.forEach { (tab, label, icons) ->
                            val selected = selectedTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { viewModel.selectTab(tab) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) icons.first else icons.second,
                                        contentDescription = label
                                    )
                                },
                                label = { Text(label) },
                                modifier = Modifier.testTag("rail_${tab.name.lowercase()}")
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 760.dp)
                    ) {
                        when (selectedTab) {
                            ConsoleTab.CONTAINERS -> ContainersScreen(
                                telemetry = telemetry,
                                gpuMode = gpuMode,
                                containers = containers,
                                runtimeStatus = runtimeStatus,
                                downloadState = downloadState,
                                unpackState = unpackState,
                                lastOtaError = lastOtaError,
                                otaQueryResult = otaQueryResult,
                                isQueryingOta = isQueryingOta,
                                onSelectGpuMode = { viewModel.setGpuMode(it) },
                                onQueryOplus = { model, ver, region, nvCarrier ->
                                    viewModel.queryOplusServer(model, ver, region, nvCarrier)
                                },
                                onDownloadResolvedOta = { pkg, nvCarrier ->
                                    viewModel.downloadResolvedOta(pkg, nvCarrier)
                                },
                                onDownloadDirectUrl = { url, name ->
                                    viewModel.downloadDirectUrl(url, name)
                                },
                                onPauseDownload = { viewModel.pauseDownload() },
                                onResumeDownload = { viewModel.resumeDownload() },
                                onCancelDownload = { viewModel.cancelDownload() },
                                onDismissDownloadCard = { viewModel.dismissCompletedDownload() },
                                onDismissOtaError = { viewModel.clearOtaError() },
                                onImportOta = { otaPicker.launch(arrayOf("*/*")) },
                                onCreateSandbox = { name, profile -> viewModel.createContainer(name, profile) },
                                onUnpackContainer = { viewModel.unpackContainer(it) },
                                onBootContainer = { launchDisplayFor(it) },
                                onStopContainer = { viewModel.stopContainer() },
                                onDeleteContainer = { viewModel.deleteContainer(it) }
                            )
                            ConsoleTab.GPU_HOST -> GpuHostScreen(
                                telemetry = telemetry,
                                gpuMode = gpuMode,
                                runtimeStatus = runtimeStatus,
                                onSelectGpuMode = { viewModel.setGpuMode(it) },
                                onRefresh = { viewModel.refreshAll() },
                                onRunSelfTest = {
                                    val target = containers.firstOrNull()
                                    if (target != null) launchDisplayFor(target)
                                }
                            )
                            ConsoleTab.PIPELINE -> PipelineScreen(
                                telemetry = telemetry,
                                runtimeStatus = runtimeStatus,
                                lastPatchScan = lastPatchScan,
                                onScanBionic = { viewModel.scanBionicLibc() },
                                onRefreshBinder = { viewModel.refreshBinder() }
                            )
                            ConsoleTab.LOGS -> LogsScreen(
                                logs = logs,
                                selectedChannel = logFilter,
                                onSelectChannel = { viewModel.setLogFilter(it) },
                                onCopyLogs = {
                                    val text = viewModel.buildDiagnosticReportText()
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                    cm.setPrimaryClip(ClipData.newPlainText("ColorBox Logs", text))
                                    viewModel.showToast("Copied full diagnostic logs to clipboard")
                                },
                                onShareLogs = {
                                    viewModel.shareLogs { file ->
                                        runCatching {
                                            val uri = FileProvider.getUriForFile(
                                                context,
                                                "${context.packageName}.fileprovider",
                                                file
                                            )
                                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                                type = "text/plain"
                                                putExtra(Intent.EXTRA_STREAM, uri)
                                                putExtra(Intent.EXTRA_SUBJECT, "ColorBox Diagnostic Logs")
                                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                            }
                                            context.startActivity(
                                                Intent.createChooser(shareIntent, "Share ColorBox Logs")
                                            )
                                        }.onFailure { ex ->
                                            viewModel.showToast("Share failed: ${ex.message}")
                                        }
                                    }
                                },
                                onSaveLogs = {
                                    saveLogsLauncher.launch("colorbox_logs_${System.currentTimeMillis()}.txt")
                                },
                                onClear = { viewModel.clearLogs() }
                            )
                        }

                        if (busyMessage != null) {
                            LinearProgressIndicator(
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 0.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
