package com.stardima

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newAnimeSearchResponse
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

internal fun normalizeContentUrl(rawUrl: String): String {
    var url = rawUrl.substringBefore("#").substringBefore("?").trim().trimEnd('/')
    if ((url.contains("/tvshow/") || url.contains("/movie/")) && url.contains("/play/")) {
        url = url.substringBefore("/play/").trimEnd('/')
    }
    return url
}

/** Safe og:title, never returns login/modal text */
internal fun pageTitle(doc: Document): String {
    val og = doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
    if (!og.isNullOrBlank()
        && !og.contains("\u062a\u0633\u062c\u064a\u0644")
        && !og.contains("\u0633\u062a\u0627\u0631\u062f\u064a\u0645\u0627 | STARDIMA")) return og
    return doc.title().trim()
        .substringBefore(" - \u0633\u062a\u0627\u0631\u062f\u064a\u0645\u0627")
        .substringBefore(" | \u0633\u062a\u0627\u0631\u062f\u064a\u0645\u0627")
        .substringBefore(" - STARDIMA")
        .substringBefore(" | STARDIMA")
        .trim()
        .ifBlank { "StarDima" }
}

internal fun StarDima.parseCards(doc: Document): List<SearchResponse> {
    val results = mutableListOf<SearchResponse>()
    val seen    = mutableSetOf<String>()
    for (a in doc.select("a[href]")) {
        val href = normalizeContentUrl(a.attr("abs:href"))
        if (href.isBlank() || !href.startsWith(mainUrl)) continue
        if (!isTvShow(href) && !isMovie(href)) continue
        if (!seen.add(href))                    continue
        var title : String? = null
        var poster: String? = null
        val attrTitle = a.attr("title").trim()
        if (attrTitle.isNotBlank()) title = attrTitle
        val imgInside = a.selectFirst("img")
        if (imgInside != null) {
            if (title == null) {
                val alt = imgInside.attr("alt").trim()
                if (alt.isNotBlank()) title = alt
            }
            if (poster == null) {
                poster = imgInside.attr("abs:src").ifBlank { null }
                    ?: imgInside.attr("abs:data-src").ifBlank { null }
                    ?: imgInside.attr("data-src").ifBlank { null }
            }
        }
        if (title == null || poster == null) {
            var el: Element? = a.parent()
            var depth = 0
            while (el != null && depth < 8) {
                if (title == null) {
                    title = el.selectFirst(
                        ".st-title, .title, .name, [class*=title], [class*=name], h2, h3, h4"
                    )?.text()?.trim()?.ifBlank { null }
                }
                if (poster == null) {
                    val img = el.selectFirst("img[src], img[data-src]")
                    if (img != null) {
                        poster = img.attr("abs:src").ifBlank { null }
                            ?: img.attr("abs:data-src").ifBlank { null }
                            ?: img.attr("data-src").ifBlank { null }
                    }
                }
                if (title != null && poster != null) break
                el = el.parent()
                depth++
            }
        }
        if (title == null) {
            var sib = a.previousElementSibling()
            while (sib != null) {
                val tag = sib.tagName()
                if (tag in listOf("h2", "h3", "h4") && sib.text().isNotBlank()) {
                    title = sib.text().trim(); break
                }
                val t = sib.selectFirst(".st-title, .title, .name, [class*=title]")
                    ?.text()?.trim()?.ifBlank { null }
                if (t != null) { title = t; break }
                sib = sib.previousElementSibling()
            }
        }
        if (title == null) {
            val txt = a.text().trim()
            if (txt.isNotBlank() && !txt.contains("\u0634\u0627\u0647\u062f") && !txt.contains("Watch")) title = txt
        }
        val cleanTitle = title?.replace(Regex("\\s+"), " ")?.trim()
        if (cleanTitle.isNullOrBlank()) continue
        val type = when {
            isMovie(href)  -> TvType.Movie
            isTvShow(href) -> TvType.TvSeries
            else           -> TvType.Anime
        }
        results.add(newAnimeSearchResponse(cleanTitle, href, type) {
            posterUrl = poster
        })
    }
    return results
}
