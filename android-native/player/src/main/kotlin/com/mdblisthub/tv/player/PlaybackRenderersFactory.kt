package com.mdblisthub.tv.player

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink

@OptIn(UnstableApi::class)
internal class PlaybackRenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    // Set before opening a title, read on ExoPlayer's playback thread.
    @Volatile
    var alwaysDecodeDtsHd = false

    init {
        setEnableDecoderFallback(true)
        // Keep hardware decoding and supported HDMI passthrough ahead of FFmpeg.
        setExtensionRendererMode(EXTENSION_RENDERER_MODE_ON)
    }

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioOutputPlaybackParameters: Boolean,
    ): AudioSink? {
        val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParameters)
            ?: return null
        return DtsHdAudioSink(sink) { alwaysDecodeDtsHd }
    }
}

/**
 * Some HDMI chains advertise DTS-HD and then stay silent, which the app cannot
 * detect. With the user's "always convert" setting on, report DTS-HD as
 * unsupported so the track is decoded to PCM instead of passed through.
 * Otherwise, and for every other format, keep Media3's default.
 */
@OptIn(UnstableApi::class)
internal class DtsHdAudioSink(
    sink: AudioSink,
    private val alwaysDecode: () -> Boolean,
) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int {
        val support = super.getFormatSupport(format)
        if (support != AudioSink.SINK_FORMAT_UNSUPPORTED &&
            format.sampleMimeType == MimeTypes.AUDIO_DTS_HD &&
            format.cryptoType == C.CRYPTO_TYPE_NONE &&
            alwaysDecode() &&
            FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_DTS_HD)
        ) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return support
    }
}
