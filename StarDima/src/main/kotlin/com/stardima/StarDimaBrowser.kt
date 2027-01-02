package com.stardima

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * One hidden WebView that is reused for every page, so Cloudflare's clearance
 * cookie stays valid. All calls run on the main thread and one page loads at a
 * time, because CloudStream asks for several pages at once.
 */
internal object StarDimaBrowser {
    private val mutex = Mutex()

    @Volatile private var view: WebView? = null

    @Volatile var userAgent: String = ""

    /** HTML of [url] after JavaScript runs, or null on timeout. */
    suspend fun html(url: String, referer: String? = null, timeoutMs: Long = 30_000L): String? =
        mutex.withLock {
            val context = StarDimaPlugin.appContext ?: return null
            // A page that ran before may have cleared Cloudflare; try plain again.
            val quick = fetchPlain(url, referer, 8_000L)
            if (!isChallengeHtml(quick)) return@withLock quick
            try {
                withContext(Dispatchers.Main) { open(context, url, referer, timeoutMs) }
            } catch (_: Throwable) {
                null
            }
        }

    /**
     * Opens [url] in the hidden browser, presses play and the server buttons,
     * and reports every stream or API request the page makes.
     */
    suspend fun sniff(
        url: String,
        referer: String? = null,
        timeoutMs: Long = 30_000L
    ): SniffResult = mutex.withLock {
        val context = StarDimaPlugin.appContext ?: return@withLock SniffResult(null, emptyList())
        try {
            withContext(Dispatchers.Main) { openAndCapture(context, url, referer, timeoutMs) }
        } catch (_: Throwable) {
            SniffResult(null, emptyList())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun create(context: Context): WebView {
        val webView = WebView(context)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        userAgent = webView.settings.userAgentString.orEmpty()
        CookieManager.getInstance().setAcceptCookie(true)
        try {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        } catch (_: Throwable) {
        }
        webView.webViewClient = WebViewClient()
        attachHidden(webView, context)
        return webView
    }

    /** Puts the hidden WebView in the window so page scripts and Cloudflare run normally. */
    private fun attachHidden(webView: WebView, context: Context) {
        try {
            val root = CfxSolver.currentActivity
                ?.takeIf { !it.isFinishing }
                ?.findViewById<android.view.ViewGroup>(android.R.id.content)
                ?: (context as? android.app.Activity)
                    ?.findViewById<android.view.ViewGroup>(android.R.id.content)
            if (root != null && webView.parent == null) {
                webView.alpha = 0f
                webView.translationX = 10000f
                webView.isFocusable = false
                webView.isFocusableInTouchMode = false
                webView.isClickable = false
                root.addView(
                    webView,
                    android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT
                    )
                )
            }
        } catch (_: Throwable) {
        }
    }

    private suspend fun openAndCapture(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long
    ): SniffResult {
        val captured = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val webView = try {
            view ?: create(context).also { view = it }
        } catch (_: Throwable) {
            return SniffResult(null, emptyList())
        }
        attachHidden(webView, context)
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                try {
                    val target = request?.url?.toString()
                    if (!target.isNullOrBlank() && isInterestingRequest(target)) {
                        captured.add(target)
                    }
                } catch (_: Throwable) {
                }
                return null
            }
        }
        try {
            val extra = HashMap<String, String>()
            if (!referer.isNullOrBlank()) extra["Referer"] = referer
            webView.loadUrl(url, extra)
        } catch (_: Throwable) {
            return SniffResult(null, emptyList())
        }

        val found = LinkedHashSet<String>()
        val deadline = System.currentTimeMillis() + timeoutMs
        var tick = 0
        while (System.currentTimeMillis() < deadline) {
            delay(1_200L)
            // First press play, then try the next servers if nothing plays.
            val phase = when {
                tick < 2 -> 0
                tick < 5 -> 1
                tick < 8 -> 2
                else -> 3
            }
            val script = SNIFF_SCRIPT.replace("__PHASE__", phase.toString())
            val probe = evalList(webView, script)
            val snapshot = synchronized(captured) { captured.toList() }

            var stream: String? = null
            var hyper = false
            for (raw in snapshot + probe) {
                val abs = absolutizeUrl(raw) ?: continue
                found.add(abs)
                if (stream == null && isMediaFileUrl(abs)) stream = abs
                if (isHyperUrl(abs)) hyper = true
            }
            // A direct stream or the player link is all we need; stop early.
            if (stream != null || hyper) break
            tick++
        }

        val html = readHtml(webView)
        val snapshot = synchronized(captured) { captured.toList() }
        for (raw in snapshot) absolutizeUrl(raw)?.let { found.add(it) }
        // Stop the player so it does not keep downloading on the phone.
        try {
            webView.evaluateJavascript(
                "(function(){try{document.querySelectorAll('video').forEach(function(v){try{v.pause();v.removeAttribute('src');v.load();}catch(_){}})}catch(_){}})()",
                null
            )
        } catch (_: Throwable) {
        }
        return SniffResult(html, found.toList())
    }

    private suspend fun open(
        context: Context,
        url: String,
        referer: String?,
        timeoutMs: Long
    ): String? {
        val webView = try {
            view ?: create(context).also { view = it }
        } catch (_: Throwable) {
            return null
        }
        attachHidden(webView, context)
        try {
            val extra = HashMap<String, String>()
            if (!referer.isNullOrBlank()) extra["Referer"] = referer
            webView.loadUrl(url, extra)
        } catch (_: Throwable) {
            return null
        }

        val deadline = System.currentTimeMillis() + timeoutMs
        var best = ""
        var last = ""
        var firstRealAt = 0L
        while (System.currentTimeMillis() < deadline) {
            delay(700L)
            val html = readHtml(webView)
            if (html.isNullOrBlank()) continue
            if (isChallengeHtml(html)) {
                last = ""
                continue
            }
            val now = System.currentTimeMillis()
            if (firstRealAt == 0L) firstRealAt = now
            if (html.length > best.length) best = html
            // Wait for the page scripts (episode lists, season tabs) to finish:
            // return once the HTML stops changing, or 3s after the first real page.
            if (html.length > 1_500 && html == last) return html
            if (html.length > 1_500 && now - firstRealAt > 3_000L) return html
            last = html
        }
        return best.ifBlank { null }
    }

    private suspend fun readHtml(webView: WebView): String? = suspendCancellableCoroutine { cont ->
        try {
            webView.evaluateJavascript(
                "(function(){try{return document.documentElement.outerHTML||''}catch(e){return ''}})()"
            ) { value ->
                if (cont.isActive) cont.resume(decodeJsString(value))
            }
        } catch (_: Throwable) {
            if (cont.isActive) cont.resume(null)
        }
    }

    private suspend fun evalList(webView: WebView, script: String): List<String> {
        val raw = suspendCancellableCoroutine<String?> { cont ->
            try {
                webView.evaluateJavascript(script) { value ->
                    if (cont.isActive) cont.resume(value)
                }
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(null)
            }
        } ?: return emptyList()
        val text = decodeJsString(raw) ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(text)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i, "").takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    /** evaluateJavascript returns a JSON string literal; unwrap it. */
    private fun decodeJsString(raw: String?): String? {
        if (raw.isNullOrBlank() || raw == "null") return null
        return runCatching {
            org.json.JSONObject("{\"v\":$raw}").optString("v", "")
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
