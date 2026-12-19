// ! Bu araç @Kraptor123 tarafından | @Cs-GizliKeyif için yazılmıştır.
package com.kraptor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.nicehttp.NiceResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

private const val HQPORNER_BASE_URL = "https://hqporner.com"
private const val HQPORNER_TEST_URL = "$HQPORNER_BASE_URL/top"

object HQPornerSettings {
    private const val PREFS_NAME = "hqporner_settings"
    private const val KEY_COOKIES = "cookies"
    private const val KEY_USER_AGENT = "user_agent"

    const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getCookie(context: Context? = HQPornerPlugin.appContextOrNull): String {
        val ctx = context ?: return ""
        return prefs(ctx).getString(KEY_COOKIES, "")?.trim().orEmpty()
    }

    fun saveCookie(context: Context? = HQPornerPlugin.appContextOrNull, cookie: String) {
        val ctx = context ?: return
        prefs(ctx).edit().putString(KEY_COOKIES, cookie.trim()).apply()
    }

    fun getUserAgent(context: Context? = HQPornerPlugin.appContextOrNull): String {
        val webViewUa = runCatching { WebViewResolver.webViewUserAgent }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
        val ctx = context ?: return webViewUa ?: DEFAULT_USER_AGENT
        return prefs(ctx).getString(KEY_USER_AGENT, null)
            ?.takeIf { it.isNotBlank() }
            ?: webViewUa
            ?: DEFAULT_USER_AGENT
    }

    fun saveUserAgent(context: Context? = HQPornerPlugin.appContextOrNull, ua: String) {
        val ctx = context ?: return
        if (ua.isNotBlank()) {
            prefs(ctx).edit().putString(KEY_USER_AGENT, ua.trim()).apply()
        }
    }

    fun clearSession(context: Context? = HQPornerPlugin.appContextOrNull) {
        context?.let {
            prefs(it).edit().remove(KEY_COOKIES).apply()
        }
        runCatching {
            val cm = CookieManager.getInstance()
            for (domainUrl in listOf(
                HQPORNER_BASE_URL,
                "https://www.hqporner.com",
                "https://m.hqporner.com",
                "https://.hqporner.com"
            )) {
                val raw = cm.getCookie(domainUrl) ?: continue
                for (pair in raw.split(";")) {
                    val name = pair.substringBefore("=").trim()
                    if (name.isNotEmpty()) {
                        cm.setCookie(domainUrl, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                    }
                }
            }
            cm.flush()
        }
    }

    fun getSessionStatusLabel(context: Context? = HQPornerPlugin.appContextOrNull): String {
        val cookie = getCookie(context)
        return when {
            cookie.contains("cf_clearance=") -> "Sesi: Cloudflare aktif (cf_clearance tersimpan)"
            cookie.isNotBlank() -> "Sesi: Cookie tersimpan"
            else -> "Sesi: Belum terverifikasi Cloudflare"
        }
    }
}

object HQPornerAuth {
    private const val TAG = "HQPornerAuth"
    private const val REQUEST_TIMEOUT_SECONDS = 25L
    private val cfMutex = Mutex()
    private val NEVER = Regex(".^")
    private val ANY_URL = Regex(".")

    private val PAGE_READY_JS = """
        (function() {
            try {
                var title = (document.title || '').toLowerCase();
                var hasChal = title.indexOf('just a moment') !== -1 ||
                    title.indexOf('attention required') !== -1 ||
                    !!document.querySelector('#challenge-form, #cf-please-wait, iframe[src*="challenges.cloudflare.com"]');
                var hasPage = !!document.querySelector('div.page-content, section.box.feature, #playerWrapper, h1.main-h1, h3.meta-data-title');
                return (!hasChal && hasPage) ? 'OK' : 'WAIT';
            } catch (e) {
                return 'WAIT';
            }
        })();
    """.trimIndent()

    fun buildHeaders(
        referer: String = "$HQPORNER_BASE_URL/",
        context: Context? = HQPornerPlugin.appContextOrNull
    ): Map<String, String> {
        val cookie = mergeCookies(HQPornerSettings.getCookie(context), readWebViewCookies())
        val ua = HQPornerSettings.getUserAgent(context)
        return buildMap {
            put("User-Agent", ua)
            put("Referer", referer)
            put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/webp,*/*;q=0.8")
            put("Accept-Language", "en-US,en;q=0.9")
            if (cookie.isNotBlank()) {
                put("Cookie", cookie)
            }
        }
    }

    fun isCloudflareChallenge(res: NiceResponse): Boolean {
        if (res.code == 403 || res.code == 503) {
            val cfMitigated = res.headers["cf-mitigated"]
            if (cfMitigated?.contains("challenge", ignoreCase = true) == true) {
                return true
            }
            val body = res.text
            if (body.contains("Just a moment", ignoreCase = true) ||
                body.contains("challenges.cloudflare.com", ignoreCase = true) ||
                body.contains("cf-browser-verification", ignoreCase = true) ||
                body.contains("_cf_chl_opt", ignoreCase = true) ||
                body.contains("Enable JavaScript and cookies to continue", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun readWebViewCookies(url: String = HQPORNER_BASE_URL): String {
        return runCatching {
            CookieManager.getInstance()?.getCookie(url).orEmpty().trim()
        }.getOrDefault("")
    }

    private fun mergeCookies(primary: String, secondary: String): String {
        if (primary.isBlank()) return secondary
        if (secondary.isBlank()) return primary
        val map = LinkedHashMap<String, String>()
        for (raw in listOf(primary, secondary)) {
            raw.split(";").forEach { part ->
                val name = part.substringBefore("=").trim()
                val value = part.substringAfter("=", "").trim()
                if (name.isNotEmpty() && value.isNotEmpty()) {
                    map[name] = value
                }
            }
        }
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun saveSession(context: Context?, cookie: String, userAgent: String?) {
        if (cookie.isNotBlank()) {
            HQPornerSettings.saveCookie(context, cookie)
        }
        if (!userAgent.isNullOrBlank()) {
            HQPornerSettings.saveUserAgent(context, userAgent)
        }
    }

    suspend fun getWithCloudflare(
        url: String,
        referer: String = "$HQPORNER_BASE_URL/"
    ): NiceResponse = withContext(Dispatchers.IO) {
        val context = HQPornerPlugin.appContextOrNull
        val initialCookie = HQPornerSettings.getCookie(context)

        val firstRes = app.get(
            url = url,
            headers = buildHeaders(referer, context),
            timeout = REQUEST_TIMEOUT_SECONDS
        )
        if (!isCloudflareChallenge(firstRes)) {
            return@withContext firstRes
        }

        cfMutex.withLock {
            // Re-check if another coroutine already refreshed the Cloudflare session
            val latestCookie = HQPornerSettings.getCookie(context)
            if (latestCookie.isNotBlank() && latestCookie != initialCookie) {
                val retryRes = app.get(
                    url = url,
                    headers = buildHeaders(referer, context),
                    timeout = REQUEST_TIMEOUT_SECONDS
                )
                if (!isCloudflareChallenge(retryRes)) {
                    return@withLock retryRes
                }
            }

            // 1. Try silent headless WebViewResolver first (solves automatic JS challenges without popup)
            val headlessSolved = trySolveHeadless(url, referer, context)
            if (headlessSolved) {
                val afterHeadless = app.get(
                    url = url,
                    headers = buildHeaders(referer, context),
                    timeout = REQUEST_TIMEOUT_SECONDS
                )
                if (!isCloudflareChallenge(afterHeadless)) {
                    return@withLock afterHeadless
                }
            }

            // 2. Fall back to interactive WebView dialog (handles Turnstile checkbox if required)
            val solvedCookie = solveCloudflareInWebView(url)
            if (solvedCookie.isBlank()) {
                throw ErrorLoadingException(
                    "Verifikasi Cloudflare dibatalkan atau gagal. Buka Pengaturan ekstensi HQPorner -> Verifikasi Cloudflare."
                )
            }

            val afterInteractive = app.get(
                url = url,
                headers = buildHeaders(referer, context),
                timeout = REQUEST_TIMEOUT_SECONDS
            )
            if (isCloudflareChallenge(afterInteractive)) {
                throw ErrorLoadingException(
                    "Sesi Cloudflare masih tertahan (HTTP ${afterInteractive.code}). Coba ulangi verifikasi via Pengaturan HQPorner."
                )
            }
            afterInteractive
        }
    }

    private suspend fun trySolveHeadless(
        url: String,
        referer: String,
        context: Context?
    ): Boolean {
        return runCatching {
            val prevClearance = mergeCookies(
                HQPornerSettings.getCookie(context),
                readWebViewCookies(url)
            ).split(";").firstOrNull { it.trim().startsWith("cf_clearance=") }?.trim()

            val domReady = AtomicBoolean(false)
            WebViewResolver(
                interceptUrl = NEVER,
                additionalUrls = listOf(ANY_URL),
                userAgent = null,
                useOkhttp = false,
                script = PAGE_READY_JS,
                scriptCallback = { payload ->
                    if (payload.trim().removeSurrounding("\"") == "OK") {
                        domReady.set(true)
                    }
                },
                timeout = 12_000L
            ).resolveUsingWebView(
                url = url,
                referer = referer,
                requestCallBack = {
                    val wvCookie = readWebViewCookies(url)
                    val newClearance = wvCookie.split(";")
                        .firstOrNull { it.trim().startsWith("cf_clearance=") }?.trim()
                    val hasFreshClearance = !newClearance.isNullOrBlank() && newClearance != prevClearance
                    domReady.get() || hasFreshClearance
                }
            )

            val finalCookie = readWebViewCookies(url)
            val wvUa = WebViewResolver.webViewUserAgent
            if (finalCookie.contains("cf_clearance=") || domReady.get()) {
                saveSession(context, finalCookie, wvUa)
                true
            } else {
                false
            }
        }.onFailure {
            Log.d(TAG, "Headless WebView CF attempt failed: ${it.message}")
        }.getOrDefault(false)
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun solveCloudflareInWebView(
        targetUrl: String = HQPORNER_TEST_URL,
        forceReset: Boolean = false
    ): String {
        val activity = CommonActivity.activity ?: HQPornerPlugin.currentActivity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Log.e(TAG, "Activity tidak tersedia untuk WebView Cloudflare")
            return ""
        }

        val mainHandler = Handler(Looper.getMainLooper())

        return suspendCancellableCoroutine { continuation ->
            val completed = AtomicBoolean(false)
            var dialogRef: Dialog? = null
            var webViewRef: WebView? = null

            fun cleanupOnMain() {
                val dlg = dialogRef
                dialogRef = null
                val wv = webViewRef
                webViewRef = null
                runCatching { dlg?.dismiss() }
                runCatching {
                    wv?.apply {
                        stopLoading()
                        (parent as? ViewGroup)?.removeView(this)
                        destroy()
                    }
                }
            }

            fun finish(cookie: String) {
                if (completed.compareAndSet(false, true)) {
                    mainHandler.post { cleanupOnMain() }
                    runCatching { continuation.resume(cookie) }
                }
            }

            continuation.invokeOnCancellation {
                if (completed.compareAndSet(false, true)) {
                    mainHandler.post { cleanupOnMain() }
                }
            }

            mainHandler.post {
                if (completed.get() || activity.isFinishing || activity.isDestroyed) {
                    finish("")
                    return@post
                }

                if (forceReset) {
                    HQPornerSettings.clearSession(activity)
                }

                val density = activity.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()
                val screenHeight = activity.resources.displayMetrics.heightPixels

                val root = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.BLACK)
                    fitsSystemWindows = true
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }

                val header = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#16181A"))
                    setPadding(dp(12), dp(10), dp(12), dp(8))
                }

                val infoText = TextView(activity).apply {
                    text = "Menghubungkan ke hqporner.com (selesaikan verifikasi jika muncul)..."
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    maxLines = 2
                }
                header.addView(
                    infoText,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        bottomMargin = dp(8)
                    }
                )

                fun makeBtn(label: String, bgHex: String) = Button(activity).apply {
                    text = label
                    textSize = 11f
                    isAllCaps = false
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor(bgHex))
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    minHeight = 0
                    minimumHeight = 0
                    minWidth = 0
                    minimumWidth = 0
                }

                val btnRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val btnReload = makeBtn("Muat Ulang", "#2B3A4A")
                val btnReset = makeBtn("Reset", "#5A4214")
                val btnSave = makeBtn("Simpan", "#2D6A4F")
                val btnCancel = makeBtn("Tutup", "#6B2020")

                btnRow.addView(btnReload, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
                btnRow.addView(btnReset, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
                btnRow.addView(btnSave, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6) })
                btnRow.addView(btnCancel, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                header.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                root.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                var latestUa: String? = null
                val webView = WebView(activity).apply {
                    val cleanUa = settings.userAgentString
                        .replace("; wv)", ")")
                        .replace("Version/4.0 ", "")
                        .trim()
                    settings.userAgentString = cleanUa
                    latestUa = cleanUa

                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.setSupportMultipleWindows(false)
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    isFocusable = true
                    isFocusableInTouchMode = true
                    minimumHeight = (screenHeight * 0.72f).toInt()
                    setBackgroundColor(Color.WHITE)

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    webChromeClient = WebChromeClient()
                }
                webViewRef = webView
                root.addView(webView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

                fun checkReadyAndCapture() {
                    if (completed.get()) return
                    webView.evaluateJavascript(PAGE_READY_JS) { result ->
                        if (completed.get()) return@evaluateJavascript
                        val clean = result?.trim()?.trim('"')
                        if (clean == "OK") {
                            val cookie = readWebViewCookies(targetUrl).ifBlank { readWebViewCookies() }
                            if (cookie.isNotBlank()) {
                                saveSession(activity, cookie, latestUa)
                                infoText.text = "Verifikasi berhasil! Menyimpan sesi..."
                                finish(cookie)
                            }
                        }
                    }
                }

                webView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                        val reqUrl = request?.url?.toString().orEmpty()
                        return !(reqUrl.contains("hqporner.com", ignoreCase = true) ||
                            reqUrl.contains("cloudflare.com", ignoreCase = true))
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                        super.onPageStarted(view, url, favicon)
                        infoText.text = "Memuat: ${url?.removePrefix("https://")?.take(50) ?: "..."}"
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        super.onPageFinished(view, url)
                        latestUa = view?.settings?.userAgentString ?: latestUa
                        checkReadyAndCapture()
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        super.onReceivedError(view, request, error)
                        if (request?.isForMainFrame == true) {
                            infoText.text = "Gagal memuat (${error?.errorCode ?: 0}): ${error?.description ?: ""}"
                        }
                    }
                }

                val dialog = Dialog(activity, android.R.style.Theme_NoTitleBar).apply {
                    setContentView(root)
                    setCancelable(true)
                    window?.apply {
                        setBackgroundDrawable(ColorDrawable(Color.BLACK))
                        setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        clearFlags(
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
                        )
                    }
                }
                dialogRef = dialog

                btnReload.setOnClickListener { webView.loadUrl(targetUrl) }
                btnReset.setOnClickListener {
                    HQPornerSettings.clearSession(activity)
                    webView.clearCache(true)
                    infoText.text = "Cookie direset, memuat ulang..."
                    webView.loadUrl(targetUrl)
                }
                btnSave.setOnClickListener {
                    val cookie = readWebViewCookies(targetUrl).ifBlank { readWebViewCookies() }
                    saveSession(activity, cookie, latestUa)
                    finish(cookie)
                }
                btnCancel.setOnClickListener { finish("") }

                dialog.setOnShowListener {
                    webView.requestFocus()
                    webView.requestFocusFromTouch()
                }
                dialog.setOnDismissListener {
                    if (!completed.get()) {
                        finish("")
                    }
                }

                dialog.show()
                webView.loadUrl(targetUrl)

                MainScope().launch {
                    while (!completed.get() && dialog.isShowing) {
                        delay(1000)
                        checkReadyAndCapture()
                    }
                }
            }
        }
    }
}

class HQPornerSettingsDialog(
    private val activity: Activity,
    private val onSave: () -> Unit
) {
    private val fontBold = Typeface.create("sans-serif", Typeface.BOLD)

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density).toInt()

    private fun rounded(colorHex: String, radiusDp: Int = 8): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(Color.parseColor(colorHex))
    }

    private fun applyFocusBorder(view: View) {
        view.isFocusable = true
        view.setOnFocusChangeListener { v, hasFocus ->
            (v.background as? GradientDrawable)?.setStroke(if (hasFocus) dp(2) else 0, Color.WHITE)
        }
    }

    fun show() {
        val scroll = ScrollView(activity).apply {
            setBackgroundColor(Color.parseColor("#1A1C1E"))
        }

        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
        }

        val title = TextView(activity).apply {
            text = "Pengaturan HQPorner"
            textSize = 18f
            typeface = fontBold
            setTextColor(Color.WHITE)
        }
        layout.addView(title)

        val statusView = TextView(activity).apply {
            text = HQPornerSettings.getSessionStatusLabel(activity)
            textSize = 13f
            setTextColor(Color.parseColor("#B0BEC5"))
            setPadding(0, dp(8), 0, dp(14))
        }
        layout.addView(statusView)

        fun makeBtn(label: String, colorHex: String) = Button(activity).apply {
            text = label
            textSize = 13f
            typeface = fontBold
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = rounded(colorHex, 8)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            applyFocusBorder(this)
        }

        val btnVerify = makeBtn("Verifikasi Cloudflare (WebView)", "#2A4B7C")
        val btnTest = makeBtn("Uji Akses HQPorner", "#2D6A4F")
        val btnClear = makeBtn("Hapus Sesi / Cookie", "#6B2020")

        val btnParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }

        layout.addView(btnVerify, btnParams)
        layout.addView(btnTest, btnParams)
        layout.addView(btnClear, btnParams)
        scroll.addView(layout)

        val dlg = AlertDialog.Builder(activity)
            .setView(scroll)
            .setPositiveButton("Tutup") { d, _ ->
                d.dismiss()
                onSave()
            }
            .create()

        btnVerify.setOnClickListener {
            CoroutineScope(Dispatchers.Main).launch {
                val cookie = HQPornerAuth.solveCloudflareInWebView(HQPORNER_TEST_URL, forceReset = false)
                statusView.text = HQPornerSettings.getSessionStatusLabel(activity)
                val msg = if (cookie.isNotBlank()) "Sesi Cloudflare tersimpan" else "Verifikasi dibatalkan"
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            }
        }

        btnTest.setOnClickListener {
            statusView.text = "Menguji akses ke hqporner.com..."
            CoroutineScope(Dispatchers.IO).launch {
                val resultMsg = runCatching {
                    val res = app.get(
                        HQPORNER_TEST_URL,
                        headers = HQPornerAuth.buildHeaders(context = activity),
                        timeout = 20L
                    )
                    if (HQPornerAuth.isCloudflareChallenge(res)) {
                        "Tertahan Cloudflare (${res.code}). Silakan klik Verifikasi Cloudflare."
                    } else if (res.code in 200..299 && res.text.contains("box", ignoreCase = true)) {
                        "Berhasil! HQPorner dapat diakses (${res.code})."
                    } else {
                        "Respons HTTP ${res.code}"
                    }
                }.getOrElse { "Error: ${it.message}" }

                withContext(Dispatchers.Main) {
                    statusView.text = resultMsg
                    Toast.makeText(activity, resultMsg, Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnClear.setOnClickListener {
            HQPornerSettings.clearSession(activity)
            statusView.text = HQPornerSettings.getSessionStatusLabel(activity)
            Toast.makeText(activity, "Cookie HQPorner dihapus", Toast.LENGTH_SHORT).show()
        }

        dlg.show()
    }
}
