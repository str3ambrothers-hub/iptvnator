package org.tvshell.iptvnator.flavor;

import android.content.Context;
import android.os.Handler;

import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.ChannelMixingAudioProcessor;
import androidx.media3.common.audio.ChannelMixingMatrix;
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer;
import androidx.media3.decoder.ffmpeg.FfmpegLibrary;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;

import java.util.ArrayList;

/**
 * Media3's renderers plus FFmpeg's sound decoders (module :ffmpeg, LGPL build) for Dolby and DTS. The device's own
 * way (its decoder, or a TV or soundbar that takes Dolby) stays first, so surround sound is kept; ours is used when
 * that cannot play the track, or first when {@code ownFirst}. Our decoders have an output of their own that mixes to
 * stereo, which every TV and soundbar plays.
 */
final class SoundDecoders extends DefaultRenderersFactory {
    private final boolean ownFirst;

    SoundDecoders(Context context, boolean ownFirst) {
        super(context);
        this.ownFirst = ownFirst;
    }

    static boolean supports(String mime) {
        try {
            return mime != null && FfmpegLibrary.isAvailable() && FfmpegLibrary.supportsFormat(mime);
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void buildAudioRenderers(Context context, int extensionRendererMode, MediaCodecSelector selector,
            boolean enableDecoderFallback, AudioSink sink, Handler handler, AudioRendererEventListener listener,
            ArrayList<Renderer> out) {
        int first = out.size();
        super.buildAudioRenderers(context, extensionRendererMode, selector, enableDecoderFallback, sink, handler, listener, out);
        AudioSink stereo = new DefaultAudioSink.Builder(context)
            .setAudioProcessors(new AudioProcessor[] {stereoMix()})
            .build();
        out.add(ownFirst ? first : out.size(), new FfmpegAudioRenderer(handler, listener, stereo));
    }

    /** Every channel count FFmpeg gives, mixed to two. The voices (centre) come through clearly; the bass channel is left out. */
    static ChannelMixingAudioProcessor stereoMix() {
        ChannelMixingAudioProcessor mix = new ChannelMixingAudioProcessor();
        mix.putChannelMixingMatrix(matrix(new float[][] {{1, 1}}));
        mix.putChannelMixingMatrix(matrix(new float[][] {{1, 0}, {0, 1}}));
        float[] left = {.55f, 0}, right = {0, .55f}, centre = {.45f, .45f}, bass = {0, 0}, backLeft = {.3f, 0}, backRight = {0, .3f};
        float[] back = {.2f, .2f}, sideLeft = {.2f, 0}, sideRight = {0, .2f};
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre}));
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre, back}));
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre, backLeft, backRight}));
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre, bass, backLeft, backRight}));
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre, bass, back, sideLeft, sideRight}));
        mix.putChannelMixingMatrix(matrix(new float[][] {left, right, centre, bass, sideLeft, sideRight, sideLeft, sideRight}));
        return mix;
    }

    private static ChannelMixingMatrix matrix(float[][] parts) {
        float[] flat = new float[parts.length * 2];
        for (int i = 0; i < parts.length; i++) {
            flat[2 * i] = parts[i][0];
            flat[2 * i + 1] = parts[i][1];
        }
        return new ChannelMixingMatrix(parts.length, 2, flat);
    }
}
