package com.example

import com.example.core.BionicSyscallPatcher
import com.example.core.DownloadPhase
import com.example.core.FirmwareDownloader
import com.example.core.OplusOtaClient
import com.example.core.OplusRegion
import com.example.core.OtaPayloadExtractor
import com.example.core.OtaPayloadInspector
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OtaAndRuntimeUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `oplus regional hosts match official allawntech CN and allawnos international domains`() {
        assertEquals("component-ota-cn.allawntech.com", OplusRegion.CN.host)
        assertEquals("component-ota-eu.allawnos.com", OplusRegion.EU.host)
        assertEquals("component-ota-in.allawnos.com", OplusRegion.IN.host)
        assertEquals("component-ota-sg.allawnos.com", OplusRegion.SG.host)
    }

    @Test
    fun `oplus ota client builds RSA-OAEP-SHA1 plus AES-CTR v5 envelope and parses encrypted response`() {
        val kpg = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }
        val pair = kpg.generateKeyPair()
        val pubB64 = OplusOtaClient.base64Encode(pair.public.encoded)

        val plainReq = OplusOtaClient.buildRequestPayloadJson(1700000000000L)
        val env = OplusOtaClient.buildEnvelope(
            plainJson = plainReq,
            pubKeyB64 = pubB64,
            negotiationVersion = OplusRegion.EU.negotiationVersion,
            timeMs = 1700000000000L,
            useNanoVersion = true
        )

        // Verify RSA/ECB/OAEPWithSHA-1AndMGF1Padding decryption of protectedKey yields exact AES key
        val pkHeader = JSONObject(env.protectedKeyHeader)
        val scene1 = pkHeader.getJSONObject("SCENE_1")
        val rsaDec = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
        rsaDec.init(Cipher.DECRYPT_MODE, pair.private)
        val recoveredKeyB64 = String(rsaDec.doFinal(OplusOtaClient.base64Decode(scene1.getString("protectedKey"))))
        assertEquals(OplusOtaClient.base64Encode(env.aesKey), recoveredKeyB64)

        // Encrypt a realistic OPLUS v5 response with the session AES key and parse it
        val mockServerBody = """
            {
              "versionName": "CPH2659_17.0.1.200(EX01)",
              "realOtaVersion": "CPH2659_11.F.20_2200_202611091333",
              "realAndroidVersion": "Android 17",
              "realOsVersion": "ColorOS 17.0.0",
              "securityPatchVendor": "2026-11-01",
              "components": [
                {
                  "componentName": "my_manifest",
                  "componentPackets": {
                    "manualUrl": "https://component-ota-eu.allawnos.com/downloadCheck?c=abc123",
                    "size": "8996663418",
                    "md5": "4cda08343349f665b1ec782dd3896ae8"
                  }
                }
              ]
            }
        """.trimIndent()

        val respIv = ByteArray(16) { (it + 3).toByte() }
        val aesEnc = Cipher.getInstance("AES/CTR/NoPadding")
        aesEnc.init(Cipher.ENCRYPT_MODE, SecretKeySpec(env.aesKey, "AES"), IvParameterSpec(respIv))
        val cipherResp = aesEnc.doFinal(mockServerBody.toByteArray(Charsets.UTF_8))

        val wrappedResp = JSONObject().apply {
            put("responseCode", 200)
            put("errMsg", "ok")
            put(
                "body",
                JSONObject().apply {
                    put("cipher", OplusOtaClient.base64Encode(cipherResp))
                    put("iv", OplusOtaClient.base64Encode(respIv))
                }.toString()
            )
        }.toString()

        val parsed = OplusOtaClient.parseOtaResponseJson(
            rawJson = wrappedResp,
            aesKey = env.aesKey,
            region = OplusRegion.EU,
            model = "CPH2659EEA",
            endpoint = "https://component-ota-eu.allawnos.com/update/v5"
        )
        val pkg = parsed.pkg
        assertNotNull("Expected parsed OTA package", pkg)
        assertEquals("CPH2659_17.0.1.200(EX01)", pkg!!.versionName)
        assertEquals(8996663418L, pkg.sizeBytes)
        assertEquals("CPH2659_17.0.1.200_EX01_.zip", pkg.fileName)
        assertEquals("4cda08343349f665b1ec782dd3896ae8", pkg.md5)
    }

    @Test
    fun `live oplus v5 query resolves ColorOS 17 EU package and downloads valid ZIP bytes`() {
        val preset = OplusOtaClient.devicePresets.first() // Find X8 Pro (EU)
        val query = OplusOtaClient.queryUpdate(
            model = preset.model,
            otaVersion = preset.otaVersion,
            region = preset.region,
            nvCarrier = preset.nvCarrier
        )
        val pkg = query.pkg
        assertNotNull("Expected live OPLUS v5 OTA package, got error=${query.error}", pkg)
        assertTrue("Expected >4 GB full OTA, got ${pkg!!.sizeBytes}", pkg.sizeBytes > 4_000_000_000L)
        assertTrue("Expected Android 17 build, got ${pkg.realAndroidVersion}", pkg.realAndroidVersion.contains("17"))

        val resolvedUrl = OplusOtaClient.resolveDownloadUrl(pkg.downloadUrl)
        assertTrue("Expected resolved CDN URL, got $resolvedUrl", resolvedUrl.contains("allawnfs.com") || resolvedUrl.contains(".zip"))

        val conn = (java.net.URL(resolvedUrl).openConnection() as java.net.HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 15_000
            setRequestProperty("Range", "bytes=0-65535")
        }
        val code = conn.responseCode
        val head = conn.inputStream.use { it.readBytes() }
        conn.disconnect()

        assertEquals("Expected HTTP 206 Partial Content from CDN", 206, code)
        assertEquals("Expected 65536 bytes from Range request", 65536, head.size)
        // Verify PK\x03\x04 ZIP header!
        assertEquals(0x50.toByte(), head[0])
        assertEquals(0x4B.toByte(), head[1])
        assertEquals(0x03.toByte(), head[2])
        assertEquals(0x04.toByte(), head[3])
    }

    @Test
    fun `firmware downloader supports downloadCheck 302 redirect HTTP Range resume and MD5 check`() = runTest {
        val payloadData = ByteArray(256 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        val expectedMd5 = MessageDigest.getInstance("MD5").digest(payloadData)
            .joinToString("") { "%02x".format(it) }

        val server = ServerSocket(0)
        val port = server.localPort
        val sawRangeResume = java.util.concurrent.atomic.AtomicBoolean(false)
        val sawOplusUserId = java.util.concurrent.atomic.AtomicBoolean(false)

        val serverThread = thread(isDaemon = true) {
            try {
                while (!server.isClosed) {
                    val sock = server.accept()
                    sock.use { s ->
                        val reader = s.getInputStream().bufferedReader()
                        val reqLine = reader.readLine() ?: return@use
                        val headers = mutableMapOf<String, String>()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val colon = line.indexOf(':')
                            if (colon > 0) {
                                headers[line.substring(0, colon).trim().lowercase()] =
                                    line.substring(colon + 1).trim()
                            }
                        }
                        if (headers["userid"] == OplusOtaClient.OPLUS_DOWNLOAD_USER_ID) {
                            sawOplusUserId.set(true)
                        }
                        val path = reqLine.split(" ").getOrElse(1) { "/" }
                        val out = s.getOutputStream()

                        if (path.startsWith("/downloadCheck")) {
                            val resp = "HTTP/1.1 302 Found\r\n" +
                                "Location: http://127.0.0.1:$port/cdn/coloros17_test.zip\r\n" +
                                "Content-Length: 0\r\nConnection: close\r\n\r\n"
                            out.write(resp.toByteArray())
                            out.flush()
                        } else {
                            val rangeHeader = headers["range"]
                            var start = 0
                            var end = payloadData.size - 1
                            var isPartial = false
                            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                                val parts = rangeHeader.removePrefix("bytes=").split("-")
                                start = parts[0].toIntOrNull() ?: 0
                                if (parts.size > 1 && parts[1].isNotBlank()) {
                                    end = parts[1].toInt().coerceAtMost(payloadData.size - 1)
                                }
                                isPartial = true
                                if (start > 0) sawRangeResume.set(true)
                            }
                            val sliceLen = (end - start + 1).coerceAtLeast(0)
                            val status = if (isPartial) "206 Partial Content" else "200 OK"
                            val hdr = buildString {
                                append("HTTP/1.1 $status\r\n")
                                append("Content-Length: $sliceLen\r\n")
                                if (isPartial) {
                                    append("Content-Range: bytes $start-$end/${payloadData.size}\r\n")
                                }
                                append("Connection: close\r\n\r\n")
                            }
                            out.write(hdr.toByteArray())
                            out.write(payloadData, start, sliceLen)
                            out.flush()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        try {
            val downloadsDir = tempFolder.newFolder("downloads")
            val downloader = FirmwareDownloader(downloadsDir)

            // Pre-seed first 64 KB as a paused `.part` file to verify HTTP Range resumption!
            val partFile = downloader.partFileFor("coloros17_test.zip")
            partFile.writeBytes(payloadData.copyOfRange(0, 64 * 1024))

            val resultFile = downloader.download(
                sourceUrl = "http://127.0.0.1:$port/downloadCheck?id=test",
                requestedFileName = "coloros17_test.zip",
                expectedSizeBytes = payloadData.size.toLong(),
                expectedMd5 = expectedMd5
            )

            assertNotNull("Expected completed OTA file", resultFile)
            assertEquals(DownloadPhase.COMPLETED, downloader.state.value.phase)
            assertEquals(payloadData.size.toLong(), resultFile!!.length())
            assertTrue("Expected OPLUS userId header on request", sawOplusUserId.get())
            assertTrue("Expected HTTP Range resume from 64 KB offset", sawRangeResume.get())
            assertTrue("Expected exact MD5 match", FirmwareDownloader.verifyMd5(resultFile, expectedMd5))
        } finally {
            server.close()
            serverThread.interrupt()
        }
    }

    @Test
    fun `ota payload inspector parses CrAU v2 protobuf partitions and detects ColorOS`() {
        fun encodePartition(name: String): ByteArray {
            val nameBytes = name.toByteArray(Charsets.UTF_8)
            val inner = ByteArrayOutputStream().apply {
                write(0x0A) // field 1, wire type 2 (string partition_name)
                write(nameBytes.size)
                write(nameBytes)
            }.toByteArray()
            return ByteArrayOutputStream().apply {
                write((13 shl 3) or 2) // field 13, wire type 2 (repeated PartitionUpdate)
                write(inner.size)
                write(inner)
            }.toByteArray()
        }

        val manifest = ByteArrayOutputStream().apply {
            write(encodePartition("system"))
            write(encodePartition("vendor"))
            write(encodePartition("my_product"))
            write(encodePartition("my_stock"))
        }.toByteArray()

        val payload = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeBytes("CrAU")
            dos.writeLong(2L)
            dos.writeLong(manifest.size.toLong())
            dos.writeInt(0)
            dos.write(manifest)
        }.toByteArray()

        val res = OtaPayloadInspector.inspectCrAuPayload(
            name = "payload.bin",
            sizeBytes = payload.size.toLong(),
            input = ByteArrayInputStream(payload)
        )
        assertEquals(2L, res.payloadFormatVersion)
        assertEquals(listOf("system", "vendor", "my_product", "my_stock"), res.partitions)
        assertTrue("Expected ColorOS detection from my_product/my_stock", res.isColorOsLikely)
    }

    @Test
    fun `bionic syscall patcher scans and patches ARM64 ELF64 svc sites`() {
        // Minimal valid ARM64 ELF64 with 1 executable PT_LOAD containing:
        //   movz x8, #56 (openat -> intercepted) ; svc #0
        //   movz x8, #64 (write  -> passthrough) ; svc #0
        val elfSize = 512
        val buf = ByteBuffer.allocate(elfSize).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(0, 0x464C457F) // ELF magic
        buf.put(4, 2)             // ELFCLASS64
        buf.put(5, 1)             // ELFDATA2LSB
        buf.putShort(18, 183)     // EM_AARCH64
        buf.putLong(32, 64L)      // e_phoff = 64
        buf.putShort(54, 56)      // e_phentsize
        buf.putShort(56, 1)       // e_phnum

        // Program header at offset 64: PT_LOAD (1), PF_R|PF_X (5), offset=128, vaddr=0x1000, filesz=64, memsz=64
        buf.putInt(64, 1)
        buf.putInt(68, 5)
        buf.putLong(72, 128L)
        buf.putLong(80, 0x1000L)
        buf.putLong(96, 64L)
        buf.putLong(104, 64L)

        // Code at offset 128:
        val movX8Openat = 0xD2800008.toInt() or (56 shl 5)
        val movX8Write = 0xD2800008.toInt() or (64 shl 5)
        val svc0 = 0xD4000001.toInt()
        buf.putInt(128, movX8Openat)
        buf.putInt(132, svc0)
        buf.putInt(136, movX8Write)
        buf.putInt(140, svc0)

        val elfFile = File(tempFolder.newFolder("bionic"), "libc.so")
        elfFile.writeBytes(buf.array())

        val scan = BionicSyscallPatcher.scanElf(elfFile)
        assertTrue(scan.validArm64Elf)
        assertEquals(2, scan.totalSvcSites)
        assertEquals(1, scan.patchableFastPathSites)
        assertEquals(listOf(56), scan.matchedSyscallNumbers)

        val patched = BionicSyscallPatcher.patchBinary(
            target = elfFile,
            rtEntryAddr = 0x20000013C0L,
            pageAlign = 4096L
        )
        assertEquals(1, patched.patchedApplied)
        val stubsFile = File(elfFile.parentFile, "libc.so.stubs")
        assertTrue("Expected .stubs trampoline file", stubsFile.exists())
        assertTrue("Expected .orig backup file", File(elfFile.parentFile, "libc.so.orig").exists())

        // Verify patched instruction uses B (0x14xxxxxx, preserves LR/x30) rather than BL (0x94xxxxxx)
        val patchedBb = ByteBuffer.wrap(elfFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        val patchedInsn = patchedBb.getInt(132)
        assertEquals("Expected ARM64 B opcode (preserves x30)", 0x14000000, patchedInsn and 0xFC000000.toInt())
        // Passthrough write svc #0 must remain untouched
        assertEquals(svc0, patchedBb.getInt(140))

        // Verify .stubs header stores exact rtEntryAddr and 16-byte per-site trampoline
        val stubsBb = ByteBuffer.wrap(stubsFile.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(32, stubsFile.length().toInt())
        assertEquals(0x20000013C0L, stubsBb.getLong(0))
        assertEquals(0x58FFFFD0.toInt(), stubsBb.getInt(8))  // ldr x16, [pc, #-8]
        assertEquals(0xD61F0200.toInt(), stubsBb.getInt(12)) // br x16
    }

    @Test
    fun `ota payload extractor decodes CrAU v2 REPLACE_XZ REPLACE and ZERO from stored OTA ZIP`() = runTest {
        fun varint(v: Long): ByteArray {
            val out = ByteArrayOutputStream()
            var n = v
            while (true) {
                if ((n and 0x7FL.inv()) == 0L) {
                    out.write(n.toInt())
                    break
                } else {
                    out.write(((n.toInt() and 0x7F) or 0x80))
                    n = n ushr 7
                }
            }
            return out.toByteArray()
        }
        fun fieldVarint(fn: Int, v: Long): ByteArray = varint(((fn shl 3) or 0).toLong()) + varint(v)
        fun fieldBytes(fn: Int, data: ByteArray): ByteArray = varint(((fn shl 3) or 2).toLong()) + varint(data.size.toLong()) + data

        val blockSize = 4096
        val block0 = ByteArray(blockSize) { 0x41 } // 'A' via XZ
        val block1 = ByteArray(blockSize) { 0x00 } // ZERO
        val block2 = ByteArray(blockSize) { 0x42 } // 'B' via REPLACE

        val xzBytes = ByteArrayOutputStream().use { bos ->
            org.tukaani.xz.XZOutputStream(bos, org.tukaani.xz.LZMA2Options(1)).use { it.write(block0) }
            bos.toByteArray()
        }
        val op0 = fieldVarint(1, 8) + fieldVarint(2, 0) + fieldVarint(3, xzBytes.size.toLong()) +
            fieldBytes(6, fieldVarint(1, 0) + fieldVarint(2, 1))
        val op1 = fieldVarint(1, 6) +
            fieldBytes(6, fieldVarint(1, 1) + fieldVarint(2, 1))
        val op2 = fieldVarint(1, 0) + fieldVarint(2, xzBytes.size.toLong()) + fieldVarint(3, block2.size.toLong()) +
            fieldBytes(6, fieldVarint(1, 2) + fieldVarint(2, 1))

        val partInfo = fieldVarint(1, (3L * blockSize))
        val partUpdate = fieldBytes(1, "system".toByteArray()) +
            fieldBytes(7, partInfo) +
            fieldBytes(8, op0) + fieldBytes(8, op1) + fieldBytes(8, op2)
        val manifestBytes = fieldVarint(3, blockSize.toLong()) + fieldBytes(13, partUpdate)

        val payloadBytes = ByteArrayOutputStream().apply {
            val dos = DataOutputStream(this)
            dos.writeBytes("CrAU")
            dos.writeLong(2L)
            dos.writeLong(manifestBytes.size.toLong())
            dos.writeInt(0)
            dos.write(manifestBytes)
            dos.write(xzBytes)
            dos.write(block2)
        }.toByteArray()

        val zipFile = File(tempFolder.newFolder("ota_extract"), "test_ota.zip")
        java.util.zip.ZipOutputStream(zipFile.outputStream()).use { zos ->
            val crc = java.util.zip.CRC32().apply { update(payloadBytes) }
            val entry = java.util.zip.ZipEntry("payload.bin").apply {
                method = java.util.zip.ZipEntry.STORED
                size = payloadBytes.size.toLong()
                compressedSize = payloadBytes.size.toLong()
                this.crc = crc.value
            }
            zos.putNextEntry(entry)
            zos.write(payloadBytes)
            zos.closeEntry()
        }

        val manifest = OtaPayloadExtractor.parseManifest(zipFile)
        assertEquals(blockSize, manifest.blockSize)
        assertEquals(1, manifest.partitions.size)
        assertEquals("system", manifest.partitions[0].name)

        val outImg = File(tempFolder.newFolder("out_img"), "system.img")
        OtaPayloadExtractor.extractPartitionImage(zipFile, manifest, manifest.partitions[0], outImg)
        val result = outImg.readBytes()
        assertEquals(3 * blockSize, result.size)
        assertEquals(0x41.toByte(), result[0])
        assertEquals(0x41.toByte(), result[blockSize - 1])
        assertEquals(0x00.toByte(), result[blockSize])
        assertEquals(0x42.toByte(), result[2 * blockSize])
        assertEquals(0x42.toByte(), result[3 * blockSize - 1])

        // Also verify FileChannel-backed RandomAccessSource (used for SAF content:// ParcelFileDescriptor)
        val chanOutImg = File(tempFolder.newFolder("out_img_chan"), "system.img")
        java.io.FileInputStream(zipFile).use { fis ->
            OtaPayloadExtractor.ChannelRandomAccessSource(zipFile.name, fis.channel).use { src ->
                val chanManifest = OtaPayloadExtractor.parseManifest(src)
                assertEquals(blockSize, chanManifest.blockSize)
                assertEquals(1, chanManifest.partitions.size)
                OtaPayloadExtractor.extractPartitionImage(src, chanManifest, chanManifest.partitions[0], chanOutImg)
            }
        }
        assertTrue("Expected identical partition output from ChannelRandomAccessSource", result.contentEquals(chanOutImg.readBytes()))
    }

    @Test
    fun `container manager preserves imported SAF content uri in firmwareFilePath`() = runTest {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        val mgr = com.example.core.ContainerManager(context)
        val uri = android.net.Uri.parse("content://com.android.providers.downloads.documents/document/42")
        val ota = com.example.core.OtaInspectionResult(
            fileName = "CPH2659_17.0.1.200_EX01_.zip",
            fileSizeBytes = 8996663418L,
            formatLabel = "Android OTA ZIP (CrAU v2)",
            payloadFormatVersion = 2L,
            partitions = listOf("system", "vendor"),
            isColorOsLikely = true
        )
        val c = mgr.createContainer(
            name = "CPH2659_17.0.1.200_EX01_",
            profile = "ColorOS 17 OTA",
            otaResult = ota,
            firmwareUri = uri
        )
        assertEquals(uri.toString(), c.firmwareFilePath)
        assertEquals("CPH2659_17.0.1.200_EX01_.zip", c.firmwareSource)
    }
}
