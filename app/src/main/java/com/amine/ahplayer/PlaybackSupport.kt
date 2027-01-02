package com.amine.ahplayer

import java.net.URI
import java.security.MessageDigest
import java.util.Locale

/** Pure playback helpers, kept free of Android types so they can be unit tested. */
internal object PlaybackSupport {
    private val BLOCKED_MEDIA_HEADERS = setOf(
        "host", "content-length", "connection", "accept-encoding", "range",
        "transfer-encoding", "upgrade", "proxy-authorization", "proxy-connection",
        "if-none-match", "if-modified-since", "priority", "dnt"
    )
    fun generateGoFileWebsiteToken(
        accountToken: String,
        timeWindow: Long,
        userAgent: String,
        language: String,
        salt: String
    ): String {
        val input = "$userAgent::$language::$accountToken::$timeWindow::$salt"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xff) }
    }

    fun isMediaResponse(contentType: String, currentHost: String, previousHost: String): Boolean {
        val type = contentType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return type.startsWith("video/") ||
            type in setOf("application/vnd.apple.mpegurl", "application/x-mpegurl", "application/dash+xml") ||
            (type == "application/octet-stream" && currentHost.isNotBlank() &&
                previousHost.isNotBlank() && !currentHost.equals(previousHost, ignoreCase = true))
    }

    fun mergeHeaders(base: Map<String, String>, override: Map<String, String>): Map<String, String> {
        val merged = base.filterKeys { key -> override.keys.none { it.equals(key, true) } }
        return merged + override
    }
    fun mediaHeaders(captured: Map<String, String>?, userAgent: String, pageOrigin: String, cookie: String): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        captured?.forEach { (name, value) ->
            val key = name.lowercase(Locale.ROOT)
            if (name.matches(Regex("[A-Za-z0-9-]+")) &&
                key !in BLOCKED_MEDIA_HEADERS && !key.startsWith("sec-") &&
                value.isNotBlank() && !value.contains('\r') && !value.contains('\n')) {
                headers[name] = value
            }
        }
        if (headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = "$pageOrigin/"
        if (headers.keys.none { it.equals("Origin", true) }) headers["Origin"] = pageOrigin
        if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = userAgent
        if (headers.keys.none { it.equals("Cookie", true) } && cookie.isNotBlank()) headers["Cookie"] = cookie
        return headers
    }
    fun hasMediaExtension(url: String): Boolean = mediaRank(url) < UNKNOWN_RANK

    /** A URL read from the filtered, visible HTML5 video element may be an extensionless CDN URL. */
    fun isVisibleVideoUrl(url: String): Boolean = isPlayableHttps(url)

    /**
     * StreamWish/VidHide signed CDN URLs often have no file extension and WebView
     * may send a wildcard Accept header for video requests. Trust the explicit fetch destination
     * or a URL read from the visible HTML5 video element, not arbitrary subrequests.
     */
    fun isLikelyMediaCandidate(
        accept: String,
        destination: String,
        visibleVideoElement: Boolean,
        goFileDownload: Boolean
    ): Boolean {
        if (goFileDownload || visibleVideoElement || destination.equals("video", ignoreCase = true)) return true
        val normalizedAccept = accept.lowercase(Locale.ROOT)
        return normalizedAccept.contains("video/") ||
            normalizedAccept.contains("application/vnd.apple.mpegurl") ||
            normalizedAccept.contains("application/x-mpegurl")
    }

    /** Rebuilds Streamtape's signed get_video URL from its substring-obfuscated page script. */
    fun buildStreamTapeMediaUrl(html: String, origin: String): String? {
        val assignment = Regex(
            """getElementById\(['"](?:robot|norobot|ideoo|bot)link['"]\)\.innerHTML\s*=\s*['"]([^'"]*)['"]\s*\+\s*\(['"]([^'"]*)['"]\)((?:\s*\.substring\(\d+\))*)""",
            RegexOption.IGNORE_CASE
        ).findAll(html).toList().sortedBy { match ->
            when {
                match.value.contains("robotlink", true) -> 0
                match.value.contains("norobotlink", true) -> 1
                match.value.contains("ideoo", true) -> 2
                else -> 3
            }
        }.firstOrNull()
        var built = if (assignment != null) {
            var tail = assignment.groupValues[2]
            Regex("""\.substring\((\d+)\)""").findAll(assignment.groupValues[3]).forEach { sub ->
                val offset = sub.groupValues[1].toIntOrNull() ?: return@forEach
                if (offset <= tail.length) tail = tail.substring(offset)
            }
            assignment.groupValues[1] + tail
        } else {
            Regex(
                """getElementById\(['"](?:robot|ideoo|bot)link['"]\)\.innerHTML\s*=\s*['"]([^'"]*get_video\?[^'"]*)['"]""",
                RegexOption.IGNORE_CASE
            ).find(html)?.groupValues?.get(1) ?: return null
        }
        built = built.replace("\\\\/", "/").replace("\\/", "/").replace("&amp;", "&").trim()
        if (!built.contains("get_video?", true)) return null
        val absolute = when {
            built.startsWith("https://", true) -> built
            built.startsWith("http://", true) -> return null
            built.startsWith("//") -> "https:$built"
            built.startsWith("/") -> origin.trimEnd('/') + built
            else -> "https://" + built
        }
        return if (Regex("[?&]stream=").containsMatchIn(absolute)) absolute
            else absolute + (if (absolute.contains("?")) "&" else "?") + "stream=1"
    }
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
