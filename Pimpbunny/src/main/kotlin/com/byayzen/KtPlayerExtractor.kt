// ! Bu araç @kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.api.Log
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.AppUtils
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.Interceptor
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

data class KtPlayerSlot(
    @JsonProperty("key")   val key: String,
    @JsonProperty("url")   val url: String,
    @JsonProperty("label") val label: String? = null
)

object KtPlayerExtractor {

    private const val TAG         = "KtPlayerExtractor"
    private const val OBFUSCATED  = "function/0/"
    private const val HASH_LENGTH = 32

    private val FLASHVARS = Regex("""(video_(?:alt_)?url\d*(?:_text)?)\s*:\s*(['"])(.*?)\2""")
    private val LICENSE   = Regex("""license_code\s*:\s*(['"])([^'"]*)\1""")
    private val SLOT_KEY  = Regex("""^video_(?:alt_)?url\d*$""")
    private val MEDIA_URL = Regex("""/get_file/|/get_video/|remote_control\.php|\.(?:mp4|m4v|mov|mkv|webm|m3u8|mpd)(?:[/?#&]|$)""", RegexOption.IGNORE_CASE)
    private val ANY_URL   = Regex("""^https?://""")
    private val NEVER     = Regex("""(?!)""")

    private val DROPPED_HEADERS = setOf("host", "connection", "content-length", "accept-encoding", "range")

    private val SCRIPT = """
        (function () {
            try {
                var out = [];
                var islands = document.querySelectorAll('astro-island[props]');
                for (var j = 0; j < islands.length; j++) {
                    try {
                        var rawProps = islands[j].getAttribute('props');
                        if (!rawProps || rawProps.indexOf('sources') === -1) continue;
                        var p = JSON.parse(rawProps);
                        var sourcesWrap = p && p.sources;
                        var sources = Array.isArray(sourcesWrap) && sourcesWrap.length === 2 && sourcesWrap[0] === 1 ? sourcesWrap[1] : sourcesWrap;
                        if (Array.isArray(sources)) {
                            for (var s = 0; s < sources.length; s++) {
                                var itemWrap = sources[s];
                                var item = Array.isArray(itemWrap) && itemWrap.length === 2 && itemWrap[0] === 0 ? itemWrap[1] : itemWrap;
                                if (!item) continue;
                                var srcVal = Array.isArray(item.src) && item.src.length === 2 ? item.src[1] : item.src;
                                var nameVal = Array.isArray(item.name) && item.name.length === 2 ? item.name[1] : item.name;
                                var qualVal = Array.isArray(item.quality) && item.quality.length === 2 ? item.quality[1] : item.quality;
                                if (typeof srcVal === 'string' && srcVal.indexOf('http') === 0) {
                                    out.push({ key: 'astro_' + (nameVal || s), url: srcVal, label: nameVal || qualVal || null });
                                }
                            }
                        }
                    } catch (ignored) {}
                }
                if (typeof flashvars !== 'undefined' && flashvars) {
                    for (var k in flashvars) {
                        if (!/^video_(alt_)?url\d*${'$'}/.test(k)) continue;
                        var v = flashvars[k];
                        if (typeof v !== 'string' || v.indexOf('http') !== 0) continue;
                        out.push({ key: k, url: v, label: flashvars[k + '_text'] || null });
                    }
                }
                if (!out.length) {
                    var players = document.getElementsByTagName('video');
                    for (var i = 0; i < players.length; i++) {
                        var src = players[i].currentSrc || players[i].src || '';
                        if (src.indexOf('http') === 0) out.push({ key: 'video_element', url: src, label: null });
                    }
                }
                return out.length ? JSON.stringify(out) : null;
            } catch (e) {
                return null;
            }
        })();
    """.trimIndent()

    private data class Resolved(val slots: List<KtPlayerSlot>, val request: Request?)

    private data class FinalMedia(val slot: KtPlayerSlot, val directUrl: String, val isCdn: Boolean)

    suspend fun getLinks(
        sourceName: String,
        mainUrl: String,
        pageUrl: String,
        pageHtml: String,
        cookieHeaders: Map<String, String> = emptyMap(),
        interceptor: Interceptor? = null,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val slots  = slotsFrom(pageHtml, mainUrl)
        val direct = slots.filter { isPlayable(it.url) }

        Log.d(TAG, "$sourceName slots = ${slots.map { "${it.key}=${it.label}" }}, playable = ${direct.size}")

        // Resolve /get_file/ & /get_video/ 302 redirects via OkHttp+BunnyShieldKiller so ExoPlayer streams directly from CDN
        val resolvedDirect = if (direct.isNotEmpty()) {
            resolveDirectSlots(direct, mainUrl, pageUrl, cookieHeaders, interceptor)
        } else {
            emptyList()
        }

        val webViewResolved = if (resolvedDirect.isEmpty()) {
            resolveWithWebView(mainUrl, pageUrl, slots, cookieHeaders)
        } else null

        val fallbackHeaders = playbackHeaders(pageUrl, webViewResolved?.request, cookieHeaders)

        val finalLinks: List<Pair<FinalMedia, Map<String, String>>> = if (resolvedDirect.isNotEmpty()) {
            resolvedDirect.map { media ->
                val hdrs = if (media.isCdn) {
                    mapOf(
                        "Referer" to "$mainUrl/",
                        "User-Agent" to (cookieHeaders["User-Agent"] ?: BunnyShieldKiller.USER_AGENT)
                    )
                } else {
                    fallbackHeaders
                }
                media to hdrs
            }
        } else {
            val webSlots = webViewResolved?.slots?.filter { isPlayable(it.url) }.orEmpty()
            val resolvedWeb = if (webSlots.isNotEmpty()) {
                resolveDirectSlots(webSlots, mainUrl, pageUrl, fallbackHeaders, interceptor)
            } else {
                emptyList()
            }
            if (resolvedWeb.isNotEmpty()) {
                resolvedWeb.map { media ->
                    val hdrs = if (media.isCdn) {
                        mapOf(
                            "Referer" to "$mainUrl/",
                            "User-Agent" to (fallbackHeaders["User-Agent"] ?: BunnyShieldKiller.USER_AGENT)
                        )
                    } else {
                        fallbackHeaders
                    }
                    media to hdrs
                }
            } else {
                webSlots.ifEmpty { direct }.map { FinalMedia(it, it.url, isCdn = false) to fallbackHeaders }
            }
        }
            .distinctBy { it.first.directUrl }
            .sortedByDescending { resolveQuality(it.first.slot.label, it.first.directUrl) }

        if (finalLinks.isEmpty()) {
            Log.d(TAG, "$sourceName no playable url for $pageUrl, rejected ${slots.size} slot(s)")
            return false
        }

        finalLinks.forEach { (media, headers) ->
            val linkType = if (media.directUrl.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            val qualityValue = resolveQuality(media.slot.label, media.directUrl)
            callback.invoke(
                newExtractorLink(
                    source = sourceName,
                    name   = sourceName,
                    url    = media.directUrl,
                    type   = linkType,
                    initializer = {
                        this.quality = qualityValue
                        this.referer = if (media.isCdn) "$mainUrl/" else pageUrl
                        this.headers = headers
                    }
                )
            )
        }

        Log.d(TAG, "$sourceName emitted ${finalLinks.size} link(s) for $pageUrl")
        return true
    }

    private suspend fun resolveDirectSlots(
        slots: List<KtPlayerSlot>,
        mainUrl: String,
        pageUrl: String,
        cookieHeaders: Map<String, String>,
        interceptor: Interceptor?
    ): List<FinalMedia> {
        return slots.distinctBy { it.url }.amap { slot ->
            val needsRedirectCheck = slot.url.contains("/get_file/", ignoreCase = true) ||
                slot.url.contains("/get_video/", ignoreCase = true)
            if (!needsRedirectCheck) {
                return@amap FinalMedia(slot, slot.url, isCdn = slot.url.contains("remote_control.php", ignoreCase = true))
            }

            try {
                val reqHeaders = LinkedHashMap<String, String>().apply {
                    put("Referer", pageUrl)
                    putAll(cookieHeaders)
                    put("Range", "bytes=0-1")
                }
                val res = app.get(
                    url = slot.url,
                    headers = reqHeaders,
                    interceptor = interceptor,
                    allowRedirects = false
                )
                val code = res.code
                val location = res.headers["Location"] ?: res.headers["location"]
                runCatching { res.okhttpResponse.close() }

                when {
                    code in 300..399 && !location.isNullOrBlank() -> {
                        val abs = if (location.startsWith("http", ignoreCase = true)) {
                            location
                        } else {
                            "${mainUrl.removeSuffix("/")}/${location.removePrefix("/")}"
                        }
                        val isSameOrigin = hostOf(abs).equals(hostOf(mainUrl), ignoreCase = true)
                        if (isSameOrigin && !isPlayable(abs)) {
                            Log.d(TAG, "Slot ${slot.label ?: slot.key} redirected to non-media $abs, skipping")
                            null
                        } else {
                            FinalMedia(slot, abs, isCdn = !isSameOrigin)
                        }
                    }
                    code in 200..299 -> FinalMedia(slot, slot.url, isCdn = false)
                    else -> {
                        Log.d(TAG, "Slot ${slot.label ?: slot.key} returned HTTP $code, skipping")
                        null
                    }
                }
            } catch (e: Exception) {
                Log.d(TAG, "Error resolving slot ${slot.label ?: slot.key}: ${e.message}")
                null
            }
        }.filterNotNull()
    }

    private fun slotsFrom(html: String, mainUrl: String): List<KtPlayerSlot> {
        val astroSlots = astroSlotsFrom(html, mainUrl)
        if (astroSlots.isNotEmpty()) return astroSlots

        val vars = LinkedHashMap<String, String>()
        FLASHVARS.findAll(html).forEach { match ->
            vars.getOrPut(match.groupValues[1]) { match.groupValues[3].trim() }
        }

        val license = LICENSE.find(html)?.groupValues?.get(2)

        return vars.filterKeys { SLOT_KEY.matches(it) }
            .filterValues { it.isNotEmpty() }
            .mapNotNull { (key, url) ->
                val real = deobfuscate(url, license) ?: return@mapNotNull null
                KtPlayerSlot(key, real, vars["${key}_text"]?.ifEmpty { null })
            }
    }

    private fun astroSlotsFrom(html: String, mainUrl: String): List<KtPlayerSlot> {
        if (!html.contains("astro-island", ignoreCase = true) || !html.contains("sources", ignoreCase = true)) {
            return emptyList()
        }
        return runCatching {
            val doc = Jsoup.parse(html)
            val islands = doc.select("astro-island[props]")
            val result = mutableListOf<KtPlayerSlot>()

            for (island in islands) {
                val componentUrl = island.attr("component-url")
                val opts = island.attr("opts")
                val rawProps = island.attr("props")
                if (rawProps.isBlank()) continue
                val isPlayerIsland = componentUrl.contains("OpenPlayer", ignoreCase = true) ||
                    opts.contains("OpenPlayer", ignoreCase = true) ||
                    rawProps.contains("\"sources\"")
                if (!isPlayerIsland) continue

                val props = JSONObject(rawProps)
                val sourcesNode = unwrapAstroValue(props.opt("sources")) as? JSONArray
                if (sourcesNode != null) {
                    for (i in 0 until sourcesNode.length()) {
                        val item = unwrapAstroValue(sourcesNode.opt(i)) as? JSONObject ?: continue
                        val rawSrc = (unwrapAstroValue(item.opt("src")) as? String)?.trim().orEmpty()
                        if (rawSrc.isEmpty()) continue
                        val absSrc = normalizeUrl(rawSrc, mainUrl) ?: continue
                        val nameLabel = (unwrapAstroValue(item.opt("name")) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        val qualityLabel = (unwrapAstroValue(item.opt("quality")) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                        val label = nameLabel ?: qualityLabel
                        result += KtPlayerSlot(
                            key = "astro_${label ?: i}",
                            url = absSrc,
                            label = label
                        )
                    }
                }

                if (result.isEmpty()) {
                    val initialSrc = (unwrapAstroValue(props.opt("initialSource")) as? String)?.trim().orEmpty()
                    val absInitial = normalizeUrl(initialSrc, mainUrl)
                    if (absInitial != null) {
                        val inferred = Regex("""(\d{3,4}p)""", RegexOption.IGNORE_CASE)
                            .find(absInitial)?.groupValues?.get(1)
                        result += KtPlayerSlot("astro_initial", absInitial, inferred)
                    }
                }
            }
            result
        }.getOrElse {
            Log.d(TAG, "Failed parsing astro-island sources: ${it.message}")
            emptyList()
        }
    }

    private fun unwrapAstroValue(value: Any?): Any? {
        if (value !is JSONArray || value.length() != 2) return value
        val tag = (value.opt(0) as? Number)?.toInt() ?: return value
        return when (tag) {
            0 -> unwrapAstroValue(value.opt(1))
            1 -> (value.opt(1) as? JSONArray) ?: value
            else -> value
        }
    }

    private fun normalizeUrl(rawUrl: String, mainUrl: String): String? {
        val u = rawUrl.trim()
        if (u.isEmpty()) return null
        return when {
            u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true) -> u
            u.startsWith("//") -> "https:$u"
            u.startsWith("/") -> "${mainUrl.removeSuffix("/")}$u"
            else -> null
        }
    }

    private fun resolveQuality(label: String?, url: String): Int {
        val candidate = label?.takeIf { it.isNotBlank() }
            ?: Regex("""(\d{3,4}p)""", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)
        val q = getQualityFromName(candidate)
        if (q != Qualities.Unknown.value) return q
        val combined = "${candidate.orEmpty()} $url".lowercase()
        return when {
            combined.contains("2160") || combined.contains("4k") -> Qualities.P2160.value
            combined.contains("1440") || combined.contains("2k") -> Qualities.P1440.value
            combined.contains("1080") -> Qualities.P1080.value
            combined.contains("720") -> Qualities.P720.value
            combined.contains("480") -> Qualities.P480.value
            combined.contains("360") -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun deobfuscate(url: String, license: String?): String? {
        if (!url.startsWith(OBFUSCATED)) return url

        val raw   = url.removePrefix(OBFUSCATED)
        val token = licenseToken(license.orEmpty())
        if (token.size < HASH_LENGTH) {
            Log.d(TAG, "cannot build license token from '$license'")
            return null
        }

        val schemeEnd = raw.indexOf("://")
        val hostEnd   = if (schemeEnd < 0) -1 else raw.indexOf('/', schemeEnd + 3)
        if (hostEnd < 0) return null

        val rest  = raw.substring(hostEnd)
        val path  = rest.substringBefore("?")
        val parts = path.split("/").toMutableList()
        if (parts.size < 4 || parts[3].length < HASH_LENGTH) return null

        val hash    = parts[3].take(HASH_LENGTH)
        val indices = IntArray(HASH_LENGTH) { it }
        var accum   = 0

        for (source in HASH_LENGTH - 1 downTo 0) {
            accum += token[source]
            val target = (source + accum) % HASH_LENGTH
            val swap   = indices[source]
            indices[source] = indices[target]
            indices[target] = swap
        }

        parts[3] = indices.map { hash[it] }.joinToString("") + parts[3].substring(HASH_LENGTH)

        return raw.substring(0, hostEnd) + parts.joinToString("/") + rest.substring(path.length)
    }

    private fun licenseToken(licenseCode: String): List<Int> {
        val license = licenseCode.replace("$", "")
        if (license.isEmpty() || license.any { !it.isDigit() }) return emptyList()

        val digits = license.map { it - '0' }
        val masked = license.replace('0', '1')
        val center = masked.length / 2
        val front  = masked.take(center + 1).toLongOrNull() ?: return emptyList()
        val back   = masked.substring(center).toLongOrNull() ?: return emptyList()
        val scaled = (4 * abs(front - back)).toString().take(center + 1)

        val token = mutableListOf<Int>()
        scaled.forEachIndexed { index, char ->
            for (offset in 0 until 4) {
                val digit = digits.getOrNull(index + offset) ?: return emptyList()
                token += (digit + (char - '0')) % 10
            }
        }
        return token
    }

    private suspend fun resolveWithWebView(
        mainUrl: String,
        pageUrl: String,
        staticSlots: List<KtPlayerSlot>,
        cookieHeaders: Map<String, String>
    ): Resolved {
        Log.d(TAG, "no playable url from direct slots, falling back to WebViewResolver for $pageUrl")

        val stale     = staticSlots.map { it.url }.toSet()
        val labels    = staticSlots.associate { it.key to it.label }
        val siteHost  = hostOf(mainUrl)
        val fresh     = AtomicReference<List<KtPlayerSlot>>(emptyList())
        val mediaHits = java.util.concurrent.CopyOnWriteArrayList<Request>()

        val resolver = WebViewResolver(
            interceptUrl   = NEVER,
            additionalUrls = listOf(ANY_URL),
            userAgent      = null,
            useOkhttp      = false,
            script         = SCRIPT,
            scriptCallback = { payload ->
                val changed = parseSlots(payload).filter { it.url !in stale }
                if (changed.isNotEmpty()) {
                    Log.d(TAG, "player exposed ${changed.size} url(s): ${changed.map { it.key }}")
                    fresh.set(changed.map { it.copy(label = it.label ?: labels[it.key]) })
                }
            },
            timeout        = 20_000L
        )

        val navHeaders = buildMap {
            put("Referer", "$mainUrl/")
            cookieHeaders["Cookie"]?.let { put("Cookie", it) }
        }

        val (_, seen) = resolver.resolveUsingWebView(
            url             = pageUrl,
            referer         = mainUrl,
            headers         = navHeaders,
            requestCallBack = { request ->
                val url = request.url.toString()
                if (isFreshMedia(url, siteHost, stale)) {
                    Log.d(TAG, "media request: $url")
                    mediaHits.add(request)
                }
                fresh.get().isNotEmpty() || mediaHits.isNotEmpty()
            }
        )

        val request = mediaHits.firstOrNull()
            ?: seen.firstOrNull { isFreshMedia(it.url.toString(), siteHost, stale) }

        val slots = fresh.get().ifEmpty {
            listOfNotNull(request?.let { KtPlayerSlot("video_request", it.url.toString()) })
        }

        Log.d(TAG, "webview done: ${slots.size} slot(s), ${mediaHits.size} media hit(s), ${seen.size} request(s)")

        return Resolved(slots, request)
    }

    private fun parseSlots(raw: String?): List<KtPlayerSlot> {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.removeSurrounding("\"") == "null") return emptyList()

        val json = if (trimmed.startsWith("\"")) {
            AppUtils.tryParseJson<String>(trimmed) ?: return emptyList()
        } else {
            trimmed
        }

        return AppUtils.tryParseJson<List<KtPlayerSlot>>(json).orEmpty()
    }

    private fun playbackHeaders(
        pageUrl: String,
        request: Request?,
        cookieHeaders: Map<String, String>
    ): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        map["Referer"] = pageUrl
        cookieHeaders.forEach { (k, v) -> map[k] = v }
        request?.headers?.forEach { (key, value) ->
            if (key.lowercase() !in DROPPED_HEADERS && value.isNotBlank()) {
                map.keys.removeAll { it.equals(key, ignoreCase = true) }
                map[key] = value
            }
        }
        if (request != null) {
            WebViewResolver.webViewUserAgent?.let { ua ->
                map.keys.removeAll { it.equals("User-Agent", ignoreCase = true) }
                map["User-Agent"] = ua
            }
        }
        return map
    }

    private fun isPlayable(url: String): Boolean =
        url.startsWith("http") && MEDIA_URL.containsMatchIn(url)

    private fun isFreshMedia(url: String, siteHost: String, stale: Set<String>): Boolean =
        url !in stale &&
            !url.contains("_preview.mp4", ignoreCase = true) &&
            isPlayable(url) &&
            isSameSite(url, siteHost)

    private fun hostOf(url: String): String =
        url.substringAfter("://").substringBefore("/").substringBefore(":").removePrefix("www.").lowercase()

    private fun isSameSite(url: String, siteHost: String): Boolean =
        hostOf(url).let { it == siteHost || it.endsWith(".$siteHost") }
}
