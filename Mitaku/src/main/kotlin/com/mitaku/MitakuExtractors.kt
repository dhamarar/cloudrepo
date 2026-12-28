package com.mitaku

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class BysePowChallenge(
    @JsonProperty("pow_nonce") val powNonce: String,
    @JsonProperty("pow_difficulty") val powDifficulty: Int,
    @JsonProperty("pow_token") val powToken: String,
    @JsonProperty("algorithm") val algorithm: String? = null
)

data class ByseVerifyResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("reason") val reason: String? = null
)

data class BysePlaybackData(
    @JsonProperty("algorithm") val algorithm: String? = null,
    @JsonProperty("iv") val iv: String? = null,
    @JsonProperty("payload") val payload: String? = null,
    @JsonProperty("key_parts") val keyParts: List<String>? = null,
    @JsonProperty("version") val version: String? = null
)

data class BysePlaybackResponse(
    @JsonProperty("playback") val playback: BysePlaybackData? = null
)

data class ByseAccessChallengeResponse(
    @JsonProperty("challenge_id") val challengeId: String? = null,
    @JsonProperty("nonce") val nonce: String? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

data class ByseAccessAttestResponse(
    @JsonProperty("viewer_id") val viewerId: String? = null,
    @JsonProperty("device_id") val deviceId: String? = null,
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("confidence") val confidence: Double? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

private data class ByseCachedAttestation(
    val viewerId: String,
    val deviceId: String,
    val token: String,
    val confidence: Double,
    val expiryMs: Long,
    val cookieHeader: String
) {
    fun toFingerprintMap(): Map<String, Any> = mapOf(
        "token" to token,
        "viewer_id" to viewerId,
        "device_id" to deviceId,
        "confidence" to confidence
    )
}

/**
 * Extractor untuk Byse Platform (bysesayeveum.com, bxpway.org, bysedikamoum.com, ystream.id).
 * Mendukung solver PoW native, endpoint `/embed/playback` maupun `/playback`,
 * dekripsi AES-256-GCM, serta deduplikasi URL master `.m3u8`.
 */
open class ByseSayeveumExtractor : ExtractorApi() {
    override val name = "Byse"
    override val mainUrl = "https://bysesayeveum.com"
    override val requiresReferer = true

    companion object {
        private const val TAG = "ByseExtractor"
        private const val TIMEOUT_SECONDS = 25L
        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val ORIGIN_REGEX = Regex("""^(https?://[^/]+)""")
        private val CODE_REGEX = Regex("""/(?:e|v|d|download|8t7|0z4g0)/([a-zA-Z0-9]+)""")
        private val GENERIC_LAST_SEG_REGEX = Regex("""/([a-zA-Z0-9]{8,16})(?:[?#].*)?$""")
        private val KNOWN_HOSTS = listOf(
            "bysesayeveum.com",
            "bysedikamoum.com",
            "bxpway.org",
            "ystream.id"
        )

        private const val BE = 512
        private const val LT = BE - 1
        private const val DR = 2
        private const val LR = 2654435761L.toInt()
        private const val HR = 2246822519L.toInt()
        private const val INIT_0 = 1779033703L.toInt()
        private const val INIT_1 = 3144134277L.toInt()
        private const val INIT_2 = 1013904242L.toInt()
        private const val INIT_3 = 2773480762L.toInt()
        private const val MAX_POW_ITERATIONS = 5_000_000

        fun looksLikeEmbedPath(url: String): Boolean {
            return CODE_REGEX.containsMatchIn(url)
        }

        private fun rotl(t: Int, e: Int): Int = (t shl e) or (t ushr (32 - e))

        private fun ye(t: IntArray) {
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 16)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 12)
            t[0] = t[0] + t[1]
            t[3] = rotl(t[3] xor t[0], 8)
            t[2] = t[2] + t[3]
            t[1] = rotl(t[1] xor t[2], 7)
        }

        private fun grInto(t: ByteArray, len: Int, e: IntArray, r: IntArray, n: IntArray) {
            e[0] = INIT_0
            e[1] = INIT_1
            e[2] = INIT_2
            e[3] = INIT_3

            for (i in 0 until len) {
                e[0] = e[0] + (t[i].toInt() and 0xFF)
                e[0] = rotl(e[0], 7)
                ye(e)
            }
            for (i in 0 until 8) ye(e)
            for (i in 0 until BE) {
                ye(e)
                r[i] = e[0] xor e[2]
            }
            for (i in 0 until DR) {
                for (s in 0 until BE) {
                    val a = r[s] and LT
                    var c = r[s] + r[a]
                    c = rotl(c, 13)
                    c = c xor (r[(s + 1) and LT] * LR)
                    r[s] = c
                    e[0] = e[0] xor c
                    ye(e)
                }
            }
            val o = BE / 8
            for (i in 0 until 8) {
                ye(e)
                var s = e[0]
                val a = i * o
                for (c in 0 until o) {
                    val d = r[a + c]
                    s += d
                    s = rotl(s, 5)
                    s = s xor (d * HR)
                }
                n[i] = s xor e[2]
            }
        }

        private fun wr(t: IntArray): Int {
            var count = 0
            for (n in t) {
                if (n == 0) {
                    count += 32
                    continue
                }
                return count + Integer.numberOfLeadingZeros(n)
            }
            return count
        }

        private fun writeAsciiInt(buf: ByteArray, offset: Int, value: Int): Int {
            if (value == 0) {
                buf[offset] = '0'.code.toByte()
                return offset + 1
            }
            var v = value
            var pos = offset
            var start = offset
            while (v > 0) {
                buf[pos++] = ('0'.code + (v % 10)).toByte()
                v /= 10
            }
            var end = pos - 1
            while (start < end) {
                val tmp = buf[start]
                buf[start] = buf[end]
                buf[end] = tmp
                start++
                end--
            }
            return pos
        }

        fun solvePow(nonce: String, difficulty: Int): String {
            if (difficulty <= 0) return "0"
            val prefixBytes = "$nonce:".toByteArray(Charsets.ISO_8859_1)
            val buf = ByteArray(prefixBytes.size + 12)
            System.arraycopy(prefixBytes, 0, buf, 0, prefixBytes.size)

            val e = IntArray(4)
            val r = IntArray(BE)
            val n = IntArray(8)

            var s = 0
            while (s <= MAX_POW_ITERATIONS) {
                val len = writeAsciiInt(buf, prefixBytes.size, s)
                grInto(buf, len, e, r, n)
                if (wr(n) >= difficulty) return s.toString()
                s++
            }
            return s.toString()
        }

        private fun base64UrlDecode(str: String): ByteArray {
            var normalized = str.replace('-', '+').replace('_', '/')
            val remainder = normalized.length % 4
            if (remainder > 0) normalized += "=".repeat(4 - remainder)
            return Base64.decode(normalized, Base64.DEFAULT)
        }

        private fun getKeyParts(keyParts: List<String>?, version: String?): List<String> {
            val parts = keyParts ?: return emptyList()
            val ver = version?.trim().orEmpty().toIntOrNull()
            if (ver == null || ver !in 1..20) return parts
            val a = ver
            val i = 31 - ver
            if (a < 1 || i < 1 || a > parts.size || i > parts.size) return parts
            val selected = listOfNotNull(
                parts.getOrNull(a - 1)?.takeIf { it.isNotEmpty() },
                parts.getOrNull(i - 1)?.takeIf { it.isNotEmpty() }
            )
            return if (selected.isNotEmpty()) selected else parts
        }

        fun decryptPlayback(playback: BysePlaybackData): String? = runCatching {
            val keyParts = getKeyParts(playback.keyParts, playback.version)
            val decodedParts = keyParts.map { base64UrlDecode(it) }
            val keyBytes = ByteArray(decodedParts.sumOf { it.size })
            var offset = 0
            for (part in decodedParts) {
                System.arraycopy(part, 0, keyBytes, offset, part.size)
                offset += part.size
            }
            val ivBytes = base64UrlDecode(playback.iv ?: return null)
            val cipherWithTag = base64UrlDecode(playback.payload ?: return null)

            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, ivBytes))
            String(cipher.doFinal(cipherWithTag), Charsets.UTF_8)
        }.getOrNull()

        private const val ATTESTATION_REFRESH_MARGIN_MS = 30_000L
        private const val DEFAULT_ATTESTATION_TTL_MS = 5 * 60_000L
        private val attestationCache = ConcurrentHashMap<String, ByseCachedAttestation>()

        private fun base64UrlEncode(bytes: ByteArray): String {
            return Base64.encodeToString(
                bytes,
                Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
            )
        }

        private fun sha256Base64Url(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(input.toByteArray(Charsets.UTF_8))
            return base64UrlEncode(digest)
        }

        private fun bigIntToFixedBytes(value: BigInteger, length: Int = 32): ByteArray {
            val raw = value.toByteArray()
            val out = ByteArray(length)
            if (raw.size == length) {
                System.arraycopy(raw, 0, out, 0, length)
            } else if (raw.size > length) {
                System.arraycopy(raw, raw.size - length, out, 0, length)
            } else {
                System.arraycopy(raw, 0, out, length - raw.size, raw.size)
            }
            return out
        }

        private fun derToP1363(der: ByteArray, componentLength: Int = 32): ByteArray? {
            if (der.size < 8 || der[0].toInt() != 0x30) return null
            var idx = 1
            var seqLen = der[idx++].toInt() and 0xFF
            if ((seqLen and 0x80) != 0) {
                val lenBytes = seqLen and 0x7F
                if (lenBytes <= 0 || idx + lenBytes > der.size) return null
                seqLen = 0
                repeat(lenBytes) {
                    seqLen = (seqLen shl 8) or (der[idx++].toInt() and 0xFF)
                }
            }
            if (idx >= der.size || der[idx++].toInt() != 0x02) return null
            val rLen = der[idx++].toInt() and 0xFF
            if (rLen <= 0 || idx + rLen > der.size) return null
            val rStart = idx
            idx += rLen

            if (idx >= der.size || der[idx++].toInt() != 0x02) return null
            val sLen = der[idx++].toInt() and 0xFF
            if (sLen <= 0 || idx + sLen > der.size) return null
            val sStart = idx

            val out = ByteArray(componentLength * 2)
            copyIntComponent(der, rStart, rLen, out, 0, componentLength)
            copyIntComponent(der, sStart, sLen, out, componentLength, componentLength)
            return out
        }

        private fun copyIntComponent(
            src: ByteArray,
            offset: Int,
            len: Int,
            dst: ByteArray,
            dstOffset: Int,
            componentLength: Int
        ) {
            var start = offset
            var length = len
            while (length > componentLength && src[start].toInt() == 0) {
                start++
                length--
            }
            val copyLen = minOf(length, componentLength)
            val srcPos = start + (length - copyLen)
            val dstPos = dstOffset + (componentLength - copyLen)
            System.arraycopy(src, srcPos, dst, dstPos, copyLen)
        }

        private fun parseExpiryMs(expiresAt: String?): Long {
            val fallback = System.currentTimeMillis() + DEFAULT_ATTESTATION_TTL_MS
            val raw = expiresAt?.trim()?.takeIf { it.isNotEmpty() } ?: return fallback
            val normalized = raw.replace(Regex("""\.\d+(?=Z$|[+-])"""), "")
            return runCatching {
                val pattern = if (normalized.endsWith("Z")) {
                    "yyyy-MM-dd'T'HH:mm:ss'Z'"
                } else {
                    "yyyy-MM-dd'T'HH:mm:ssXXX"
                }
                val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                sdf.parse(normalized)?.time ?: fallback
            }.getOrDefault(fallback)
        }

        private fun buildBrowserApiHeaders(embedOrigin: String, refererUrl: String): Map<String, String> = mapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Accept" to "*/*",
            "Accept-Language" to "en-US,en;q=0.9",
            "Origin" to embedOrigin,
            "Referer" to refererUrl,
            "Content-Type" to "application/json",
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "cors",
            "Sec-Fetch-Site" to "same-origin"
        )
    }

    private suspend fun getAttestation(
        embedOrigin: String,
        refererUrl: String,
        forceRefresh: Boolean = false
    ): ByseCachedAttestation? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            attestationCache[embedOrigin]?.let { cached ->
                if (cached.expiryMs - ATTESTATION_REFRESH_MARGIN_MS > now) {
                    return cached
                }
            }
        }

        val headers = buildBrowserApiHeaders(embedOrigin, refererUrl)
        return runCatching {
            val challengeRes = app.post(
                "$embedOrigin/api/videos/access/challenge",
                json = emptyMap<String, String>(),
                headers = headers,
                timeout = TIMEOUT_SECONDS
            )
            if (challengeRes.code !in 200..299) {
                Log.w(TAG, "Access challenge failed (${challengeRes.code}) for $embedOrigin")
                return null
            }
            val challenge = challengeRes.parsedSafe<ByseAccessChallengeResponse>() ?: return null
            val challengeId = challenge.challengeId?.takeIf { it.isNotBlank() } ?: return null
            val nonce = challenge.nonce?.takeIf { it.isNotBlank() } ?: return null

            val keyPair = KeyPairGenerator.getInstance("EC").apply {
                initialize(ECGenParameterSpec("secp256r1"))
            }.generateKeyPair()
            val ecPub = keyPair.public as ECPublicKey
            val pubJwk = mapOf(
                "kty" to "EC",
                "crv" to "P-256",
                "x" to base64UrlEncode(bigIntToFixedBytes(ecPub.w.affineX, 32)),
                "y" to base64UrlEncode(bigIntToFixedBytes(ecPub.w.affineY, 32))
            )

            val derSig = Signature.getInstance("SHA256withECDSA").run {
                initSign(keyPair.private)
                update(nonce.toByteArray(Charsets.UTF_8))
                sign()
            }
            val rawSig = derToP1363(derSig, 32) ?: return null

            val clientPayload = mapOf(
                "user_agent" to DESKTOP_USER_AGENT,
                "pixel_ratio" to 1,
                "screen_width" to 1920,
                "screen_height" to 1080,
                "color_depth" to 24,
                "languages" to listOf("en-US", "en"),
                "timezone" to "Asia/Jakarta",
                "hardware_concurrency" to 8,
                "device_memory" to 8,
                "touch_points" to 0,
                "webgl_vendor" to "Google Inc. (Intel)",
                "webgl_renderer" to "ANGLE (Intel, Intel(R) UHD Graphics Direct3D11 vs_5_0 ps_5_0, D3D11)",
                "canvas_hash" to sha256Base64Url("byse-canvas"),
                "audio_hash" to sha256Base64Url("byse-audio"),
                "webgl_params_hash" to sha256Base64Url("byse-webgl"),
                "fonts_hash" to sha256Base64Url("Arial,Segoe UI,Tahoma,Times New Roman,Verdana"),
                "codecs_hash" to sha256Base64Url("byse-codecs"),
                "media_devices" to "ai1ao1vi1",
                "pointer_type" to "fine,hover",
                "extra" to mapOf(
                    "vendor" to "Google Inc.",
                    "appVersion" to DESKTOP_USER_AGENT.removePrefix("Mozilla/")
                ),
                "environment" to mapOf(
                    "wd" to "false",
                    "gl" to 0,
                    "pt" to 0,
                    "pf" to "Win32",
                    "ow" to 1920,
                    "oh" to 1080,
                    "av" to true,
                    "sc" to true,
                    "wk" to mapOf(
                        "ua" to DESKTOP_USER_AGENT,
                        "pf" to "Win32"
                    )
                )
            )

            val attestPayload = mapOf(
                "viewer_id" to "",
                "device_id" to "",
                "challenge_id" to challengeId,
                "nonce" to nonce,
                "signature" to base64UrlEncode(rawSig),
                "public_key" to pubJwk,
                "client" to clientPayload,
                "storage" to emptyMap<String, Any>(),
                "attributes" to mapOf("entropy" to "high")
            )

            val attestRes = app.post(
                "$embedOrigin/api/videos/access/attest",
                json = attestPayload,
                headers = headers,
                timeout = TIMEOUT_SECONDS
            )
            if (attestRes.code !in 200..299) {
                Log.w(TAG, "Access attest failed (${attestRes.code}) for $embedOrigin")
                return null
            }
            val parsed = attestRes.parsedSafe<ByseAccessAttestResponse>() ?: return null
            val token = parsed.token?.takeIf { it.isNotBlank() } ?: return null
            val cookieHeader = attestRes.cookies.entries
                .joinToString("; ") { "${it.key}=${it.value}" }

            ByseCachedAttestation(
                viewerId = parsed.viewerId.orEmpty(),
                deviceId = parsed.deviceId.orEmpty(),
                token = token,
                confidence = parsed.confidence ?: 0.0,
                expiryMs = parseExpiryMs(parsed.expiresAt),
                cookieHeader = cookieHeader
            ).also { attestationCache[embedOrigin] = it }
        }.onFailure { e ->
            Log.e(TAG, "Device attestation error for $embedOrigin: ${e.message}")
        }.getOrNull()
    }

    private suspend fun requestPlayback(
        embedOrigin: String,
        code: String,
        parentOrigin: String,
        refererUrl: String,
        attestation: ByseCachedAttestation,
        useEmbedEndpoint: Boolean
    ): Pair<Int, BysePlaybackData?> {
        val prefix = if (useEmbedEndpoint) "embed/" else ""
        val extraHeaders = buildMap {
            if (attestation.cookieHeader.isNotBlank()) {
                put("Cookie", attestation.cookieHeader)
            }
            if (useEmbedEndpoint) {
                val parentHost = parentOrigin.removePrefix("https://").removePrefix("http://")
                put("X-Embed-Origin", parentHost)
                put("X-Embed-Parent", "$parentOrigin/")
            }
        }
        val apiHeaders = buildBrowserApiHeaders(embedOrigin, refererUrl) + extraHeaders
        val fp = attestation.toFingerprintMap()

        val capRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}captcha",
            json = mapOf("fingerprint" to fp),
            headers = apiHeaders,
            timeout = TIMEOUT_SECONDS
        )
        if (capRes.code !in 200..299) {
            Log.w(TAG, "Captcha failed (${capRes.code}) for $embedOrigin/$code (${prefix}captcha)")
            return capRes.code to null
        }
        val challenge = capRes.parsedSafe<BysePowChallenge>() ?: return capRes.code to null

        val solution = solvePow(challenge.powNonce, challenge.powDifficulty)
        val verifyRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}captcha/verify",
            json = mapOf(
                "pow_token" to challenge.powToken,
                "solution" to solution,
                "fingerprint" to fp
            ),
            headers = apiHeaders,
            timeout = TIMEOUT_SECONDS
        )
        if (verifyRes.code !in 200..299) {
            Log.w(TAG, "Captcha verify failed (${verifyRes.code}) for $embedOrigin/$code")
            return verifyRes.code to null
        }
        val captchaToken = verifyRes.parsedSafe<ByseVerifyResponse>()?.token
            ?.takeIf { it.isNotBlank() }
            ?: return verifyRes.code to null

        val playRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}playback",
            json = mapOf("fingerprint" to fp),
            headers = apiHeaders + mapOf("X-Captcha-Token" to captchaToken),
            timeout = TIMEOUT_SECONDS
        )
        if (playRes.code !in 200..299) {
            Log.w(TAG, "Playback failed (${playRes.code}) for $embedOrigin/$code (${prefix}playback)")
            return playRes.code to null
        }
        return playRes.code to playRes.parsedSafe<BysePlaybackResponse>()?.playback
    }

    fun matchesHost(lowerUrl: String): Boolean {
        return KNOWN_HOSTS.any { lowerUrl.contains(it) }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractByse(url, referer ?: "https://mitaku.net/", callback)
    }

    suspend fun extractByse(
        url: String,
        parentReferer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = url.trim()
        val embedOrigin = ORIGIN_REGEX.find(cleanUrl)?.groupValues?.get(1) ?: mainUrl
        val code = CODE_REGEX.find(cleanUrl)?.groupValues?.get(1)
            ?: GENERIC_LAST_SEG_REGEX.find(cleanUrl)?.groupValues?.get(1)
            ?: return false

        val parentOrigin = ORIGIN_REGEX.find(parentReferer)?.groupValues?.get(1) ?: "https://mitaku.net"
        val embedReferer = if (cleanUrl.startsWith(embedOrigin)) cleanUrl else "$embedOrigin/e/$code/"

        return runCatching {
            var attestation = getAttestation(embedOrigin, embedReferer) ?: return@runCatching false

            var (status, playback) = requestPlayback(
                embedOrigin = embedOrigin,
                code = code,
                parentOrigin = parentOrigin,
                refererUrl = embedReferer,
                attestation = attestation,
                useEmbedEndpoint = true
            )

            // Coba ulang dengan attestasi baru jika token cache ditolak server
            if (playback == null && (status == 401 || status == 403)) {
                attestationCache.remove(embedOrigin)
                attestation = getAttestation(embedOrigin, embedReferer, forceRefresh = true)
                    ?: return@runCatching false
                val retryResult = requestPlayback(
                    embedOrigin = embedOrigin,
                    code = code,
                    parentOrigin = parentOrigin,
                    refererUrl = embedReferer,
                    attestation = attestation,
                    useEmbedEndpoint = true
                )
                status = retryResult.first
                playback = retryResult.second
            }

            // Cadangan ke endpoint non-embed jika endpoint embed gagal
            if (playback == null) {
                playback = requestPlayback(
                    embedOrigin = embedOrigin,
                    code = code,
                    parentOrigin = parentOrigin,
                    refererUrl = "$embedOrigin/v/$code",
                    attestation = attestation,
                    useEmbedEndpoint = false
                ).second
            }

            val decryptedJson = playback?.let { decryptPlayback(it) } ?: return@runCatching false
            val sources = JSONObject(decryptedJson).optJSONArray("sources") ?: return@runCatching false

            // Deduplikasi URL master.m3u8 agar tidak menghasilkan entri kualitas ganda
            val uniqueSources = LinkedHashMap<String, Pair<String, Int>>()
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val streamUrl = s.optString("url").trim()
                if (streamUrl.isNotBlank() && !uniqueSources.containsKey(streamUrl)) {
                    val label = s.optString("label")
                    val height = s.optInt("height")
                    uniqueSources[streamUrl] = label to height
                }
            }

            if (uniqueSources.isEmpty()) return@runCatching false

            // SprintCDN (r66nv9ed.com) mewajibkan Desktop UA (mengembalikan 404 pada Mobile UA)
            val streamHeaders = mapOf(
                "User-Agent" to DESKTOP_USER_AGENT,
                "Origin" to embedOrigin,
                "Referer" to "$embedOrigin/"
            )

            var emitted = false
            for ((streamUrl, meta) in uniqueSources) {
                val proxyEmitted = emitProxiedVariants(
                    masterUrl = streamUrl,
                    fallbackMeta = meta,
                    embedOrigin = embedOrigin,
                    streamHeaders = streamHeaders,
                    callback = callback
                )
                if (proxyEmitted) {
                    emitted = true
                    continue
                }

                val generated = runCatching {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = streamUrl,
                        referer = "$embedOrigin/",
                        headers = streamHeaders
                    )
                }.getOrDefault(emptyList())

                if (generated.isNotEmpty()) {
                    generated.forEach(callback)
                    emitted = true
                } else {
                    val (label, height) = meta
                    val qualityVal = getQualityFromName(label)
                        .takeIf { it != Qualities.Unknown.value }
                        ?: height.takeIf { it > 0 }
                        ?: Qualities.Unknown.value
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$embedOrigin/"
                            this.headers = streamHeaders
                            this.quality = qualityVal
                        }
                    )
                    emitted = true
                }
            }
            emitted
        }.onFailure { e ->
            Log.e(TAG, "Ekstraksi Byse gagal untuk $cleanUrl: ${e.message}")
        }.getOrDefault(false)
    }

    private suspend fun emitProxiedVariants(
        masterUrl: String,
        fallbackMeta: Pair<String, Int>,
        embedOrigin: String,
        streamHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val masterText = runCatching {
            app.get(
                url = masterUrl,
                referer = "$embedOrigin/",
                headers = streamHeaders,
                timeout = TIMEOUT_SECONDS
            ).text
        }.getOrNull()?.takeIf { it.contains("#EXTM3U") } ?: return false

        val base = java.net.URL(masterUrl)
        val lines = masterText.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val resRegex = Regex("""RESOLUTION=\d+x(\d+)""", RegexOption.IGNORE_CASE)

        val variants = mutableListOf<Pair<Int, String>>()
        var pendingHeight: Int? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                pendingHeight = resRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()
                    ?: Qualities.Unknown.value
            } else if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-I-FRAME-STREAM-INF:", ignoreCase = true)) {
                    pendingHeight = null
                }
            } else if (pendingHeight != null) {
                val resolved = runCatching { java.net.URL(base, line).toString() }.getOrDefault(line)
                variants.add(pendingHeight to resolved)
                pendingHeight = null
            }
        }

        if (variants.isEmpty()) {
            // Playlist langsung (bukan master) -> proksikan langsung jika berisi segmen
            if (!masterText.contains("#EXTINF:", ignoreCase = true)) return false
            val proxyUrl = MitakuByseProxy.registerVariant(masterUrl, streamHeaders) ?: return false
            val (label, height) = fallbackMeta
            val q = getQualityFromName(label).takeIf { it != Qualities.Unknown.value }
                ?: height.takeIf { it > 0 }
                ?: Qualities.Unknown.value
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = q
                }
            )
            return true
        }

        var any = false
        for ((height, variantUrl) in variants.distinctBy { it.second }) {
            val proxyUrl = MitakuByseProxy.registerVariant(variantUrl, streamHeaders) ?: continue
            val qualityVal = if (height > 0) height else Qualities.Unknown.value
            callback(
                newExtractorLink(
                    source = name,
                    name = name,
                    url = proxyUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = qualityVal
                }
            )
            any = true
        }
        return any
    }
}

class ByseBxpwayExtractor : ByseSayeveumExtractor() {
    override val name = "Byse"
    override val mainUrl = "https://bxpway.org"
}
