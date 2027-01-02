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
                    val allEpisodes = mutableListOf<Episode>()
                    val deadline = System.currentTimeMillis() + 55_000L

                    // Season IDs only exist on the PLAYER page, not the show page.
                    val firstPlayUrl = doc.select("a[href*=/play/]").firstOrNull()
                        ?.attr("abs:href")?.trim()

                    val playerDoc = if (!firstPlayUrl.isNullOrBlank()) {
                        try {
                            fetchDocument(firstPlayUrl, mainUrl) ?: doc
                        } catch (e: Throwable) {
                            Log.e("StarDima", "Failed to load player page: ${e.message}")
                            doc
                        }
                    } else doc

                    val seasonIds = extractAllSeasonIds(playerDoc)
                        .filter { it.length <= 8 }
                        .take(12)

                    if (seasonIds.isNotEmpty()) {
                        for ((idx, sid) in seasonIds.withIndex()) {
                            if (System.currentTimeMillis() > deadline - 15_000L) break
                            val eps = fetchSeasonEpisodes(sid, poster)
                            for (ep in eps) {
                                allEpisodes.add(newEpisode(ep.data) {
                                    name      = ep.name
                                    episode   = ep.episode
                                    season    = idx + 1
                                    posterUrl = ep.posterUrl
                                })
                            }
                        }
                    }

                    // Fallback: follow the "next episode" links from the player page.
                    if (allEpisodes.isEmpty() && !firstPlayUrl.isNullOrBlank()) {
                        try {
                            allEpisodes.addAll(crawlNextEpisodes(firstPlayUrl, poster, deadline))
                        } catch (e: Throwable) {
                            Log.e("StarDima", "crawlNextEpisodes: ${e.message}")
                        }
                    }

                    // HTML fallback: scrape episode links from the player page.
                    if (allEpisodes.isEmpty()) {
                        allEpisodes.addAll(extractEpisodesFromHtml(playerDoc, poster))
                    }

                    // Last resort: at least add the one play link we found.
                    if (allEpisodes.isEmpty() && !firstPlayUrl.isNullOrBlank()) {
                        allEpisodes.add(newEpisode(firstPlayUrl) {
                            name      = "الحلقة 1"
                            episode   = 1
                            season    = 1
                            posterUrl = poster
                        })
                    }

                    if (allEpisodes.isEmpty()) {
                        Log.w("StarDima", "No episodes at all for $url")
                        return null
                    }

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
        try {
            if (collectLinks(data, subtitleCallback, callback)) return true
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
                loadLinksOld(data, subtitleCallback, callback)
            } catch (t: Throwable) {
                Log.e("StarDima", "loadLinksOld: ${t.message}")
                false
            }
        } ?: false
    }
}
