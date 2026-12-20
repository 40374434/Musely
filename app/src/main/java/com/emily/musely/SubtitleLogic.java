package com.emily.musely;

import java.util.Locale;

/** 字幕纯逻辑：图形字幕判定与内核路由。无 Android 依赖，可单测。 */
public final class SubtitleLogic {
    private SubtitleLogic() {}

    /** PGS/VobSub/DVB 等图形（位图）字幕：EXO 渲染不可靠，MPV 原生渲染。 */
    public static boolean isGraphicCodec(String codec) {
        if (codec == null) return false;
        String c = codec.toLowerCase(Locale.US).trim();
        return c.equals("pgssub") || c.equals("pgs") || c.contains("hdmv_pgs")
            || c.equals("dvdsub") || c.equals("dvbsub") || c.equals("xsub")
            || c.contains("vobsub") || c.equals("sup");
    }

    /** 服务器字幕流下载扩展名：按原编码取流，不强转 srt（外挂 ASS 转 srt 常被服务器拒/报错）。 */
    public static String streamExt(String codec) {
        if (codec == null) return "srt";
        String c = codec.toLowerCase(Locale.US).trim();
        if (c.contains("ass") || c.contains("ssa")) return "ass";
        if (c.contains("vtt")) return "vtt";
        return "srt";
    }

    /** EXO sidecar 只挂 srt/vtt：ASS sidecar 解析失败会拖垮整条播放链报错+自愈重建致卡，
     *  ASS 改走自绘下载解析；其余文本轨同理不进 sidecar。 */
    public static boolean exoSidecarOk(String codec) {
        if (codec == null) return false;
        String c = codec.toLowerCase(Locale.US).trim();
        return c.contains("srt") || c.contains("subrip") || c.contains("vtt") || c.contains("webvtt");
    }

    /** 缓存字幕（旧在线/AI）自动加载门槛：服务器已有文本字幕轨时绝不覆盖——
     *  缓存可能是别的版本/别的轨的译文，台词与时间轴都对不上（实测外挂对不上台词）。 */
    public static boolean shouldAutoLoadCachedSub(boolean hasServerTextSub) {
        return !hasServerTextSub;
    }

    /** 缓存字幕时间轴与片长吻合才可用：末条远超片长=别的版本，直接弃用。 */
    public static boolean cacheSpanFits(long lastCueEndMs, long durationMs) {
        if (durationMs <= 0 || lastCueEndMs <= 0) return true;
        return lastCueEndMs <= durationMs + 120000;
    }

    public static boolean isTextCodec(String codec) {
        if (codec == null) return false;
        String c = codec.toLowerCase(Locale.US).trim();
        return c.contains("srt") || c.contains("subrip") || c.contains("ass")
            || c.contains("ssa") || c.contains("mov_text") || c.contains("webvtt")
            || c.contains("vtt") || c.contains("ttml") || c.equals("text");
    }

    /**
     * 选中的是图形字幕且当前想用 EXO、MPV 可用、非转码、字幕未关、
     * 无外挂文本字幕接管时，本次播放自动切 MPV（不改用户设置）。
     */
    public static boolean shouldAutoMpvForGraphic(String codec, boolean isExternal,
            boolean mpvAvailable, int desiredKernel, boolean isTranscode,
            boolean subOff, boolean extSubActive) {
        return isGraphicCodec(codec) && !isExternal && mpvAvailable
            && desiredKernel == 0 && !isTranscode && !subOff && !extSubActive;
    }
}
