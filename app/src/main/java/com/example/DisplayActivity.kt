package com.example

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.core.ContainerManager
import com.example.core.NativeBridge
import com.example.ui.theme.ColorBoxTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Fullscreen guest display window supporting both:
 *  - Path A out-of-process stock Mali Vulkan GPU host (`libcos_gpuhost.so`) over `gpu.sock`
 *  - Emulator / CPU Software Boot Mode (no Vulkan acceleration required)
 */
class DisplayActivity : ComponentActivity() {

    companion object {
        const val EXTRA_CONTAINER_NAME = "container_name"
        const val EXTRA_GPU_SOCKET = "gpu_socket"
        const val EXTRA_GPU_NAME = "gpu_name"
        const val EXTRA_IS_CPU_MODE = "is_cpu_mode"
        const val EXTRA_BOOT_STAGE = "boot_stage"
        const val EXTRA_BOOT_LOGS = "boot_logs"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val containerName = intent.getStringExtra(EXTRA_CONTAINER_NAME) ?: "ColorOS 17"
        val gpuSocket = intent.getStringExtra(EXTRA_GPU_SOCKET) ?: ""
        val gpuName = intent.getStringExtra(EXTRA_GPU_NAME) ?: "Stock Vulkan GPU"
        val isCpuMode = intent.getBooleanExtra(EXTRA_IS_CPU_MODE, false)
        val bootStage = intent.getStringExtra(EXTRA_BOOT_STAGE) ?: "READY"
        val bootLogs = intent.getStringArrayListExtra(EXTRA_BOOT_LOGS) ?: arrayListOf()

        setContent {
            ColorBoxTheme {
                DisplayViewport(
                    containerName = containerName,
                    gpuSocket = gpuSocket,
                    gpuName = gpuName,
                    isCpuMode = isCpuMode,
                    bootStage = bootStage,
                    bootLogs = bootLogs,
                    onExit = { finish() }
                )
            }
        }
    }
}

@Composable
private fun DisplayViewport(
    containerName: String,
    gpuSocket: String,
    gpuName: String,
    isCpuMode: Boolean,
    bootStage: String,
    bootLogs: List<String>,
    onExit: () -> Unit
) {
    val liveStatus by ContainerManager.liveStatus.collectAsStateWithLifecycle()
    val effectiveBootStage = if (liveStatus.activeContainerId != null && liveStatus.bootStage.isNotBlank()) {
        liveStatus.bootStage
    } else {
        bootStage
    }
    val effectiveBootLogs = if (liveStatus.bootLogTail.isNotEmpty()) {
        liveStatus.bootLogTail
    } else {
        bootLogs
    }
    val guestExitedWithError = effectiveBootStage.startsWith("GUEST EXITED (") && !effectiveBootStage.endsWith("(0)")

    var showHud by remember { mutableStateOf(true) }
    var fps by remember { mutableIntStateOf(0) }
    var gpuSubmitUs by remember { mutableLongStateOf(0L) }
    var gpuHostAck by remember { mutableStateOf(false) }
    var frameCounter by remember { mutableIntStateOf(0) }

    val renderScope = remember { CoroutineScope(Dispatchers.Default) }
    var renderJob by remember { mutableStateOf<Job?>(null) }

    BackHandler { onExit() }

    DisposableEffect(Unit) {
        onDispose {
            renderJob?.cancel()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("display_surface_view"),
            factory = { ctx ->
                SurfaceView(ctx).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            renderJob?.cancel()
                            renderJob = renderScope.launch {
                                var idx = 0
                                var framesInWindow = 0
                                var windowStart = System.nanoTime()
                                while (isActive) {
                                    val surface = holder.surface
                                    if (surface != null && surface.isValid) {
                                        val (renderNs, ack) = NativeBridge.renderPathAFrame(
                                            surface = surface,
                                            width = width,
                                            height = height,
                                            frameIndex = idx++,
                                            gpuSockPath = if (isCpuMode) "" else gpuSocket
                                        )
                                        framesInWindow++
                                        val now = System.nanoTime()
                                        if (now - windowStart >= 500_000_000L) {
                                            val calcFps = ((framesInWindow * 1_000_000_000L) / (now - windowStart)).toInt()
                                            fps = calcFps
                                            gpuSubmitUs = renderNs / 1000L
                                            gpuHostAck = ack
                                            frameCounter = idx
                                            framesInWindow = 0
                                            windowStart = now
                                        }
                                    }
                                    delay(16L)
                                }
                            }
                        }

                        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            renderJob?.cancel()
                            renderJob = null
                        }
                    })
                }
            }
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    modifier = Modifier.border(
                        1.dp,
                        MaterialTheme.colorScheme.outline,
                        RoundedCornerShape(14.dp)
                    )
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        IconButton(
                            onClick = onExit,
                            modifier = Modifier.testTag("display_back_button")
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Column(modifier = Modifier.padding(end = 12.dp)) {
                            Text(
                                text = containerName,
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = when {
                                    isCpuMode -> "EMULATOR CPU MODE • $fps FPS"
                                    gpuHostAck -> "PATH A MALI ACK • $fps FPS"
                                    else -> "LOCAL SURFACE • $fps FPS"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = if (gpuHostAck || isCpuMode) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    modifier = Modifier.border(
                        1.dp,
                        MaterialTheme.colorScheme.outline,
                        RoundedCornerShape(14.dp)
                    )
                ) {
                    IconButton(
                        onClick = { showHud = !showHud },
                        modifier = Modifier.testTag("display_hud_toggle")
                    ) {
                        Icon(
                            if (showHud) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = "Toggle telemetry overlay",
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            AnimatedVisibility(visible = showHud) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                    modifier = Modifier
                        .fillMaxWidth()
                        .border(1.dp, MaterialTheme.colorScheme.outline, RoundedCornerShape(16.dp))
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = if (isCpuMode) {
                                "EMULATOR / CPU SOFTWARE BOOT — $effectiveBootStage"
                            } else {
                                "PATH A OUT-OF-PROCESS GPU PIPELINE — $effectiveBootStage"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (guestExitedWithError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = if (isCpuMode) "Renderer: Software ANativeWindow / SwiftShader fallback" else "Host Vulkan Device: $gpuName",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = if (isCpuMode) {
                                "GPU Accel: Disabled for Emulator Boot Testing • Frames: $frameCounter ($gpuSubmitUs µs)"
                            } else {
                                "IPC Socket: ${gpuSocket.substringAfterLast('/').ifBlank { "not connected" }} • RPC: ${if (gpuHostAck) "STOCK VULKAN ACK" else "STANDBY"} • ${gpuSubmitUs} µs"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (effectiveBootLogs.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    effectiveBootLogs.takeLast(8).forEach { line ->
                                        val isErrLine = line.contains("exited (") && !line.contains("exited (0)")
                                        Text(
                                            text = line,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (isErrLine) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        FilledTonalButton(
                            onClick = onExit,
                            modifier = Modifier.testTag("display_close_button")
                        ) {
                            Icon(Icons.Default.Close, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.display_close))
                        }
                    }
                }
            }
        }
    }
}
