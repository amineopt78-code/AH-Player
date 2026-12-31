package com.amine.ahplayer

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

/**
 * Byte-level check of a resolved URL before it reaches Media3.
 * Used only by the GoFile and FireStream paths.
 */
internal object MediaProbe {
    private const val SNIFF_BYTES = 64
    private const val TIMEOUT_MS = 12_000
    private const val MAX_HOPS = 6
    private const val HLS = "application/x-mpegURL"

    /** The URL answered, but not with video. [finalUrl] is where the redirects ended. */
    class NotMediaException(message: String, val finalUrl: String) : IllegalStateException(message)

    fun interface Opener {
        fun open(url: URL): HttpURLConnection
    }

    private val network = Opener { it.openConnection() as HttpURLConnection }

    fun isGoFileHost(host: String?): Boolean {
        val h = host?.lowercase(Locale.ROOT).orEmpty()
        return h == "gofile.io" || h.endsWith(".gofile.io")
    }

    /**
     * The account cookie travels between gofile.io storage hosts (they redirect
     * among themselves) and is never sent anywhere else.
     */
    fun goFile(
        url: String,
        headers: Map<String, String>,
        opener: Opener = network
    ): ExternalSourceResolver.Result = probe("GoFile", url, opener) { current, redirected ->
        val host = current.host.lowercase(Locale.ROOT)
        val allowed = isGoFileHost(host) ||
            host.endsWith(".cloudfront.net") || host.endsWith(".r2.dev")
        if (!allowed) throw IllegalStateException("رفض تحويل GoFile إلى نطاق غير موثوق: $host")
        val out = LinkedHashMap(headers)
        out.keys.removeAll { it.equals("Authorization", true) }
        if (!isGoFileHost(host)) out.keys.removeAll { it.equals("Cookie", true) }
        if (redirected) {
            out.keys.removeAll { it.equals("Origin", true) || it.equals("Referer", true) }
            out["Referer"] = "https://gofile.io/"
        }
        out
    }

    fun fireStream(
        url: String,
        headers: Map<String, String>,
        opener: Opener = network
    ): ExternalSourceResolver.Result = probe("FireStream", url, opener) { _, _ -> headers }

    private fun probe(
        provider: String,
        url: String,
        opener: Opener,
        headersFor: (URI, Boolean) -> Map<String, String>
    ): ExternalSourceResolver.Result {
        var current = URI(url)
        val firstHost = current.host
        val visited = HashSet<String>()
        repeat(MAX_HOPS) {
            if (!current.scheme.equals("https", true) || current.host.isNullOrBlank() || current.userInfo != null) {
                throw IllegalStateException("رابط $provider غير آمن (يجب أن يكون HTTPS)")
            }
            if (!visited.add(current.toString())) {
                throw IllegalStateException("اكتُشفت حلقة تحويل في رابط $provider")
            }
            val headers = headersFor(current, !current.host.equals(firstHost, true))
            val connection = opener.open(current.toURL())
            try {
                connection.instanceFollowRedirects = false
                connection.requestMethod = "GET"
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                headers.forEach { (name, value) ->
                    if (!name.equals("Range", true) && !name.equals("Accept-Encoding", true)) {
                        connection.setRequestProperty(name, value)
                    }
                }
                // Same shape as Media3's first request: identity encoding and no Range.
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IllegalStateException("$provider أعاد تحويلًا بلا Location")
                    current = current.resolve(location)
                    return@repeat
                }
                if (status !in 200..299) throw IllegalStateException("فحص ملف $provider أعاد HTTP $status")
                val contentType = connection.contentType.orEmpty()
                    .substringBefore(';').trim().lowercase(Locale.ROOT)
                val bytes = connection.inputStream.use { input ->
                    val buffer = ByteArray(SNIFF_BYTES)
                    var total = 0
                    while (total < buffer.size) {
                        val n = input.read(buffer, total, buffer.size - total)
                        if (n < 0) break
                        total += n
                    }
                    buffer.copyOf(total)
                }
                val mime = sniff(bytes, contentType) ?: run {
                    val hex = bytes.take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    throw NotMediaException(
                        "رابط $provider لا يعيد ملف فيديو: HTTP $status، url=${current.host}${current.path.orEmpty().take(160)}، " +
                            "Content-Type=${contentType.ifBlank { "unknown" }}، " +
                            "Content-Length=${connection.getHeaderField("Content-Length") ?: "?"}، bytes=$hex",
                        current.toString()
                    )
                }
                return ExternalSourceResolver.Result(current.toString(), headers, mime)
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalStateException("تجاوز $provider عدد التحويلات")
    }

    /** Returns the MIME type proven by the bytes, or null when this is not video. */
    fun sniff(bytes: ByteArray, contentType: String): String? {
        fun ascii(from: Int, length: Int): String =
            if (bytes.size >= from + length) String(bytes, from, length, Charsets.ISO_8859_1) else ""
        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF").trimStart()
        return when {
            text.startsWith("#EXTM3U") -> HLS
            // HTML and JSON wrappers are rejected even if labelled video/*.
            text.startsWith("<") || text.startsWith("{") || text.startsWith("[") -> null
            ascii(4, 4) in setOf("ftyp", "moov", "mdat", "free", "wide") -> "video/mp4"
            bytes.size >= 4 && bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte() -> "video/x-matroska"
            ascii(0, 4) == "RIFF" && ascii(8, 4) == "AVI " -> "video/x-msvideo"
            ascii(0, 3) == "FLV" -> "video/x-flv"
            bytes.isNotEmpty() && contentType.startsWith("video/") -> contentType
            else -> null
        }
    }
}