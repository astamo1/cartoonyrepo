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

    // ─── fetch episodes from /series/season/{id} API ──────────────────────────

internal suspend fun StarDima.fetchSeasonEpisodes(seasonId: String, showPoster: String?): List<Episode> {
        return try {
            val apiUrl = "$mainUrl/series/season/$seasonId"
            val ajax = runCatching {
                kotlinx.coroutines.withTimeoutOrNull(8_000L) {
                    app.get(
                        apiUrl,
                        headers = siteHeaders(apiUrl, "$mainUrl/") + mapOf(
                            "X-Requested-With" to "XMLHttpRequest",
                            "Accept" to "application/json, text/javascript, */*; q=0.01"
                        ),
                        allowRedirects = true
                    ).text
                }
            }.getOrNull()?.takeIf { !isChallengeHtml(it) }
            val text = ajax ?: fetchHtml(apiUrl, "$mainUrl/") ?: return emptyList()

            if (!text.trimStart().startsWith("{") && !text.trimStart().startsWith("["))
                return emptyList()

            val json = org.json.JSONObject(text)
            val arr  = json.optJSONArray("episodes") ?: return emptyList()
            data class RawEpisode(val watchUrl: String, val title: String, val parsedNum: Int?, val idx: Int)
            val numRegex = Regex("""(\d{1,4})\s*$""")

            val raw = (0 until arr.length()).mapNotNull { i ->
                val ep = arr.getJSONObject(i)
                val watchUrl = ep.optString("watch_url", "").trim()
                if (watchUrl.isBlank()) return@mapNotNull null
                val title = ep.optString("title", "الحلقة ${i + 1}").trim().ifBlank { "الحلقة ${i + 1}" }
                val titleNum = numRegex.find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()
                val apiNum = ep.optInt("episode_number", -1).takeIf { it > 0 }
                RawEpisode(watchUrl, title, titleNum ?: apiNum, i)
            }.sortedWith(compareBy<RawEpisode>({ it.parsedNum ?: Int.MAX_VALUE }, { it.idx }))

            raw.mapIndexed { index, ep ->
                val displayNum = index + 1
                newEpisode(ep.watchUrl) {
                    name      = ep.title
                    episode   = displayNum // keep unique/continuous numbering to avoid Cloudstream collapsing
                    season    = 1  // override per-season below when needed
                    posterUrl = showPoster
                }
            }
        } catch (t: Throwable) {
            Log.e("StarDima", "fetchSeasonEpisodes($seasonId): ${t.message}")
            emptyList()
        }
    }

    // ─── follow the "next episode" link when the season API gives nothing ───

internal suspend fun StarDima.crawlNextEpisodes(
        firstPlayUrl: String,
        poster: String?,
        deadlineMs: Long
    ): List<Episode> {
        val out = mutableListOf<Episode>()
        val seen = mutableSetOf<String>()
        val showBase = firstPlayUrl.substringBefore("/play/")
        val titleRe = Regex("""الموسم\s*(\d+).*?الحلقة\s*(\d+)""")
        var current = firstPlayUrl
        var guard = 0
        while (current.isNotBlank() && guard < 80 && System.currentTimeMillis() < deadlineMs) {
            if (!seen.add(current)) break
            val doc = fetchDocument(current, showBase) ?: break
            val title = doc.title()
            val m = titleRe.find(title)
            val seasonNo = m?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
            val epNo = m?.groupValues?.getOrNull(2)?.toIntOrNull() ?: (guard + 1)
            val epName = title.substringAfter(" - ", "").substringBefore(" | ستارديما").substringBefore(" | STARDIMA").trim()
                .ifBlank { "الحلقة $epNo" }
            out.add(newEpisode(current) {
                name = epName
                episode = epNo
                season = seasonNo
                posterUrl = poster
            })
            guard++
            val next = doc.select("a[href*=/play/]")
                .mapNotNull { it.attr("abs:href").trim().takeIf { h -> h.startsWith(showBase) } }
                .firstOrNull { it !in seen }
            current = next ?: break
        }
        return out
    }

    // ─── HTML fallback for episodes ───────────────────────────────────────────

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
