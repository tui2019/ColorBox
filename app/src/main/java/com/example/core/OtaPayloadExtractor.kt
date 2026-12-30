package com.example.core

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.ZipFile

/**
 * Full Android A/B `CrAU v2` `payload.bin` extractor + EROFS rootfs unpacker.
 *
 * Reads `payload.bin` directly inside an uncompressed (STORED) OTA `.zip` via
 * `RandomAccessFile` (avoiding an extra 8–9 GB copy on device), decodes
 * `DeltaArchiveManifest` operations (`REPLACE`, `REPLACE_BZ`, `ZERO`, `REPLACE_XZ`),
 * unpacks EROFS partitions via native `libcos_bridge.so`, unpacks runtime APEX
 * payloads (`com.android.runtime.apex`), and deletes each temporary `.img` right
 * after extraction to keep peak storage usage low.
 */
object OtaPayloadExtractor {

    private const val OP_REPLACE = 0
    private const val OP_REPLACE_BZ = 1
    private const val OP_ZERO = 6
    private const val OP_REPLACE_XZ = 8

    // Essential userspace partitions for ColorOS 17 / Android 17 container boot.
    // Maps partition name -> subdirectory inside container rootfs ("" means root itself).
    val BOOT_PARTITION_TARGETS = linkedMapOf(
        "system" to "",
        "system_ext" to "system_ext",
        "product" to "product",
        "vendor" to "vendor"
    )

    data class Extent(val startBlock: Long, val numBlocks: Long)

    data class InstallOp(
        val type: Int,
        val dataOffset: Long,
        val dataLength: Long,
        val dstExtents: List<Extent>
    )

    data class PartitionPlan(
        val name: String,
        val sizeBytes: Long,
        val operations: List<InstallOp>
    )

    data class PayloadManifest(
        val blockSize: Int,
        val dataStartOffset: Long,
        val partitions: List<PartitionPlan>
    )

    data class UnpackSummary(
        val ok: Boolean,
        val unpackedPartitions: List<String> = emptyList(),
        val totalFiles: Int = 0,
        val totalSymlinks: Int = 0,
        val hasGuestInit: Boolean = false,
        val message: String = ""
    )

    interface RandomAccessSource : Closeable {
        val name: String
        fun length(): Long
        fun readFully(offset: Long, buf: ByteArray, off: Int = 0, len: Int = buf.size)
    }

    class FileRandomAccessSource(private val file: File) : RandomAccessSource {
        private val raf = RandomAccessFile(file, "r")
        override val name: String = file.name
        override fun length(): Long = raf.length()
        override fun readFully(offset: Long, buf: ByteArray, off: Int, len: Int) {
            raf.seek(offset)
            raf.readFully(buf, off, len)
        }
        override fun close() = raf.close()
    }

    class ChannelRandomAccessSource(
        override val name: String,
        private val channel: FileChannel,
        private val extraCloseables: List<Closeable> = emptyList()
    ) : RandomAccessSource {
        override fun length(): Long = channel.size()
        override fun readFully(offset: Long, buf: ByteArray, off: Int, len: Int) {
            var done = 0
            while (done < len) {
                val bb = ByteBuffer.wrap(buf, off + done, len - done)
                val n = channel.read(bb, offset + done)
                if (n < 0) throw EOFException("Unexpected EOF at offset ${offset + done} in $name")
                done += n
            }
        }
        override fun close() {
            runCatching { channel.close() }
            extraCloseables.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Locates the byte offset of `payload.bin` inside an OTA `.zip` (when stored
     * uncompressed, method 0 — standard for all Android/OPLUS A/B OTAs) or returns
     * `0L` if [sourceFile] is already a standalone `CrAU` `payload.bin`.
     */
    fun findPayloadOffset(sourceFile: File): Long =
        FileRandomAccessSource(sourceFile).use { findPayloadOffset(it) }

    fun findPayloadOffset(source: RandomAccessSource): Long {
        val fileLen = source.length()
        if (fileLen < 4L) throw IOException("Firmware file is empty")
        val magic = ByteArray(4)
        source.readFully(0L, magic)
        if (magic[0] == 'C'.code.toByte() && magic[1] == 'r'.code.toByte() &&
            magic[2] == 'A'.code.toByte() && magic[3] == 'U'.code.toByte()
        ) {
            return 0L
        }
        if (magic[0] != 0x50.toByte() || magic[1] != 0x4B.toByte()) {
            throw IOException("Not a valid OTA ZIP or CrAU payload.bin")
        }

        // Scan local ZIP headers (and handle ZIP64 extended sizes) for payload.bin
        var pos = 0L
        val hdr = ByteArray(30)
        var entriesScanned = 0
        while (pos + 30 <= fileLen && entriesScanned < 256) {
            source.readFully(pos, hdr)
            val sig = leInt(hdr, 0)
            if (sig != 0x04034B50) break
            val flags = leShort(hdr, 6)
            val method = leShort(hdr, 8)
            val compSize32 = leInt(hdr, 18).toLong() and 0xFFFFFFFFL
            val nameLen = leShort(hdr, 26)
            val extraLen = leShort(hdr, 28)

            val nameBytes = ByteArray(nameLen)
            source.readFully(pos + 30L, nameBytes)
            val entryName = String(nameBytes, Charsets.UTF_8)
            val extraBytes = ByteArray(extraLen)
            if (extraLen > 0) source.readFully(pos + 30L + nameLen, extraBytes)

            val dataPos = pos + 30L + nameLen + extraLen
            if (entryName == "payload.bin") {
                if (method != 0) {
                    throw IOException("payload.bin is compressed (method=$method); expected STORED A/B OTA")
                }
                return dataPos
            }

            var entryCompSize = compSize32
            if (entryCompSize == 0xFFFFFFFFL && extraLen >= 4) {
                entryCompSize = parseZip64Size(extraBytes) ?: entryCompSize
            }
            if ((flags and 0x08) != 0 && entryCompSize == 0L) {
                break
            }
            pos = dataPos + entryCompSize
            entriesScanned++
        }

        // Fast fallback: scan the first 2 MB of the ZIP for the "CrAU" magic header
        val probeLen = minOf(fileLen, 2L * 1024L * 1024L).toInt()
        val probe = ByteArray(probeLen)
        source.readFully(0L, probe)
        for (i in 0 until probeLen - 8) {
            if (probe[i] == 'C'.code.toByte() && probe[i + 1] == 'r'.code.toByte() &&
                probe[i + 2] == 'A'.code.toByte() && probe[i + 3] == 'U'.code.toByte()
            ) {
                val ver = ByteBuffer.wrap(probe, i + 4, 8).order(ByteOrder.BIG_ENDIAN).long
                if (ver == 2L) return i.toLong()
            }
        }
        throw IOException("payload.bin (CrAU v2) not found inside ${source.name}")
    }

    fun parseManifest(sourceFile: File, payloadOffset: Long = findPayloadOffset(sourceFile)): PayloadManifest =
        FileRandomAccessSource(sourceFile).use { parseManifest(it, payloadOffset) }

    fun parseManifest(source: RandomAccessSource, payloadOffset: Long = findPayloadOffset(source)): PayloadManifest {
        val hdr = ByteArray(24)
        source.readFully(payloadOffset, hdr)
        if (hdr[0] != 'C'.code.toByte() || hdr[1] != 'r'.code.toByte() ||
            hdr[2] != 'A'.code.toByte() || hdr[3] != 'U'.code.toByte()
        ) {
            throw IOException("Invalid CrAU magic at offset $payloadOffset")
        }
        val bb = ByteBuffer.wrap(hdr, 4, 20).order(ByteOrder.BIG_ENDIAN)
        val version = bb.long
        val manifestSize = bb.long
        val metadataSigSize = if (version >= 2L) bb.int.toLong() and 0xFFFFFFFFL else 0L
        if (manifestSize <= 0L || manifestSize > 32L * 1024L * 1024L) {
            throw IOException("Invalid manifest size: $manifestSize")
        }

        val manifestBytes = ByteArray(manifestSize.toInt())
        source.readFully(payloadOffset + 24L, manifestBytes)
        val dataStart = payloadOffset + (if (version >= 2L) 24L else 20L) + manifestSize + metadataSigSize

        return decodeDeltaArchiveManifest(manifestBytes, dataStart)
    }

    /**
     * Extracts a single partition image from [sourceFile] into [outImgFile].
     */
    suspend fun extractPartitionImage(
        sourceFile: File,
        manifest: PayloadManifest,
        partition: PartitionPlan,
        outImgFile: File,
        onProgress: (Float) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        FileRandomAccessSource(sourceFile).use { src ->
            extractPartitionImage(src, manifest, partition, outImgFile, onProgress)
        }
    }

    suspend fun extractPartitionImage(
        src: RandomAccessSource,
        manifest: PayloadManifest,
        partition: PartitionPlan,
        outImgFile: File,
        onProgress: (Float) -> Unit = {}
    ) = withContext(Dispatchers.IO) {
        outImgFile.parentFile?.mkdirs()
        if (outImgFile.exists()) outImgFile.delete()

        val blockSize = manifest.blockSize.toLong()
        val zeroBlock = ByteArray(blockSize.toInt())
        val copyBuf = ByteArray(128 * 1024)

        RandomAccessFile(outImgFile, "rw").use { dst ->
            if (partition.sizeBytes > 0L) {
                dst.setLength(partition.sizeBytes)
            }

            val totalOps = partition.operations.size.coerceAtLeast(1)
            partition.operations.forEachIndexed { idx, op ->
                currentCoroutineContext().ensureActive()
                when (op.type) {
                    OP_ZERO -> {
                        for (ext in op.dstExtents) {
                            dst.seek(ext.startBlock * blockSize)
                            var remBlocks = ext.numBlocks
                            while (remBlocks > 0L) {
                                dst.write(zeroBlock)
                                remBlocks--
                            }
                        }
                    }

                    OP_REPLACE, OP_REPLACE_XZ, OP_REPLACE_BZ -> {
                        val rawLen = op.dataLength.toInt()
                        val rawBytes = ByteArray(rawLen)
                        src.readFully(manifest.dataStartOffset + op.dataOffset, rawBytes)

                        val stream = when (op.type) {
                            OP_REPLACE -> ByteArrayInputStream(rawBytes)
                            OP_REPLACE_XZ -> XZInputStream(ByteArrayInputStream(rawBytes))
                            OP_REPLACE_BZ -> BZip2CompressorInputStream(ByteArrayInputStream(rawBytes))
                            else -> throw IOException("Unsupported op type ${op.type}")
                        }

                        stream.use { input ->
                            for (ext in op.dstExtents) {
                                dst.seek(ext.startBlock * blockSize)
                                var rem = ext.numBlocks * blockSize
                                while (rem > 0L) {
                                    val chunk = minOf(rem, copyBuf.size.toLong()).toInt()
                                    val n = input.read(copyBuf, 0, chunk)
                                    if (n <= 0) break
                                    dst.write(copyBuf, 0, n)
                                    rem -= n
                                }
                            }
                        }
                    }

                    else -> {
                        throw IOException(
                            "Unsupported OTA InstallOperation type=${op.type} in partition ${partition.name}"
                        )
                    }
                }

                if (idx % 8 == 0 || idx == totalOps - 1) {
                    onProgress((idx + 1).toFloat() / totalOps.toFloat())
                }
            }
        }
    }

    /**
     * End-to-end unpack of a downloaded ColorOS 17 / Android 17 OTA file into [destRoot].
     */
    suspend fun unpackOtaToRootfs(
        otaFile: File,
        destRoot: File,
        workDir: File,
        onStatus: (stage: String, progress: Float) -> Unit,
        onLog: (String, Boolean) -> Unit
    ): UnpackSummary = withContext(Dispatchers.IO) {
        if (!otaFile.exists()) {
            return@withContext UnpackSummary(false, message = "Firmware file missing: ${otaFile.name}")
        }
        workDir.mkdirs()
        destRoot.mkdirs()

        // First extract any top-level metadata / plain ZIP rootfs files if present
        OtaPayloadInspector.extractStagingEntriesFromZip(otaFile, destRoot)

        FileRandomAccessSource(otaFile).use { source ->
            unpackSourceToRootfs(source, destRoot, workDir, onStatus, onLog)
        }
    }

    /**
     * End-to-end unpack directly from a SAF `content://` URI via `ParcelFileDescriptor`
     * + `FileChannel` random access (no extra 8–9 GB copy into app-private storage).
     */
    suspend fun unpackOtaUriToRootfs(
        context: Context,
        otaUri: Uri,
        displayName: String,
        destRoot: File,
        workDir: File,
        onStatus: (stage: String, progress: Float) -> Unit,
        onLog: (String, Boolean) -> Unit
    ): UnpackSummary = withContext(Dispatchers.IO) {
        val pfd = runCatching { context.contentResolver.openFileDescriptor(otaUri, "r") }.getOrNull()
            ?: return@withContext UnpackSummary(
                false,
                message = "Cannot open imported OTA URI ($displayName). Re-import the archive via Import Local to refresh permission."
            )
        val fis = FileInputStream(pfd.fileDescriptor)
        ChannelRandomAccessSource(
            name = displayName.ifBlank { otaUri.lastPathSegment ?: "imported_ota.zip" },
            channel = fis.channel,
            extraCloseables = listOf(fis, pfd)
        ).use { source ->
            workDir.mkdirs()
            destRoot.mkdirs()
            unpackSourceToRootfs(source, destRoot, workDir, onStatus, onLog)
        }
    }

    private suspend fun unpackSourceToRootfs(
        source: RandomAccessSource,
        destRoot: File,
        workDir: File,
        onStatus: (stage: String, progress: Float) -> Unit,
        onLog: (String, Boolean) -> Unit
    ): UnpackSummary = withContext(Dispatchers.IO) {
        val manifest = runCatching { parseManifest(source) }.getOrElse { ex ->
            val hasInit = File(destRoot, "system/bin/init").exists() || File(destRoot, "init").exists()
            return@withContext if (hasInit) {
                UnpackSummary(true, listOf("zip-rootfs"), hasGuestInit = true, message = "Unpacked plain rootfs ZIP")
            } else {
                onLog("CrAU v2 manifest parse error: ${ex.message}", true)
                UnpackSummary(false, message = ex.message ?: "Could not parse CrAU v2 payload.bin")
            }
        }

        val targets = BOOT_PARTITION_TARGETS.entries.mapNotNull { (partName, relSubdir) ->
            manifest.partitions.firstOrNull { it.name == partName }?.let { Triple(partName, relSubdir, it) }
        }
        if (targets.isEmpty()) {
            return@withContext UnpackSummary(
                false,
                message = "No bootable partitions (system/vendor) found in payload.bin"
            )
        }

        onLog(
            "Starting CrAU v2 unpack (${targets.joinToString { it.first }}) from ${source.name}...",
            false
        )

        val markerDir = File(destRoot.parentFile ?: workDir, ".unpack_markers").apply { mkdirs() }
        val completeMarker = File(destRoot.parentFile ?: workDir, ".unpack_complete")
        completeMarker.delete()

        val unpacked = mutableListOf<String>()
        var totalFiles = 0
        var totalSymlinks = 0

        for ((index, triple) in targets.withIndex()) {
            val (partName, relSubdir, plan) = triple
            currentCoroutineContext().ensureActive()
            val partMarker = File(markerDir, "$partName.done")
            val targetDir = if (relSubdir.isEmpty()) destRoot else File(destRoot, relSubdir)
            val baseFrac = index.toFloat() / targets.size.toFloat()
            val sliceFrac = 1f / targets.size.toFloat()

            // Skip already-completed partitions when resuming after an interrupted unpack
            if (partMarker.exists() && targetDir.exists() && (targetDir.list()?.isNotEmpty() == true)) {
                unpacked.add(partName)
                onStatus("Skipping /$partName (already unpacked)...", baseFrac + sliceFrac)
                onLog("Resuming unpack: /$partName already unpacked, skipping", false)
                continue
            }

            val tempImg = File(workDir, "$partName.img")

            onStatus(
                "Extracting $partName.img (${plan.sizeBytes / (1024 * 1024)} MB)...",
                baseFrac
            )
            onLog(
                "Extracting $partName.img (${plan.sizeBytes / (1024 * 1024)} MB, ${plan.operations.size} ops)...",
                false
            )

            try {
                extractPartitionImage(source, manifest, plan, tempImg) { p ->
                    onStatus(
                        "Extracting $partName.img (${(p * 100).toInt()}%)...",
                        baseFrac + p * sliceFrac * 0.72f
                    )
                }

                onStatus("Unpacking $partName EROFS rootfs...", baseFrac + sliceFrac * 0.78f)
                targetDir.mkdirs()

                val res = NativeBridge.unpackErofsImage(tempImg.absolutePath, targetDir.absolutePath)
                if (res.ok) {
                    unpacked.add(partName)
                    totalFiles += res.files
                    totalSymlinks += res.symlinks
                    if (res.errors == 0) {
                        partMarker.writeText("ok:${res.files}:${res.symlinks}\n")
                    }
                    onLog("Unpacked /$partName: ${res.message}", res.errors > 0)
                } else {
                    onLog("Partition /$partName unpack note: ${res.message}", true)
                }
            } catch (ex: Exception) {
                onLog("Failed unpacking /$partName: ${ex.message}", true)
                if (partName == "system") {
                    tempImg.delete()
                    return@withContext UnpackSummary(
                        false,
                        unpacked,
                        totalFiles,
                        totalSymlinks,
                        message = "Failed unpacking system partition: ${ex.message}"
                    )
                }
            } finally {
                tempImg.delete()
            }
        }

        // Unpack com.android.runtime.apex so guest Bionic libc.so & linker64 exist under /apex/com.android.runtime
        onStatus("Unpacking runtime APEX (Bionic libc/linker64)...", 0.94f)
        unpackRuntimeApex(destRoot, workDir, onLog)

        val initFile = listOf(File(destRoot, "system/bin/init"), File(destRoot, "init"))
            .firstOrNull { it.exists() && it.length() > 0L }
        val hasInit = initFile != null
        val allBootTargetsUnpacked = targets.all { (partName, _, _) -> partName in unpacked }
        if (hasInit && allBootTargetsUnpacked) {
            completeMarker.writeText("ok:${unpacked.joinToString(",")}\n")
        }
        onStatus(if (hasInit && allBootTargetsUnpacked) "Unpack complete" else "Unpack incomplete", 1.0f)

        UnpackSummary(
            ok = hasInit && allBootTargetsUnpacked,
            unpackedPartitions = unpacked,
            totalFiles = totalFiles,
            totalSymlinks = totalSymlinks,
            hasGuestInit = hasInit && allBootTargetsUnpacked,
            message = "Unpacked ${unpacked.joinToString()} ($totalFiles files, $totalSymlinks symlinks, init=${if (hasInit) "ready" else "missing"})"
        )
    }

    private fun unpackRuntimeApex(
        destRoot: File,
        workDir: File,
        onLog: (String, Boolean) -> Unit
    ) {
        val apexCandidates = listOf(
            "com.android.runtime" to listOf(
                File(destRoot, "system/apex/com.android.runtime.apex"),
                File(destRoot, "system/apex/com.android.runtime.capex")
            ),
            "com.android.art" to listOf(
                File(destRoot, "system/apex/com.android.art.apex"),
                File(destRoot, "system/apex/com.android.art.release.apex")
            )
        )
        for ((apexName, files) in apexCandidates) {
            val apexFile = files.firstOrNull { it.exists() && it.length() > 0L } ?: continue
            val payloadImg = File(workDir, "$apexName.payload.img")
            try {
                var extracted = false
                ZipFile(apexFile).use { zf ->
                    val entry = zf.getEntry("apex_payload.img")
                    if (entry != null) {
                        zf.getInputStream(entry).use { input ->
                            FileOutputStream(payloadImg).use { fos ->
                                input.copyTo(fos, 128 * 1024)
                            }
                        }
                        extracted = true
                    }
                }
                if (extracted) {
                    val apexDest = File(destRoot, "apex/$apexName").apply { mkdirs() }
                    val res = NativeBridge.unpackErofsImage(payloadImg.absolutePath, apexDest.absolutePath)
                    onLog("APEX $apexName: ${res.message}", !res.ok)
                }
            } catch (ex: Exception) {
                onLog("APEX $apexName note: ${ex.message}", false)
            } finally {
                payloadImg.delete()
            }
        }
    }

    internal fun decodeDeltaArchiveManifest(buf: ByteArray, dataStartOffset: Long): PayloadManifest {
        var blockSize = 4096
        val partitions = mutableListOf<PartitionPlan>()

        var i = 0
        val len = buf.size
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (i < len && shift < 64) {
                val b = buf[i++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res
        }

        while (i < len) {
            val tag = readVarint()
            val fieldNum = (tag ushr 3).toInt()
            val wireType = (tag and 7L).toInt()
            when (wireType) {
                0 -> {
                    val v = readVarint()
                    if (fieldNum == 3 && v in 512L..65536L) blockSize = v.toInt()
                }
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val subLen = readVarint().toInt().coerceAtLeast(0)
                    val end = (i + subLen).coerceAtMost(len)
                    if (fieldNum == 13 && end > i) {
                        partitions.add(decodePartitionUpdate(buf, i, end))
                    }
                    i = end
                }
                else -> break
            }
        }
        return PayloadManifest(blockSize, dataStartOffset, partitions)
    }

    private fun decodePartitionUpdate(buf: ByteArray, start: Int, end: Int): PartitionPlan {
        var name = ""
        var sizeBytes = 0L
        val ops = mutableListOf<InstallOp>()
        var i = start
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (i < end && shift < 64) {
                val b = buf[i++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res
        }

        while (i < end) {
            val tag = readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> readVarint()
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val subLen = readVarint().toInt().coerceAtLeast(0)
                    val subEnd = (i + subLen).coerceAtMost(end)
                    when (fn) {
                        1 -> name = String(buf, i, subEnd - i, Charsets.UTF_8)
                        7 -> sizeBytes = decodePartitionInfoSize(buf, i, subEnd)
                        8 -> ops.add(decodeInstallOperation(buf, i, subEnd))
                    }
                    i = subEnd
                }
                else -> break
            }
        }
        return PartitionPlan(name, sizeBytes, ops)
    }

    private fun decodePartitionInfoSize(buf: ByteArray, start: Int, end: Int): Long {
        var i = start
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (i < end && shift < 64) {
                val b = buf[i++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res
        }
        while (i < end) {
            val tag = readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> {
                    val v = readVarint()
                    if (fn == 1) return v
                }
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val l = readVarint().toInt().coerceAtLeast(0)
                    i = (i + l).coerceAtMost(end)
                }
                else -> break
            }
        }
        return 0L
    }

    private fun decodeInstallOperation(buf: ByteArray, start: Int, end: Int): InstallOp {
        var type = 0
        var dataOffset = 0L
        var dataLength = 0L
        val extents = mutableListOf<Extent>()
        var i = start
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (i < end && shift < 64) {
                val b = buf[i++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res
        }

        while (i < end) {
            val tag = readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> {
                    val v = readVarint()
                    when (fn) {
                        1 -> type = v.toInt()
                        2 -> dataOffset = v
                        3 -> dataLength = v
                    }
                }
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val subLen = readVarint().toInt().coerceAtLeast(0)
                    val subEnd = (i + subLen).coerceAtMost(end)
                    if (fn == 6) {
                        extents.add(decodeExtent(buf, i, subEnd))
                    }
                    i = subEnd
                }
                else -> break
            }
        }
        return InstallOp(type, dataOffset, dataLength, extents)
    }

    private fun decodeExtent(buf: ByteArray, start: Int, end: Int): Extent {
        var startBlock = 0L
        var numBlocks = 0L
        var i = start
        fun readVarint(): Long {
            var res = 0L
            var shift = 0
            while (i < end && shift < 64) {
                val b = buf[i++].toInt() and 0xFF
                res = res or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) break
                shift += 7
            }
            return res
        }
        while (i < end) {
            val tag = readVarint()
            val fn = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                0 -> {
                    val v = readVarint()
                    if (fn == 1) startBlock = v
                    else if (fn == 2) numBlocks = v
                }
                1 -> i += 8
                5 -> i += 4
                2 -> i = (i + readVarint().toInt().coerceAtLeast(0)).coerceAtMost(end)
                else -> break
            }
        }
        return Extent(startBlock, numBlocks)
    }

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun parseZip64Size(extra: ByteArray): Long? {
        var i = 0
        while (i + 4 <= extra.size) {
            val headerId = leShort(extra, i)
            val dataSize = leShort(extra, i + 2)
            if (headerId == 0x0001 && i + 4 + 16 <= extra.size) {
                // Local ZIP64 extra field: uncompressedSize(u64), compressedSize(u64)
                return ByteBuffer.wrap(extra, i + 12, 8).order(ByteOrder.LITTLE_ENDIAN).long
            }
            i += 4 + dataSize
        }
        return null
    }
}
