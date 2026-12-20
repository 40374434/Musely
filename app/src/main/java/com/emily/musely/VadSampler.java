package com.emily.musely;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import java.nio.ByteBuffer;
import java.util.Map;

/**
 * VAD 音频采样：MediaExtractor + MediaCodec 解码音轨为 PCM，
 * 按 100ms 计算 RMS 能量包络。只采样前 maxMs，后台线程调用；
 * 解码失败（编码不支持/容器不认）抛异常，调用方明说不套用。
 * 不走播放管线，不影响正在播放的音画同步。
 */
public final class VadSampler {
    private VadSampler() {}

    public static float[] sampleEnergy(String url, Map<String, String> headers, long maxMs) throws Exception {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            if (headers != null && !headers.isEmpty()) ex.setDataSource(url, headers);
            else ex.setDataSource(url);
            int track = -1;
            MediaFormat format = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; format = f; break; }
            }
            if (track < 0 || format == null) throw new Exception("未找到音轨");
            ex.selectTrack(track);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : 48000;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 2;
            codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            codec.configure(format, null, null, 0);
            codec.start();
            int frames = (int) (maxMs / VadLogic.STEP_MS);
            float[] energy = new float[frames];
            long[] sums = new long[frames];
            long[] counts = new long[frames];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            long deadline = System.currentTimeMillis() + 180_000;
            while (!outputDone && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(10_000);
                    if (inIdx >= 0) {
                        ByteBuffer in = codec.getInputBuffer(inIdx);
                        int size = in == null ? -1 : ex.readSampleData(in, 0);
                        long pts = ex.getSampleTime();
                        if (size < 0 || pts > maxMs * 1000L) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, pts, 0);
                            ex.advance();
                        }
                    }
                }
                int outIdx = codec.dequeueOutputBuffer(info, 10_000);
                if (outIdx >= 0) {
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    if (out != null && info.size > 0) {
                        out.position(info.offset);
                        out.limit(info.offset + info.size);
                        // PCM16 小端，逐采样累加平方到对应 100ms 帧
                        long frameMs = info.presentationTimeUs / 1000;
                        int samplesPerFrame = Math.max(1, sampleRate * channels / 10);
                        int idx = 0;
                        while (out.remaining() >= 2) {
                            int v = out.getShort();
                            int f = (int) ((frameMs + (long) idx * 100 / samplesPerFrame) / VadLogic.STEP_MS);
                            if (f >= 0 && f < frames) { sums[f] += (long) v * v; counts[f]++; }
                            idx++;
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true;
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = codec.getOutputFormat();
                    if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                        sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                        channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                }
            }
            int last = 0;
            for (int i = 0; i < frames; i++) {
                if (counts[i] > 0) {
                    energy[i] = (float) Math.sqrt((double) sums[i] / counts[i]) / 32768f;
                    last = i;
                }
            }
            if (last < 100) throw new Exception("音频采样太短");
            float[] trimmed = new float[last + 1];
            System.arraycopy(energy, 0, trimmed, 0, last + 1);
            return trimmed;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            ex.release();
        }
    }
}
