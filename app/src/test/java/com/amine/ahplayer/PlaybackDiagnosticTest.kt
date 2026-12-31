package com.amine.ahplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDiagnosticTest {
    @Test fun onlyGoFileAndFireStreamAreDiagnosed() {
        assertTrue(PlaybackDiagnostic.applies("https://gofile.io/d/a", "https://cdn.example/v"))
        assertTrue(PlaybackDiagnostic.applies("https://firestream.to/d/a", "https://firefreestream.space/v"))
        assertFalse(PlaybackDiagnostic.applies("https://streamtape.com/v/a", "https://cdn.example/v"))
    }

    @Test fun shortUrlHidesQueryAndDirectories() {
        assertEquals("cdn.example/…/v.mp4", PlaybackDiagnostic.shortUrl("https://cdn.example/secret/v.mp4?token=x"))
    }
}
