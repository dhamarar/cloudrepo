package com.kraptor

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.view.Gravity
import android.view.KeyEvent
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
import android.widget.TextView
import com.lagradost.api.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume

private const val PORNHUB_BASE_URL = "https://www.pornhub.com"
private const val PORNHUB_APEX_URL = "https://pornhub.com"
private const val PORNHUB_MOBILE_URL = "https://m.pornhub.com"
private const val PORNHUB_LOGIN_URL = "$PORNHUB_BASE_URL/login"
private const val PORNHUB_HOME_URL = "$PORNHUB_BASE_URL/"
private const val PORNHUB_FEEDS_URL = "$PORNHUB_BASE_URL/feeds?section=videos"

private val PORNHUB_COOKIE_ORIGINS = listOf(
    PORNHUB_APEX_URL,
    PORNHUB_BASE_URL,
    PORNHUB_MOBILE_URL,
    "https://.pornhub.com"
)

private var pornhubActiveDialog: Dialog? = null
private val pornhubWaitingList = mutableListOf<Continuation<String>>()
private var pornhubIsProcessing = false

data class SessionVerifyResult(val ok: Boolean, val message: String)

fun parseCookieString(raw: String?): LinkedHashMap<String, String> {
    val map = LinkedHashMap<String, String>()
    if (raw.isNullOrBlank()) return map
    raw.split(";").forEach { part ->
        val trimmed = part.trim()
        val eqIdx = trimmed.indexOf('=')
        if (eqIdx > 0) {
            val k = trimmed.substring(0, eqIdx).trim()
            val v = trimmed.substring(eqIdx + 1).trim()
            if (k.isNotEmpty() && v.isNotEmpty()) {
                map[k] = v
            }
        }
    }
    return map
}

private fun isPornHubDomainOrigin(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (!host.endsWith("pornhub.com") && !host.endsWith("pornhub.org")) return null
    val scheme = uri.scheme ?: "https"
    return "$scheme://$host"
}

private fun clearWebViewCookiesForPornHub(extraOrigin: String? = null) {
    runCatching {
        val cookieManager = CookieManager.getInstance()
        val origins = (PORNHUB_COOKIE_ORIGINS + listOfNotNull(extraOrigin)).distinct()
        for (domainUrl in origins) {
            val cookies = cookieManager.getCookie(domainUrl) ?: continue
            for (pair in cookies.split(";")) {
                val name = pair.substringBefore("=").trim()
                if (name.isNotEmpty()) {
                    cookieManager.setCookie(domainUrl, "$name=; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/")
                    cookieManager.setCookie(
                        domainUrl,
                        "$name=; Domain=.pornhub.com; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=/"
                    )
                }
            }
        }
        cookieManager.flush()
    }
}

private fun readMergedWebViewCookies(extraOrigin: String? = null): String {
    val cookieManager = CookieManager.getInstance()
    val merged = LinkedHashMap<String, String>()
    val origins = (listOf(PORNHUB_APEX_URL, PORNHUB_BASE_URL) + listOfNotNull(
        extraOrigin?.takeUnless { it.contains("://m.", ignoreCase = true) }
    )).distinct()
    for (domainUrl in origins) {
        val raw = cookieManager.getCookie(domainUrl).orEmpty()
        merged.putAll(parseCookieString(raw))
    }
    merged["platform"] = "pc"
    return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
}

private fun seedAgeDisclaimerCookies() {
    runCatching {
        val cookieManager = CookieManager.getInstance()
        for (origin in listOf(PORNHUB_BASE_URL, PORNHUB_MOBILE_URL)) {
            cookieManager.setCookie(origin, "hasVisited=1; Path=/; Domain=.pornhub.com")
            cookieManager.setCookie(origin, "accessAgeDisclaimerPH=1; Path=/; Domain=.pornhub.com")
            cookieManager.setCookie(origin, "accessPH=1; Path=/; Domain=.pornhub.com")
        }
        cookieManager.flush()
    }
}

fun clearPornHubCookie(context: Context? = PornHubPlugin.appContextOrNull()) {
    PornHubSettings.clearAuth(context)
    clearWebViewCookiesForPornHub()
}

private fun saveWebViewSession(context: Context, cookie: String, userAgent: String?) {
    if (cookie.isNotBlank()) {
        val sanitized = parseCookieString(cookie).apply {
            this["platform"] = "pc"
        }.entries.joinToString("; ") { "${it.key}=${it.value}" }
        PornHubSettings.saveCookie(context, sanitized)
    }
    if (!userAgent.isNullOrBlank()) {
        PornHubSettings.saveUserAgent(context, userAgent)
    }
    runCatching {
        val cookieManager = CookieManager.getInstance()
        cookie.split(";").forEach { part ->
            val trimmed = part.trim()
            if (trimmed.isNotEmpty() && !trimmed.startsWith("platform=", ignoreCase = true)) {
                cookieManager.setCookie(PORNHUB_BASE_URL, trimmed)
            }
        }
        cookieManager.flush()
    }
}

private fun hasAuthCookie(cookieString: String): Boolean {
    val map = parseCookieString(cookieString)
    return !map["il"].isNullOrBlank() ||
        (!map["__l"].isNullOrBlank() && !map["__s"].isNullOrBlank())
}

private fun isAuthInProgressUrl(url: String): Boolean {
    val lower = url.lowercase()
    return lower.contains("/login") ||
        lower.contains("/authenticate") ||
        lower.contains("/user/login") ||
        lower.contains("accounts.google.") ||
        lower.contains("discord.com") ||
        lower.contains("twitter.com") ||
        lower.contains("x.com/i/")
}

suspend fun verifyPornHubSession(context: Context? = PornHubPlugin.appContextOrNull()): SessionVerifyResult =
    withContext(Dispatchers.IO) {
        val cookie = PornHubSettings.getCookie(context)
        if (cookie.isBlank()) {
            return@withContext SessionVerifyResult(false, "Belum ada cookie tersimpan. Silakan Login via WebView.")
        }
        try {
            val api = PornHub()
            api.verifyFeedsSession()
        } catch (e: Exception) {
            SessionVerifyResult(false, "Error verifikasi: ${e.message ?: "unknown"}")
        }
    }

@SuppressLint("SetJavaScriptEnabled")
suspend fun pornhubWebViewLogin(
    context: Context,
    username: String,
    password: String,
    forceRefresh: Boolean = false
): String {
    val saved = PornHubSettings.getCookie(context)
    if (!forceRefresh && saved.isNotBlank() && hasAuthCookie(saved)) {
        return saved
    }

    val activity = (context as? Activity) ?: PornHubPlugin.currentActivity
    if (activity == null) {
        Log.e("PornHubLogin", "No Activity context available for WebView login dialog")
        return ""
    }

    if (pornhubIsProcessing) {
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { pornhubWaitingList.remove(cont) }
            pornhubWaitingList.add(cont)
        }
    }

    pornhubIsProcessing = true

    return suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            pornhubWaitingList.remove(continuation)
            if (pornhubWaitingList.isEmpty()) pornhubIsProcessing = false
        }

        MainScope().launch {
            var resumed = false
            var latestUa: String? = null
            var retriedRedirectReset = false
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

            val headerWrapper = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#16181A"))
                setPadding(16, 12, 16, 10)
            }

            val infoText = TextView(activity).apply {
                text = "Memuat pornhub.com/login..."
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 2
            }
            headerWrapper.addView(infoText, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = 8 })

            val buttonRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            fun makeBarBtn(label: String, bgHex: String): Button = Button(activity).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor(bgHex))
                setPadding(14, 6, 14, 6)
                minHeight = 0
                minimumHeight = 0
                minWidth = 0
                minimumWidth = 0
            }

            val btnHome = makeBarBtn("Home", "#2B3A4A")
            val btnLoginPage = makeBarBtn("Login", "#3B4A6B")
            val btnReset = makeBarBtn("Reset", "#5A4214")
            val btnCapture = makeBarBtn("Simpan", "#2D6A4F")
            val btnCancel = makeBarBtn("Tutup", "#6B2020")

            buttonRow.addView(btnHome, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = 6 })
            buttonRow.addView(btnLoginPage, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = 6 })
            buttonRow.addView(btnReset, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = 6 })
            buttonRow.addView(btnCapture, LinearLayout.LayoutParams(0, -2, 1.1f).apply { rightMargin = 6 })
            buttonRow.addView(btnCancel, LinearLayout.LayoutParams(0, -2, 1f))
            headerWrapper.addView(buttonRow, LinearLayout.LayoutParams(-1, -2))

            root.addView(headerWrapper, LinearLayout.LayoutParams(-1, -2))

            val webView = WebView(activity).apply {
                val cleanUa = settings.userAgentString
                    .replace("; wv)", ")")
                    .replace("Version/4.0 ", "")
                    .trim()
                settings.userAgentString = cleanUa
                latestUa = cleanUa

                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.databaseEnabled = true
                settings.cacheMode = WebSettings.LOAD_DEFAULT
                settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                settings.useWideViewPort = true
                settings.loadWithOverviewMode = true
                settings.javaScriptCanOpenWindowsAutomatically = true
                settings.setSupportMultipleWindows(true)
                settings.builtInZoomControls = true
                settings.displayZoomControls = false
                settings.setNeedInitialFocus(true)
                isFocusable = true
                isFocusableInTouchMode = true
                minimumHeight = (screenHeight * 0.75f).toInt()
                setBackgroundColor(Color.WHITE)

                CookieManager.getInstance().setAcceptCookie(true)
                CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                webChromeClient = object : WebChromeClient() {
                    override fun onCreateWindow(
                        view: WebView?,
                        isDialog: Boolean,
                        isUserGesture: Boolean,
                        resultMsg: android.os.Message?
                    ): Boolean {
                        val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                        transport.webView = view
                        resultMsg.sendToTarget()
                        return true
                    }
                }

                setOnKeyListener { _, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                        evaluateJavascript(
                            """
                            (function() {
                                var el = document.activeElement;
                                if (!el || el.tagName === 'IFRAME' || el.tagName === 'INPUT' || el.tagName === 'TEXTAREA') return;
                                var opts = { bubbles: true, cancelable: true, view: window };
                                el.dispatchEvent(new MouseEvent('mousedown', opts));
                                el.dispatchEvent(new MouseEvent('mouseup', opts));
                                el.dispatchEvent(new MouseEvent('click', opts));
                            })();
                            """.trimIndent(),
                            null
                        )
                        return@setOnKeyListener true
                    }
                    false
                }
            }

            root.addView(
                webView,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            )

            fun cleanupWebView() {
                runCatching {
                    webView.stopLoading()
                    webView.destroy()
                }
            }

            fun safeResumeAll(value: String) {
                if (!resumed) {
                    resumed = true
                    runCatching { continuation.resume(value) }
                }
                val copy = pornhubWaitingList.toList()
                pornhubWaitingList.clear()
                copy.forEach { runCatching { it.resume(value) } }
                pornhubIsProcessing = false
            }

            val safeUser = username
                .replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\n", "")
                .replace("\r", "")
            val safePass = password
                .replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\n", "")
                .replace("\r", "")

            val helperJs = """
                (function() {
                    try {
                        var ageBtn = document.querySelector('#age-verification-container button, .js-closeAgeModal, button[data-label="over18"]');
                        if (ageBtn) ageBtn.click();

                        var toggleBtn = document.querySelector('.js-toggleLogin');
                        var emailWrap = document.querySelector('.js-emailPassLogin');
                        if (toggleBtn && emailWrap && '$safeUser' && emailWrap.offsetParent === null) {
                            toggleBtn.click();
                        }

                        var u = document.querySelector('input[name="email"], input[name="username"], #usernameModal, #username');
                        var p = document.querySelector('input[name="password"], #passwordModal, #password');
                        var r = document.querySelector('input[name="remember_me"], input[name="remember"], #remember_me');
                        if (u && '$safeUser' && !u.value) {
                            u.value = '$safeUser';
                            u.dispatchEvent(new Event('input', {bubbles: true}));
                            u.dispatchEvent(new Event('change', {bubbles: true}));
                        }
                        if (p && '$safePass' && !p.value) {
                            p.value = '$safePass';
                            p.dispatchEvent(new Event('input', {bubbles: true}));
                            p.dispatchEvent(new Event('change', {bubbles: true}));
                        }
                        if (r && !r.checked) {
                            r.checked = true;
                        }
                    } catch (e) {}
                })();
            """.trimIndent()

            var currentPageUrl = PORNHUB_LOGIN_URL

            webView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank()) currentPageUrl = url
                    infoText.text = "Memuat: ${url?.removePrefix("https://")?.take(50) ?: "..."}"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (!url.isNullOrBlank()) currentPageUrl = url
                    latestUa = view?.settings?.userAgentString ?: latestUa
                    infoText.text = "URL: ${currentPageUrl.removePrefix("https://").take(45)} | Login lalu Simpan"
                    view?.evaluateJavascript(helperJs, null)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        val desc = error?.description?.toString().orEmpty()
                        val code = error?.errorCode ?: 0
                        if (!retriedRedirectReset && (code == ERROR_REDIRECT_LOOP || desc.contains("TOO_MANY_REDIRECTS", true))) {
                            retriedRedirectReset = true
                            infoText.text = "Redirect loop terdeteksi, mereset cookie & membuka Home..."
                            clearWebViewCookiesForPornHub(isPornHubDomainOrigin(currentPageUrl))
                            seedAgeDisclaimerCookies()
                            view?.post { view.loadUrl(PORNHUB_HOME_URL) }
                        } else {
                            infoText.text = "Error $code: $desc (coba tombol Reset / cek VPN & DNS)"
                        }
                    }
                }
            }

            seedAgeDisclaimerCookies()
            webView.loadUrl(PORNHUB_LOGIN_URL)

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
                    @Suppress("DEPRECATION")
                    setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                }
            }
            pornhubActiveDialog = dialog

            btnHome.setOnClickListener {
                webView.loadUrl(PORNHUB_HOME_URL)
            }

            btnLoginPage.setOnClickListener {
                webView.loadUrl(PORNHUB_LOGIN_URL)
                webView.postDelayed({
                    webView.evaluateJavascript(
                        """
                        (function() {
                            if (typeof signinbox !== 'undefined' && typeof signinbox.show === 'function') {
                                signinbox.show();
                            } else {
                                var btn = document.querySelector('#headerLoginLink, .js-loginBtn, a[href*="/login"]');
                                if (btn) btn.click();
                            }
                        })();
                        """.trimIndent(),
                        null
                    )
                }, 600)
            }

            btnReset.setOnClickListener {
                retriedRedirectReset = false
                clearWebViewCookiesForPornHub(isPornHubDomainOrigin(currentPageUrl))
                seedAgeDisclaimerCookies()
                webView.clearCache(true)
                infoText.text = "Cookie WebView direset, memuat ulang Login..."
                webView.loadUrl(PORNHUB_LOGIN_URL)
            }

            btnCapture.setOnClickListener {
                val cookie = readMergedWebViewCookies(isPornHubDomainOrigin(currentPageUrl))
                saveWebViewSession(activity, cookie, latestUa)
                dialog.dismiss()
                cleanupWebView()
                safeResumeAll(cookie)
            }

            btnCancel.setOnClickListener {
                dialog.dismiss()
                cleanupWebView()
                safeResumeAll("")
            }

            dialog.setOnShowListener {
                webView.requestFocus()
                webView.requestFocusFromTouch()
            }
            dialog.setOnDismissListener {
                if (!resumed) {
                    cleanupWebView()
                    safeResumeAll("")
                }
                pornhubActiveDialog = null
            }

            MainScope().launch {
                while (dialog.isShowing) {
                    delay(1500)
                    val extraOrigin = isPornHubDomainOrigin(currentPageUrl)
                    val currentCookie = readMergedWebViewCookies(extraOrigin)
                    if (extraOrigin != null && hasAuthCookie(currentCookie) && !isAuthInProgressUrl(currentPageUrl)) {
                        delay(500)
                        val finalCookie = readMergedWebViewCookies(isPornHubDomainOrigin(currentPageUrl))
                        saveWebViewSession(activity, finalCookie, latestUa)
                        webView.evaluateJavascript(
                            "document.body.innerHTML='<h2 style=\"color:#1b4332;text-align:center;margin-top:25%\">Login Berhasil! Menyimpan sesi...</h2>'",
                            null
                        )
                        delay(700)
                        dialog.dismiss()
                        cleanupWebView()
                        safeResumeAll(finalCookie)
                        return@launch
                    }
                }
            }

            dialog.show()
        }
    }
}
