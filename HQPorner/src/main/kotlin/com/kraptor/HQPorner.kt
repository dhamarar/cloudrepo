// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.kraptor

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
import java.util.concurrent.atomic.AtomicBoolean

class HQPorner : MainAPI() {
    override var mainUrl              = "https://hqporner.com"
    override var name                 = "HQPorner"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.NSFW)

    companion object {
        private const val TAG = "HQPorner"
        private val ALTPLAYER_REGEX = Regex(
            """/blocks/(?:alt|native)player\.php\?i=((?:https?:)?//[^'"\s<>]+)"""
        )
        private val MYDADDY_URL_REGEX = Regex(
            """(?:https?:)?//mydaddy\.cc/video/[a-zA-Z0-9_-]+/?"""
        )
        private val CANT_FIND_REGEX = Regex("""can'?t\s*find|cannot\s*find""", RegexOption.IGNORE_CASE)
    }

    override val mainPage = mainPageOf(
        "${mainUrl}/top"                           to "All time best porn",
        "${mainUrl}/top/month"                     to "Month top porn",
        "${mainUrl}/top/week"                      to "Week top porn",
        "${mainUrl}/category/1080p-porn"           to "1080p porn",
        "${mainUrl}/category/4k-porn"              to "4k porn",
        "${mainUrl}/category/60fps-porn"           to "60fps",
        "${mainUrl}/category/amateur"              to "Amateur",
        "${mainUrl}/category/anal-sex-hd"          to "Anal",
        "${mainUrl}/category/asian"                to "Asian",
        "${mainUrl}/category/babe"                 to "Babe",
        "${mainUrl}/category/bdsm"                 to "Bdsm",
//        "${mainUrl}/category/beach-porn"           to "beach",
        "${mainUrl}/category/big-ass"              to "Big Ass",
//        "${mainUrl}/category/big-dick"             to "big dick",
        "${mainUrl}/category/big-tits"             to "Big Tits",
//        "${mainUrl}/category/bisexual"             to "bisexual",
        "${mainUrl}/category/blonde"               to "Blonde",
        "${mainUrl}/category/blowjob"              to "Blowjob",
        "${mainUrl}/category/bondage"              to "Bondage",
        "${mainUrl}/category/brunette"             to "Brunette",
//        "${mainUrl}/category/casting"              to "casting",
        "${mainUrl}/category/creampie"             to "Creampie",
//        "${mainUrl}/category/cumshot"              to "cumshot",
//        "${mainUrl}/category/deepthroat"           to "deepthroat",
        "${mainUrl}/category/ebony"                to "Ebony",
//        "${mainUrl}/category/fetish"               to "fetish",
//        "${mainUrl}/category/fingering"            to "fingering",
//        "${mainUrl}/category/fisting"              to "fisting",
        "${mainUrl}/category/gangbang"             to "GangBang",
//        "${mainUrl}/category/group-sex"            to "group sex",
//        "${mainUrl}/category/hairy-pussy"          to "hairy pussy",
        "${mainUrl}/category/handjob"              to "HandJob",
//        "${mainUrl}/category/hentai"               to "hentai",
//        "${mainUrl}/category/interracial"          to "interracial",
        "${mainUrl}/category/japanese-girls-porn"  to "Japanese",
//        "${mainUrl}/category/latina"               to "latina",
        "${mainUrl}/category/lesbian"              to "Lesbian",
//        "${mainUrl}/category/long-hair"            to "long hair",
//        "${mainUrl}/category/masturbation"         to "masturbation",
        "${mainUrl}/category/mature"               to "Mature",
        "${mainUrl}/category/milf"                 to "Milf",
//        "${mainUrl}/category/moaning"              to "moaning",
        "${mainUrl}/category/old-and-young"        to "Old and Young",
//        "${mainUrl}/category/orgasm"               to "orgasm",
//        "${mainUrl}/category/orgy"                 to "orgy",
        "${mainUrl}/category/outdoor"              to "Outdoor",
//        "${mainUrl}/category/pickup"               to "pickup",
        "${mainUrl}/category/pov"                  to "Pov",
        "${mainUrl}/category/public"               to "Public",
//        "${mainUrl}/category/pussy-licking"        to "pussy licking",
        "${mainUrl}/category/redhead"              to "Redhead",
        "${mainUrl}/category/russian"              to "Russian",
//        "${mainUrl}/category/porn-massage"         to "sex massage",
//        "${mainUrl}/category/sex-parties"          to "sex party",
        "${mainUrl}/category/shaved-pussy"         to "Shaved Pussy",
//        "${mainUrl}/category/shemale"              to "shemale",
        "${mainUrl}/category/small-tits"           to "Small Tits",
//        "${mainUrl}/category/squeezing-tits"       to "squeezing tits",
//        "${mainUrl}/category/squirt"               to "squirt",
        "${mainUrl}/category/stockings"            to "Stockings",
        "${mainUrl}/category/tattooed"             to "Tattooed",
        "${mainUrl}/category/teen-porn"            to "Teen porn",
//        "${mainUrl}/category/threesome"            to "threesome",
//        "${mainUrl}/category/undressing"           to "undressing",
        "${mainUrl}/category/uniforms"             to "Uniforms",
//        "${mainUrl}/category/vibrator"             to "vibrator",
//        "${mainUrl}/category/vintage"              to "vintage",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val base = request.data.trimEnd('/')
        val url = if (page <= 1) base else "$base/$page"
        val document = HQPornerAuth.getWithCloudflare(url, referer = "$mainUrl/").document
        val posterHeaders = HQPornerAuth.buildHeaders(referer = "$mainUrl/")
        val home = parseCards(document, posterHeaders)

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = home.isNotEmpty()
        )
    }

    private fun parseCards(document: Document, posterHeaders: Map<String, String>): List<SearchResponse> {
        val primary = document.select("div.page-content div.row section.box.feature:has(span.icon)")
        val cards = if (primary.isNotEmpty()) {
            primary
        } else {
            document.select("div.page-content div.row div.6u:has(a[href*=/hdporn/]), div.page-content section.box.feature:has(a[href*=/hdporn/])")
        }
        return cards.mapNotNull { it.toMainPageResult(posterHeaders) }.distinctBy { it.url }
    }

    private fun Element.toMainPageResult(posterHeaders: Map<String, String>): SearchResponse? {
        val titleAnchor = selectFirst("h3.meta-data-title a[href]")
        val videoAnchor = selectFirst("a[href*=/hdporn/]") ?: titleAnchor ?: selectFirst("a[href]")
        val rawHref = titleAnchor?.attr("href")?.takeIf { it.isNotBlank() }
            ?: videoAnchor?.attr("href")?.takeIf { it.isNotBlank() }
            ?: return null
        val href = fixUrlNull(rawHref) ?: return null
        if (!href.startsWith(mainUrl, ignoreCase = true) && !href.contains("hqporner.com", ignoreCase = true)) {
            return null
        }

        val rawTitle = selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: titleAnchor?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: videoAnchor?.attr("title")?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val title = rawTitle.replaceFirstChar { it.uppercase() }

        val img = selectFirst("img")
        val rawSrc = img?.let { el ->
            el.attr("data-src").takeIf { it.isNotBlank() }
                ?: el.attr("data-original").takeIf { it.isNotBlank() }
                ?: el.attr("data-lazy-src").takeIf { it.isNotBlank() }
                ?: el.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
        }
        val posterUrl = rawSrc?.let { fixUrlNull(it) }
        val encodedUrl = if (!posterUrl.isNullOrBlank()) "${href}kraptor$posterUrl" else href

        return newMovieSearchResponse(title, encodedUrl, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.posterHeaders = posterHeaders
        }
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val trimmed = query.trim()
        if (trimmed.isBlank()) return newSearchResponseList(emptyList(), hasNext = false)

        val encoded = withContext(Dispatchers.IO) { URLEncoder.encode(trimmed, "UTF-8") }
        val url = if (page <= 1) "$mainUrl/?q=$encoded" else "$mainUrl/?q=$encoded&p=$page"
        val document = HQPornerAuth.getWithCloudflare(url, referer = "$mainUrl/").document

        val headingText = document.selectFirst("h1")?.text().orEmpty()
        if (CANT_FIND_REGEX.containsMatchIn(headingText)) {
            return newSearchResponseList(emptyList(), hasNext = false)
        }

        val posterHeaders = HQPornerAuth.buildHeaders(referer = "$mainUrl/")
        val results = parseCards(document, posterHeaders)
        return newSearchResponseList(results, hasNext = results.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query, 1).items

    override suspend fun load(url: String): LoadResponse? {
        val split = url.split("kraptor", limit = 2)
        val currentUrl = fixUrlNull(split.getOrNull(0)?.trim()) ?: return null
        val storedPoster = split.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() && it != "null" }

        val document = HQPornerAuth.getWithCloudflare(currentUrl, referer = "$mainUrl/").document
        val posterHeaders = HQPornerAuth.buildHeaders(referer = "$mainUrl/")

        val title = document.selectFirst("h1.main-h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: return null

        val poster = storedPoster
            ?: fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: fixUrlNull(document.selectFirst("video")?.attr("poster"))

        val description = document.selectFirst("meta[name=description]")?.attr("content")?.trim()
        val year = document.selectFirst("div.extra span.C a")?.text()?.trim()?.toIntOrNull()
        val tags = (document.select("section h3 + p a") +
            document.select("a.tag-link") +
            document.select("a[href*=/category/]"))
            .mapNotNull { it.text().trim().takeIf { t -> t.isNotBlank() } }
            .distinct()
        val score = document.selectFirst("span.dt_rating_vgs")?.text()?.trim()

        val durationText = (document.selectFirst("li.icon.fa-clock-o")
            ?: document.selectFirst("li.fa-clock-o"))?.text()
        val duration = durationText?.let { text ->
            var totalMinutes = 0
            var seconds = 0
            text.trim().split(Regex("\\s+")).forEach { part ->
                when {
                    part.endsWith("h") -> totalMinutes += part.removeSuffix("h").toIntOrNull()?.times(60) ?: 0
                    part.endsWith("m") -> totalMinutes += part.removeSuffix("m").toIntOrNull() ?: 0
                    part.endsWith("s") -> seconds += part.removeSuffix("s").toIntOrNull() ?: 0
                }
            }
            if (totalMinutes == 0 && seconds > 0) 1 else totalMinutes.takeIf { it > 0 }
        }

        val recommendations = document.select("div.\\34 u section, div.page-content div.row section.box.feature:has(span.icon)")
            .mapNotNull { it.toMainPageResult(posterHeaders) }
            .filter { !it.url.startsWith(currentUrl) }
            .distinctBy { it.url }

        val actors = (document.select("li.icon.fa-star-o a") +
            document.select("li.fa-star-o a") +
            document.select("a[href*=/actress/]"))
            .mapNotNull { it.text().trim().takeIf { n -> n.isNotBlank() } }
            .distinct()
            .map { Actor(it) }

        val embedUrls = extractEmbedUrls(document)
        val loadData = encodeLoadData(currentUrl, embedUrls)

        return newMovieLoadResponse(title, currentUrl, TvType.NSFW, loadData) {
            this.posterUrl       = poster
            this.posterHeaders   = posterHeaders
            this.plot            = description
            this.year            = year
            this.tags            = tags
            this.score           = Score.from10(score)
            this.duration        = duration
            this.recommendations = recommendations
            addActors(actors)
        }
    }

    private fun extractEmbedUrls(document: Document): List<String> {
        val urls = LinkedHashSet<String>()

        fun addIfValid(raw: String?) {
            val clean = raw?.trim()?.takeIf { it.isNotBlank() } ?: return
            val fixed = when {
                clean.startsWith("//") -> "https:$clean"
                else -> fixUrlNull(clean) ?: return
            }
            if (fixed.contains("mydaddy", ignoreCase = true) ||
                fixed.contains("/video/", ignoreCase = true)
            ) {
                urls.add(fixed)
            }
        }

        document.select(
            "#playerWrapper iframe, .videoWrapper iframe, iframe[src*=mydaddy], iframe[data-src*=mydaddy], iframe[src], iframe[data-src]"
        ).forEach { el ->
            addIfValid(el.attr("src").ifBlank { el.attr("data-src") })
        }

        val html = document.html()
        ALTPLAYER_REGEX.findAll(html).forEach { match ->
            addIfValid(match.groupValues.getOrNull(1))
        }
        MYDADDY_URL_REGEX.findAll(html).forEach { match ->
            addIfValid(match.value)
        }

        return urls.toList()
    }

    private fun encodeLoadData(pageUrl: String, embedUrls: List<String>): String {
        if (embedUrls.isEmpty()) return pageUrl
        return JSONObject().apply {
            put("pageUrl", pageUrl)
            put("embedUrls", JSONArray(embedUrls))
        }.toString()
    }

    private fun decodeLoadData(data: String): Pair<String, List<String>> {
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                val obj = JSONObject(trimmed)
                val pageUrl = obj.optString("pageUrl").trim()
                val arr = obj.optJSONArray("embedUrls")
                val list = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val u = arr.optString(i).trim()
                            if (u.isNotBlank()) add(u)
                        }
                    }
                }
                pageUrl to list
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return trimmed to emptyList()
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("kraptor_$name", "data = $data")
        val (pageUrl, cachedEmbeds) = decodeLoadData(data)

        val embedUrls = cachedEmbeds.ifEmpty {
            if (pageUrl.startsWith("http", ignoreCase = true)) {
                val document = HQPornerAuth.getWithCloudflare(pageUrl, referer = "$mainUrl/").document
                extractEmbedUrls(document)
            } else {
                emptyList()
            }
        }

        if (embedUrls.isEmpty()) {
            Log.w(TAG, "No embed URLs found for $data")
            return false
        }

        val emitted = AtomicBoolean(false)
        val trackedCallback: (ExtractorLink) -> Unit = { link ->
            emitted.set(true)
            callback.invoke(link)
        }

        val ref = pageUrl.takeIf { it.startsWith("http", ignoreCase = true) } ?: "$mainUrl/"
        embedUrls.forEach { iframe ->
            runCatching {
                loadExtractor(iframe, ref, subtitleCallback, trackedCallback)
            }.onFailure {
                Log.w(TAG, "loadExtractor failed for $iframe: ${it.message}")
            }

            if (!emitted.get() && iframe.contains("mydaddy", ignoreCase = true)) {
                runCatching {
                    MyDaddyExtractor().getUrl(iframe, ref, subtitleCallback, trackedCallback)
                }.onFailure {
                    Log.w(TAG, "MyDaddyExtractor fallback failed for $iframe: ${it.message}")
                }
            }
        }

        return emitted.get()
    }
}