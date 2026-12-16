package com.videoroom.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVideoFormatTest {
    @Test fun selectsKnownMatroskaAliasesAndDoesNotGuessFromDangerousMimeTypes() {
        listOf("video/x-matroska", "video/mkv", "application/x-matroska", "application/mkv", "video/matroska")
            .forEach { assertEquals(it, MATROSKA_MIME_TYPE, localVideoMimeType("movie.mkv", it)) }
        assertEquals(MATROSKA_MIME_TYPE, localVideoMimeType("movie.mkv", "application/octet-stream"))
        assertEquals(MP4_MIME_TYPE, localVideoMimeType("movie.mp4", null))
        assertNull(localVideoMimeType("movie.mkv", "text/html"))
        assertNull(localVideoMimeType("movie.txt", "application/octet-stream"))
        assertNull(localVideoMimeType("movie.avi", "video/avi"))
        assertTrue(isLocalVideoMimeType(MP4_MIME_TYPE))
        assertTrue(isLocalVideoMimeType(MATROSKA_MIME_TYPE))
        assertFalse(isLocalVideoMimeType("video/x-mpegURL"))
    }
}
