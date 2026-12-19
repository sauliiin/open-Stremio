package com.mdblisthub.tv.player

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DtsHdAudioSinkTest {
    private val dtsHd = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_DTS_HD)
        .setChannelCount(6)
        .setSampleRate(48_000)
        .build()

    // Context-free builder lets the test supply HDMI capabilities independently
    // of the emulator's actual audio output.
    @Suppress("DEPRECATION")
    private fun output(vararg encodings: Int) = DefaultAudioSink.Builder()
        .setAudioCapabilities(AudioCapabilities(encodings, 8))
        .build()

    @Test
    fun dtsOnlyOutputUsesDecoderForHdButKeepsRegularDts() {
        val output = output(C.ENCODING_PCM_16BIT, C.ENCODING_DTS)
        assertTrue(output.supportsFormat(dtsHd)) // Media3 would send the core.
        val sink = DtsHdAudioSink(output, isFireTv = true) { false }
        assertFalse(sink.supportsFormat(dtsHd))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, sink.getFormatSupport(dtsHd))
        assertTrue(sink.supportsFormat(dtsHd.buildUpon().setSampleMimeType(MimeTypes.AUDIO_DTS).build()))
        val renderer = FfmpegAudioRenderer(null, null, sink)
        assertEquals(
            C.FORMAT_HANDLED,
            RendererCapabilities.getFormatSupport(renderer.capabilities.supportsFormat(dtsHd)),
        )
    }

    @Test
    fun preferenceOverridesHdPassthroughOnlyForDtsHd() {
        val output = output(C.ENCODING_PCM_16BIT, C.ENCODING_DTS, C.ENCODING_DTS_HD, C.ENCODING_AC3)
        var alwaysDecode = false
        val sink = DtsHdAudioSink(output, isFireTv = true) { alwaysDecode }
        assertTrue(sink.supportsFormat(dtsHd))
        alwaysDecode = true
        assertFalse(sink.supportsFormat(dtsHd))
        assertTrue(sink.supportsFormat(dtsHd.buildUpon().setSampleMimeType(MimeTypes.AUDIO_DTS).build()))
        assertTrue(sink.supportsFormat(dtsHd.buildUpon().setSampleMimeType(MimeTypes.AUDIO_AC3).build()))
        alwaysDecode = false
        assertTrue(sink.supportsFormat(dtsHd))
    }

    @Test
    fun otherDevicesKeepTheDefaultUnlessEnabled() {
        val output = output(C.ENCODING_PCM_16BIT, C.ENCODING_DTS)
        assertTrue(DtsHdAudioSink(output, isFireTv = false) { false }.supportsFormat(dtsHd))
        assertFalse(DtsHdAudioSink(output, isFireTv = false) { true }.supportsFormat(dtsHd))
    }

    @Test
    fun pcmOnlyOutputAcceptsDecodedAudio() {
        val sink = DtsHdAudioSink(output(C.ENCODING_PCM_16BIT), isFireTv = true) { false }
        assertFalse(sink.supportsFormat(dtsHd))
        assertTrue(
            sink.supportsFormat(
                dtsHd.buildUpon().setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(C.ENCODING_PCM_16BIT).build(),
            ),
        )
    }
}
