package com.videoroom.app

import androidx.media3.common.MimeTypes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression cover for the gap that let DTS slip through: the audio-name mapping and the "unsupported" wording had
 * no tests at all, so every DTS mime fell through to the raw `vnd.dts.*` fallback and the row showed a bare
 * "本机不支持".
 */
class AudioTrackNamingTest {
    @Test fun everyDtsVariantHasAReadableName() {
        assertEquals("DTS", audioCodecName(MimeTypes.AUDIO_DTS))
        assertEquals("DTS-HD", audioCodecName(MimeTypes.AUDIO_DTS_HD))
        assertEquals("DTS Express", audioCodecName(MimeTypes.AUDIO_DTS_EXPRESS))
        assertEquals("DTS:X", audioCodecName(MimeTypes.AUDIO_DTS_X))
    }

    @Test fun dolbyNamesAreUnaffected() {
        assertEquals("Dolby Digital (AC-3)", audioCodecName(MimeTypes.AUDIO_AC3))
        assertEquals("Dolby Digital Plus (E-AC-3)", audioCodecName(MimeTypes.AUDIO_E_AC3))
        assertEquals("Dolby Atmos (E-AC-3 JOC)", audioCodecName(MimeTypes.AUDIO_E_AC3_JOC))
        assertEquals("Dolby AC-4", audioCodecName(MimeTypes.AUDIO_AC4))
        assertEquals("Dolby TrueHD", audioCodecName(MimeTypes.AUDIO_TRUEHD))
    }

    @Test fun unknownAndMissingMimeDoNotRenderRawVendorStrings() {
        assertEquals("未知音频格式", audioCodecName(null))
        // "audio/eac3" is the real E-AC-3 mime, so it must resolve to the friendly name, not the raw tail.
        assertEquals("Dolby Digital Plus (E-AC-3)", audioCodecName("audio/eac3"))
        // A genuinely unknown codec falls back to the mime's subtype rather than showing nothing.
        assertEquals("x-unknown", audioCodecName("audio/x-unknown"))
        // A DTS mime must never fall back to the raw "vnd.dts" fragment.
        assertFalse(audioCodecName(MimeTypes.AUDIO_DTS).contains("vnd"))
        assertFalse(audioCodecName(MimeTypes.AUDIO_DTS_HD).contains("vnd"))
    }

    @Test fun dtsFamilyIsRecognisedForAdvice() {
        listOf(MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_DTS_HD, MimeTypes.AUDIO_DTS_EXPRESS, MimeTypes.AUDIO_DTS_X)
            .forEach { assertTrue("$it 应被识别为 DTS 系", isDtsMime(it)) }
        assertFalse(isDtsMime(MimeTypes.AUDIO_AC3))
        assertFalse(isDtsMime(MimeTypes.AUDIO_AAC))
        assertFalse(isDtsMime(null))
    }

    @Test fun inlineReasonStaysShortWhileAdviceNamesTheCodecAndNextStep() {
        val inline = unsupportedReason(MimeTypes.AUDIO_DTS_HD)
        assertTrue(inline.contains("DTS"))
        // The row suffix must stay glanceable; detailed guidance belongs to the tap feedback.
        assertTrue("行内原因过长：$inline", inline.length <= 16)

        val advice = unsupportedAdvice(MimeTypes.AUDIO_DTS_HD)
        assertTrue(advice.contains("DTS-HD"))
        // 内置 FFmpeg 已能解 dca；现在再失败只能是音轨本身有问题，文案不该再让用户换播放设备。
        assertTrue(advice.contains("内置解码器"))
        assertFalse("不应再宣称设备无法播放 DTS：$advice", advice.contains("设备没有 DTS 解码器"))
    }

    @Test fun nonDtsUnsupportedTrackGetsGenericWording() {
        assertTrue(unsupportedAdvice(MimeTypes.AUDIO_TRUEHD).contains("Dolby TrueHD"))
    }
}
