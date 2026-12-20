package com.emily.musely;

import java.util.Locale;

/**
 * 杜比视界纯逻辑（无 Android 依赖，可单测真编译运行）。
 *
 * 事实边界（不假装全支持）：
 * - P7 是双层（BL 基础层 + EL 增强层 + RPU），UHD 蓝光原盘形态。BL 本身是
 *   HDR10 兼容的 10bit HEVC（bl_signal_compatibility_id=6），EL/RPU 是 HEVC
 *   NAL 62/63，普通 HEVC 解码器会跳过——所以「丢 EL 播 BL」得到的是真 HDR10，
 *   不是 SDR，也不是完整杜比视界：FEL 的 12bit 细节与动态元数据不叠加。
 *   真正的 P7→P8.1 转换（dovi_tool 那种改 RPU）是离线重封装，播放器实时做不了，
 *   本文件不声称做到了。
 * - Media3 1.5 的 getAlternativeCodecMimeType 只对 P4/P8 回退 HEVC 解码器，
 *   不含 P7（已查 1.5.0 AAR 字节码：profile 16/256 才回退，128 不回退）。
 *   所以 EXO 播 P7 必须由我们自己的 MediaCodecSelector 把 video/dolby-vision
 *   的解码器列表换成 HEVC 列表（渲染器按 codecInfo.codecMimeType 配置
 *   MediaFormat，于是以 video/hevc 打开同一码流，EL/RPU NAL 被跳过）。
 * - MPV vo=gpu-next（libplacebo）能做 DV 的 reshaping/MMR（P5 的 IPTPQc2
 *   也靠它纠色，vo=gpu 播 P5 会绿/紫）；但 P7 的 EL 叠加（NLQ/FEL summation）
 *   是 mpv 0.42 才加的，本机 libmpv 1.1.0 不保证有——P7 在 MPV 下同样按
 *   「BL + RPU（若 RPU 能到达 libplacebo）」理解，不承诺 EL 叠加。
 *   硬解 mediacodec-copy 时 RPU 是否保留取决于 FFmpeg/驱动，不保证；
 *   软解（stage>=1）RPU 由 libavcodec 解析，机会更大但 4K 软解吃 CPU。
 * - P5 没有 HDR10 兼容层：无 DV 解码器时绝不能拿 HEVC 硬播（绿/紫），
 *   只能原生 DV 解码、MPV gpu-next，或让服务器转码。
 * - P8.1 BL 是 HDR10、P8.4 BL 是 HLG、P8.2 BL 是 SDR，均可回退基础层。
 */
public class Dovi {
    /**
     * 从服务器 MediaStream 字段判 DV profile。返回 0=非 DV/未知，4/5/7/8/10。
     * rangeType: VideoRangeType（DOVI/DOVIWithEL/DOVIWithHDR10/DOVIWithHLG/DOVIWithSDR）
     * codecTag: dvhe.07.06 / dvh1.08.06 / dvav.10.xx 等
     * dvProfileField: Jellyfin 新版 MediaStream.DvProfile（无则 0）
     */
    public static int parseProfile(String rangeType, String codecTag, int dvProfileField) {
        if (dvProfileField > 0) return dvProfileField;
        String tag = codecTag == null ? "" : codecTag.trim().toLowerCase(Locale.US);
        if (tag.startsWith("dvhe.") || tag.startsWith("dvh1.") || tag.startsWith("dvav.")
                || tag.startsWith("dva1.")) {
            String[] parts = tag.split("\\.");
            if (parts.length >= 2) {
                try { return Integer.parseInt(parts[1]); } catch (Exception ignored) {}
            }
        }
        // 调用方把 VideoRangeType+VideoRange+ExtendedVideoType 拼接传入
        // （如 "DOVIWithHDR10 DolbyVision"、"HDR10 DolbyVision"），必须
        // contains 匹配而非整串相等/前缀——此前拼接后具体 profile 漏认
        // 或降为未知，通路判定随之错误（1.9.38 深查）。
        String norm = (rangeType == null ? "" : rangeType).toUpperCase(Locale.US)
            .replace(" ", "").replace("_", "").replace("-", "");
        if (norm.contains("DOVIWITHEL") || norm.contains("PROFILE7")) return 7;
        if (norm.contains("DOVIWITHHDR10") || norm.contains("DOVIWITHHLG")
                || norm.contains("DOVIWITHSDR") || norm.contains("PROFILE8")) return 8;
        if (norm.contains("PROFILE5")) return 5;
        if (norm.contains("PROFILE4")) return 4;
        if (norm.contains("PROFILE10")) return 10;
        // Emby 的 VideoRange 写 "DolbyVision"（详情徽标实拍）、部分服务器
        // 写 "Dolby Vision"/"DV"：是 DV 但 profile 不明，按 P5 风险处理。
        if (norm.contains("DOLBYVISION") || norm.contains("DOVI") || norm.equals("DV"))
            return norm.equals("DOVI") ? 5 : -1;
        return 0;
    }

    /** P8 的基础层兼容类型：1=HDR10 4=HLG 2=SDR，其余 0。 */
    public static int compatId(String rangeType, String codecTag) {
        String tag = codecTag == null ? "" : codecTag.trim().toLowerCase(Locale.US);
        String[] parts = tag.split("\\.");
        if (parts.length >= 3 && (tag.startsWith("dvhe.") || tag.startsWith("dvh1.")
                || tag.startsWith("dvav.") || tag.startsWith("dva1."))) {
            try { return Integer.parseInt(parts[2]); } catch (Exception ignored) {}
        }
        String norm = (rangeType == null ? "" : rangeType).toUpperCase(Locale.US)
            .replace(" ", "").replace("_", "").replace("-", "");
        if (norm.contains("DOVIWITHHDR10")) return 1;
        if (norm.contains("DOVIWITHHLG")) return 4;
        if (norm.contains("DOVIWITHSDR")) return 2;
        if (norm.contains("DOVIWITHEL")) return 6; // P7 的 BL 恒为 HDR10
        return 0;
    }

    public static String label(int profile, int compat) {
        switch (profile) {
            case 4: return "杜比视界 P4";
            case 5: return "杜比视界 P5（单层，无 HDR10 兼容层）";
            case 7: return "杜比视界 P7（双层 BL+EL）";
            case 8: return "杜比视界 P8" + (compat == 1 ? ".1" : compat == 4 ? ".4"
                    : compat == 2 ? ".2" : "");
            case 10: return "杜比视界 P10（AV1）";
            case -1: return "杜比视界（profile 未知）";
            default: return "";
        }
    }

    /**
     * EXO 解码策略：
     * native = 用 video/dolby-vision 解码器（本机声明支持该 profile 时）
     * bl     = 换基础层解码器（HEVC/AV1）播 BL，HDR10/HLG/SDR 画面，丢 EL/RPU
     * none   = EXO 无路（P5 无 DV 解码器），应切 MPV 或转码，不许绿/紫硬播
     * baseCodec: 源视频编码名（hevc/av1/...），决定 BL 解码器 mime
     */
    public static String exoStrategy(int profile, boolean dvDecoderForProfile,
            boolean anyDvDecoder, String baseCodec) {
        if (profile == 0) return "native";
        if (dvDecoderForProfile) return "native";
        switch (profile) {
            case 5:
                return "none"; // 无兼容层，HEVC 硬播必绿/紫
            case 4: case 7: case 8: case 10:
                return "bl";
            default: // -1 未知 profile：可能是 P5，无 DV 解码器时 BL 硬播会绿/紫，
                // 不许兜底硬播——切 MPV gpu-next 或转码（1.9.37）
                return anyDvDecoder ? "native" : "none";
        }
    }

    /** BL 回退时要向 MediaCodecSelector 索取的解码器 mime。 */
    public static String blMime(String baseCodec) {
        String c = baseCodec == null ? "" : baseCodec.toLowerCase(Locale.US);
        if (c.contains("av1") || c.contains("av01")) return "video/av01";
        if (c.contains("h264") || c.contains("avc")) return "video/avc";
        return "video/hevc";
    }

    /**
     * MPV vo 选择。stage 语义（PlayerActivity.mpvStage）：
     * 0 正常（DV 内容直接 gpu-next 纠色/RPU；非 DV 用 gpu 稳定优先）
     * 1 软解重试（vo 不变）
     * 2 换 vo 重试：非 DV 升 gpu-next；DV 则降 gpu（gpu-next 在部分驱动
     *   mediacodec 外部纹理上会崩，降回 gpu 至少 BL 颜色正确，P5 除外会偏色）
     * 3 证书放宽（vo 同 stage2）
     */
    public static String mpvVo(int profile, int stage) {
        boolean dv = profile != 0;
        // P5/未知 profile 降 gpu 必绿/紫：gpu-next 失败宁可报错走转码，
        // 也不降级硬播（1.9.37）。P7/P8 降 gpu 播基础层颜色仍正确。
        if (needsRpuReshape(profile)) return "gpu-next";
        if (stage >= 2) return dv ? "gpu" : "gpu-next";
        return dv ? "gpu-next" : "gpu";
    }

    /** 无 HDR10 兼容层、必须靠 RPU reshaping 纠色的 profile（P5 与未知）。 */
    public static boolean needsRpuReshape(int profile) {
        return profile == 5 || profile == -1;
    }

    /**
     * MPV 硬解选择：P5/未知必须软解——mediacodec（直通/copy）帧的
     * DV RPU side data 到不了 libplacebo，gpu-next 也纠不了色，
     * 画面绿/紫（1.9.37 实拍根因之二）。软解 libavcodec 解析 RPU
     * 交 libplacebo reshaping。返回 null 表示不干预（调用方默认档）。
     * 代价：4K P5 软解吃 CPU，低端机可能掉帧，但颜色正确优先。
     */
    public static String mpvHwdecOverride(int profile) {
        return needsRpuReshape(profile) ? "no" : null;
    }

    /**
     * MPV 色彩目标（HDR 输出设置真生效）：
     * hdrOutput 0=SDR 映射 / 1=HDR 直通；displayHdr=电视声明 HDR10/DV。
     * 返回 "sdr"（bt.709+gamma2.2+100nit 色调映射）或 "hdr"（bt.2020+PQ）。
     * 直通但电视不支持 HDR 时也映射 SDR，绝不把 PQ/IPT 原样甩给 SDR 面板。
     */
    public static String mpvColorTarget(int hdrOutput, boolean displayHdr) {
        return hdrOutput == 1 && displayHdr ? "hdr" : "sdr";
    }

    /**
     * DeviceProfile 的 VideoRangeType 里 DV 部分（不含 SDR/HDR10/HLG 本体）。
     * 只声明真能播的：声明了服务器就直连，播不了就是黑屏，宁可让服务器转码。
     * dv5/dv7/dv8: 本机 DV 解码器声明支持的 profile
     * hevc10: 能解 10bit HEVC（BL 回退成立）
     * hdr10/hlg: 显示/解码链能出 HDR10/HLG
     * mpvUsable: MPV 可用（gpu-next 纠色 + BL）
     * dvP7Direct: 用户开关，关则不声明 DOVIWithEL，P7 交服务器转码
     */
    public static String rangeTypes(boolean dv5, boolean dv7, boolean dv8,
            boolean hevc10, boolean hdr10, boolean hlg,
            boolean mpvUsable, boolean dvP7Direct) {
        return rangeTypes(dv5, dv7, dv8, hevc10, hdr10, hlg,
            mpvUsable, dvP7Direct, mpvUsable);
    }
    public static String rangeTypes(boolean dv5, boolean dv7, boolean dv8,
            boolean hevc10, boolean hdr10, boolean hlg,
            boolean mpvUsable, boolean dvP7Direct, boolean dvReshape) {
        StringBuilder sb = new StringBuilder();
        // P5：原生 DV 解码或用户显式开启本地纠色才声明，否则不声明
        // 交服务器转码保颜色（1.9.38：gpu-next 在电视 GL ES 上实测仍绿，
        // 本地纠色不可靠，不再默认假装能播）
        if (dv5 || dvReshape) sb.append("|DOVI");
        // P7：原生 P7 解码，或 BL 回退（EXO HEVC 选择器 / MPV）成立才声明
        if (dvP7Direct && (dv7 || mpvUsable || (hevc10 && hdr10))) sb.append("|DOVIWithEL");
        // P8.1：原生、MPV、或 HEVC BL（HDR10）任一成立
        if (dv8 || mpvUsable || (hevc10 && hdr10)) sb.append("|DOVIWithHDR10");
        // P8.4：BL 是 HLG
        if (dv8 || mpvUsable || hlg) sb.append("|DOVIWithHLG");
        // P8.2：BL 是 SDR，HEVC 能解就能播
        if (dv8 || mpvUsable || hevc10) sb.append("|DOVIWithSDR");
        return sb.toString();
    }

    /**
     * P5/未知 profile（无兼容层）最终通路（1.9.38，颜色正确优先于直连）：
     * native   = 本机有对应 DV 解码器，EXO 原生 DV（真通路）
     * reshape  = 用户显式开启本地纠色，或本地文件无服务器可转，MPV gpu-next 软解尝试
     * transcode= 服务器转码/色调映射 SDR（默认兜底，实测本地纠色仍绿）
     * 非 P5/未知返回 ""（走原有 BL/原生逻辑）。
     */
    public static String p5Route(int profile, boolean nativeDvDecoder,
            boolean localFile, boolean localReshapeOptIn) {
        if (!needsRpuReshape(profile)) return "";
        if (nativeDvDecoder) return "native";
        if (localFile || localReshapeOptIn) return "reshape";
        return "transcode";
    }

    /** 播放中明示当前 DV 处理方式与限制（详情面板/OSD 信息用，不编完整 DV）。 */
    public static String handlingText(int profile, int compat, boolean useMpv,
            String exoStrategy, String mpvVo) {
        if (profile == 0) return "";
        String head = label(profile, compat) + " · ";
        if (useMpv) {
            if ("gpu-next".equals(mpvVo))
                return head + (profile == 7
                    ? "MPV gpu-next 播基础层+RPU（增强层 EL 未叠加，非完整 P7）"
                    : "MPV gpu-next 软解+RPU 纠色（非杜比认证解码）");
            return head + (profile == 5
                ? "MPV gpu 播 P5 颜色可能偏绿/紫（gpu-next 失败降级）"
                : "MPV gpu 播基础层（HDR10，无动态元数据）");
        }
        if ("native".equals(exoStrategy)) return head + "EXO 原生杜比视界解码";
        if ("bl".equals(exoStrategy))
            return head + (profile == 7
                ? "EXO 播 HDR10 基础层（增强层 EL 与动态元数据未叠加）"
                : "EXO 播基础层（无动态元数据）");
        return head + "EXO 无可用解码路径（应切 MPV 或转码）";
    }
}
