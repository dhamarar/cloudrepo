package com.indoav

import android.annotation.SuppressLint
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.lagradost.api.Log
import com.lagradost.cloudstream3.CommonActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Data hasil dekripsi `/video/header-key` dari player `header-mp4-player`.
 */
data class HeaderMp4Info(
    val url: String,
    val key: String,
    val iv: String,
    val encryptedHeaderSize: Int,
    val objectSize: Long,
    val userAgent: String
)

/**
 * Menampilkan dialog WebView interaktif agar pengguna dapat menekan Play dan
 * menyelesaikan verifikasi Cloudflare Turnstile pada video `data-header-mp4="1"`.
 *
 * Setelah verifikasi selesai dan player mendekripsi balasan `/video/header-key`,
 * hook JS membaca objek JSON `{url, key, iv, encrypted_header_size, object_size}`
 * lalu menutup dialog dan meneruskan streaming ke [IndoavProxy].
 */
object IndoavTurnstile {

    private const val TAG = "IndoavTurnstile"

    private val OBSERVER_JS = """
        (function() {
            if (window.__indoavBridgeHooked) return;
            window.__indoavBridgeHooked = true;
            function emitHeader(obj) {
                try {
                    if (obj && typeof obj === 'object' && obj.url && obj.key && obj.iv && obj.encrypted_header_size) {
                        window.IndoavBridge.onHeaderKey(JSON.stringify(obj));
                        return true;
                    }
                } catch (e) {}
                return false;
            }
            var origParse = JSON.parse;
            JSON.parse = function() {
                var res = origParse.apply(this, arguments);
                emitHeader(res);
                return res;
            };
            if (typeof ServiceWorker !== 'undefined' && ServiceWorker.prototype && ServiceWorker.prototype.postMessage) {
                var origPost = ServiceWorker.prototype.postMessage;
                ServiceWorker.prototype.postMessage = function(data) {
                    try {
                        if (data && data.type === 'vc-mp4-session' && data.url && data.key && data.iv && data.encryptedHeaderSize) {
                            window.IndoavBridge.onHeaderKey(JSON.stringify({
                                url: data.url,
                                key: data.key,
                                iv: data.iv,
                                encrypted_header_size: data.encryptedHeaderSize,
                                object_size: data.objectSize || 0
                            }));
                        }
                    } catch (e) {}
                    return origPost.apply(this, arguments);
                };
            }
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun resolveHeaderMp4(embedUrl: String, referer: String): HeaderMp4Info? {
        val activity = CommonActivity.activity ?: IndoavPlugin.currentActivity
        if (activity == null || activity.isFinishing || activity.isDestroyed) {
            Log.e(TAG, "Activity tidak tersedia untuk dialog verifikasi")
            return null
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
                        removeJavascriptInterface("IndoavBridge")
                        (parent as? ViewGroup)?.removeView(this)
                        destroy()
                    }
                }
            }

            fun finish(result: HeaderMp4Info?) {
                if (completed.compareAndSet(false, true)) {
                    mainHandler.post { cleanupOnMain() }
                    runCatching { continuation.resume(result) }
                }
            }

            continuation.invokeOnCancellation {
                if (completed.compareAndSet(false, true)) {
                    mainHandler.post { cleanupOnMain() }
                }
            }

            mainHandler.post {
                if (completed.get() || activity.isFinishing || activity.isDestroyed) {
                    finish(null)
                    return@post
                }

                val density = activity.resources.displayMetrics.density
                fun dp(value: Int): Int = (value * density).toInt()
                fun pill(colorHex: String): GradientDrawable = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(8).toFloat()
                    setColor(Color.parseColor(colorHex))
                }

                val outer = FrameLayout(activity).apply {
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    setBackgroundColor(Color.TRANSPARENT)
                }

                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(12).toFloat()
                        setColor(Color.parseColor("#121216"))
                    }
                    clipToOutline = true
                }

                val headerBar = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(10), dp(8))
                    setBackgroundColor(Color.parseColor("#1E1E24"))
                }

                val titleView = TextView(activity).apply {
                    text = "Memuat halaman verifikasi..."
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    typeface = Typeface.create("sans-serif", Typeface.BOLD)
                    maxLines = 2
                }
                headerBar.addView(
                    titleView,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = dp(8)
                    }
                )

                fun makeBtn(label: String, bgHex: String) = Button(activity).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = 12f
                    isAllCaps = false
                    background = pill(bgHex)
                    minWidth = 0
                    minimumWidth = 0
                    minHeight = 0
                    minimumHeight = 0
                    setPadding(dp(12), dp(6), dp(12), dp(6))
                }

                val btnReload = makeBtn("Ulang", "#2B3A4A")
                val btnCancel = makeBtn("Batal", "#6B2020")
                headerBar.addView(
                    btnReload,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(6) }
                )
                headerBar.addView(
                    btnCancel,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )
                card.addView(
                    headerBar,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                )

                var activeUa = IndoavProxy.USER_AGENT

                val webView = WebView(activity).apply {
                    val cleanUa = settings.userAgentString
                        .replace("; wv)", ")")
                        .replace("Version/4.0 ", "")
                        .trim()
                    if (cleanUa.isNotBlank()) {
                        settings.userAgentString = cleanUa
                        activeUa = cleanUa
                    }
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    settings.javaScriptCanOpenWindowsAutomatically = false
                    settings.setSupportMultipleWindows(false)
                    settings.setNeedInitialFocus(true)
                    isFocusable = true
                    isFocusableInTouchMode = true
                    minimumHeight = dp(200)
                    setBackgroundColor(Color.BLACK)

                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

                    webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    addJavascriptInterface(
                        object {
                            @JavascriptInterface
                            fun onHeaderKey(jsonStr: String) {
                                try {
                                    val json = JSONObject(jsonStr)
                                    val streamUrl = json.optString("url").trim()
                                    val key = json.optString("key").trim()
                                    val iv = json.optString("iv").trim()
                                    val encryptedHeaderSize = json.optInt("encrypted_header_size", 0)
                                    val objectSize = json.optLong("object_size", 0L)
                                    if (streamUrl.startsWith("http") &&
                                        key.isNotBlank() &&
                                        iv.isNotBlank() &&
                                        encryptedHeaderSize > 16
                                    ) {
                                        finish(
                                            HeaderMp4Info(
                                                url = streamUrl,
                                                key = key,
                                                iv = iv,
                                                encryptedHeaderSize = encryptedHeaderSize,
                                                objectSize = objectSize,
                                                userAgent = activeUa
                                            )
                                        )
                                    }
                                } catch (e: Exception) {
                                    Log.e(TAG, "Gagal parse header-key JSON: ${e.message}")
                                }
                            }
                        },
                        "IndoavBridge"
                    )

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            titleView.text = "Memuat halaman verifikasi..."
                            view?.evaluateJavascript(OBSERVER_JS, null)
                        }

                        override fun onPageCommitVisible(view: WebView?, url: String?) {
                            super.onPageCommitVisible(view, url)
                            view?.evaluateJavascript(OBSERVER_JS, null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            titleView.text = "Verifikasi IndoAV — Tap ▶ lalu selesaikan verifikasi"
                            view?.evaluateJavascript(OBSERVER_JS, null)
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            super.onReceivedError(view, request, error)
                            if (request?.isForMainFrame == true) {
                                titleView.text = "Gagal memuat (${error?.description ?: "error"}). Tap Ulang."
                            }
                        }

                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            if (request?.isForMainFrame == false) return false
                            val reqUri = request?.url ?: return false
                            return !isAllowedUri(reqUri)
                        }
                    }

                    setOnKeyListener { _, keyCode, event ->
                        if (event.action == KeyEvent.ACTION_DOWN &&
                            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                        ) {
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
                        }
                        false
                    }
                }
                webViewRef = webView

                card.addView(
                    webView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                )
                outer.addView(
                    card,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )

                val dialog = Dialog(activity).apply {
                    requestWindowFeature(Window.FEATURE_NO_TITLE)
                    setContentView(
                        outer,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    setCancelable(true)
                }
                dialogRef = dialog

                btnReload.setOnClickListener {
                    titleView.text = "Memuat ulang..."
                    webView.loadUrl(embedUrl, mapOf("Referer" to referer))
                }
                btnCancel.setOnClickListener { finish(null) }

                dialog.setOnCancelListener { finish(null) }
                dialog.setOnDismissListener { finish(null) }
                dialog.setOnShowListener {
                    webView.requestFocus()
                    webView.requestFocusFromTouch()
                }

                dialog.show()
                dialog.window?.apply {
                    setBackgroundDrawable(ColorDrawable(0xCC000000.toInt()))
                    setLayout(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }

                webView.loadUrl(embedUrl, mapOf("Referer" to referer))
            }
        }
    }

    private fun isAllowedUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "about" || scheme == "blob" || scheme == "data") return true
        val host = uri.host?.lowercase() ?: return false
        return host == "indoav.com" ||
            host.endsWith(".indoav.com") ||
            host == "indoav.app" ||
            host.endsWith(".indoav.app") ||
            host == "challenges.cloudflare.com"
    }
}
