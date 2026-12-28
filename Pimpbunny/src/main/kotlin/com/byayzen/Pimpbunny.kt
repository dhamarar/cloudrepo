// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

import com.lagradost.api.Log
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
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

    private data class ModelInfo(
        val name: String,
        val url: String,
        val image: String? = null
    )

    private fun normalizeUrl(url: String): String = url.trim().trimEnd('/')

    // Android 11 AVIF cozemiyor; ?format=avif&quality=100 kalkinca duz .jpg gelir.
    private fun stripAvif(url: String?): String? =
        url?.replace(Regex("[?&]format=avif(&quality=\\d+)?"), "")

    // attr() eksik ozellikte "" doner (null degil), bu yuzden ?: zinciri calismaz; ilk dolu olani sec.
    private fun pickImage(img: Element?): String? = stripAvif(rawPickImage(img))

    private fun rawPickImage(img: Element?): String? {
        if (img == null) return null
        for (a in listOf("data-original", "data-src", "data-webp", "data-lazy-src", "data-thumb", "src")) {
            val v = img.attr(a).trim()
            if (v.isNotEmpty() && !v.startsWith("data:")) return v
        }
        return listOf("data-srcset", "srcset").map { img.attr(it).trim() }.firstOrNull { it.isNotEmpty() }
            ?.substringBefore(",")?.trim()?.substringBefore(" ")?.takeIf { it.isNotEmpty() && !it.startsWith("data:") }
    }

    private fun unwrapAstroValue(value: Any?): Any? {
        if (value !is JSONArray || value.length() != 2) return value
        return when (value.optInt(0, -1)) {
            0 -> unwrapAstroValue(value.opt(1))
            1 -> (value.opt(1) as? JSONArray) ?: value
            else -> value
        }
    }

    private fun isModelProfileHref(href: String): Boolean {
        val normalized = normalizeUrl(href)
        return (normalized.contains("/onlyfans-creators/") || normalized.contains("/onlyfans-models/")) &&
            normalized != "$mainUrl/onlyfans-creators" &&
            normalized != "$mainUrl/onlyfans-models"
    }

    private fun extractVideoModels(document: Document): List<ModelInfo> {
        val byUrl = LinkedHashMap<String, ModelInfo>()

        fun upsert(url: String, name: String?, image: String?) {
            val key = normalizeUrl(url)
            val cleanName = name?.trim()?.takeIf {
                it.isNotEmpty() &&
                    !it.equals("Models", ignoreCase = true) &&
                    !it.equals("Subscribe", ignoreCase = true) &&
                    !it.equals("Message", ignoreCase = true)
            }
            val existing = byUrl[key]
            if (existing == null) {
                byUrl[key] = ModelInfo(
                    name = cleanName.orEmpty(),
                    url = url,
                    image = image
                )
            } else {
                byUrl[key] = existing.copy(
                    name = existing.name.ifEmpty { cleanName.orEmpty() },
                    image = existing.image ?: image
                )
            }
        }

        // Astro ScrollArea: thumbnail ve isim ayri <a> etiketlerinde oldugu icin URL bazli birlestirilir.
        document.select("astro-island[opts*=ScrollArea] a[href*=/onlyfans-creators/], astro-island[opts*=ScrollArea] a[href*=/onlyfans-models/]")
            .forEach { anchor ->
                val href = fixUrlNull(anchor.attr("href").trim()) ?: return@forEach
                if (!isModelProfileHref(href)) return@forEach
                val img = anchor.selectFirst("img")
                val image = fixUrlNull(pickImage(img))
                val name = anchor.text().trim().takeIf { it.isNotEmpty() }
                    ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
                upsert(href, name, image)
            }

        if (byUrl.values.none { it.name.isNotEmpty() }) {
            document.select("ul.pages-view-video-models__OeBRr0 li").forEach { li ->
                val modelLink = li.selectFirst("div.pages-view-video-model-title__jPOPZM a, a[href*=/onlyfans-creators/], a[href*=/onlyfans-models/]")
                    ?: return@forEach
                val modelHref = fixUrlNull(modelLink.attr("href").trim()) ?: return@forEach
                if (!isModelProfileHref(modelHref)) return@forEach
                val modelName = modelLink.text().trim().takeIf { it.isNotEmpty() } ?: return@forEach
                val modelPoster = fixUrlNull(pickImage(li.selectFirst("img")))
                upsert(modelHref, modelName, modelPoster)
            }
        }

        if (byUrl.values.none { it.name.isNotEmpty() }) {
            document.select("astro-island[opts*=SimilarList][props]").forEach { island ->
                runCatching {
                    val props = JSONObject(island.attr("props"))
                    val modelsNode = unwrapAstroValue(props.opt("models")) as? JSONArray ?: return@forEach
                    for (i in 0 until modelsNode.length()) {
                        val item = unwrapAstroValue(modelsNode.opt(i)) as? JSONObject ?: continue
                        val slug = (unwrapAstroValue(item.opt("slug")) as? String)?.trim()?.trim('/')
                            ?.takeIf { it.isNotEmpty() } ?: continue
                        val modelName = (unwrapAstroValue(item.opt("name")) as? String)?.trim()
                            ?.takeIf { it.isNotEmpty() } ?: continue
                        val thumb = (unwrapAstroValue(item.opt("thumbnailUrl")) as? String)?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        upsert(
                            url = "$mainUrl/onlyfans-creators/$slug/",
                            name = modelName,
                            image = fixUrlNull(stripAvif(thumb))
                        )
                    }
                }.onFailure {
                    Log.d(tag, "Failed parsing SimilarList models: ${it.message}")
                }
            }
        }

        return byUrl.values.filter { it.name.isNotEmpty() }
    }

    private fun Element.extractVideoFromAnchor(posterHeadersMap: Map<String, String>): SearchResponse? {
        val rawHref = this.attr("href").trim()
        if (rawHref.isEmpty() || rawHref.contains("?")) return null
        if (!rawHref.startsWith("/") && !rawHref.startsWith(mainUrl)) return null

        val href = fixUrlNull(rawHref) ?: return null
        val normalized = normalizeUrl(href)
        if (!normalized.contains("/videos/") || normalized == "$mainUrl/videos") return null

        val titleEl = this.selectFirst(".ui-card-title__igirYJ, .text-truncate")
        val img = this.selectFirst("img.ui-card-thumbnail__8dZcLX, img")
        val title = titleEl?.attr("title")?.trim()?.takeIf { it.isNotEmpty() }
            ?: titleEl?.text()?.trim()?.takeIf { it.isNotEmpty() }
            ?: img?.attr("alt")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null

        val posterUrl = fixUrlNull(pickImage(img))
        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.posterHeaders = posterHeadersMap
        }
    }

    private fun extractVideoCards(
        document: Document,
        posterHeadersMap: Map<String, String>
    ): List<SearchResponse> {
        val astroCards = document.select("a.b6m-video")
            .mapNotNull { it.extractVideoFromAnchor(posterHeadersMap) }
        if (astroCards.isNotEmpty()) {
            return astroCards.distinctBy { normalizeUrl(it.url) }
        }

        val legacyCards = document.select("div#list_videos_similar_videos_items div.ui-card-root__0dWeQJ, #list_videos_model_video_list_items .ui-card-video__Iv9u1W, div.ui-card-root__0dWeQJ")
            .mapNotNull { it.toSearchResult(isModel = false, posterHeadersMap = posterHeadersMap) }
        if (legacyCards.isNotEmpty()) {
            return legacyCards.distinctBy { normalizeUrl(it.url) }
        }

        return document.select("a[href*=/videos/]:has(img)")
            .mapNotNull { it.extractVideoFromAnchor(posterHeadersMap) }
            .distinctBy { normalizeUrl(it.url) }
    }

    private fun Element.toSearchResult(
        isModel: Boolean = true,
        posterHeadersMap: Map<String, String> = imageHeaders()
    ): SearchResponse? {
        if (this.hasClass("item--adv-thumb") || this.hasClass("js-adv-thumb-item") || this.hasClass("is-adv-randomized") || this.selectFirst("div.qualtiy:contains(AD)") != null) return null
        val anchor = this.selectFirst("a.ui-card-link__KxRw6l, a.b6m-video, a")
        val rawHref = anchor?.attr("href")?.trim() ?: return null
        if (rawHref.isEmpty()) return null
        if (!rawHref.startsWith("/") && !rawHref.startsWith(mainUrl)) return null

        val href = fixUrlNull(rawHref) ?: return null
        val normalized = normalizeUrl(href)
        if (normalized == mainUrl || normalized == "$mainUrl/videos" || normalized == "$mainUrl/onlyfans-creators" || normalized == "$mainUrl/categories") {
            return null
        }

        val title = anchor.selectFirst(".ui-card-title__igirYJ, .text-truncate")?.text()?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: this.selectFirst(".ui-card-title__igirYJ, .text-truncate")?.text()?.trim()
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

        val isSeries = url.contains("/onlyfans-creators/") || url.contains("/onlyfans-models/") || url.contains("/categories/")
        val currentImageHeaders = imageHeaders()
        val currentNormalized = normalizeUrl(url)

        val videoModels = if (isSeries) emptyList() else extractVideoModels(document)

        val actors = if (isSeries) {
            document.select("div.blocks-model-view-title__7xX3ZF").mapNotNull {
                val actorName = it.selectFirst("h1, a")?.text()?.trim() ?: return@mapNotNull null
                if (actorName.equals("Models", ignoreCase = true) || actorName.isEmpty()) return@mapNotNull null
                val image = fixUrlNull(pickImage(it.selectFirst("img")))
                Actor(actorName, image)
            }.ifEmpty {
                document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { listOf(Actor(it, mainPoster)) } ?: emptyList()
            }.distinct()
        } else {
            videoModels.map { Actor(it.name, it.image) }.ifEmpty {
                Regex("""video_models:\s*['"]([^'"]+)['"]""").find(document.html())?.groupValues?.get(1)?.split(",")?.mapNotNull {
                    val n = it.trim()
                    if (n.isNotEmpty()) Actor(n) else null
                } ?: emptyList()
            }.distinct()
        }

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

                val legacyCards = pageDoc.select("#list_videos_model_video_list_items .ui-card-video__Iv9u1W")
                    .ifEmpty { pageDoc.select(".ui-card-video__Iv9u1W, .ui-card-root__0dWeQJ") }

                if (legacyCards.isNotEmpty()) {
                    legacyCards.forEach { card ->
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
                } else {
                    pageDoc.select("a.b6m-video")
                        .ifEmpty { pageDoc.select("a[href*=/videos/]:has(img)") }
                        .forEach { anchor ->
                            val video = anchor.extractVideoFromAnchor(currentImageHeaders) ?: return@forEach
                            episodes.add(newEpisode(video.url) {
                                this.name = video.name
                                this.posterUrl = video.posterUrl
                            })
                        }
                }
            }

            newTvSeriesLoadResponse(title, url, TvType.NSFW, episodes.distinctBy { normalizeUrl(it.data) }) {
                this.posterUrl = mainPoster ?: actors.firstOrNull()?.image
                this.posterHeaders = currentImageHeaders
                this.plot = description
                this.tags = tags
                this.duration = duration
                this.year = year
                addActors(actors)
            }
        } else {
            val castRecommendations = videoModels.map { model ->
                newTvSeriesSearchResponse(model.name, model.url, TvType.NSFW) {
                    this.posterUrl = model.image
                    this.posterHeaders = currentImageHeaders
                }
            }

            // Rekomendasi video diambil dari halaman model terkait (bila ada), bukan hanya similar videos.
            val modelVideoRecommendations = videoModels.take(2).flatMap { model ->
                runCatching {
                    val modelResp = app.get(
                        model.url,
                        interceptor = cloudflareKiller,
                        headers = mapOf("Referer" to url)
                    )
                    if (modelResp.code !in 200..299) {
                        Log.d(tag, "Model recommendations fetch failed for ${model.url} with HTTP ${modelResp.code}")
                        emptyList()
                    } else {
                        extractVideoCards(modelResp.document, currentImageHeaders)
                    }
                }.getOrElse {
                    Log.d(tag, "Model recommendations fetch error for ${model.url}: ${it.message}")
                    emptyList()
                }
            }.filter { normalizeUrl(it.url) != currentNormalized }
                .distinctBy { normalizeUrl(it.url) }

            val recommendedVideos = modelVideoRecommendations.ifEmpty {
                extractVideoCards(document, currentImageHeaders)
                    .filter { normalizeUrl(it.url) != currentNormalized }
            }

            val recommendations = (castRecommendations + recommendedVideos)
                .filter { normalizeUrl(it.url) != currentNormalized }
                .distinctBy { normalizeUrl(it.url) }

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
