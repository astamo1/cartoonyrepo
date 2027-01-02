package com.stardima

import android.util.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.json.JSONArray
import org.json.JSONObject

internal data class RawEpisode(
    val watchUrl: String,
    val title: String,
    val parsedNum: Int?,
    val idx: Int,
    val season: Int? = null
)

private val EP_NUM_END = Regex("""(\d{1,4})\s*$""")
private val EP_NUM_WORD = Regex("""(?:الحلقة|episode|ep)\s*[#.\-]?\s*(\d{1,4})""", RegexOption.IGNORE_CASE)

private fun parseEpisodeNumber(text: String): Int? =
    EP_NUM_WORD.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()
        ?: EP_NUM_END.find(text)?.groupValues?.getOrNull(1)?.toIntOrNull()

internal fun StarDima.extractAllSeasonIds(doc: Document): List<String> {
    val ids  = mutableListOf<String>()
    val seen = mutableSetOf<String>()

    // 1. CONFIRMED: ul#episodes-list-container data-initial-season-id
    doc.selectFirst("ul#episodes-list-container[data-initial-season-id]")
        ?.attr("data-initial-season-id")?.trim()
        ?.takeIf { it.isNotBlank() && seen.add(it) }
        ?.let { ids.add(it) }

    // 2. CONFIRMED: a.season-item[data-season-id]
    for (el in doc.select("a.season-item[data-season-id]")) {
        val sid = el.attr("data-season-id").trim()
        if (sid.isNotBlank() && seen.add(sid)) ids.add(sid)
    }

    // 3. Generic fallback: any [data-initial-season-id]
    doc.selectFirst("[data-initial-season-id]")
        ?.attr("data-initial-season-id")?.trim()
        ?.takeIf { it.isNotBlank() && seen.add(it) }
        ?.let { ids.add(it) }

    // 4. Generic fallback: any [data-season-id]
    for (el in doc.select("[data-season-id]")) {
        val sid = el.attr("data-season-id").trim()
        if (sid.isNotBlank() && seen.add(sid)) ids.add(sid)
    }

    // 5. Scan entire HTML for /series/season/{id} patterns
    val htmlText = doc.html()
    val seasonUrlPattern = Regex("""/series/season/(\d+)""")
    for (m in seasonUrlPattern.findAll(htmlText)) {
        val sid = m.groupValues[1]
        if (seen.add(sid)) ids.add(sid)
    }

    // 6. JS variable patterns
    val jsPatterns = listOf(
        Regex("""['"_]?season[_\-]?[Ii]d['"]?\s*[:=]\s*['"]?(\d+)"""),
        Regex("""currentSeason\s*[:=]\s*['"]?(\d+)"""),
        Regex("""activeSeason\s*[:=]\s*['"]?(\d+)""")
    )
    for (script in doc.select("script")) {
        val src = script.html()
        for (pat in jsPatterns) {
            for (m in pat.findAll(src)) {
                val sid = m.groupValues[1]
                if (sid.isNotBlank() && sid.length <= 10 && seen.add(sid)) ids.add(sid)
            }
        }
    }

    return ids
}

// ─── season endpoint: accepts JSON and HTML fragments ─────────────────────────

internal fun StarDima.parseSeasonPayload(text: String, offset: Int): List<RawEpisode> {
    val trimmed = text.trimStart()
    val arr: JSONArray? = when {
        trimmed.startsWith("[") -> runCatching { JSONArray(trimmed) }.getOrNull()
        trimmed.startsWith("{") -> runCatching {
            val json = JSONObject(trimmed)
            json.optJSONArray("episodes")
                ?: json.optJSONArray("data")
                ?: json.optJSONArray("items")
                ?: json.optJSONArray("results")
        }.getOrNull()
        else -> null
    }

    if (arr != null) {
        val out = mutableListOf<RawEpisode>()
        for (i in 0 until arr.length()) {
            val ep = arr.optJSONObject(i) ?: continue
            val watchUrl = firstNonBlank(
                ep.optString("watch_url"),
                ep.optString("url"),
                ep.optString("play_url"),
                ep.optString("link"),
                ep.optString("href")
            ) ?: continue
            val abs = absolutizeUrl(watchUrl) ?: continue
            if (!abs.contains("/play/")) continue
            val title = firstNonBlank(ep.optString("title"), ep.optString("name"))
                ?: "الحلقة ${offset + i + 1}"
            val apiNum = listOf("episode_number", "number", "episode")
                .mapNotNull { key -> ep.optInt(key, -1).takeIf { it > 0 } }
                .firstOrNull()
            out.add(RawEpisode(abs, title, parseEpisodeNumber(title) ?: apiNum, offset + i))
        }
        return out
    }

    // HTML fragment (or full page) with episode links.
    if (!trimmed.contains("/play/")) return emptyList()
    val doc = runCatching { Jsoup.parse(text, mainUrl) }.getOrNull() ?: return emptyList()
    val out = mutableListOf<RawEpisode>()
    val seen = mutableSetOf<String>()
    var i = offset
    for (a in doc.select("a[href*=/play/]")) {
        val href = a.attr("abs:href").trim()
        val key = stripQuery(href).trimEnd('/')
        if (key.isBlank() || !seen.add(key)) continue
        val label = firstNonBlank(a.text(), a.attr("title"), a.selectFirst("img")?.attr("alt"))
        val num = parseEpisodeNumber(label ?: "") ?: parseEpisodeNumber(key.substringAfterLast('/'))
        out.add(RawEpisode(key, label ?: "الحلقة $num", num, i))
        i++
    }
    return out
}

private fun firstNonBlank(vararg values: String?): String? =
    values.firstOrNull { !it.isNullOrBlank() && it.trim() != "null" }?.trim()

internal fun StarDima.seasonHasMore(text: String, page: Int): Boolean {
    val trimmed = text.trimStart()
    if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
        if (trimmed.startsWith("{")) {
            val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return false
            val last = listOf(
                json.optInt("last_page", 0),
                json.optJSONObject("pagination")?.optInt("last_page", 0) ?: 0,
                json.optJSONObject("meta")?.optInt("last_page", 0) ?: 0
            ).maxOrNull() ?: 0
            if (last > 0) return page < last
            val next = json.optString("next_page_url", "")
            return next.isNotBlank() && next != "null"
        }
        return false
    }
    val maxPage = Regex("""[?&]page=(\d+)""").findAll(text)
        .mapNotNull { it.groupValues[1].toIntOrNull() }
        .maxOrNull() ?: 0
    return maxPage > page
}

private suspend fun StarDima.fetchSeasonText(url: String): String? {
    val ajaxHeaders = siteHeaders(url, "$mainUrl/") + mapOf(
        "X-Requested-With" to "XMLHttpRequest",
        "Accept" to "application/json, text/javascript, text/html, */*; q=0.01"
    )
    val plain = runCatching {
        withTimeoutOrNull(8_000L) {
            app.get(url, headers = ajaxHeaders, allowRedirects = true).text
        }
    }.getOrNull()
    if (!plain.isNullOrBlank() && !isChallengeHtml(plain)) return plain

    val viaBrowser = fetchHtml(url, "$mainUrl/")
    if (!viaBrowser.isNullOrBlank() && !isChallengeHtml(viaBrowser)) return viaBrowser
    return null
}

// ─── fetch episodes from /series/season/{id} API (all pages) ──────────────────

internal suspend fun StarDima.fetchSeasonEpisodes(
    seasonId: String,
    showPoster: String?,
    deadlineMs: Long = System.currentTimeMillis() + 30_000L
): List<Episode> {
    return try {
        val raw = LinkedHashMap<String, RawEpisode>()
        var page = 1
        while (page <= 60 && System.currentTimeMillis() < deadlineMs) {
            val url = if (page == 1) "$mainUrl/series/season/$seasonId"
                      else "$mainUrl/series/season/$seasonId?page=$page"
            val text = fetchSeasonText(url) ?: break
            val list = parseSeasonPayload(text, raw.size)
            var added = 0
            for (ep in list) {
                val key = stripQuery(ep.watchUrl).trimEnd('/')
                if (key.isNotBlank() && !raw.containsKey(key)) {
                    raw[key] = ep
                    added++
                }
            }
            Log.d("StarDima", "season $seasonId page $page: ${text.length} chars, +$added eps")
            if (added == 0) break
            if (!seasonHasMore(text, page)) break
            page++
        }
        if (raw.isEmpty()) return emptyList()
        val sorted = raw.values.sortedWith(compareBy({ it.parsedNum ?: Int.MAX_VALUE }, { it.idx }))
        sorted.mapIndexed { index, ep ->
            newEpisode(ep.watchUrl) {
                name      = ep.title
                episode   = ep.parsedNum ?: (index + 1)
                season    = 1 // caller assigns the real season number
                posterUrl = showPoster
            }
        }
    } catch (t: Throwable) {
        Log.e("StarDima", "fetchSeasonEpisodes($seasonId): ${t.message}")
        emptyList()
    }
}

// ─── follow the "next episode" link when the season API gives nothing ────────

private fun findNextEpisodeUrl(doc: Document, showBase: String, seen: Set<String>): String? {
    val candidates = mutableListOf<Pair<String, Boolean>>()
    for (a in doc.select("a[href]")) {
        val href = stripQuery(a.attr("abs:href")).trimEnd('/')
        if (!href.startsWith(showBase) || href in seen) continue
        val meta = (a.attr("rel") + " " + a.attr("class") + " " + a.attr("id") + " " +
            a.attr("aria-label") + " " + a.attr("title") + " " + a.text()).lowercase()
        val isNext = meta.contains("next") || meta.contains("التالية") ||
            meta.contains("التالي") || meta.contains("episode-next") || meta.contains("next-episode")
        candidates.add(href to isNext)
    }
    return candidates.firstOrNull { it.second }?.first
        ?: candidates.firstOrNull()?.first
}

internal suspend fun StarDima.crawlNextEpisodes(
    firstPlayUrl: String,
    poster: String?,
    deadlineMs: Long,
    known: Set<String> = emptySet()
): List<Episode> {
    val out = mutableListOf<Episode>()
    val seen = mutableSetOf<String>()
    val showBase = firstPlayUrl.substringBefore("/play/")
    val titleRe = Regex("""الموسم\s*(\d+).*?الحلقة\s*(\d+)""")
    val numRe = Regex("""الحلقة\s*(\d+)""")
    var current = stripQuery(firstPlayUrl).trimEnd('/')
    var guard = 0
    while (current.isNotBlank() && guard < 600 && System.currentTimeMillis() < deadlineMs) {
        if (!seen.add(current)) break
        // Already listed by another source: nothing new from here on.
        if (guard > 0 && current in known) break
        val doc = fetchDocument(current, showBase) ?: break
        val title = doc.title()
        val m = titleRe.find(title)
        val seasonNo = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
        val epNo = numRe.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: (guard + 1)
        val epName = title.substringAfter(" - ", "").substringBefore(" | ستارديما")
            .substringBefore(" | STARDIMA").trim().ifBlank { "الحلقة $epNo" }
        out.add(newEpisode(current) {
            name = epName
            episode = epNo
            season = seasonNo
            posterUrl = poster
        })
        guard++
        current = findNextEpisodeUrl(doc, showBase, seen) ?: break
    }
    return out
}

// ─── HTML fallback for episodes ───────────────────────────────────────────────

internal fun StarDima.extractEpisodesFromHtml(
    doc: Document,
    poster: String?,
    baseUrl: String? = null
): List<Episode> {
    val links = doc.select("a[href*=/play/], a[href*=/episode/]").distinct()
    val scoped = if (baseUrl.isNullOrBlank()) links else links.filter {
        stripQuery(it.attr("abs:href")).trimEnd('/').startsWith(baseUrl)
    }.ifEmpty { links }

    val episodes = mutableListOf<Episode>()
    val seen     = mutableSetOf<String>()
    var counter  = 1

    for (a in scoped) {
        val href = a.attr("abs:href").trim()
        if (href.isBlank() || !seen.add(stripQuery(href).trimEnd('/'))) continue
        if (href.contains("modal") || href.contains("login") || href.contains("signup")) continue

        val rawText = a.text().trim()
        val epName = if (rawText.isNotBlank()
            && !rawText.contains("تشغيل")
            && !rawText.contains("play", ignoreCase = true)
            && rawText.length > 2) rawText else "الحلقة $counter"

        val epPoster = a.selectFirst("img")?.attr("abs:src")?.ifBlank { null }
            ?: a.selectFirst("img")?.attr("data-src")?.ifBlank { null }

        episodes.add(newEpisode(href) {
            name      = epName
            episode   = counter
            posterUrl = epPoster ?: poster
        })
        counter++
    }
    return episodes
}
