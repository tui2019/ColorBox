package com.example.core

import android.os.StatFs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Resumable HTTP Range OTA downloader modeled after iDroid's `FirmwareDownload.java`
 * and Droidmony's `Firmware.kt` (`FileSink` + partial `.part` resumption).
 *
 * Features:
 *  - App-private storage (`downloadsDir/<name>.part`) — zero external storage permissions
 *  - HTTP `Range: bytes=<offset>-` resumption across pauses, disconnects, or app restarts
 *  - Automatic OPLUS `downloadCheck` redirect resolution (`userId: oplus-ota|16002018`)
 *  - Automatic URL re-resolution callback if a time-limited OPLUS CDN link expires (HTTP 403/410)
 *  - Free disk space pre-check (`StatFs`), smoothed speed/ETA telemetry, optional MD5 verification
 */
class FirmwareDownloader(
    private val downloadsDir: File,
    private val onLog: (String, Boolean) -> Unit = { _, _ -> }
) {
    private val _state = MutableStateFlow(DownloadState())
    val state: StateFlow<DownloadState> = _state.asStateFlow()

    private val pausedFlag = AtomicBoolean(false)
    private val cancelledFlag = AtomicBoolean(false)

    init {
        downloadsDir.mkdirs()
    }

    fun pause() {
        pausedFlag.set(true)
    }

    fun cancelAndCleanup() {
        cancelledFlag.set(true)
        pausedFlag.set(false)
        val current = _state.value
        if (current.fileName.isNotBlank()) {
            partFileFor(current.fileName).delete()
        }
        _state.value = DownloadState()
        onLog("Cancelled OTA download and removed partial file", false)
    }

    fun resetState() {
        _state.value = DownloadState()
    }

    fun partFileFor(fileName: String): File = File(downloadsDir, "$fileName.part")
    fun finalFileFor(fileName: String): File = File(downloadsDir, fileName)

    /**
     * Downloads or resumes an OTA image from [sourceUrl] into [downloadsDir]/[fileName].
     * Returns the completed [File] on success, or null if paused/cancelled/failed.
     */
    suspend fun download(
        sourceUrl: String,
        requestedFileName: String = "",
        expectedSizeBytes: Long = 0L,
        expectedMd5: String = "",
        refreshUrl: (suspend () -> String?)? = null
    ): File? = withContext(Dispatchers.IO) {
        pausedFlag.set(false)
        cancelledFlag.set(false)

        val cleanUrl = sourceUrl.trim()
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            _state.value = DownloadState(
                phase = DownloadPhase.FAILED,
                sourceUrl = cleanUrl,
                error = "URL must start with http:// or https://"
            )
            return@withContext null
        }

        val safeName = if (requestedFileName.isNotBlank()) {
            requestedFileName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        } else {
            OplusOtaClient.deriveFileName(cleanUrl, "coloros17_ota")
        }

        val finalFile = finalFileFor(safeName)
        val partFile = partFileFor(safeName)
        downloadsDir.mkdirs()

        // If already completely downloaded with matching size/MD5, return immediately
        if (finalFile.exists() && finalFile.length() > 0L &&
            (expectedSizeBytes <= 0L || finalFile.length() == expectedSizeBytes)
        ) {
            if (expectedMd5.isBlank() || verifyMd5(finalFile, expectedMd5)) {
                _state.value = DownloadState(
                    phase = DownloadPhase.COMPLETED,
                    fileName = safeName,
                    sourceUrl = cleanUrl,
                    localPath = finalFile.absolutePath,
                    downloadedBytes = finalFile.length(),
                    totalBytes = finalFile.length(),
                    expectedMd5 = expectedMd5,
                    statusDetail = "Already downloaded & verified"
                )
                return@withContext finalFile
            }
        }

        var existingBytes = if (partFile.exists()) partFile.length() else 0L
        _state.value = DownloadState(
            phase = DownloadPhase.RESOLVING,
            fileName = safeName,
            sourceUrl = cleanUrl,
            localPath = partFile.absolutePath,
            downloadedBytes = existingBytes,
            totalBytes = expectedSizeBytes,
            expectedMd5 = expectedMd5,
            statusDetail = "Resolving OTA endpoint & redirect headers..."
        )
        onLog("Resolving OTA download: $safeName (${if (existingBytes > 0) "resuming from ${existingBytes / (1024 * 1024)} MB" else "fresh"})", false)

        var activeUrl = try {
            OplusOtaClient.resolveDownloadUrl(cleanUrl)
        } catch (ex: Exception) {
            onLog("Redirect probe note (${ex.message}); trying direct URL", false)
            cleanUrl
        }

        var attempts = 0
        val maxRetries = 2
        while (attempts <= maxRetries) {
            currentCoroutineContext().ensureActive()
            var conn: HttpURLConnection? = null
            try {
                existingBytes = if (partFile.exists()) partFile.length() else 0L
                val isDownloadCheck = activeUrl.contains("/downloadCheck", ignoreCase = true)
                conn = (URL(activeUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    if (isDownloadCheck) {
                        setRequestProperty("User-Agent", OplusOtaClient.OPLUS_USER_AGENT)
                        setRequestProperty("userId", OplusOtaClient.OPLUS_DOWNLOAD_USER_ID)
                    }
                    setRequestProperty("Accept-Encoding", "identity")
                    if (existingBytes > 0L) {
                        setRequestProperty("Range", "bytes=$existingBytes-")
                    }
                }

                val code = conn.responseCode
                // Handle expired signed CDN URL (OPLUS allawnfs.com returns 403/410)
                if ((code == 403 || code == 410) && refreshUrl != null && attempts < maxRetries) {
                    conn.disconnect()
                    onLog("Signed CDN URL expired (HTTP $code); re-resolving fresh OPLUS link...", false)
                    val fresh = refreshUrl()
                    if (!fresh.isNullOrBlank()) {
                        activeUrl = OplusOtaClient.resolveDownloadUrl(fresh)
                        attempts++
                        continue
                    }
                }

                if (code == 416 && expectedSizeBytes > 0L && existingBytes >= expectedSizeBytes) {
                    // Already complete on disk
                    conn.disconnect()
                    break
                }

                if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                    val errText = conn.errorStream?.bufferedReader()?.readText()?.take(160).orEmpty()
                    throw IOException("HTTP $code from OTA server${if (errText.isNotBlank()) ": $errText" else ""}")
                }

                val serverHonoredRange = (code == HttpURLConnection.HTTP_PARTIAL)
                if (existingBytes > 0L && !serverHonoredRange) {
                    onLog("Server ignored Range header (HTTP 200); restarting from byte 0", false)
                    existingBytes = 0L
                }

                val contentLength = conn.contentLengthLong
                val totalBytes = when {
                    serverHonoredRange && contentLength > 0L -> existingBytes + contentLength
                    !serverHonoredRange && contentLength > 0L -> contentLength
                    expectedSizeBytes > 0L -> expectedSizeBytes
                    else -> parseTotalFromContentRange(conn.getHeaderField("Content-Range"))
                }

                // Check free disk space if total size is known
                if (totalBytes > 0L) {
                    val remainingNeeded = (totalBytes - existingBytes).coerceAtLeast(0L)
                    val avail = availableBytes(downloadsDir)
                    if (avail > 0L && remainingNeeded + (64L shl 20) > avail) {
                        throw IOException(
                            "Insufficient storage: need ${(remainingNeeded shr 20)} MB, only ${(avail shr 20)} MB free"
                        )
                    }
                }

                _state.update {
                    it.copy(
                        phase = DownloadPhase.DOWNLOADING,
                        downloadedBytes = existingBytes,
                        totalBytes = totalBytes,
                        statusDetail = if (serverHonoredRange) "Resuming HTTP Range stream" else "Downloading OTA archive"
                    )
                }

                val buf = ByteArray(128 * 1024)
                var downloaded = existingBytes
                var lastReportMs = System.currentTimeMillis()
                var bytesSinceReport = 0L
                var smoothedSpeed = 0.0

                RandomAccessFile(partFile, "rw").use { raf ->
                    if (existingBytes == 0L) {
                        raf.setLength(0L)
                    }
                    raf.seek(existingBytes)

                    conn.inputStream.use { input ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (cancelledFlag.get()) {
                                partFile.delete()
                                _state.value = DownloadState()
                                return@withContext null
                            }
                            if (pausedFlag.get()) {
                                _state.update {
                                    it.copy(
                                        phase = DownloadPhase.PAUSED,
                                        downloadedBytes = downloaded,
                                        speedBytesPerSec = 0.0,
                                        etaSeconds = -1L,
                                        statusDetail = "Paused at ${formatBytes(downloaded)} — tap Resume to continue via HTTP Range"
                                    )
                                }
                                onLog("Paused OTA download at ${formatBytes(downloaded)}", false)
                                return@withContext null
                            }

                            val n = input.read(buf)
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            downloaded += n
                            bytesSinceReport += n

                            val now = System.currentTimeMillis()
                            val elapsedMs = now - lastReportMs
                            if (elapsedMs >= 250L) {
                                val instantSpeed = bytesSinceReport * 1000.0 / elapsedMs.coerceAtLeast(1L)
                                smoothedSpeed = if (smoothedSpeed == 0.0) instantSpeed else (smoothedSpeed * 0.7 + instantSpeed * 0.3)
                                val eta = if (totalBytes > downloaded && smoothedSpeed > 1.0) {
                                    ((totalBytes - downloaded) / smoothedSpeed).toLong()
                                } else -1L

                                _state.update {
                                    it.copy(
                                        phase = DownloadPhase.DOWNLOADING,
                                        downloadedBytes = downloaded,
                                        totalBytes = if (totalBytes > 0L) totalBytes else downloaded,
                                        speedBytesPerSec = smoothedSpeed,
                                        etaSeconds = eta
                                    )
                                }
                                lastReportMs = now
                                bytesSinceReport = 0L
                            }
                        }
                    }
                }

                // Completed stream — verify integrity if MD5 provided
                if (expectedMd5.isNotBlank()) {
                    _state.update {
                        it.copy(
                            phase = DownloadPhase.VERIFYING,
                            downloadedBytes = downloaded,
                            totalBytes = if (totalBytes > 0L) totalBytes else downloaded,
                            speedBytesPerSec = 0.0,
                            etaSeconds = 0L,
                            statusDetail = "Verifying MD5 checksum..."
                        )
                    }
                    if (!verifyMd5(partFile, expectedMd5)) {
                        partFile.delete()
                        throw IOException("MD5 checksum mismatch (expected $expectedMd5)")
                    }
                }

                if (finalFile.exists()) finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    partFile.copyTo(finalFile, overwrite = true)
                    partFile.delete()
                }

                _state.update {
                    it.copy(
                        phase = DownloadPhase.COMPLETED,
                        localPath = finalFile.absolutePath,
                        downloadedBytes = finalFile.length(),
                        totalBytes = finalFile.length(),
                        speedBytesPerSec = 0.0,
                        etaSeconds = 0L,
                        statusDetail = "Downloaded ${formatBytes(finalFile.length())}"
                    )
                }
                onLog("OTA download complete: ${finalFile.name} (${formatBytes(finalFile.length())})", false)
                return@withContext finalFile
            } catch (ce: CancellationException) {
                throw ce
            } catch (ex: Exception) {
                conn?.disconnect()
                if (attempts < maxRetries && !pausedFlag.get() && !cancelledFlag.get()) {
                    attempts++
                    onLog("Download interrupted (${ex.message}); retrying Range resume ($attempts/$maxRetries)...", true)
                    continue
                }
                _state.update {
                    it.copy(
                        phase = DownloadPhase.FAILED,
                        speedBytesPerSec = 0.0,
                        etaSeconds = -1L,
                        error = ex.message ?: "Download failed"
                    )
                }
                onLog("OTA download failed: ${ex.message}", true)
                return@withContext null
            } finally {
                conn?.disconnect()
            }
        }
        null
    }

    private fun parseTotalFromContentRange(header: String?): Long {
        if (header.isNullOrBlank()) return 0L
        val slash = header.lastIndexOf('/')
        if (slash < 0 || slash + 1 >= header.length) return 0L
        return header.substring(slash + 1).trim().toLongOrNull() ?: 0L
    }

    private fun availableBytes(dir: File): Long {
        return runCatching { StatFs(dir.absolutePath).availableBytes }.getOrDefault(-1L)
    }

    companion object {
        fun verifyMd5(file: File, expectedHex: String): Boolean {
            val md = MessageDigest.getInstance("MD5")
            val buf = ByteArray(128 * 1024)
            FileInputStream(file).use { fis ->
                while (true) {
                    val n = fis.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            val actual = md.digest().joinToString("") { "%02x".format(it) }
            return actual.equals(expectedHex.trim(), ignoreCase = true)
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
                bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
                bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
                else -> "$bytes B"
            }
        }
    }
}
