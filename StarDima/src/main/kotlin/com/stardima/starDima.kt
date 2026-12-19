package com.stardima

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.JsUnpacker
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONObject
import java.net.URL
import java.net.URLDecoder

/**
 * Fresh, minimal Cloudstream provider for Stardima.
 * Playback is deliberately restricted to the Lulustream server.
 */
class StarDima : MainAPI() {
    override var mainUrl = "https://www.stardima.com"
    override var name = "StarDima"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime, TvType.Movie)

    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private val hyperwatchingUrl = "https://v2.hyperwatching.com"

    private fun headers(referer: String = "$mainUrl/") = mapOf(
        "User-Agent" to desktopUa,
        "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8",
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Referer" to referer
    )

    private fun ajaxHeaders(referer: String = "$mainUrl/") = headers(referer) + mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "Accept" to "application/json, text/plain, */*"
    )

    override val mainPage = mainPageOf(
        "" to "الرئيسية",
        "newrelases" to "المضاف حديثاً",
        "mosalsalat" to "مسلسلات",
        "aflam" to "أفلام"
    )

    private fun isMovie(url: String) = url.contains("/movie/", ignoreCase = true)
    private fun isShow(url: String) = url.contains("/tvshow/", ignoreCase = true)

    private fun isLulustreamUrl(url: String): Boolean =
        Regex(
            """https?://(?:www\.)?lulustream\.[a-z]{2,}(?::\d+)?(?:[/?#]|$)""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(url)

    private fun isHyperwatchingUrl(url: String): Boolean =
        Regex(
            """https?://(?:[a-z0-9-]+\.)?hyperwatching\.com/(?:iframe|watch)/""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(url)

    private fun absoluteUrl(base: String, raw: String): String = try {
        URL(URL(base), raw.trim()).toString()
    } catch (_: Throwable) {
        raw.trim()
    }

    private fun pageTitle(doc: Document): String =
        doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("h1")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc.title().substringBefore(" | ").substringBefore(" - ").trim().ifBlank { "StarDima" }

    private fun pagePoster(doc: Document): String? =
        doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim()?.ifBlank { null }

    private fun parseCards(doc: Document): List<SearchResponse> {
        val out = mutableListOf<SearchResponse>()
        val seen = mutableSetOf<String>()

        for (a in doc.select("a[href]")) {
            val url = a.attr("abs:href").substringBefore("#").substringBefore("?").trimEnd('/')
            if (!url.startsWith(mainUrl) || (!isShow(url) && !isMovie(url)) || !seen.add(url)) continue

            var image = a.selectFirst("img")
            if (image == null) {
                for (parent in a.parents().take(6)) {
                    val img = parent.selectFirst("img[src], img[data-src]")
                    if (img != null) {
                        image = img
                        break
                    }
                }
            }
            val title = a.attr("title").ifBlank { image?.attr("alt").orEmpty() }
                .ifBlank { a.selectFirst(".title, .name, h2, h3, h4")?.text().orEmpty() }
                .ifBlank { a.text() }
                .replace(Regex("\\s+"), " ").trim()
            if (title.isBlank() || title.contains("شاهد")) continue

            val poster = image?.let {
                it.attr("abs:src").ifBlank { it.attr("abs:data-src") }.ifBlank { it.attr("data-src") }
            }?.ifBlank { null }
            val type = if (isMovie(url)) TvType.Movie else TvType.TvSeries
            out += newAnimeSearchResponse(title, url, type) { posterUrl = poster }
        }
        return out
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = request.data
        val url = when {
            key.isBlank() -> mainUrl
            page == 1 -> "$mainUrl/$key"
            else -> "$mainUrl/$key?page=$page"
        }
        return try {
            val doc = app.get(url, headers = headers()).document
            val results = parseCards(doc)
            newHomePageResponse(request.name, results, hasNext = key.isNotBlank() && results.isNotEmpty() && page < 50)
        } catch (e: Throwable) {
            Log.e("StarDima", "getMainPage failed: ${e.message}")
            newHomePageResponse(request.name, emptyList())
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        return try {
            val first = app.get("$mainUrl/search", params = mapOf("query" to q), headers = headers()).document
            val primary = parseCards(first)
            if (primary.isNotEmpty()) primary
            else parseCards(app.get("$mainUrl/search", params = mapOf("q" to q), headers = headers()).document)
        } catch (e: Throwable) {
            Log.e("StarDima", "search failed: ${e.message}")
            emptyList()
        }
    }

    private fun extractSeasonIds(doc: Document): List<String> {
        val ids = linkedSetOf<String>()
        doc.selectFirst("ul#episodes-list-container[data-initial-season-id]")
            ?.attr("data-initial-season-id")?.trim()?.takeIf { it.matches(Regex("\\d+")) }?.let(ids::add)
        doc.select("a.season-item[data-season-id], [data-season-id]").forEach { el ->
            el.attr("data-season-id").trim().takeIf { it.matches(Regex("\\d+")) }?.let(ids::add)
        }
        Regex("""/series/season/(\d+)""").findAll(doc.html()).forEach { ids.add(it.groupValues[1]) }
        return ids.toList()
    }

    private suspend fun fetchSeason(seasonId: String, seasonNumber: Int, poster: String?): List<Episode> {
        return try {
            val response = app.get(
                "$mainUrl/series/season/$seasonId",
                headers = ajaxHeaders("$mainUrl/")
            ).text
            val root = JSONObject(response)
            val episodes = root.optJSONArray("episodes") ?: return emptyList()
            data class Item(val url: String, val title: String, val number: Int?, val index: Int)

            val items = (0 until episodes.length()).mapNotNull { i ->
                val item = episodes.optJSONObject(i) ?: return@mapNotNull null
                val url = item.optString("watch_url", "").trim()
                if (url.isBlank()) return@mapNotNull null
                val title = item.optString("title", "الحلقة ${i + 1}").trim().ifBlank { "الحلقة ${i + 1}" }
                val titleNumber = Regex("""(\d{1,4})\s*$""").find(title)?.groupValues?.get(1)?.toIntOrNull()
                val apiNumber = item.optInt("episode_number", -1).takeIf { it > 0 }
                Item(url, title, titleNumber ?: apiNumber, i)
            }.sortedWith(compareBy<Item>({ it.number ?: Int.MAX_VALUE }, { it.index }))

            items.mapIndexed { index, item ->
                newEpisode(absoluteUrl(mainUrl, item.url)) {
                    name = item.title
                    episode = index + 1
                    season = seasonNumber
                    posterUrl = poster
                }
            }
        } catch (e: Throwable) {
            Log.e("StarDima", "fetchSeason($seasonId) failed: ${e.message}")
            emptyList()
        }
    }

    private fun episodesFromPage(doc: Document, poster: String?, seasonNumber: Int = 1): List<Episode> {
        val seen = linkedSetOf<String>()
        val out = mutableListOf<Episode>()
        for (a in doc.select("a[href*=/play/], a[href*=/episode/]")) {
            val url = a.attr("abs:href").trim()
            if (!url.startsWith(mainUrl) || !seen.add(url)) continue
            val label = a.text().trim().ifBlank { "الحلقة ${out.size + 1}" }
            out += newEpisode(url) {
                name = label
                episode = out.size + 1
                season = seasonNumber
                posterUrl = a.selectFirst("img")?.attr("abs:src")?.ifBlank { null } ?: poster
            }
        }
        return out
    }

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc = app.get(url, headers = headers()).document
            val title = pageTitle(doc)
            val poster = pagePoster(doc)
            val description = doc.selectFirst("meta[property=og:description], meta[name=description]")
                ?.attr("content")?.trim()

            if (isMovie(url)) {
                val play = doc.selectFirst("a[href*=/play/]")?.attr("abs:href") ?: url
                return newMovieLoadResponse(title, url, TvType.Movie, play) {
                    posterUrl = poster
                    plot = description
                }
            }

            val firstPlay = doc.selectFirst("a[href*=/play/]")?.attr("abs:href")?.trim()
            val playerDoc = if (!firstPlay.isNullOrBlank()) {
                try { app.get(firstPlay, headers = headers()).document } catch (_: Throwable) { doc }
            } else doc

            val allEpisodes = mutableListOf<Episode>()
            val seasonIds = extractSeasonIds(playerDoc)
            for ((index, seasonId) in seasonIds.withIndex()) {
                allEpisodes += fetchSeason(seasonId, index + 1, poster)
            }
            if (allEpisodes.isEmpty()) allEpisodes += episodesFromPage(playerDoc, poster)
            if (allEpisodes.isEmpty() && !firstPlay.isNullOrBlank()) {
                allEpisodes += newEpisode(firstPlay) {
                    name = "الحلقة 1"
                    episode = 1
                    season = 1
                    posterUrl = poster
                }
            }
            if (allEpisodes.isEmpty()) return null

            val uniqueEpisodes = allEpisodes.distinctBy { it.data }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, uniqueEpisodes) {
                posterUrl = poster
                plot = description
            }
        } catch (e: Throwable) {
            Log.e("StarDima", "load failed for $url: ${e.message}")
            null
        }
    }

    private fun luluUrlsFrom(text: String): Set<String> {
        val normalized = text.replace("\\/", "/").replace("&amp;", "&")
        val found = linkedSetOf<String>()
        val urlPattern = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
        for (match in urlPattern.findAll(normalized)) {
            val candidate = match.value.trimEnd(',', ';', ')', ']', '}')
            if (isLulustreamUrl(candidate)) found += candidate
        }
        return found
    }

    private fun decodeWrappedLuluUrls(url: String): Set<String> {
        val found = linkedSetOf<String>()
        if (isLulustreamUrl(url)) found += url
        val query = url.substringAfter("?", "").substringBefore("#")
        for (pair in query.split('&')) {
            val value = pair.substringAfter('=', "")
            if (value.isBlank()) continue
            val decoded = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
            if (isLulustreamUrl(decoded)) found += decoded
        }
        found += luluUrlsFrom(url)
        return found
    }

    private suspend fun tryLulustream(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (!isLulustreamUrl(url)) return false
        return try {
            val fileCode = url.substringAfterLast("/").substringBefore("?").substringBefore("#")
            if (fileCode.isBlank()) return false
            val luluBase = "https://lulustream.com"
            val resp = app.post(
                "$luluBase/dl",
                data = mapOf(
                    "op" to "embed",
                    "file_code" to fileCode,
                    "auto" to "1",
                    "referer" to referer
                ),
                headers = mapOf(
                    "User-Agent" to desktopUa,
                    "Referer" to referer
                )
            )
            val html = resp.text
            val doc = Jsoup.parse(html, "$luluBase/")

            // Lulustream hides the player config in a packed eval(function(p,a,c,k,e,d) script.
            // CloudStream's built-in extractor does not unpack it, so do it here.
            val packedScript = doc.select("script").firstOrNull {
                val data = it.data()
                data.contains("eval(function(p,a,c,k,e") || data.contains("vplayer")
            }?.data()
            val unpacked = if (packedScript != null) {
                val unpacker = JsUnpacker(packedScript)
                if (unpacker.detect()) unpacker.unpack() else null
            } else null
            val text = (unpacked ?: packedScript ?: html)
                .replace("\\/", "/")
                .replace("\\u0026", "&")

            val fileRegex = Regex("""(?:file|src)\s*:\s*["']([^"']+?\.(?:m3u8|mp4)(?:\?[^"']*)?)["']""", RegexOption.IGNORE_CASE)
            val urls = linkedSetOf<String>()
            for (m in fileRegex.findAll(text)) urls += m.groupValues[1].trim()
            if (urls.isEmpty()) {
                Regex("""https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*+)?""")
                    .findAll(text)
                    .forEach { urls += it.value.trim() }
            }

            var found = false
            for (streamUrl in urls) {
                if (!streamUrl.startsWith("http")) continue
                if (streamUrl.contains(".m3u8")) {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = streamUrl,
                        referer = "$luluBase/",
                        headers = mapOf("User-Agent" to desktopUa, "Referer" to "$luluBase/")
                    ).forEach { callback(it) }
                    found = true
                } else {
                    callback(newExtractorLink(name, "$name Lulustream", streamUrl, ExtractorLinkType.VIDEO) {
                        this.referer = "$luluBase/"
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("User-Agent" to desktopUa, "Referer" to "$luluBase/")
                    })
                    found = true
                }
            }

            if (!found) Log.w("StarDima", "No stream inside Lulustream page for $fileCode")
            found
        } catch (e: Throwable) {
            Log.e("StarDima", "Lulustream extractor failed: ${e.message}")
            false
        }
    }

    private suspend fun extractHyperwatching(
        playerUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val videoId = Regex(
                """https?://(?:[a-z0-9-]+\.)?hyperwatching\.com/(?:iframe|watch)/([^/?#]+)""",
                RegexOption.IGNORE_CASE
            ).find(playerUrl)?.groupValues?.getOrNull(1) ?: return false

            val normalizedPlayerUrl = if (playerUrl.contains('?')) playerUrl
                else "$playerUrl?user_id=0&subscriptionActive=false"
            val pageResponse = app.get(
                normalizedPlayerUrl,
                headers = headers("$mainUrl/"),
                allowRedirects = true
            )
            val pageDoc = pageResponse.document
            val pageData = pageDoc.selectFirst("[data-page]")?.attr("data-page").orEmpty()
            if (pageData.isBlank()) {
                Log.w("StarDima", "Hyperwatching data-page missing for $videoId")
                return false
            }

            val video = JSONObject(pageData).optJSONObject("props")?.optJSONObject("video")
            val servers = video?.optJSONArray("servers") ?: return false
            val luluServerIds = (0 until servers.length()).mapNotNull { index ->
                val server = servers.optJSONObject(index) ?: return@mapNotNull null
                val label = server.optString("name", "")
                if (!label.contains("lulu", ignoreCase = true)) return@mapNotNull null
                server.opt("id")?.toString()?.trim()?.takeIf { it.matches(Regex("\\d{1,10}")) }
            }
            if (luluServerIds.isEmpty()) {
                Log.w("StarDima", "No Lulustream server listed by Hyperwatching for $videoId")
                return false
            }

            val query = normalizedPlayerUrl.substringAfter('?', "").substringBefore('#')
            val suffix = if (query.isBlank()) "" else "?$query"
            val apiHeaders = mapOf(
                "User-Agent" to desktopUa,
                "Referer" to normalizedPlayerUrl,
                "Origin" to hyperwatchingUrl,
                "Accept" to "application/json, text/plain, */*",
                "X-Requested-With" to "XMLHttpRequest"
            )

            for (serverId in luluServerIds) {
                val apiResponse = app.get(
                    "$hyperwatchingUrl/embed/$videoId/server/$serverId/url$suffix",
                    headers = apiHeaders
                )
                val responseText = apiResponse.text
                val watchUrl = JSONObject(responseText).optString("watch_url", "").trim()
                if (watchUrl.isBlank()) continue

                val candidates = linkedSetOf<String>()
                candidates += decodeWrappedLuluUrls(watchUrl)
                candidates += luluUrlsFrom(responseText)
                for (candidate in candidates) {
                    if (tryLulustream(candidate, watchUrl, subtitleCallback, callback)) return true
                    if (tryLulustream(candidate, normalizedPlayerUrl, subtitleCallback, callback)) return true
                }
            }
            false
        } catch (e: Throwable) {
            Log.e("StarDima", "Hyperwatching extraction failed: ${e.message}")
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val playerUrls = linkedSetOf<String>()
            if (isLulustreamUrl(data) || isHyperwatchingUrl(data)) {
                playerUrls += data
            } else {
                val response = app.get(data, headers = headers()).text
                val doc = Jsoup.parse(response, data)
                for (element: Element in doc.select("iframe[src], [data-url], [data-src]")) {
                    val raw = element.attr("src").ifBlank {
                        element.attr("data-url").ifBlank { element.attr("data-src") }
                    }.trim()
                    if (raw.startsWith("http", ignoreCase = true)) playerUrls += raw
                    else if (raw.startsWith("/")) playerUrls += "$mainUrl$raw"
                    else if (raw.isNotBlank()) playerUrls += absoluteUrl(data, raw)
                }
                playerUrls += Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
                    .findAll(response.replace("\\/", "/"))
                    .map { it.value.trimEnd(',', ';', ')', ']', '}') }
            }

            var found = false
            for (playerUrl in playerUrls) {
                when {
                    isHyperwatchingUrl(playerUrl) -> {
                        if (extractHyperwatching(playerUrl, subtitleCallback, callback)) found = true
                    }
                    isLulustreamUrl(playerUrl) -> {
                        if (tryLulustream(playerUrl, data, subtitleCallback, callback)) found = true
                    }
                }
                if (found) break
            }
            if (!found) Log.w("StarDima", "No Lulustream link found for $data")
            found
        } catch (e: Throwable) {
            Log.e("StarDima", "loadLinks failed for $data: ${e.message}")
            false
        }
    }
}