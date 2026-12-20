package com.emily.musely;

import java.util.Locale;

/**
 * 按片源查音画（1.9.15/1.9.16）：有的片正常有的不正常，差别在音轨。
 * 实测 TrueHD 正常、AC3 5.1 声音慢：多声道 AC3/EAC3 直连时本地
 * 解码+多声道 PCM 输出通路时钟异常，和 TrueHD/DTS 等软解音频同
 * 归 SOFT——改走服务器音频转 AAC + 视频直通（DirectStream remux），
 * 不靠全局偏移硬凑。立体声 AAC/AC3/MP3 等零偏移信原厂时钟（SAFE）。
 */
public class AudioSourceLogic {
    public static final int SAFE = 0, SOFT = 1;

    public static int classify(String codec, int channels) {
        String c = codec == null ? "" : codec.toLowerCase(Locale.US).trim();
        switch (c) {
            case "aac": case "mp3": case "mp2": case "aac_latm": case "opus":
                return SAFE;
            case "ac3": case "eac3":
                // 1.9.16 实测：AC3 5.1 慢、TrueHD 正常，多声道 AC3/EAC3 转 AAC
                return channels > 2 ? SOFT : SAFE;
            case "flac": case "vorbis":
                return channels > 2 ? SOFT : SAFE;
            case "truehd": case "mlp": case "dts": case "dca": case "alac":
            case "ape": case "wavpack": case "wma": case "wmav2":
                return SOFT;
            default:
                return c.startsWith("pcm") ? SOFT : SAFE;
        }
    }

    /** 校准记忆键：按编码+声道档分开，正常片的校准不污染软解片，反之亦然。 */
    public static String sig(String codec, int channels) {
        String c = codec == null || codec.isEmpty() ? "unknown"
            : codec.toLowerCase(Locale.US).trim();
        return c + (channels > 2 ? "-mc" : "-st");
    }

    public static String describe(String codec, int channels) {
        String c = codec == null || codec.isEmpty() ? "未知" : codec.toUpperCase(Locale.US);
        return c + (channels > 0 ? " " + channels + "ch" : "")
            + (classify(codec, channels) == SOFT ? "（软解音频）" : "（硬解音频）");
    }

    /** 从逗号分隔的 AudioCodec 声明里剔除软解编码，逼服务器只转音频。 */
    public static String stripSoftCodecs(String audioCodecs) {
        if (audioCodecs == null) return "";
        StringBuilder sb = new StringBuilder();
        for (String part : audioCodecs.split(",")) {
            String c = part.trim();
            if (c.isEmpty()) continue;
            // ac3/eac3 一并剔除（多声道实测慢）；flac/vorbis 立体声保留，
            // 多声道由 AllowAudioStreamCopy=false 兜底
            if (c.equalsIgnoreCase("ac3") || c.equalsIgnoreCase("eac3")) continue;
            if (classify(c, 2) == SOFT) continue;
            if (sb.length() > 0) sb.append(",");
            sb.append(c);
        }
        return sb.length() == 0 ? "aac,mp3" : sb.toString();
    }
}
