package com.stardima

import android.util.Log
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newEpisode
import org.jsoup.nodes.Document
import org.json.JSONObject

internal fun StarDima.extractAllSeasonIds(doc: Document): List<String> {
    val ids  = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    doc.selectFirst("ul#episodes-list-container[data-initial-season-id]")
        ?.attr("data-initial-season-id")?.trim()
        ?.takeIf { it.isNotBlank() && seen.add(it) }
        ?.let { ids.add(it) }
    for (el in doc.select("a.season-item[data-season-id]")) {
        val sid = el.attr("data-season-id").trim()
        if (sid.isNotBlank() && seen.add(sid)) ids.add(sid)
    }
    doc.selectFirst("[data-initial-season-id]")
        ?.attr("data-initial-season-id")?.trim()
        ?.takeIf { it.isNotBlank() && seen.add(it) }
        ?.let { ids.add(it) }
    for (el in doc.select("[data-season-id]")) {
        val sid = el.attr("data-season-id").trim()
        if (sid.isNotBlank() && seen.add(sid)) ids.add(sid)
    }
    val htmlText = doc.html()
    val seasonUrlPattern = Regex("""/series/season/(\d+)""")
    for (m in seasonUrlPattern.findAll(htmlText)) {
        val sid = m.groupValues[1]
        if (seen.add(sid)) ids.add(sid)
    }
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

internal suspend fun StarDima.fetchSeasonEpisodes(seasonId: String, showPoster: String?): List<Episode> {
    return try {
        val text = fetchHtml("$mainUrl/series/season/$seasonId", "$mainUrl/") ?: return emptyList()
        if (!text.trimStart().startsWith("{") && !text.trimStart().startsWith("["))
            return emptyList()
        val json = JSONObject(text)
        val arr  = json.optJSONArray("episodes") ?: return emptyList()
        data class RawEpisode(val watchUrl: String, val title: String, val parsedNum: Int?, val idx: Int)
        val numRegex = Regex("""(\d{1,4})\s*$""")
        val raw = (0 until arr.length()).mapNotNull { i ->
            val ep = arr.getJSONObject(i)
            val watchUrl = ep.optString("watch_url", "").trim()
            if (watchUrl.isBlank()) return@mapNotNull null
            val title = ep.optString("title", "\u0627\u0644\u062d\u0644\u0642\u0629 ${i + 1}").trim().ifBlank { "\u0627\u0644\u062d\u0644\u0642\u0629 ${i + 1}" }
            val titleNum = numRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
            val apiNum = ep.optInt("episode_number", -1).takeIf { it > 0 }
            RawEpisode(watchUrl, title, titleNum ?: apiNum, i)
        }.sortedWith(compareBy<RawEpisode>({ it.parsedNum ?: Int.MAX_VALUE }, { it.idx }))
        raw.mapIndexed { index, ep ->
            val displayNum = index + 1
            newEpisode(ep.watchUrl) {
                name      = ep.title
                episode   = displayNum
                season    = 1
                posterUrl = showPoster
            }
        }
    } catch (t: Throwable) {
        Log.e("StarDima", "fetchSeasonEpisodes($seasonId): ${t.message}")
        emptyList()
    }
}

internal fun StarDima.extractEpisodesFromHtml(doc: Document, poster: String?): List<Episode> {
    val episodes = mutableListOf<Episode>()
    val seen     = mutableSetOf<String>()
    var counter  = 1
    val links = doc.select("a[href*=/play/], a[href*=/episode/]").distinct()
    for (a in links) {
        val href = a.attr("abs:href").trim()
        if (href.isBlank() || !seen.add(href)) continue
        if (href.contains("modal") || href.contains("login") || href.contains("signup")) continue
        val rawText = a.text().trim()
        val epName = if (rawText.isNotBlank()
            && !rawText.contains("\u062a\u0634\u063a\u064a\u0644")
            && !rawText.contains("play", ignoreCase = true)
            && rawText.length > 2) rawText else "\u0627\u0644\u062d\u0644\u0642\u0629 $counter"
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
