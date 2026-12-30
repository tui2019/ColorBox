package com.example.core

import android.content.Context
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * Orchestrates ColorOS 17 / Android 17 containers, Path A out-of-process
 * Mali Vulkan GPU host (`libcos_gpuhost.so`), Emulator CPU software boot mode,
 * freestanding ARM64 runtime (`libcos_runtime.so`), OTA firmware downloading,
 * CrAU v2 + EROFS rootfs unpacking, Bionic ELF syscall patching, and shareable
 * diagnostic logs.
 */
class ContainerManager(private val context: Context) {

    private val containersRoot = File(context.filesDir, "containers").apply { mkdirs() }
    private val downloadsRoot = File(context.filesDir, "downloads").apply { mkdirs() }
    private val nativeLibDir = File(context.applicationInfo.nativeLibraryDir ?: context.filesDir.absolutePath)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _containers = MutableStateFlow<List<ContainerConfig>>(emptyList())
    val containers: StateFlow<List<ContainerConfig>> = _containers.asStateFlow()

    private val _status = MutableStateFlow(RuntimeProcessStatus())
    val status: StateFlow<RuntimeProcessStatus> = _status.asStateFlow()

    private fun updateStatus(transform: (RuntimeProcessStatus) -> RuntimeProcessStatus) {
        _status.update { cur ->
            val next = transform(cur)
            _liveStatus.value = next
            next
        }
    }

    private val _unpackState = MutableStateFlow(UnpackState())
    val unpackState: StateFlow<UnpackState> = _unpackState.asStateFlow()

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    val downloader = FirmwareDownloader(downloadsRoot) { msg, err ->
        appendLog(LogChannel.FIRMWARE, msg, isError = err)
    }
    val downloadState: StateFlow<DownloadState> = downloader.state

    private var gpuHostProcess: Process? = null
    private var runtimeDaemonProcess: Process? = null
    private var guestInitProcess: Process? = null
    private var guestLogTailJob: Job? = null

    init {
        loadContainers()
        appendLog(
            LogChannel.RUNTIME,
            "ColorBox initialized — nativeLibDir=${nativeLibDir.absolutePath}, abi=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}"
        )
    }

    private fun runtimeExe(): File = File(nativeLibDir, "libcos_runtime.so")
    private fun gpuHostExe(): File = File(nativeLibDir, "libcos_gpuhost.so")
    private fun venusIcdLib(): File = File(nativeLibDir, "libcos_venus_icd.so")
    private fun grallocLib(): File = File(nativeLibDir, "libcos_gralloc.so")
    private fun hwcLib(): File = File(nativeLibDir, "libcos_hwc.so")

    fun appendLog(channel: LogChannel, message: String, isError: Boolean = false) {
        _logs.update { current ->
            val next = current + LogEntry(System.currentTimeMillis(), channel, message, isError)
            if (next.size > 500) next.takeLast(500) else next
        }
    }

    private fun appendBootLine(line: String) {
        updateStatus { current ->
            val tail = (current.bootLogTail + line).takeLast(14)
            current.copy(bootLogTail = tail)
        }
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    fun loadContainers() {
        val list = containersRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val cfg = readConfig(File(dir, "container.json")) ?: return@mapNotNull null
                val actualReady = isRootfsUnpackComplete(File(cfg.rootDir), cfg.firmwareFilePath)
                if (actualReady != cfg.hasGuestInit) {
                    val updated = cfg.copy(hasGuestInit = actualReady)
                    writeConfig(File(dir, "container.json"), updated)
                    updated
                } else {
                    cfg
                }
            }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()
        _containers.value = list
    }

    /**
     * Reconciles already-downloaded OTA files in `filesDir/downloads/` with staged
     * containers and prunes legacy empty placeholder containers so users upgrading
     * the APK keep their multi-GB downloads without seeing duplicate containers.
     */
    suspend fun reconcileDownloadsAndCleanup(defaultGpuMode: BootGpuMode) = withContext(Dispatchers.IO) {
        loadContainers()

        // 1. Remove legacy empty placeholder containers ("ColorOS 17 (Pixel 9 Path A)" with no firmware)
        val existing = _containers.value
        val downloadedFiles = downloadsRoot.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".part") && it.length() > 1_000_000L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        val placeholders = existing.filter { c ->
            c.firmwareFilePath.isBlank() &&
                !c.hasGuestInit &&
                (c.firmwareSource.startsWith("Staged ColorOS 17") || c.name == "ColorOS 17 (Pixel 9 Path A)")
        }
        if (placeholders.isNotEmpty() && (existing.size > placeholders.size || downloadedFiles.isNotEmpty())) {
            placeholders.forEach { ph ->
                File(containersRoot, ph.id).deleteRecursively()
                appendLog(LogChannel.FIRMWARE, "Removed empty placeholder container '${ph.name}'")
            }
            loadContainers()
        }

        // 2. Ensure containers whose firmwareFilePath matches a downloaded file stay linked,
        //    and if a downloaded OTA exists with no container pointing to it, create one cleanly.
        val current = _containers.value
        for (ota in downloadedFiles) {
            val linked = current.any {
                it.firmwareFilePath == ota.absolutePath || it.firmwareSource == ota.name
            }
            if (!linked) {
                appendLog(
                    LogChannel.FIRMWARE,
                    "Discovered existing downloaded OTA: ${ota.name} (${FirmwareDownloader.formatBytes(ota.length())})"
                )
                val inspected = inspectDownloadedFile(ota)
                createContainer(
                    name = ota.name.substringBeforeLast('.').take(28),
                    profile = "${if (inspected.isColorOsLikely) "ColorOS 17" else inspected.formatLabel} • ${defaultGpuMode.shortLabel}",
                    otaResult = inspected,
                    firmwareFile = ota,
                    gpuMode = defaultGpuMode
                )
            } else {
                // Backfill missing firmwareFilePath if matched only by filename
                current.filter { it.firmwareSource == ota.name && it.firmwareFilePath.isBlank() }
                    .forEach { c ->
                        val dir = File(containersRoot, c.id)
                        writeConfig(File(dir, "container.json"), c.copy(firmwareFilePath = ota.absolutePath))
                    }
            }
        }
        loadContainers()
    }

    suspend fun probeNativeBinaries() = withContext(Dispatchers.IO) {
        val rtInfo = execCapture(listOf(runtimeExe().absolutePath, "--info"))
        val gpuProbe = execCapture(listOf(gpuHostExe().absolutePath, "--probe"))
        updateStatus {
            it.copy(
                runtimeBinaryInfo = rtInfo,
                gpuHostProbeLine = gpuProbe
            )
        }
        appendLog(LogChannel.RUNTIME, "Runtime probe: $rtInfo")
        appendLog(LogChannel.GPU_HOST, "Path A GPU host probe: $gpuProbe")
    }

    suspend fun createContainer(
        name: String,
        profile: String,
        otaResult: OtaInspectionResult? = null,
        firmwareFile: File? = null,
        firmwareUri: Uri? = null,
        gpuMode: BootGpuMode = BootGpuMode.PATH_A_MALI_VULKAN
    ): ContainerConfig = withContext(Dispatchers.IO) {
        val resolvedFirmwarePath = firmwareFile?.absolutePath ?: firmwareUri?.toString().orEmpty()
        // Deduplicate: if a container already exists for this exact firmwareFile/URI/source, update it in place
        if (resolvedFirmwarePath.isNotBlank()) {
            val existing = _containers.value.firstOrNull {
                it.firmwareFilePath == resolvedFirmwarePath ||
                    (firmwareFile != null && it.firmwareSource == firmwareFile.name) ||
                    (otaResult != null && otaResult.fileName.isNotBlank() && it.firmwareSource == otaResult.fileName)
            }
            if (existing != null) {
                val root = File(existing.rootDir)
                injectColorBoxOverlays(root, gpuMode)
                val updated = existing.copy(
                    name = name,
                    profile = profile,
                    firmwareSource = otaResult?.fileName ?: firmwareFile?.name ?: existing.firmwareSource,
                    firmwareFilePath = resolvedFirmwarePath,
                    partitionsDetected = otaResult?.partitions?.ifEmpty { existing.partitionsDetected }
                        ?: existing.partitionsDetected,
                    gpuMode = gpuMode.label,
                    hasGuestInit = isRootfsUnpackComplete(root, resolvedFirmwarePath)
                )
                writeConfig(File(File(containersRoot, existing.id), "container.json"), updated)
                loadContainers()
                return@withContext updated
            }
        }

        // Remove any legacy empty placeholder once a real firmware container is added
        if (firmwareFile != null || otaResult != null) {
            _containers.value.filter {
                it.firmwareFilePath.isBlank() &&
                    !it.hasGuestInit &&
                    (it.firmwareSource.startsWith("Staged ColorOS 17") || it.name == "ColorOS 17 (Pixel 9 Path A)")
            }.forEach { ph ->
                File(containersRoot, ph.id).deleteRecursively()
            }
        }

        val id = UUID.randomUUID().toString().take(8)
        val dir = File(containersRoot, id)
        val root = File(dir, "root")
        val runDir = File(dir, "run")
        val logDir = File(dir, "logs")

        ensureBaseRootfsDirs(root)
        runDir.mkdirs()
        logDir.mkdirs()

        // Extract any top-level staging entries from ZIP (metadata/plain rootfs)
        if (firmwareFile != null && firmwareFile.exists() && firmwareFile.name.endsWith(".zip", ignoreCase = true)) {
            val extractedCount = OtaPayloadInspector.extractStagingEntriesFromZip(firmwareFile, root)
            if (extractedCount > 0) {
                appendLog(LogChannel.FIRMWARE, "Extracted $extractedCount staging files from ${firmwareFile.name}")
            }
        }

        injectColorBoxOverlays(root, gpuMode)

        val patchedSites = patchGuestBionicInRoot(root)
        val hasInit = locateGuestInit(root) != null

        val partitions = otaResult?.partitions?.ifEmpty {
            listOf("system", "system_ext", "product", "vendor", "my_product", "my_stock", "apex")
        } ?: listOf("system", "system_ext", "product", "vendor", "my_product", "my_stock", "apex")

        val config = ContainerConfig(
            id = id,
            name = name,
            profile = profile,
            rootDir = root.absolutePath,
            firmwareSource = otaResult?.fileName ?: firmwareFile?.name ?: "Staged ColorOS 17 Bring-up Rootfs",
            firmwareFilePath = resolvedFirmwarePath,
            partitionsDetected = partitions,
            gpuMode = gpuMode.label,
            patchedSyscallCount = patchedSites,
            hasGuestInit = isRootfsUnpackComplete(root, resolvedFirmwarePath)
        )
        writeConfig(File(dir, "container.json"), config)
        loadContainers()
        appendLog(
            LogChannel.FIRMWARE,
            "Staged container '$name' ($id): overlays injected, guestInit=${if (hasInit) "present" else "ready to unpack"}, patchedSvc=$patchedSites"
        )
        config
    }

    /**
     * Unpacks the container's downloaded ColorOS 17 / Android 17 OTA (`CrAU v2` `payload.bin`
     * + EROFS partitions + `com.android.runtime.apex`), re-applies Path A Mali overlays,
     * and patches guest Bionic ARM64 `svc #0` fast-path sites.
     */
    suspend fun unpackContainerFirmware(
        container: ContainerConfig,
        gpuMode: BootGpuMode
    ): OtaPayloadExtractor.UnpackSummary = withContext(Dispatchers.IO) {
        val isContentUri = container.firmwareFilePath.startsWith("content://")
        val otaFile = if (isContentUri) null else resolveFirmwareFileFor(container)
        val effectiveFirmwarePath = when {
            isContentUri -> container.firmwareFilePath
            otaFile != null && otaFile.exists() -> otaFile.absolutePath
            else -> ""
        }
        if (effectiveFirmwarePath.isBlank()) {
            val msg = "No downloaded or imported OTA archive linked to '${container.name}'. Download or import a ColorOS 17 OTA first."
            _unpackState.value = UnpackState(containerId = container.id, isUnpacking = false, error = msg)
            appendLog(LogChannel.FIRMWARE, msg, isError = true)
            return@withContext OtaPayloadExtractor.UnpackSummary(false, message = msg)
        }

        val root = File(container.rootDir)
        val containerDir = root.parentFile ?: File(containersRoot, container.id)
        val workDir = File(containerDir, "unpack_tmp").apply { mkdirs() }

        _unpackState.value = UnpackState(
            containerId = container.id,
            isUnpacking = true,
            stage = "Inspecting CrAU v2 payload.bin...",
            progress = 0.02f
        )

        val summary = try {
            val res = if (isContentUri) {
                OtaPayloadExtractor.unpackOtaUriToRootfs(
                    context = context,
                    otaUri = Uri.parse(container.firmwareFilePath),
                    displayName = container.firmwareSource,
                    destRoot = root,
                    workDir = workDir,
                    onStatus = { stage, prog ->
                        _unpackState.value = UnpackState(
                            containerId = container.id,
                            isUnpacking = true,
                            stage = stage,
                            progress = prog.coerceIn(0f, 0.96f)
                        )
                    },
                    onLog = { msg, err -> appendLog(LogChannel.FIRMWARE, msg, isError = err) }
                )
            } else {
                OtaPayloadExtractor.unpackOtaToRootfs(
                    otaFile = otaFile!!,
                    destRoot = root,
                    workDir = workDir,
                    onStatus = { stage, prog ->
                        _unpackState.value = UnpackState(
                            containerId = container.id,
                            isUnpacking = true,
                            stage = stage,
                            progress = prog.coerceIn(0f, 0.96f)
                        )
                    },
                    onLog = { msg, err -> appendLog(LogChannel.FIRMWARE, msg, isError = err) }
                )
            }

            // Re-apply ColorBox Path A GPU/HWC/Gralloc overlays over extracted vendor partition
            _unpackState.value = UnpackState(
                containerId = container.id,
                isUnpacking = true,
                stage = "Injecting Path A Mali overlays & patching Bionic svc #0...",
                progress = 0.97f
            )
            ensureBaseRootfsDirs(root)
            injectColorBoxOverlays(root, gpuMode)
            val patched = patchGuestBionicInRoot(root)
            val hasInit = isRootfsUnpackComplete(root, effectiveFirmwarePath)

            val updated = container.copy(
                firmwareFilePath = effectiveFirmwarePath,
                hasGuestInit = hasInit,
                patchedSyscallCount = patched
            )
            writeConfig(File(containerDir, "container.json"), updated)
            loadContainers()

            appendLog(
                LogChannel.FIRMWARE,
                "Container '${container.name}' unpack finished: ${res.message}, patchedSvc=$patched",
                isError = !res.ok
            )
            res.copy(hasGuestInit = hasInit)
        } catch (ex: Exception) {
            val err = "Unpack failed: ${ex.message}"
            appendLog(LogChannel.FIRMWARE, err, isError = true)
            OtaPayloadExtractor.UnpackSummary(false, message = err)
        } finally {
            workDir.deleteRecursively()
        }

        _unpackState.value = UnpackState(
            containerId = container.id,
            isUnpacking = false,
            stage = summary.message,
            progress = if (summary.ok) 1f else 0f,
            error = if (summary.ok) null else summary.message
        )
        summary
    }

    private fun resolveFirmwareFileFor(container: ContainerConfig): File? {
        if (container.firmwareFilePath.isNotBlank()) {
            val f = File(container.firmwareFilePath)
            if (f.exists()) return f
        }
        if (container.firmwareSource.isNotBlank()) {
            val byName = File(downloadsRoot, container.firmwareSource)
            if (byName.exists()) return byName
        }
        return downloadsRoot.listFiles()
            ?.firstOrNull { it.isFile && !it.name.endsWith(".part") && it.length() > 1_000_000L }
    }

    private fun ensureBaseRootfsDirs(root: File) {
        val dirs = listOf(
            "system/bin",
            "system/lib64",
            "system_ext/etc",
            "product/etc",
            "vendor/lib64/hw",
            "vendor/lib64/egl",
            "vendor/etc/init",
            "vendor/etc/vintf",
            "odm/etc",
            "my_product/etc",
            "my_stock/etc",
            "my_region/etc",
            "apex/com.android.runtime/lib64/bionic",
            "apex/com.android.art/lib64",
            "data/local/tmp",
            "dev/binderfs",
            "proc",
            "sys/fs/selinux"
        )
        dirs.forEach { File(root, it).mkdirs() }
    }

    private fun injectColorBoxOverlays(root: File, gpuMode: BootGpuMode) {
        stageOverlayFile(venusIcdLib(), File(root, "vendor/lib64/hw/vulkan.cos.so"))
        stageOverlayFile(grallocLib(), File(root, "vendor/lib64/hw/gralloc.cos.so"))
        stageOverlayFile(hwcLib(), File(root, "vendor/lib64/hw/hwc3.cos.so"))
        writeInitOverlay(root, gpuMode)
        File(root, "vendor/etc/vintf/manifest_colorbox.xml").apply {
            parentFile?.mkdirs()
            writeText(
                """
                <manifest version="1.0" type="device">
                    <hal format="aidl">
                        <name>android.hardware.graphics.allocator</name>
                        <fqname>IAllocator/default</fqname>
                    </hal>
                    <hal format="aidl">
                        <name>android.hardware.graphics.composer3</name>
                        <fqname>IComposer/default</fqname>
                    </hal>
                    <hal format="aidl">
                        <name>android.hardware.security.keymint</name>
                        <fqname>IKeyMintDevice/default</fqname>
                    </hal>
                </manifest>
                """.trimIndent() + "\n"
            )
        }
    }

    private fun writeInitOverlay(root: File, gpuMode: BootGpuMode) {
        val graphicsProps = if (gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK) {
            """
                setprop ro.hardware.egl swiftshader
                setprop persist.graphics.vulkan.disable true
                setprop debug.hwui.renderer skiagl
                setprop debug.renderengine.backend skiagl
                setprop ro.colorbox.gpu_mode cpu_emulator
            """.trimIndent()
        } else {
            """
                setprop ro.hardware.vulkan cos
                setprop ro.hardware.gralloc cos
                setprop ro.hardware.hwcomposer cos
                setprop ro.hardware.egl angle
                setprop persist.graphics.vulkan.disable false
                setprop debug.renderengine.backend skiavkthreaded
                setprop ro.colorbox.gpu_mode path_a_mali
            """.trimIndent()
        }

        File(root, "vendor/etc/init/init.cos.rc").apply {
            parentFile?.mkdirs()
            writeText(
                """
                # ColorBox ColorOS 17 / Android 17 unrooted container overlay
                on early-init
                $graphicsProps
                    setprop ro.surface_flinger.use_color_management true
                    setprop ro.oplus.display.colorbox 1
                    setprop ro.boot.verifiedbootstate green
                    setprop ro.crypto.state unencrypted
                """.trimIndent() + "\n"
            )
        }
    }

    private fun parseRuntimePatchParams(): Pair<Long, Long>? {
        val info = _status.value.runtimeBinaryInfo.ifBlank {
            execCapture(listOf(runtimeExe().absolutePath, "--info"))
        }
        val entryMatch = Regex("""rt_entry=0x([0-9a-fA-F]+)""").find(info) ?: return null
        val pageMatch = Regex("""pagesz=(\d+)""").find(info)
        val entryAddr = entryMatch.groupValues[1].toLongOrNull(16) ?: return null
        val pageSize = pageMatch?.groupValues?.get(1)?.toLongOrNull() ?: 4096L
        return entryAddr to pageSize
    }

    private fun patchGuestBionicInRoot(root: File): Int {
        val patchParams = parseRuntimePatchParams()
        if (patchParams == null) {
            appendLog(
                LogChannel.RUNTIME,
                "Skipping static Bionic svc #0 patching (no arm64 rt_entry from runtime probe; seccomp fallback active)"
            )
            return 0
        }
        val (rtEntryAddr, hostPageSize) = patchParams
        val rootCanon = runCatching { root.canonicalPath + File.separator }.getOrNull() ?: return 0
        // Only patch linker64 binaries whose .stubs page is mapped by runtime/main.cc load_elf64().
        // Shared libraries (libc.so) are loaded by guest linker64 without .stubs and use the
        // seccomp SIGSYS fast-fallback path cleanly. Restore any previously patched libc.so.orig.
        val unpatchTargets = listOf(
            File(root, "apex/com.android.runtime/lib64/bionic/libc.so"),
            File(root, "system/lib64/bootstrap/libc.so")
        )
        for (lib in unpatchTargets) {
            val orig = File(lib.parentFile, "${lib.name}.orig")
            val stubs = File(lib.parentFile, "${lib.name}.stubs")
            if (orig.exists() && orig.isFile) {
                runCatching {
                    orig.copyTo(lib, overwrite = true)
                    stubs.delete()
                }
            }
        }

        val targets = listOf(
            File(root, "apex/com.android.runtime/bin/linker64"),
            File(root, "system/bin/bootstrap/linker64"),
            File(root, "system/bin/linker64")
        )
        var totalPatched = 0
        val seenPaths = mutableSetOf<String>()
        for (elf in targets) {
            if (!elf.exists()) continue
            val canon = runCatching { elf.canonicalPath }.getOrNull() ?: continue
            // Never follow absolute guest symlinks (e.g. /apex/...) out onto the host system
            if (!canon.startsWith(rootCanon)) continue
            if (!seenPaths.add(canon)) continue
            if (elf.isFile && elf.length() > 4096L) {
                // If already patched from a previous APK build, restore .orig before re-patching
                // so rt_entry always matches the currently installed libcos_runtime.so.
                val orig = File(elf.parentFile, "${elf.name}.orig")
                if (orig.exists() && orig.isFile) {
                    orig.copyTo(elf, overwrite = true)
                }
                elf.setWritable(true, true)
                val res = BionicSyscallPatcher.patchBinary(
                    target = elf,
                    rtEntryAddr = rtEntryAddr,
                    pageAlign = hostPageSize
                )
                if (res.patchedApplied > 0) {
                    totalPatched += res.patchedApplied
                    appendLog(
                        LogChannel.RUNTIME,
                        "Patched ${res.patchedApplied}/${res.totalSvcSites} ARM64 svc #0 fast-path sites in guest ${elf.relativeTo(root).path} (rt_entry=0x${rtEntryAddr.toString(16)}, pagesz=$hostPageSize)"
                    )
                }
            }
        }
        return totalPatched
    }

    private fun locateGuestInit(root: File): File? {
        val candidates = listOf(
            File(root, "system/bin/init"),
            File(root, "init")
        )
        return candidates.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
    }

    private fun isRootfsUnpackComplete(root: File, firmwareFilePath: String): Boolean {
        if (locateGuestInit(root) == null) return false
        val containerDir = root.parentFile ?: return true
        // Explicit completion marker written only after all partitions + runtime APEX finish
        if (File(containerDir, ".unpack_complete").exists()) return true
        // If an interrupted unpack left unpack_tmp behind, require resuming unpack
        if (File(containerDir, "unpack_tmp").exists()) return false
        // Plain rootfs ZIP without an A/B OTA file doesn't unpack vendor/APEX
        if (firmwareFilePath.isBlank()) return true
        // Backward-compat check for containers unpacked before .unpack_complete was introduced
        val apexLibc = File(root, "apex/com.android.runtime/lib64/bionic/libc.so")
        val vendorEntries = File(root, "vendor").list()?.size ?: 0
        return apexLibc.exists() && apexLibc.length() > 4096L && vendorEntries >= 4
    }

    suspend fun deleteContainer(id: String) = withContext(Dispatchers.IO) {
        if (_status.value.activeContainerId == id) {
            stopActiveContainer()
        }
        File(containersRoot, id).deleteRecursively()
        loadContainers()
        appendLog(LogChannel.FIRMWARE, "Deleted container $id")
    }

    suspend fun startContainerServices(
        container: ContainerConfig,
        gpuMode: BootGpuMode
    ): Boolean = withContext(Dispatchers.IO) {
        stopActiveContainer()

        val rootDir = File(container.rootDir)
        val containerDir = rootDir.parentFile ?: return@withContext false
        val runDir = File(containerDir, "run").apply { mkdirs() }
        val logDir = File(containerDir, "logs").apply { mkdirs() }
        val gpuSock = File(runDir, "gpu.sock")
        val dispSock = File(runDir, "disp.sock")
        val gpuLog = File(logDir, "gpuhost.log")
        gpuSock.delete()

        writeInitOverlay(rootDir, gpuMode)
        updateStatus {
            it.copy(
                activeContainerId = container.id,
                activeGpuMode = gpuMode,
                bootStage = "STARTING SERVICES",
                bootLogTail = listOf("[boot] Mode: ${gpuMode.shortLabel} • ABI=${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}")
            )
        }

        // 1) Path A Out-of-Process Stock Mali Vulkan GPU Host (or Emulator CPU bypass)
        var gpuStarted = false
        if (gpuMode == BootGpuMode.PATH_A_MALI_VULKAN) {
            runCatching {
                val pb = ProcessBuilder(
                    gpuHostExe().absolutePath,
                    "--socket", gpuSock.absolutePath,
                    "--log", gpuLog.absolutePath
                ).redirectErrorStream(true)
                gpuHostProcess = pb.start()
                for (i in 0 until 25) {
                    if (gpuSock.exists()) {
                        gpuStarted = true
                        break
                    }
                    Thread.sleep(40)
                }
                if (!gpuStarted && gpuHostProcess?.isAlive == true) {
                    gpuStarted = true
                }
            }.onFailure { ex ->
                appendLog(LogChannel.GPU_HOST, "Failed to launch libcos_gpuhost.so: ${ex.message}", isError = true)
                appendBootLine("[gpu-host] launch failed: ${ex.message}")
            }
            val gpuLogTail = if (gpuLog.exists()) gpuLog.readLines().takeLast(3).joinToString(" | ") else ""
            appendLog(
                LogChannel.GPU_HOST,
                "Path A gpu-host ${if (gpuStarted) "RUNNING" else "FAILED"} on ${gpuSock.name}${if (gpuLogTail.isNotBlank()) " — $gpuLogTail" else ""}",
                isError = !gpuStarted
            )
            appendBootLine("[gpu-host] ${if (gpuStarted) "ONLINE (${gpuSock.name})" else "UNAVAILABLE — try Emulator CPU Mode"}")
        } else {
            appendLog(LogChannel.GPU_HOST, "Emulator / CPU Software Mode active — bypassing stock Mali Vulkan gpu-host")
            appendBootLine("[gpu] Emulator CPU Software fallback active (no Vulkan accel required)")
        }

        // 2) Spawn 3-Domain Binder Watchdog Daemon (`libcos_runtime.so -d <root>`)
        var daemonStarted = false
        runCatching {
            val pb = ProcessBuilder(
                runtimeExe().absolutePath,
                "-d", container.rootDir
            ).redirectErrorStream(true)
            runtimeDaemonProcess = pb.start()
            Thread.sleep(100)
            daemonStarted = runtimeDaemonProcess?.isAlive == true
        }.onFailure { ex ->
            appendLog(LogChannel.RUNTIME, "Runtime daemon launch note: ${ex.message}", isError = true)
        }

        val binderDump = execCapture(listOf(runtimeExe().absolutePath, "-b", container.rootDir))
        appendLog(
            LogChannel.BINDER,
            "3-domain Binder watchdog ${if (daemonStarted) "ACTIVE" else "PREFLIGHT/STUB"}: ${binderDump.lines().firstOrNull().orEmpty()}"
        )
        appendBootLine("[binder] ${if (daemonStarted) "3-domain arena active" else binderDump.lines().firstOrNull().orEmpty()}")

        // 3) Launch real guest `/system/bin/init` via `libcos_runtime.so` if extracted on arm64-v8a
        val hostAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val isArm64Host = hostAbi.contains("arm64", ignoreCase = true)
        val guestInit = locateGuestInit(rootDir)
        var guestRunning = false
        val bootStage: String

        if (guestInit != null && isArm64Host) {
            // Ensure guest linker64 .stubs match the currently installed libcos_runtime.so rt_entry
            patchGuestBionicInRoot(rootDir)
            val guestRelative = "/" + guestInit.relativeTo(rootDir).path.replace('\\', '/')
            appendBootLine("[runtime] Launching guest ELF $guestRelative via libcos_runtime.so...")
            runCatching {
                val pb = ProcessBuilder(
                    runtimeExe().absolutePath,
                    container.rootDir,
                    guestRelative,
                    guestRelative
                ).redirectErrorStream(true)
                pb.environment()["COS_GPU_SOCKET"] = if (gpuStarted) gpuSock.absolutePath else ""
                pb.environment()["COS_DISP_SOCKET"] = dispSock.absolutePath
                pb.environment()["COS_CPU_FALLBACK"] = if (gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK) "1" else "0"
                val proc = pb.start()
                guestInitProcess = proc
                Thread.sleep(200)
                guestRunning = proc.isAlive
                guestLogTailJob = ioScope.launch {
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (isActive) {
                            val line = reader.readLine() ?: break
                            appendLog(LogChannel.RUNTIME, "[guest] $line")
                            appendBootLine("[guest] $line")
                        }
                    }
                    val exitCode = runCatching { proc.waitFor() }.getOrDefault(-1)
                    appendLog(LogChannel.RUNTIME, "Guest init exited with code $exitCode", isError = exitCode != 0)
                    appendBootLine("[guest] exited ($exitCode)")
                    updateStatus { it.copy(guestInitRunning = false, bootStage = "GUEST EXITED ($exitCode)") }
                }
            }.onFailure { ex ->
                appendLog(LogChannel.RUNTIME, "Guest init launch error: ${ex.message}", isError = true)
                appendBootLine("[runtime] guest exec error: ${ex.message}")
            }
            bootStage = if (guestRunning) "GUEST INIT RUNNING" else "GUEST INIT EXITED"
        } else if (!isArm64Host) {
            appendBootLine("[abi] Host is $hostAbi (x86_64 emulator): ARM64 guest runtime is in preflight/stub mode")
            appendBootLine("[hint] Use an ARM64 emulator AVD or Pixel 9 Pro to execute ARM64 ColorOS 17 init")
            bootStage = "X86_64 EMULATOR PREFLIGHT"
        } else if (resolveFirmwareFileFor(container) != null) {
            appendBootLine("[rootfs] OTA archive downloaded — tap 'Unpack Firmware' on the container card to extract /system/bin/init")
            bootStage = "AWAITING UNPACK"
        } else {
            appendBootLine("[rootfs] No ColorOS 17 firmware unpacked yet — download or import an OTA first")
            bootStage = if (gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK) "EMULATOR CPU READY" else "PATH A RUNTIME READY"
        }

        updateStatus {
            it.copy(
                activeContainerId = container.id,
                activeGpuMode = gpuMode,
                gpuHostRunning = gpuStarted,
                gpuSocketPath = if (gpuStarted) gpuSock.absolutePath else "",
                runtimeDaemonRunning = daemonStarted,
                guestInitRunning = guestRunning,
                bootStage = bootStage,
                binderDumpOutput = binderDump
            )
        }

        gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK || gpuStarted
    }

    suspend fun stopActiveContainer() = withContext(Dispatchers.IO) {
        guestLogTailJob?.cancel()
        guestLogTailJob = null
        runCatching { guestInitProcess?.destroy() }
        runCatching { gpuHostProcess?.destroy() }
        runCatching { runtimeDaemonProcess?.destroy() }
        guestInitProcess = null
        gpuHostProcess = null
        runtimeDaemonProcess = null
        updateStatus {
            it.copy(
                activeContainerId = null,
                gpuHostRunning = false,
                runtimeDaemonRunning = false,
                guestInitRunning = false,
                bootStage = "IDLE",
                gpuSocketPath = ""
            )
        }
        appendLog(LogChannel.RUNTIME, "Stopped container services (guest init + gpu-host + binder watchdog)")
    }

    suspend fun refreshBinderDump(): String = withContext(Dispatchers.IO) {
        val activeId = _status.value.activeContainerId
        val root = _containers.value.firstOrNull { it.id == activeId }?.rootDir
            ?: _containers.value.firstOrNull()?.rootDir
        val out = if (root != null) {
            execCapture(listOf(runtimeExe().absolutePath, "-b", root))
        } else {
            "No container staged yet. Download or import a ColorOS 17 OTA to inspect its 3-domain Binder arena."
        }
        updateStatus { it.copy(binderDumpOutput = out) }
        appendLog(LogChannel.BINDER, "Refreshed 3-domain Binder state")
        out
    }

    suspend fun inspectImportedFirmware(uri: Uri): OtaInspectionResult = withContext(Dispatchers.IO) {
        appendLog(LogChannel.FIRMWARE, "Inspecting firmware URI via SAF...")
        val res = OtaPayloadInspector.inspectUri(context, uri)
        if (res.error != null) {
            appendLog(LogChannel.FIRMWARE, "Inspection error: ${res.error}", isError = true)
        } else {
            appendLog(
                LogChannel.FIRMWARE,
                "Detected ${res.formatLabel} (${res.partitions.size} partitions: ${res.partitions.take(6).joinToString()})"
            )
        }
        res
    }

    suspend fun inspectDownloadedFile(file: File): OtaInspectionResult = withContext(Dispatchers.IO) {
        appendLog(LogChannel.FIRMWARE, "Inspecting downloaded OTA: ${file.name} (${FirmwareDownloader.formatBytes(file.length())})")
        val res = OtaPayloadInspector.inspectFile(file)
        if (res.error != null) {
            appendLog(LogChannel.FIRMWARE, "Inspection error: ${res.error}", isError = true)
        } else {
            appendLog(
                LogChannel.FIRMWARE,
                "Verified ${res.formatLabel} (${res.partitions.size} partitions: ${res.partitions.take(6).joinToString()})"
            )
        }
        res
    }

    suspend fun scanSystemBionicReadOnly(): PatchScanResult = withContext(Dispatchers.IO) {
        val candidates = listOf(
            File("/apex/com.android.runtime/lib64/bionic/libc.so"),
            File("/system/lib64/libc.so"),
            File("/system/bin/linker64")
        )
        val target = candidates.firstOrNull { it.exists() && it.canRead() }
            ?: File("/system/lib64/libc.so")
        val result = BionicSyscallPatcher.scanElf(target)
        appendLog(
            LogChannel.RUNTIME,
            if (result.validArm64Elf) {
                "Bionic ELF scan (${target.name}): ${result.totalSvcSites} svc #0 sites, ${result.patchableFastPathSites} fast-path patchable, ${result.seccompFallbackSites} seccomp fallback"
            } else {
                "Bionic ELF scan (${target.name}): ${result.error}"
            },
            isError = !result.validArm64Elf
        )
        result
    }

    fun buildDiagnosticReportText(telemetry: HardwareTelemetry): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val st = _status.value
        val sb = StringBuilder()
        sb.appendLine("=== ColorBox Diagnostic Report (${fmt.format(Date())}) ===")
        sb.appendLine("Device: ${telemetry.deviceModel} | ${telemetry.androidVersion} | Kernel: ${telemetry.kernelRelease}")
        sb.appendLine("Arch: ${telemetry.cpuArch} | PageSize: ${telemetry.pageSizeBytes} | RAM: %.1f GB | Free: %.1f GB".format(Locale.US, telemetry.totalRamGb, telemetry.freeStorageGb))
        sb.appendLine("GPU: ${telemetry.gpuName} (${telemetry.gpuDriverName} ${telemetry.gpuDriverInfo}) | Vulkan ${telemetry.vulkanApiVersion} | MaliProp=${telemetry.isProprietaryMali} PanVK=${telemetry.isPanVk}")
        sb.appendLine("BootStage: ${st.bootStage} | Mode: ${st.activeGpuMode.shortLabel} | gpuHost=${st.gpuHostRunning} | daemon=${st.runtimeDaemonRunning} | guestInit=${st.guestInitRunning}")
        sb.appendLine("RuntimeProbe: ${st.runtimeBinaryInfo}")
        sb.appendLine("GpuHostProbe: ${st.gpuHostProbeLine}")
        sb.appendLine()
        sb.appendLine("--- Containers (${_containers.value.size}) ---")
        _containers.value.forEach { c ->
            val hasArchive = c.firmwareFilePath.startsWith("content://") ||
                (c.firmwareFilePath.isNotBlank() && File(c.firmwareFilePath).exists())
            sb.appendLine("• ${c.name} [${c.id}] source=${c.firmwareSource} fileExists=$hasArchive guestInit=${c.hasGuestInit} patchedSvc=${c.patchedSyscallCount}")
        }
        if (st.binderDumpOutput.isNotBlank()) {
            sb.appendLine()
            sb.appendLine("--- 3-Domain Binder Arena ---")
            sb.appendLine(st.binderDumpOutput)
        }
        if (st.bootLogTail.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("--- Boot Tail ---")
            st.bootLogTail.forEach { sb.appendLine(it) }
        }
        sb.appendLine()
        sb.appendLine("--- Console Logs (${_logs.value.size}) ---")
        val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
        _logs.value.forEach { entry ->
            val errTag = if (entry.isError) " ERROR" else ""
            sb.appendLine("${timeFmt.format(Date(entry.timestampMs))} [${entry.channel.tag}$errTag] ${entry.message}")
        }
        return sb.toString()
    }

    suspend fun writeDiagnosticReportFile(telemetry: HardwareTelemetry): File = withContext(Dispatchers.IO) {
        val out = File(context.cacheDir, "colorbox_logs_${System.currentTimeMillis()}.txt")
        out.writeText(buildDiagnosticReportText(telemetry))
        out
    }

    private fun stageOverlayFile(src: File, dst: File) {
        if (src.exists()) {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
        }
    }

    private fun execCapture(cmd: List<String>): String {
        return runCatching {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out.ifBlank { "(exit ${proc.exitValue()})" }
        }.getOrElse { "exec error: ${it.message}" }
    }

    private fun writeConfig(file: File, c: ContainerConfig) {
        val obj = JSONObject().apply {
            put("id", c.id)
            put("name", c.name)
            put("profile", c.profile)
            put("rootDir", c.rootDir)
            put("firmwareSource", c.firmwareSource)
            put("firmwareFilePath", c.firmwareFilePath)
            put("gpuMode", c.gpuMode)
            put("binderDomains", c.binderDomains)
            put("scatterGatherEnabled", c.scatterGatherEnabled)
            put("patchedSyscallCount", c.patchedSyscallCount)
            put("hasGuestInit", c.hasGuestInit)
            put("createdAtMs", c.createdAtMs)
            put("partitions", JSONArray(c.partitionsDetected))
        }
        file.writeText(obj.toString(2))
    }

    private fun readConfig(file: File): ContainerConfig? {
        if (!file.exists()) return null
        return runCatching {
            val o = JSONObject(file.readText())
            val parts = mutableListOf<String>()
            val arr = o.optJSONArray("partitions")
            if (arr != null) {
                for (i in 0 until arr.length()) parts.add(arr.getString(i))
            }
            ContainerConfig(
                id = o.getString("id"),
                name = o.getString("name"),
                profile = o.getString("profile"),
                rootDir = o.getString("rootDir"),
                firmwareSource = o.optString("firmwareSource", ""),
                firmwareFilePath = o.optString("firmwareFilePath", ""),
                partitionsDetected = parts,
                gpuMode = o.optString("gpuMode", BootGpuMode.PATH_A_MALI_VULKAN.label),
                binderDomains = o.optInt("binderDomains", 3),
                scatterGatherEnabled = o.optBoolean("scatterGatherEnabled", true),
                patchedSyscallCount = o.optInt("patchedSyscallCount", 0),
                hasGuestInit = o.optBoolean("hasGuestInit", false),
                createdAtMs = o.optLong("createdAtMs", 0L)
            )
        }.getOrNull()
    }

    companion object {
        private val _liveStatus = MutableStateFlow(RuntimeProcessStatus())
        val liveStatus: StateFlow<RuntimeProcessStatus> = _liveStatus.asStateFlow()
    }
}
