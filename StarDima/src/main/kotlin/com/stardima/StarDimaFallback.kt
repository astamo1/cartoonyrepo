package com.stardima

import android.util.Log
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import org.jsoup.Jsoup

/** Plain HTTP fallback when the hidden browser found nothing. */
internal suspend fun MainAPI.loadLinksOld(
    data: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    var found = false
    if (data.contains("hyperwatching.com/iframe/")) {
        found = tryHyperwatching(data, subtitleCallback, callback)
        if (found) return true
    }
    if (!found && data.startsWith(mainUrl)) {
        try {
            val html = fetchHtml(data, mainUrl).orEmpty()
            val doc  = runCatching { Jsoup.parse(html, data) }.getOrNull()
            for (iframe in doc?.select("iframe[src]").orEmpty()) {
                val src = iframe.attr("abs:src").trim()
                if (src.isBlank() || !src.startsWith("http") || src == data) continue
                if (src.contains("hyperwatching.com/iframe/")) {
                    if (tryHyperwatching(src, subtitleCallback, callback)) { found = true; break }
                } else {
                    if (loadExtractor(src, data, subtitleCallback, callback)) { found = true; break }
                }
            }
            if (!found) {
                for (el in doc?.select("[data-url]").orEmpty()) {
                    val wu = el.attr("data-url").trim()
                    if (!wu.startsWith("http")) continue
                    if (wu.contains("hyperwatching.com/iframe/")) {
                        if (tryHyperwatching(wu, subtitleCallback, callback)) { found = true; break }
                    } else {
                        if (loadExtractor(wu, data, subtitleCallback, callback)) { found = true; break }
                    }
                }
            }
            if (!found && html.isNotBlank()) {
                found = tryExtractStreams(name, html, data, callback)
            }
        } catch (t: Throwable) {
            Log.e("StarDima", "loadLinksOld play page: ${t.message}")
        }
    }
    if (!found) {
        try {
            if (loadExtractor(data, mainUrl, subtitleCallback, callback)) found = true
        } catch (_: Throwable) {
        }
    }
    if (!found) Log.w("StarDima", "No stream found: $data")
    return found
}
