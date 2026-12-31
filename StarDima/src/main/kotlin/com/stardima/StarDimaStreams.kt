@file:Suppress("DEPRECATION", "DEPRECATION_ERROR", "NewApi")

package com.stardima

import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities

internal fun tryExtractStreams(
        name: String,
        html: String,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val urlRegex = Regex("""https?://[^\s"'\\]+\.(?:mp4|m3u8)(?:\?[^\s"'\\]*)?""")
        for (m in urlRegex.findAll(html)) {
            val src    = m.value
            val isHls  = src.contains(".m3u8")
            callback(ExtractorLink(name, if (isHls) "$name HLS" else "$name MP4",
                src, referer, Qualities.Unknown.value, isHls))
            found = true
        }
        if (!found) {
            val jsonRegex = Regex(
                """["'](file|url|src|stream|link|source|hls|video)["']\s*:\s*["'](https?://[^"\']+\.(?:mp4|m3u8)[^"\']*)["']""",
                RegexOption.IGNORE_CASE
            )
            for (m in jsonRegex.findAll(html)) {
                val src = m.groupValues[2].trim()
                if (src.isBlank()) continue
                val isHls = src.contains(".m3u8")
                callback(ExtractorLink(name, "$name Stream", src, referer, Qualities.Unknown.value, isHls))
                found = true
            }
        }
        return found
    }
