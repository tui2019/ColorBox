package com.example.core

enum class BootGpuMode(val label: String, val shortLabel: String) {
    PATH_A_MALI_VULKAN(
        label = "Path A: Out-of-Process Stock Mali Vulkan + Venus/ANGLE",
        shortLabel = "Path A Mali Vulkan"
    ),
    EMULATOR_CPU_FALLBACK(
        label = "Emulator / CPU Software Mode (No GPU Accel Required)",
        shortLabel = "Emulator CPU Mode"
    )
}

data class HardwareTelemetry(
    val deviceModel: String = "Probing...",
    val androidVersion: String = "",
    val kernelRelease: String = "",
    val cpuArch: String = "",
    val isArm64: Boolean = false,
    val hasLseAtomics: Boolean = false,
    val pageSizeBytes: Long = 4096L,
    val totalRamGb: Double = 0.0,
    val freeStorageGb: Double = 0.0,
    val vulkanAvailable: Boolean = false,
    val gpuName: String = "Unknown GPU",
    val gpuDriverName: String = "",
    val gpuDriverInfo: String = "",
    val vulkanApiVersion: String = "0.0.0",
    val vulkanDriverId: Int = 0,
    val isProprietaryMali: Boolean = false,
    val isPanVk: Boolean = false,
    val hasMaliKbaseNode: Boolean = false,
    val hasAhbExt: Boolean = false,
    val hasSyncFdExt: Boolean = false,
    val hasTimelineSemaphore: Boolean = false,
    val hasDynamicRendering: Boolean = false,
    val hasZeroCopySurfaceControl: Boolean = false,
    val maxImageDim2D: Int = 0,
    val maxComputeInvocations: Int = 0,
    val nativeBridgeLoaded: Boolean = false
) {
    val pathAReady: Boolean
        get() = vulkanAvailable && !isPanVk && hasZeroCopySurfaceControl

    val isLikelyEmulator: Boolean
        get() = !isArm64 ||
            gpuName.contains("SwiftShader", ignoreCase = true) ||
            gpuName.contains("Android Emulator", ignoreCase = true) ||
            gpuName.contains("llvmpipe", ignoreCase = true) ||
            deviceModel.contains("sdk_gphone", ignoreCase = true) ||
            deviceModel.contains("Emulator", ignoreCase = true)
}

data class ContainerConfig(
    val id: String,
    val name: String,
    val profile: String,            // "ColorOS 17 (Find X8/X9 Mali)" or "AOSP 17 Bring-up"
    val rootDir: String,
    val firmwareSource: String,
    val firmwareFilePath: String = "",
    val partitionsDetected: List<String>,
    val gpuMode: String = BootGpuMode.PATH_A_MALI_VULKAN.label,
    val binderDomains: Int = 3,
    val scatterGatherEnabled: Boolean = true,
    val patchedSyscallCount: Int = 0,
    val hasGuestInit: Boolean = false,
    val createdAtMs: Long = System.currentTimeMillis()
)

data class RuntimeProcessStatus(
    val activeContainerId: String? = null,
    val activeGpuMode: BootGpuMode = BootGpuMode.PATH_A_MALI_VULKAN,
    val gpuHostRunning: Boolean = false,
    val gpuHostPid: String = "",
    val gpuSocketPath: String = "",
    val runtimeDaemonRunning: Boolean = false,
    val guestInitRunning: Boolean = false,
    val bootStage: String = "IDLE",
    val bootLogTail: List<String> = emptyList(),
    val runtimeBinaryInfo: String = "",
    val gpuHostProbeLine: String = "",
    val binderDumpOutput: String = "",
    val lastFrameTimeUs: Long = 0L,
    val gpuHostAckedLastFrame: Boolean = false
)

data class PatchScanResult(
    val path: String,
    val validArm64Elf: Boolean,
    val execSegmentBytes: Long = 0L,
    val totalSvcSites: Int = 0,
    val patchableFastPathSites: Int = 0,
    val seccompFallbackSites: Int = 0,
    val matchedSyscallNumbers: List<Int> = emptyList(),
    val patchedApplied: Int = 0,
    val error: String? = null
)

data class OtaInspectionResult(
    val fileName: String,
    val fileSizeBytes: Long,
    val formatLabel: String,
    val payloadFormatVersion: Long = 0L,
    val partitions: List<String> = emptyList(),
    val buildFingerprint: String = "",
    val targetDevice: String = "",
    val isColorOsLikely: Boolean = false,
    val error: String? = null
)

enum class OplusRegion(
    val code: String,
    val label: String,
    val host: String,
    val nvCarrier: String,
    val language: String,
    val negotiationVersion: String,
    val pubKeyB64: String
) {
    CN(
        code = "CN",
        label = "China (CN)",
        host = "component-ota-cn.allawntech.com",
        nvCarrier = "10010111",
        language = "zh-CN",
        negotiationVersion = "1615879139745",
        pubKeyB64 = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEApXYGXQpNL7gmMzzvajHaoZIHQQvBc2cOEhJc7/tsaO4sT0unoQnwQKfNQCuv7qC1Nu32eCLuewe9LSYhDXr9KSBWjOcCFXVXteLO9WCaAh5hwnUoP/5/Wz0jJwBA+yqs3AaGLA9wJ0+B2lB1vLE4FZNE7exUfwUc03fJxHG9nCLKjIZlrnAAHjRCd8mpnADwfkCEIPIGhnwq7pdkbamZcoZfZud1+fPsELviB9u447C6bKnTU4AaMcR9Y2/uI6TJUTcgyCp+ilgU0JxemrSIPFk3jbCbzamQ6Shkw/jDRzYoXpBRg/2QDkbq+j3ljInu0RHDfOeXf3VBfHSnQ66HCwIDAQAB"
    ),
    EU(
        code = "EU",
        label = "Europe (EU)",
        host = "component-ota-eu.allawnos.com",
        nvCarrier = "01000100",
        language = "en-GB",
        negotiationVersion = "1615897067573",
        pubKeyB64 = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAh8/EThsK3f0WyyPgrtXb/D0Xni6UZNppaQHUqHWo976cybl92VxmehE0ISObnxERaOtrlYmTPIxkVC9MMueDvTwZ1l0KxevZVKU0sJRxNR9AFcw6D7k9fPzzpNJmhSlhpNbt3BEepdgibdRZbacF3NWy3ejOYWHgxC+I/Vj1v7QU5gD+1OhgWeRDcwuV4nGY1ln2lvkRj8EiJYXfkSq/wUI5AvPdNXdEqwou4FBcf6mD84G8pKDyNTQwwuk9lvFlcq4mRqgYaFg9DAgpDgqVK4NTJWM7tQS1GZuRA6PhupfDqnQExyBFhzCefHkEhcFywNyxlPe953NWLFWwbGvFKwIDAQAB"
    ),
    IN(
        code = "IN",
        label = "India (IN)",
        host = "component-ota-in.allawnos.com",
        nvCarrier = "00011011",
        language = "en-IN",
        negotiationVersion = "1615896309308",
        pubKeyB64 = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwYtghkzeStC9YvAwOQmWylbp74Tj8hhi3f9IlK7A/CWrGbLgzz/BeKxNb45zBN8pgaaEOwAJ1qZQV5G4nProWCPOP1ro1PkemFJvw/vzOOT5uN0ADnHDzZkZXCU/knxqUSfLcwQlHXsYhNsAm7uOKjY9YXF4zWzYN0eFPkML3Pj/zg7hl/ov9clB2VeyI1/blMHFfcNA/fvqDTENXcNBIhgJvXiCpLcZqp+aLZPC5AwY/sCb3j5jTWer0Rk0ZjQBZE1AncwYvUx4mA65U59cWpTyl4c47J29MsQ66hqWv6eBHlDNZSEsQpHePUqgsf7lmO5Wd7teB8ugQki2oz1Y5QIDAQAB"
    ),
    SG(
        code = "SG",
        label = "Global (SG)",
        host = "component-ota-sg.allawnos.com",
        nvCarrier = "00110011",
        language = "en-US",
        negotiationVersion = "1615895993238",
        pubKeyB64 = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAkA980wxi+eTGcFDiw2I6RrUeO4jL/Aj3Yw4dNuW7tYt+O1sRTHgrzxPD9SrOqzz7G0KgoSfdFHe3JVLPN+U1waK+T0HfLusVJshDaMrMiQFDUiKajb+QKr+bXQhVofH74fjat+oRJ8vjXARSpFk4/41x5j1Bt/2bHoqtdGPcUizZ4whMwzap+hzVlZgs7BNfepo24PWPRujsN3uopl+8u4HFpQDlQl7GdqDYDj2zNOHdFQI2UpSf0aIeKCKOpSKF72KDEESpJVQsqO4nxMwEi2jMujQeCHyTCjBZ+W35RzwT9+0pyZv8FB3c7FYY9FdF/+lvfax5mvFEBd9jO+dpMQIDAQAB"
    )
}

data class OplusDevicePreset(
    val id: String,
    val displayName: String,
    val socNote: String,
    val model: String,
    val otaVersion: String,
    val region: OplusRegion,
    val nvCarrier: String = region.nvCarrier,
    val androidVersion: String = "Android 17",
    val colorOsVersion: String = "ColorOS 17.0"
)

data class ResolvedOtaPackage(
    val versionName: String,
    val realOtaVersion: String,
    val realAndroidVersion: String,
    val realOsVersion: String,
    val securityPatch: String,
    val downloadUrl: String,
    val fileName: String,
    val sizeBytes: Long,
    val md5: String,
    val componentName: String,
    val region: OplusRegion,
    val model: String,
    val changelogUrl: String = ""
)

data class OtaQueryResult(
    val pkg: ResolvedOtaPackage? = null,
    val serverCode: Int = 0,
    val serverMessage: String = "",
    val endpointUsed: String = "",
    val error: String? = null
)

enum class DownloadPhase {
    IDLE,
    RESOLVING,
    DOWNLOADING,
    VERIFYING,
    STAGING,
    PAUSED,
    COMPLETED,
    FAILED
}

data class DownloadState(
    val phase: DownloadPhase = DownloadPhase.IDLE,
    val fileName: String = "",
    val sourceUrl: String = "",
    val localPath: String = "",
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Double = 0.0,
    val etaSeconds: Long = -1L,
    val expectedMd5: String = "",
    val statusDetail: String = "",
    val error: String? = null
) {
    val progressFraction: Float
        get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f

    val isActive: Boolean
        get() = phase == DownloadPhase.RESOLVING ||
            phase == DownloadPhase.DOWNLOADING ||
            phase == DownloadPhase.VERIFYING ||
            phase == DownloadPhase.STAGING
}

data class UnpackState(
    val containerId: String? = null,
    val isUnpacking: Boolean = false,
    val stage: String = "",
    val progress: Float = 0f,
    val error: String? = null
)

enum class LogChannel(val tag: String) {
    RUNTIME("runtime"),
    GPU_HOST("gpu-host"),
    BINDER("binder"),
    FIRMWARE("firmware")
}

data class LogEntry(
    val timestampMs: Long,
    val channel: LogChannel,
    val message: String,
    val isError: Boolean = false
)
