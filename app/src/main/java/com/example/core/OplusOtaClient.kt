package com.example.core

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Native Kotlin client for official OPLUS (OPPO / ColorOS 17) `/update/v5` OTA gateways
 * (`component-ota-cn.allawntech.com` and `component-ota-{eu,in,sg}.allawnos.com`)
 * and `/downloadCheck` signed CDN redirect resolution (`allawnfs.com`).
 *
 * Implements the verified OPLUS v5 protocol:
 *  - Random 32-byte AES-256-CTR session key + 16-byte IV encrypting the JSON body
 *  - Base64(aesKey) wrapped via `RSA/ECB/OAEPWithSHA-1AndMGF1Padding` with the regional
 *    OPLUS gateway public key into `protectedKey` (`SCENE_1`, nanosecond `version`)
 *  - `/downloadCheck` redirect resolution with `userId: oplus-ota|16002018` + `okhttp/3.12.12`
 */
object OplusOtaClient {

    const val OPLUS_USER_AGENT = "okhttp/3.12.12"
    const val OPLUS_DOWNLOAD_USER_ID = "oplus-ota|16002018"

    /**
     * Live-verified ColorOS 17 (Android 17) Mali / Dimensity OPPO flagship presets
     * matching Pixel 9 Pro's ARM64 + Mali GPU ecosystem.
     */
    val devicePresets: List<OplusDevicePreset> = listOf(
        OplusDevicePreset(
            id = "find_x8_pro_eu",
            displayName = "Find X8 Pro (EU)",
            socNote = "Dimensity 9400 • Mali-G925 • ColorOS 17",
            model = "CPH2659EEA",
            otaVersion = "CPH2659_11.F.01_0001_100001010000",
            region = OplusRegion.EU,
            nvCarrier = "01000100"
        ),
        OplusDevicePreset(
            id = "find_x8_sg",
            displayName = "Find X8 (Global)",
            socNote = "Dimensity 9400 • Mali-G925 • ColorOS 17",
            model = "CPH2651",
            otaVersion = "CPH2651_11.F.01_0001_100001010000",
            region = OplusRegion.SG,
            nvCarrier = "00110011"
        ),
        OplusDevicePreset(
            id = "find_x8_in",
            displayName = "Find X8 (India)",
            socNote = "Dimensity 9400 • Mali-G925 • ColorOS 17",
            model = "CPH2651IN",
            otaVersion = "CPH2651_11.F.01_0001_100001010000",
            region = OplusRegion.IN,
            nvCarrier = "00011011"
        ),
        OplusDevicePreset(
            id = "find_x8_cn",
            displayName = "Find X8 (CN)",
            socNote = "Dimensity 9400 • Mali-G925 • ColorOS 17",
            model = "PKB110",
            otaVersion = "PKB110_11.F.01_0001_100001010000",
            region = OplusRegion.CN,
            nvCarrier = "10010111"
        ),
        OplusDevicePreset(
            id = "find_x8_pro_cn",
            displayName = "Find X8 Pro (CN)",
            socNote = "Dimensity 9400 • Mali-G925 • ColorOS 17",
            model = "PKC110",
            otaVersion = "PKC110_11.F.01_0001_100001010000",
            region = OplusRegion.CN,
            nvCarrier = "10010111"
        ),
        OplusDevicePreset(
            id = "find_x9_cn",
            displayName = "Find X9 (CN)",
            socNote = "Dimensity 9500 • Mali-G1-Ultra • ColorOS 17",
            model = "PLG110",
            otaVersion = "PLG110_11.C.01_0001_100001010000",
            region = OplusRegion.CN,
            nvCarrier = "10010111"
        )
    )

    data class EncryptedEnvelope(
        val aesKey: ByteArray,
        val iv: ByteArray,
        val requestBodyJson: String,
        val protectedKeyHeader: String
    )

    fun buildRequestPayloadJson(timeMs: Long = System.currentTimeMillis()): String {
        return JSONObject().apply {
            put("mode", "0")
            put("time", timeMs)
            put("isRooted", "0")
            put("isLocked", true)
            put("type", "0")
            put("deviceId", "0".repeat(64))
            put("opex", JSONObject().put("check", true))
        }.toString()
    }

    /**
     * Encrypts [plainJson] using random AES-256-CTR + 16-byte IV and wraps `Base64(aesKey)`
     * using `RSA/ECB/OAEPWithSHA-1AndMGF1Padding` into OPLUS's `protectedKey` (`SCENE_1`) header.
     */
    fun buildEnvelope(
        plainJson: String,
        pubKeyB64: String,
        negotiationVersion: String,
        timeMs: Long = System.currentTimeMillis(),
        useNanoVersion: Boolean = true
    ): EncryptedEnvelope {
        val rng = SecureRandom()
        val key = ByteArray(32).also { rng.nextBytes(it) }
        val iv = ByteArray(16).also { rng.nextBytes(it) }

        val cipher = Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val encryptedBytes = cipher.doFinal(plainJson.toByteArray(Charsets.UTF_8))

        val innerParams = JSONObject().apply {
            put("cipher", base64Encode(encryptedBytes))
            put("iv", base64Encode(iv))
        }.toString()

        val keyBase64 = base64Encode(key)
        val cleanB64 = pubKeyB64
            .replace("-----BEGIN PUBLIC KEY-----", "")
            .replace("-----END PUBLIC KEY-----", "")
            .replace("\\s".toRegex(), "")
        val pubBytes = base64Decode(cleanB64)
        val pubKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(pubBytes))
        val rsaCipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-1AndMGF1Padding")
        rsaCipher.init(Cipher.ENCRYPT_MODE, pubKey)
        val protectedKeyB64 = base64Encode(rsaCipher.doFinal(keyBase64.toByteArray(Charsets.UTF_8)))

        val versionField = if (useNanoVersion) {
            ((timeMs + 24L * 3600_000L) * 1_000_000L).toString()
        } else {
            (timeMs + 24L * 3600_000L).toString()
        }

        val protectedHeader = JSONObject().put(
            "SCENE_1",
            JSONObject().apply {
                put("protectedKey", protectedKeyB64)
                put("version", versionField)
                put("negotiationVersion", negotiationVersion)
            }
        ).toString()

        return EncryptedEnvelope(
            aesKey = key,
            iv = iv,
            requestBodyJson = JSONObject().put("params", innerParams).toString(),
            protectedKeyHeader = protectedHeader
        )
    }

    /**
     * Queries the official OPLUS `/update/v5` regional gateway for the latest ColorOS 17 full OTA.
     */
    fun queryUpdate(
        model: String,
        otaVersion: String,
        region: OplusRegion,
        nvCarrier: String = region.nvCarrier,
        androidVersion: String = "Android 17",
        colorOsVersion: String = "ColorOS 17.0",
        requestMode: String = "manual",
        endpointOverride: String? = null
    ): OtaQueryResult {
        val endpoint = endpointOverride ?: "https://${region.host}/update/v5"
        return runCatching {
            val now = System.currentTimeMillis()
            val plainPayload = buildRequestPayloadJson(now)
            val envelope = buildEnvelope(
                plainJson = plainPayload,
                pubKeyB64 = region.pubKeyB64,
                negotiationVersion = region.negotiationVersion,
                timeMs = now,
                useNanoVersion = true
            )

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 20_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", OPLUS_USER_AGENT)
                setRequestProperty("language", region.language)
                setRequestProperty("androidVersion", androidVersion)
                setRequestProperty("colorOSVersion", colorOsVersion)
                setRequestProperty("romVersion", "unknown")
                setRequestProperty("otaVersion", otaVersion.trim())
                setRequestProperty("model", model.trim())
                setRequestProperty("mode", requestMode)
                setRequestProperty("nvCarrier", nvCarrier.trim().ifBlank { region.nvCarrier })
                setRequestProperty("infVersion", "1")
                setRequestProperty("version", "2")
                setRequestProperty("deviceId", "0".repeat(64))
                setRequestProperty("protectedKey", envelope.protectedKeyHeader)
            }

            conn.outputStream.use { os ->
                os.write(envelope.requestBodyJson.toByteArray(Charsets.UTF_8))
                os.flush()
            }

            val httpCode = conn.responseCode
            val stream = if (httpCode in 200..299) conn.inputStream else conn.errorStream
            val rawResponse = stream?.use { BufferedReader(InputStreamReader(it)).readText() }.orEmpty()
            conn.disconnect()

            if (httpCode !in 200..299) {
                return OtaQueryResult(
                    serverCode = httpCode,
                    endpointUsed = endpoint,
                    error = "OPLUS gateway returned HTTP $httpCode${if (rawResponse.isNotBlank()) ": ${rawResponse.take(160)}" else ""}"
                )
            }

            parseOtaResponseJson(
                rawJson = rawResponse,
                aesKey = envelope.aesKey,
                region = region,
                model = model,
                endpoint = endpoint
            )
        }.getOrElse { ex ->
            OtaQueryResult(
                endpointUsed = endpoint,
                error = ex.message ?: "Failed to reach OPLUS update gateway"
            )
        }
    }

    /**
     * Parses plaintext or AES-256-CTR encrypted OPLUS `/update/v5` JSON responses.
     */
    fun parseOtaResponseJson(
        rawJson: String,
        aesKey: ByteArray?,
        region: OplusRegion,
        model: String,
        endpoint: String
    ): OtaQueryResult {
        val root = JSONObject(rawJson)
        val respCode = root.optInt("responseCode", 200)
        val errMsg = root.optString("errMsg", "")

        if (respCode != 200 && respCode != 0) {
            return OtaQueryResult(
                serverCode = respCode,
                serverMessage = errMsg,
                endpointUsed = endpoint,
                error = "OPLUS responseCode=$respCode${if (errMsg.isNotBlank()) " ($errMsg)" else ""}"
            )
        }

        val bodyObj: JSONObject = when {
            root.has("body") && root.get("body") is JSONObject -> {
                val obj = root.getJSONObject("body")
                decryptIfCipherObject(obj, aesKey)
            }
            root.has("body") && root.get("body") is String -> {
                val bodyStr = root.getString("body")
                val bodyJson = JSONObject(bodyStr)
                decryptIfCipherObject(bodyJson, aesKey)
            }
            else -> root
        }

        val versionName = bodyObj.optString("realVersionName", "")
            .ifBlank { bodyObj.optString("versionName", "") }
        val realOtaVersion = bodyObj.optString("realOtaVersion", "")
            .ifBlank { bodyObj.optString("otaVersion", "") }
        val realAndroidVersion = bodyObj.optString("realAndroidVersion", "")
            .ifBlank { bodyObj.optString("androidVersion", "") }
        val realOsVersion = bodyObj.optString("realOsVersion", "")
            .ifBlank { bodyObj.optString("osVersion", "") }
        val securityPatch = bodyObj.optString("securityPatchVendor", "")
            .ifBlank { bodyObj.optString("securityPatch", "") }
        val changelogUrl = bodyObj.optJSONObject("description")?.optString("panelUrl", "") ?: ""

        val components = bodyObj.optJSONArray("components")
        var bestUrl = ""
        var bestSize = 0L
        var bestMd5 = ""
        var bestCompName = "full_ota"
        var bestCompVer = ""

        if (components != null) {
            for (i in 0 until components.length()) {
                val comp = components.optJSONObject(i) ?: continue
                val packets = comp.optJSONObject("componentPackets") ?: continue
                val url = packets.optString("manualUrl", "").ifBlank { packets.optString("url", "") }
                val size = packets.optString("size", "0").toLongOrNull() ?: packets.optLong("size", 0L)
                val md5 = packets.optString("md5", "")
                if (url.isNotBlank() && size >= bestSize) {
                    bestUrl = url
                    bestSize = size
                    bestMd5 = md5
                    bestCompName = comp.optString("componentName", "full_ota")
                    bestCompVer = comp.optString("componentVersion", "")
                }
            }
        }

        if (bestUrl.isBlank()) {
            return OtaQueryResult(
                serverCode = respCode,
                serverMessage = errMsg,
                endpointUsed = endpoint,
                error = "No update package matched model=$model on ${region.code} gateway. Try another preset or branch letter (A/C/F)."
            )
        }

        val resolvedVersion = versionName.ifBlank { realOtaVersion }.ifBlank { bestCompVer }
        val derivedFileName = deriveFileName(bestUrl, resolvedVersion.ifBlank { "${model}_coloros17" })
        return OtaQueryResult(
            pkg = ResolvedOtaPackage(
                versionName = resolvedVersion,
                realOtaVersion = realOtaVersion.ifBlank { bestCompVer },
                realAndroidVersion = realAndroidVersion.ifBlank { "Android 17" },
                realOsVersion = realOsVersion.ifBlank { "ColorOS 17" },
                securityPatch = securityPatch,
                downloadUrl = bestUrl,
                fileName = derivedFileName,
                sizeBytes = bestSize,
                md5 = bestMd5,
                componentName = bestCompName,
                region = region,
                model = model,
                changelogUrl = changelogUrl
            ),
            serverCode = respCode,
            serverMessage = "OK",
            endpointUsed = endpoint
        )
    }

    private fun decryptIfCipherObject(obj: JSONObject, aesKey: ByteArray?): JSONObject {
        if (obj.has("cipher") && obj.has("iv") && aesKey != null) {
            val cipherBytes = base64Decode(obj.getString("cipher"))
            val ivBytes = base64Decode(obj.getString("iv"))
            val dec = Cipher.getInstance("AES/CTR/NoPadding")
            dec.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(ivBytes))
            val decrypted = String(dec.doFinal(cipherBytes), Charsets.UTF_8)
            return JSONObject(decrypted)
        }
        return obj
    }

    /**
     * Resolves an OPLUS `/downloadCheck` URL (or any HTTP 301/302/307/308 redirect chain)
     * using `userId: oplus-ota|16002018` + `User-Agent: okhttp/3.12.12` on `/downloadCheck`
     * so OPPO's CDN issues a valid signed `allawnfs.com` `.zip` URL.
     */
    fun resolveDownloadUrl(rawUrl: String, maxRedirects: Int = 6): String {
        var current = rawUrl.trim()
        repeat(maxRedirects) {
            val isDownloadCheck = current.contains("/downloadCheck", ignoreCase = true)
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 15_000
                instanceFollowRedirects = false
                if (isDownloadCheck) {
                    setRequestProperty("User-Agent", OPLUS_USER_AGENT)
                    setRequestProperty("userId", OPLUS_DOWNLOAD_USER_ID)
                }
                setRequestProperty("Range", "bytes=0-0")
            }
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            conn.disconnect()
            if (code in listOf(301, 302, 303, 307, 308) && !location.isNullOrBlank()) {
                current = URL(URL(current), location).toString()
            } else {
                return current
            }
        }
        return current
    }

    fun deriveFileName(url: String, fallbackStem: String): String {
        val pathSegment = runCatching {
            URL(url).path.substringAfterLast('/').substringBefore('?')
        }.getOrDefault("")
        val clean = if (pathSegment.contains('.') &&
            !pathSegment.equals("downloadCheck", ignoreCase = true) &&
            pathSegment.length <= 120
        ) {
            pathSegment
        } else {
            "${fallbackStem.ifBlank { "coloros17_ota" }}.zip"
        }
        return clean.replace(Regex("[^A-Za-z0-9._-]"), "_")
    }

    private const val B64_TABLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    internal fun base64Encode(data: ByteArray): String {
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            val rem = data.size - i
            sb.append(B64_TABLE[(b0 ushr 2) and 0x3F])
            sb.append(B64_TABLE[((b0 and 0x03) shl 4) or ((b1 ushr 4) and 0x0F)])
            sb.append(if (rem > 1) B64_TABLE[((b1 and 0x0F) shl 2) or ((b2 ushr 6) and 0x03)] else '=')
            sb.append(if (rem > 2) B64_TABLE[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    internal fun base64Decode(input: String): ByteArray {
        val clean = input.filter { !it.isWhitespace() }
        if (clean.isEmpty()) return ByteArray(0)
        val out = ByteArray((clean.length * 3) / 4)
        var outIdx = 0
        var i = 0
        fun idx(c: Char): Int = when (c) {
            in 'A'..'Z' -> c.code - 'A'.code
            in 'a'..'z' -> c.code - 'a'.code + 26
            in '0'..'9' -> c.code - '0'.code + 52
            '+' -> 62
            '/' -> 63
            else -> -1
        }
        while (i + 3 < clean.length) {
            val c0 = idx(clean[i])
            val c1 = idx(clean[i + 1])
            val c2 = if (clean[i + 2] == '=') -2 else idx(clean[i + 2])
            val c3 = if (clean[i + 3] == '=') -2 else idx(clean[i + 3])
            if (c0 < 0 || c1 < 0) break
            out[outIdx++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (c2 >= 0) {
                out[outIdx++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
                if (c3 >= 0) {
                    out[outIdx++] = (((c2 and 0x03) shl 6) or c3).toByte()
                }
            }
            i += 4
        }
        return out.copyOf(outIdx)
    }
}
