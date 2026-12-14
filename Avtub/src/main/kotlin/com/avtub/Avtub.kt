package com.avtub

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Avtub : MainAPI() {
    override var mainUrl = "https://avtub.cx"
    override var name = "AVTub"
    override val hasMainPage = true
    override var lang = "id"

    override val supportedTypes = setOf(
        TvType.NSFW
    )

    override val mainPage = mainPageOf(
        "category/bokep-indo/page/%d/?filter=latest" to "Terbaru",
        "category/bokep-jilbab/page/%d/?filter=latest" to "Jilbab"
    )

    companion object {
        private const val TAG = "Avtub"
        private const val REQUEST_TIMEOUT_SECONDS = 30L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/"
        )

    private suspend fun getDocument(url: String, referer: String = "$mainUrl/"): Document {
        val headers = defaultHeaders + mapOf("Referer" to referer)
        var lastError: Exception? = null
        repeat(3) { attempt ->
            if (attempt > 0) delay(400L)
            try {
                return app.get(
                    url,
                    headers = headers,
                    timeout = REQUEST_TIMEOUT_SECONDS
                ).document
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "GET attempt ${attempt + 1} failed for $url: ${e.message}")
            }
        }
        throw lastError ?: IllegalStateException("Failed to fetch $url")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val pageUrl = if (page <= 1) {
            "$mainUrl/${request.data.replace("page/%d/", "")}"
        } else {
            "$mainUrl/${request.data.format(page)}"
        }

        val document = getDocument(pageUrl)
        val items = document.select("article.thumb-block, div.thumb-block").mapNotNull { it.toSearchResult() }
        val hasNext = document.selectFirst("div.pagination a:contains(Next), link[rel=next]") != null || items.isNotEmpty()
        return newHomePageResponse(
            list = HomePageList(request.name, items, isHorizontalImages = true),
            hasNext = hasNext
        )
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val a = selectFirst("a") ?: return null
        val href = fixUrlNull(a.attr("href")) ?: return null
        val title = selectFirst("header.entry-header span")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("header.entry-header")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: a.attr("title").trim().takeIf { it.isNotBlank() }
            ?: return null

        val img = selectFirst("img")
        val poster = fixUrlNull(
            attr("data-main-thumb").takeIf { it.isNotBlank() }
                ?: img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-original")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )
        val quality = selectFirst(".hd-video")?.text()?.trim().orEmpty()

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = defaultHeaders
            if (quality.isNotEmpty()) addQuality(quality)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val searchUrl = if (page <= 1) {
            "$mainUrl/?s=$encodedQuery"
        } else {
            "$mainUrl/page/$page/?s=$encodedQuery"
        }
        val document = getDocument(searchUrl)
        val items = document.select("article.thumb-block, div.thumb-block").mapNotNull { it.toSearchResult() }
        val hasNext = document.selectFirst("div.pagination a:contains(Next), link[rel=next]") != null
        return newSearchResponseList(items, hasNext = hasNext)
    }

    private fun extractEmbedUrls(document: Document): List<String> {
        val found = LinkedHashSet<String>()

        document.select("div.responsive-player iframe, div.video-player iframe, iframe").forEach { el ->
            val raw = el.attr("src")
                .ifBlank { el.attr("data-src") }
                .ifBlank { el.attr("data-lazy-src") }
                .ifBlank { el.attr("data-litespeed-src") }
            val resolved = fixUrlNull(raw)
            if (!resolved.isNullOrBlank() && !resolved.startsWith("about:", ignoreCase = true)) {
                found.add(resolved)
            }
        }

        document.selectFirst("meta[itemprop=embedURL]")?.attr("content")?.let { raw ->
            fixUrlNull(raw)?.takeIf { it.isNotBlank() }?.let { found.add(it) }
        }

        return found.toList()
    }

    private fun encodeLoadData(pageUrl: String, embeds: List<String>): String {
        if (embeds.isEmpty()) return pageUrl
        return JSONObject().apply {
            put("url", pageUrl)
            put("embeds", JSONArray(embeds))
        }.toString()
    }

    private fun decodeLoadData(data: String): Pair<String, List<String>> {
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                val obj = JSONObject(trimmed)
                val pageUrl = obj.optString("url").trim()
                val arr = obj.optJSONArray("embeds")
                val embeds = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).trim().takeIf { it.isNotBlank() }?.let { add(it) }
                        }
                    }
                }
                pageUrl to embeds
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return trimmed to emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val document = getDocument(url)
        val title = document.selectFirst("h1.entry-title, h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[itemprop=name]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: "AVTub Video"

        val poster = fixUrlNull(
            document.selectFirst("meta[itemprop=thumbnailUrl]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: document.selectFirst(".post-thumbnail img, .video-player img, article img")?.let {
                    it.attr("src").takeIf { s -> s.isNotBlank() && !s.startsWith("data:") }
                        ?: it.attr("data-src").takeIf { s -> s.isNotBlank() }
                }
        )

        val plot = document.selectFirst("meta[itemprop=description]")?.attr("content")?.trim()
            ?: document.selectFirst(".entry-content, .video-details")?.text()?.trim()

        val tags = document.select(".video-tags a, a[rel=tag]").mapNotNull {
            it.text().trim().takeIf { t -> t.isNotEmpty() }
        }

        val embeds = extractEmbedUrls(document)
        val payload = encodeLoadData(url, embeds)

        return newMovieLoadResponse(title, url, TvType.NSFW, payload) {
            this.posterUrl = poster
            this.posterHeaders = defaultHeaders
            this.plot = plot
            this.tags = tags
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val (pageUrl, preParsedEmbeds) = decodeLoadData(data)
        val refererUrl = pageUrl.ifBlank { "$mainUrl/" }

        val iframes = if (preParsedEmbeds.isNotEmpty()) {
            preParsedEmbeds
        } else if (pageUrl.startsWith("http", ignoreCase = true)) {
            val document = runCatching { getDocument(pageUrl) }
                .onFailure { Log.e(TAG, "Failed to load page $pageUrl: ${it.message}") }
                .getOrNull() ?: return false
            extractEmbedUrls(document)
        } else {
            emptyList()
        }

        if (iframes.isEmpty()) return false

        var foundLinks = false
        val ystreamExtractor = YStreamExtractor()
        val vidaraExtractor = VidaraExtractor()
        val morenciusExtractor = MorenciusExtractor()
        val vstreamExtractor = VStreamExtractor()

        for (iframeUrl in iframes) {
            var iframeFound = false
            val perIframeCallback: (ExtractorLink) -> Unit = { link ->
                iframeFound = true
                foundLinks = true
                callback(link)
            }

            runCatching {
                when {
                    iframeUrl.contains("ystream.id", ignoreCase = true) ->
                        ystreamExtractor.getUrl(iframeUrl, referer = refererUrl, subtitleCallback, perIframeCallback)
                    iframeUrl.contains("vidara.to", ignoreCase = true) ||
                        iframeUrl.contains("vidara.so", ignoreCase = true) ||
                        iframeUrl.contains("bnvcq8s.com", ignoreCase = true) ->
                        vidaraExtractor.getUrl(iframeUrl, referer = refererUrl, subtitleCallback, perIframeCallback)
                    iframeUrl.contains("morencius.com", ignoreCase = true) ->
                        morenciusExtractor.getUrl(iframeUrl, referer = refererUrl, subtitleCallback, perIframeCallback)
                    iframeUrl.contains("vstream.id", ignoreCase = true) ->
                        vstreamExtractor.getUrl(iframeUrl, referer = refererUrl, subtitleCallback, perIframeCallback)
                }

                if (!iframeFound) {
                    loadExtractor(iframeUrl, referer = refererUrl, subtitleCallback, perIframeCallback)
                }
            }.onFailure { e ->
                Log.e(TAG, "Failed extracting $iframeUrl: ${e.message}")
            }
        }

        return foundLinks
    }
}
