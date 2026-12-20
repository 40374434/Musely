package com.emily.musely;

import android.media.AudioDeviceInfo;
import androidx.media3.common.AudioAttributes;
import androidx.media3.common.AuxEffectInfo;
import androidx.media3.common.Format;
import androidx.media3.common.PlaybackParameters;
import androidx.media3.common.util.Clock;
import androidx.media3.exoplayer.analytics.PlayerId;
import androidx.media3.exoplayer.audio.AudioOffloadSupport;
import androidx.media3.exoplayer.audio.AudioSink;
import java.nio.ByteBuffer;

/**
 * EXO 音画同步校准：包装 DefaultAudioSink，只偏移上报的音频位置。
 * delayMs > 0 = 音频延后（上报位置提前，画面相对提前）；
 * delayMs < 0 = 音频提前（上报位置延后，画面等声音，治声音比画面慢/蓝牙延迟）。
 * 静态字段供播放面板实时调整，无需重建播放器。
 */
public class AudioSyncSink implements AudioSink {
    public static volatile long delayMs = 0; // 生效延迟（自动补偿或手动，负=音频提前，见 SyncLogic）
    private final AudioSink delegate;

    public AudioSyncSink(AudioSink delegate) { this.delegate = delegate; }

    // 1.9.5 回滚 1.9.4 时钟单调钳制：钳住位置会让画面停顿后跳帧（卡）。
    // 只做固定提前偏移，时钟原样透传，性能优先。
    @Override public long getCurrentPositionUs(boolean sourceEnded) {
        long pos = delegate.getCurrentPositionUs(sourceEnded);
        return SyncLogic.exoReportedPositionUs(pos, delayMs, CURRENT_POSITION_NOT_SET);
    }
    @Override public void setListener(Listener listener) { delegate.setListener(listener); }
    @Override public void setPlayerId(PlayerId playerId) { delegate.setPlayerId(playerId); }
    @Override public void setClock(Clock clock) { delegate.setClock(clock); }
    @Override public boolean supportsFormat(Format format) { return delegate.supportsFormat(format); }
    @Override public int getFormatSupport(Format format) { return delegate.getFormatSupport(format); }
    @Override public AudioOffloadSupport getFormatOffloadSupport(Format format) {
        return delegate.getFormatOffloadSupport(format);
    }
    @Override public void configure(Format inputFormat, int specifiedBufferSize, int[] outputChannels)
            throws ConfigurationException {
        delegate.configure(inputFormat, specifiedBufferSize, outputChannels);
    }
    @Override public void play() { delegate.play(); }
    @Override public void handleDiscontinuity() { delegate.handleDiscontinuity(); }
    @Override public boolean handleBuffer(ByteBuffer buffer, long presentationTimeUs, int encodedAccessUnitCount)
            throws InitializationException, WriteException {
        return delegate.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount);
    }
    @Override public void playToEndOfStream() throws WriteException { delegate.playToEndOfStream(); }
    @Override public boolean isEnded() { return delegate.isEnded(); }
    @Override public boolean hasPendingData() { return delegate.hasPendingData(); }
    @Override public void setPlaybackParameters(PlaybackParameters playbackParameters) {
        delegate.setPlaybackParameters(playbackParameters);
    }
    @Override public PlaybackParameters getPlaybackParameters() { return delegate.getPlaybackParameters(); }
    @Override public void setSkipSilenceEnabled(boolean skipSilenceEnabled) {
        delegate.setSkipSilenceEnabled(skipSilenceEnabled);
    }
    @Override public boolean getSkipSilenceEnabled() { return delegate.getSkipSilenceEnabled(); }
    @Override public void setAudioAttributes(AudioAttributes audioAttributes) {
        delegate.setAudioAttributes(audioAttributes);
    }
    @Override public AudioAttributes getAudioAttributes() { return delegate.getAudioAttributes(); }
    @Override public void setAudioSessionId(int audioSessionId) { delegate.setAudioSessionId(audioSessionId); }
    @Override public void setAuxEffectInfo(AuxEffectInfo auxEffectInfo) { delegate.setAuxEffectInfo(auxEffectInfo); }
    @Override public void setPreferredDevice(AudioDeviceInfo audioDeviceInfo) {
        delegate.setPreferredDevice(audioDeviceInfo);
    }
    @Override public void setOutputStreamOffsetUs(long outputStreamOffsetUs) {
        delegate.setOutputStreamOffsetUs(outputStreamOffsetUs);
    }
    @Override public void enableTunnelingV21() { delegate.enableTunnelingV21(); }
    @Override public void disableTunneling() { delegate.disableTunneling(); }
    @Override public void setOffloadMode(@OffloadMode int offloadMode) { delegate.setOffloadMode(offloadMode); }
    @Override public void setOffloadDelayPadding(int delayInFrames, int paddingInFrames) {
        delegate.setOffloadDelayPadding(delayInFrames, paddingInFrames);
    }
    @Override public void setVolume(float volume) { delegate.setVolume(volume); }
    @Override public void pause() { delegate.pause(); }
    @Override public void flush() { delegate.flush(); }
    @Override public void reset() { delegate.reset(); }
    @Override public void release() { delegate.release(); }
}

