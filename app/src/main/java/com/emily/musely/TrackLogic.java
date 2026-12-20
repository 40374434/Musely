package com.emily.musely;

import java.util.Locale;

/**
 * side 音轨问题（1.9.17）：实测同片手机端列 3 条轨
 * （EAC3 5.1(side) 普通话 / EAC3 5.1(side) 粤语 / AAC stereo），
 * Musely 详情只列服务器元数据 2 条且都叫「中文 AC3 5.1(side) · 默认」，
 * 分不清普通话/粤语、编码还标错（Title 里 DDP = Dolby Digital Plus = EAC3）。
 * 全自研原则：轨道以文件实际解复用为准，不只信服务器元数据。安卓侧做法：
 * 认 Title 里的方言/DDP、默认轨只认第一个、立体声输出时优先实际
 * 枚举到的 AAC 立体声轨，绕开 5.1(side) 多声道慢通路。
 */
public class TrackLogic {
    /** Title 含 DDP/Dolby Digital Plus 时真实编码是 EAC3，服务器 Codec 可能误标 ac3。 */
    public static String normalizeCodec(String codec, String title, String displayTitle) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.US).trim();
        String t = ((title == null ? "" : title) + " " + (displayTitle == null ? "" : displayTitle))
            .toUpperCase(Locale.US);
        if (t.contains("DDP") || t.contains("DOLBY DIGITAL PLUS") || t.contains("EAC3")
                || t.contains("E-AC-3")) return "eac3";
        if (t.contains("TRUEHD") || t.contains("TRUE HD")) return "truehd";
        if (t.contains("DTS")) return "dts";
        return c;
    }
    /** 从 Title 提取方言/语言区分词，普通话与粤语同为中文必须靠它分。 */
    public static String dialect(String title, String displayTitle) {
        String t = (title == null ? "" : title) + " " + (displayTitle == null ? "" : displayTitle);
        for (String d : new String[]{"普通话", "粤语", "国语", "台语", "闽南语", "英语", "日语", "韩语"})
            if (t.contains(d)) return d;
        return "";
    }
    public static boolean isSideLayout(String channelLayout, String displayTitle) {
        String t = ((channelLayout == null ? "" : channelLayout) + " "
            + (displayTitle == null ? "" : displayTitle)).toLowerCase(Locale.US);
        return t.contains("(side)") || t.contains("5.1(side)") || t.contains("side");
    }
    /** 立体声输出 + 非直通 + 默认轨多声道 AC3/EAC3(side) + 有 AAC 立体声轨：优先 AAC。 */
    public static boolean preferAacStereo(String codec, int channels, String layoutOrTitle,
            boolean hasAacStereo, boolean stereoOutput, boolean passthrough) {
        if (!hasAacStereo || !stereoOutput || passthrough) return false;
        String c = normalizeCodec(codec, layoutOrTitle, "");
        return channels > 2 && (c.equals("ac3") || c.equals("eac3"));
    }
    public static boolean isAacStereo(String codec, int channels) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.US);
        return (c.equals("aac") || c.contains("mp4a")) && channels > 0 && channels <= 2;
    }
}
