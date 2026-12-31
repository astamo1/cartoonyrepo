package com.stardima

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

/**
 * StarDima core helpers. Pages are read with a plain request first; when
 * Cloudflare stops it, the URL is opened in one hidden WebView.
 */
internal const val DESKTOP_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
internal const val SITE_HOST = "stardima.com"
internal const val SITE_URL = "https://www.stardima.com"
internal const val HW_URL = "https://hyperwatching.com"

/** True when the HTML is Cloudflare's challenge page and not a real page. */
internal fun isChallengeHtml(html: String?): Boolean {
    if (html.isNullOrBlank()) return true
    val head = html.take(4000)
    return head.contains("Just a moment", ignoreCase = true) ||
        head.contains("cf-challenge", ignoreCase = true) ||
        head.contains("challenge-platform", ignoreCase = true) ||
        head.contains("Attention Required", ignoreCase = true) ||
        head.contains("Checking your browser", ignoreCase = true)
}

internal fun cookiesFor(url: String): String? = try {
    android.webkit.CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }
} catch (_: Throwable) {
    null
}

/** Browser-like headers. The site cookie is added only for the site itself. */
internal fun siteHeaders(url: String, referer: String? = null): Map<String, String> {
    val headers = LinkedHashMap<String, String>()
    headers["User-Agent"] = StarDimaBrowser.userAgent.ifBlank { DESKTOP_UA }
    headers["Accept"] = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    headers["Accept-Language"] = "ar,en-US;q=0.9,en;q=0.8"
    referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }
    if (url.contains(SITE_HOST, ignoreCase = true)) {
        cookiesFor(url)?.let { headers["Cookie"] = it }
    }
    return headers
}

/** Page HTML: plain request first, hidden browser when Cloudflare stops it. */
internal suspend fun fetchHtml(url: String, referer: String? = null): String? {
    val plain = runCatching {
        withTimeoutOrNull(15_000L) {
            app.get(
                url,
                headers = siteHeaders(url, referer),
                interceptor = CloudflareKiller(),
                allowRedirects = true
            ).text
        }
    }.getOrNull()
    if (!isChallengeHtml(plain)) return plain
    val fromBrowser = StarDimaBrowser.html(url, referer)
    if (!isChallengeHtml(fromBrowser)) return fromBrowser
    return plain ?: fromBrowser
}

internal suspend fun fetchDocument(url: String, referer: String? = null): Document? =
    fetchHtml(url, referer)?.let { html ->
        runCatching { Jsoup.parse(html, url) }.getOrNull()
    }

/** Sends one video link to the app with the headers the stream hosts need. */
internal suspend fun MainAPI.emitMediaLink(
    url: String,
    referer: String,
    label: String? = null,
    callback: (ExtractorLink) -> Unit
) {
    if (url.isBlank() || !url.startsWith("http")) return
    val isHls = url.contains(".m3u8", ignoreCase = true) ||
        url.contains(".m3u", ignoreCase = true)
    val headers = LinkedHashMap<String, String>()
    headers["User-Agent"] = StarDimaBrowser.userAgent.ifBlank { DESKTOP_UA }
    headers["Referer"] = referer
    if (referer.contains(SITE_HOST, ignoreCase = true)) {
        headers["Origin"] = SITE_URL
    }
    cookiesFor(url)?.let { headers["Cookie"] = it }
    callback(
        newExtractorLink(
            source = name,
            name = label ?: name,
            url = url,
            type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
        ) {
            this.referer = referer
            this.headers = headers
            this.quality = getQualityFromName(url)
        }
    )
}

private val STATIC_REQUEST = Regex(
    """\.(js|mjs|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf|eot|otf|map|vtt|srt|aac|m4s|ts|json|wasm)(\?|$)""",
    RegexOption.IGNORE_CASE
)
private val NOISE_HOSTS = listOf(
    "google", "gstatic", "googleapis", "cloudflare", "doubleclick",
    "googletagmanager", "google-analytics", "facebook", "yandex", "clarity.ms",
    "hotjar", "sentry", "jsdelivr", "unpkg", "cdnjs", "bootstrap",
    "fontawesome", "jquery", "stardima.app"
)
internal fun isNoiseHost(url: String): Boolean {
    val lower = url.lowercase()
    return NOISE_HOSTS.any { lower.contains(it) }
}
internal fun stripQuery(url: String): String =
    url.substringBefore("#").substringBefore("?")
/** True for a direct video file address (.mp4, .m3u8, ...). */
internal fun isMediaFileUrl(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    if (isNoiseHost(url)) return false
    val path = stripQuery(url).lowercase()
    return Regex("""\.(mp4|mkv|webm|mov|m4v|m3u8|m3u)$""").containsMatchIn(path)
}
/** Makes a relative or escaped address absolute. */
internal fun absolutizeUrl(rawIn: String?): String? {
    var raw = rawIn?.trim() ?: return null
    if (raw.isBlank()) return null
    if (raw.startsWith("data:") || raw.startsWith("blob:") || raw.startsWith("javascript:")) return null
    raw = raw.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    if (raw.startsWith("//")) raw = "https:$raw"
    if (raw.startsWith("/")) raw = SITE_URL + raw
    if (!raw.startsWith("http", ignoreCase = true)) return null
    return raw
}
/** True when a request made by the page can be a stream or an API answer. */
internal fun isInterestingRequest(url: String): Boolean {
    if (!url.startsWith("http", ignoreCase = true)) return false
    if (isNoiseHost(url)) return false
    val path = stripQuery(url)
    if (STATIC_REQUEST.containsMatchIn(path) && !isMediaFileUrl(url)) return false
    return true
}
internal fun isImageAsset(url: String) =
    url.contains(".svg", true) || url.contains(".png", true) ||
        url.contains(".jpg", true) || url.contains(".jpeg", true) || url.contains(".webp", true)
internal fun isPlayableCandidate(url: String): Boolean {
    if (!url.startsWith("http")) return false
    if (isImageAsset(url)) return false
    return url.contains(".m3u8", true) || url.contains(".mp4", true)
}
internal fun isExtractorHost(url: String): Boolean {
    if (!url.startsWith("http")) return false
    return Regex(
        """https?://(?:www\.)?(?:lulustream|uqload|krakenfiles|streamhg|earnvids|goodstream|darkibox|streamwish|vidhide|filelions|doodstream|streamtape|mixdrop|upstream|voe|strema\.top|hyperwatching)[^/\s]*""",
        RegexOption.IGNORE_CASE
    ).containsMatchIn(url)
}
internal fun isLikelyEmbedUrl(url: String): Boolean {
    if (!url.startsWith("http")) return false
    if (isImageAsset(url)) return false
    val lowered = url.lowercase()
    return lowered.contains("/embed/") ||
        lowered.contains("/e/") ||
        lowered.contains("player") ||
        lowered.contains("/watch/") ||
        lowered.contains("/iframe/")
}
internal fun isSafeFallbackUrl(url: String): Boolean =
    isPlayableCandidate(url) || isExtractorHost(url) || isLikelyEmbedUrl(url)
