@file:Suppress("DEPRECATION", "DEPRECATION_ERROR", "NewApi")

package com.stardima

import android.util.Log
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.withTimeoutOrNull

class StarDima : MainAPI() {
    override var mainUrl = "https://www.stardima.com"
    override var name = "StarDima"
    override val hasMainPage = true
    override var lang = "ar"
    override val supportedTypes = setOf(TvType.Anime, TvType.TvSeries, TvType.Movie)

    // Pages pass Cloudflare in the hidden browser; links are caught there too.
    override val usesWebView = true
    override val loadLinksTimeoutMs: Long? = 150_000L
    override val getMainPageTimeoutMs: Long? = 120_000L
    override val searchTimeoutMs: Long? = 90_000L
    override val loadTimeoutMs: Long? = 90_000L

    private fun hdrs(referer: String = "$mainUrl/") = siteHeaders(mainUrl, referer)
    private fun ajaxHdrs(referer: String = "$mainUrl/") = hdrs(referer) + mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "Accept"           to "application/json, */*; q=0.01"
    )

    override val mainPage = mainPageOf(
        ""           to "الرئيسية",
        "newrelases" to "المضاف حديثاً",
        "mosalsalat" to "مسلسلات",
        "aflam"      to "أفلام"
    )

    internal fun isMovie(url: String)  = url.contains("/movie/")
    internal fun isTvShow(url: String) = url.contains("/tvshow/")

    // ─── main/search ──────────────────────────────────────────────────────────

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = request.data
        val url = when {
            key.isBlank() -> mainUrl
            page == 1     -> "$mainUrl/$key"
            else          -> "$mainUrl/$key?page=$page"
        }
        val doc = try {
            fetchDocument(url, mainUrl)
        } catch (t: Throwable) {
            Log.e("StarDima", "getMainPage: ${t.message}")
            null
        }
        val items  = doc?.let { parseCards(it) } ?: emptyList()
        val hasMore = key.isNotBlank() && items.isNotEmpty() && page < 50
        return newHomePageResponse(request.name, items, hasNext = hasMore)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().ifBlank { return emptyList() }
        return try {
            val enc = java.net.URLEncoder.encode(q, "UTF-8")
            val primary = fetchDocument("$mainUrl/search?query=$enc", mainUrl)
            val first = primary?.let { parseCards(it) } ?: emptyList()
            if (first.isNotEmpty()) return first

            val fallback = fetchDocument("$mainUrl/search?q=$enc", mainUrl)
            fallback?.let { parseCards(it) } ?: emptyList()
        } catch (t: Throwable) {
            Log.e("StarDima", "search: ${t.message}")
            emptyList()
        }
    }

    // ─── load ─────────────────────────────────────────────────────────────────

    override suspend fun load(url: String): LoadResponse? {
        return try {
            val doc    = fetchDocument(url, mainUrl) ?: return null
            val title  = pageTitle(doc)
            val plot   = doc.selectFirst("meta[property=og:description], meta[name=description]")
                ?.attr("content")?.trim()
            val poster = doc.selectFirst("meta[property=og:image]")
                ?.attr("content")?.ifBlank { null }

            when {
                isMovie(url) -> {
                    val playLink = doc.select("a[href*=/play/]").firstOrNull()
                        ?.attr("abs:href") ?: url
                    newMovieLoadResponse(title, url, TvType.Movie, playLink) {
                        this.posterUrl = poster
                        this.plot      = plot
                    }
                }
                isTvShow(url) -> {
                    val deadline  = System.currentTimeMillis() + 70_000L
                    val showBase  = url.substringBefore("?").trimEnd('/')

                    // Season IDs only exist on the PLAYER page, not the show page.
                    val firstPlayUrl = doc.select("a[href*=/play/]").firstOrNull()
                        ?.attr("abs:href")?.trim()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { stripQuery(it).trimEnd('/') }

                    val playerDoc = if (!firstPlayUrl.isNullOrBlank()) {
                        try {
                            fetchDocument(firstPlayUrl, showBase) ?: doc
                        } catch (e: Throwable) {
                            Log.e("StarDima", "Failed to load player page: ${e.message}")
                            doc
                        }
                    } else doc

                    // Ordered store keyed by episode page URL so every source merges.
                    val store = LinkedHashMap<String, RawEpisode>()
                    fun remember(href: String, name: String?, seasonNo: Int?, epNo: Int?) {
                        val abs = absolutizeUrl(href) ?: return
                        val key = stripQuery(abs).trimEnd('/')
                        if (!key.startsWith("http")) return
                        val cleanName = name?.trim().orEmpty()
                        if (store.containsKey(key)) return
                        store[key] = RawEpisode(
                            watchUrl  = key,
                            title     = cleanName.ifBlank { "الحلقة ${epNo ?: (store.size + 1)}" },
                            parsedNum = epNo,
                            idx       = store.size,
                            season    = seasonNo
                        )
                    }

                    // 1. Season API: full list with real names and numbers.
                    val seasonIds = extractAllSeasonIds(playerDoc)
                        .filter { it.length <= 8 }
                        .take(40)
                    Log.d("StarDima", "seasonIds=$seasonIds for $url")
                    if (seasonIds.isNotEmpty()) {
                        for ((idx, sid) in seasonIds.withIndex()) {
                            if (System.currentTimeMillis() > deadline - 12_000L) break
                            val seasonDeadline = minOf(deadline - 8_000L, System.currentTimeMillis() + 25_000L)
                            val eps = fetchSeasonEpisodes(sid, poster, seasonDeadline)
                            Log.d("StarDima", "season $sid -> ${eps.size} episodes")
                            for (ep in eps) remember(ep.data, ep.name, idx + 1, ep.episode)
                        }
                    }

                    // 2. Follow the "next episode" links; stops at the first known URL.
                    if (!firstPlayUrl.isNullOrBlank() && System.currentTimeMillis() < deadline - 5_000L) {
                        try {
                            val crawled = crawlNextEpisodes(firstPlayUrl, poster, deadline, store.keys)
                            Log.d("StarDima", "crawl -> ${crawled.size} episodes")
                            for (ep in crawled) remember(ep.data, ep.name, ep.season, ep.episode)
                        } catch (e: Throwable) {
                            Log.e("StarDima", "crawlNextEpisodes: ${e.message}")
                        }
                    }

                    // 3. Links printed on the player page.
                    for (ep in extractEpisodesFromHtml(playerDoc, poster, showBase)) {
                        remember(ep.data, ep.name, 1, ep.episode)
                    }

                    // 4. Last resort: at least add the one play link we found.
                    if (store.isEmpty() && !firstPlayUrl.isNullOrBlank()) {
                        remember(firstPlayUrl, "الحلقة 1", 1, 1)
                    }

                    val allEpisodes = mutableListOf<Episode>()
                    if (store.isNotEmpty()) {
                        val ordered = store.values.sortedWith(
                            compareBy({ it.season ?: 1 }, { it.parsedNum ?: Int.MAX_VALUE }, { it.idx })
                        )
                        val counters = HashMap<Int, Int>()
                        for (rec in ordered) {
                            val seasonNo = rec.season ?: 1
                            val n = (counters[seasonNo] ?: 0) + 1
                            counters[seasonNo] = n
                            allEpisodes.add(newEpisode(rec.watchUrl) {
                                name      = rec.title
                                episode   = n
                                season    = seasonNo
                                posterUrl = poster
                            })
                        }
                    }

                    if (allEpisodes.isEmpty()) {
                        Log.w("StarDima", "No episodes at all for $url")
                        return null
                    }
                    Log.d("StarDima", "load $url -> ${allEpisodes.size} episodes")

                    newTvSeriesLoadResponse(title, url, TvType.TvSeries, allEpisodes) {
                        this.posterUrl = poster
                        this.plot      = plot
                    }
                }
                else -> null
            }
        } catch (t: Throwable) {
            Log.e("StarDima", "load($url): ${t.message}")
            null
        }
    }

    // ─── loadLinks ────────────────────────────────────────────────────────────

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        Log.d("StarDima", "loadLinks: $data")
        val started = System.currentTimeMillis()
        // Episodes can carry a relative link (/tvshow/.../play/123): make it absolute.
        val link = absolutizeUrl(data) ?: data
        try {
            if (collectLinks(link, subtitleCallback, callback)) return true
        } catch (t: Throwable) {
            Log.e("StarDima", "collectLinks: ${t.message}")
        }
        // Stay under the app's 2 minute link timeout: give the fallback only
        // the time that is left.
        val left = 108_000L - (System.currentTimeMillis() - started)
        if (left < 8_000L) return false
        // Plain HTTP fallback: hyperwatching API, data-url buttons, iframes.
        return withTimeoutOrNull(left) {
            try {
                loadLinksOld(link, subtitleCallback, callback)
            } catch (t: Throwable) {
                Log.e("StarDima", "loadLinksOld: ${t.message}")
                false
            }
        } ?: false
    }
}
