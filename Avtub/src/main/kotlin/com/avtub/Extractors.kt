package com.avtub

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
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

        val apiHeaders = mapOf(
            "User-Agent" to DEFAULT_USER_AGENT,
            "Referer" to "$embedOrigin/v/$code",
            "Origin" to embedOrigin,
            "Content-Type" to "application/json"
        )

        try {
            // 1. Minta challenge PoW
            val capUrl = "$embedOrigin/api/videos/$code/captcha"
            val capRes = app.post(
                capUrl,
                json = emptyMap<String, String>(),
                headers = apiHeaders,
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).parsedSafe<PowChallenge>() ?: return

            // 2. Selesaikan PoW
            val solution = solvePow(capRes.powNonce, capRes.powDifficulty)

            // 3. Verifikasi token
            val verifyUrl = "$embedOrigin/api/videos/$code/captcha/verify"
            val verifyRes = app.post(
                verifyUrl,
                json = mapOf("pow_token" to capRes.powToken, "solution" to solution),
                headers = apiHeaders,
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).parsedSafe<VerifyResponse>() ?: return

            val token = verifyRes.token ?: return

            // 4. Ambil playback config terenkripsi
            val playUrl = "$embedOrigin/api/videos/$code/playback"
            val playRes = app.post(
                playUrl,
                json = mapOf("fingerprint" to emptyMap<String, Any>()),
                headers = apiHeaders + mapOf("X-Captcha-Token" to token),
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).parsedSafe<PlaybackResponse>() ?: return

            val playback = playRes.playback ?: return
            val decryptedJson = decryptPlayback(playback) ?: return

            val json = JSONObject(decryptedJson)
            val sources = json.optJSONArray("sources") ?: return
            val streamHeaders = mapOf(
                "User-Agent" to DEFAULT_USER_AGENT,
                "Origin" to embedOrigin,
                "Referer" to "$embedOrigin/"
            )
            for (i in 0 until sources.length()) {
                val s = sources.optJSONObject(i) ?: continue
                val streamUrl = s.optString("url")
                if (streamUrl.isNotBlank()) {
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
                        val heightQuality = getQualityFromName(s.optString("label"))
                            .takeIf { it != Qualities.Unknown.value }
                            ?: s.optInt("height").takeIf { it > 0 }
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
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed for $cleanUrl: ${e.message}")
        }
    }
}
