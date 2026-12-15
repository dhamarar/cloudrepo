package com.asupan

import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean

class Asupan : MainAPI() {
    override var mainUrl = "https://asupan.my"
    override var name = "Asupan"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.NSFW)

    companion object {
        private const val TAG = "Asupan"
        private const val REQUEST_TIMEOUT_SECONDS = 25L
        private const val PER_SERVER_TIMEOUT_MS = 28_000L
        private const val CATEGORIES_CACHE_TTL_MS = 6 * 60 * 60 * 1000L
        private const val FALLBACK_RETRY_COOLDOWN_MS = 60 * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val EMBED_URL_REGEX = Regex("""(?:const|let|var)\s+embedUrl\s*=\s*["']([^"']+)["']""")
        private val DURATION_MMSS_REGEX = Regex("""^(\d+):(\d{2})$""")

        private val FALLBACK_CATEGORIES: List<Pair<String, String>> = listOf(
            "/kategori/bokep-alter" to "Bokep Alter",
            "/kategori/asia" to "Bokep Asia",
            "/kategori/bokep-asia" to "Bokep Asia (2)",
            "/kategori/bokep-barat" to "Bokep Barat",
            "/kategori/bokep-binor-stw" to "Bokep Binor / STW",
            "/kategori/binor" to "Bokep Binor Selingkuh",
            "/kategori/bule" to "Bokep Bule Dan Lokal",
            "/kategori/cantik" to "Bokep Cantik",
            "/kategori/bokep-hijab" to "Bokep Hijab",
            "/kategori/bokep-hot" to "Bokep Hot",
            "/kategori/bokep-indo" to "Bokep Indo",
            "/kategori/indonesia" to "Bokep Indonesia",
            "/kategori/bokep-jav" to "Bokep Jav",
            "/kategori/hijab-jilbab" to "Bokep Jilbab Atau Hijab",
            "/kategori/bokep-live" to "Bokep Live",
            "/kategori/bokep-ome" to "Bokep Ome TV",
            "/kategori/Bokep-onlyfans" to "Bokep Onlyfans",
            "/kategori/percakapan" to "Bokep Percakapan",
            "/kategori/bokep-percakapan" to "Bokep Percakapan (2)",
            "/kategori/premium" to "Bokep Premium",
            "/kategori/stw" to "Bokep STW",
            "/kategori/tante" to "Bokep Tante",
            "/kategori/telegram" to "Bokep Tele",
            "/kategori/bokep-threesome" to "Bokep Threesome / 3some",
            "/kategori/bokep-vcs" to "Bokep VCS",
            "/kategori/jav-sub-indo" to "Jav Sub Indo",
            "/kategori/Johntronx-Asian-Sex-Diary" to "Johntronx Asian Sex Diary",
            "/kategori/talent" to "Talent",
        )
    }

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/"
        )

    private val categoryLock = Any()

    @Volatile
    private var cachedMainPage: List<MainPageData>? = null

    @Volatile
    private var lastCategoryAttemptMs: Long = 0L

    @Volatile
    private var lastFetchSucceeded: Boolean = false

    override val mainPage: List<MainPageData>
        get() = getMainPageItems()

    private fun getMainPageItems(): List<MainPageData> {
        val now = System.currentTimeMillis()
        val cached = cachedMainPage
        if (cached != null) {
            val ttl = if (lastFetchSucceeded) CATEGORIES_CACHE_TTL_MS else FALLBACK_RETRY_COOLDOWN_MS
            if (now - lastCategoryAttemptMs < ttl) return cached
        }

        synchronized(categoryLock) {
            val innerNow = System.currentTimeMillis()
            val innerCached = cachedMainPage
            if (innerCached != null) {
                val ttl = if (lastFetchSucceeded) CATEGORIES_CACHE_TTL_MS else FALLBACK_RETRY_COOLDOWN_MS
                if (innerNow - lastCategoryAttemptMs < ttl) return innerCached
            }

            lastCategoryAttemptMs = innerNow
            val scraped = runCatching {
                runBlocking(Dispatchers.IO) {
                    withTimeoutOrNull(12_000L) {
                        scrapeCategories()
                    }
                }
            }.getOrNull().orEmpty()

            val categories = if (scraped.isNotEmpty()) {
                lastFetchSucceeded = true
                scraped
            } else {
                lastFetchSucceeded = false
                FALLBACK_CATEGORIES
            }

            val items = buildList {
                add("" to "Newest")
                addAll(categories)
            }

            val result = mainPageOf(*items.toTypedArray())
            cachedMainPage = result
            return result
        }
    }

    private suspend fun scrapeCategories(): List<Pair<String, String>> {
        val seenPaths = LinkedHashSet<String>()
        val labelCounts = HashMap<String, Int>()
        val list = mutableListOf<Pair<String, String>>()

        for (page in 1..5) {
            val pageUrl = if (page == 1) "$mainUrl/categories" else "$mainUrl/categories?page=$page"
            val doc = runCatching {
                app.get(pageUrl, headers = defaultHeaders, timeout = 10L).document
            }.getOrNull() ?: break

            val anchors = doc.select("main a[href^=/kategori/], div.grid a[href^=/kategori/]")
            if (anchors.isEmpty()) break

            for (anchor in anchors) {
                val rawHref = anchor.attr("href").trim()
                if (rawHref.isBlank()) continue
                val path = normalizeCategoryPath(rawHref)
                if (!seenPaths.add(path)) continue

                val rawLabel = anchor.selectFirst("h3")?.text()?.trim()
                    ?: anchor.selectFirst("img")?.attr("alt")?.trim()
                    ?: continue
                if (rawLabel.isBlank()) continue

                val count = (labelCounts[rawLabel] ?: 0) + 1
                labelCounts[rawLabel] = count
                val finalLabel = if (count == 1) rawLabel else "$rawLabel ($count)"
                list.add(path to finalLabel)
            }

            val hasNextPage = doc.selectFirst("a[href*=page=${page + 1}], nav a:contains(Next)") != null
            if (!hasNextPage) break
        }

        return list
    }

    private fun normalizeCategoryPath(rawHref: String): String {
        val withoutHost = rawHref.removePrefix(mainUrl).substringBefore("?").trimEnd('/')
        return if (withoutHost.startsWith("/")) withoutHost else "/$withoutHost"
    }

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

    // ---------------------------------------------------------------- Main Page

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = buildListingUrl(request.data, page)
        val document = getDocument(url)
        val items = parseVideoCards(document)
        val hasNext = hasNextPage(document, items.size)

        return newHomePageResponse(
            list = HomePageList(
                name = request.name,
                list = items,
                isHorizontalImages = true
            ),
            hasNext = hasNext
        )
    }

    private fun buildListingUrl(data: String, page: Int): String {
        val cleanPath = data.removePrefix(mainUrl).trim('/')
        return if (cleanPath.isEmpty()) {
            if (page <= 1) "$mainUrl/?sort=latest" else "$mainUrl/?page=$page&limit=20&sort=latest"
        } else {
            if (page <= 1) "$mainUrl/$cleanPath" else "$mainUrl/$cleanPath?page=$page"
        }
    }

    // ---------------------------------------------------------------- Search

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val clean = query.trim()
        if (clean.isEmpty()) return newSearchResponseList(emptyList(), false)

        val encoded = URLEncoder.encode(clean, "UTF-8")
        val url = if (page <= 1) {
            "$mainUrl/?search=$encoded"
        } else {
            "$mainUrl/?search=$encoded&page=$page"
        }
        val document = getDocument(url)
        val items = parseVideoCards(document)
        val hasNext = hasNextPage(document, items.size)
        return newSearchResponseList(items, hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // ---------------------------------------------------------------- Detail

    private data class LoadPayload(
        val pageUrl: String,
        val embedUrl: String,
        val downloadUrl: String
    )

    private fun extractEmbedAndDownloadUrls(document: Document): Pair<String, String> {
        val html = document.html()
        val rawEmbed = EMBED_URL_REGEX.find(html)?.groupValues?.get(1)
            ?.replace("\\/", "/")
            ?.trim()
            .orEmpty()
        val embedUrl = fixUrlNull(rawEmbed)
            ?: document.selectFirst("#video-iframe-wrapper iframe, iframe[src], iframe[data-src]")?.let { el ->
                fixUrlNull(el.attr("src").ifBlank { el.attr("data-src") })
            }.orEmpty()

        val downloadUrl = document.selectFirst("a[href*=/d/]")?.attr("href")
            ?.let { fixUrlNull(it) }
            .orEmpty()
            .ifBlank {
                if (embedUrl.contains("/e/")) embedUrl.replace("/e/", "/d/") else ""
            }

        return embedUrl to downloadUrl
    }

    private fun encodeLoadData(pageUrl: String, embedUrl: String, downloadUrl: String): String {
        if (embedUrl.isBlank() && downloadUrl.isBlank()) return pageUrl
        return JSONObject().apply {
            put("pageUrl", pageUrl)
            put("embedUrl", embedUrl)
            put("downloadUrl", downloadUrl)
        }.toString()
    }

    private fun decodeLoadData(data: String): LoadPayload {
        val trimmed = data.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                val obj = JSONObject(trimmed)
                LoadPayload(
                    pageUrl = obj.optString("pageUrl").trim(),
                    embedUrl = obj.optString("embedUrl").trim(),
                    downloadUrl = obj.optString("downloadUrl").trim()
                )
            }.getOrNull()
            if (parsed != null) return parsed
        }
        return LoadPayload(pageUrl = trimmed, embedUrl = "", downloadUrl = "")
    }

    override suspend fun load(url: String): LoadResponse {
        val document = getDocument(url)
        val title = document.selectFirst("nav ol li[aria-current=page]")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: "Asupan Video"

        val poster = fixUrlNull(
            document.selectFirst("#video-placeholder img")?.let { img ->
                img.attr("src").takeIf { it.isNotBlank() && !it.startsWith("data:") }
                    ?: img.attr("data-src").takeIf { it.isNotBlank() }
            }
                ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }
        )

        val plot = document.selectFirst("div.rounded-lg.border p")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[name=description]")?.attr("content")?.trim()

        val tags = document.select("main a[href^=/kategori/], main a[href^=/koleksi/]").mapNotNull {
            it.text().trim().removePrefix("#").takeIf { t -> t.isNotEmpty() }
        }.distinct()

        val durationMinutes = document.select("span.font-medium")
            .firstNotNullOfOrNull { el -> parseDurationMinutes(el.text().trim()) }

        val recommendations = parseVideoCards(document).filter { it.url != url }

        val (embedUrl, downloadUrl) = extractEmbedAndDownloadUrls(document)
        val payload = encodeLoadData(url, embedUrl, downloadUrl)

        return newMovieLoadResponse(title, url, TvType.NSFW, payload) {
            this.posterUrl = poster
            this.posterHeaders = defaultHeaders
            this.plot = plot
            this.tags = tags
            this.recommendations = recommendations
            if (durationMinutes != null) this.duration = durationMinutes
        }
    }

    // ---------------------------------------------------------------- Video Links

    private data class ServerCandidate(
        val label: String,
        val rawUrl: String,
        val innerUrl: String
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val decoded = decodeLoadData(data)
        val pageUrl = decoded.pageUrl.ifBlank { "$mainUrl/" }

        var embedUrl = decoded.embedUrl
        var downloadUrl = decoded.downloadUrl

        if (embedUrl.isBlank() && pageUrl.startsWith("http", ignoreCase = true)) {
            val pageDoc = runCatching { getDocument(pageUrl) }
                .onFailure { Log.e(TAG, "Failed to load page $pageUrl: ${it.message}") }
                .getOrNull() ?: return false
            val extracted = extractEmbedAndDownloadUrls(pageDoc)
            embedUrl = extracted.first
            if (downloadUrl.isBlank()) downloadUrl = extracted.second
        }

        if (embedUrl.isBlank() && downloadUrl.isBlank()) return false

        val serverCandidates = collectServerCandidates(embedUrl, downloadUrl, pageUrl)
        if (serverCandidates.isEmpty()) return false

        val foundLinks = AtomicBoolean(false)
        val callbackLock = Any()
        val refererForEmbed = embedUrl.ifBlank { pageUrl }

        serverCandidates.amap { server ->
            withTimeoutOrNull(PER_SERVER_TIMEOUT_MS) {
                extractSingleServer(
                    server = server,
                    embedReferer = refererForEmbed,
                    subtitleCallback = subtitleCallback,
                    callback = { link ->
                        foundLinks.set(true)
                        synchronized(callbackLock) {
                            callback(link)
                        }
                    }
                )
            }
        }

        return foundLinks.get()
    }

    private suspend fun collectServerCandidates(
        embedUrl: String,
        downloadUrl: String,
        pageReferer: String
    ): List<ServerCandidate> {
        val candidates = mutableListOf<ServerCandidate>()
        val seenInnerUrls = LinkedHashSet<String>()

        fun addCandidate(label: String, rawUrl: String) {
            val cleanRaw = rawUrl.trim()
            if (cleanRaw.isBlank() || cleanRaw.startsWith("about:", ignoreCase = true)) return
            val inner = unwrapBigdoodProxyUrl(cleanRaw)
            if (seenInnerUrls.add(inner)) {
                candidates.add(ServerCandidate(label = label, rawUrl = cleanRaw, innerUrl = inner))
            }
        }

        if (embedUrl.isNotBlank()) {
            val embedDoc = runCatching {
                app.get(
                    embedUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to pageReferer
                    ),
                    timeout = REQUEST_TIMEOUT_SECONDS
                ).document
            }.onFailure { e ->
                Log.w(TAG, "Failed fetching embed page $embedUrl: ${e.message}")
            }.getOrNull()

            if (embedDoc != null) {
                // 7 server di dropdown .mirror-option
                embedDoc.select(".mirror-options button.mirror-option, button.mirror-option[data-url]").forEachIndexed { idx, btn ->
                    val rawUrl = btn.attr("data-url").trim()
                    val btnText = btn.text().trim().ifBlank { "Server ${idx + 1}" }
                    addCandidate(btnText, rawUrl)
                }

                // Single-server video via iframe#videoFrame[data-source] atau [src]
                val frame = embedDoc.selectFirst("iframe#videoFrame, iframe")
                if (frame != null) {
                    val dataSource = frame.attr("data-source").trim()
                    if (dataSource.isNotBlank()) addCandidate("Server 1", dataSource)
                    val src = frame.attr("src").trim()
                    if (src.isNotBlank()) addCandidate("Server 1", src)
                }
            }
        }

        // Fallback dari halaman download /d/<id> jika daftar mirror belum terisi
        val effectiveDownloadUrl = downloadUrl.ifBlank {
            if (embedUrl.contains("/e/")) embedUrl.replace("/e/", "/d/") else ""
        }
        if (candidates.isEmpty() && effectiveDownloadUrl.isNotBlank()) {
            val dlDoc = runCatching {
                app.get(
                    effectiveDownloadUrl,
                    headers = mapOf(
                        "User-Agent" to USER_AGENT,
                        "Referer" to pageReferer
                    ),
                    timeout = REQUEST_TIMEOUT_SECONDS
                ).document
            }.getOrNull()

            dlDoc?.select("a.download-btn[href]")?.forEachIndexed { idx, a ->
                val href = a.attr("href").trim()
                if (href.startsWith("http", ignoreCase = true)) {
                    addCandidate("Server ${idx + 1}", href)
                }
            }
        }

        // Jika embedUrl bukan bigdood wrapper (langsung ke provider), tambahkan langsung
        if (candidates.isEmpty() && embedUrl.isNotBlank() && !embedUrl.contains("bigdood.asia", ignoreCase = true)) {
            addCandidate("Server 1", embedUrl)
        }

        return candidates
    }

    private suspend fun extractSingleServer(
        server: ServerCandidate,
        embedReferer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val inner = server.innerUrl
        val serverNum = server.label.ifBlank { "Server" }
        var emitted = false
        val trackedCallback: (ExtractorLink) -> Unit = { link ->
            emitted = true
            callback(link)
        }

        runCatching {
            when {
                inner.contains("peeplayer.com", ignoreCase = true) ||
                    inner.contains("peestream.com", ignoreCase = true) -> {
                    PeeplayerExtractor().extractWithSource(
                        url = server.rawUrl,
                        sourceLabel = "$serverNum - PeePlayer",
                        callback = trackedCallback
                    )
                }

                inner.contains("firestream.to", ignoreCase = true) -> {
                    FirestreamExtractor().extractWithSource(
                        url = server.rawUrl,
                        referer = embedReferer,
                        sourceLabel = "$serverNum - FireStream",
                        callback = trackedCallback
                    )
                }

                inner.contains("vidara.so", ignoreCase = true) ||
                    inner.contains("vidara.to", ignoreCase = true) ||
                    inner.contains("bnvcq8s.com", ignoreCase = true) -> {
                    VidaraExtractor().extractWithSource(
                        url = server.rawUrl,
                        sourceLabel = "$serverNum - Vidara",
                        callback = trackedCallback
                    )
                }

                inner.contains("embedorigin.cc", ignoreCase = true) ||
                    inner.contains("streamorigin.cc", ignoreCase = true) -> {
                    EmbedOriginExtractor().extractWithSource(
                        url = server.rawUrl,
                        referer = embedReferer,
                        sourceLabel = "$serverNum - EmbedOrigin",
                        callback = trackedCallback
                    )
                }

                inner.contains("bysedikamoum.com", ignoreCase = true) ||
                    inner.contains("ystream.id", ignoreCase = true) -> {
                    ByseExtractor().extractWithSource(
                        url = server.rawUrl,
                        sourceLabel = "$serverNum - Byse",
                        callback = trackedCallback
                    )
                }

                inner.contains("lplaygo.com", ignoreCase = true) ||
                    inner.contains("lulustream.com", ignoreCase = true) ||
                    inner.contains("luluvdo.com", ignoreCase = true) -> {
                    LplaygoExtractor().extractWithSource(
                        url = server.rawUrl,
                        referer = embedReferer,
                        sourceLabel = "$serverNum - LPlayGo",
                        callback = trackedCallback
                    )
                }

                inner.contains("playmogo.com", ignoreCase = true) -> {
                    PlaymogoExtractor().extractWithSource(
                        url = server.rawUrl,
                        referer = embedReferer,
                        sourceLabel = "$serverNum - Playmogo",
                        callback = trackedCallback
                    )
                }

                else -> {
                    if (server.rawUrl.contains("player.bigdood.asia/p/", ignoreCase = true)) {
                        BigdoodProxyExtractor.resolveViaBigdoodApi(
                            targetUrl = server.rawUrl,
                            sourceLabel = serverNum,
                            callback = trackedCallback
                        )
                    }
                    if (!emitted) {
                        loadExtractor(inner, referer = embedReferer, subtitleCallback, trackedCallback)
                    }
                }
            }

            if (!emitted) {
                loadExtractor(inner, referer = embedReferer, subtitleCallback, trackedCallback)
            }
        }.onFailure { e ->
            Log.w(TAG, "Server ${server.label} ($inner) failed: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- Helpers

    private fun parseVideoCards(document: Document): List<SearchResponse> {
        val gridCards = document.select("#videos-grid article.video-card")
        val cards = if (gridCards.isNotEmpty()) gridCards else document.select("article.video-card")
        return cards.mapNotNull { it.toSearchResult() }.distinctBy { it.url }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val anchor = selectFirst("a[href]") ?: return null
        val href = fixUrlNull(anchor.attr("href")) ?: return null
        val title = selectFirst("h3.video-card-title")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: selectFirst("img")?.attr("alt")?.trim()?.takeIf { it.isNotBlank() }
            ?: anchor.attr("title").trim().takeIf { it.isNotBlank() }
            ?: return null

        val img = selectFirst("img")
        val poster = fixUrlNull(
            img?.attr("data-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                ?: img?.attr("data-original")?.takeIf { it.isNotBlank() }
                ?: img?.attr("src")?.takeIf { it.isNotBlank() && !it.startsWith("data:") }
        )

        val quality = selectFirst(".badge-hd")?.text()?.trim().orEmpty()

        return newMovieSearchResponse(title, href, TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = defaultHeaders
            if (quality.isNotEmpty()) addQuality(quality)
        }
    }

    private fun hasNextPage(document: Document, itemCount: Int): Boolean {
        if (document.selectFirst("a[rel=next], nav a:contains(Next)") != null) return true
        return itemCount >= 20
    }

    private fun parseDurationMinutes(value: String): Int? {
        val m = DURATION_MMSS_REGEX.find(value) ?: return null
        val minutes = m.groupValues[1].toIntOrNull() ?: return null
        val seconds = m.groupValues[2].toIntOrNull() ?: 0
        val totalSeconds = minutes * 60 + seconds
        if (totalSeconds <= 0) return null
        return maxOf(1, (totalSeconds + 30) / 60)
    }
}
