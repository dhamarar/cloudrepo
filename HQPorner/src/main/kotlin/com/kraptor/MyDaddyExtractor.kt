package com.kraptor

import com.lagradost.api.Log
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import java.net.URLDecoder

open class MyDaddyExtractor : ExtractorApi() {
    override val name = "MyDaddy"
    override val mainUrl = "https://mydaddy.cc"
    override val requiresReferer = true

    companion object {
        private const val TAG = "MyDaddyExtractor"
        private const val DEFAULT_REFERER = "https://hqporner.com/"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val SOURCE_TAG_REGEX = Regex("""<source[^>]+>""", RegexOption.IGNORE_CASE)
        private val SRC_ATTR_REGEX = Regex("""src\s*=\s*\\?["']([^"'\\]+)\\?["']""", RegexOption.IGNORE_CASE)
        private val TITLE_ATTR_REGEX = Regex("""title\s*=\s*\\?["']([^"'\\]+)\\?["']""", RegexOption.IGNORE_CASE)
        private val ANCHOR_VIDEO_REGEX = Regex(
            """href\s*=\s*\\?["']((?:https?:)?//[^"'\\\s<>]+\.(?:mp4|m3u8)(?:\?[^"'\\\s<>]*)?)\\?["']""",
            RegexOption.IGNORE_CASE
        )
        private val RAW_VIDEO_REGEX = Regex(
            """(?:https?:)?//[^"'\\\s<>]+\.(?:mp4|m3u8)(?:\?[^"'\\\s<>]*)?""",
            RegexOption.IGNORE_CASE
        )
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})(?=p|\.(?:mp4|m3u8)|$)""", RegexOption.IGNORE_CASE)
    }

    private data class VideoCandidate(
        val url: String,
        val label: String,
        val quality: Int
    )

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val targetUrl = unwrapAltPlayerUrl(url)
        val reqReferer = referer?.takeIf { it.isNotBlank() && it != "null" } ?: DEFAULT_REFERER
        val headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to reqReferer,
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )

        val responseHtml = runCatching {
            app.get(targetUrl, headers = headers, referer = reqReferer, timeout = 20L).text
        }.onFailure {
            Log.e(TAG, "Failed fetching $targetUrl: ${it.message}")
        }.getOrNull() ?: return

        var candidates = extractCandidates(responseHtml)
        if (candidates.isEmpty() && !targetUrl.contains("alt", ignoreCase = true)) {
            val altUrl = "$targetUrl${if (targetUrl.contains("?")) "&" else "?"}alt&ar"
            val altHtml = runCatching {
                app.get(altUrl, headers = headers, referer = targetUrl, timeout = 20L).text
            }.getOrNull()
            if (!altHtml.isNullOrBlank()) {
                candidates = extractCandidates(altHtml)
            }
        }

        val linkHeaders = mapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$mainUrl/"
        )

        candidates.forEach { candidate ->
            val isM3u8 = candidate.url.contains(".m3u8", ignoreCase = true)
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = if (candidate.label.isNotBlank()) "${this.name} ${candidate.label}" else this.name,
                    url = candidate.url,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = linkHeaders
                    this.quality = candidate.quality
                }
            )
        }
    }

    private fun unwrapAltPlayerUrl(rawUrl: String): String {
        val fixed = normalizeUrl(rawUrl)
        if (!fixed.contains("altplayer.php", ignoreCase = true) &&
            !fixed.contains("nativeplayer.php", ignoreCase = true)
        ) {
            return fixed
        }
        val queryParam = fixed.substringAfter("?i=", "").substringBefore("&")
        if (queryParam.isBlank()) return fixed
        val decoded = runCatching { URLDecoder.decode(queryParam, "UTF-8") }.getOrDefault(queryParam)
        return normalizeUrl(decoded)
    }

    private fun normalizeUrl(raw: String): String {
        val cleaned = raw.replace("\\/", "/").replace("\\", "").trim()
        return when {
            cleaned.startsWith("//") -> "https:$cleaned"
            cleaned.startsWith("http://", ignoreCase = true) ||
                cleaned.startsWith("https://", ignoreCase = true) -> cleaned
            else -> fixUrl(cleaned)
        }
    }

    private fun extractCandidates(html: String): List<VideoCandidate> {
        val map = LinkedHashMap<String, VideoCandidate>()

        fun addCandidate(rawUrl: String, rawLabel: String = "") {
            val normalized = normalizeUrl(rawUrl)
            if (!normalized.contains(".mp4", ignoreCase = true) &&
                !normalized.contains(".m3u8", ignoreCase = true)
            ) {
                return
            }
            val label = rawLabel.trim()
            val quality = resolveQuality(label, normalized)
            val existing = map[normalized]
            if (existing == null || (existing.label.isBlank() && label.isNotBlank())) {
                map[normalized] = VideoCandidate(normalized, label, quality)
            }
        }

        // 1. <source src="..." title="..."> (termasuk yang ada di dalam string JS)
        SOURCE_TAG_REGEX.findAll(html).forEach { match ->
            val tag = match.value
            val src = SRC_ATTR_REGEX.find(tag)?.groupValues?.getOrNull(1) ?: return@forEach
            val title = TITLE_ATTR_REGEX.find(tag)?.groupValues?.getOrNull(1).orEmpty()
            addCandidate(src, title)
        }

        // 2. Fallback <a href='//...mp4'>
        ANCHOR_VIDEO_REGEX.findAll(html).forEach { match ->
            val href = match.groupValues.getOrNull(1) ?: return@forEach
            addCandidate(href)
        }

        // 3. Raw .mp4/.m3u8 URLs
        if (map.isEmpty()) {
            RAW_VIDEO_REGEX.findAll(html).forEach { match ->
                addCandidate(match.value)
            }
        }

        return map.values.sortedByDescending { it.quality }
    }

    private fun resolveQuality(label: String, url: String): Int {
        val fromLabel = getQualityFromName(label)
        if (fromLabel != Qualities.Unknown.value) return fromLabel

        val fileToken = url.substringAfterLast("/").substringBefore("?")
        val resMatch = RESOLUTION_REGEX.find(label) ?: RESOLUTION_REGEX.find(fileToken)
        val resNum = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (resNum != null) {
            val mapped = getQualityFromName("${resNum}p")
            if (mapped != Qualities.Unknown.value) return mapped
            return resNum
        }

        return getQualityFromName(fileToken.substringBefore("."))
    }
}
