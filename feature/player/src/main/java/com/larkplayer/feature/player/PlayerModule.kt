package com.larkplayer.feature.player

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object PlayerModule {
    /** Shared with the equalizer UI so preset changes reach the audio sink. */
    @Provides
    @Singleton
    fun provideEqualizerProcessor(): EqualizerAudioProcessor = EqualizerAudioProcessor()

    @Provides
    @Singleton
    fun provideExoPlayer(
        @ApplicationContext context: Context,
        equalizer: EqualizerAudioProcessor,
    ): ExoPlayer =
        ExoPlayer.Builder(context, SpectrumRenderersFactory(context, equalizer))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setSeekBackIncrementMs(5_000)
            .setSeekForwardIncrementMs(5_000)
            .build()

    /** Installs a PCM tap so the visualizer can read real audio with no permission. */
    private class SpectrumRenderersFactory(
        context: Context,
        private val equalizer: EqualizerAudioProcessor,
    ) : DefaultRenderersFactory(context) {
        override fun buildAudioSink(
            context: Context,
            enableFloatOutput: Boolean,
            enableAudioTrackPlaybackParams: Boolean,
        ): AudioSink = DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            // Equalizer last so the visualizer keeps reading the original mix.
            .setAudioProcessors(arrayOf(PcmSpectrumProcessor(), equalizer))
            .build()
    }
}
