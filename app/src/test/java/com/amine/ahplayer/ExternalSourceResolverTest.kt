package com.amine.ahplayer


import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalSourceResolverTest {
    @Test fun streamWishMirrorDomainsAreRecognizedForTimeoutFallback() {
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://swhoi.com/e/abc"))
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://swdyu.com/e/abc"))
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://streamwish.to/e/abc"))
    }

    @Test fun vidhideMirrorDomainsAreRecognizedForTimeoutFallback() {
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://vidhide.com/v/abc"))
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://vidhidepro.net/v/abc"))
        assertTrue(ExternalSourceResolver.isStreamWishOrVidHidePage("https://vidhidehub.com/v/abc"))
    }

    @Test fun streamTapeFilenameShareUrlIsRecognized() {
        val url = "https://streamtape.com/v/q8xkxXwRdRfy23/Dragon_Ball_Super_Beerus_012_720p.mp4"
        assertTrue(ExternalSourceResolver.supports(url))
    }

    @Test fun goFileShareUsesApiBeforeBrowserFallback() {
        val url = "https://gofile.io/d/ZeoFWOtn"
        assertTrue(ExternalSourceResolver.isGoFileSharePage(url))
        assertTrue(ExternalSourceResolver.supports(url))
        assertFalse(ExternalSourceResolver.requiresBrowser(url))
    }

    @Test fun fireStreamSignedUrlCanBeFoundInNestedApiPayload() {
        val payload = mapOf("status" to "ok", "data" to mapOf("video" to mapOf("signedVideoUrl" to "https://cdn.example/video.mp4")))
        assertEquals("https://cdn.example/video.mp4", ExternalSourceResolver.extractSignedVideoUrl(payload))
    }

    @Test fun fireStreamUsesAvailableFallbackSignedUrlFields() {
        assertEquals("https://cdn.example/main.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(mapOf("signedVideoUrl" to "https://cdn.example/main.mp4", "signedVideoSdUrl" to "https://cdn.example/sd.mp4")))
        assertEquals("https://cdn.example/mp4.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(mapOf("signedVideoUrl" to "", "signedVideoMp4Url" to "https://cdn.example/mp4.mp4")))
        assertEquals("https://cdn.example/sd-mp4.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(mapOf("signedVideoSdMp4Url" to "https://cdn.example/sd-mp4.mp4")))
    }

    @Test fun fireStreamExtractsNestedAndSerializedSignedUrlValues() {
        assertEquals("https://cdn.example/nested.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(mapOf(
                "signedVideoUrl" to mapOf("url" to "https://cdn.example/nested.mp4")
            )))
        assertEquals("https://cdn.example/serialized.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(
                """{"signedVideoMp4Url":"{\"url\":\"https://cdn.example/serialized.mp4\"}"}"""
            ))
    }

    @Test fun fireStreamResolvesRelativeAndHostOnlySignedUrls() {
        assertEquals("https://firestream.to/media/episode.mp4?token=abc",
            ExternalSourceResolver.extractSignedVideoUrl(
                mapOf("signedVideoUrl" to "/media/episode.mp4?token=abc")
            ))
        assertEquals("https://cdn.example/video.mp4?sig=abc",
            ExternalSourceResolver.extractSignedVideoUrl(
                mapOf("signedVideoUrl" to "cdn.example/video.mp4?sig=abc")
            ))
    }

    @Test fun fireStreamUpgradesHttpSignedUrlToHttps() {
        assertEquals("https://cdn.example/video.mp4?sig=abc",
            ExternalSourceResolver.extractSignedVideoUrl(
                mapOf("signedVideoUrl" to "http://cdn.example/video.mp4?sig=abc")
            ))
    }

    @Test fun fireStreamUsesHttpFallbackAfterUpgradingToHttpsAndRejectsBlankUrls() {
        assertEquals("https://cdn.example/video.mp4",
            ExternalSourceResolver.extractSignedVideoUrl(mapOf(
                "signedVideoUrl" to "", "signedVideoSdUrl" to "http://cdn.example/video.mp4")))
        assertEquals(null, ExternalSourceResolver.extractSignedVideoUrl(mapOf(
            "signedVideoUrl" to "", "signedVideoSdUrl" to "")))
    }

    @Test fun unrelatedHostsDoNotEnterProviderFallback() {
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://example.com/video.mp4"))
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://gofile.io/d/abc"))
    }
    @Test fun goFileSelectorAcceptsExtensionlessMimeAndRanksHighestQuality() {
        val selected = ExternalSourceResolver.selectGoFileVideo(listOf(
            ExternalSourceResolver.GoFileEntry("episode-720p.mp4", "https://store1.gofile.io/download/web/low", "video/mp4", "file"),
            ExternalSourceResolver.GoFileEntry("episode-1080p.mp4", "https://store2.gofile.io/download/web/high", "video/mp4", "file"),
            ExternalSourceResolver.GoFileEntry("episode-final", "https://store3.gofile.io/download/web/final", "video/mp4", "file")
        ))
        assertEquals("https://store2.gofile.io/download/web/high", selected?.link)
    }

    @Test fun goFileSelectorRejectsFoldersNonVideoFilesAndUntrustedHosts() {
        val selected = ExternalSourceResolver.selectGoFileVideo(listOf(
            ExternalSourceResolver.GoFileEntry("folder.mp4", "https://store1.gofile.io/folder.mp4", "", "folder"),
            ExternalSourceResolver.GoFileEntry("notes.txt", "https://store1.gofile.io/notes.txt", "text/plain", "file"),
            ExternalSourceResolver.GoFileEntry("episode.mp4", "https://evil.example/episode.mp4", "video/mp4", "file")
        ))
        assertEquals(null, selected)
    }

}
