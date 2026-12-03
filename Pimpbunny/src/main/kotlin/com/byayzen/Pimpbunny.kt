// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

import com.lagradost.api.Log
import org.jsoup.nodes.Element
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors

class Pimpbunny : MainAPI() {
    override var mainUrl = "https://pimpbunny.com"
    override var name = "Pimpbunny"
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.NSFW)
    override val vpnStatus = VPNStatus.MightBeNeeded

    private val tag              = "gizlikeyif_${name}"
    private val cloudflareKiller = BunnyShieldKiller()

    private fun imageHeaders(): Map<String, String> =
        cloudflareKiller.imageHeaders("$mainUrl/")

    override val mainPage = mainPageOf(
        "${mainUrl}/videos" to "Newest Videos",
        "${mainUrl}/" to "Featured Videos",
        "${mainUrl}/onlyfans-creators/" to "Newest Models",
        "${mainUrl}/categories/4k/" to "4K",
        "${mainUrl}/categories/anal/" to "Anal",
        "${mainUrl}/categories/asian/" to "Asian",
        "${mainUrl}/categories/bbc/" to "BBC",
        "${mainUrl}/categories/bdsm/" to "BDSM",
        "${mainUrl}/categories/big-boobs/" to "Big Boobs",
        "${mainUrl}/categories/bizarre-porn/" to "Bizarre",
        "${mainUrl}/categories/blowjob/" to "Blowjob",
        "${mainUrl}/categories/bunnies/" to "Bunnies",
        "${mainUrl}/categories/bwc/" to "BWC",
        "${mainUrl}/categories/cosplay/" to "Cosplay",
        "${mainUrl}/categories/deep-throat/" to "Deep Throat",
        "${mainUrl}/categories/double-penetration/" to "Double Penetration",
        "${mainUrl}/categories/exclusive/" to "Exclusive",
        "${mainUrl}/categories/feet/" to "Feet",
        "${mainUrl}/categories/fetish/" to "Fetish",
        "${mainUrl}/categories/gang-bang/" to "Gang Bang",
        "${mainUrl}/categories/latina/" to "Latina",
        "${mainUrl}/categories/lesbian/" to "Lesbian",
        "${mainUrl}/categories/masturbation/" to "Masturbation",
        "${mainUrl}/categories/milf/" to "MILF",
        "${mainUrl}/categories/outdoor/" to "Outdoor",
        "${mainUrl}/categories/pawg/" to "PAWG",
        "${mainUrl}/categories/petite/" to "Petite",
        "${mainUrl}/categories/seduction/" to "Seduction",
        "${mainUrl}/categories/sex/" to "Sex",
        "${mainUrl}/categories/striptease/" to "Striptease",
        "${mainUrl}/categories/teen/" to "Teen",
        "${mainUrl}/categories/threesome/" to "Threesome"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.name == "Featured Videos" && page > 1) {
            return newHomePageResponse(
                list = HomePageList(
                    name = request.name,
                    list = emptyList(),
                    isHorizontalImages = true
                ),
                hasNext = false
            )
        }

        val url = if (page <= 1) {
            request.data
        } else {
            "${request.data.removeSuffix("/")}/$page/"
        }

        val document = app.get(
            url = url,
            interceptor = cloudflareKiller,
            headers = mapOf("Referer" to "$mainUrl/")
        ).document

        val selector = when (request.name) {
            "Newest Models" -> "#vt_list_models_with_advertising_custom_models_list_items"
            "Featured Videos" -> "#pb_index_featured_videos_list_featured_videos_items"
            else -> ""
        }.let { if (it.isNotEmpty()) "$it .col, $it .ui-card-root__0dWeQJ" else ".col, .ui-card-root__0dWeQJ" }

        val isModel = request.name == "Newest Models"
        val currentImageHeaders = imageHeaders()
        val home = document.select(selector).mapNotNull {
            it.toSearchResult(isModel, currentImageHeaders)
        }.distinctBy { it.url }

        val paginationLinks = document.select("ul.includes-pagination-list__0cyzaJ li a")
        val hasNext = when {
            request.name == "Featured Videos" -> false
            home.isEmpty() -> false
            paginationLinks.isNotEmpty() -> paginationLinks.any {
                (it.text().trim().toIntOrNull() ?: 0) > page ||
                    it.text().contains("Next", ignoreCase = true)
            }
            else -> true
        }

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = home,
                isHorizontalImages = true
            ),
            hasNext = hasNext
        )
    }

    // attr() eksik ozellikte "" doner (null degil), bu yuzden ?: zinciri calismaz; ilk dolu olani sec.
    private fun pickImage(img: Element?): String? = rawPickImage(img)
        // Android 11 AVIF cozemiyor; ?format=avif&quality=100 kalkinca duz .jpg gelir.
        ?.replace(Regex("[?&]format=avif(&quality=\\d+)?"), "")

    private fun rawPickImage(img: Element?): String? {
        if (img == null) return null
        for (a in listOf("data-original", "data-src", "data-webp", "data-lazy-src", "data-thumb", "src")) {
            val v = img.attr(a).trim()
            if (v.isNotEmpty() && !v.startsWith("data:")) return v
        }
        return listOf("data-srcset", "srcset").map { img.attr(it).trim() }.firstOrNull { it.isNotEmpty() }
            ?.substringBefore(",")?.trim()?.substringBefore(" ")?.takeIf { it.isNotEmpty() && !it.startsWith("data:") }
    }

    private fun Element.toSearchResult(
        isModel: Boolean = true,
        posterHeadersMap: Map<String, String> = imageHeaders()
    ): SearchResponse? {
        if (this.hasClass("item--adv-thumb") || this.hasClass("js-adv-thumb-item") || this.hasClass("is-adv-randomized") || this.selectFirst("div.qualtiy:contains(AD)") != null) return null
        val anchor = this.selectFirst("a.ui-card-link__KxRw6l, a")
        val rawHref = anchor?.attr("href")?.trim() ?: return null
        if (rawHref.isEmpty()) return null
        if (!rawHref.startsWith("/") && !rawHref.startsWith(mainUrl)) return null

        val href = fixUrlNull(rawHref) ?: return null
        val normalized = href.trimEnd('/')
        if (normalized == mainUrl || normalized == "$mainUrl/videos" || normalized == "$mainUrl/onlyfans-creators" || normalized == "$mainUrl/categories") {
            return null
        }

        val title = this.selectFirst(".ui-card-title__igirYJ, .text-truncate")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        val img = this.selectFirst("img.ui-card-thumbnail__8dZcLX, img")
        val posterUrl = fixUrlNull(pickImage(img))

        return if (isModel || href.contains("/onlyfans-creators/") || href.contains("/onlyfans-models/")) {
            newTvSeriesSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = posterUrl
                this.posterHeaders = posterHeadersMap
            }
        } else {
            newMovieSearchResponse(title, href, TvType.NSFW) {
                this.posterUrl = posterUrl
                this.posterHeaders = posterHeadersMap
            }
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val q = java.net.URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        val searchUrl = if (page <= 1) "$mainUrl/search/$q/" else "$mainUrl/search/$q/$page/"
        val document = app.get(
            url = searchUrl,
            interceptor = cloudflareKiller,
            headers = mapOf("Referer" to "$mainUrl/")
        ).document
        val currentImageHeaders = imageHeaders()
        // Arama sayfasi creator ve video kartlarini icerir; model kartlari Series olarak acilir.
        val results = document.select(".col, .ui-card-root__0dWeQJ").mapNotNull {
            it.toSearchResult(isModel = false, posterHeadersMap = currentImageHeaders)
        }.distinctBy { it.url }

        return newSearchResponseList(results, hasNext = results.isNotEmpty())
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query, 1).items

    override suspend fun load(url: String): LoadResponse? {
        Log.d(tag, "Load url: $url")
        val response = app.get(
            url,
            interceptor = cloudflareKiller,
            headers = mapOf("Referer" to "$mainUrl/")
        )
        if (response.code !in 200..299) {
            Log.e(tag, "Load failed for $url with HTTP ${response.code}")
            return null
        }
        val document = response.document

        val title = document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("div.pages-view-video-video-text__wO4wIS, div.pages-view-video-video-title__9lYVyi")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("h1:not(:contains(This site is for adults only))")?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("title")?.text()?.substringBefore(" | ")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val description = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: document.selectFirst("div.pages-view-video-description__CuSQws, div.blocks-model-view-creator-description__MQ09nz")?.text()?.trim()?.takeIf { it.isNotEmpty() }

        val fallbackPosterImg = document.selectFirst("div.pages-view-video-player-wrapper__8D_N_ img, div.blocks-model-view-thumbnail__z5_Ral img")
        val mainPoster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() })
            ?: fixUrlNull(pickImage(fallbackPosterImg))

        val duration = document.selectFirst("meta[property=video:duration]")?.attr("content")?.toIntOrNull()?.let { sec ->
            maxOf(1, (sec + 30) / 60)
        } ?: getDurationFromString(document.selectFirst("div.fp-time-duration, span.pages-view-video-views___bmCJD")?.text())

        val year = document.selectFirst("meta[property=video:release_date]")?.attr("content")?.let {
            Regex("\\d{4}").find(it)?.value?.toIntOrNull()
        } ?: document.selectFirst("div.pages-view-video-video-info__re_sY")?.text()?.let {
            Regex("\\d{4}").find(it)?.value?.toIntOrNull()
        }

        val tags = document.select("meta[property=video:tag]").map { it.attr("content").trim() }
            .ifEmpty {
                document.select("ul.pages-view-video-categories__OWVJKQ li a, ul.includes-list-categories-wrapper__NTP3e_ li a, ul.pages-view-video-tags__EjO14g li a")
                    .map { it.text().trim() }
            }
            .filter { it.isNotEmpty() && !it.equals("Categories", ignoreCase = true) && !it.equals("Tags", ignoreCase = true) }
            .distinct()

        val actors = document.select("ul.pages-view-video-models__OeBRr0 li, div.blocks-model-view-title__7xX3ZF").mapNotNull {
            val actorName = it.selectFirst("div.pages-view-video-model-title__jPOPZM a, h1, a")?.text()?.trim() ?: return@mapNotNull null
            if (actorName.equals("Models", ignoreCase = true) || actorName.isEmpty()) return@mapNotNull null
            val imgElement = it.selectFirst("img")
            val image = fixUrlNull(pickImage(imgElement))
            Actor(actorName, image)
        }.ifEmpty {
            Regex("""video_models:\s*['"]([^'"]+)['"]""").find(document.html())?.groupValues?.get(1)?.split(",")?.mapNotNull {
                val n = it.trim()
                if (n.isNotEmpty()) Actor(n) else null
            } ?: emptyList()
        }.distinct()

        val currentImageHeaders = imageHeaders()
        val castRecommendations = document.select("ul.pages-view-video-models__OeBRr0 li").mapNotNull { li ->
            val modelLink = li.selectFirst("div.pages-view-video-model-title__jPOPZM a, a[href*=/onlyfans-creators/], a[href*=/onlyfans-models/]")
                ?: return@mapNotNull null
            val modelHref = fixUrlNull(modelLink.attr("href").trim()) ?: return@mapNotNull null
            val modelName = modelLink.text().trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (modelName.equals("Models", ignoreCase = true)) return@mapNotNull null
            val modelPoster = fixUrlNull(pickImage(li.selectFirst("img")))
            newTvSeriesSearchResponse(modelName, modelHref, TvType.NSFW) {
                this.posterUrl = modelPoster
                this.posterHeaders = currentImageHeaders
            }
        }

        val similarRecommendations = document.select("div#list_videos_similar_videos_items div.ui-card-root__0dWeQJ")
            .ifEmpty { document.select("div.ui-card-root__0dWeQJ") }
            .distinct()
            .mapNotNull { it.toSearchResult(posterHeadersMap = currentImageHeaders) }

        val recommendations = (castRecommendations + similarRecommendations)
            .filter { it.url != url }
            .distinctBy { it.url }

        val isSeries = url.contains("/onlyfans-creators/") || url.contains("/onlyfans-models/") || url.contains("/categories/")

        return if (isSeries) {
            val episodes = mutableListOf<Episode>()
            val lastPage = (document.select("ul.includes-pagination-list__0cyzaJ li a").mapNotNull {
                it.text().trim().toIntOrNull()
            }.maxOrNull() ?: 1).coerceAtMost(10)

            for (i in 1..lastPage) {
                val pageUrl = if (i == 1) url else "${url.removeSuffix("/")}/$i/"
                val pageDoc = if (i == 1) document else app.get(
                    pageUrl,
                    interceptor = cloudflareKiller,
                    headers = mapOf("Referer" to "$mainUrl/")
                ).document

                val cards = pageDoc.select("#list_videos_model_video_list_items .ui-card-video__Iv9u1W")
                    .ifEmpty { pageDoc.select(".ui-card-video__Iv9u1W, .ui-card-root__0dWeQJ") }

                cards.forEach { card ->
                    val epHref = fixUrlNull(card.selectFirst("a.ui-card-link__KxRw6l, a")?.attr("href"))
                    if (epHref != null && epHref.contains("/videos/")) {
                        episodes.add(newEpisode(epHref) {
                            this.name = card.selectFirst(".ui-card-title__igirYJ, .text-truncate")?.text()?.trim()
                            val epImgElement = card.selectFirst("img")
                            this.posterUrl = if (epImgElement != null) {
                                fixUrlNull(pickImage(epImgElement))
                            } else null
                        })
                    }
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes.distinctBy { it.data }) {
                this.posterUrl = mainPoster ?: actors.firstOrNull()?.image
                this.posterHeaders = currentImageHeaders
                this.plot = description
                this.tags = tags
                this.duration = duration
                this.year = year
                this.recommendations = recommendations
                addActors(actors)
            }
        } else {
            newMovieLoadResponse(title, url, TvType.NSFW, url) {
                this.posterUrl = mainPoster ?: actors.firstOrNull()?.image
                this.posterHeaders = currentImageHeaders
                this.plot = description
                this.duration = duration
                this.year = year
                this.tags = tags
                this.recommendations = recommendations
                addActors(actors)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d(tag, "loadLinks data = $data")
        val response = app.get(
            data,
            interceptor = cloudflareKiller,
            headers = mapOf("Referer" to "$mainUrl/")
        ).text

        val directOk = KtPlayerExtractor.getLinks(
            sourceName    = name,
            mainUrl       = mainUrl,
            pageUrl       = data,
            pageHtml      = response,
            cookieHeaders = cloudflareKiller.mediaHeaders(data),
            interceptor   = cloudflareKiller,
            callback      = callback
        )
        if (directOk) return true

        val embedUrl = Regex("""https?://[^'"\s]+/embed/\d+""").find(response)?.value
            ?: return false
        val embedHtml = app.get(
            embedUrl,
            interceptor = cloudflareKiller,
            headers = mapOf("Referer" to data)
        ).text

        return KtPlayerExtractor.getLinks(
            sourceName    = name,
            mainUrl       = mainUrl,
            pageUrl       = embedUrl,
            pageHtml      = embedHtml,
            cookieHeaders = cloudflareKiller.mediaHeaders(embedUrl),
            interceptor   = cloudflareKiller,
            callback      = callback
        )
    }
}
