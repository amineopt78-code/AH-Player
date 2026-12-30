package com.amine.ahplayer

import java.net.URI
import java.util.Locale

/** Pure playback helpers, kept free of Android types so they can be unit tested. */
internal object PlaybackSupport {
    private val FORWARDED_HEADERS = listOf("User-Agent", "Referer", "Origin", "Accept", "Accept-Language")
    fun mergeHeaders(base: Map<String, String>, override: Map<String, String>): Map<String, String> {
        val merged = base.filterKeys { key -> override.keys.none { it.equals(key, true) } }
        return merged + override
    }
    fun mediaHeaders(captured: Map<String, String>?, userAgent: String, pageOrigin: String, cookie: String): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        if (captured != null) {
            for (name in FORWARDED_HEADERS) captured.entries.firstOrNull { it.key.equals(name, true) }
                ?.value?.takeIf { it.isNotBlank() }?.let { headers[name] = it }
        } else {
            headers["Referer"] = "$pageOrigin/"
            headers["Origin"] = pageOrigin
        }
        if ("User-Agent" !in headers) headers["User-Agent"] = userAgent
        if (cookie.isNotBlank()) headers["Cookie"] = cookie
        return headers
    }
    fun hasMediaExtension(url: String): Boolean = mediaRank(url) < UNKNOWN_RANK
    fun selectMediaCandidate(candidates: Collection<String>): String? =
        candidates.filter(::isPlayableHttps).minByOrNull(::mediaRank)
    fun describeFailure(errorCodeName: String, httpStatus: Int?, url: String?): String {
        val host = url?.let { runCatching { URI(it).host }.getOrNull() }
        return buildString {
            append(errorCodeName)
            if (httpStatus != null) append(" • HTTP ").append(httpStatus)
            if (!host.isNullOrBlank()) append(" • ").append(host)
        }
    }
    private const val UNKNOWN_RANK = 2
    private fun mediaRank(url: String): Int {
        val path = url.substringBefore('#').substringBefore('?').lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") -> 0
            path.endsWith(".mp4") || path.endsWith(".webm") -> 1
            else -> UNKNOWN_RANK
        }
    }
    private fun isPlayableHttps(url: String): Boolean {
        if (!url.startsWith("https://", true)) return false
        val host = runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT)
        return !host.isNullOrBlank() && host != "localhost" && host != "127.0.0.1"
    }
}
