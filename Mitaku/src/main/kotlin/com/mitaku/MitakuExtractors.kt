package com.mitaku

import android.util.Base64
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import org.json.JSONObject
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
        val parentHost = parentOrigin.removePrefix("https://").removePrefix("http://")

        val apiHeaders = mapOf(
            "User-Agent" to DESKTOP_USER_AGENT,
            "Referer" to cleanUrl,
            "Origin" to embedOrigin,
            "Content-Type" to "application/json"
        )

        return runCatching {
            val capRes = app.post(
                "$embedOrigin/api/videos/$code/captcha",
                json = emptyMap<String, String>(),
                headers = apiHeaders,
                timeout = TIMEOUT_SECONDS
            ).parsedSafe<BysePowChallenge>() ?: return@runCatching false

            val solution = solvePow(capRes.powNonce, capRes.powDifficulty)
            val verifyRes = app.post(
                "$embedOrigin/api/videos/$code/captcha/verify",
                json = mapOf("pow_token" to capRes.powToken, "solution" to solution),
                headers = apiHeaders,
                timeout = TIMEOUT_SECONDS
            ).parsedSafe<ByseVerifyResponse>() ?: return@runCatching false

            val token = verifyRes.token ?: return@runCatching false
            val playHeaders = apiHeaders + mapOf(
                "X-Captcha-Token" to token,
                "X-Embed-Origin" to parentHost,
                "X-Embed-Parent" to "$parentOrigin/"
            )

            val playRes = app.post(
                "$embedOrigin/api/videos/$code/embed/playback",
                json = mapOf("fingerprint" to emptyMap<String, Any>()),
                headers = playHeaders,
                timeout = TIMEOUT_SECONDS
            ).parsedSafe<BysePlaybackResponse>()?.takeIf { it.playback != null }
                ?: app.post(
                    "$embedOrigin/api/videos/$code/playback",
                    json = mapOf("fingerprint" to emptyMap<String, Any>()),
                    headers = playHeaders,
                    timeout = TIMEOUT_SECONDS
                ).parsedSafe<BysePlaybackResponse>()
                ?: return@runCatching false

            val playback = playRes.playback ?: return@runCatching false
            val decryptedJson = decryptPlayback(playback) ?: return@runCatching false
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
