package com.mitaku

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Mitaku : MainAPI() {
    override var mainUrl = "https://mitaku.net"
    override var name = "Mitaku"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.NSFW)

    companion object {
        private const val TAG = "Mitaku"
        private val PAGE_OF_REGEX = Regex("""Page\s+(\d+)\s+of\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val DURATION_MIN_REGEX = Regex("""Duration\s*:\s*(\d+)\s*Min""", RegexOption.IGNORE_CASE)
        private val YEAR_REGEX = Regex("""^(\d{4})""")
        private val VIDEO_HOST_HINTS = listOf(
            "bysesayeveum", "bysedikamoum", "bxpway", "ystream", "byse",
            "luluvdo", "lulustream", "vidara", "dood", "streamtape",
            "filemoon", "mixdrop", "voe.", "mp4upload", "uqload"
        )
    }

    override val mainPage = mainPageOf(
        "category/online-video/" to "Online Video"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val cleanPath = request.data.trim('/')
        val pageUrl = if (page <= 1) {
            "$mainUrl/$cleanPath/"
        } else {
            "$mainUrl/$cleanPath/page/$page/"
        }

        val doc = MitakuAuth.getWithCloudflare(pageUrl).document
        val items = parseArticleCards(doc)
        val hasNext = hasNextPage(doc, page)

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = hasNext
        )
    }

    private fun parseArticleCards(doc: Document): List<SearchResponse> {
        val headers = MitakuAuth.buildHeaders(referer = "$mainUrl/")
        return doc.select("#content div.article-container article[id^=post-], #content article.post")
            .mapNotNull { it.toSearchResult(headers) }
            .distinctBy { it.url }
    }

    private fun Element.toSearchResult(posterHeaders: Map<String, String>): SearchResponse? {
        val titleAnchor = selectFirst("h2.entry-title a") ?: selectFirst("header.entry-header a")
        val imageAnchor = selectFirst("div.featured-image a")
        val href = fixUrlNull(titleAnchor?.attr("href") ?: imageAnchor?.attr("href")) ?: return null

        val title = titleAnchor?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: titleAnchor?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: imageAnchor?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val img = selectFirst("div.featured-image img") ?: selectFirst("img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-original")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = posterHeaders
        }
    }

    private fun hasNextPage(doc: Document, currentPage: Int): Boolean {
        val pagesText = doc.selectFirst("div.wp-pagenavi span.pages")?.text().orEmpty()
        PAGE_OF_REGEX.find(pagesText)?.let { m ->
            val cur = m.groupValues[1].toIntOrNull()
            val total = m.groupValues[2].toIntOrNull()
            if (cur != null && total != null) return cur < total
        }

        if (doc.selectFirst("link[rel=next], div.wp-pagenavi a.nextpostslink") != null) {
            return true
        }

        val nextNum = (currentPage + 1).toString()
        return doc.select("div.wp-pagenavi a.page").any { it.text().trim() == nextNum }
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return newSearchResponseList(emptyList(), hasNext = false)

        val encoded = withContext(Dispatchers.IO) { URLEncoder.encode(trimmed, "UTF-8") }
        val scopedUrl = if (page <= 1) {
            "$mainUrl/?s=$encoded&category_name=online-video"
        } else {
            "$mainUrl/page/$page/?s=$encoded&category_name=online-video"
        }

        val scopedDoc = MitakuAuth.getWithCloudflare(scopedUrl).document
        var items = parseArticleCards(scopedDoc)
        var hasNext = hasNextPage(scopedDoc, page)

        if (items.isEmpty() && page == 1) {
            val fallbackUrl = "$mainUrl/?s=$encoded"
            val fallbackDoc = MitakuAuth.getWithCloudflare(fallbackUrl).document
            val headers = MitakuAuth.buildHeaders(referer = "$mainUrl/")
            items = fallbackDoc.select("#content div.article-container article[id^=post-], #content article.post")
                .filter { art ->
                    art.hasClass("category-online-video") ||
                        art.selectFirst("span.cat-links a[href*=online-video]") != null ||
                        art.selectFirst("h2.entry-title")?.text()?.contains("(Video)", ignoreCase = true) == true
                }
                .mapNotNull { it.toSearchResult(headers) }
                .distinctBy { it.url }
            hasNext = false
        }

        return newSearchResponseList(items, hasNext = hasNext)
    }

    private fun extractEmbedUrls(doc: Document): List<String> {
        val found = LinkedHashSet<String>()
        val content = doc.selectFirst("div.entry-content") ?: doc

        content.select("iframe").forEach { el ->
            val raw = el.attr("src")
                .ifBlank { el.attr("data-src") }
                .ifBlank { el.attr("data-lazy-src") }
                .ifBlank { el.attr("data-litespeed-src") }
            val resolved = fixUrlNull(raw)
            if (!resolved.isNullOrBlank() &&
                !resolved.startsWith("about:", ignoreCase = true) &&
                !resolved.contains("disqus.com", ignoreCase = true) &&
                !resolved.contains("googlesyndication", ignoreCase = true)
            ) {
                found.add(resolved)
            }
        }

        content.select("video source[src], video[src]").forEach { el ->
            fixUrlNull(el.attr("src"))?.takeIf { it.isNotBlank() }?.let { found.add(it) }
        }

        content.select("a[href]").forEach { el ->
            val href = fixUrlNull(el.attr("href")) ?: return@forEach
            val lower = href.lowercase()
            if (lower.startsWith("http") &&
                !lower.contains("mitaku.net") &&
                !lower.contains("ouo.io") &&
                VIDEO_HOST_HINTS.any { lower.contains(it) }
            ) {
                found.add(href)
            }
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
        val doc = MitakuAuth.getWithCloudflare(url).document
        val headers = MitakuAuth.buildHeaders(referer = "$mainUrl/")

        val title = doc.selectFirst("h1.entry-title, h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: "Mitaku Video"

        val poster = fixUrlNull(
            doc.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
                ?: doc.selectFirst("div.featured-image img")?.let {
                    it.attr("src").takeIf { s -> s.isNotBlank() && !s.startsWith("data:") }
                        ?: it.attr("data-src").takeIf { s -> s.isNotBlank() }
                }
        )

        val metaLines = doc.select("div.entry-content p")
            .map { it.text().replace('\u00A0', ' ').trim() }
            .filter { line ->
                line.isNotBlank() &&
                    !line.startsWith("Password Download", ignoreCase = true) &&
                    !line.startsWith("Ouo:", ignoreCase = true) &&
                    !line.contains("Download Video", ignoreCase = true)
            }

        val plot = metaLines.joinToString("\n").ifBlank {
            doc.selectFirst("meta[name=description]")?.attr("content")?.trim()
        }

        val cosplayer = metaLines.firstOrNull { it.startsWith("Cosplayer:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val durationMinutes = metaLines.firstNotNullOfOrNull { line ->
            DURATION_MIN_REGEX.find(line)?.groupValues?.get(1)?.toIntOrNull()
        }

        val year = doc.selectFirst("time.entry-date.published")?.attr("datetime")?.let { dt ->
            YEAR_REGEX.find(dt)?.groupValues?.get(1)?.toIntOrNull()
        }

        val tags = doc.select("span.tag-links a, a[rel=tag]")
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotEmpty() } }
            .distinct()

        val recommendations = doc.select("#secondary .wtpsw-post-li").mapNotNull { li ->
            val a = li.selectFirst("a.wtpsw-post-title") ?: return@mapNotNull null
            val recTitle = a.text().trim()
            if (!recTitle.contains("(Video)", ignoreCase = true)) return@mapNotNull null
            val recUrl = fixUrlNull(a.attr("href")) ?: return@mapNotNull null
            if (recUrl == url) return@mapNotNull null
            val recPoster = fixUrlNull(li.selectFirst("img")?.attr("src"))
            newMovieSearchResponse(recTitle, recUrl, TvType.NSFW) {
                this.posterUrl = recPoster
                this.posterHeaders = headers
            }
        }

        val embeds = extractEmbedUrls(doc)
        val payload = encodeLoadData(url, embeds)

        return newMovieLoadResponse(title, url, TvType.NSFW, payload) {
            this.posterUrl = poster
            this.posterHeaders = headers
            this.plot = plot
            this.tags = tags
            this.year = year
            this.duration = durationMinutes
            this.recommendations = recommendations
            if (!cosplayer.isNullOrBlank()) {
                addActors(listOf(Actor(cosplayer)))
            }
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

        val embedUrls = if (preParsedEmbeds.isNotEmpty()) {
            preParsedEmbeds
        } else if (pageUrl.startsWith("http", ignoreCase = true)) {
            val doc = runCatching { MitakuAuth.getWithCloudflare(pageUrl).document }
                .onFailure { Log.e(TAG, "Gagal memuat halaman post $pageUrl: ${it.message}") }
                .getOrNull() ?: return false
            extractEmbedUrls(doc)
        } else {
            emptyList()
        }

        if (embedUrls.isEmpty()) return false

        var foundLinks = false
        val byseExtractor = ByseSayeveumExtractor()

        for (embedUrl in embedUrls) {
            var perFound = false
            val trackedCallback: (ExtractorLink) -> Unit = { link ->
                perFound = true
                foundLinks = true
                callback(link)
            }

            runCatching {
                val lower = embedUrl.lowercase()
                when {
                    lower.contains(".m3u8") -> {
                        M3u8Helper.generateM3u8(
                            source = name,
                            streamUrl = embedUrl,
                            referer = refererUrl,
                            headers = MitakuAuth.buildHeaders(referer = refererUrl)
                        ).forEach(trackedCallback)
                    }
                    lower.contains(".mp4") -> {
                        trackedCallback(
                            newExtractorLink(
                                source = name,
                                name = name,
                                url = embedUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = refererUrl
                                this.quality = Qualities.Unknown.value
                            }
                        )
                    }
                    byseExtractor.matchesHost(lower) -> {
                        byseExtractor.extractByse(embedUrl, refererUrl, trackedCallback)
                    }
                    else -> {
                        loadExtractor(embedUrl, referer = refererUrl, subtitleCallback, trackedCallback)
                        if (!perFound && ByseSayeveumExtractor.looksLikeEmbedPath(embedUrl)) {
                            byseExtractor.extractByse(embedUrl, refererUrl, trackedCallback)
                        }
                    }
                }
            }.onFailure { e ->
                Log.e(TAG, "Gagal mengekstrak $embedUrl: ${e.message}")
            }
        }

        return foundLinks
    }
}
