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
        val isFireTv = context.packageManager.hasSystemFeature("amazon.hardware.fire_tv")
        return DtsHdAudioSink(sink, isFireTv) { alwaysDecodeDtsHd }
    }
}

/**
 * Media3 accepts DTS-HD passthrough even on a DTS-only output by falling back
 * to the lossy core. On Fire TV, decode the full track to PCM in that case.
 * Query the current output each time so an HDMI route change is respected.
 */
@OptIn(UnstableApi::class)
internal class DtsHdAudioSink(
    sink: AudioSink,
    private val isFireTv: Boolean,
    private val alwaysDecode: () -> Boolean,
) : ForwardingAudioSink(sink) {
    override fun supportsFormat(format: Format): Boolean =
        getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun getFormatSupport(format: Format): Int {
        val support = super.getFormatSupport(format)
        if (support != AudioSink.SINK_FORMAT_UNSUPPORTED &&
            format.sampleMimeType == MimeTypes.AUDIO_DTS_HD &&
            format.cryptoType == C.CRYPTO_TYPE_NONE &&
            (alwaysDecode() || (isFireTv && audioCapabilities?.supportsEncoding(C.ENCODING_DTS_HD) != true)) &&
            FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_DTS_HD)
        ) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return support
    }
}
