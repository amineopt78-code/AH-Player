package com.amine.ahplayer

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URL

/** Synthetic responses: these prove our request and validation rules, not the live services. */
class MediaProbeTest {
    private class Reply(val status: Int, val headers: Map<String, String> = emptyMap(), val body: String = "")

    private class Fake(url: URL, val reply: Reply) : HttpURLConnection(url) {
        val sent = LinkedHashMap<String, String>()
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun setRequestProperty(key: String, value: String) { sent[key] = value }
        override fun getResponseCode() = reply.status
        override fun getHeaderField(name: String): String? = reply.headers[name]
        override fun getContentType(): String? = reply.headers["Content-Type"]
        override fun getInputStream() = ByteArrayInputStream(reply.body.toByteArray(Charsets.ISO_8859_1))
    }

    private val mp4 = "\u0000\u0000\u0000\u0018ftypisom0000"
    private val cookie = mapOf("Cookie" to "accountToken=t", "Authorization" to "Bearer t")

    private fun opener(log: MutableList<Fake>, vararg replies: Reply) =
        MediaProbe.Opener { url -> Fake(url, replies[log.size]).also { log.add(it) } }

    @Test fun goFileCookieSurvivesRedirectBetweenGoFileHostsOnly() {
        val log = mutableListOf<Fake>()
        val result = MediaProbe.goFile(
            "https://store1.gofile.io/download/web/a/v.mp4", cookie,
            opener(log,
                Reply(302, mapOf("Location" to "https://file-na-lax-1.gofile.io/download/web/a/v.mp4")),
                Reply(200, mapOf("Content-Type" to "application/octet-stream"), mp4))
        )
        assertEquals("accountToken=t", log[1].sent["Cookie"])
        assertNull(log[1].sent["Authorization"])
        assertNull(log[1].sent["Range"])
        assertEquals("video/mp4", result.mimeType)
        assertEquals("accountToken=t", result.headers["Cookie"])
    }

    @Test fun goFileCookieIsDroppedOutsideGoFile() {
        val log = mutableListOf<Fake>()
        val result = MediaProbe.goFile(
            "https://store1.gofile.io/download/v.mp4", cookie,
            opener(log,
                Reply(302, mapOf("Location" to "https://x.cloudfront.net/v.mp4")),
                Reply(200, emptyMap(), mp4))
        )
        assertNull(log[1].sent["Cookie"])
        assertNull(result.headers["Cookie"])
    }

    @Test fun htmlIsRejectedEvenWhenLabelledAsVideo() {
        val log = mutableListOf<Fake>()
        assertThrows(IllegalStateException::class.java) {
            MediaProbe.goFile("https://file-na-lax-1.gofile.io/x.mp4", emptyMap(),
                opener(log, Reply(200, mapOf("Content-Type" to "video/mp4"), "<!DOCTYPE html>")))
        }
    }

    @Test fun fireStreamPlaylistIsRecognised() {
        val log = mutableListOf<Fake>()
        val result = MediaProbe.fireStream("https://firestream.to/p/video.m3u8", emptyMap(),
            opener(log, Reply(200, mapOf("Content-Type" to "text/plain"), "#EXTM3U\n#EXT-X-VERSION:3")))
        assertEquals("application/x-mpegURL", result.mimeType)
    }

    @Test fun directGoFileLinksAreRecognised() {
        assertEquals(true, ExternalSourceResolver.isGoFileDirectLink("https://file-na-lax-1.gofile.io/download/web/id/a.mp4"))
        assertEquals(true, ExternalSourceResolver.isGoFileDirectLink("https://store-eu-par-11.gofile.io/x/a.mp4"))
        assertEquals(false, ExternalSourceResolver.isGoFileDirectLink("https://gofile.io/d/abc"))
        assertEquals(false, ExternalSourceResolver.isGoFileDirectLink("https://evilgofile.io/download/a.mp4"))
    }

    @Test fun htmlRedirectReportsTheSharePageItEndedOn() {
        val log = mutableListOf<Fake>()
        val error = assertThrows(MediaProbe.NotMediaException::class.java) {
            MediaProbe.goFile("https://file-na-lax-1.gofile.io/download/web/a/v.mp4", cookie,
                opener(log,
                    Reply(302, mapOf("Location" to "https://gofile.io/d/b64ece94-2ee5")),
                    Reply(200, mapOf("Content-Type" to "text/html"), "<!doctype html>")))
        }
        assertEquals("/d/b64ece94-2ee5", ExternalSourceResolver.goFileSharePageFrom(error.finalUrl)?.path)
        assertNull(ExternalSourceResolver.goFileSharePageFrom("https://evil.example/d/abc"))
    }

    @Test fun fireStreamRelativePathResolvesAgainstServedPlayerPage() {
        val payload = JSONObject().put("signedVideoUrl", "/playback/a/video.m3u8?md5=x")
        assertEquals("https://firestream.to/playback/a/video.m3u8?md5=x",
            ExternalSourceResolver.resolveFireStreamPath(payload, "https://firestream.to/e/id?parent_ref="))
    }

    @Test fun fireStreamDoesNotGuessForOtherSchemelessValues() {
        for (value in listOf("aGVsbG8gd29ybGQ", "cdn.example/v.mp4", "//cdn.example/v.mp4", "https://c.example/v.mp4")) {
            assertNull(ExternalSourceResolver.resolveFireStreamPath(
                JSONObject().put("signedVideoUrl", value), "https://firestream.to/e/id"))
        }
    }
}
