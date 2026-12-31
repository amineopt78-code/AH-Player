package com.amine.ahplayer

import java.net.HttpURLConnection
import java.net.URI
import java.util.Locale

/**
 * Temporary diagnostic for GoFile/FireStream parsing failures: re-requests the URL
 * Media3 rejected, with the same headers, and describes what came back.
 * Never prints query strings, cookies or header values.
 */
internal object PlaybackDiagnostic {
    const val MARKER = "diag-2"

    private fun hostOf(url: String): String =
        runCatching { URI(url).host }.getOrNull()?.lowercase(Locale.ROOT).orEmpty()

    fun applies(inputUrl: String, failingUrl: String): Boolean =
        listOf(hostOf(inputUrl), hostOf(failingUrl)).any {
            MediaProbe.isGoFileHost(it) || it == "firestream.to" || it.endsWith(".firestream.to") ||
                it == "firefreestream.space" || it.endsWith(".firefreestream.space")
        }

    /** Host plus the last path segment only. */
    fun shortUrl(url: String): String {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        return hostOf(url) + "/…/" + path.substringAfterLast('/').takeLast(40)
    }

    fun describeBytes(bytes: ByteArray): String {
        val hex = bytes.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val text = bytes.take(32).joinToString("") {
            val c = it.toInt() and 0xff
            if (c in 32..126) c.toChar().toString() else "."
        }
        return "bytes=$hex\ntext=$text"
    }

    fun inspect(url: String, headers: Map<String, String>): String = try {
        var current = URI(url)
        val firstHost = current.host.lowercase(Locale.ROOT)
        var report = "تعذر إكمال التحويلات"
        for (hop in 0 until 6) {
            val connection = current.toURL().openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 12_000
                connection.readTimeout = 12_000
                val host = current.host.lowercase(Locale.ROOT)
                val trusted = host == firstHost ||
                    (MediaProbe.isGoFileHost(host) && MediaProbe.isGoFileHost(firstHost))
                headers.forEach { (name, value) ->
                    val secret = name.equals("Cookie", true) || name.equals("Authorization", true)
                    if (trusted || !secret) connection.setRequestProperty(name, value)
                }
                connection.setRequestProperty("Accept-Encoding", "identity")
                val status = connection.responseCode
                val location = connection.getHeaderField("Location")
                if (status in 300..399 && location != null) {
                    val next = current.resolve(location)
                    if (!next.scheme.equals("https", true)) {
                        report = "تحويل غير آمن إلى ${next.scheme}"
                        break
                    }
                    current = next
                    continue
                }
                val stream = if (status in 200..299) connection.inputStream else connection.errorStream
                val buffer = ByteArray(32)
                var total = 0
                stream?.use {
                    while (total < buffer.size) {
                        val n = it.read(buffer, total, buffer.size - total)
                        if (n < 0) break
                        total += n
                    }
                }
                report = "HTTP $status (تحويلات: $hop)\n" +
                    "url=${shortUrl(current.toString())}\n" +
                    "type=${connection.contentType}\n" +
                    "length=${connection.getHeaderField("Content-Length")}\n" +
                    describeBytes(buffer.copyOf(total))
                break
            } finally {
                connection.disconnect()
            }
        }
        report
    } catch (error: Exception) {
        "فشل الفحص: ${error.javaClass.simpleName}"
    }
}
