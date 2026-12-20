package com.emily.musely;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;

/**
 * 音频输出延迟补偿（1.9.4）。
 *
 * 同步模型移植自 KSPlayer（Lenna 所用内核，GPL-3.0，见随附 LICENSE 与
 * 设置→关于→开源许可证）：以音频为主时钟、信源时间戳为准，视频帧按
 * 音频时钟出画；音频输出链路（AudioTrack/HAL/HDMI/蓝牙）存在系统未
 * 完全上报的固定延迟时，把音频时钟按估算延迟提前补偿，画面等声音。
 * KSPlayer 源码：https://github.com/kingslay/KSPlayer （GPL-3.0）
 *
 * 1.9.28 起自动补偿以实测为准：probeDetailed() 测 AudioTrack
 * getLatency（减探针缓冲）+ 按路由设备类型估算（蓝牙/ARC 等），
 * 公式与死区/上限在 SyncLogic.autoAdvanceMs。用户手动校准（全局
 * 总量）优先，不再叠加自动补偿，避免重复计算。
 */
public final class AudioLatency {
    private AudioLatency() {}

    /** 基础提前量（ms）：电视喇叭/HDMI 直连的典型未上报延迟。 */
    public static final long DEFAULT_ADVANCE_MS = 200; // 1.9.14：400 实测无效回落，见 Settings.audioDelayMs

    /**
     * 按输出设备估算的额外延迟（ms，正数=声音更晚到，需多提前）。
     * 只看当前已连接的输出设备里延迟最大的那类链路；拿不到信息返回 0，
     * 只用基础提前量。估算值取保守档：蓝牙 A2DP/BLE 180、HDMI ARC/eARC 80、
     * HDMI 40、USB 30；电视喇叭/有线不额外加（已含在基础 300ms 里）。
     * 另加 HAL 缓冲估算：framesPerBuffer/sampleRate 超过 20ms 的部分计入，
     * 上限 60ms（模拟器/廉价电视 HAL 缓冲常偏大）。
     */
    public static long deviceExtraMs(Context c) {
        long extra = 0;
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return 0;
            // 优先看当前真正路由的输出设备（API 26+ 活跃播放配置），
            // 避免已配对未连接的蓝牙/ARC 设备误加补偿；拿不到再退回已连接列表。
            boolean routed = false;
            if (Build.VERSION.SDK_INT >= 26) {
                java.util.List<android.media.AudioPlaybackConfiguration> cfgs =
                    am.getActivePlaybackConfigurations();
                if (cfgs != null) {
                    for (android.media.AudioPlaybackConfiguration cfg : cfgs) {
                        AudioDeviceInfo d = cfg.getAudioDeviceInfo();
                        if (d != null) {
                            routed = true;
                            extra = Math.max(extra, extraForType(d.getType()));
                        }
                    }
                }
            }
            if (!routed) {
                AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (devices != null) {
                    for (AudioDeviceInfo d : devices) {
                        // 退回列表时只认 ARC/HDMI/USB（电视常见实际链路），
                        // 蓝牙未路由不加，避免配对过耳机就一直多提前。
                        long e = extraForType(d.getType());
                        if (e > 0 && e <= 80) extra = Math.max(extra, e);
                    }
                }
            }
            // HAL 输出缓冲：每缓冲帧数/采样率 = 单缓冲时长，正常约 5-10ms；
            // 超出 20ms 的部分大概率是未被时间戳完全补偿的排队延迟。
            String frames = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
            String rate = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE);
            if (frames != null && rate != null) {
                long f = Long.parseLong(frames.trim());
                long r = Long.parseLong(rate.trim());
                if (f > 0 && r > 0) {
                    long bufferMs = f * 1000L / r;
                    if (bufferMs > 20) extra += Math.min(60, bufferMs - 20);
                }
            }
        } catch (Throwable ignored) {
            // 估算失败不影响播放，只用基础提前量
        }
        return Math.min(extra, 300);
    }

    static long extraForType(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return 180;
            case AudioDeviceInfo.TYPE_HDMI_ARC:
                return 80;
            case AudioDeviceInfo.TYPE_HDMI:
                return 40;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return 30;
            default:
                // TYPE_HDMI_EARC(29+)/TYPE_BLE_HEADSET(26+) 等新类型用数值兜底，
                // 避免低 API 引用不存在的常量；minSdk 24 下常量本身是编译期整数，
                // 这里仍走数值比较保证旧系统不误判。
                if (type == 29) return 80;   // HDMI eARC
                if (type == 26 || type == 27) return 180; // BLE headset/speaker
                return 0;
        }
    }

    public static long autoDelayMs(Context c) {
        return -(DEFAULT_ADVANCE_MS + deviceExtraMs(c));
    }
    // 探针缓存：建 AudioTrack 有开销，信息浮层每秒刷新不能每帧探；60 秒内复用
    private static long[] probeCache = null;
    private static long probeCacheAtMs = 0;
    private static int probeCacheChannels = 0;

    /**
     * 实测输出延迟（1.9.28 自动补偿的测量依据）。
     * 返回 {getLatencyMs, probeBufferMs}，测不到 getLatencyMs=-1。
     * 探针按实际播放形态建：48kHz、s16、声道跟随设置（立体声/5.1），
     * 媒体 usage——与 MPV(s16)/EXO 实际 AudioTrack 同路，测的才是
     * 这条链路的延迟。getLatency 含探针缓冲，补偿公式里减掉
     * （SyncLogic.autoAdvanceMs，Amazon/ExoPlayer 同法）。
     */
    public static synchronized long[] probeDetailed(int channels) {
        long now = android.os.SystemClock.uptimeMillis();
        if (probeCache != null && probeCacheChannels == channels
                && now - probeCacheAtMs < 60000) return probeCache;
        long[] out = new long[]{-1, 0};
        android.media.AudioTrack at = null;
        try {
            int rate = 48000;
            int mask = channels >= 6
                ? android.media.AudioFormat.CHANNEL_OUT_5POINT1
                : android.media.AudioFormat.CHANNEL_OUT_STEREO;
            int min = android.media.AudioTrack.getMinBufferSize(rate, mask,
                android.media.AudioFormat.ENCODING_PCM_16BIT);
            if (min > 0) {
                at = new android.media.AudioTrack(
                    new android.media.AudioAttributes.Builder()
                        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build(),
                    new android.media.AudioFormat.Builder().setSampleRate(rate)
                        .setChannelMask(mask)
                        .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT).build(),
                    min, android.media.AudioTrack.MODE_STREAM, 0);
                try {
                    int frames = at.getBufferSizeInFrames();
                    if (frames > 0) out[1] = frames * 1000L / rate;
                } catch (Throwable ignored) {}
                java.lang.reflect.Method m = android.media.AudioTrack.class.getMethod("getLatency");
                Object v = m.invoke(at);
                if (v instanceof Number) out[0] = ((Number) v).longValue();
            }
        } catch (Throwable ignored) {
            out[0] = -1;
        } finally {
            if (at != null) try { at.release(); } catch (Throwable ignored) {}
        }
        probeCache = out; probeCacheAtMs = now; probeCacheChannels = channels;
        return out;
    }

    /** 反射探 AudioTrack.getLatency()（隐藏 API，拿不到返回 -1），诊断展示。 */
    public static long probeLatencyMs() { return probeDetailed(2)[0]; }

    /** 当前路由输出设备名（诊断展示：电视喇叭/HDMI/ARC/蓝牙…）。 */
    public static String routedDeviceLabel(Context c) {
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return "未知";
            if (Build.VERSION.SDK_INT >= 26) {
                java.util.List<android.media.AudioPlaybackConfiguration> cfgs =
                    am.getActivePlaybackConfigurations();
                if (cfgs != null) for (android.media.AudioPlaybackConfiguration cfg : cfgs) {
                    AudioDeviceInfo d = cfg.getAudioDeviceInfo();
                    if (d != null) return labelForType(d.getType());
                }
            }
            AudioDeviceInfo[] devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (devices != null) for (AudioDeviceInfo d : devices)
                if (extraForType(d.getType()) > 0) return labelForType(d.getType());
            return "电视/内置";
        } catch (Throwable t) { return "未知"; }
    }

    static String labelForType(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "蓝牙";
            case AudioDeviceInfo.TYPE_HDMI_ARC: return "HDMI ARC";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY: return "USB";
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "内置喇叭";
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET: return "有线耳机";
            default:
                if (type == 29) return "HDMI eARC";
                if (type == 26 || type == 27) return "蓝牙 BLE";
                return "输出" + type;
        }
    }

    /** 设备信息摘要（诊断/面板展示用，不含任何账号信息）。 */
    public static String describe(Context c) {
        StringBuilder sb = new StringBuilder();
        sb.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" Android ").append(Build.VERSION.RELEASE);
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                sb.append(" framesPerBuffer=")
                  .append(am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER))
                  .append(" sampleRate=")
                  .append(am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
                  .append(" deviceExtraMs=").append(deviceExtraMs(c));
            }
        } catch (Throwable ignored) {}
        return sb.toString();
    }
}
