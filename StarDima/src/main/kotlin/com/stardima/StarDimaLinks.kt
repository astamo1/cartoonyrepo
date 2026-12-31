package com.stardima
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
private val NON_MEDIA_EXT = Regex(
    """\.(js|mjs|css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf|eot|otf|map|vtt|srt|aac|m4s|ts|json|wasm|xml|txt)(\?|$)""",
    RegexOption.IGNORE_CASE
)
private val DATA_PATH = Regex(
    """/api(/|\?|$)|/(stream|streams|play|player|source|sources|video|media|episode|episodes|server|servers|file|files|hls|manifest|resolve|playback|get)(/|\?|$)""",
    RegexOption.IGNORE_CASE
)
private val JSON_URL_FIELD = Regex(
    """["'](?:url|file|src|source|stream|video|link|hls|playlist|m3u8|mp4|embed|embedUrl|playerUrl|videoUrl|streamUrl|srcUrl)["']\s*:\s*["']([^"']+)["']""",
    RegexOption.IGNORE_CASE
)
private val URL_IN_TEXT = Regex("""https?://[^"'\s<>\\)]+""", RegexOption.IGNORE_CASE)
/** True for an API address that may answer with a stream address. */
private fun isDataUrl(url: String, pageUrl: String): Boolean {
    if (url == pageUrl) return false
    val lower = url.lowercase()
    if (!lower.startsWith("http")) return false
    if (isNoiseHost(url)) return false
    val path = stripQuery(lower)
    if (NON_MEDIA_EXT.containsMatchIn(path)) return false
    if (isMediaFileUrl(url)) return false
    if (lower.contains(SITE_HOST)) return DATA_PATH.containsMatchIn(path)
    return lower.contains("api.") || lower.contains("/api/") || DATA_PATH.containsMatchIn(path)
}
/** True for an embedded player page on another host. */
private fun isEmbedUrl(url: String, pageUrl: String): Boolean {
    if (url == pageUrl) return false
    val lower = url.lowercase()
    if (!lower.startsWith("http")) return false
    if (isNoiseHost(url)) return false
    if (lower.contains(SITE_HOST)) return false
    if (lower.contains("api.")) return false
    val path = stripQuery(lower)
    if (NON_MEDIA_EXT.containsMatchIn(path)) return false
    if (isMediaFileUrl(url)) return false
    return Regex("""/(embed|player|iframe|video|watch|play|e|v)(/|\?|$)""").containsMatchIn(path)
}
internal suspend fun MainAPI.collectLinks(
    data: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val pageUrl = data
    val candidates = LinkedHashSet<String>()
    if (data.contains("hyperwatching.com/iframe/")) {
        if (runCatching { tryHyperwatching(data, subtitleCallback, callback) }.getOrDefault(false)) return true
    }
    val sniff = StarDimaBrowser.sniff(pageUrl, mainUrl, 50_000L)
    for (raw in sniff.urls) absolutizeUrl(raw)?.let { candidates.add(it) }
    val html = sniff.html?.takeIf { !isChallengeHtml(it) } ?: fetchHtml(pageUrl, mainUrl)
    if (!html.isNullOrBlank()) {
        val doc = runCatching { Jsoup.parse(html, pageUrl) }.getOrNull()
        if (doc != null) collectFromPage(doc, pageUrl, candidates)
    }
    val tried = HashSet<String>()
    for (u in candidates.toList()) {
        if (!isMediaFileUrl(u)) continue
        if (!tried.add(u)) continue
        if (emitDirect(u, pageUrl, subtitleCallback, callback)) return true
    }
    for (u in candidates.filter { isDataUrl(it, pageUrl) }.take(6)) {
        if (!tried.add(u)) continue
        if (resolveData(u, pageUrl, 1, tried, subtitleCallback, callback)) return true
    }
    for (u in candidates.filter { it.contains("hyperwatching.com/iframe/") }.take(3)) {
        if (!tried.add(u)) continue
        val ok = runCatching {
            tryHyperwatching(u, subtitleCallback, callback)
        }.getOrDefault(false)
        if (ok) return true
    }
    for (u in candidates.filter { isEmbedUrl(it, pageUrl) }.take(6)) {
        if (!tried.add(u)) continue
        val ok = runCatching {
            loadExtractor(u, pageUrl, subtitleCallback, callback)
        }.getOrDefault(false)
        if (ok) return true
    }
    return false
}
/** Sends one direct stream address to the app, or tries the extractor list. */
private suspend fun MainAPI.emitDirect(
    url: String,
    referer: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val isHls = url.contains(".m3u8", ignoreCase = true) || url.contains(".m3u", ignoreCase = true)
    if (isHls) {
        val links = runCatching {
            M3u8Helper.generateM3u8(name, url, referer = referer)
        }.getOrDefault(emptyList())
        if (links.isNotEmpty()) {
            links.forEach(callback)
            return true
        }
    }
    if (isHls || isMediaFileUrl(url)) {
        emitMediaLink(url, referer, callback = callback)
        return true
    }
    return runCatching { loadExtractor(url, referer, subtitleCallback, callback) }.getOrDefault(false)
}
/** Reads an API answer: an HLS playlist, or JSON that holds the stream address. */
private suspend fun MainAPI.resolveData(
    url: String,
    referer: String,
    depth: Int,
    tried: MutableSet<String>,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    if (depth > 2) return false
    val text = fetchHtml(url, referer) ?: return false
    if (text.isBlank()) return false
    if (text.trimStart().startsWith("#EXTM3U")) {
        return emitDirect(url, referer, subtitleCallback, callback)
    }
    val inner = LinkedHashSet<String>()
    JSON_URL_FIELD.findAll(text).forEach { m ->
        absolutizeUrl(m.groupValues[1])?.let { inner.add(it) }
    }
    val clean = text.replace("\\/", "/").replace("\\u0026", "&").replace("&amp;", "&")
    URL_IN_TEXT.findAll(clean).forEach { m ->
        val u = m.value.trimEnd(',', ';', '}', ']', ')')
        absolutizeUrl(u)?.let { inner.add(it) }
    }
    for (u in inner.take(12)) {
        if (u == url) continue
        if (!isMediaFileUrl(u)) continue
        if (!tried.add(u)) continue
        if (emitDirect(u, referer, subtitleCallback, callback)) return true
    }
    if (depth < 2) {
        for (u in inner.take(12)) {
            if (u == url || isMediaFileUrl(u)) continue
            if (!isDataUrl(u, referer)) continue
            if (!tried.add(u)) continue
            if (resolveData(u, referer, depth + 1, tried, subtitleCallback, callback)) return true
        }
    }
    return false
}
/** Adds the player addresses that the finished page HTML holds. */
private fun collectFromPage(doc: Document, pageUrl: String, into: MutableSet<String>) {
    fun add(raw: String?) {
        val u = absolutizeUrl(raw) ?: return
        if (isNoiseHost(u)) return
        if (u == pageUrl) return
        val path = stripQuery(u.lowercase())
        if (NON_MEDIA_EXT.containsMatchIn(path) && !isMediaFileUrl(u)) return
        into.add(u)
    }
    doc.select("video[src], video source[src], audio[src]").forEach {
        add(it.attr("abs:src").ifBlank { it.attr("src") })
    }
    doc.select("video[data-src], video source[data-src], source[data-src]").forEach {
        add(it.attr("data-src"))
    }
    doc.select("iframe[src], iframe[data-src], embed[src], object[data]").forEach {
        add(
            it.attr("abs:src")
                .ifBlank { it.attr("abs:data-src") }
                .ifBlank { it.attr("src") }
                .ifBlank { it.attr("data-src") }
                .ifBlank { it.attr("data") }
        )
    }
    doc.select("[data-file], [data-url], [data-video], [data-source], [data-stream], [data-embed], [data-player]")
        .forEach { el ->
            for (attr in listOf(
                "data-file", "data-url", "data-video", "data-source",
                "data-stream", "data-embed", "data-player"
            )) {
                add(el.attr(attr))
            }
        }
    val html = doc.html().replace("\\/", "/").replace("&amp;", "&")
    Regex(
        """https?://[^"'\s<>\\)]+?\.(?:m3u8|mp4|mkv|webm|mov|m4v)(?:\?[^"'\s<>\\)]*)?""",
        RegexOption.IGNORE_CASE
    ).findAll(html).forEach { add(it.value) }
    JSON_URL_FIELD.findAll(html).forEach { add(it.groupValues[1]) }
}
