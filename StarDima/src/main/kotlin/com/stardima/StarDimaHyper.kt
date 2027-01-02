@file:Suppress("DEPRECATION", "DEPRECATION_ERROR", "NewApi")

package com.stardima

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Hyperwatching player (v2). The site now uses short page links:
 *
 *   https://v2.hyperwatching.com/watch/{hashid}
 *
 * The page holds the server list as JSON (one entry per host with its link id).
 * Each server gives its embed page by:
 *
 *   https://v2.hyperwatching.com/embed/{hashid}/server/{link_id}/url
 *   -> {"watch_url": "https://uqload.vc/embed-....html", ...}
 *
 * The embed page is then handed to the matching host extractor.
 */

internal const val HW_V2 = "https://v2.hyperwatching.com"

private val HYPER_PATH = Regex("""/(?:watch|iframe|embed|download)/([A-Za-z0-9]+)""")

/** True for any hyperwatching player link (old /iframe or new /watch). */
internal fun isHyperUrl(url: String): Boolean {
    if (!url.contains("hyperwatching.com", ignoreCase = true)) return false
    return HYPER_PATH.containsMatchIn(url)
}

internal fun hyperHashId(url: String): String =
    HYPER_PATH.find(url)?.groupValues?.get(1)?.trim().orEmpty()

internal suspend fun MainAPI.tryHyperwatching(
    iframeUrl: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    val hashid = hyperHashId(iframeUrl)
    if (hashid.isBlank()) return false

    val watchPage = "$HW_V2/watch/$hashid"
    val pageHeaders = mapOf(
        "User-Agent" to DESKTOP_UA,
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to "$SITE_URL/"
    )
    val watchHtml = runCatching {
        withTimeoutOrNull(12_000L) { app.get(watchPage, headers = pageHeaders).text }
    }.getOrNull() ?: return false

    val servers = parseHyperServers(watchHtml)
    if (servers.isEmpty()) return false

    // Try the hosts that work best in the app first.
    val ordered = servers.sortedBy { (_, label) ->
        val n = label.lowercase()
        when {
            n.contains("lulu") -> 0
            n.contains("uqload") -> 1
            n.contains("streamhg") || n.contains("hgcloud") -> 2
            n.contains("mixdrop") -> 3
            n.contains("strema") || n.contains("streamwish") -> 4
            else -> 5
        }
    }

    var found = false
    val deadline = System.currentTimeMillis() + 30_000L
    for ((linkId, label) in ordered) {
        if (System.currentTimeMillis() > deadline) break
        val watchUrl = resolveHyperServer(hashid, linkId, watchPage) ?: continue
        val ok = runCatching {
            withTimeoutOrNull(15_000L) {
                tryServer(watchUrl, label, watchPage, subtitleCallback, callback)
            }
        }.getOrNull() ?: false
        if (ok) {
            found = true
            break
        }
    }
    return found
}

/** Reads the server list out of the Inertia page data or the raw markup. */
internal fun parseHyperServers(html: String): List<Pair<String, String>> {
    val out = ArrayList<Pair<String, String>>()
    fun add(id: String, name: String) {
        val clean = id.trim()
        if (clean.isEmpty() || out.any { it.first == clean }) return
        out.add(clean to name.trim().ifBlank { "Server" })
    }
    val jsonText = Regex("""data-page="([^"]*)""").find(html)?.groupValues?.get(1)
        ?.replace("&quot;", "\"")
        ?.replace("&#039;", "'")
        ?.replace("&amp;", "&")
    val root = jsonText?.let { runCatching { JSONObject(it) }.getOrNull() }
    val video = root?.optJSONObject("props")?.optJSONObject("video")
    val arr = video?.optJSONArray("servers")
    if (arr != null) {
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            add(s.optString("id"), s.optString("name"))
        }
    }
    if (out.isEmpty()) {
        // Fallback for plain JSON or escaped data: "id":123, ... "name":"Uqload".
        val re = Regex(""""id"\s*:\s*"?(\d+)"?\s*,\s*"server_id"\s*:\s*\d+\s*,\s*"name"\s*:\s*"([^"]+)"""")
        re.findAll(html).forEach { add(it.groupValues[1], it.groupValues[2]) }
    }
    return out
}

/** Asks the player API for the embed page of one server. */
private suspend fun resolveHyperServer(
    hashid: String,
    linkId: String,
    watchPage: String
): String? {
    val url = "$HW_V2/embed/$hashid/server/$linkId/url"
    val headers = mapOf(
        "User-Agent" to DESKTOP_UA,
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Referer" to watchPage,
        "X-Requested-With" to "XMLHttpRequest"
    )
    val text = runCatching {
        withTimeoutOrNull(10_000L) { app.get(url, headers = headers).text }
    }.getOrNull() ?: return null
    val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
    return json.optString("watch_url").trim().ifBlank { null }
}

/** Turns one embed link into a playable link, with the host extractor. */
private suspend fun MainAPI.tryServer(
    watchUrl: String,
    label: String,
    referer: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    if (isMediaFileUrl(watchUrl)) {
        emitMediaLink(watchUrl, referer, label, callback)
        return true
    }
    var emitted = false
    val emit: (ExtractorLink) -> Unit = { link ->
        emitted = true
        callback(link)
    }
    val lower = watchUrl.lowercase()
    runCatching {
        when {
            lower.contains("lulustream") || lower.contains("luluvdo") || lower.contains("kinoger") ->
                StarDimaLuluStreamExtractor().getUrl(watchUrl, referer, subtitleCallback, emit)
            lower.contains("uqload") ->
                UqloadExtractor().getUrl(watchUrl, referer, subtitleCallback, emit)
            lower.contains("hgcloud") || lower.contains("streamhg") || lower.contains("vibuxer") ->
                StreamHgExtractor().getUrl(watchUrl, referer, subtitleCallback, emit)
            lower.contains("mixdrop") || lower.contains("mxdrop") ->
                MixdropExtractor().getUrl(watchUrl, referer, subtitleCallback, emit)
            else -> loadExtractor(watchUrl, referer, subtitleCallback, emit)
        }
    }
    if (emitted) return true
    // Host extractor gave nothing; let the app's extractor list try.
    return runCatching {
        loadExtractor(watchUrl, referer, subtitleCallback, emit)
    }.getOrDefault(false)
}
