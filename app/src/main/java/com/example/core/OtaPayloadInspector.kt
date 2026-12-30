package com.example.core

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Zero-permission (SAF + app-private File) Android OTA & ColorOS 17 firmware package inspector.
 * Supports:
 *  - ColorOS 17 / AOSP 17 OTA `.zip` containing `payload.bin` (CrAU v2 format)
 *  - Standalone `payload.bin` (`CrAU` magic header + DeltaArchiveManifest protobuf scan)
 *  - Rootfs / system overlay ZIP archives (safe Zip-Slip-checked extraction)
 *  - Tar/raw partition images (`system.img`, `my_product.img`, etc.)
 */
object OtaPayloadInspector {

    private const val CRAU_MAGIC = 0x43724155 // "CrAU"

    fun inspectUri(context: Context, uri: Uri): OtaInspectionResult {
        val displayName = resolveDisplayName(context, uri)
        val sizeBytes = resolveSize(context, uri)

        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { raw ->
                inspectStream(displayName, sizeBytes, raw)
            } ?: OtaInspectionResult(displayName, sizeBytes, "Unreadable", error = "Could not open stream")
        }.getOrElse { ex ->
            OtaInspectionResult(displayName, sizeBytes, "Error", error = ex.message ?: "Inspection failed")
        }
    }

    fun inspectFile(file: File): OtaInspectionResult {
        if (!file.exists()) {
            return OtaInspectionResult(file.name, 0L, "Missing", error = "File does not exist")
        }
        return runCatching {
            FileInputStream(file).use { fis ->
                inspectStream(file.name, file.length(), fis)
            }
        }.getOrElse { ex ->
            OtaInspectionResult(file.name, file.length(), "Error", error = ex.message ?: "Inspection failed")
        }
    }

    fun inspectStream(displayName: String, sizeBytes: Long, raw: InputStream): OtaInspectionResult {
        val bis = BufferedInputStream(raw, 64 * 1024)
        bis.mark(16)
        val header = ByteArray(4)
        val read = bis.read(header)
        bis.reset()

        if (read < 4) {
            return OtaInspectionResult(displayName, sizeBytes, "Unknown", error = "File is empty")
        }

        // ZIP signature: PK\x03\x04
        return if (header[0] == 0x50.toByte() && header[1] == 0x4B.toByte() &&
            header[2] == 0x03.toByte() && header[3] == 0x04.toByte()
        ) {
            inspectOtaZip(displayName, sizeBytes, bis)
        } else if (header[0] == 'C'.code.toByte() && header[1] == 'r'.code.toByte() &&
            header[2] == 'A'.code.toByte() && header[3] == 'U'.code.toByte()
        ) {
            inspectCrAuPayload(displayName, sizeBytes, bis)
        } else {
            OtaInspectionResult(
                fileName = displayName,
                fileSizeBytes = sizeBytes,
                formatLabel = "Raw Partition / Image",
                partitions = listOf(displayName.substringBeforeLast('.')),
                isColorOsLikely = displayName.contains("color", ignoreCase = true) ||
                    displayName.contains("oplus", ignoreCase = true) ||
                    displayName.contains("my_product", ignoreCase = true)
            )
        }
    }

    /**
     * Safely extracts metadata or unpacked rootfs entries (e.g., `system/...`, `vendor/...`,
     * `META-INF/com/android/metadata`) from a downloaded OTA/rootfs ZIP into [destRoot],
     * skipping multi-GB monolithic `payload.bin` blobs while enforcing strict Zip-Slip checks.
     */
    fun extractStagingEntriesFromZip(zipFile: File, destRoot: File): Int {
        if (!zipFile.exists()) return 0
        val canonicalRoot = destRoot.canonicalFile
        var extracted = 0
        runCatching {
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile), 64 * 1024)).use { zis ->
                var entry = zis.nextEntry
                val buf = ByteArray(64 * 1024)
                while (entry != null) {
                    val name = entry.name.trimStart('/')
                    val shouldExtract = name == "META-INF/com/android/metadata" ||
                        name == "payload_properties.txt" ||
                        name.startsWith("system/") ||
                        name.startsWith("vendor/") ||
                        name.startsWith("apex/") ||
                        name == "init"

                    if (!entry.isDirectory && shouldExtract && name != "payload.bin") {
                        val outFile = File(canonicalRoot, name).canonicalFile
                        if (outFile.path.startsWith(canonicalRoot.path + File.separator)) {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = zis.read(buf)
                                    if (n < 0) break
                                    fos.write(buf, 0, n)
                                }
                            }
                            if (name == "init" || name.startsWith("system/bin/")) {
                                outFile.setExecutable(true, true)
                            }
                            extracted++
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return extracted
    }

    private fun inspectOtaZip(name: String, sizeBytes: Long, input: InputStream): OtaInspectionResult {
        val entries = mutableListOf<String>()
        var foundPayload = false
        var partitions = emptyList<String>()
        var metadataProps = emptyMap<String, String>()
        var payloadVersion = 0L

        ZipInputStream(input).use { zis ->
            var entry = zis.nextEntry
            var count = 0
            while (entry != null && count < 128) {
                entries.add(entry.name)
                if (entry.name == "META-INF/com/android/metadata") {
                    val text = zis.bufferedReader().readText()
                    metadataProps = text.lines()
                        .mapNotNull { line ->
                            val idx = line.indexOf('=')
                            if (idx > 0) line.substring(0, idx).trim() to line.substring(idx + 1).trim()
                            else null
                        }.toMap()
                } else if (entry.name == "payload.bin") {
                    foundPayload = true
                    val res = inspectCrAuPayload(name, sizeBytes, zis)
                    partitions = res.partitions
                    payloadVersion = res.payloadFormatVersion
                    break // Stop scanning giant ZIP after reading manifest header
                }
                zis.closeEntry()
                entry = zis.nextEntry
                count++
            }
        }

        val isColorOs = partitions.any { it.startsWith("my_") || it.contains("oplus") } ||
            metadataProps.values.any { it.contains("oplus", ignoreCase = true) || it.contains("oppo", ignoreCase = true) || it.contains("coloros", ignoreCase = true) } ||
            name.contains("color", ignoreCase = true) || name.contains("oplus", ignoreCase = true)

        return OtaInspectionResult(
            fileName = name,
            fileSizeBytes = sizeBytes,
            formatLabel = if (foundPayload) "Android OTA ZIP (CrAU v$payloadVersion)" else "ZIP Archive (${entries.size} entries)",
            payloadFormatVersion = payloadVersion,
            partitions = if (partitions.isNotEmpty()) partitions else entries.take(12),
            buildFingerprint = metadataProps["post-build"] ?: metadataProps["oplus-version"] ?: "",
            targetDevice = metadataProps["pre-device"] ?: "",
            isColorOsLikely = isColorOs
        )
    }

    /**
     * Parses CrAU v2 header:
     *   [0..3]   magic "CrAU"
     *   [4..11]  file_format_version (uint64 BE)
     *   [12..19] manifest_size (uint64 BE)
     *   [20..23] metadata_signature_size (uint32 BE, v2 only)
     *   [24..]   protobuf DeltaArchiveManifest (field 13 = repeated PartitionUpdate { field 1 = string partition_name })
     */
    fun inspectCrAuPayload(name: String, sizeBytes: Long, input: InputStream): OtaInspectionResult {
        val dis = DataInputStream(input)
        val magic = dis.readInt()
        if (magic != CRAU_MAGIC) {
            return OtaInspectionResult(name, sizeBytes, "Invalid payload", error = "Missing CrAU magic")
        }
        val version = dis.readLong()
        val manifestSize = dis.readLong()
        if (version >= 2L) {
            dis.readInt() // metadata_signature_size
        }

        val cap = manifestSize.coerceAtMost(2 * 1024 * 1024).toInt()
        val manifestBytes = ByteArray(cap)
        var offset = 0
        while (offset < cap) {
            val r = dis.read(manifestBytes, offset, cap - offset)
            if (r <= 0) break
            offset += r
        }

        val partitions = extractPartitionNamesFromProtobuf(manifestBytes, offset)
        val isColorOs = partitions.any { it.startsWith("my_") || it.contains("oplus") }

        return OtaInspectionResult(
            fileName = name,
            fileSizeBytes = sizeBytes,
            formatLabel = "Android Payload (CrAU v$version)",
            payloadFormatVersion = version,
            partitions = partitions,
            isColorOsLikely = isColorOs
        )
    }

    /**
     * Lightweight protobuf wire parser for `DeltaArchiveManifest.partitions` (field 13, wire type 2)
     * -> `PartitionUpdate.partition_name` (field 1, wire type 2).
     */
    private fun extractPartitionNamesFromProtobuf(buf: ByteArray, len: Int): List<String> {
        val names = linkedSetOf<String>()
        var i = 0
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
                0 -> readVarint()
                1 -> i += 8
                5 -> i += 4
                2 -> {
                    val subLen = readVarint().toInt().coerceAtLeast(0)
                    val end = (i + subLen).coerceAtMost(len)
                    if (fieldNum == 13 && end > i) {
                        var j = i
                        if (j < end && (buf[j].toInt() and 0xFF) == 0x0A) {
                            j++
                            var slen = 0
                            var s = 0
                            while (j < end && s < 28) {
                                val b = buf[j++].toInt() and 0xFF
                                slen = slen or ((b and 0x7F) shl s)
                                if ((b and 0x80) == 0) break
                                s += 7
                            }
                            if (slen in 1..64 && j + slen <= end) {
                                val pname = String(buf, j, slen, Charsets.UTF_8)
                                if (pname.all { it.isLetterOrDigit() || it == '_' || it == '-' }) {
                                    names.add(pname)
                                }
                            }
                        }
                    }
                    i = end
                }
                else -> break
            }
        }
        return names.toList()
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx) ?: "firmware.zip"
                }
            }
        return uri.lastPathSegment ?: "firmware.zip"
    }

    private fun resolveSize(context: Context, uri: Uri): Long {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0) return cursor.getLong(idx)
                }
            }
        return 0L
    }
}
