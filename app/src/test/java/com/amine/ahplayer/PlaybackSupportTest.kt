package com.amine.ahplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackSupportTest {

    @Test fun extensionlessProviderMediaIsAcceptedFromVideoFetchDestination() {
        assertEquals(true, PlaybackSupport.isLikelyMediaCandidate(
            accept = "*/*",
            destination = "video",
            visibleVideoElement = false,
            goFileDownload = false
        ))
    }

    @Test fun extensionlessVisibleVideoCdnUrlIsNotRejectedByItsMissingSuffix() {
        assertEquals(true, PlaybackSupport.isVisibleVideoUrl("https://cdn.example/signed/segment?id=123"))
        assertEquals(false, PlaybackSupport.isVisibleVideoUrl("http://cdn.example/signed/segment?id=123"))
        assertEquals(false, PlaybackSupport.isVisibleVideoUrl("https://localhost/signed/segment?id=123"))
    }

    @Test fun extensionlessMediaFromVisibleVideoElementIsAccepted() {
        assertEquals(true, PlaybackSupport.isLikelyMediaCandidate(
            accept = "*/*",
            destination = "",
            visibleVideoElement = true,
            goFileDownload = false
        ))
    }

    @Test fun unrelatedExtensionlessSubrequestsAreRejected() {
        assertEquals(false, PlaybackSupport.isLikelyMediaCandidate(
            accept = "*/*",
            destination = "empty",
            visibleVideoElement = false,
            goFileDownload = false
        ))
    }

    @Test fun goFileWebsiteTokenMatchesSha256InputContract() {
        val token = PlaybackSupport.generateGoFileWebsiteToken(
            accountToken = "account-token",
            timeWindow = 12345L,
            userAgent = "Mozilla/5.0 (Test)",
            language = "en-US",
            salt = "12af056dacea0b"
        )
        assertEquals(
            "ccea7b547320f6b211278a8ae217a48dc59cc144ed2bb68e74ce1629566faebb",
            token
        )
    }

    @Test fun extensionlessOctetStreamOnRedirectedCdnIsTreatedAsMedia() {
        assertEquals(true, PlaybackSupport.isMediaResponse("application/octet-stream", "cdn.example", "streamwish.example"))
        assertEquals(false, PlaybackSupport.isMediaResponse("application/octet-stream", "streamwish.example", "streamwish.example"))
        assertEquals(true, PlaybackSupport.isMediaResponse("video/mp4", "streamwish.example", "streamwish.example"))
        assertEquals(false, PlaybackSupport.isMediaResponse("text/html", "cdn.example", "streamwish.example"))
    }

    @Test fun resolvedHeadersReplaceIntentHeadersIgnoringCase() {
        val merged = PlaybackSupport.mergeHeaders(mapOf("referer" to "https://app.example/", "X-Keep" to "1"), mapOf("Referer" to "https://player.example/"))
        assertEquals(mapOf("X-Keep" to "1", "Referer" to "https://player.example/"), merged)
    }
    @Test fun directSourcesKeepTheirHeaders() {
        val base = mapOf("User-Agent" to "ua", "Referer" to "https://app.example/")
        assertEquals(base, PlaybackSupport.mergeHeaders(base, emptyMap()))
    }
    @Test fun capturedBrowserHeadersAreForwardedWithoutRange() {
        val headers = PlaybackSupport.mediaHeaders(mapOf("referer" to "https://frame.example/", "Range" to "bytes=0-", "User-Agent" to "wv"), "fallback", "https://page.example", "a=1")
        assertEquals(mapOf(
            "referer" to "https://frame.example/",
            "User-Agent" to "wv",
            "Origin" to "https://page.example",
            "Cookie" to "a=1"
        ), headers)
    }
    @Test fun providerAuthorizationAndCookiesArePreservedButBrowserOnlyHeadersAreDropped() {
        val headers = PlaybackSupport.mediaHeaders(
            mapOf(
                "Authorization" to "Bearer signed-token",
                "Cookie" to "session=abc",
                "X-Requested-With" to "XMLHttpRequest",
                "Sec-Fetch-Site" to "cross-site",
                "Host" to "cdn.example",
                "Range" to "bytes=0-"
            ),
            "fallback",
            "https://page.example",
            "stale=old"
        )
        assertEquals("Bearer signed-token", headers["Authorization"])
        assertEquals("session=abc", headers["Cookie"])
        assertEquals("XMLHttpRequest", headers["X-Requested-With"])
        assertNull(headers["Sec-Fetch-Site"])
        assertNull(headers["Host"])
        assertNull(headers["Range"])
    }
    @Test fun fallbackRefererAndOriginDescribeTheFinalPage() {
        val headers = PlaybackSupport.mediaHeaders(null, "ua", "https://mirror.example", "")
        assertEquals("https://mirror.example/", headers["Referer"])
        assertEquals("https://mirror.example", headers["Origin"])
        assertEquals("ua", headers["User-Agent"])
        assertNull(headers["Cookie"])
    }
    @Test fun hlsWinsOverEarlierMp4AndUnknownUrls() {
        val selected = PlaybackSupport.selectMediaCandidate(listOf("blob:https://page.example/1", "https://ads.example/clip", "https://ads.example/preview.mp4", "https://cdn.example/master.m3u8?t=1"))
        assertEquals("https://cdn.example/master.m3u8?t=1", selected)
    }
    @Test fun unusableCandidatesAreIgnored() {
        assertNull(PlaybackSupport.selectMediaCandidate(listOf("blob:x", "http://cdn.example/a.m3u8", "https://localhost/a.m3u8")))
    }
    @Test fun streamTapeSubstringChainBuildsSignedMediaUrl() {
        val html = """<script>document.getElementById('robotlink').innerHTML = '//streamtape.com/get_video?id=abc' + ('xyztoken=123').substring(2).substring(1);</script>"""
        assertEquals(
            "https://streamtape.com/get_video?id=abctoken=123&stream=1",
            PlaybackSupport.buildStreamTapeMediaUrl(html, "https://streamtape.com")
        )
    }
    @Test fun streamTapePrefersRobotLinkOverDecoyBotLink() {
        val html = """<script>
            document.getElementById('botlink').innerHTML = '//streamtape.com/get_video?id=wrong' + ('xxxx').substring(4);
            document.getElementById('robotlink').innerHTML = '//streamtape.com/get_video?id=right' + ('xxxTOKEN').substring(3);
        </script>"""
        assertEquals(
            "https://streamtape.com/get_video?id=rightTOKEN&stream=1",
            PlaybackSupport.buildStreamTapeMediaUrl(html, "https://streamtape.com")
        )
    }
    @Test fun failureDescriptionHidesPathAndToken() {
        assertEquals("ERROR_CODE_IO_BAD_HTTP_STATUS • HTTP 403 • cdn.example", PlaybackSupport.describeFailure("ERROR_CODE_IO_BAD_HTTP_STATUS", 403, "https://cdn.example/secret/a.m3u8?token=abc"))
    }
}
