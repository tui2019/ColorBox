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
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Orchestrates ColorOS 17 / Android 17 containers, Path A out-of-process
 * Mali Vulkan GPU host (`libcos_gpuhost.so`), Emulator CPU software boot mode,
 * freestanding ARM64 runtime (`libcos_runtime.so`), OTA firmware downloading,
 * Bionic ELF syscall patching, and live boot telemetry logs.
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
        _status.update { current ->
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
            ?.mapNotNull { dir -> readConfig(File(dir, "container.json")) }
            ?.sortedByDescending { it.createdAtMs }
            ?: emptyList()
        _containers.value = list
    }

    suspend fun probeNativeBinaries() = withContext(Dispatchers.IO) {
        val rtInfo = execCapture(listOf(runtimeExe().absolutePath, "--info"))
        val gpuProbe = execCapture(listOf(gpuHostExe().absolutePath, "--probe"))
        _status.update {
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
        gpuMode: BootGpuMode = BootGpuMode.PATH_A_MALI_VULKAN
    ): ContainerConfig = withContext(Dispatchers.IO) {
        val id = UUID.randomUUID().toString().take(8)
        val dir = File(containersRoot, id)
        val root = File(dir, "root")
        val runDir = File(dir, "run")
        val logDir = File(dir, "logs")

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
        runDir.mkdirs()
        logDir.mkdirs()

        // Extract any unpacked rootfs/metadata entries if a downloaded ZIP was supplied
        var extractedCount = 0
        if (firmwareFile != null && firmwareFile.exists() && firmwareFile.name.endsWith(".zip", ignoreCase = true)) {
            extractedCount = OtaPayloadInspector.extractStagingEntriesFromZip(firmwareFile, root)
            if (extractedCount > 0) {
                appendLog(LogChannel.FIRMWARE, "Extracted $extractedCount staging/rootfs files from ${firmwareFile.name}")
            }
        }

        // Inject ColorBox Path A GPU & Zero-Copy Display HAL overlays
        stageOverlayFile(venusIcdLib(), File(root, "vendor/lib64/hw/vulkan.cos.so"))
        stageOverlayFile(grallocLib(), File(root, "vendor/lib64/hw/gralloc.cos.so"))
        stageOverlayFile(hwcLib(), File(root, "vendor/lib64/hw/hwc3.cos.so"))

        writeInitOverlay(root, gpuMode)

        File(root, "vendor/etc/vintf/manifest_colorbox.xml").writeText(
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

        // Automatically patch guest Bionic linker64 / libc.so svc #0 fast-path sites if extracted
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
            firmwareFilePath = firmwareFile?.absolutePath ?: "",
            partitionsDetected = partitions,
            gpuMode = gpuMode.label,
            patchedSyscallCount = patchedSites,
            hasGuestInit = hasInit
        )
        writeConfig(File(dir, "container.json"), config)
        loadContainers()
        appendLog(
            LogChannel.FIRMWARE,
            "Staged container '$name' ($id): overlays injected, guestInit=${if (hasInit) "present" else "pending payload unpack"}, patchedSvc=$patchedSites"
        )
        config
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

        File(root, "vendor/etc/init/init.cos.rc").writeText(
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

    private fun patchGuestBionicInRoot(root: File): Int {
        val targets = listOf(
            File(root, "apex/com.android.runtime/lib64/bionic/libc.so"),
            File(root, "system/lib64/libc.so"),
            File(root, "system/bin/linker64")
        )
        var totalPatched = 0
        for (elf in targets) {
            if (elf.exists() && elf.canWrite()) {
                val res = BionicSyscallPatcher.patchBinary(elf)
                if (res.patchedApplied > 0) {
                    totalPatched += res.patchedApplied
                    appendLog(
                        LogChannel.RUNTIME,
                        "Patched ${res.patchedApplied} ARM64 svc #0 fast-path sites in guest ${elf.name}"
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

    suspend fun deleteContainer(id: String) = withContext(Dispatchers.IO) {
        if (_status.value.activeContainerId == id) {
            stopActiveContainer()
        }
        File(containersRoot, id).deleteRecursively()
        loadContainers()
        appendLog(LogChannel.FIRMWARE, "Deleted container $id")
    }

    /**
     * Starts container services for either:
     *  - [BootGpuMode.PATH_A_MALI_VULKAN]: launches out-of-process `libcos_gpuhost.so` on stock Vulkan
     *  - [BootGpuMode.EMULATOR_CPU_FALLBACK]: skips hardware Vulkan requirement so Android Emulators
     *    without GPU acceleration can test the runtime daemon, Binder arena, and guest boot path.
     */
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
        _status.update {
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
                Thread.sleep(150)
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
                    _status.update { it.copy(guestInitRunning = false, bootStage = "GUEST EXITED ($exitCode)") }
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
        } else {
            appendBootLine("[rootfs] Ready: overlays staged; download/unpack ColorOS 17 system/bin/init to boot full init")
            bootStage = if (gpuMode == BootGpuMode.EMULATOR_CPU_FALLBACK) "EMULATOR CPU READY" else "PATH A RUNTIME READY"
        }

        _status.update {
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
        _status.update {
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
            "No container staged yet. Create a container to inspect its 3-domain Binder arena."
        }
        _status.update { it.copy(binderDumpOutput = out) }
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

    suspend fun exportLogsZip(): File = withContext(Dispatchers.IO) {
        val out = File(context.cacheDir, "colorbox_diagnostics_${System.currentTimeMillis()}.zip")
        ZipOutputStream(FileOutputStream(out)).use { zos ->
            zos.putNextEntry(ZipEntry("console.log"))
            val text = _logs.value.joinToString("\n") { "[${it.channel.tag}] ${it.message}" }
            zos.write(text.toByteArray())
            zos.closeEntry()

            val dump = _status.value.binderDumpOutput
            if (dump.isNotBlank()) {
                zos.putNextEntry(ZipEntry("binder_3domain.txt"))
                zos.write(dump.toByteArray())
                zos.closeEntry()
            }
        }
        appendLog(LogChannel.RUNTIME, "Exported diagnostic bundle: ${out.name}")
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
}
