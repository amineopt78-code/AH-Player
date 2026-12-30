package com.amine.ahplayer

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

    @Test fun unrelatedHostsDoNotEnterProviderFallback() {
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://example.com/video.mp4"))
        assertFalse(ExternalSourceResolver.isStreamWishOrVidHidePage("https://gofile.io/d/abc"))
    }
}
