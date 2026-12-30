package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.BootGpuMode
import com.example.core.ContainerConfig
import com.example.core.ContainerManager
import com.example.core.DownloadState
import com.example.core.HardwareTelemetry
import com.example.core.LogChannel
import com.example.core.LogEntry
import com.example.core.NativeBridge
import com.example.core.OplusOtaClient
import com.example.core.OplusRegion
import com.example.core.OtaInspectionResult
import com.example.core.OtaQueryResult
import com.example.core.PatchScanResult
import com.example.core.ResolvedOtaPackage
import com.example.core.RuntimeProcessStatus
import com.example.core.UnpackState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class ConsoleTab {
    CONTAINERS,
    GPU_HOST,
    PIPELINE,
    LOGS
}

class ColorBoxViewModel(application: Application) : AndroidViewModel(application) {

    private val manager = ContainerManager(application.applicationContext)

    val containers: StateFlow<List<ContainerConfig>> = manager.containers
    val runtimeStatus: StateFlow<RuntimeProcessStatus> = manager.status
    val unpackState: StateFlow<UnpackState> = manager.unpackState
    val logs: StateFlow<List<LogEntry>> = manager.logs
    val downloadState: StateFlow<DownloadState> = manager.downloadState

    private val _telemetry = MutableStateFlow(HardwareTelemetry())
    val telemetry: StateFlow<HardwareTelemetry> = _telemetry.asStateFlow()

    private val _gpuMode = MutableStateFlow(BootGpuMode.PATH_A_MALI_VULKAN)
    val gpuMode: StateFlow<BootGpuMode> = _gpuMode.asStateFlow()

    private val _selectedTab = MutableStateFlow(ConsoleTab.CONTAINERS)
    val selectedTab: StateFlow<ConsoleTab> = _selectedTab.asStateFlow()

    private val _lastOtaError = MutableStateFlow<String?>(null)
    val lastOtaError: StateFlow<String?> = _lastOtaError.asStateFlow()

    private val _otaQueryResult = MutableStateFlow<OtaQueryResult?>(null)
    val otaQueryResult: StateFlow<OtaQueryResult?> = _otaQueryResult.asStateFlow()

    private val _isQueryingOta = MutableStateFlow(false)
    val isQueryingOta: StateFlow<Boolean> = _isQueryingOta.asStateFlow()

    private val _lastPatchScan = MutableStateFlow<PatchScanResult?>(null)
    val lastPatchScan: StateFlow<PatchScanResult?> = _lastPatchScan.asStateFlow()

    private val _logFilter = MutableStateFlow<LogChannel?>(null)
    val logFilter: StateFlow<LogChannel?> = _logFilter.asStateFlow()

    private val _busyMessage = MutableStateFlow<String?>(null)
    val busyMessage: StateFlow<String?> = _busyMessage.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private var activeDownloadJob: Job? = null
    private var activeUnpackJob: Job? = null
    private var lastDownloadParams: DownloadRequest? = null

    private data class DownloadRequest(
        val url: String,
        val fileName: String,
        val expectedSize: Long,
        val expectedMd5: String,
        val profileLabel: String,
        val refresh: (suspend () -> String?)? = null
    )

    init {
        refreshAll()
    }

    fun selectTab(tab: ConsoleTab) {
        _selectedTab.value = tab
    }

    fun setGpuMode(mode: BootGpuMode) {
        _gpuMode.value = mode
        manager.appendLog(LogChannel.GPU_HOST, "Switched boot renderer to ${mode.shortLabel}")
    }

    fun setLogFilter(channel: LogChannel?) {
        _logFilter.value = channel
    }

    fun clearToast() {
        _toastMessage.value = null
    }

    fun showToast(message: String) {
        _toastMessage.value = message
    }

    fun clearOtaError() {
        _lastOtaError.value = null
    }

    fun refreshAll() {
        viewModelScope.launch(Dispatchers.IO) {
            val probe = NativeBridge.probeHardware(getApplication())
            _telemetry.value = probe
            if (probe.isLikelyEmulator || !probe.vulkanAvailable) {
                _gpuMode.value = BootGpuMode.EMULATOR_CPU_FALLBACK
            }
            manager.probeNativeBinaries()
            manager.reconcileDownloadsAndCleanup(_gpuMode.value)
        }
    }

    fun createContainer(name: String, profile: String) {
        viewModelScope.launch {
            _busyMessage.value = "Staging ColorOS 17 container..."
            val c = manager.createContainer(
                name = name.ifBlank { "ColorOS 17 Container" },
                profile = profile,
                gpuMode = _gpuMode.value
            )
            _busyMessage.value = null
            _toastMessage.value = "Staged ${c.name}"
        }
    }

    fun unpackContainer(container: ContainerConfig) {
        if (unpackState.value.isUnpacking) {
            _toastMessage.value = "Already unpacking firmware — please wait"
            return
        }
        activeUnpackJob?.cancel()
        activeUnpackJob = viewModelScope.launch {
            val summary = manager.unpackContainerFirmware(container, _gpuMode.value)
            _toastMessage.value = if (summary.ok) {
                if (summary.hasGuestInit) {
                    "Unpacked ${container.name} — ready to boot!"
                } else {
                    summary.message
                }
            } else {
                summary.message
            }
        }
    }

    fun queryOplusServer(
        model: String,
        otaVersion: String,
        region: OplusRegion,
        nvCarrier: String
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            _isQueryingOta.value = true
            _otaQueryResult.value = null
            manager.appendLog(
                LogChannel.FIRMWARE,
                "Querying OPLUS v5 ${region.code} (${region.host}) for $model ($otaVersion)..."
            )
            val result = OplusOtaClient.queryUpdate(
                model = model,
                otaVersion = otaVersion,
                region = region,
                nvCarrier = nvCarrier
            )
            _otaQueryResult.value = result
            _isQueryingOta.value = false
            if (result.pkg != null) {
                manager.appendLog(
                    LogChannel.FIRMWARE,
                    "Resolved OPLUS OTA: ${result.pkg.versionName} (${result.pkg.realAndroidVersion} / ${result.pkg.realOsVersion}, ${result.pkg.fileName})"
                )
            } else {
                manager.appendLog(
                    LogChannel.FIRMWARE,
                    "OPLUS query result: ${result.error ?: "No package returned"}",
                    isError = true
                )
            }
        }
    }

    fun downloadResolvedOta(pkg: ResolvedOtaPackage, nvCarrier: String = pkg.region.nvCarrier) {
        val req = DownloadRequest(
            url = pkg.downloadUrl,
            fileName = pkg.fileName,
            expectedSize = pkg.sizeBytes,
            expectedMd5 = pkg.md5,
            profileLabel = "${pkg.realOsVersion.ifBlank { "ColorOS 17" }} (${pkg.model} ${pkg.region.code})",
            refresh = {
                OplusOtaClient.queryUpdate(
                    model = pkg.model,
                    otaVersion = pkg.realOtaVersion.ifBlank { pkg.versionName },
                    region = pkg.region,
                    nvCarrier = nvCarrier
                ).pkg?.downloadUrl
            }
        )
        launchDownload(req)
    }

    fun downloadDirectUrl(url: String, customFileName: String = "") {
        val req = DownloadRequest(
            url = url.trim(),
            fileName = customFileName.trim(),
            expectedSize = 0L,
            expectedMd5 = "",
            profileLabel = "Downloaded OTA • ${_gpuMode.value.shortLabel}"
        )
        launchDownload(req)
    }

    fun pauseDownload() {
        manager.downloader.pause()
    }

    fun resumeDownload() {
        val req = lastDownloadParams ?: run {
            val cur = downloadState.value
            if (cur.sourceUrl.isBlank()) return
            DownloadRequest(
                url = cur.sourceUrl,
                fileName = cur.fileName,
                expectedSize = cur.totalBytes,
                expectedMd5 = cur.expectedMd5,
                profileLabel = "Downloaded OTA • ${_gpuMode.value.shortLabel}"
            )
        }
        launchDownload(req)
    }

    fun cancelDownload() {
        activeDownloadJob?.cancel()
        manager.downloader.cancelAndCleanup()
        lastDownloadParams = null
        _toastMessage.value = "OTA download cancelled"
    }

    fun dismissCompletedDownload() {
        manager.downloader.resetState()
    }

    private fun launchDownload(req: DownloadRequest) {
        lastDownloadParams = req
        activeDownloadJob?.cancel()
        activeDownloadJob = viewModelScope.launch {
            val downloadedFile = manager.downloader.download(
                sourceUrl = req.url,
                requestedFileName = req.fileName,
                expectedSizeBytes = req.expectedSize,
                expectedMd5 = req.expectedMd5,
                refreshUrl = req.refresh
            )
            if (downloadedFile != null && downloadedFile.exists()) {
                // Clear completed download banner so firmware is shown only once on its container card
                manager.downloader.resetState()
                _busyMessage.value = "Inspecting downloaded OTA..."
                val inspected = manager.inspectDownloadedFile(downloadedFile)
                _lastOtaError.value = inspected.error
                val containerName = downloadedFile.name.substringBeforeLast('.').take(28)
                val container = manager.createContainer(
                    name = containerName,
                    profile = req.profileLabel,
                    otaResult = inspected,
                    firmwareFile = downloadedFile,
                    gpuMode = _gpuMode.value
                )
                _busyMessage.value = null
                // Automatically unpack payload.bin + EROFS into the container rootfs
                if (inspected.error == null && !container.hasGuestInit) {
                    unpackContainer(container)
                }
            }
        }
    }

    fun importFirmware(uri: Uri) {
        viewModelScope.launch {
            runCatching {
                getApplication<Application>().contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            _busyMessage.value = "Inspecting OTA / payload.bin..."
            val res = manager.inspectImportedFirmware(uri)
            _busyMessage.value = null
            if (res.error != null) {
                _lastOtaError.value = res.error
                _toastMessage.value = "Import error: ${res.error}"
            } else {
                _lastOtaError.value = null
                val label = if (res.isColorOsLikely) "ColorOS 17 OTA" else res.formatLabel
                manager.createContainer(
                    name = res.fileName.substringBeforeLast('.').take(28),
                    profile = "$label • ${_gpuMode.value.shortLabel}",
                    otaResult = res,
                    firmwareUri = uri,
                    gpuMode = _gpuMode.value
                )
                _toastMessage.value = "Imported ${res.fileName} (${res.partitions.size} partitions) — tap Unpack Firmware"
            }
        }
    }

    fun deleteContainer(id: String) {
        viewModelScope.launch {
            manager.deleteContainer(id)
            _toastMessage.value = "Container removed"
        }
    }

    fun startContainer(
        container: ContainerConfig,
        onReady: (gpuSock: String, isCpuMode: Boolean, bootStage: String, bootLogs: List<String>) -> Unit = { _, _, _, _ -> }
    ) {
        viewModelScope.launch {
            val mode = _gpuMode.value
            _busyMessage.value = if (mode == BootGpuMode.EMULATOR_CPU_FALLBACK) {
                "Starting Emulator CPU boot runtime & 3-domain Binder..."
            } else {
                "Launching Path A Mali gpu-host & 3-domain Binder..."
            }
            val ok = manager.startContainerServices(container, mode)
            _busyMessage.value = null
            val st = manager.status.value
            if (ok) {
                _toastMessage.value = "${mode.shortLabel} active (${st.bootStage})"
            } else {
                _toastMessage.value = "Started with warnings (${st.bootStage}) — check Logs tab"
            }
            onReady(
                st.gpuSocketPath,
                mode == BootGpuMode.EMULATOR_CPU_FALLBACK,
                st.bootStage,
                st.bootLogTail
            )
        }
    }

    fun stopContainer() {
        viewModelScope.launch {
            manager.stopActiveContainer()
            _toastMessage.value = "Runtime & gpu-host stopped"
        }
    }

    fun scanBionicLibc() {
        viewModelScope.launch {
            _busyMessage.value = "Scanning ARM64 Bionic ELF for svc #0 sites..."
            _lastPatchScan.value = manager.scanSystemBionicReadOnly()
            _busyMessage.value = null
        }
    }

    fun refreshBinder() {
        viewModelScope.launch {
            manager.refreshBinderDump()
        }
    }

    fun clearLogs() {
        manager.clearLogs()
    }

    fun buildDiagnosticReportText(): String = manager.buildDiagnosticReportText(_telemetry.value)

    fun shareLogs(onFileReady: (File) -> Unit) {
        viewModelScope.launch {
            val file = manager.writeDiagnosticReportFile(_telemetry.value)
            onFileReady(file)
        }
    }

    fun saveLogsToUri(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val text = manager.buildDiagnosticReportText(_telemetry.value)
            val ok = runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(text.toByteArray(Charsets.UTF_8))
                }
                true
            }.getOrDefault(false)
            withContext(Dispatchers.Main) {
                _toastMessage.value = if (ok) "Saved diagnostic logs" else "Failed to save logs"
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        activeDownloadJob?.cancel()
        activeUnpackJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            manager.stopActiveContainer()
        }
    }
}
