package com.amine.ahplayer

import org.json.JSONObject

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
                """{"signedVideoMp4Url":"{\\"url\\":\\"https://cdn.example/serialized.mp4\\"}"}"""
            ))
    }

    @Test fun fireStreamRejectsNonHttpsAndBlankFallbackUrls() {
        assertEquals(null, ExternalSourceResolver.extractSignedVideoUrl(mapOf(
            "signedVideoUrl" to "", "signedVideoSdUrl" to "http://cdn.example/video.mp4")))
    }

    @Test fun unrelatedHostsDoNotEnterProviderFallback() {
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://example.com/video.mp4"))
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://gofile.io/d/abc"))
    }
    @Test fun goFileCollectorFindsNestedExtensionlessVideosAndRanksQuality() {
        val files = mutableListOf<Pair<String, String>>()
        val children = JSONObject(
            """{"folder":{"type":"folder","children":{"nested":{"type":"folder","children":{"low":{"type":"file","name":"episode-720p.mp4","link":"https://store1.gofile.io/download/web/low"},"high":{"type":"file","name":"episode-1080p.mp4","link":"https://store2.gofile.io/download/web/high"}}}},"extensionless":{"type":"file","name":"episode-final","mimetype":"video/mp4","link":"https://store3.gofile.io/download/web/final"}}"""
        )
        ExternalSourceResolver.collectGoFileLinks(children, files, 0)
        assertEquals(3, files.size)
        assertTrue(files.any { it.first == "episode-final" })
        assertEquals("https://store2.gofile.io/download/web/high", files.maxByOrNull {
            Regex("""(\\d{3,4})p""", RegexOption.IGNORE_CASE).find(it.first)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        }?.second)
    }

    @Test fun goFileCollectorRejectsFoldersNonVideoFilesAndUntrustedHosts() {
        val files = mutableListOf<Pair<String, String>>()
        val children = JSONObject(
            """{"folder":{"type":"folder","name":"folder.mp4","link":"https://store1.gofile.io/folder.mp4"},"text":{"type":"file","name":"notes.txt","link":"https://store1.gofile.io/notes.txt"},"bad":{"type":"file","name":"episode.mp4","link":"https://evil.example/episode.mp4"}}"""
        )
        ExternalSourceResolver.collectGoFileLinks(children, files, 0)
        assertTrue(files.isEmpty())
    }

}
