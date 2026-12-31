package com.stardima

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink

internal suspend fun MainAPI.tryHyperwatching(
    iframeUrl: String,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    return try {
        val normalizedUrl = if (iframeUrl.contains("?")) iframeUrl
                            else "$iframeUrl?user_id=0&subscriptionActive=false"
        val videoId = iframeUrl
            .substringAfter("/iframe/")
            .substringBefore("?")
            .trim()
        if (videoId.isBlank()) return false
        val iframeResp = app.get(
            normalizedUrl,
            headers = mapOf(
                "User-Agent"      to DESKTOP_UA,
                "Referer"         to "$mainUrl/",
                "Accept-Language" to "ar,en-US;q=0.9,en;q=0.8"
            ),
            allowRedirects = true
        )
        val iframeDoc  = iframeResp.document
        val iframeHtml = iframeResp.text
        var found = false
        val serverNameById = mutableMapOf<String, String>()
        val providerCandidates = mutableSetOf<String>()
        val providerUrlRegex = Regex(
            """https?://[^\s"'<\\]+""",
            RegexOption.IGNORE_CASE
        )
        for (m in providerUrlRegex.findAll(iframeHtml)) {
            val providerUrl = m.value.trim()
            if (isImageAsset(providerUrl)) continue
            if (isSafeFallbackUrl(providerUrl)) providerCandidates.add(providerUrl)
            if (providerUrl.startsWith("http") &&
                (isExtractorHost(providerUrl) || isLikelyEmbedUrl(providerUrl)) &&
                loadExtractor(providerUrl, normalizedUrl, subtitleCallback, callback)
            ) found = true
        }
        val launchIframeRegex = Regex("""launchIframe\(\s*["'](https?://[^"']+)["']\s*\)""")
        for (m in launchIframeRegex.findAll(iframeHtml)) {
            val embeddedUrl = m.groupValues[1].trim()
            if (isSafeFallbackUrl(embeddedUrl)) providerCandidates.add(embeddedUrl)
            if (embeddedUrl.startsWith("http") &&
                (isExtractorHost(embeddedUrl) || isLikelyEmbedUrl(embeddedUrl)) &&
                loadExtractor(embeddedUrl, normalizedUrl, subtitleCallback, callback)
            ) found = true
        }
        var csrfToken = iframeDoc
            .selectFirst("meta[name='csrf-token'], meta[name=csrf-token]")
            ?.attr("content")?.trim() ?: ""
        if (csrfToken.isBlank()) {
            csrfToken = iframeResp.headers["X-CSRF-TOKEN"] ?: ""
        }
        if (csrfToken.isBlank()) {
            val csrfRegex = Regex("""csrf[_\-]?token['"]\s*[:=,]\s*['"]([A-Za-z0-9+/=_\-]{10,})""", RegexOption.IGNORE_CASE)
            csrfToken = csrfRegex.find(iframeHtml)?.groupValues?.get(1) ?: ""
        }
        val serverIds = mutableSetOf<String>()
        for (el in iframeDoc.select("[data-link-id], [data-server-id], [data-id][data-source]")) {
            val sid = (el.attr("data-link-id").ifBlank { null }
                ?: el.attr("data-server-id").ifBlank { null }
                ?: el.attr("data-id").ifBlank { null })?.trim()
            if (!sid.isNullOrBlank()) serverIds.add(sid)
        }
        val serverIdRegex = Regex("""server[_\-]?link[_\-]?id['"]\s*[:=]\s*['"]?(\d+)""", RegexOption.IGNORE_CASE)
        for (m in serverIdRegex.findAll(iframeHtml)) {
            serverIds.add(m.groupValues[1])
        }
        val configServerIdRegex = Regex("""\bid\s*:\s*["'](\d{3,10})["']""")
        for (m in configServerIdRegex.findAll(iframeHtml)) {
            serverIds.add(m.groupValues[1])
        }
        val configServerRegex = Regex("""\{\s*id\s*:\s*["'](\d{3,10})["']\s*,\s*name\s*:\s*["']([^"']+)["']""")
        for (m in configServerRegex.findAll(iframeHtml)) {
            val sid = m.groupValues[1]
            val sname = m.groupValues[2].trim()
            if (sid.isNotBlank() && sname.isNotBlank()) serverNameById[sid] = sname
        }
        for (el in iframeDoc.select("li[data-id], div[data-id], button[data-id], a[data-id]")) {
            val sid = el.attr("data-id").trim()
            if (sid.matches(Regex("\\d{3,10}"))) serverIds.add(sid)
        }
        if (serverIds.isEmpty()) {
            found = tryHyperwatchingPost(
                videoId, null, csrfToken, normalizedUrl, null, subtitleCallback, callback
            ) || found
            if (!found && loadExtractor(normalizedUrl, mainUrl, subtitleCallback, callback)) found = true
        }
        else {
            for (sid in serverIds) {
                val sidFound = tryHyperwatchingPost(
                    videoId, sid, csrfToken, normalizedUrl, serverNameById[sid], subtitleCallback, callback
                )
                if (sidFound) found = true
            }
        }
        if (!found) {
            found = loadExtractor(normalizedUrl, mainUrl, subtitleCallback, callback)
        }
        if (!found && providerCandidates.isNotEmpty()) {
            for (u in providerCandidates.take(5)) {
                if (!isSafeFallbackUrl(u)) continue
                val type = if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(newExtractorLink(name, "$name Server", u, type) {
                    this.referer = normalizedUrl
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Referer" to normalizedUrl
                    )
                })
            }
            found = true
        }
        found
    } catch (t: Throwable) {
        false
    }
}
