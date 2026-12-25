package com.avtub

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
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

// Data classes untuk YStream API
data class PowChallenge(
    @JsonProperty("pow_nonce") val powNonce: String,
    @JsonProperty("pow_difficulty") val powDifficulty: Int,
    @JsonProperty("pow_token") val powToken: String,
    @JsonProperty("algorithm") val algorithm: String? = null
)

data class VerifyResponse(
    @JsonProperty("status") val status: String? = null,
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("reason") val reason: String? = null
)

data class PlaybackData(
    @JsonProperty("algorithm") val algorithm: String? = null,
    @JsonProperty("iv") val iv: String? = null,
    @JsonProperty("payload") val payload: String? = null,
    @JsonProperty("key_parts") val keyParts: List<String>? = null,
    @JsonProperty("version") val version: String? = null
)

data class PlaybackResponse(
    @JsonProperty("playback") val playback: PlaybackData? = null
)

data class AccessChallengeResponse(
    @JsonProperty("challenge_id") val challengeId: String? = null,
    @JsonProperty("nonce") val nonce: String? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

data class AccessAttestResponse(
    @JsonProperty("viewer_id") val viewerId: String? = null,
    @JsonProperty("device_id") val deviceId: String? = null,
    @JsonProperty("token") val token: String? = null,
    @JsonProperty("confidence") val confidence: Double? = null,
    @JsonProperty("expires_at") val expiresAt: String? = null
)

private data class CachedAttestation(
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

private const val EXTRACTOR_TIMEOUT_SECONDS = 25L
private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
private val ORIGIN_REGEX = Regex("""^(https?://[^/]+)""")

/**
 * Extractor untuk host Vidhide Clone (Morencius / VStream)
 */
open class MorenciusExtractor : ExtractorApi() {
    override val name = "Morencius"
    override val mainUrl = "https://morencius.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        val ref = referer ?: "https://avtub.cx/"
        val embedOrigin = ORIGIN_REGEX.find(cleanUrl)?.groupValues?.get(1) ?: mainUrl

        try {
            val res = app.get(
                cleanUrl,
                referer = ref,
                headers = mapOf("User-Agent" to DEFAULT_USER_AGENT),
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).text

            val unpacked = getAndUnpack(res)
            val scriptText = "$unpacked\n$res"

            val candidates = mutableListOf<String>()
            for (key in listOf("hls4", "hls3", "hls2", "file")) {
                Regex("""["']?$key["']?\s*:\s*["']([^"']+\.m3u8[^"']*)["']""")
                    .findAll(scriptText)
                    .forEach { m -> candidates.add(m.groupValues[1]) }
            }
            Regex("""["']((?:https?:)?//[^"']+\.m3u8[^"']*|/stream/[^"']+\.m3u8[^"']*)["']""")
                .findAll(scriptText)
                .forEach { m -> candidates.add(m.groupValues[1]) }

            val resolvedUrls = candidates.mapNotNull { raw ->
                val trimmed = raw.trim().replace("\\/", "/")
                when {
                    trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                    trimmed.startsWith("//") -> "https:$trimmed"
                    trimmed.startsWith("/") -> "$embedOrigin$trimmed"
                    else -> null
                }
            }.distinct()

            for (m3u8Url in resolvedUrls) {
                val streamHeaders = mapOf(
                    "User-Agent" to DEFAULT_USER_AGENT,
                    "Origin" to embedOrigin,
                    "Referer" to "$embedOrigin/"
                )
                val playlistRes = runCatching {
                    app.get(
                        m3u8Url,
                        referer = "$embedOrigin/",
                        headers = streamHeaders,
                        timeout = EXTRACTOR_TIMEOUT_SECONDS
                    )
                }.getOrNull() ?: continue

                if (playlistRes.code in 200..299 && playlistRes.text.contains("#EXTM3U")) {
                    val links = runCatching {
                        M3u8Helper.generateM3u8(
                            source = name,
                            streamUrl = m3u8Url,
                            referer = "$embedOrigin/",
                            headers = streamHeaders
                        )
                    }.getOrDefault(emptyList())
                    if (links.isNotEmpty()) {
                        links.forEach(callback)
                    } else {
                        callback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = m3u8Url,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = "$embedOrigin/"
                                this.headers = streamHeaders
                                this.quality = Qualities.Unknown.value
                            }
                        )
                    }
                    return
                }
            }
        } catch (e: Exception) {
            Log.e("MorenciusExtractor", "Failed for $cleanUrl: ${e.message}")
        }
    }
}

class VStreamExtractor : MorenciusExtractor() {
    override val name = "VStream"
    override val mainUrl = "https://vstream.id"
}

/**
 * Extractor untuk host Vidara (vidara.to / vidara.so / bnvcq8s.com)
 */
open class VidaraExtractor : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = true

    companion object {
        private val FILECODE_REGEX = Regex("""/(?:e|v|d|f)/([a-zA-Z0-9]+)""")
        private val ROOT_CODE_REGEX = Regex("""^https?://[^/]+/([a-zA-Z0-9]{6,})(?:[?#].*)?$""")
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        val embedOrigin = ORIGIN_REGEX.find(cleanUrl)?.groupValues?.get(1) ?: mainUrl
        val filecode = FILECODE_REGEX.find(cleanUrl)?.groupValues?.get(1)
            ?: ROOT_CODE_REGEX.find(cleanUrl)?.groupValues?.get(1)
            ?: return

        try {
            val resText = app.post(
                "$embedOrigin/api/stream",
                json = mapOf(
                    "filecode" to filecode,
                    "device" to "desktop",
                    "codecs" to emptyList<String>()
                ),
                headers = mapOf(
                    "Referer" to cleanUrl,
                    "Origin" to embedOrigin,
                    "Content-Type" to "application/json",
                    "User-Agent" to DEFAULT_USER_AGENT
                ),
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).text

            val json = JSONObject(resText)
            val streamUrl = json.optString("streaming_url")
            if (streamUrl.isNotBlank()) {
                val streamHeaders = mapOf(
                    "User-Agent" to DEFAULT_USER_AGENT,
                    "Origin" to embedOrigin,
                    "Referer" to "$embedOrigin/"
                )
                val links = runCatching {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = streamUrl,
                        referer = "$embedOrigin/",
                        headers = streamHeaders
                    )
                }.getOrDefault(emptyList())
                if (links.isNotEmpty()) {
                    links.forEach(callback)
                } else {
                    callback(
                        newExtractorLink(
                            source = name,
                            name = name,
                            url = streamUrl,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = "$embedOrigin/"
                            this.headers = streamHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
            }
        } catch (e: Exception) {
            Log.e("VidaraExtractor", "Failed for $cleanUrl: ${e.message}")
        }
    }
}

class VidaraSoExtractor : VidaraExtractor() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.so"
}

/**
 * Extractor untuk host YStream (Byse Platform)
 * Menggunakan solver PoW native dan dekripsi AES-256-GCM
 */
open class YStreamExtractor : ExtractorApi() {
    override val name = "YStream"
    override val mainUrl = "https://ystream.id"
    override val requiresReferer = false

    companion object {
        private const val TAG = "YStreamExtractor"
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

        private fun rotl(t: Int, e: Int): Int {
            return (t shl e) or (t ushr (32 - e))
        }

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

        private fun grInto(
            t: ByteArray,
            len: Int,
            e: IntArray,
            r: IntArray,
            n: IntArray
        ) {
            e[0] = INIT_0
            e[1] = INIT_1
            e[2] = INIT_2
            e[3] = INIT_3

            for (i in 0 until len) {
                e[0] = e[0] + (t[i].toInt() and 0xFF)
                e[0] = rotl(e[0], 7)
                ye(e)
            }
            for (i in 0 until 8) {
                ye(e)
            }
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
                if (wr(n) >= difficulty) {
                    return s.toString()
                }
                s++
            }
            return s.toString()
        }

        private fun base64UrlDecode(str: String): ByteArray {
            var normalized = str.replace('-', '+').replace('_', '/')
            val remainder = normalized.length % 4
            if (remainder > 0) {
                normalized += "=".repeat(4 - remainder)
            }
            return android.util.Base64.decode(normalized, android.util.Base64.DEFAULT)
        }

        private fun getQa(): Map<String, Pair<Int, Int>> {
            val map = mutableMapOf<String, Pair<Int, Int>>()
            for (n in 1..20) {
                val o = n xor 0
                val a = (31 - n) xor 0
                map[n.toString()] = Pair(o, a)
            }
            return map
        }

        private fun getEa(version: String?, totalParts: Int): List<Int> {
            val ver = version?.trim().orEmpty()
            val pair = getQa()[ver] ?: return emptyList()
            val (a, i) = pair
            return if (a < 1 || i < 1 || a > totalParts || i > totalParts) emptyList() else listOf(a, i)
        }

        private fun getKeyParts(keyParts: List<String>?, version: String?): List<String> {
            val parts = keyParts ?: return emptyList()
            val indices = getEa(version, parts.size)
            if (indices.isEmpty()) return parts
            val selected = indices.mapNotNull { idx ->
                parts.getOrNull(idx - 1)?.takeIf { it.isNotEmpty() }
            }
            return if (selected.isNotEmpty()) selected else parts
        }

        fun decryptPlayback(playback: PlaybackData): String? {
            return try {
                val keyParts = getKeyParts(playback.keyParts, playback.version)
                val decodedParts = keyParts.map { base64UrlDecode(it) }
                val totalKeyLen = decodedParts.sumOf { it.size }
                val keyBytes = ByteArray(totalKeyLen)
                var offset = 0
                for (part in decodedParts) {
                    System.arraycopy(part, 0, keyBytes, offset, part.size)
                    offset += part.size
                }

                val ivBytes = base64UrlDecode(playback.iv ?: return null)
                val cipherWithTag = base64UrlDecode(playback.payload ?: return null)

                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                val keySpec = SecretKeySpec(keyBytes, "AES")
                val gcmSpec = GCMParameterSpec(128, ivBytes)
                cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
                val decryptedBytes = cipher.doFinal(cipherWithTag)
                String(decryptedBytes, Charsets.UTF_8)
            } catch (_: Exception) {
                null
            }
        }

        private const val ATTESTATION_REFRESH_MARGIN_MS = 30_000L
        private const val DEFAULT_ATTESTATION_TTL_MS = 5 * 60_000L
        private val attestationCache = ConcurrentHashMap<String, CachedAttestation>()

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
            "User-Agent" to DEFAULT_USER_AGENT,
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
    ): CachedAttestation? {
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
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            )
            if (challengeRes.code !in 200..299) {
                Log.w(TAG, "Access challenge failed (${challengeRes.code}) for $embedOrigin")
                return null
            }
            val challenge = challengeRes.parsedSafe<AccessChallengeResponse>() ?: return null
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
                "user_agent" to DEFAULT_USER_AGENT,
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
                    "appVersion" to DEFAULT_USER_AGENT.removePrefix("Mozilla/")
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
                        "ua" to DEFAULT_USER_AGENT,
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
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            )
            if (attestRes.code !in 200..299) {
                Log.w(TAG, "Access attest failed (${attestRes.code}) for $embedOrigin")
                return null
            }
            val parsed = attestRes.parsedSafe<AccessAttestResponse>() ?: return null
            val token = parsed.token?.takeIf { it.isNotBlank() } ?: return null
            val cookieHeader = attestRes.cookies.entries
                .joinToString("; ") { "${it.key}=${it.value}" }

            CachedAttestation(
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
        attestation: CachedAttestation,
        useEmbedEndpoint: Boolean
    ): Pair<Int, PlaybackData?> {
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

        // 1. Minta challenge PoW
        val capRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}captcha",
            json = mapOf("fingerprint" to fp),
            headers = apiHeaders,
            timeout = EXTRACTOR_TIMEOUT_SECONDS
        )
        if (capRes.code !in 200..299) {
            Log.w(TAG, "Captcha failed (${capRes.code}) for $embedOrigin/$code (${prefix}captcha)")
            return capRes.code to null
        }
        val challenge = capRes.parsedSafe<PowChallenge>() ?: return capRes.code to null

        // 2. Selesaikan PoW
        val solution = solvePow(challenge.powNonce, challenge.powDifficulty)

        // 3. Verifikasi token
        val verifyRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}captcha/verify",
            json = mapOf(
                "pow_token" to challenge.powToken,
                "solution" to solution,
                "fingerprint" to fp
            ),
            headers = apiHeaders,
            timeout = EXTRACTOR_TIMEOUT_SECONDS
        )
        if (verifyRes.code !in 200..299) {
            Log.w(TAG, "Captcha verify failed (${verifyRes.code}) for $embedOrigin/$code")
            return verifyRes.code to null
        }
        val captchaToken = verifyRes.parsedSafe<VerifyResponse>()?.token
            ?.takeIf { it.isNotBlank() }
            ?: return verifyRes.code to null

        // 4. Ambil playback config terenkripsi
        val playRes = app.post(
            "$embedOrigin/api/videos/$code/${prefix}playback",
            json = mapOf("fingerprint" to fp),
            headers = apiHeaders + mapOf("X-Captcha-Token" to captchaToken),
            timeout = EXTRACTOR_TIMEOUT_SECONDS
        )
        if (playRes.code !in 200..299) {
            Log.w(TAG, "Playback failed (${playRes.code}) for $embedOrigin/$code (${prefix}playback)")
            return playRes.code to null
        }
        return playRes.code to playRes.parsedSafe<PlaybackResponse>()?.playback
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val cleanUrl = url.trim()
        val embedOrigin = ORIGIN_REGEX.find(cleanUrl)?.groupValues?.get(1) ?: mainUrl
        val code = Regex("""/(?:e|v|d|download)/([a-zA-Z0-9]+)""").find(cleanUrl)?.groupValues?.get(1) ?: return
        val parentOrigin = referer?.let { ORIGIN_REGEX.find(it)?.groupValues?.get(1) } ?: "https://avtub.cx"
        val embedReferer = if (cleanUrl.startsWith(embedOrigin)) cleanUrl else "$embedOrigin/e/$code/"

        try {
            var attestation = getAttestation(embedOrigin, embedReferer) ?: return

            var (status, playback) = requestPlayback(
                embedOrigin = embedOrigin,
                code = code,
                parentOrigin = parentOrigin,
                refererUrl = embedReferer,
                attestation = attestation,
                useEmbedEndpoint = true
            )

            // Retry with fresh attestation if server rejected the cached token
            if (playback == null && (status == 401 || status == 403)) {
                attestationCache.remove(embedOrigin)
                attestation = getAttestation(embedOrigin, embedReferer, forceRefresh = true) ?: return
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

            // Fallback to watch/non-embed API endpoints if embed endpoints fail
            if (playback == null) {
                val watchResult = requestPlayback(
                    embedOrigin = embedOrigin,
                    code = code,
                    parentOrigin = parentOrigin,
                    refererUrl = "$embedOrigin/v/$code",
                    attestation = attestation,
                    useEmbedEndpoint = false
                )
                playback = watchResult.second
            }

            val decryptedJson = playback?.let { decryptPlayback(it) } ?: return
            val json = JSONObject(decryptedJson)
            val sources = json.optJSONArray("sources") ?: return

            val uniqueSources = LinkedHashMap<String, Pair<String, Int>>()
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val streamUrl = s.optString("url").trim()
                if (streamUrl.isNotBlank() && !uniqueSources.containsKey(streamUrl)) {
                    uniqueSources[streamUrl] = s.optString("label") to s.optInt("height")
                }
            }

            val streamHeaders = mapOf(
                "User-Agent" to DEFAULT_USER_AGENT,
                "Origin" to embedOrigin,
                "Referer" to "$embedOrigin/"
            )
            for ((streamUrl, meta) in uniqueSources) {
                val links = runCatching {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = streamUrl,
                        referer = "$embedOrigin/",
                        headers = streamHeaders
                    )
                }.getOrDefault(emptyList())
                if (links.isNotEmpty()) {
                    links.forEach(callback)
                } else {
                    val (label, height) = meta
                    val heightQuality = getQualityFromName(label)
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
                            this.quality = heightQuality
                        }
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed for $cleanUrl: ${e.message}")
        }
    }
}
