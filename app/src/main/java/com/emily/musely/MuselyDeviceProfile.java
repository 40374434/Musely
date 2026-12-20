package com.emily.musely;

import android.content.Context;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.view.Display;
import android.view.WindowManager;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 按本机 MediaCodec 实际解码能力生成 Emby/Jellyfin DeviceProfile。
 * 旧版只声明 mp4/mkv/ts + h264/hevc + 少量音频，AV1/VP9/FLAC/Opus/DTS 等
 * 会被服务器判定不兼容：能转码时被迫转码，不能转码（公益服常见）直接播不了。
 * MPV 可用时（Android 8+ 且开启回退/默认 MPV）按 MPV 软解能力放宽声明，
 * 服务器直连下发，EXO 解不了自动切 MPV，不再被服务器误判挡住。
 */
public class MuselyDeviceProfile {

    static class Cap {
        int maxW = 0, maxH = 0; double maxFps = 0;
        Set<String> profiles = new LinkedHashSet<>();
    }

    private static String cachedJson = null, cachedKey = null;

    public static JSONObject build(Context ctx, long maxBitrate) throws Exception {
        boolean mpvUsable = Build.VERSION.SDK_INT >= 26
            && (Settings.playerKernel(ctx) == 1 || Settings.exoFallbackMpv(ctx));
        // MediaCodec 枚举在低端 TV 上百毫秒级，缓存结果，相关设置变化才重算
        String key = mpvUsable + "|" + Settings.decodeMode(ctx) + "|"
            + Settings.audioChannels(ctx) + "|" + maxBitrate + "|"
            + ctx.getSharedPreferences("musely", 0).getBoolean("ffmpegAudio", true)
            + "|" + Settings.audioPassthrough(ctx) + "|" + Settings.dvP7Direct(ctx);
        synchronized (MuselyDeviceProfile.class) {
            if (cachedJson != null && key.equals(cachedKey))
                return new JSONObject(cachedJson);
        }
        JSONObject built = buildUncached(ctx, maxBitrate, mpvUsable);
        synchronized (MuselyDeviceProfile.class) {
            cachedJson = built.toString(); cachedKey = key;
        }
        return built;
    }

    private static JSONObject buildUncached(Context ctx, long maxBitrate,
            boolean mpvUsable) throws Exception {
        Map<String, Cap> video = new LinkedHashMap<>();
        Set<String> audio = new LinkedHashSet<>();
        boolean hevc10 = false, av1_10 = false, dvDecoder = false;
        boolean dv5 = false, dv7 = false, dv8 = false; // DV 解码器声明支持的 profile

        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            boolean hwOnly = Settings.decodeMode(ctx) == 1 && !mpvUsable;
            for (MediaCodecInfo info : list.getCodecInfos()) {
                if (info.isEncoder()) continue;
                String cname = info.getName().toLowerCase(java.util.Locale.US);
                boolean software = cname.startsWith("omx.google.") || cname.startsWith("c2.android.");
                if (hwOnly && software) continue; // 仅硬解模式不声明软解才能吃的编码
                for (String mime : info.getSupportedTypes()) {
                    String v = videoCodecName(mime);
                    String a = audioCodecName(mime);
                    MediaCodecInfo.CodecCapabilities caps = null;
                    try { caps = info.getCapabilitiesForType(mime); } catch (Exception ignored) {}
                    if (v != null) {
                        Cap cap = video.computeIfAbsent(v, k -> new Cap());
                        if (caps != null) {
                            try {
                                MediaCodecInfo.VideoCapabilities vc = caps.getVideoCapabilities();
                                if (vc != null) {
                                    cap.maxW = Math.max(cap.maxW, vc.getSupportedWidths().getUpper());
                                    cap.maxH = Math.max(cap.maxH, vc.getSupportedHeights().getUpper());
                                    // 帧率按最大分辨率取，避免 4K30 解码器报出低分辨率的 120fps
                                    try {
                                        int fw = Math.min(Math.max(cap.maxW, 1920), 3840);
                                        int fh = Math.min(Math.max(cap.maxH, 1080), 2160);
                                        cap.maxFps = Math.max(cap.maxFps,
                                            vc.getSupportedFrameRatesFor(fw, fh).getUpper());
                                    } catch (Exception ignored) {
                                        try {
                                            cap.maxFps = Math.max(cap.maxFps,
                                                vc.getSupportedFrameRatesFor(1920, 1080).getUpper());
                                        } catch (Exception ignored2) {}
                                    }
                                }
                            } catch (Exception ignored) {}
                            if (mime.equals("video/dolby-vision") && caps.profileLevels != null)
                                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                                    // 常量值：DvheStn(P5)=32, DvheDtb(P7)=128, DvheSt(P8)=256
                                    if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn) dv5 = true;
                                    else if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb) dv7 = true;
                                    else if (pl.profile == MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt) dv8 = true;
                                }
                            if (caps.profileLevels != null
                                    && !mime.equals("video/dolby-vision"))
                                for (MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                                    String pn = profileName(v, pl.profile);
                                    if (pn != null) cap.profiles.add(pn);
                                    if (v.equals("hevc") && pl.profile == 2) hevc10 = true; // Main10=2，3 是 Still Picture
                                }
                            if (v.equals("av1")) av1_10 = true; // AV1 Main 即支持 10bit
                        }
                        if (mime.equals("video/dolby-vision")) dvDecoder = true;
                    } else if (a != null) {
                        audio.add(a);
                    }
                }
            }
        } catch (Exception ignored) {}

        // 基础保证：h264/aac/mp3 任何设备都有（硬解或系统软解）
        video.computeIfAbsent("h264", k -> new Cap());
        audio.add("aac"); audio.add("mp3");
        // FFmpeg 音频软解（EXO 扩展）+ MPV 软解能吃的音频，声明出来避免服务器因音轨转码；
        // 两者都不可用时不虚报，避免直连后无声
        boolean ffmpegOn = ctx.getSharedPreferences("musely", 0)
            .getBoolean("ffmpegAudio", true);
        for (String a : new String[]{"ac3", "eac3", "flac", "opus", "vorbis",
                "pcm_s16le", "pcm_s24le", "mp2", "aac_latm"})
            audio.add(a);
        if (mpvUsable || ffmpegOn)
            for (String a : new String[]{"dts", "truehd", "alac", "ape", "wavpack"})
                audio.add(a);
        // 音频直通开：即使本机不解码也声明 AC3/EAC3/DTS/TrueHD，让服务器直连交给功放/电视解码
        if (Settings.audioPassthrough(ctx))
            for (String a : new String[]{"ac3", "eac3", "dts", "truehd"}) audio.add(a);
        if (mpvUsable) {
            // MPV(libavcodec) 软解覆盖面：声明后服务器直连，EXO 失败自动切 MPV
            for (String v : new String[]{"hevc", "av1", "vp9", "vp8", "mpeg4", "mpeg2video",
                    "vc1", "wmv3", "h263", "rv40", "flv1", "theora"})
                video.computeIfAbsent(v, k -> new Cap());
        }

        // 显示 HDR 能力
        boolean hdr10 = false, hlg = false, doviDisplay = false;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            Display d = wm.getDefaultDisplay();
            if (Build.VERSION.SDK_INT >= 24 && d != null) {
                Display.HdrCapabilities hc = d.getHdrCapabilities();
                if (hc != null) for (int t : hc.getSupportedHdrTypes()) {
                    if (t == Display.HdrCapabilities.HDR_TYPE_HDR10
                            || t == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS) hdr10 = true;
                    else if (t == Display.HdrCapabilities.HDR_TYPE_HLG) hlg = true;
                    else if (t == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) doviDisplay = true;
                }
            }
        } catch (Exception ignored) {}
        if (hevc10 || av1_10) hdr10 = true; // 能解 10bit 即可 HDR10 直连（EXO/MPV 色调映射）
        boolean sdrMap = Settings.hdrOutput(ctx) == 0; // HDR 输出=SDR 映射：不声明 HDR，交服务器映射转码
        if (sdrMap) { hdr10 = false; hlg = false; }

        StringBuilder vCodecs = new StringBuilder();
        for (String v : video.keySet()) {
            if (vCodecs.length() > 0) vCodecs.append(",");
            vCodecs.append(v);
        }
        StringBuilder aCodecs = new StringBuilder();
        for (String a : audio) {
            if (aCodecs.length() > 0) aCodecs.append(",");
            aCodecs.append(a);
        }

        JSONObject profile = new JSONObject();
        profile.put("Name", "Wiby Android TV");
        long br = maxBitrate > 0 ? maxBitrate : 200000000L;
        profile.put("MaxStreamingBitrate", br);
        profile.put("MaxStaticBitrate", br);
        profile.put("MusicStreamingTranscodingBitrate", 320000);

        JSONArray direct = new JSONArray();
        direct.put(new JSONObject().put("Type", "Video")
            .put("Container", mpvUsable
                ? "mp4,m4v,mkv,matroska,ts,m2ts,mts,webm,mov,avi,flv,f4v,wmv,asf,mpg,mpeg,ogv,3gp,rm,rmvb,vob"
                : "mp4,m4v,mkv,matroska,ts,m2ts,mts,webm,mov,flv,f4v,mpg,mpeg,ogv,3gp")
            .put("VideoCodec", vCodecs.toString())
            .put("AudioCodec", aCodecs.toString()));
        direct.put(new JSONObject().put("Type", "Audio")
            .put("Container", "mp3,flac,m4a,aac,ogg,opus,wav,wma,ape")
            .put("AudioCodec", aCodecs.toString()));
        profile.put("DirectPlayProfiles", direct);

        // CodecProfiles：按实际解码上限声明宽/高/帧率/profile/HDR，避免服务器误判
        JSONArray codecProfiles = new JSONArray();
        for (Map.Entry<String, Cap> e : video.entrySet()) {
            String codec = e.getKey(); Cap cap = e.getValue();
            int maxW = cap.maxW, maxH = cap.maxH; double maxFps = cap.maxFps;
            if (mpvUsable) { // MPV 软解兜底，放宽到 4K60，避免 1080p50 这类被帧率条件挡住
                maxW = Math.max(maxW, 3840); maxH = Math.max(maxH, 2160);
                maxFps = Math.max(maxFps, 60);
            } else {
                if (maxW <= 0) maxW = 1920;
                if (maxH <= 0) maxH = 1080;
                if (maxFps <= 0) maxFps = 30;
            }
            JSONArray conds = new JSONArray();
            conds.put(cond("Width", "LessThanEqual", String.valueOf(maxW)));
            conds.put(cond("Height", "LessThanEqual", String.valueOf(maxH)));
            conds.put(cond("VideoFramerate", "LessThanEqual", String.valueOf((int) Math.ceil(maxFps))));
            if (!mpvUsable) conds.put(cond("IsInterlaced", "Equals", "false"));
            // MPV 可去隔行直连，不加此条件，避免 1080i 被迫转码
            if (!cap.profiles.isEmpty() && !mpvUsable) {
                StringBuilder sb = new StringBuilder();
                for (String p : cap.profiles) { if (sb.length() > 0) sb.append("|"); sb.append(p); }
                conds.put(cond("VideoProfile", "Equals", sb.toString()));
            }
            if (codec.equals("hevc") || codec.equals("av1") || codec.equals("vp9")) {
                StringBuilder range = new StringBuilder("SDR");
                if (hdr10) range.append("|HDR10");
                if (hlg) range.append("|HLG");
                // DV 按 profile 真能力声明（见 Dovi.rangeTypes）：P7 声明 DOVIWithEL
                // 后服务器直连，EXO 以 HEVC 播 HDR10 基础层 / MPV gpu-next；
                // P5 无 DV 解码器且无 MPV 时不声明，交服务器转码保颜色。
                // 显示支持 DV 但无解码器（doviDisplay）不构成声明理由。
                // SDR 映射时不声明 DV/HDR（本地 MPV 色调映射兜底直连文件，
                // 服务器协商则转 SDR，不把 PQ/IPT 原样甩给 SDR 面板）
                range.append(sdrMap ? "" : Dovi.rangeTypes(dv5, dv7, dv8, hevc10 || av1_10,
                    hdr10, hlg, mpvUsable, Settings.dvP7Direct(ctx),
                    mpvUsable && Settings.dvLocalReshape(ctx)));
                conds.put(cond("VideoRangeType", "Equals", range.toString()));
            }
            codecProfiles.put(new JSONObject().put("Type", "Video").put("Codec", codec)
                .put("Conditions", conds));
        }
        // 音频声道条件：声明到 8，EXO/MPV 都能下混立体声；
        // 输出声道设置只影响本地下混与转码 MaxAudioChannels，不挡 5.1 直连
        codecProfiles.put(new JSONObject().put("Type", "VideoAudio").put("Codec", aCodecs.toString())
            .put("Conditions", new JSONArray().put(cond("AudioChannels", "LessThanEqual", "8"))));
        profile.put("CodecProfiles", codecProfiles);

        JSONArray subs = new JSONArray();
        for (String f : new String[]{"srt", "subrip", "ass", "ssa", "vtt", "ttml"}) {
            subs.put(new JSONObject().put("Format", f).put("Method", "External"));
            subs.put(new JSONObject().put("Format", f).put("Method", "Embed"));
        }
        if (mpvUsable) for (String f : new String[]{"pgssub", "dvdsub", "dvbsub", "xsub"})
            subs.put(new JSONObject().put("Format", f).put("Method", "Embed"));
        profile.put("SubtitleProfiles", subs);

        JSONArray trans = new JSONArray();
        trans.put(new JSONObject().put("Type", "Video").put("Container", "ts").put("Protocol", "hls")
            .put("VideoCodec", "h264").put("AudioCodec", "aac").put("Context", "Streaming")
            .put("MaxAudioChannels", String.valueOf(Settings.audioChannels(ctx)))
            .put("MinSegments", "1").put("BreakOnNonKeyFrames", true));
        trans.put(new JSONObject().put("Type", "Audio").put("Container", "mp3").put("Protocol", "http")
            .put("AudioCodec", "mp3").put("Context", "Streaming"));
        profile.put("TranscodingProfiles", trans);
        profile.put("ResponseProfiles", new JSONArray().put(new JSONObject()
            .put("Type", "Video").put("Container", "m4v").put("MimeType", "video/mp4")));
        return profile;
    }

    static JSONObject cond(String prop, String op, String val) throws Exception {
        return new JSONObject().put("Condition", op).put("Property", prop)
            .put("Value", val).put("IsRequired", false);
    }

    static String videoCodecName(String mime) {
        switch (mime) {
            case "video/avc": return "h264";
            case "video/hevc": return "hevc";
            case "video/av01": return "av1";
            case "video/x-vnd.on2.vp9": return "vp9";
            case "video/x-vnd.on2.vp8": return "vp8";
            case "video/mp4v-es": return "mpeg4";
            case "video/mpeg2": return "mpeg2video";
            case "video/3gpp": return "h263";
            case "video/x-ms-wmv": case "video/wvc1": return "vc1";
            case "video/dolby-vision": return "hevc"; // DV 以 hevc 声明，RangeType 里再区分
            default: return null;
        }
    }
    static String audioCodecName(String mime) {
        switch (mime) {
            case "audio/mp4a-latm": return "aac";
            case "audio/mpeg": return "mp3";
            case "audio/ac3": return "ac3";
            case "audio/eac3": case "audio/eac3-joc": return "eac3";
            case "audio/vnd.dts": case "audio/vnd.dts.hd": return "dts";
            case "audio/true-hd": return "truehd";
            case "audio/flac": return "flac";
            case "audio/opus": return "opus";
            case "audio/vorbis": return "vorbis";
            case "audio/raw": return "pcm_s16le";
            case "audio/alac": return "alac";
            case "audio/amr-wb": case "audio/amr": return "amr";
            case "audio/g711-alaw": return "pcm_alaw";
            case "audio/g711-mlaw": return "pcm_mulaw";
            default: return null;
        }
    }
    static String profileName(String codec, int profile) {
        if (codec.equals("hevc")) {
            switch (profile) {
                case 1: return "main";
                case 2: return "main 10";
                case 3: return "main still picture";
                default: return null;
            }
        }
        if (codec.equals("h264")) {
            switch (profile) {
                case 1: return "baseline";
                case 2: return "main";
                case 8: return "high";
                case 16: return "high 10";
                case 32: return "high 4:2:2";
                case 64: return "high 4:4:4 predictive";
                default: return null;
            }
        }
        if (codec.equals("av1")) {
            switch (profile) {
                case 0: return "main";
                case 1: return "high";
                case 2: return "professional";
                default: return null;
            }
        }
        if (codec.equals("vp9")) {
            switch (profile) {
                case 0: return "profile 0";
                case 1: return "profile 1";
                case 2: return "profile 2";
                case 3: return "profile 3";
                default: return null;
            }
        }
        return null;
    }
}
