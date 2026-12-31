@file:Suppress("DEPRECATION", "DEPRECATION_ERROR", "NewApi")
package com.stardima
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
internal suspend fun MainAPI.tryHyperwatchingPost(
    videoId: String,
    serverLinkId: String?,
    csrfToken: String,
    referer: String,
    serverName: String?,
    subtitleCallback: (SubtitleFile) -> Unit,
    callback: (ExtractorLink) -> Unit
): Boolean {
    return try {
        val body = if (serverLinkId != null)
            "{\"server_link_id\":\"$serverLinkId\"}"
        else "{}"
        val reqHeaders = mutableMapOf(
            "User-Agent"   to DESKTOP_UA,
            "Referer"      to referer,
            "Origin"       to HW_URL,
            "Content-Type" to "application/json",
            "Accept"       to "*/*"
        )
        if (csrfToken.isNotBlank()) {
            reqHeaders["X-CSRF-TOKEN"] = csrfToken
            reqHeaders["x-csrf-token"] = csrfToken
        }
        val jsonMediaType = "application/json".toMediaType()
        val resp = app.post(
            "$HW_URL/api/videos/$videoId/link",
            headers     = reqHeaders,
            requestBody = body.toRequestBody(jsonMediaType)
        )
        val json = org.json.JSONObject(resp.text)
        val success = json.optBoolean("success", false) ||
            json.optString("status").equals("completed", ignoreCase = true)
        val watchUrl = json.optString("watch_url", "").trim()
        if (!success || watchUrl.isBlank()) return false
        val sourceLabel = serverName?.ifBlank { null } ?: "Server"
        val candidates = linkedSetOf<String>()
        fun addCandidate(url: String?) {
            val clean = url?.trim().orEmpty()
            if (isPlayableCandidate(clean) || isExtractorHost(clean)) candidates.add(clean)
        }
        fun addDecodedParams(url: String) {
            val query = url.substringAfter("?", "")
            if (query.isBlank()) return
            for (part in query.split("&")) {
                val valueEnc = part.substringAfter("=", "")
                if (valueEnc.isBlank()) continue
                val decoded = runCatching { java.net.URLDecoder.decode(valueEnc, "UTF-8") }.getOrNull()
                addCandidate(decoded)
            }
        }
        addCandidate(watchUrl)
        addDecodedParams(watchUrl)
        for (u in candidates.toList()) {
            if (isExtractorHost(u)) {
                if (loadExtractor(u, watchUrl, subtitleCallback, callback)) return true
                if (loadExtractor(u, referer, subtitleCallback, callback)) return true
                if (loadExtractor(u, mainUrl, subtitleCallback, callback)) return true
            }
        }
        try {
            val tokenResp = app.post(
                "$HW_URL/api/secure/token",
                headers = reqHeaders + mapOf("X-Requested-With" to "XMLHttpRequest"),
                requestBody = org.json.JSONObject().put("url", watchUrl)
                    .toString().toRequestBody(jsonMediaType)
            )
            val token = org.json.JSONObject(tokenResp.text).optString("token", "").trim()
            if (token.isNotBlank()) {
                val extractResp = app.post(
                    "$HW_URL/api/secure/extract",
                    headers = reqHeaders + mapOf("X-Requested-With" to "XMLHttpRequest"),
                    requestBody = org.json.JSONObject().put("token", token)
                        .toString().toRequestBody(jsonMediaType)
                )
                val extJson = org.json.JSONObject(extractResp.text)
                val extData = extJson.optJSONObject("data")
                val directFile = extData?.optString("file", "")?.trim().orEmpty()
                if (directFile.startsWith("http")) {
                    if (directFile.contains(".m3u8")) {
                        M3u8Helper.generateM3u8(name, directFile, watchUrl).forEach { callback(it) }
                    } else {
                        callback(ExtractorLink(name, "$name $sourceLabel", directFile, watchUrl, Qualities.Unknown.value, false))
                    }
                    return true
                }
            }
        } catch (t: Throwable) {
        }
        val watchResp = try {
            app.get(watchUrl, headers = mapOf(
                "User-Agent" to DESKTOP_UA,
                "Referer"    to referer
            ))
        } catch (t: Throwable) {
            null
        }
        val watchHtml = watchResp?.text.orEmpty()
        val watchDoc  = watchResp?.document
        for (el in watchDoc?.select("video[src], source[src]").orEmpty()) {
            val src = el.attr("abs:src").trim()
            if (!src.startsWith("http")) continue
            if (src.contains(".m3u8")) {
                M3u8Helper.generateM3u8(name, src, watchUrl).forEach { callback(it) }
                return true
            } else if (src.contains(".mp4")) {
                callback(ExtractorLink(name, "$name $sourceLabel", src, watchUrl, Qualities.Unknown.value, false))
                return true
            }
        }
        if (watchHtml.isNotBlank() && tryExtractStreams(name, watchHtml, watchUrl, callback)) return true
        if (watchHtml.isNotBlank()) {
            val providerRegex = Regex(
                """https?://(?:www\.)?(?:lulustream|uqload|krakenfiles|streamhg|earnvids|goodstream|darkibox|strema\.top)[^\s"'<\\]+""",
                RegexOption.IGNORE_CASE
            )
            for (m in providerRegex.findAll(watchHtml)) {
                addCandidate(m.value)
                addDecodedParams(m.value)
            }
            for (u in candidates.toList()) {
                if (!isExtractorHost(u)) continue
                if (loadExtractor(u, watchUrl, subtitleCallback, callback)) return true
                if (loadExtractor(u, referer, subtitleCallback, callback)) return true
            }
        }
        for (iframe in watchDoc?.select("iframe[src]").orEmpty()) {
            val iSrc = iframe.attr("abs:src").trim()
            if (iSrc.isBlank() || !iSrc.startsWith("http")) continue
            if (loadExtractor(iSrc, watchUrl, subtitleCallback, callback)) return true
            try {
                val iResp = app.get(iSrc, headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to watchUrl))
                if (tryExtractStreams(name, iResp.text, iSrc, callback)) return true
            } catch (_: Throwable) {}
        }
        if (candidates.isNotEmpty()) {
            for (u in candidates.take(5)) {
                if (!isSafeFallbackUrl(u)) continue
                val type = if (u.contains(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                callback(newExtractorLink(name, "$name $sourceLabel", u, type) {
                    this.referer = watchUrl
                    this.quality = Qualities.Unknown.value
                    this.headers = mapOf(
                        "User-Agent" to DESKTOP_UA,
                        "Referer" to watchUrl
                    )
                })
            }
            return true
        }
        false
    } catch (t: Throwable) {
        false
    }
}
