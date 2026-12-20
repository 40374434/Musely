package com.emily.musely;

/**
 * 音画同步纯逻辑（1.9.28，可单测真编译运行）。
 *
 * 符号约定（两内核统一，delayMs）：
 *   delayMs &lt; 0 = 音频提前（治声音比画面慢）
 *   delayMs &gt; 0 = 音频延后（治声音比画面快）
 * MPV：--audio-delay 正值延后音频、负值延后视频（即音频相对提前），
 *      官方手册原文 "Positive values delay the audio, and negative
 *      values delay the video"，故 delayMs/1000 直接传。
 * EXO：AudioSink.getCurrentPositionUs 是视频渲染的主时钟。delayMs&lt;0 时
 *      上报位置减小，视频帧等音频时钟走完才出画，画面相对延后，
 *      等效音频提前；delayMs&gt;0 反之。故上报位置 = 原位置 + delayMs。
 */
public final class SyncLogic {
    private SyncLogic() {}

    public static final long MAX_DELAY_MS = 2000;
    /** 自动补偿上限：半秒量级系统延迟封顶 600ms，防探针异常值把声音提前过头。 */
    public static final long MAX_AUTO_ADVANCE_MS = 600;
    /**
     * 自动补偿死区：实测未上报延迟 ≤25ms 时不补偿（1.9.33 由 120
     * 降到 25）。1.9.28 的 120 死区被实测证伪：Emily MuMu 浮层
     * getLatency 127ms、探针缓冲 64ms、未上报 63ms，63<120 全部
     * 被死区吃掉，自动量=0 等于没补偿，声音照样慢。25ms 只滤
     * 探针噪声量级，未上报部分真补偿；真机电视除死区外行为不变。
     */
    public static final long AUTO_DEADBAND_MS = 25;

    public static long clampDelayMs(long ms) {
        return Math.max(-MAX_DELAY_MS, Math.min(MAX_DELAY_MS, ms));
    }

    /** MPV audio-delay 属性值（秒，负=音频提前）。 */
    public static String mpvAudioDelaySec(long delayMs) {
        return String.format(java.util.Locale.US, "%.3f", clampDelayMs(delayMs) / 1000.0);
    }

    /** EXO 上报音频位置（微秒）。notSet 为 AudioSink.CURRENT_POSITION_NOT_SET 原样透传。 */
    public static long exoReportedPositionUs(long posUs, long delayMs, long notSet) {
        if (posUs == notSet) return posUs;
        return Math.max(0, posUs + clampDelayMs(delayMs) * 1000L);
    }

    /**
     * 自动提前量（ms，正数=需把音频提前这么多）。
     * probeLatencyMs：AudioTrack.getLatency() 实测（隐藏 API，含 AudioTrack
     *   缓冲 + mixer + HAL 驱动延迟）；-1=测不到。
     * probeBufferMs：探针 AudioTrack 自身缓冲时长。getLatency 含缓冲部分，
     *   按 Amazon Fire TV 同步指南/ExoPlayer 做法先减掉，剩下的才是
     *   AudioTrack 之下（mixer/HAL/HDMI）的未上报延迟。
     * deviceExtraMs：按路由设备类型估算的链路额外延迟（蓝牙/ARC 等，
     *   见 AudioLatency.deviceExtraMs），与实测相加。
     * 测不到探针时只用设备估算（保守，不拍固定大数）。
     */
    public static long autoAdvanceMs(long probeLatencyMs, long probeBufferMs, long deviceExtraMs) {
        long measured = 0;
        if (probeLatencyMs >= 0)
            measured = Math.max(0, probeLatencyMs - Math.max(0, probeBufferMs));
        long total = measured + Math.max(0, deviceExtraMs);
        if (total <= AUTO_DEADBAND_MS) return 0;
        return Math.min(MAX_AUTO_ADVANCE_MS, total);
    }

    /** 生效延迟：手动校准（全局总量）优先，否则自动补偿提前。 */
    public static long effectiveDelayMs(boolean manualSet, long manualMs, long autoAdvanceMs) {
        if (manualSet) return clampDelayMs(manualMs);
        return clampDelayMs(-Math.max(0, autoAdvanceMs));
    }
}
