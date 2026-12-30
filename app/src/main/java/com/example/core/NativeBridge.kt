package com.example.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.StatFs
import android.view.Surface
import org.json.JSONObject

object NativeBridge {
    private var loaded = false
    private var loadError: String? = null

    init {
        try {
            System.loadLibrary("cos_bridge")
            loaded = true
        } catch (t: Throwable) {
            loadError = t.message
        }
    }

    val isLoaded: Boolean get() = loaded
    val nativeLoadError: String? get() = loadError

    @JvmStatic
    private external fun nativeProbeHardwareJson(): String

    @JvmStatic
    private external fun nativeRenderPathAFrame(
        surface: Surface?,
        width: Int,
        height: Int,
        frameIndex: Int,
        gpuSockPath: String?,
        outAck: BooleanArray
    ): Long

    @JvmStatic
    private external fun nativeUnpackErofsImage(imgPath: String, destDir: String): String

    data class ErofsUnpackResult(
        val ok: Boolean,
        val files: Int = 0,
        val dirs: Int = 0,
        val symlinks: Int = 0,
        val errors: Int = 0,
        val message: String = ""
    )

    fun unpackErofsImage(imgPath: String, destDir: String): ErofsUnpackResult {
        if (!loaded) {
            return ErofsUnpackResult(false, message = "Native bridge not loaded (${loadError ?: "unknown"})")
        }
        return runCatching {
            val j = JSONObject(nativeUnpackErofsImage(imgPath, destDir))
            ErofsUnpackResult(
                ok = j.optBoolean("ok", false),
                files = j.optInt("files", 0),
                dirs = j.optInt("dirs", 0),
                symlinks = j.optInt("symlinks", 0),
                errors = j.optInt("errors", 0),
                message = j.optString("message", "")
            )
        }.getOrElse { ex ->
            ErofsUnpackResult(false, message = "JNI unpack error: ${ex.message}")
        }
    }

    fun renderPathAFrame(
        surface: Surface?,
        width: Int,
        height: Int,
        frameIndex: Int,
        gpuSockPath: String?
    ): Pair<Long, Boolean> {
        if (!loaded) return 0L to false
        val ack = BooleanArray(1)
        val ns = nativeRenderPathAFrame(surface, width, height, frameIndex, gpuSockPath, ack)
        return ns to ack[0]
    }

    fun probeHardware(context: Context): HardwareTelemetry {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memInfo)
        val totalRamGb = memInfo.totalMem / (1024.0 * 1024.0 * 1024.0)

        val stat = StatFs(context.filesDir.absolutePath)
        val freeStorageGb = (stat.availableBlocksLong * stat.blockSizeLong) / (1024.0 * 1024.0 * 1024.0)

        val nativeJson = if (loaded) {
            runCatching { JSONObject(nativeProbeHardwareJson()) }.getOrNull()
        } else null

        val deviceName = nativeJson?.optString("deviceName", "")?.ifBlank { "Unavailable" } ?: "Native bridge offline"
        val driverName = nativeJson?.optString("driverName", "") ?: ""
        val driverInfo = nativeJson?.optString("driverInfo", "") ?: ""
        val apiVersion = nativeJson?.optString("apiVersion", "0.0.0") ?: "0.0.0"
        val driverId = nativeJson?.optInt("driverId", 0) ?: 0
        val isPropMali = nativeJson?.optBoolean("isProprietaryMali", false) ?: false
        val hasAhb = nativeJson?.optBoolean("hasAhbExt", false) ?: false
        val hasSyncFd = nativeJson?.optBoolean("hasSyncFdExt", false) ?: false
        val hasTimeline = nativeJson?.optBoolean("hasTimelineSem", false) ?: false
        val hasDynRender = nativeJson?.optBoolean("hasDynamicRendering", false) ?: false
        val maxImg = nativeJson?.optInt("maxImageDim2D", 0) ?: 0
        val maxCompute = nativeJson?.optInt("maxComputeInvocations", 0) ?: 0
        val pageSize = nativeJson?.optLong("pageSize", 4096L) ?: 4096L
        val isArm64 = nativeJson?.optBoolean("isArm64", Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }) ?: false
        val hasLse = nativeJson?.optBoolean("hasLseAtomics", false) ?: false
        val hasMaliKbase = nativeJson?.optBoolean("hasMaliKbaseDev", false) ?: false
        val hasSurfaceCtrl = nativeJson?.optBoolean("hasZeroCopySurfaceControl", false) ?: false
        val kernelRelease = nativeJson?.optString("kernelRelease", System.getProperty("os.version") ?: "unknown") ?: "unknown"
        val cpuArch = nativeJson?.optString("cpuArch", Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown") ?: "unknown"
        val vkAvail = nativeJson?.optBoolean("vulkanAvailable", false) ?: false

        return HardwareTelemetry(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            kernelRelease = kernelRelease,
            cpuArch = cpuArch,
            isArm64 = isArm64,
            hasLseAtomics = hasLse,
            pageSizeBytes = pageSize,
            totalRamGb = totalRamGb,
            freeStorageGb = freeStorageGb,
            vulkanAvailable = vkAvail,
            gpuName = deviceName,
            gpuDriverName = driverName.ifBlank { if (isPropMali) "ARM Proprietary Mali DDK" else "System Vulkan ICD" },
            gpuDriverInfo = driverInfo,
            vulkanApiVersion = apiVersion,
            vulkanDriverId = driverId,
            isProprietaryMali = isPropMali,
            isPanVk = (driverId == 28),
            hasMaliKbaseNode = hasMaliKbase,
            hasAhbExt = hasAhb,
            hasSyncFdExt = hasSyncFd,
            hasTimelineSemaphore = hasTimeline,
            hasDynamicRendering = hasDynRender,
            hasZeroCopySurfaceControl = hasSurfaceCtrl,
            maxImageDim2D = maxImg,
            maxComputeInvocations = maxCompute,
            nativeBridgeLoaded = loaded
        )
    }
}
