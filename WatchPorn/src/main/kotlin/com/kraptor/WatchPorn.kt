package com.kraptor

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.abs

class WatchPorn(private val context: Context) : MainAPI() {
    override var mainUrl = "https://watchporn.to"
    override var name = "WatchPorn"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun defaultHeaders(referer: String = "$mainUrl/"): Map<String, String> = mapOf(
        "User-Agent" to userAgent,
        "Referer" to referer,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    override val mainPage
        get() = mainPageOf(
            *(try {
                WatchPornSettings.getEnabledMainPageItems(mainUrl).map { (url, name) ->
                    fixUrl(url) to name
                }.toTypedArray()
            } catch (e: Exception) {
                arrayOf(
                    "$mainUrl/latest-updates/" to "New Videos",
                    "$mainUrl/top-rated/" to "Top Rated",
                    "$mainUrl/most-popular/" to "Most Popular"
                )
            })
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val target = fixUrl(request.data)
        val url = if (page <= 1) target else "${target.removeSuffix("/")}/$page/"
        val document = app.get(url, headers = defaultHeaders()).document
        val home = document.select("div.thumb.item:not(.grid-ad)")
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { it.url }
        val hasNext = home.isNotEmpty() &&
            document.selectFirst("li.wp-pag__next:not(.wp-pag__dis), li.next:not(.disabled), a.next, a[rel=next], a.pagination__next") != null

        return newHomePageResponse(
            list = listOf(
                HomePageList(
                    name = request.name,
                    list = home,
                    isHorizontalImages = true
                )
            ),
            hasNext = hasNext
        )
    }

    private fun Element.toMainPageResult(): SearchResponse? {
        if (this.hasClass("grid-ad")) return null

        val linkEl = this.selectFirst("a.wp-card__link")
            ?: this.selectFirst("a.wp-ctitle")
            ?: this.selectFirst("a")
        val href = fixUrlNull(linkEl?.attr("href")) ?: return null
        if (!href.startsWith(mainUrl) || href.contains("/zu/") || href.contains("/link/")) return null

        val title = this.selectFirst("a.wp-card__link")?.attr("title")?.trim()?.ifBlank { null }
            ?: this.selectFirst("a.wp-ctitle")?.text()?.trim()?.ifBlank { null }
            ?: this.selectFirst("span.thumb__title")?.text()?.trim()?.ifBlank { null }
            ?: linkEl?.text()?.trim()?.ifBlank { null }
            ?: return null

        val img = this.selectFirst("img")
        val rawPoster = listOf(
            img?.attr("data-webp"),
            img?.attr("data-original"),
            img?.attr("data-src"),
            img?.attr("src")
        ).firstOrNull { !it.isNullOrBlank() && !it.startsWith("data:") }
        val posterUrl = fixUrlNull(rawPoster)

        val rating = (this.selectFirst("span.wp-r")?.text()
            ?: this.select("span.thumb__meta-item").lastOrNull()?.text())
            ?.replace("%", "")
            ?.trim()

        val encodedData = if (posterUrl != null) "$href|$posterUrl" else href
        return newMovieSearchResponse(title, encodedData, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.posterHeaders = mapOf(
                "User-Agent" to userAgent,
                "Referer" to "$mainUrl/"
            )
            this.score = Score.from100(rating)
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "${mainUrl}/search/?q=$encodedQuery&mode=async&function=get_block&block_id=list_videos_videos_list_search_result&category_ids=&sort_by=&from_videos=$page"
        val document = app.get(url, headers = defaultHeaders("$mainUrl/search/")).document

        val results = document.select("div.thumb.item:not(.grid-ad)")
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { it.url }
        val hasNext = results.isNotEmpty() &&
            document.selectFirst("li.wp-pag__next:not(.wp-pag__dis), li.next:not(.disabled), a[aria-label=Next]") != null

        return newSearchResponseList(results, hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun load(data: String): LoadResponse? {
        val splitParts = data.split("|", limit = 2)
        val url = splitParts[0]
        val storedPoster = splitParts.getOrNull(1)?.takeIf { it.isNotBlank() && it != "null" }

        val response = app.get(url, headers = defaultHeaders())
        val document = response.document
        val documentText = response.text
        val cookieHeader = response.cookies.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }

        val title = document.selectFirst("h1.wp-vi__title")?.text()?.trim()
            ?: document.selectFirst("h1.single__content-title")?.text()?.trim()
            ?: document.selectFirst("h1")?.text()?.trim()
            ?: return null

        val ogPoster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
            ?.takeIf { !it.endsWith("/logo.png") }
        val flashvarPoster = Regex("""preview_url\s*:\s*['"](https?://[^'"]+)['"]""")
            .find(documentText)?.groupValues?.getOrNull(1)
        val poster = storedPoster ?: ogPoster ?: flashvarPoster

        val plot = document.selectFirst("div.wp-desc p")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val studioTag = document.selectFirst("a.wp-studio .wp-studio__t b")?.text()?.trim()
        val categories = document.select("div.wp-chips a.wp-vchip").map { it.text().trim() }
        val hashTags = document.select("div.wp-tags a.wp-tag").map { it.text().trim().removePrefix("#") }
        val legacyTags = document.select("div.single__info-row:contains(Tags:) a").map { it.text().trim() }
        val tags = (listOfNotNull(studioTag) + categories + hashTags + legacyTags)
            .filter { it.isNotBlank() }
            .distinct()

        val newActors = document.select("div.wp-castrow a.wp-cast").mapNotNull { el ->
            val actorName = el.selectFirst(".wp-cast__n")?.text()?.trim()
                ?: el.text().trim()
            if (actorName.isBlank()) return@mapNotNull null
            val actorImg = fixUrlNull(
                el.selectFirst("img")?.let { img ->
                    listOf(img.attr("data-original"), img.attr("data-src"), img.attr("src"))
                        .firstOrNull { !it.isNullOrBlank() && !it.startsWith("data:") }
                }
            )
            Actor(actorName, actorImg)
        }
        val actors = newActors.ifEmpty {
            document.select("div.single__info-row:contains(Models:) a")
                .mapNotNull { it.text().trim().takeIf(String::isNotBlank)?.let(::Actor) }
        }

        val durationText = document.select("div.wp-vmeta span")
            .map { it.text().trim() }
            .firstOrNull { Regex("""^\d{1,2}:\d{2}(:\d{2})?$""").matches(it) }
            ?: document.selectFirst("div.fp-time-duration")?.text()?.trim()
        val durationParts = durationText?.split(":")?.mapNotNull { it.toIntOrNull() }
        val totalMinutes = when (durationParts?.size) {
            3 -> (durationParts[0] * 60) + durationParts[1]
            2 -> durationParts[0]
            else -> null
        }

        val rating = document.selectFirst("div.wp-acts span.wp-r")?.text()?.replace("%", "")?.trim()

        val recommendations = document.select(
            "#list_videos_related_videos_items div.thumb.item:not(.grid-ad), div.related-videos div.thumb.item:not(.grid-ad)"
        )
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { it.url }

        val headers = buildMap {
            put("User-Agent", userAgent)
            put("Referer", "$mainUrl/")
            if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
        }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster
            this.posterHeaders = headers
            this.plot = plot
            this.tags = tags
            this.duration = totalMinutes
            this.score = Score.from100(rating)
            this.recommendations = recommendations
            addActors(actors)

            Log.d("Cloudstream", "Loaded Video: $title")
        }
    }

    private data class VideoSlot(val url: String, val label: String?)

    private fun extractFlashvarSlots(html: String): List<VideoSlot> {
        val vars = LinkedHashMap<String, String>()
        Regex("""(video_(?:alt_)?url\d*(?:_text)?)\s*:\s*(['"])(.*?)\2""").findAll(html).forEach { m ->
            vars.getOrPut(m.groupValues[1]) { m.groupValues[3].trim() }
        }
        val license = Regex("""license_code\s*:\s*(['"])([^'"]*)\1""").find(html)?.groupValues?.get(2)
        val slotKeyRegex = Regex("""^video_(?:alt_)?url\d*$""")

        return vars.filterKeys { slotKeyRegex.matches(it) }
            .filterValues { it.isNotBlank() }
            .mapNotNull { (key, rawUrl) ->
                val resolved = deobfuscateKvsUrl(rawUrl, license) ?: return@mapNotNull null
                if (!resolved.startsWith("http")) return@mapNotNull null
                VideoSlot(resolved, vars["${key}_text"]?.ifBlank { null })
            }
    }

    private fun deobfuscateKvsUrl(url: String, license: String?): String? {
        if (!url.startsWith("function/0/")) return url
        val raw = url.removePrefix("function/0/")
        val token = buildKvsLicenseToken(license.orEmpty())
        if (token.size < 32) return null

        val schemeEnd = raw.indexOf("://")
        val hostEnd = if (schemeEnd < 0) -1 else raw.indexOf('/', schemeEnd + 3)
        if (hostEnd < 0) return null

        val rest = raw.substring(hostEnd)
        val path = rest.substringBefore("?")
        val parts = path.split("/").toMutableList()
        if (parts.size < 4 || parts[3].length < 32) return null

        val hash = parts[3].take(32)
        val indices = IntArray(32) { it }
        var accum = 0
        for (source in 31 downTo 0) {
            accum += token[source]
            val target = (source + accum) % 32
            val swap = indices[source]
            indices[source] = indices[target]
            indices[target] = swap
        }

        parts[3] = indices.map { hash[it] }.joinToString("") + parts[3].substring(32)
        return raw.substring(0, hostEnd) + parts.joinToString("/") + rest.substring(path.length)
    }

    private fun buildKvsLicenseToken(licenseCode: String): List<Int> {
        val license = licenseCode.replace("$", "")
        if (license.isEmpty() || license.any { !it.isDigit() }) return emptyList()

        val digits = license.map { it - '0' }
        val masked = license.replace('0', '1')
        val center = masked.length / 2
        val front = masked.take(center + 1).toLongOrNull() ?: return emptyList()
        val back = masked.substring(center).toLongOrNull() ?: return emptyList()
        val scaled = (4 * abs(front - back)).toString().take(center + 1)

        val token = mutableListOf<Int>()
        scaled.forEachIndexed { index, ch ->
            for (offset in 0 until 4) {
                val digit = digits.getOrNull(index + offset) ?: return emptyList()
                token += (digit + (ch - '0')) % 10
            }
        }
        return token
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun extractVideoUrls(
        context: Context,
        html: String
    ): List<String> = withTimeoutOrNull(12_000L) {
        suspendCancellableCoroutine { continuation ->
            val finished = AtomicBoolean(false)
            Handler(Looper.getMainLooper()).post {
                if (continuation.isCancelled) return@post
                var webView: WebView? = null
                fun complete(urls: List<String>) {
                    if (finished.compareAndSet(false, true)) {
                        if (continuation.isActive) {
                            continuation.resume(urls)
                        }
                        Handler(Looper.getMainLooper()).post {
                            try {
                                webView?.stopLoading()
                                webView?.clearHistory()
                                webView?.destroy()
                            } catch (_: Throwable) {}
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    complete(emptyList())
                }

                try {
                    webView = WebView(context.applicationContext).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true

                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                super.onPageFinished(view, url)
                                Handler(Looper.getMainLooper()).postDelayed({
                                    if (finished.get()) return@postDelayed
                                    view?.evaluateJavascript(
                                        """
                                        (function() {
                                            var videos = [];
                                            if (typeof flashvars !== 'undefined' && flashvars) {
                                                for (var k in flashvars) {
                                                    if (/^video_(alt_)?url\d*$/.test(k) && typeof flashvars[k] === 'string' && flashvars[k].indexOf('https://') === 0) {
                                                        videos.push(flashvars[k]);
                                                    }
                                                }
                                            }
                                            if (videos.length === 0) {
                                                var scripts = document.getElementsByTagName('script');
                                                for (var i = 0; i < scripts.length; i++) {
                                                    var text = scripts[i].textContent || '';
                                                    var matches = text.match(/https:\/\/watchporn\.to\/get_file\/[^\s'"]+\.mp4[^\s'"]*/g);
                                                    if (matches) {
                                                        for (var j = 0; j < matches.length; j++) {
                                                            videos.push(matches[j]);
                                                        }
                                                    }
                                                }
                                            }
                                            videos = videos.filter(function(item, pos) {
                                                return videos.indexOf(item) === pos;
                                            });
                                            return JSON.stringify(videos);
                                        })();
                                        """.trimIndent()
                                    ) { result ->
                                        try {
                                            val cleanResult = result?.trim()?.removeSurrounding("\"")?.replace("\\", "") ?: "[]"
                                            val videoUrls = JSONArray(cleanResult)
                                            val urls = mutableListOf<String>()
                                            for (i in 0 until videoUrls.length()) {
                                                urls.add(videoUrls.getString(i))
                                            }
                                            complete(urls)
                                        } catch (e: Exception) {
                                            Log.e("VideoExtractor", "Error: ${e.message}")
                                            complete(emptyList())
                                        }
                                    }
                                }, 150)
                            }
                        }

                        loadDataWithBaseURL(mainUrl, html, "text/html", "UTF-8", null)
                    }
                } catch (e: Throwable) {
                    Log.e("VideoExtractor", "WebView init error: ${e.message}")
                    complete(emptyList())
                }
            }
        }
    } ?: emptyList()

    private suspend fun resolveDirectVideoUrl(
        slotUrl: String,
        refererUrl: String,
        cookieHeader: String
    ): String {
        if (!slotUrl.contains("/get_file/", ignoreCase = true)) return slotUrl
        return try {
            val reqHeaders = buildMap {
                put("User-Agent", userAgent)
                put("Referer", refererUrl)
                put("Range", "bytes=0-1")
                if (cookieHeader.isNotBlank()) put("Cookie", cookieHeader)
            }
            val res = app.get(
                url = slotUrl,
                headers = reqHeaders,
                allowRedirects = false
            )
            val code = res.code
            val location = res.headers["Location"] ?: res.headers["location"]
            runCatching { res.okhttpResponse.close() }
            if (code in 300..399 && !location.isNullOrBlank()) {
                fixUrl(location)
            } else {
                slotUrl
            }
        } catch (e: Exception) {
            Log.d("kraptor_$name", "resolveDirectVideoUrl fallback: ${e.message}")
            slotUrl
        }
    }

    private fun extractQualityLabel(slot: VideoSlot): String? {
        slot.label?.takeIf { it.isNotBlank() }?.let { return it }
        Regex("""_(\d{3,4}p)\.""").find(slot.url)?.groupValues?.getOrNull(1)?.let { return it }
        return null
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("kraptor_$name", "data = $data")
        val response = app.get(data, headers = defaultHeaders())
        val document = response.document
        val documentText = response.text
        val cookieHeader = response.cookies.entries
            .filter { it.key.isNotBlank() && it.value.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }

        var slots = extractFlashvarSlots(documentText)

        if (slots.isEmpty()) {
            slots = document.select("video source[src], video[src]")
                .mapNotNull { el ->
                    val src = fixUrlNull(el.attr("src")) ?: return@mapNotNull null
                    val label = el.attr("label").ifBlank { el.attr("title") }.ifBlank { null }
                    VideoSlot(src, label)
                }
        }

        if (slots.isEmpty()) {
            slots = extractVideoUrls(context, documentText).map { VideoSlot(it, null) }
        }

        val distinctSlots = slots
            .distinctBy { it.url }
            .sortedByDescending { getQualityFromName(extractQualityLabel(it)) }

        var emitted = 0
        distinctSlots.forEach { slot ->
            val finalUrl = resolveDirectVideoUrl(slot.url, data, cookieHeader)
            val qualityLabel = extractQualityLabel(slot)
            val linkType = if (finalUrl.contains(".m3u8", ignoreCase = true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            Log.d("kraptor_$name", "url = $finalUrl (quality=$qualityLabel)")
            callback.invoke(
                newExtractorLink(
                    name,
                    name,
                    finalUrl,
                    type = linkType
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = getQualityFromName(qualityLabel)
                    this.headers = mapOf(
                        "User-Agent" to userAgent,
                        "Referer" to "$mainUrl/"
                    )
                }
            )
            emitted++
        }

        return emitted > 0
    }
}
