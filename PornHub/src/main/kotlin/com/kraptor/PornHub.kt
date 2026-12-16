// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.kraptor

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.api.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.utils.*
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.mozilla.javascript.Context
import org.mozilla.javascript.Scriptable
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

class PornHub : MainAPI() {
    override var mainUrl              = "https://www.pornhub.com"
    override var name                 = "PornHub"
    override val hasMainPage          = true
    override var lang                 = "en"
    override val hasQuickSearch       = false
    override val supportedTypes       = setOf(TvType.NSFW)

    private val sessionMutex = Mutex()
    private val runtimeCookies = ConcurrentHashMap<String, String>()

    @Volatile
    private var feedsAjaxUrl: String? = null
    @Volatile
    private var feedsAjaxMethod: String = "POST"
    @Volatile
    private var feedsMaxPage: Int? = null
    @Volatile
    private var feedsLiuId: String? = null
    @Volatile
    private var feedsSentTab: Boolean = false
    @Volatile
    private var feedsNextPageHref: String? = null
    @Volatile
    private var feedsPage1Urls: Set<String> = emptySet()
    @Volatile
    private var feedsLastPageUrls: Set<String> = emptySet()
    @Volatile
    private var feedsServerPage: Int = 1
    private val feedsSeenUrls = ConcurrentHashMap.newKeySet<String>()

    private fun currentUserAgent(): String =
        PornHubSettings.getUserAgent()

    private fun buildRequestHeaders(
        referer: String? = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap()
    ): Map<String, String> = buildMap {
        put("User-Agent", currentUserAgent())
        put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.5")
        if (!referer.isNullOrBlank()) {
            put("Referer", referer)
        }
        putAll(extraHeaders)
    }

    private fun effectiveCookies(): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        merged["hasVisited"] = "1"
        merged["accessAgeDisclaimerPH"] = "1"
        merged["accessPH"] = "1"
        merged["age_verified"] = "1"
        runtimeCookies.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                merged[k] = v
            }
        }
        PornHubSettings.getCookieMap().forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) {
                merged[k] = v
            }
        }
        // Selalu paksa tampilan desktop agar selector dan pagination konsisten
        merged["platform"] = "pc"
        return merged
    }

    private fun mergeResponseCookies(cookies: Map<String, String>?) {
        if (cookies.isNullOrEmpty()) return
        val hasSavedAuth = PornHubSettings.hasLoggedInCookie()
        cookies.forEach { (k, v) ->
            if (k.isBlank() || v.isBlank()) return@forEach
            if (k.equals("platform", ignoreCase = true)) return@forEach
            if (hasSavedAuth && (k == "il" || k == "__l" || k == "__s")) return@forEach
            runtimeCookies[k] = v
        }
    }

    private fun resetFeedsPaginationState() {
        feedsAjaxUrl = null
        feedsAjaxMethod = "POST"
        feedsMaxPage = null
        feedsLiuId = null
        feedsSentTab = false
        feedsNextPageHref = null
        feedsPage1Urls = emptySet()
        feedsLastPageUrls = emptySet()
        feedsServerPage = 1
        feedsSeenUrls.clear()
    }

    fun invalidateSessionCache() {
        runtimeCookies.clear()
        resetFeedsPaginationState()
    }

    private fun leastFactor(n: Long): Long {
        if (n == 0L) return 0L
        if (n * n < 2L) return 1L
        if (n % 2L == 0L) return 2L
        if (n % 3L == 0L) return 3L
        if (n % 5L == 0L) return 5L
        val m = sqrt(n.toDouble()).toLong()
        var i = 7L
        while (i <= m) {
            if (n % i == 0L) return i
            if (n % (i + 4L) == 0L) return i + 4L
            if (n % (i + 6L) == 0L) return i + 6L
            if (n % (i + 10L) == 0L) return i + 10L
            if (n % (i + 12L) == 0L) return i + 12L
            if (n % (i + 16L) == 0L) return i + 16L
            if (n % (i + 22L) == 0L) return i + 22L
            if (n % (i + 24L) == 0L) return i + 24L
            i += 30L
        }
        return n
    }

    private fun solveChallengePure(jsCode: String): Pair<String, String>? {
        return try {
            val cleaned = jsCode.replace(Regex("""/\*[\s\S]*?\*/"""), "")
            val pMatch = Regex("""var\s+p\s*=\s*(\d+)""").find(cleaned) ?: return null
            val sMatch = Regex("""var\s+s\s*=\s*(\d+)""").find(cleaned) ?: return null
            var p = pMatch.groupValues[1].toLong()
            val s = sMatch.groupValues[1].toLong()

            val ifPattern = Regex(
                """if\s*\(\s*\(\s*s\s*>>\s*(\d+)\s*\)\s*&\s*1\s*\)\s*p\s*([+-])=\s*(-?\d+)\s*\*\s*(-?\d+)\s*;\s*else\s*p\s*([+-])=\s*(-?\d+)\s*\*\s*(-?\d+)\s*;"""
            )
            var lastEnd = 0
            for (match in ifPattern.findAll(cleaned)) {
                val shift = match.groupValues[1].toInt()
                val op1 = match.groupValues[2]
                val a1 = match.groupValues[3].toLong()
                val b1 = match.groupValues[4].toLong()
                val op2 = match.groupValues[5]
                val a2 = match.groupValues[6].toLong()
                val b2 = match.groupValues[7].toLong()

                val cond = ((s ushr shift) and 1L) != 0L
                if (cond) {
                    val v = a1 * b1
                    if (op1 == "+") p += v else p -= v
                } else {
                    val v = a2 * b2
                    if (op2 == "+") p += v else p -= v
                }
                lastEnd = match.range.last + 1
            }

            val tail = cleaned.substring(lastEnd)
            val tailMatch = Regex("""p\s*([+-])=\s*(\d+);""").find(tail)
            if (tailMatch != null) {
                val op = tailMatch.groupValues[1]
                val v = tailMatch.groupValues[2].toLong()
                if (op == "+") p += v else p -= v
            }

            val cookieMatch = Regex("""document\.cookie\s*=\s*"KEY="\s*\+\s*n\s*\+\s*"\*"\s*\+\s*p/n\s*\+\s*":(?:\s*\+\s*s\s*\+\s*")?(\d+):1;path=/;""").find(tail)
                ?: Regex(""":(\d+):1;path=/;""").find(tail)
            val extraId = cookieMatch?.groupValues?.getOrNull(1).orEmpty()

            val n = leastFactor(p)
            val cookieVal = "$n*${p / n}:$s:$extraId:1"
            Pair("KEY", cookieVal)
        } catch (e: Exception) {
            null
        }
    }

    private fun solveChallengeRhino(jsCode: String): Pair<String, String>? {
        val cleanJs = """
            var module = undefined;
            var exports = undefined;
            var phantom = undefined;
            var document = {
                cookie: '',
                location: { reload: function() {} }
            };
            $jsCode
            go();
            document.cookie;
        """.trimIndent()
        val rhino = Context.enter()
        return try {
            rhino.initSafeStandardObjects()
            rhino.optimizationLevel = -1
            val scope: Scriptable = rhino.initSafeStandardObjects()
            val result = rhino.evaluateString(scope, cleanJs, "PornHubChallenge", 1, null)
            val cookieStr = Context.toString(result)
            val keyPart = cookieStr.substringBefore(";").trim()
            val k = keyPart.substringBefore("=")
            val v = keyPart.substringAfter("=")
            if (k.isNotBlank() && v.isNotBlank()) Pair(k, v) else null
        } catch (e: Exception) {
            Log.e("PornHub", "Rhino solver error: ${e.message}")
            null
        } finally {
            Context.exit()
        }
    }

    private fun solveChallenge(html: String): Pair<String, String>? {
        val scriptMatch = Regex("""<script[^>]*><!--([\s\S]*?)//--></script>""").find(html)
            ?: Regex("""<script[^>]*>([\s\S]*?function\s+leastFactor[\s\S]*?)</script>""").find(html)
            ?: return null
        val jsCode = scriptMatch.groupValues[1]
        return solveChallengePure(jsCode) ?: solveChallengeRhino(jsCode)
    }

    private suspend fun fetch(
        url: String,
        referer: String? = "$mainUrl/",
        extraHeaders: Map<String, String> = emptyMap()
    ): NiceResponse {
        val currentHeaders = buildRequestHeaders(referer, extraHeaders)
        var response = app.get(url, headers = currentHeaders, cookies = effectiveCookies())

        var html = response.text
        if (html.contains("leastFactor") || html.contains("onload=\"go()\"")) {
            sessionMutex.withLock {
                response = app.get(url, headers = currentHeaders, cookies = effectiveCookies())
                html = response.text
                if (html.contains("leastFactor") || html.contains("onload=\"go()\"")) {
                    mergeResponseCookies(response.cookies)
                    val solved = solveChallenge(html)
                    if (solved != null) {
                        runtimeCookies[solved.first] = solved.second
                        response = app.get(url, headers = currentHeaders, cookies = effectiveCookies())
                        mergeResponseCookies(response.cookies)
                    }
                }
            }
        } else {
            mergeResponseCookies(response.cookies)
        }
        return response
    }

    private suspend fun fetchPost(
        url: String,
        referer: String? = "$mainUrl/",
        data: Map<String, String> = emptyMap(),
        extraHeaders: Map<String, String> = emptyMap()
    ): NiceResponse {
        val currentHeaders = buildRequestHeaders(referer, mapOf("Origin" to mainUrl) + extraHeaders)
        var response = app.post(url, data = data, headers = currentHeaders, cookies = effectiveCookies())

        var html = response.text
        if (html.contains("leastFactor") || html.contains("onload=\"go()\"")) {
            sessionMutex.withLock {
                val solved = solveChallenge(html)
                if (solved != null) {
                    runtimeCookies[solved.first] = solved.second
                    response = app.post(url, data = data, headers = currentHeaders, cookies = effectiveCookies())
                    mergeResponseCookies(response.cookies)
                }
            }
        } else {
            mergeResponseCookies(response.cookies)
        }
        return response
    }

    private fun isPornHubLoggedOut(html: String): Boolean {
        val hasLoggedInTrue = Regex("""\bisLogged(?:InUser)?\s*=\s*1\b""").containsMatchIn(html) ||
            Regex("""\bliuIdOrNull\s*=\s*['"][^'"]+['"]""").containsMatchIn(html)
        if (hasLoggedInTrue) return false
        val hasLoggedOutFlag = Regex("""\bisLogged(?:InUser)?\s*=\s*0\b""").containsMatchIn(html)
        val hasSfwHomepage = Regex("""pageKeyStat\s*=\s*["']sfw_homepage["']""").containsMatchIn(html)
        return hasLoggedOutFlag || hasSfwHomepage
    }

    suspend fun verifyFeedsSession(): SessionVerifyResult {
        val response = fetch("${mainUrl}/feeds?section=videos", referer = "$mainUrl/")
        val html = response.text
        if (!response.url.contains("/feeds", ignoreCase = true) || isPornHubLoggedOut(html)) {
            return SessionVerifyResult(false, "Cookie belum login atau sudah kedaluwarsa (dialihkan ke ${response.url.substringAfter("://").take(35)}).")
        }
        val doc = Jsoup.parse(html, mainUrl)
        val items = extractFeedItems(doc)
        return if (items.isNotEmpty()) {
            SessionVerifyResult(true, "Sesi aktif! Feeds dapat diakses (${items.size} video di halaman 1).")
        } else {
            SessionVerifyResult(true, "Sesi aktif! Halaman Feeds dapat diakses (belum ada video di feed).")
        }
    }

    override val mainPage = mainPageOf(
        "${mainUrl}/feeds?section=videos"            to "Feeds",
        "${mainUrl}/video"                            to "Featured",
        "${mainUrl}/categories/teen"                  to "18-25",
        "${mainUrl}/video?c=105"                      to "60FPS",
        "${mainUrl}/video?c=3"                        to "Amateur",
        "${mainUrl}/video?c=35"                       to "Anal",
        "${mainUrl}/video?c=98"                       to "Arab",
        "${mainUrl}/video?c=1"                        to "Asian",
        "${mainUrl}/categories/babe"                  to "Babe",
//        "${mainUrl}/video?c=89"                       to "Babysitter (18+)",
//        "${mainUrl}/video?c=6"                        to "BBW",
//        "${mainUrl}/video?c=141"                      to "Behind The Scenes",
        "${mainUrl}/video?c=4"                        to "Big Ass",
//        "${mainUrl}/video?c=7"                        to "Big Dick",
//        "${mainUrl}/video?c=8"                        to "Big Tits",
//        "${mainUrl}/video?c=76"                       to "Bisexual Male",
        "${mainUrl}/video?c=9"                        to "Blonde",
//        "${mainUrl}/video?c=13"                       to "Blowjob",
//        "${mainUrl}/video?c=10"                       to "Bondage",
//        "${mainUrl}/video?c=102"                      to "Brazilian",
//        "${mainUrl}/video?c=96"                       to "British",
        "${mainUrl}/video?c=11"                       to "Brunette",
        "${mainUrl}/video?c=14"                       to "Bukkake",
//        "${mainUrl}/video?c=86"                       to "Cartoon",
//        "${mainUrl}/video?c=90"                       to "Casting",
//        "${mainUrl}/video?c=12"                       to "Celebrity",
//        "${mainUrl}/video?c=732"                      to "Closed Captions",
//        "${mainUrl}/categories/college"               to "College (18+)",
//        "${mainUrl}/video?c=57"                       to "Compilation",
        "${mainUrl}/video?c=241"                      to "Cosplay",
//        "${mainUrl}/video?c=15"                       to "Creampie",
//        "${mainUrl}/video?c=242"                      to "Cuckold",
//        "${mainUrl}/video?c=16"                       to "Cumshot",
//        "${mainUrl}/video?c=100"                      to "Czech",
//        "${mainUrl}/video/search?search=deepthroat"   to "Deepthroat",
//        "${mainUrl}/described-video"                  to "Described Video",
//        "${mainUrl}/video?c=72"                       to "Double Penetration",
        "${mainUrl}/video?c=17"                       to "Ebony",
//        "${mainUrl}/video?c=55"                       to "Euro",
//        "${mainUrl}/video?c=115"                      to "Exclusive",
//        "${mainUrl}/video?c=93"                       to "Feet",
//        "${mainUrl}/video?c=502"                      to "Female Orgasm",
//        "${mainUrl}/video?c=18"                       to "Fetish",
//        "${mainUrl}/video?c=592"                      to "Fingering",
//        "${mainUrl}/video?c=19"                       to "Fisting",
//        "${mainUrl}/video?c=94"                       to "French",
//        "${mainUrl}/video?c=32"                       to "Funny",
//        "${mainUrl}/video?c=881"                      to "Gaming",
//        "${mainUrl}/video?c=80"                       to "Gangbang",
//        "${mainUrl}/video?c=95"                       to "German",
//        "${mainUrl}/video?c=20"                       to "Handjob",
//        "${mainUrl}/video?c=21"                       to "Hardcore",
        "${mainUrl}/hd"                               to "HD Porn",
//        "${mainUrl}/categories/hentai"                to "Hentai",
//        "${mainUrl}/video?c=101"                      to "Indian",
//        "${mainUrl}/interactive"                      to "Interactive",
//        "${mainUrl}/video?c=25"                       to "Interracial",
//        "${mainUrl}/video?c=97"                       to "Italian",
//        "${mainUrl}/video?c=111"                      to "Japanese",
//        "${mainUrl}/video?c=103"                      to "Korean",
//        "${mainUrl}/video?c=26"                       to "Latina",
//        "${mainUrl}/video?c=27"                       to "Lesbian",
//        "${mainUrl}/video?c=78"                       to "Massage",
//        "${mainUrl}/video?c=22"                       to "Masturbation",
        "${mainUrl}/video?c=28"                       to "Mature",
        "${mainUrl}/video?c=29"                       to "MILF",
//        "${mainUrl}/video?c=512"                      to "Muscular Men",
//        "${mainUrl}/video?c=121"                      to "Music",
//        "${mainUrl}/video?c=181"                      to "Old/Young (18+)",
//        "${mainUrl}/video?c=2"                        to "Orgy",
//        "${mainUrl}/video?c=201"                      to "Parody",
//        "${mainUrl}/video?c=53"                       to "Party",
//        "${mainUrl}/video?c=211"                      to "Pissing",
//        "${mainUrl}/video?c=891"                      to "Podcast",
//        "${mainUrl}/popularwithwomen"                 to "Popular With Women",
//        "${mainUrl}/categories/pornstar"              to "Pornstar",
//        "${mainUrl}/video?c=41"                       to "POV",
//        "${mainUrl}/video?c=24"                       to "Public",
//        "${mainUrl}/video?c=131"                      to "Pussy Licking",
//        "${mainUrl}/video?c=31"                       to "Reality",
//        "${mainUrl}/video?c=42"                       to "Red Head",
//        "${mainUrl}/video?c=81"                       to "Role Play",
//        "${mainUrl}/video?c=522"                      to "Romantic",
//        "${mainUrl}/video?c=67"                       to "Rough Sex",
//        "${mainUrl}/video?c=99"                       to "Russian",
//        "${mainUrl}/video?c=88"                       to "School (18+)",
//        "${mainUrl}/sfw"                              to "SFW",
//        "${mainUrl}/video?c=59"                       to "Small Tits",
//        "${mainUrl}/video?c=91"                       to "Smoking",
//        "${mainUrl}/video?c=492"                      to "Solo Female",
//        "${mainUrl}/video?c=92"                       to "Solo Male",
//        "${mainUrl}/video?c=69"                       to "Squirt",
//        "${mainUrl}/video?c=444"                      to "Step Fantasy",
//        "${mainUrl}/video?c=542"                      to "Strap On",
//        "${mainUrl}/video?c=33"                       to "Striptease",
//        "${mainUrl}/video?c=562"                      to "Tattooed Women",
//        "${mainUrl}/video?c=65"                       to "Threesome",
//        "${mainUrl}/video?c=23"                       to "Toys",
//        "${mainUrl}/transgender"                      to "Transgender",
//        "${mainUrl}/video?c=138"                      to "Verified Amateurs",
//        "${mainUrl}/video?c=482"                      to "Verified Couples",
//        "${mainUrl}/video?c=139"                      to "Verified Models",
//        "${mainUrl}/video?c=43"                       to "Vintage",
//        "${mainUrl}/vr"                               to "Virtual Reality",
//        "${mainUrl}/video?c=61"                       to "Webcam",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (request.data.contains("/feeds", ignoreCase = true)) {
            return getFeedsMainPage(page, request)
        }

        val requestUrl = withPageParam(request.data, page)
        val document = fetch(requestUrl).document
        val home = selectVideoCards(document)
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { videoKeyOrUrl(it.url) }

        val hasNext = home.isNotEmpty() &&
            (document.selectFirst("div.pagination3") == null ||
                findNextPageHref(document, page) != null)

        return newHomePageResponse(HomePageList(request.name, home, true), hasNext = hasNext)
    }

    private fun videoKeyOrUrl(url: String): String {
        val m = Regex("""[?&]viewkey=([A-Za-z0-9_-]+)""").find(url)
        return m?.groupValues?.getOrNull(1) ?: url
    }

    private fun selectVideoCards(root: Element): List<Element> {
        val desktop = root.select("div.gridWrapper li.pcVideoListItem, li.pcVideoListItem, li.videoblock")
        if (desktop.isNotEmpty()) return desktop
        return root.select("div.videoWrapper, div.js-video-element, li.videoBox")
    }

    private fun findNextPageHref(doc: Document, currentPage: Int): String? {
        val explicitNext = doc.selectFirst("div.pagination3 li.page_next a, div.pagination3 .page_next a")
            ?.attr("href")
            ?.takeIf { it.isNotBlank() && !it.equals("#") }
        if (explicitNext != null) return explicitNext

        val targetPage = currentPage + 1
        return doc.select("div.pagination3 a[href]")
            .firstNotNullOfOrNull { a ->
                val href = a.attr("href").takeIf { it.isNotBlank() && !it.equals("#") } ?: return@firstNotNullOfOrNull null
                val p = Regex("""[?&]page=(\d+)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                if (p != null && p == targetPage) href else null
            }
            ?: doc.select("div.pagination3 a[href]")
                .firstNotNullOfOrNull { a ->
                    val href = a.attr("href").takeIf { it.isNotBlank() && !it.equals("#") } ?: return@firstNotNullOfOrNull null
                    val p = Regex("""[?&]page=(\d+)""").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (p != null && p > currentPage) href else null
                }
    }

    private fun withPageParam(url: String, page: Int, sent: Boolean = false): String {
        val updated = if (Regex("""([?&])page=\d+""").containsMatchIn(url)) {
            url.replace(Regex("""([?&])page=\d+"""), "$1page=$page")
        } else if (url.contains("?")) {
            "$url&page=$page"
        } else {
            "$url?page=$page"
        }
        return if (sent && !updated.contains("sent=")) "$updated&sent=1" else updated
    }

    private fun buildFeedsAjaxHeaders(): Map<String, String> = buildMap {
        put("X-Requested-With", "XMLHttpRequest")
        put("Accept", "application/json, text/javascript, text/html, */*; q=0.01")
        feedsLiuId?.takeIf { it.isNotBlank() }?.let { put("__m", it) }
    }

    private data class FeedsParsedPayload(
        val items: List<SearchResponse>,
        val doc: Document?,
        val isRefresh: Boolean = false,
        val isEmpty: Boolean = false,
        val isFullDoc: Boolean = false,
        val jsonHasMore: Boolean? = null
    )

    private fun parseFeedsPayload(rawText: String): FeedsParsedPayload {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return FeedsParsedPayload(emptyList(), null, isEmpty = true)
        }
        if (trimmed.equals("REFRESH", ignoreCase = true) || trimmed.equals("\"REFRESH\"", ignoreCase = true)) {
            return FeedsParsedPayload(emptyList(), null, isRefresh = true)
        }

        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull()
            if (json != null) {
                val htmlFragment = listOf("itemsHtml", "contentHtml", "html", "data")
                    .firstNotNullOfOrNull { key ->
                        json.optString(key).takeIf { it.isNotBlank() && it != "null" }
                    }.orEmpty()
                val hasMore = when {
                    json.has("hasMore") -> json.optBoolean("hasMore")
                    json.has("isLastPage") -> !json.optBoolean("isLastPage")
                    else -> null
                }
                if (htmlFragment.isBlank()) {
                    return FeedsParsedPayload(emptyList(), null, isEmpty = true, jsonHasMore = hasMore)
                }
                val doc = Jsoup.parseBodyFragment(htmlFragment, mainUrl)
                return FeedsParsedPayload(
                    items = extractFeedItems(doc),
                    doc = doc,
                    isEmpty = false,
                    isFullDoc = false,
                    jsonHasMore = hasMore
                )
            }
        }

        val isFullDoc = trimmed.contains("<html", ignoreCase = true) || trimmed.contains("<!doctype", ignoreCase = true)
        if (isFullDoc && isPornHubLoggedOut(trimmed)) {
            return FeedsParsedPayload(emptyList(), null, isRefresh = true, isFullDoc = true)
        }
        val doc = if (isFullDoc) Jsoup.parse(trimmed, mainUrl) else Jsoup.parseBodyFragment(trimmed, mainUrl)
        return FeedsParsedPayload(
            items = extractFeedItems(doc),
            doc = doc,
            isEmpty = false,
            isFullDoc = isFullDoc
        )
    }

    private fun inspectMoreDataButton(doc: Document): Boolean {
        val btn = doc.selectFirst("#moreDataBtnStream, #moreDataBtn, .moreDataBtnStream, .moreDataBtn, [onclick*=loadMoreData], .js-moreDataBtn")
            ?: return false

        val styleAttr = btn.attr("style").lowercase()
        val isHidden = styleAttr.replace(" ", "").contains("display:none") || btn.hasClass("displayNone")
        if (btn.hasClass("sentTabContent")) {
            feedsSentTab = true
        }

        val onclick = btn.attr("onclick")
        val callMatch = Regex("""loadMoreData(?:Stream)?\s*\(([^)]*)\)""").find(onclick)
        if (callMatch != null) {
            val args = callMatch.groupValues[1]
                .split(",")
                .map { it.trim().trim('\'', '"') }
            args.firstOrNull { it.startsWith("/") || it.startsWith("http", ignoreCase = true) || it.startsWith("?") }
                ?.let { feedsAjaxUrl = fixUrl(it) }
            val intArgs = args.mapNotNull { it.toIntOrNull() }.filter { it > 0 }
            intArgs.firstOrNull { it > 1 }?.let { feedsMaxPage = it }
            args.firstOrNull { it.equals("GET", ignoreCase = true) || it.equals("POST", ignoreCase = true) }
                ?.let { feedsAjaxMethod = it.uppercase() }
        }

        if (feedsAjaxUrl == null) {
            btn.attr("data-url").ifBlank { btn.attr("data-href") }
                .takeIf { it.isNotBlank() }
                ?.let { feedsAjaxUrl = fixUrl(it) }
        }
        if (feedsMaxPage == null) {
            btn.attr("data-maxpage").toIntOrNull()?.takeIf { it > 1 }?.let { feedsMaxPage = it }
        }
        btn.attr("data-method")
            .takeIf { it.equals("GET", ignoreCase = true) || it.equals("POST", ignoreCase = true) }
            ?.let { feedsAjaxMethod = it.uppercase() }

        if (feedsAjaxUrl == null) {
            feedsAjaxUrl = "${mainUrl}/feeds?section=videos"
        }
        return !isHidden
    }

    private suspend fun bootstrapFeedsPage1(feedsBaseUrl: String): Triple<List<SearchResponse>, Boolean, Boolean> {
        resetFeedsPaginationState()
        val response = fetch(feedsBaseUrl, referer = "$mainUrl/")
        val html = response.text
        if (!response.url.contains("/feeds", ignoreCase = true) || isPornHubLoggedOut(html)) {
            throw ErrorLoadingException("Sesi login PornHub tidak aktif atau kedaluwarsa. Buka Settings plugin -> Login via WebView.")
        }

        val document = Jsoup.parse(html, mainUrl)
        feedsLiuId = Regex("""\bliuIdOrNull\s*=\s*['"]([^'"]+)['"]""").find(html)?.groupValues?.getOrNull(1)
        val hasVisibleMoreBtn = inspectMoreDataButton(document)
        feedsNextPageHref = findNextPageHref(document, 1)

        val items = extractFeedItems(document)
        val keys = items.map { videoKeyOrUrl(it.url) }.toSet()
        feedsPage1Urls = keys
        feedsLastPageUrls = keys
        feedsSeenUrls.addAll(keys)
        feedsServerPage = 1

        val hasPaginationDiv = document.selectFirst("div.pagination3") != null
        val hasNext = items.isNotEmpty() && when {
            feedsNextPageHref != null -> true
            feedsAjaxUrl != null -> hasVisibleMoreBtn && (feedsMaxPage == null || feedsMaxPage!! > 1)
            hasPaginationDiv -> false
            else -> true
        }
        return Triple(items, hasNext, hasPaginationDiv)
    }

    private suspend fun fetchFeedsPageCandidate(
        url: String,
        method: String,
        useAjaxHeaders: Boolean,
        referer: String,
        targetPage: Int
    ): FeedsParsedPayload {
        val headers = if (useAjaxHeaders) buildFeedsAjaxHeaders() else emptyMap()
        val resp = if (method.equals("POST", ignoreCase = true)) {
            fetchPost(
                url = url,
                referer = referer,
                data = mapOf("page" to targetPage.toString()),
                extraHeaders = headers
            )
        } else {
            fetch(url, referer = referer, extraHeaders = headers)
        }
        val parsed = parseFeedsPayload(resp.text)
        if (parsed.isRefresh || (parsed.isFullDoc && (!resp.url.contains("/feeds", ignoreCase = true) || isPornHubLoggedOut(resp.text)))) {
            throw ErrorLoadingException("Sesi login PornHub kedaluwarsa. Buka Settings plugin -> Login via WebView.")
        }
        return parsed
    }

    private fun hasUnseenFeedItems(payload: FeedsParsedPayload): Boolean =
        payload.items.any { videoKeyOrUrl(it.url) !in feedsSeenUrls }

    private suspend fun getFeedsMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (!PornHubSettings.hasAnyCookie()) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
        }

        val feedsBaseUrl = "${mainUrl}/feeds?section=videos"
        if (page <= 1) {
            val (items, hasNext, _) = bootstrapFeedsPage1(feedsBaseUrl)
            return newHomePageResponse(HomePageList(request.name, items, true), hasNext = hasNext)
        }

        if (feedsPage1Urls.isEmpty()) {
            val (_, page1HasNext, _) = bootstrapFeedsPage1(feedsBaseUrl)
            if (!page1HasNext) {
                return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
            }
        }

        if (feedsMaxPage != null && feedsServerPage >= feedsMaxPage!!) {
            return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
        }

        var targetPage = maxOf(page, feedsServerPage + 1)
        var attempts = 0
        while (attempts < 3) {
            attempts++
            if (feedsMaxPage != null && targetPage > feedsMaxPage!!) {
                break
            }

            val candidates = buildList {
                val primaryUrl = feedsAjaxUrl
                if (primaryUrl != null) {
                    val primaryMethod = feedsAjaxMethod
                    val altMethod = if (primaryMethod == "GET") "POST" else "GET"
                    add(Triple(withPageParam(primaryUrl, targetPage, feedsSentTab), primaryMethod, true))
                    if (feedsSentTab) {
                        add(Triple(withPageParam(primaryUrl, targetPage, false), primaryMethod, true))
                    }
                    add(Triple(withPageParam(primaryUrl, targetPage, feedsSentTab), altMethod, true))
                    if (!feedsNextPageHref.isNullOrBlank()) {
                        add(Triple(fixUrl(feedsNextPageHref!!), "GET", false))
                    }
                    add(Triple(withPageParam(feedsBaseUrl, targetPage), "GET", false))
                } else {
                    if (!feedsNextPageHref.isNullOrBlank()) {
                        add(Triple(fixUrl(feedsNextPageHref!!), "GET", false))
                    }
                    add(Triple(withPageParam(feedsBaseUrl, targetPage), "GET", false))
                    add(Triple(withPageParam(feedsBaseUrl, targetPage), "POST", true))
                    add(Triple(withPageParam(feedsBaseUrl, targetPage, true), "POST", true))
                }
            }.distinct()

            var chosen: FeedsParsedPayload? = null
            for ((candUrl, candMethod, useAjax) in candidates) {
                val attempt = try {
                    fetchFeedsPageCandidate(candUrl, candMethod, useAjax, feedsBaseUrl, targetPage)
                } catch (e: ErrorLoadingException) {
                    throw e
                } catch (e: Exception) {
                    Log.w("PornHub", "Feeds candidate failed ($candMethod $candUrl): ${e.message}")
                    continue
                }
                if (!attempt.isEmpty && attempt.items.isNotEmpty() && hasUnseenFeedItems(attempt)) {
                    chosen = attempt
                    if (useAjax && feedsAjaxUrl == null) {
                        feedsAjaxUrl = feedsBaseUrl
                        feedsAjaxMethod = candMethod
                    }
                    break
                }
                if (chosen == null && !attempt.isEmpty) {
                    chosen = attempt
                }
            }

            val parsed = chosen ?: return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
            if (parsed.isEmpty || parsed.items.isEmpty()) {
                if (feedsMaxPage != null && targetPage < feedsMaxPage!!) {
                    targetPage++
                    continue
                }
                return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
            }

            val newItems = parsed.items.filter { videoKeyOrUrl(it.url) !in feedsSeenUrls }
            if (newItems.isEmpty()) {
                if (feedsMaxPage != null && targetPage < feedsMaxPage!!) {
                    targetPage++
                    continue
                }
                return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
            }

            val rawKeys = parsed.items.map { videoKeyOrUrl(it.url) }.toSet()
            feedsServerPage = targetPage
            feedsLastPageUrls = rawKeys
            feedsSeenUrls.addAll(newItems.map { videoKeyOrUrl(it.url) })

            val docHasMoreBtn = parsed.doc?.let { inspectMoreDataButton(it) }
            val nextHref = parsed.doc?.let { findNextPageHref(it, targetPage) }
            feedsNextPageHref = nextHref

            val hasNext = when {
                feedsMaxPage != null -> targetPage < feedsMaxPage!!
                parsed.jsonHasMore != null -> parsed.jsonHasMore!!
                nextHref != null -> true
                docHasMoreBtn == false && parsed.doc?.selectFirst("div.pagination3") == null &&
                    parsed.doc?.selectFirst("#moreDataBtnStream, #moreDataBtn, .moreDataBtnStream, .moreDataBtn") != null -> false
                parsed.isFullDoc && parsed.doc?.selectFirst("div.pagination3") != null -> false
                else -> true
            }
            return newHomePageResponse(HomePageList(request.name, newItems, true), hasNext = hasNext)
        }

        return newHomePageResponse(HomePageList(request.name, emptyList(), true), hasNext = false)
    }

    private fun extractFeedItems(doc: Document): List<SearchResponse> {
        val container = doc.selectFirst("#moreData, #singleFeedSection, div.feedWrapper, div.gridWrapper") ?: doc
        val cardItems = selectVideoCards(container)
        val feedSections = container.select(".feedItemSection:has(a[href*='view_video.php'], a[href*='viewkey='])")
            .filter { section -> selectVideoCards(section).isEmpty() }
        val elements = (cardItems + feedSections).ifEmpty {
            selectVideoCards(doc)
        }
        return elements
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { videoKeyOrUrl(it.url) }
    }

    private fun isInvalidCardTitle(raw: String?): Boolean {
        val text = raw?.trim() ?: return true
        if (text.isBlank()) return true
        val lower = text.lowercase()
        if (lower in setOf(
                "video thumbnail",
                "thumbnail",
                "video",
                "preview",
                "image",
                "watch video",
                "video duration",
                "hd",
                "4k",
                "vr",
                "sd"
            )
        ) {
            return true
        }
        if (Regex("""^\d{1,3}:\d{2}(?::\d{2})?$""").matches(text)) return true
        if (Regex("""^\d+(?:[.,]\d+)?\s*[kmb]?\s*(?:views?|%)?$""", RegexOption.IGNORE_CASE).matches(text)) return true
        return false
    }

    private fun cleanCandidateTitle(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = Jsoup.parse(raw).text().replace(Regex("""\s+"""), " ").trim()
        return cleaned.takeUnless { isInvalidCardTitle(it) }
    }

    private fun extractCardTitle(card: Element, thumbImg: Element?): String? {
        val explicitTitleSelectors = listOf(
            "span.title a",
            ".title a",
            "a.thumbnailTitle",
            ".vidTitleWrapper a",
            ".feedVideoTitle a",
            "a.feedVideoTitle",
            ".feedItemTitle a",
            ".videoTitle a",
            "a.videoTitle",
            ".titleWrapper a",
            "h2 a",
            "h3 a"
        ).joinToString(", ")

        card.select(explicitTitleSelectors).forEach { el ->
            cleanCandidateTitle(el.attr("title"))?.let { return it }
            cleanCandidateTitle(el.attr("data-title"))?.let { return it }
            cleanCandidateTitle(el.text())?.let { return it }
        }

        val videoLinks = card.select("a[href*='view_video.php'], a[href*='viewkey=']")
        videoLinks.forEach { a ->
            cleanCandidateTitle(a.attr("title"))?.let { return it }
            cleanCandidateTitle(a.attr("data-title"))?.let { return it }
        }
        videoLinks.filter { it.selectFirst("img") == null }.forEach { a ->
            cleanCandidateTitle(a.text())?.let { return it }
        }

        val containerTitleSelectors = "span.title, .title, .vidTitleWrapper, .feedVideoTitle, .feedItemTitle, .videoTitle, .feedTitle"
        card.select(containerTitleSelectors).forEach { el ->
            cleanCandidateTitle(el.text())?.let { return it }
        }

        val moreActionRaw = card.selectFirst("[data-more-action]")?.attr("data-more-action")
        if (!moreActionRaw.isNullOrBlank()) {
            val fromJson = runCatching { JSONObject(moreActionRaw).optString("videoTitle") }.getOrNull()
            cleanCandidateTitle(fromJson)?.let { return it }
        }

        cleanCandidateTitle(thumbImg?.attr("title"))?.let { return it }
        cleanCandidateTitle(thumbImg?.attr("alt"))?.let { return it }

        videoLinks.forEach { a ->
            cleanCandidateTitle(a.text())?.let { return it }
        }
        return null
    }

    private fun extractCardDuration(card: Element): String? {
        val durRegex = Regex("""\b(\d{1,3}:\d{2}(?::\d{2})?)\b""")
        val candidates = card.select("var.duration, .duration span.time, .duration, span.time")
        for (el in candidates) {
            val match = durRegex.find(el.text())
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    private fun extractCardQuality(card: Element): SearchQuality? {
        val badgesText = card.select("span.hd-thumbnail, .hd-thumbnail, .hdVideoIcon, .marker-overlays, .thumbOverlay")
            .joinToString(" ") { it.text() }
            .uppercase()
        return when {
            badgesText.contains("4K") || badgesText.contains("UHD") -> SearchQuality.FourK
            badgesText.contains("HD") -> SearchQuality.HD
            else -> null
        }
    }

    private fun Element.toMainPageResult(): SearchResponse? {
        if (this.hasClass("js_promoItem") || this.hasClass("emptyBlockSpace") || this.hasClass("alpha")) return null
        val link = this.selectFirst("a[href*='view_video.php']")
            ?: this.selectFirst("a[href*='viewkey=']")
            ?: return null
        val href = fixUrlNull(link.attr("href")) ?: return null

        val thumbImg = link.selectFirst("img")
            ?: this.selectFirst("div.phimage img")
            ?: this.selectFirst("img:not(.avatar)")

        val title = extractCardTitle(this, thumbImg) ?: return null
        val duration = extractCardDuration(this)
        val displayTitle = if (duration != null && PornHubSettings.isShowCardDuration()) {
            "[$duration] $title"
        } else {
            title
        }
        val cardQuality = extractCardQuality(this)

        val posterUrl = listOf(
            thumbImg?.attr("data-src"),
            thumbImg?.attr("data-mediumthumb"),
            thumbImg?.attr("data-thumb_url"),
            thumbImg?.attr("data-path"),
            thumbImg?.attr("data-image"),
            thumbImg?.attr("data-poster"),
            thumbImg?.attr("src"),
            link.attr("data-poster")
        ).firstOrNull { !it.isNullOrBlank() && !it.startsWith("data:", ignoreCase = true) }
            ?.let { fixUrlNull(it) }

        return newMovieSearchResponse(displayTitle, href, TvType.NSFW) {
            this.posterUrl = posterUrl
            this.quality = cardQuality
            this.posterHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "User-Agent" to currentUserAgent()
            )
        }
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        val document = fetch("${mainUrl}/video/search?search=$encodedQuery&page=$page").document
        val aramaCevap = selectVideoCards(document)
            .mapNotNull { it.toMainPageResult() }
            .distinctBy { videoKeyOrUrl(it.url) }
        val hasNext = aramaCevap.isNotEmpty() &&
            (document.selectFirst("div.pagination3") == null ||
                findNextPageHref(document, page) != null)
        return newSearchResponseList(aramaCevap, hasNext = hasNext)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query, 1).items

    private fun parseDurationToMinutes(raw: String?): Int? {
        val text = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        val parts = text.split(":").mapNotNull { it.trim().toIntOrNull() }
        return when (parts.size) {
            3 -> parts[0] * 60 + parts[1]
            2 -> parts[0]
            1 -> parts[0]
            else -> null
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val parts = url.split("kraptor")
        val videourl = if (parts.isNotEmpty()) parts[0] else url
        val trailerurl = if (parts.size >= 2) "https://${parts[1]}" else null
        val document = fetch(videourl, referer = videourl).document
        val rawTitle = document.selectFirst("h1")?.text()?.trim() ?: return null
        val baslik = Jsoup.parse(rawTitle).text().trim()

        val poster = fixUrlNull(document.selectFirst("meta[property=og:image]")?.attr("content"))
            ?: fixUrlNull(document.selectFirst("noscript:has(img.videoElementPoster)")?.let {
                Jsoup.parse(it.html()).selectFirst("img")?.attr("src")
            })
            ?: fixUrlNull(document.selectFirst("img.videoElementPoster")?.attr("src"))

        val rawDesc = document.selectFirst("meta[property=og:description]")?.attr("content")?.trim()
        val aciklama = rawDesc?.let { Jsoup.parse(it).text() }
        val etiketler = document.select("div.tagsWrapper a").map { it.text().trim() }.filter { it.isNotBlank() }
        val sure = parseDurationToMinutes(document.selectFirst("var.duration")?.text())

        val currentKey = videoKeyOrUrl(videourl)
        val recommendations = selectVideoCards(document)
            .mapNotNull { it.toMainPageResult() }
            .filterNot { videoKeyOrUrl(it.url) == currentKey }
            .distinctBy { videoKeyOrUrl(it.url) }

        val aktorler = document.select("a.pstar-list-btn").map {
            Actor(it.text().trim(), it.selectFirst("img.avatar")?.attr("src"))
        }

        return newMovieLoadResponse(baslik, videourl, TvType.NSFW, videourl) {
            this.posterUrl = poster
            this.posterHeaders = mapOf(
                "Referer" to "$mainUrl/",
                "User-Agent" to currentUserAgent()
            )
            this.plot = aciklama
            this.tags = etiketler
            this.duration = sure
            this.recommendations = recommendations
            addActors(aktorler)
            if (trailerurl != null) {
                addTrailer(trailerurl, "$mainUrl/", true)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val response = fetch(data, referer = "$mainUrl/")
        val html = response.text

        val flashvarsMatch = Regex("""var\s+flashvars_\d+\s*=\s*(\{.+?\});""").find(html)
        val flashvarsJson = flashvarsMatch?.groupValues?.get(1)
            ?: response.document.selectFirst("script:containsData(flashvars)")?.data()
                ?.let { s ->
                    Regex("""flashvars\w*\s*=\s*(\{.+?\});""").find(s)?.groupValues?.get(1)
                }
            ?: return false

        val mapperData = try {
            mapper.readValue<Phub>(flashvarsJson)
        } catch (e: Exception) {
            Log.e("PornHub", "Failed to parse flashvars JSON: ${e.message}")
            return false
        }

        mapperData.mediaDefinitions?.forEach { media ->
            val videoUrl = media.videoUrl ?: return@forEach
            val format = media.format?.lowercase().orEmpty()
            val qualityStr = media.quality?.toString().orEmpty()

            if (format == "hls") {
                callback.invoke(
                    newExtractorLink(
                        name = this.name,
                        source = this.name,
                        url = videoUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = "$mainUrl/"
                        this.headers = mapOf(
                            "Referer" to "$mainUrl/",
                            "User-Agent" to currentUserAgent()
                        )
                        this.quality = getQualityFromName(qualityStr)
                    }
                )
            } else if (format == "mp4") {
                if (videoUrl.contains("get_media")) {
                    try {
                        val mp4Resp = fetch(videoUrl, referer = data).text
                        val mp4List = mapper.readValue<List<PhubMp4Item>>(mp4Resp)
                        mp4List.forEach { mp4Item ->
                            val directUrl = mp4Item.videoUrl ?: return@forEach
                            val h = mp4Item.height ?: 0
                            callback.invoke(
                                newExtractorLink(
                                    name = "${this.name} MP4",
                                    source = this.name,
                                    url = directUrl,
                                    type = ExtractorLinkType.VIDEO
                                ) {
                                    this.referer = "$mainUrl/"
                                    this.headers = mapOf(
                                        "Referer" to "$mainUrl/",
                                        "User-Agent" to currentUserAgent()
                                    )
                                    this.quality = getQualityFromName("${h}p")
                                }
                            )
                        }
                    } catch (e: Exception) {
                        Log.e("PornHub", "Failed to parse get_media: ${e.message}")
                    }
                } else {
                    callback.invoke(
                        newExtractorLink(
                            name = "${this.name} MP4",
                            source = this.name,
                            url = videoUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = "$mainUrl/"
                            this.headers = mapOf(
                                "Referer" to "$mainUrl/",
                                "User-Agent" to currentUserAgent()
                            )
                            this.quality = getQualityFromName(qualityStr)
                        }
                    )
                }
            }
        }

        return true
    }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class Phub(
    val mediaDefinitions: List<PhubVideo>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PhubVideo(
    val format: String? = null,
    val videoUrl: String? = null,
    val quality: Any? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class PhubMp4Item(
    val format: String? = null,
    val videoUrl: String? = null,
    val height: Int? = null,
    val quality: Any? = null
)