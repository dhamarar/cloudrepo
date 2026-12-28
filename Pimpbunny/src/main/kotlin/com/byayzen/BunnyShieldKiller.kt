// ! Bu araç @ByAyzen tarafından | @Cs-GizliKeyif için yazılmıştır.

package com.byayzen

import android.webkit.CookieManager
import com.lagradost.api.Log
import com.lagradost.cloudstream3.network.WebViewResolver
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// Site Bunny Shield arkasinda: bazi isteklerde tarayici basliklari gecse de istek sayisi/IP'ye gore
// 403 CDN-Challenge (Argon2 PoW) tetikleyebiliyor. Challenge geldiginde WebViewResolver ile cozup
// bunny_shield cerezlerini CookieManager uzerinden OkHttp oturumuna aktarir.
class BunnyShieldKiller : Interceptor {
    companion object {
        private const val TAG = "BunnyShieldKiller"
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val WEBVIEW_TIMEOUT_MS = 18_000L
        private const val SOLVE_SUCCESS_COOLDOWN_MS = 6_000L
        private const val SOLVE_FAILURE_COOLDOWN_MS = 10_000L
        private const val POST_VERIFY_GRACE_MS = 1_500L

        private val SHIELD_COOKIE_NAMES = setOf("bunny_shield", "bunny_shield_chk")
        private val NEVER = Regex(".^")
        private val ANY_URL = Regex(".")
        private val NON_HTML_PATH = Regex(
            """/get_file/|/get_video/|\.(?:mp4|m4v|mov|mkv|webm|m3u8|mpd|jpg|jpeg|png|webp|gif|svg|css|js|woff2?)(?:$|\?)""",
            RegexOption.IGNORE_CASE
        )

        private val CHALLENGE_CHECK_JS = """
            (function() {
                try {
                    var html = document.documentElement ? document.documentElement.innerHTML : '';
                    var title = document.title || '';
                    if (!html || html.indexOf('bunny-shield') !== -1 || html.indexOf('data-pow') !== -1 || title.indexOf('Establishing a secure connection') !== -1) {
                        return 'challenge';
                    }
                    if ((document.readyState === 'complete' || document.readyState === 'interactive') && html.length > 5000) {
                        return 'ready';
                    }
                    return 'loading';
                } catch (e) {
                    return 'error';
                }
            })();
        """.trimIndent()
    }

    // Site cerezleri (kt_acctoken, PHPSESSID, bunny_shield, bunny_shield_chk, bunny_shield_id_...).
    private val jar = ConcurrentHashMap<String, String>()
    private val solveLock = Any()
    @Volatile
    private var lastSolveCompletedAtMs = 0L
    @Volatile
    private var lastSolveSucceeded = false
    @Volatile
    private var lastSolveFailedAtMs = 0L
    @Volatile
    private var lastSolvedShieldValue: String? = null

    fun currentUserAgent(): String =
        WebViewResolver.webViewUserAgent?.takeIf { it.isNotBlank() } ?: USER_AGENT

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val requestStartedAtMs = System.currentTimeMillis()
        val firstResponse = chain.proceed(withBrowserHeaders(originalRequest))
        collectSetCookies(firstResponse)

        if (!isBunnyChallenge(firstResponse)) {
            return firstResponse
        }

        val challengeUrl = resolveChallengePageUrl(originalRequest)
        val beforeSolveCookies = snapshotCookies(challengeUrl)

        val solved = solveChallenge(challengeUrl, beforeSolveCookies, requestStartedAtMs)
        Log.d(TAG, "Bunny Shield challenge for $challengeUrl solved=$solved")

        if (!solved) {
            return firstResponse
        }

        firstResponse.close()
        return chain.proceed(withBrowserHeaders(originalRequest))
    }

    private fun isBunnyChallenge(response: Response): Boolean {
        if (response.header("CDN-Challenge").equals("true", ignoreCase = true)) {
            return true
        }
        if (response.code !in listOf(403, 503)) {
            return false
        }
        if (response.header("ErrorCode") == "112") {
            return true
        }
        val snippet = runCatching { response.peekBody(4096).string() }.getOrNull().orEmpty()
        return snippet.contains("bunny-shield", ignoreCase = true) ||
            snippet.contains("data-pow", ignoreCase = true) ||
            snippet.contains("Establishing a secure connection", ignoreCase = true)
    }

    private fun originOf(url: String): String {
        val scheme = url.substringBefore("://", "https")
        val rest = url.substringAfter("://", url)
        val host = rest.substringBefore("/")
        return "$scheme://$host/"
    }

    private fun resolveChallengePageUrl(request: Request): String {
        val url = request.url
        val origin = "${url.scheme}://${url.host}"
        if (!NON_HTML_PATH.containsMatchIn(url.encodedPath)) {
            return url.toString()
        }
        val referer = request.header("Referer")?.trim()
        if (!referer.isNullOrEmpty() &&
            referer.startsWith(origin, ignoreCase = true) &&
            !NON_HTML_PATH.containsMatchIn(referer)
        ) {
            return referer
        }
        return "$origin/"
    }

    private fun solveChallenge(
        challengeUrl: String,
        beforeSolveCookies: Map<String, String>,
        requestStartedAtMs: Long
    ): Boolean {
        synchronized(solveLock) {
            val now = System.currentTimeMillis()
            val origin = originOf(challengeUrl)
            syncCookiesFromWebView(origin)
            syncCookiesFromWebView(challengeUrl)

            val afterWaitCookies = HashMap(jar)
            val prevShield = beforeSolveCookies["bunny_shield"]
            val prevShieldChk = beforeSolveCookies["bunny_shield_chk"]
            val currShield = afterWaitCookies["bunny_shield"]
            val currShieldChk = afterWaitCookies["bunny_shield_chk"]

            val shieldRefreshed =
                (!currShield.isNullOrEmpty() && currShield != prevShield) ||
                    (!currShieldChk.isNullOrEmpty() && currShieldChk != prevShieldChk)
            if (shieldRefreshed) {
                return true
            }

            if (lastSolveSucceeded &&
                lastSolveCompletedAtMs > requestStartedAtMs &&
                !lastSolvedShieldValue.isNullOrEmpty()
            ) {
                return true
            }

            if (lastSolveCompletedAtMs > 0L &&
                lastSolveSucceeded &&
                (now - lastSolveCompletedAtMs) < SOLVE_SUCCESS_COOLDOWN_MS
            ) {
                Log.d(TAG, "Skipping WebView solve during post-success cooldown for $challengeUrl")
                return false
            }

            if (lastSolveFailedAtMs > 0L && (now - lastSolveFailedAtMs) < SOLVE_FAILURE_COOLDOWN_MS) {
                Log.d(TAG, "Skipping WebView solve during failure cooldown for $challengeUrl")
                return false
            }

            val pageReady = AtomicBoolean(false)
            val verifyPowSeen = AtomicBoolean(false)
            val verifyPowAtMs = java.util.concurrent.atomic.AtomicLong(0L)
            val solverHeaders = buildMap {
                put("Referer", challengeUrl)
                cookieHeaderWithoutShield()?.let { put("Cookie", it) }
            }

            runCatching {
                runBlocking {
                    WebViewResolver(
                        interceptUrl = NEVER,
                        additionalUrls = listOf(ANY_URL),
                        userAgent = null,
                        useOkhttp = false,
                        script = CHALLENGE_CHECK_JS,
                        scriptCallback = { payload ->
                            val value = payload.trim().removeSurrounding("\"")
                            if (value == "ready") {
                                pageReady.set(true)
                            }
                        },
                        timeout = WEBVIEW_TIMEOUT_MS
                    ).resolveUsingWebView(
                        url = challengeUrl,
                        referer = challengeUrl,
                        headers = solverHeaders,
                        requestCallBack = { req ->
                            val reqUrl = req.url.toString()
                            if (reqUrl.contains("/.bunny-shield/verify-pow", ignoreCase = true)) {
                                if (verifyPowSeen.compareAndSet(false, true)) {
                                    verifyPowAtMs.set(System.currentTimeMillis())
                                }
                            }
                            if (pageReady.get()) {
                                return@resolveUsingWebView true
                            }
                            val isShieldResource = reqUrl.contains("/.bunny-shield/", ignoreCase = true) ||
                                reqUrl.contains("shield-templates", ignoreCase = true)
                            if (verifyPowSeen.get() && !isShieldResource) {
                                syncCookiesFromWebView(origin)
                                syncCookiesFromWebView(challengeUrl)
                                val newShield = jar["bunny_shield"]
                                val newChk = jar["bunny_shield_chk"]
                                val hasFreshShield =
                                    (!newShield.isNullOrEmpty() && newShield != prevShield) ||
                                        (!newChk.isNullOrEmpty() && newChk != prevShieldChk)
                                val elapsed = System.currentTimeMillis() - verifyPowAtMs.get()
                                if (hasFreshShield && elapsed >= POST_VERIFY_GRACE_MS) {
                                    return@resolveUsingWebView true
                                }
                            }
                            false
                        }
                    )
                }
            }.onFailure {
                Log.e(TAG, "WebView challenge solver error: ${it.message}")
            }

            flushCookieManager()
            syncCookiesFromWebView(origin)
            syncCookiesFromWebView(challengeUrl)
            val finalShield = jar["bunny_shield"]
            val finalChk = jar["bunny_shield_chk"]
            val finishedAt = System.currentTimeMillis()
            val solved = pageReady.get() ||
                (!finalShield.isNullOrEmpty() && finalShield != prevShield) ||
                (!finalChk.isNullOrEmpty() && finalChk != prevShieldChk)

            lastSolveCompletedAtMs = finishedAt
            lastSolveSucceeded = solved
            if (solved) {
                lastSolvedShieldValue = finalShield ?: finalChk
                lastSolveFailedAtMs = 0L
            } else {
                lastSolveFailedAtMs = finishedAt
            }
            return solved
        }
    }

    private fun flushCookieManager() {
        runCatching { CookieManager.getInstance()?.flush() }
    }

    private fun collectSetCookies(response: Response) {
        response.headers("Set-Cookie").forEach { line ->
            val parts = line.split(";")
            val pair = parts.firstOrNull() ?: return@forEach
            val name = pair.substringBefore("=").trim()
            val value = pair.substringAfter("=", "").trim()
            if (name.isEmpty()) return@forEach
            val expired = parts.drop(1).any { attr ->
                val trimmed = attr.trim()
                trimmed.startsWith("max-age=", ignoreCase = true) &&
                    (trimmed.substringAfter("=").trim().toLongOrNull() ?: 1L) <= 0L
            }
            if (value.isEmpty() || expired) jar.remove(name) else jar[name] = value
        }
    }

    private fun syncCookiesFromWebView(url: String) {
        val raw = runCatching { CookieManager.getInstance()?.getCookie(url) }.getOrNull() ?: return
        raw.split(";").forEach { part ->
            val name = part.substringBefore("=").trim()
            val value = part.substringAfter("=", "").trim()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                jar[name] = value
            }
        }
    }

    private fun snapshotCookies(url: String): Map<String, String> {
        syncCookiesFromWebView(originOf(url))
        syncCookiesFromWebView(url)
        return HashMap(jar)
    }

    private fun cookieHeaderWithoutShield(): String? {
        return jar.entries
            .filter { it.key !in SHIELD_COOKIE_NAMES && it.value.isNotBlank() }
            .joinToString("; ") { "${it.key}=${it.value}" }
            .takeIf { it.isNotEmpty() }
    }

    private fun withBrowserHeaders(request: Request): Request {
        val url = request.url.toString()
        val isMedia = request.url.encodedPath.contains("/get_file/") ||
            request.url.encodedPath.contains("/get_video/") ||
            request.header("Sec-Fetch-Dest").equals("video", ignoreCase = true)

        val b = request.newBuilder()
            .header("User-Agent", currentUserAgent())
            .header("Accept-Language", "en-US,en;q=0.9")

        if (isMedia) {
            b.header("Accept", "*/*")
                .header("Sec-Fetch-Dest", "video")
                .header("Sec-Fetch-Mode", "no-cors")
                .header("Sec-Fetch-Site", "same-origin")
                .removeHeader("Upgrade-Insecure-Requests")
                .removeHeader("Sec-Fetch-User")
        } else {
            b.header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
                .header("Upgrade-Insecure-Requests", "1")
                .header("Sec-Fetch-Dest", "document")
                .header("Sec-Fetch-Mode", "navigate")
                .header("Sec-Fetch-Site", "same-origin")
                .header("Sec-Fetch-User", "?1")
        }

        mergedCookieHeader(url, request.header("Cookie"))?.let { b.header("Cookie", it) }
        return b.build()
    }

    private fun mergedCookieHeader(url: String, existing: String?): String? {
        syncCookiesFromWebView(originOf(url))
        syncCookiesFromWebView(url)
        if (existing.isNullOrBlank() && jar.isEmpty()) return null
        val merged = LinkedHashMap<String, String>()
        existing?.split(";")?.forEach { part ->
            val name = part.substringBefore("=").trim()
            val value = part.substringAfter("=", "").trim()
            if (name.isNotEmpty() && value.isNotEmpty()) merged[name] = value
        }
        jar.forEach { (k, v) -> merged[k] = v }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }.takeIf { it.isNotEmpty() }
    }

    private fun cookies(url: String): String? {
        syncCookiesFromWebView(originOf(url))
        syncCookiesFromWebView(url)
        return jar.entries.joinToString("; ") { "${it.key}=${it.value}" }.takeIf { it.isNotEmpty() }
    }

    fun imageHeaders(referer: String): Map<String, String> = buildMap {
        put("User-Agent", currentUserAgent())
        put("Referer", referer)
        put("Accept", "image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8")
        put("Accept-Language", "en-US,en;q=0.9")
        put("Sec-Fetch-Dest", "image")
        put("Sec-Fetch-Mode", "no-cors")
        put("Sec-Fetch-Site", "same-origin")
        cookies(referer)?.let { put("Cookie", it) }
    }

    /** Oynatici (get_file) icin basliklar: medya istegi gibi gorunmeli, yoksa Shield 403 verir. */
    fun mediaHeaders(referer: String): Map<String, String> = buildMap {
        put("Referer", referer)
        put("User-Agent", currentUserAgent())
        put("Accept", "*/*")
        put("Accept-Language", "en-US,en;q=0.9")
        put("Sec-Fetch-Dest", "video")
        put("Sec-Fetch-Mode", "no-cors")
        put("Sec-Fetch-Site", "same-origin")
        cookies(referer)?.let { put("Cookie", it) }
    }
}
