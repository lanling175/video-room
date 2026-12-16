package com.videoroom.core

import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SubtitleFileTest {
    @Test fun decodesUtf8AndUtf16WithBomAndNormalizesLineEndings() {
        val text = "1\r\n00:00:01,000 --> 00:00:03,000\r\n字幕测试\r\n"
        val expected = text.replace("\r\n", "\n")
        val utf8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        assertEquals(SubtitleText(SubtitleKind.SRT, expected, "UTF-8"), decodeSubtitle("video.SRT", null, utf8))
        assertEquals(SubtitleText(SubtitleKind.SRT, expected, "UTF-16LE"), decodeSubtitle("video.srt", null, utf16))
    }

    @Test fun decodesGb18030AndRecognizesTextSubtitleTypes() {
        val text = "WEBVTT\n\n00:00:01.000 --> 00:00:03.000\n中文字幕\n"
        val bytes = text.toByteArray(Charset.forName("GB18030"))
        assertEquals(SubtitleText(SubtitleKind.VTT, text, "GB18030"), decodeSubtitle("caption", "text/vtt", bytes))
        assertEquals(SubtitleKind.SSA, decodeSubtitle("caption.ass", "application/octet-stream", "[Events]\n".toByteArray()).kind)
        assertEquals(SubtitleKind.SSA, decodeSubtitle("caption.ssa", null, "[Events]\n".toByteArray()).kind)
        assertThrows(IllegalArgumentException::class.java) { decodeSubtitle("page.html", "text/html", "<h1>x</h1>".toByteArray()) }
        assertThrows(IllegalArgumentException::class.java) { decodeSubtitle("file.srt", null, byteArrayOf(0, 1)) }
    }

    @Test fun readsAllPackagedSubtitleFixtures() {
        fun load(name: String): SubtitleText = requireNotNull(javaClass.getResourceAsStream("/fixtures/$name")).use {
            decodeSubtitle(name, null, readSubtitleBytes(it))
        }
        val utf8 = load("zh-utf8.srt")
        assertEquals(SubtitleKind.SRT, utf8.kind)
        assertEquals("UTF-8", utf8.encoding)
        assertEquals(true, utf8.text.contains("外置字幕只在本机显示"))
        assertEquals(utf8.copy(encoding = "GB18030"), load("zh-gb18030.srt"))
        assertEquals(utf8.copy(encoding = "UTF-16LE"), load("zh-utf16le.srt"))
        assertEquals(SubtitleKind.VTT, load("en.vtt").kind)
        assertEquals(SubtitleKind.SSA, load("zh.ass").kind)
    }

    @Test fun boundsStreamReadsEvenWithoutAnAdvertisedLength() {
        val sample = byteArrayOf(1, 2, 3)
        assertArrayEquals(sample, ByteArrayInputStream(sample).use(::readSubtitleBytes))
        assertEquals(MAX_SUBTITLE_BYTES, ByteArrayInputStream(ByteArray(MAX_SUBTITLE_BYTES)).use(::readSubtitleBytes).size)
        assertThrows(IllegalArgumentException::class.java) {
            ByteArrayInputStream(ByteArray(MAX_SUBTITLE_BYTES + 1)).use(::readSubtitleBytes)
        }
    }

    @Test fun looksUpOverlappingCuesAndSeeksBackwardWithEndExclusiveTimes() {
        val timeline = SubtitleTimeline(listOf(
            SubtitleSpan(1_000_000, 1_500_000, listOf("甲")),
            SubtitleSpan(1_500_000, 1_000_000, listOf("乙")),
            SubtitleSpan(2_500_000, 500_000, listOf("丙")),
        ))
        assertEquals(emptyList<String>(), timeline.cuesAt(999_999))
        assertEquals(listOf("甲", "乙"), timeline.cuesAt(1_500_000))
        assertEquals(listOf("丙"), timeline.cuesAt(2_500_000))
        assertEquals(emptyList<String>(), timeline.cuesAt(3_000_000))
        assertEquals(listOf("甲"), timeline.cuesAt(1_000_000))
        assertThrows(IllegalArgumentException::class.java) { SubtitleTimeline(listOf(SubtitleSpan(0, 0, listOf("bad")))) }
        assertThrows(IllegalArgumentException::class.java) {
            SubtitleTimeline(List(65) { SubtitleSpan(0, 1_000_000, listOf(it)) })
        }
    }

    @Test fun clampsDelayAndDoesNotShowCuesBeforeTheirOffset() {
        assertEquals(500_000L, subtitlePositionUs(1_000, 500))
        assertEquals(1_500_000L, subtitlePositionUs(1_000, -500))
        assertEquals(-29_000_000L, subtitlePositionUs(1_000, Long.MAX_VALUE))
        val timeline = SubtitleTimeline(listOf(SubtitleSpan(0, 1_000_000, listOf("开头"))))
        assertEquals(emptyList<String>(), timeline.cuesAt(subtitlePositionUs(0, 500)))
        assertEquals(listOf("开头"), timeline.cuesAt(subtitlePositionUs(500, 500)))
    }
}
