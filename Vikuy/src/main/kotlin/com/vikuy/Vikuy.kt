package com.vikuy

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrl
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

class Vikuy : MainAPI() {

    companion object {
        private const val DEFAULT_DOMAIN = "https://vikuy.click"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private val AGE_CSRF_REGEX = Regex("""name=["']vz_age_csrf["']\s+value=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
    }

    override var mainUrl = DEFAULT_DOMAIN
    override var name = "Vikuy"
    override val hasMainPage = true
    override var lang = "id"
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.NSFW)

    @Volatile
    private var sessionCookie: String? = null
    private val ageGateMutex = Mutex()

    private val defaultHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/",
        )

    private fun buildHeaders(
        referer: String = "$mainUrl/",
        includeCookie: Boolean = true
    ): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Referer", referer)
        if (includeCookie) {
            sessionCookie?.takeIf { it.isNotBlank() }?.let { put("Cookie", it) }
        }
    }

    private fun extractCookieHeader(res: NiceResponse, fallback: String? = null): String? {
        val merged = LinkedHashMap<String, String>()
        fallback?.split(";")?.forEach { pair ->
            val name = pair.substringBefore("=", "").trim()
            val value = pair.substringAfter("=", "").trim()
            if (name.isNotEmpty() && value.isNotEmpty()) merged[name] = value
        }
        val setCookies = runCatching { res.okhttpResponse.headers("Set-Cookie") }.getOrDefault(emptyList())
        if (setCookies.isNotEmpty()) {
            setCookies.forEach { raw ->
                val pair = raw.substringBefore(";").trim()
                val name = pair.substringBefore("=", "").trim()
                val value = pair.substringAfter("=", "").trim()
                if (name.isNotEmpty()) {
                    if (value.isNotEmpty()) merged[name] = value else merged.remove(name)
                }
            }
        } else {
            res.cookies.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) merged[k] = v
            }
        }
        return merged.entries.takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun isAgeGate(res: NiceResponse): Boolean {
        val body = res.text
        if (res.code == 403 && (
                body.contains("vz_age_action", ignoreCase = true) ||
                    body.contains("vz_age_csrf", ignoreCase = true) ||
                    body.contains("Age confirmation required", ignoreCase = true)
                )
        ) {
            return true
        }
        return body.contains("name=\"vz_age_csrf\"", ignoreCase = true) &&
            body.contains("vz_age_action", ignoreCase = true)
    }

    private suspend fun confirmAgeGateLocked(targetUrl: String, initialGateRes: NiceResponse? = null): Boolean {
        val gateUrl = if (initialGateRes != null && AGE_CSRF_REGEX.containsMatchIn(initialGateRes.text)) {
            targetUrl
        } else {
            "$mainUrl/explore.php?tab=latest&safe=0"
        }

        val gateRes = if (initialGateRes != null && AGE_CSRF_REGEX.containsMatchIn(initialGateRes.text)) {
            initialGateRes
        } else {
            runCatching {
                app.get(gateUrl, headers = buildHeaders(referer = "$mainUrl/", includeCookie = false))
            }.getOrNull() ?: return false
        }

        val csrf = AGE_CSRF_REGEX.find(gateRes.text)?.groupValues?.get(1) ?: return false
        val preCookie = extractCookieHeader(gateRes, fallback = sessionCookie)

        val confirmHeaders = buildMap {
            put("User-Agent", USER_AGENT)
            put("Referer", gateUrl)
            put("Origin", mainUrl)
            put("Content-Type", "application/x-www-form-urlencoded")
            if (!preCookie.isNullOrBlank()) put("Cookie", preCookie)
        }

        val postRes = runCatching {
            app.post(
                url = gateUrl,
                data = mapOf(
                    "vz_age_csrf" to csrf,
                    "vz_age_action" to "confirm"
                ),
                headers = confirmHeaders,
                allowRedirects = false
            )
        }.getOrNull() ?: return false

        val confirmedCookie = extractCookieHeader(postRes, fallback = preCookie)
        runCatching { postRes.okhttpResponse.close() }
        if (confirmedCookie.isNullOrBlank()) return false
        sessionCookie = confirmedCookie
        return true
    }

    private suspend fun getWithAgeGate(
        url: String,
        referer: String = "$mainUrl/"
    ): NiceResponse {
        val initialCookie = sessionCookie
        val firstRes = app.get(url, headers = buildHeaders(referer))
        if (!isAgeGate(firstRes)) return firstRes

        return ageGateMutex.withLock {
            val latestCookie = sessionCookie
            if (!latestCookie.isNullOrBlank() && latestCookie != initialCookie) {
                val retryRes = app.get(url, headers = buildHeaders(referer))
                if (!isAgeGate(retryRes)) return@withLock retryRes
            }
            if (confirmAgeGateLocked(url, firstRes)) {
                app.get(url, headers = buildHeaders(referer))
            } else {
                firstRes
            }
        }
    }

    override val mainPage = mainPageOf(
        "explore.php?tab=latest&safe=0" to "Terbaru",
        "explore.php?tab=latest" to "Terbaru (Safe Search)",
    )

    // ---------------------------------------------------------------- Main Page

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val url = if (page <= 1) {
            "$mainUrl/${request.data}"
        } else {
            "$mainUrl/${request.data}${separator}page=$page"
        }

        val document = getWithAgeGate(url).document
        val items = parseCards(document)
        val hasNext = document.selectFirst("a[aria-label='Next page'], a.page-link[href*='page=']") != null

        return newHomePageResponse(request.name, items, hasNext = hasNext && items.isNotEmpty())
    }

    // ---------------------------------------------------------------- Search

    override suspend fun search(query: String): List<SearchResponse> {
        return search(query, 1).items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val clean = query.trim()
        if (clean.isEmpty()) return newSearchResponseList(emptyList(), false)

        val results = mutableListOf<SearchResponse>()

        // 1. Coba pencarian profil uploader / creator (contoh: 'thegoat', 'lupachin536')
        val userSlug = clean.lowercase().replace(" ", "")
        runCatching {
            val userUrl = "$mainUrl/user.php?u=$userSlug${if (page > 1) "&page=$page" else ""}"
            val userDoc = getWithAgeGate(userUrl).document
            results.addAll(parseCards(userDoc))
        }

        // 2. Coba endpoint explore.php?q=... (jika backend server memperbaiki query SQL)
        if (results.isEmpty()) {
            runCatching {
                val encoded = URLEncoder.encode(clean, "UTF-8")
                val searchUrl = "$mainUrl/explore.php?tab=latest&q=$encoded${if (page > 1) "&page=$page" else ""}"
                val res = getWithAgeGate(searchUrl)
                if (res.code in 200..399) {
                    results.addAll(parseCards(res.document))
                }
            }
        }

        // 3. Fallback: pencarian lokal dari explore terbaru (mencocokkan judul video)
        if (results.isEmpty() && page <= 2) {
            runCatching {
                val exploreUrl = "$mainUrl/explore.php?tab=latest&safe=0&page=$page"
                val exploreDoc = getWithAgeGate(exploreUrl).document
                val filtered = parseCards(exploreDoc).filter {
                    it.name.contains(clean, ignoreCase = true)
                }
                results.addAll(filtered)
            }
        }

        val distinct = results.distinctBy { it.url }
        return newSearchResponseList(distinct, distinct.isNotEmpty())
    }

    // ---------------------------------------------------------------- Load

    override suspend fun load(url: String): LoadResponse {
        val document = getWithAgeGate(url).document

        val title = document.selectFirst(".video-title-big")?.text()?.trim()
            ?: document.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: document.selectFirst("title")?.text()?.replace(Regex("""\s*-\s*Vikuy.*"""), "")?.trim()
            ?: "Video"

        val poster = document.selectFirst("video#mainVid")?.attr("poster")?.takeIf { it.isNotBlank() }
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")?.takeIf { it.isNotBlank() }

        val uploader = document.selectFirst(".uploader-name")?.text()?.trim()
        val handle = document.selectFirst(".uploader-handle")?.text()?.trim()
        val desc = document.selectFirst(".watch-description")?.text()?.trim()
        val durText = document.selectFirst("#timeDisplay, span.time-display, span.duration-badge, .video-duration")?.text()?.trim()

        val durationMinutes: Int? = if (!durText.isNullOrBlank()) {
            val parts = durText.split(":").mapNotNull { it.trim().toIntOrNull() }
            val totalSec = when (parts.size) {
                3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                2 -> parts[0] * 60 + parts[1]
                1 -> parts[0]
                else -> null
            }
            if (totalSec != null && totalSec > 0) {
                maxOf(1, (totalSec + 30) / 60)
            } else null
        } else null

        val plot = buildString {
            if (!durText.isNullOrBlank()) {
                append("Durasi: $durText")
            }
            if (!desc.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append(desc)
            }
            if (!uploader.isNullOrBlank()) {
                if (isNotEmpty()) append("\n\n")
                append("Uploader: $uploader")
                if (!handle.isNullOrBlank()) append(" ($handle)")
            }
        }.takeIf { it.isNotBlank() }

        val recommendations = document.select("a.related-card").mapNotNull { card ->
            val href = card.attr("href").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val relTitle = card.selectFirst(".related-title")?.text()?.trim() ?: return@mapNotNull null
            val relPoster = card.selectFirst(".related-thumb img")?.attr("src")?.takeIf { it.isNotBlank() }
            newMovieSearchResponse(relTitle, fixUrl(href), TvType.NSFW) {
                this.posterUrl = relPoster?.let { fixUrlNull(it) }
                this.posterHeaders = defaultHeaders
            }
        }

        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            this.posterUrl = poster?.let { fixUrlNull(it) }
            this.posterHeaders = defaultHeaders
            this.plot = plot
            this.duration = durationMinutes
            this.recommendations = recommendations
        }
    }

    // ---------------------------------------------------------------- Load Links

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // 1. Ambil URL video mentah
        val rawVideoUrl: String? = if (data.contains(".mp4") || data.contains(".m3u8")) {
            data
        } else {
            val document = getWithAgeGate(data).document
            val fromVideo = document.selectFirst(
                "video#mainVid source[src], video source[src], video#mainVid[src], video[src]"
            )?.attr("src")?.takeIf { it.isNotBlank() }

            if (fromVideo != null) {
                fromVideo
            } else {
                // Cadangan: coba halaman unduhan jika <source> tidak ada di player
                val videoId = data.substringAfter("v=", "").substringBefore("&")
                if (videoId.isNotBlank()) {
                    val dlDoc = getWithAgeGate("$mainUrl/download.php?v=$videoId", referer = data).document
                    dlDoc.selectFirst("a[href*='serve_video.php']")?.attr("href")?.takeIf { it.isNotBlank() }
                } else null
            }
        }

        if (rawVideoUrl.isNullOrBlank()) return false

        val fullRawUrl = fixUrl(rawVideoUrl)

        // 2. Jika melalui serve_video.php, ikuti 302 redirect dengan Range minimal (bytes=0-1)
        val finalStreamUrl: String = if (fullRawUrl.contains("serve_video.php")) {
            runCatching {
                val rangeHeaders = buildHeaders(referer = data) + mapOf("Range" to "bytes=0-1")
                val firstRes = app.get(
                    url = fullRawUrl,
                    headers = rangeHeaders,
                    allowRedirects = false
                )
                val firstCode = firstRes.code
                val firstLoc = firstRes.headers["Location"] ?: firstRes.headers["location"]
                runCatching { firstRes.okhttpResponse.close() }

                val (code, loc) = if (firstCode == 403 || firstCode == 401) {
                    ageGateMutex.withLock {
                        confirmAgeGateLocked("$mainUrl/explore.php?tab=latest&safe=0")
                    }
                    val retryRes = app.get(
                        url = fullRawUrl,
                        headers = buildHeaders(referer = data) + mapOf("Range" to "bytes=0-1"),
                        allowRedirects = false
                    )
                    val retryCode = retryRes.code
                    val retryLoc = retryRes.headers["Location"] ?: retryRes.headers["location"]
                    runCatching { retryRes.okhttpResponse.close() }
                    retryCode to retryLoc
                } else {
                    firstCode to firstLoc
                }
                if (code in 300..399 && !loc.isNullOrBlank()) fixUrl(loc) else fullRawUrl
            }.getOrDefault(fullRawUrl)
        } else {
            fullRawUrl
        }

        val isM3u8 = finalStreamUrl.contains(".m3u8")
        val streamHeaders = buildHeaders(
            referer = "$mainUrl/",
            includeCookie = finalStreamUrl.contains("serve_video.php")
        )
        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = this.name,
                url = finalStreamUrl,
                type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = "$mainUrl/"
                this.headers = streamHeaders
                this.quality = Qualities.P720.value
            }
        )

        return true
    }

    // ---------------------------------------------------------------- Helpers

    private fun Element.toSearchResult(): SearchResponse? {
        val href = when {
            tagName().equals("a", ignoreCase = true) -> attr("href")
            else -> selectFirst("a[href*=/watch?v=]")?.attr("href")
                ?: selectFirst("a[href*=/watch]")?.attr("href")
                ?: selectFirst("a")?.attr("href")
        }?.takeIf { it.isNotBlank() } ?: return null

        val title = selectFirst(".video-title")?.text()?.trim()
            ?: selectFirst("h2, h3")?.text()?.trim()
            ?: return null

        val poster = selectFirst(".video-thumb img, img")?.let { img ->
            val src = img.attr("src").ifBlank { img.attr("data-src") }
            src.takeIf { it.isNotBlank() && !it.endsWith(".mp4") }
        }?.let { fixUrlNull(it) }

        return newMovieSearchResponse(title, fixUrl(href), TvType.NSFW) {
            this.posterUrl = poster
            this.posterHeaders = defaultHeaders
        }
    }

    private fun parseCards(document: Document): List<SearchResponse> =
        document.select(".video-card").mapNotNull { it.toSearchResult() }
}
