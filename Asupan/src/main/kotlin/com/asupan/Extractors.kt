package com.asupan

import android.util.Base64
import android.webkit.CookieManager
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val EXTRACTOR_TIMEOUT_SECONDS = 20L
private const val SHORT_TIMEOUT_SECONDS = 12L
private const val BIGDOOD_PLAYER_ORIGIN = "https://player.bigdood.asia"
private const val DEFAULT_REFERER = "https://asupan.my/"
private const val DEFAULT_USER_AGENT =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val ORIGIN_REGEX = Regex("""^(https?://[^/]+)""")
private val FILECODE_REGEX = Regex("""/(?:e|v|d|f|download)/([a-zA-Z0-9_-]+)""")
private val ROOT_CODE_REGEX = Regex("""^https?://[^/]+/([a-zA-Z0-9_-]{6,})(?:[?#].*)?$""")

internal fun extractOrigin(url: String, fallback: String): String =
    ORIGIN_REGEX.find(url.trim())?.groupValues?.get(1) ?: fallback

internal fun extractCode(url: String): String? {
    val clean = url.trim()
    return FILECODE_REGEX.find(clean)?.groupValues?.get(1)
        ?: ROOT_CODE_REGEX.find(clean)?.groupValues?.get(1)
}

internal fun unwrapBigdoodProxyUrl(rawUrl: String): String {
    val clean = rawUrl.trim()
    val marker = "/p/"
    val idx = clean.indexOf(marker)
    if (clean.contains("player.bigdood.asia", ignoreCase = true) && idx != -1) {
        val encoded = clean.substring(idx + marker.length)
        if (encoded.isNotBlank() && !encoded.startsWith("api/", ignoreCase = true)) {
            val decoded = runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrNull()
            if (!decoded.isNullOrBlank() && decoded.startsWith("http", ignoreCase = true)) {
                return decoded
            }
        }
    }
    return clean
}

internal suspend fun emitStreamUrl(
    sourceLabel: String,
    streamUrl: String,
    referer: String,
    origin: String,
    isMp4Hint: Boolean = false,
    userAgent: String = DEFAULT_USER_AGENT,
    extraHeaders: Map<String, String> = emptyMap(),
    callback: (ExtractorLink) -> Unit
): Boolean {
    val cleanStream = streamUrl.trim()
    if (cleanStream.isBlank()) return false

    val streamHeaders = buildMap {
        put("User-Agent", userAgent)
        put("Referer", referer)
        put("Origin", origin)
        putAll(extraHeaders)
    }

    val isVideoFile = isMp4Hint ||
        (cleanStream.contains(".mp4", ignoreCase = true) && !cleanStream.contains(".m3u8", ignoreCase = true))

    if (isVideoFile) {
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = sourceLabel,
                url = cleanStream,
                type = ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
        return true
    }

    val links = runCatching {
        M3u8Helper.generateM3u8(
            source = sourceLabel,
            streamUrl = cleanStream,
            referer = referer,
            headers = streamHeaders
        )
    }.getOrDefault(emptyList())

    if (links.isNotEmpty()) {
        links.forEach(callback)
    } else {
        callback.invoke(
            newExtractorLink(
                source = sourceLabel,
                name = sourceLabel,
                url = cleanStream,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = referer
                this.headers = streamHeaders
                this.quality = Qualities.Unknown.value
            }
        )
    }
    return true
}

/**
 * Resolver proxy player.bigdood.asia/p/api/resolve?url=...
 * Dipakai langsung untuk server PeePlayer & FireStream, serta fallback bagi server lainnya.
 */
open class BigdoodProxyExtractor : ExtractorApi() {
    override val name = "Bigdood"
    override val mainUrl = BIGDOOD_PLAYER_ORIGIN
    override val requiresReferer = true

    companion object {
        private const val TAG = "BigdoodProxy"

        suspend fun resolveViaBigdoodApi(
            targetUrl: String,
            sourceLabel: String,
            callback: (ExtractorLink) -> Unit
        ): Boolean {
            val innerUrl = unwrapBigdoodProxyUrl(targetUrl)
            val encoded = URLEncoder.encode(innerUrl, "UTF-8")
            val apiUrl = "$BIGDOOD_PLAYER_ORIGIN/p/api/resolve?url=$encoded"

            return runCatching {
                val resText = app.get(
                    apiUrl,
                    headers = mapOf(
                        "User-Agent" to DEFAULT_USER_AGENT,
                        "Referer" to "$BIGDOOD_PLAYER_ORIGIN/",
                        "Accept" to "application/json"
                    ),
                    timeout = EXTRACTOR_TIMEOUT_SECONDS
                ).text

                val json = JSONObject(resText)
                if (json.optBoolean("fallback", false)) return false

                val rawSource = json.optString("sourceUrl").trim()
                if (rawSource.isBlank()) return false

                val resolvedSource = when {
                    rawSource.startsWith("http://") || rawSource.startsWith("https://") -> rawSource
                    rawSource.startsWith("//") -> "https:$rawSource"
                    rawSource.startsWith("/") -> "$BIGDOOD_PLAYER_ORIGIN$rawSource"
                    else -> "$BIGDOOD_PLAYER_ORIGIN/$rawSource"
                }

                val videoType = json.optString("videoType").trim().lowercase()
                val mediaReferer = json.optString("mediaReferer").trim()
                val isNoReferrer = json.optBoolean("noReferrer", false)

                val sourceOrigin = extractOrigin(resolvedSource, BIGDOOD_PLAYER_ORIGIN)
                val ref = when {
                    isNoReferrer -> ""
                    mediaReferer.isNotBlank() -> mediaReferer
                    resolvedSource.startsWith(BIGDOOD_PLAYER_ORIGIN) -> "$BIGDOOD_PLAYER_ORIGIN/"
                    else -> "$sourceOrigin/"
                }
                val originHeader = if (isNoReferrer) "" else if (resolvedSource.startsWith(BIGDOOD_PLAYER_ORIGIN)) BIGDOOD_PLAYER_ORIGIN else sourceOrigin

                val headers = buildMap {
                    put("User-Agent", DEFAULT_USER_AGENT)
                    if (ref.isNotBlank()) put("Referer", ref)
                    if (originHeader.isNotBlank()) put("Origin", originHeader)
                }

                val isMp4 = videoType == "mp4" ||
                    (resolvedSource.contains(".mp4", ignoreCase = true) && !resolvedSource.contains(".m3u8", ignoreCase = true))

                if (isMp4) {
                    callback.invoke(
                        newExtractorLink(
                            source = sourceLabel,
                            name = sourceLabel,
                            url = resolvedSource,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = ref
                            this.headers = headers
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    return true
                }

                val generated = runCatching {
                    M3u8Helper.generateM3u8(
                        source = sourceLabel,
                        streamUrl = resolvedSource,
                        referer = ref,
                        headers = headers
                    )
                }.getOrDefault(emptyList())

                if (generated.isNotEmpty()) {
                    generated.forEach(callback)
                } else {
                    callback.invoke(
                        newExtractorLink(
                            source = sourceLabel,
                            name = sourceLabel,
                            url = resolvedSource,
                            type = ExtractorLinkType.M3U8
                        ) {
                            this.referer = ref
                            this.headers = headers
                            this.quality = Qualities.Unknown.value
                        }
                    )
                }
                true
            }.onFailure { e ->
                Log.w(TAG, "Bigdood API failed for $innerUrl: ${e.message}")
            }.getOrDefault(false)
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val innerUrl = unwrapBigdoodProxyUrl(url)
        if (innerUrl != url.trim()) {
            var found = false
            val tracked: (ExtractorLink) -> Unit = { link ->
                found = true
                callback(link)
            }
            when {
                innerUrl.contains("vidara.", ignoreCase = true) ||
                    innerUrl.contains("bnvcq8s.com", ignoreCase = true) ->
                    VidaraExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("embedorigin.cc", ignoreCase = true) ||
                    innerUrl.contains("streamorigin.cc", ignoreCase = true) ->
                    EmbedOriginExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("peeplayer.com", ignoreCase = true) ||
                    innerUrl.contains("peestream.com", ignoreCase = true) ->
                    PeeplayerExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("firestream.to", ignoreCase = true) ->
                    FirestreamExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("bysedikamoum.com", ignoreCase = true) ||
                    innerUrl.contains("ystream.id", ignoreCase = true) ->
                    ByseExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("lplaygo.com", ignoreCase = true) ||
                    innerUrl.contains("lulustream.com", ignoreCase = true) ||
                    innerUrl.contains("luluvdo.com", ignoreCase = true) ->
                    LplaygoExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
                innerUrl.contains("playmogo.com", ignoreCase = true) ->
                    PlaymogoExtractor().getUrl(innerUrl, referer, subtitleCallback, tracked)
            }
            if (found) return
        }
        resolveViaBigdoodApi(innerUrl, name, callback)
    }
}

/**
 * Server 1: PeePlayer / PeeStream
 */
open class PeeplayerExtractor : ExtractorApi() {
    override val name = "PeePlayer"
    override val mainUrl = "https://peeplayer.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, name, callback)
    }

    suspend fun extractWithSource(
        url: String,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val innerUrl = unwrapBigdoodProxyUrl(url)
        return BigdoodProxyExtractor.resolveViaBigdoodApi(innerUrl, sourceLabel, callback)
    }
}

class PeestreamExtractor : PeeplayerExtractor() {
    override val name = "PeeStream"
    override val mainUrl = "https://peestream.com"
}

/**
 * Server 2: FireStream
 * Primer melalui Bigdood resolve API; fallback WebViewResolver menangkap media/m3u8 langsung.
 */
open class FirestreamExtractor : ExtractorApi() {
    override val name = "FireStream"
    override val mainUrl = "https://firestream.to"
    override val requiresReferer = true

    companion object {
        private const val TAG = "FirestreamExtractor"
        private val ANY_URL = Regex(".*")
        private val NEVER = Regex("^a^")
        private val MEDIA_REGEX = Regex("""(?:\.m3u8|\.mp4|signedVideo|fr-cdn)""", RegexOption.IGNORE_CASE)
        private val PROBE_JS = """
            (function() {
                try {
                    var v = document.querySelector('video source, video');
                    return v ? (v.currentSrc || v.src || '') : '';
                } catch (e) {
                    return '';
                }
            })();
        """.trimIndent()
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, referer, name, callback)
    }

    suspend fun extractWithSource(
        url: String,
        referer: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val innerUrl = unwrapBigdoodProxyUrl(url)

        // 1. Jalur cepat via Bigdood resolve API
        if (BigdoodProxyExtractor.resolveViaBigdoodApi(innerUrl, sourceLabel, callback)) {
            return true
        }

        // 2. Fallback WebViewResolver langsung ke firestream.to
        val embedOrigin = extractOrigin(innerUrl, mainUrl)
        val mediaHit = AtomicReference<String?>(null)
        val hits = CopyOnWriteArrayList<Request>()

        val resolver = WebViewResolver(
            interceptUrl = NEVER,
            additionalUrls = listOf(ANY_URL),
            userAgent = null,
            useOkhttp = false,
            script = PROBE_JS,
            scriptCallback = { payload ->
                val v = payload?.trim()?.trim('"').orEmpty()
                if (v.startsWith("http") && !v.startsWith("blob:")) {
                    mediaHit.compareAndSet(null, v)
                }
            },
            timeout = 20_000L
        )

        val (_, seen) = runCatching {
            resolver.resolveUsingWebView(
                url = innerUrl,
                referer = referer ?: "$embedOrigin/",
                headers = mapOf("User-Agent" to (WebViewResolver.webViewUserAgent ?: DEFAULT_USER_AGENT)),
                requestCallBack = { req ->
                    val reqUrl = req.url.toString()
                    if (MEDIA_REGEX.containsMatchIn(reqUrl) && !reqUrl.contains("/seg-")) {
                        hits.add(req)
                    }
                    hits.isNotEmpty() || !mediaHit.get().isNullOrBlank()
                }
            )
        }.getOrElse {
            Log.e(TAG, "WebViewResolver failed for $innerUrl: ${it.message}")
            return false
        }

        val resolved = mediaHit.get()
            ?: hits.firstOrNull()?.url?.toString()
            ?: seen.firstOrNull {
                val u = it.url.toString()
                MEDIA_REGEX.containsMatchIn(u) && !u.contains("/seg-")
            }?.url?.toString()
            ?: return false

        val ua = WebViewResolver.webViewUserAgent ?: DEFAULT_USER_AGENT
        return emitStreamUrl(
            sourceLabel = sourceLabel,
            streamUrl = resolved,
            referer = "$embedOrigin/",
            origin = embedOrigin,
            userAgent = ua,
            callback = callback
        )
    }
}

/**
 * Server 3: Vidara (vidara.so / vidara.to / bnvcq8s.com)
 */
open class VidaraExtractor : ExtractorApi() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.to"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, name, callback)
    }

    suspend fun extractWithSource(
        url: String,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = unwrapBigdoodProxyUrl(url)
        val embedOrigin = extractOrigin(cleanUrl, mainUrl)
        val filecode = extractCode(cleanUrl)

        if (!filecode.isNullOrBlank()) {
            val directSuccess = runCatching {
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
                val streamUrl = json.optString("streaming_url").trim()
                if (streamUrl.isNotBlank()) {
                    emitStreamUrl(
                        sourceLabel = sourceLabel,
                        streamUrl = streamUrl,
                        referer = "$embedOrigin/",
                        origin = embedOrigin,
                        callback = callback
                    )
                } else {
                    false
                }
            }.onFailure { e ->
                Log.w("VidaraExtractor", "Direct API failed for $cleanUrl: ${e.message}")
            }.getOrDefault(false)

            if (directSuccess) return true
        }

        return BigdoodProxyExtractor.resolveViaBigdoodApi(cleanUrl, sourceLabel, callback)
    }
}

class VidaraSoExtractor : VidaraExtractor() {
    override val name = "Vidara"
    override val mainUrl = "https://vidara.so"
}

class VidaraBnvcExtractor : VidaraExtractor() {
    override val name = "Vidara"
    override val mainUrl = "https://bnvcq8s.com"
}

/**
 * Server 4: EmbedOrigin / StreamOrigin (embedorigin.cc / streamorigin.cc)
 */
open class EmbedOriginExtractor : ExtractorApi() {
    override val name = "EmbedOrigin"
    override val mainUrl = "https://embedorigin.cc"
    override val requiresReferer = true

    companion object {
        private const val TAG = "EmbedOriginExtractor"
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, referer, name, callback)
    }

    private fun parseSoPlayData(html: String): JSONObject? {
        val doc = Jsoup.parse(html)
        val raw = doc.selectFirst("script#so-play")?.data()?.trim()
            ?: doc.selectFirst("script#so-play")?.html()?.trim()
            ?: return null
        return runCatching { JSONObject(raw).optJSONObject("data") }.getOrNull()
    }

    suspend fun extractWithSource(
        url: String,
        referer: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = unwrapBigdoodProxyUrl(url)
        val embedOrigin = extractOrigin(cleanUrl, mainUrl)
        val code = extractCode(cleanUrl)

        if (!code.isNullOrBlank()) {
            val directSuccess = runCatching {
                val targetUrl = "$embedOrigin/e/$code"
                val firstHtml = app.get(
                    targetUrl,
                    headers = mapOf(
                        "User-Agent" to DEFAULT_USER_AGENT,
                        "Referer" to (referer ?: "$embedOrigin/")
                    ),
                    timeout = EXTRACTOR_TIMEOUT_SECONDS
                ).text

                var dataObj = parseSoPlayData(firstHtml)
                var hls = dataObj?.optString("hls")?.trim().orEmpty()
                var mp4 = dataObj?.optString("mp4")?.trim().orEmpty()

                if (hls.isBlank() && mp4.isBlank()) {
                    val adToken = dataObj?.optString("ad")?.trim().orEmpty()
                    if (adToken.isNotBlank()) {
                        val secondUrl = "$targetUrl?ad=${URLEncoder.encode(adToken, "UTF-8")}"
                        val secondHtml = app.get(
                            secondUrl,
                            headers = mapOf(
                                "User-Agent" to DEFAULT_USER_AGENT,
                                "Referer" to targetUrl
                            ),
                            timeout = EXTRACTOR_TIMEOUT_SECONDS
                        ).text
                        dataObj = parseSoPlayData(secondHtml)
                        hls = dataObj?.optString("hls")?.trim().orEmpty()
                        mp4 = dataObj?.optString("mp4")?.trim().orEmpty()
                    }
                }

                val streamUrl = hls.ifBlank { mp4 }
                if (streamUrl.isNotBlank()) {
                    emitStreamUrl(
                        sourceLabel = sourceLabel,
                        streamUrl = streamUrl,
                        referer = "$embedOrigin/",
                        origin = embedOrigin,
                        isMp4Hint = hls.isBlank() && mp4.isNotBlank(),
                        callback = callback
                    )
                } else {
                    false
                }
            }.onFailure { e ->
                Log.w(TAG, "Direct extraction failed for $cleanUrl: ${e.message}")
            }.getOrDefault(false)

            if (directSuccess) return true
        }

        return BigdoodProxyExtractor.resolveViaBigdoodApi(cleanUrl, sourceLabel, callback)
    }
}

class StreamOriginExtractor : EmbedOriginExtractor() {
    override val name = "StreamOrigin"
    override val mainUrl = "https://streamorigin.cc"
}

/**
 * Server 5: Byse Platform (bysedikamoum.com / ystream.id)
 * Solver PoW native + dekripsi playback AES-256-GCM.
 */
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

open class ByseExtractor : ExtractorApi() {
    override val name = "Byse"
    override val mainUrl = "https://bysedikamoum.com"
    override val requiresReferer = false

    companion object {
        private const val TAG = "ByseExtractor"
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

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, name, callback)
    }

    suspend fun extractWithSource(
        url: String,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = unwrapBigdoodProxyUrl(url)
        val embedOrigin = extractOrigin(cleanUrl, mainUrl)
        val code = extractCode(cleanUrl)

        if (!code.isNullOrBlank()) {
            val apiHeaders = mapOf(
                "User-Agent" to DEFAULT_USER_AGENT,
                "Referer" to "$embedOrigin/v/$code",
                "Origin" to embedOrigin,
                "Content-Type" to "application/json"
            )

            val directSuccess = runCatching {
                val capRes = app.post(
                    "$embedOrigin/api/videos/$code/captcha",
                    json = emptyMap<String, String>(),
                    headers = apiHeaders,
                    timeout = SHORT_TIMEOUT_SECONDS
                ).parsedSafe<BysePowChallenge>() ?: return@runCatching false

                val solution = solvePow(capRes.powNonce, capRes.powDifficulty)
                val verifyRes = app.post(
                    "$embedOrigin/api/videos/$code/captcha/verify",
                    json = mapOf("pow_token" to capRes.powToken, "solution" to solution),
                    headers = apiHeaders,
                    timeout = SHORT_TIMEOUT_SECONDS
                ).parsedSafe<ByseVerifyResponse>() ?: return@runCatching false

                val token = verifyRes.token ?: return@runCatching false
                val playRes = app.post(
                    "$embedOrigin/api/videos/$code/playback",
                    json = mapOf("fingerprint" to emptyMap<String, Any>()),
                    headers = apiHeaders + mapOf("X-Captcha-Token" to token),
                    timeout = SHORT_TIMEOUT_SECONDS
                ).parsedSafe<BysePlaybackResponse>() ?: return@runCatching false

                val playback = playRes.playback ?: return@runCatching false
                val decryptedJson = decryptPlayback(playback) ?: return@runCatching false
                val sources = JSONObject(decryptedJson).optJSONArray("sources") ?: return@runCatching false

                var emitted = false
                for (i in 0 until sources.length()) {
                    val s = sources.optJSONObject(i) ?: continue
                    val streamUrl = s.optString("url").trim()
                    if (streamUrl.isNotBlank()) {
                        val streamHeaders = mapOf(
                            "User-Agent" to DEFAULT_USER_AGENT,
                            "Origin" to embedOrigin,
                            "Referer" to "$embedOrigin/"
                        )
                        val generated = runCatching {
                            M3u8Helper.generateM3u8(
                                source = sourceLabel,
                                streamUrl = streamUrl,
                                referer = "$embedOrigin/",
                                headers = streamHeaders
                            )
                        }.getOrDefault(emptyList())

                        if (generated.isNotEmpty()) {
                            generated.forEach(callback)
                        } else {
                            val qualityVal = getQualityFromName(s.optString("label"))
                                .takeIf { it != Qualities.Unknown.value }
                                ?: s.optInt("height").takeIf { it > 0 }
                                ?: Qualities.Unknown.value
                            callback.invoke(
                                newExtractorLink(
                                    source = sourceLabel,
                                    name = sourceLabel,
                                    url = streamUrl,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = "$embedOrigin/"
                                    this.headers = streamHeaders
                                    this.quality = qualityVal
                                }
                            )
                        }
                        emitted = true
                    }
                }
                emitted
            }.onFailure { e ->
                Log.w(TAG, "Direct extraction failed for $cleanUrl: ${e.message}")
            }.getOrDefault(false)

            if (directSuccess) return true
        }

        return BigdoodProxyExtractor.resolveViaBigdoodApi(cleanUrl, sourceLabel, callback)
    }
}

class YStreamExtractor : ByseExtractor() {
    override val name = "YStream"
    override val mainUrl = "https://ystream.id"
}

/**
 * Server 6: LPlayGo / LuluStream clone (lplaygo.com / lulustream.com / luluvdo.com)
 * Meng-unpack skrip Dean Edwards dan mengekstrak URL HLS m3u8.
 */
open class LplaygoExtractor : ExtractorApi() {
    override val name = "LPlayGo"
    override val mainUrl = "https://lplaygo.com"
    override val requiresReferer = true

    companion object {
        private const val TAG = "LplaygoExtractor"
        private val PACKER_REGEX = Regex(
            """eval\(function\(p,a,c,k,e,d\)\{[\s\S]*?\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)\)\)"""
        )
        private val TOKEN_REGEX = Regex("[0-9a-zA-Z]+")

        fun unpackDeanEdwards(source: String): String? {
            val match = PACKER_REGEX.find(source) ?: return null
            val payload = match.groupValues[1].replace("\\'", "'").replace("\\\\", "\\")
            val base = match.groupValues[2].toIntOrNull() ?: 36
            if (base !in 2..36) return payload
            val dictionary = match.groupValues[4].split("|")
            return TOKEN_REGEX.replace(payload) { token ->
                val index = token.value.toIntOrNull(base) ?: return@replace token.value
                dictionary.getOrNull(index)?.takeIf { it.isNotEmpty() } ?: token.value
            }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, referer, name, callback)
    }

    suspend fun extractWithSource(
        url: String,
        referer: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = unwrapBigdoodProxyUrl(url)
        val embedOrigin = extractOrigin(cleanUrl, mainUrl)
        val ref = referer ?: "https://play1.bigdood.asia/"

        val directSuccess = runCatching {
            val html = app.get(
                cleanUrl,
                referer = ref,
                headers = mapOf("User-Agent" to DEFAULT_USER_AGENT),
                timeout = EXTRACTOR_TIMEOUT_SECONDS
            ).text

            val unpackedStd = runCatching { getAndUnpack(html) }.getOrDefault("")
            val unpackedDean = unpackDeanEdwards(html).orEmpty()
            val combined = "$unpackedDean\n$unpackedStd\n$html"

            val candidates = LinkedHashSet<String>()
            for (key in listOf("file", "hls4", "hls3", "hls2")) {
                Regex("""["']?$key["']?\s*:\s*["']([^"']+\.m3u8[^"']*)["']""")
                    .findAll(combined)
                    .forEach { m -> candidates.add(m.groupValues[1]) }
            }
            Regex("""["']((?:https?:)?//[^"']+\.m3u8[^"']*)["']""")
                .findAll(combined)
                .forEach { m -> candidates.add(m.groupValues[1]) }
            Regex("""https?://[^"'\s\\]+?\.m3u8[^"'\s\\]*""")
                .findAll(combined)
                .forEach { m -> candidates.add(m.value) }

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
                val emitted = emitStreamUrl(
                    sourceLabel = sourceLabel,
                    streamUrl = m3u8Url,
                    referer = "$embedOrigin/",
                    origin = embedOrigin,
                    callback = callback
                )
                if (emitted) return@runCatching true
            }
            false
        }.onFailure { e ->
            Log.w(TAG, "Direct extraction failed for $cleanUrl: ${e.message}")
        }.getOrDefault(false)

        if (directSuccess) return true
        return BigdoodProxyExtractor.resolveViaBigdoodApi(cleanUrl, sourceLabel, callback)
    }
}

class LulustreamExtractor : LplaygoExtractor() {
    override val name = "LuluStream"
    override val mainUrl = "https://lulustream.com"
}

class LuluvdoExtractor : LplaygoExtractor() {
    override val name = "LuluVdo"
    override val mainUrl = "https://luluvdo.com"
}

/**
 * Server 7: Playmogo (playmogo.com - Doodstream clone di balik Cloudflare)
 * Jalur cepat HTTP langsung, fallback WebViewResolver untuk melewati Cloudflare JS challenge.
 */
open class PlaymogoExtractor : ExtractorApi() {
    override val name = "Playmogo"
    override val mainUrl = "https://playmogo.com"
    override val requiresReferer = true

    companion object {
        private const val TAG = "PlaymogoExtractor"
        private val PASS_MD5_REGEX = Regex("""(/pass_md5/[^'"\s\\]+)""")
        private val TOKEN_REGEX = Regex("""[?&]token=([a-zA-Z0-9]+)""")
        private val MEDIA_URL_REGEX = Regex("""\.(?:mp4|m3u8|mkv|webm)(?:[?#].*)?$""", RegexOption.IGNORE_CASE)
        private val ANY_URL = Regex(".*")
        private val NEVER = Regex("^a^")

        private val PROBE_JS = """
            (function() {
                try {
                    var html = document.documentElement ? document.documentElement.innerHTML : '';
                    var m = html.match(/\/pass_md5\/[^'"\s\\]+/);
                    var vid = document.querySelector('video source, video');
                    var vsrc = vid ? (vid.currentSrc || vid.src || '') : '';
                    return JSON.stringify({ passMd5: m ? m[0] : '', videoSrc: vsrc });
                } catch (e) {
                    return '';
                }
            })();
        """.trimIndent()

        private fun randomToken(len: Int = 10): String {
            val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return buildString(len) { repeat(len) { append(chars.random()) } }
        }
    }

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        extractWithSource(url, referer, name, callback)
    }

    private fun normalizeEmbedUrl(rawUrl: String): String {
        val clean = unwrapBigdoodProxyUrl(rawUrl)
        val id = Regex("""/(?:e|d|f)/([a-zA-Z0-9]+)""").find(clean)?.groupValues?.get(1)
        val origin = extractOrigin(clean, mainUrl)
        return if (id != null && !clean.contains("/f/")) "$origin/e/$id" else clean
    }

    private fun getStoredCookie(origin: String): String? = runCatching {
        CookieManager.getInstance().getCookie(origin)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    suspend fun extractWithSource(
        url: String,
        referer: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val targetUrl = normalizeEmbedUrl(url)
        val embedOrigin = extractOrigin(targetUrl, mainUrl)
        val ua = WebViewResolver.webViewUserAgent ?: DEFAULT_USER_AGENT
        val savedCookie = getStoredCookie(embedOrigin)

        val directHeaders = buildMap {
            put("User-Agent", ua)
            put("Referer", referer ?: "$embedOrigin/")
            if (!savedCookie.isNullOrBlank()) put("Cookie", savedCookie)
        }

        // 1. Jalur cepat HTTP langsung
        val directSuccess = runCatching {
            val res = app.get(targetUrl, headers = directHeaders, timeout = EXTRACTOR_TIMEOUT_SECONDS)
            if (res.code in 200..299 && !res.text.contains("Just a moment", ignoreCase = true)) {
                val html = res.text
                if (targetUrl.contains("/f/")) {
                    val innerEmbed = Regex("""https?://[^"'\s<>]+/e/[a-zA-Z0-9]+""").find(html)?.value
                    if (innerEmbed != null) {
                        return@runCatching extractWithSource(innerEmbed, targetUrl, sourceLabel, callback)
                    }
                }
                resolveFromHtml(html, targetUrl, embedOrigin, ua, savedCookie, sourceLabel, callback)
            } else {
                false
            }
        }.getOrDefault(false)

        if (directSuccess) return true

        // 2. Fallback WebViewResolver untuk Cloudflare JS challenge
        Log.d(TAG, "Falling back to WebViewResolver for $targetUrl")
        val passMd5Hit = AtomicReference<String?>(null)
        val videoSrcHit = AtomicReference<String?>(null)
        val mediaHits = CopyOnWriteArrayList<Request>()

        val resolver = WebViewResolver(
            interceptUrl = NEVER,
            additionalUrls = listOf(ANY_URL),
            userAgent = null,
            useOkhttp = false,
            script = PROBE_JS,
            scriptCallback = { payload ->
                val trimmed = payload?.trim().orEmpty()
                if (trimmed.isNotEmpty() && trimmed != "null") {
                    val unquoted = if (trimmed.startsWith("\"")) {
                        runCatching { org.json.JSONTokener(trimmed).nextValue() as? String }.getOrNull() ?: trimmed
                    } else {
                        trimmed
                    }
                    runCatching {
                        val json = JSONObject(unquoted)
                        val p = json.optString("passMd5")
                        val v = json.optString("videoSrc")
                        if (p.isNotBlank()) passMd5Hit.compareAndSet(null, p)
                        if (v.isNotBlank() && v.startsWith("http")) videoSrcHit.compareAndSet(null, v)
                    }
                }
            },
            timeout = 22_000L
        )

        val (_, seen) = runCatching {
            resolver.resolveUsingWebView(
                url = targetUrl,
                referer = referer ?: "$embedOrigin/",
                headers = directHeaders,
                requestCallBack = { req ->
                    val reqUrl = req.url.toString()
                    if (reqUrl.contains("/pass_md5/")) passMd5Hit.compareAndSet(null, reqUrl)
                    if (MEDIA_URL_REGEX.containsMatchIn(reqUrl) || reqUrl.contains("videoplayback")) {
                        mediaHits.add(req)
                    }
                    mediaHits.isNotEmpty() || !videoSrcHit.get().isNullOrBlank()
                }
            )
        }.getOrElse {
            Log.e(TAG, "WebViewResolver failed: ${it.message}")
            return BigdoodProxyExtractor.resolveViaBigdoodApi(targetUrl, sourceLabel, callback)
        }

        val effectiveUa = WebViewResolver.webViewUserAgent ?: ua
        val webViewCookie = getStoredCookie(embedOrigin) ?: savedCookie

        val directMediaUrl = videoSrcHit.get()
            ?: mediaHits.firstOrNull()?.url?.toString()
            ?: seen.firstOrNull { MEDIA_URL_REGEX.containsMatchIn(it.url.toString()) }?.url?.toString()

        if (!directMediaUrl.isNullOrBlank()) {
            val extraHdrs = if (!webViewCookie.isNullOrBlank()) mapOf("Cookie" to webViewCookie) else emptyMap()
            return emitStreamUrl(
                sourceLabel = sourceLabel,
                streamUrl = directMediaUrl,
                referer = "$embedOrigin/",
                origin = embedOrigin,
                isMp4Hint = !directMediaUrl.contains(".m3u8", ignoreCase = true),
                userAgent = effectiveUa,
                extraHeaders = extraHdrs,
                callback = callback
            )
        }

        val passMd5Raw = passMd5Hit.get()
        if (!passMd5Raw.isNullOrBlank()) {
            val passMd5Url = if (passMd5Raw.startsWith("http")) passMd5Raw else "$embedOrigin$passMd5Raw"
            val token = TOKEN_REGEX.find(passMd5Url)?.groupValues?.get(1) ?: passMd5Url.substringAfterLast("/")
            if (resolvePassMd5(passMd5Url, token, targetUrl, embedOrigin, effectiveUa, webViewCookie, sourceLabel, callback)) {
                return true
            }
        }

        return BigdoodProxyExtractor.resolveViaBigdoodApi(targetUrl, sourceLabel, callback)
    }

    private suspend fun resolveFromHtml(
        html: String,
        embedUrl: String,
        embedOrigin: String,
        ua: String,
        cookie: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val unpacked = runCatching { getAndUnpack(html) }.getOrDefault("")
        val combined = "$html\n$unpacked"

        val passMd5Path = PASS_MD5_REGEX.find(combined)?.groupValues?.get(1)
        if (!passMd5Path.isNullOrBlank()) {
            val passMd5Url = if (passMd5Path.startsWith("http")) passMd5Path else "$embedOrigin$passMd5Path"
            val token = Regex("""makePlay[^}]*?([a-zA-Z0-9]{10,})""").find(combined)?.groupValues?.get(1)
                ?: passMd5Path.substringAfterLast("/")
            return resolvePassMd5(passMd5Url, token, embedUrl, embedOrigin, ua, cookie, sourceLabel, callback)
        }

        val m3u8Url = Regex("""["'](https?://[^"']+\.m3u8[^"']*)["']""").find(combined)?.groupValues?.get(1)
        if (!m3u8Url.isNullOrBlank()) {
            val extraHdrs = if (!cookie.isNullOrBlank()) mapOf("Cookie" to cookie) else emptyMap()
            return emitStreamUrl(sourceLabel, m3u8Url, "$embedOrigin/", embedOrigin, false, ua, extraHdrs, callback)
        }

        val mp4Url = Regex("""["'](https?://[^"']+\.mp4[^"']*)["']""").find(combined)?.groupValues?.get(1)
        if (!mp4Url.isNullOrBlank()) {
            val extraHdrs = if (!cookie.isNullOrBlank()) mapOf("Cookie" to cookie) else emptyMap()
            return emitStreamUrl(sourceLabel, mp4Url, "$embedOrigin/", embedOrigin, true, ua, extraHdrs, callback)
        }

        return false
    }

    private suspend fun resolvePassMd5(
        passMd5Url: String,
        token: String,
        embedUrl: String,
        embedOrigin: String,
        ua: String,
        cookie: String?,
        sourceLabel: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val headers = buildMap {
                put("User-Agent", ua)
                put("Referer", embedUrl)
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
            }
            val basePrefix = app.get(passMd5Url, headers = headers, timeout = EXTRACTOR_TIMEOUT_SECONDS).text.trim()
            if (!basePrefix.startsWith("http")) return false

            val finalUrl = "$basePrefix${randomToken(10)}?token=$token&expiry=${System.currentTimeMillis()}"
            val mediaHeaders = buildMap {
                put("User-Agent", ua)
                put("Referer", "$embedOrigin/")
                if (!cookie.isNullOrBlank()) put("Cookie", cookie)
            }

            callback.invoke(
                newExtractorLink(
                    source = sourceLabel,
                    name = sourceLabel,
                    url = finalUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$embedOrigin/"
                    this.headers = mediaHeaders
                    this.quality = Qualities.Unknown.value
                }
            )
            true
        } catch (e: Exception) {
            Log.e(TAG, "resolvePassMd5 error: ${e.message}")
            false
        }
    }
}
