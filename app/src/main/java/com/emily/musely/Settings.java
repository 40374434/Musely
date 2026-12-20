package com.emily.musely;

import android.content.Context;
import android.content.SharedPreferences;

/** 全部用户设置，SharedPreferences 持久化，默认值与旧版行为一致。 */
public class Settings {
    public static SharedPreferences p(Context c) { return c.getSharedPreferences("musely", 0); }
    static int safeInt(Context c, String k, int def) {
        try { return p(c).getInt(k, def); }
        catch (ClassCastException e) {
            try { return Integer.parseInt(String.valueOf(p(c).getAll().get(k))); }
            catch (Exception e2) { return def; }
        }
    }
    static long safeLong(Context c, String k, long def) {
        try { return p(c).getLong(k, def); }
        catch (ClassCastException e) {
            try { return Long.parseLong(String.valueOf(p(c).getAll().get(k))); }
            catch (Exception e2) { return def; }
        }
    }
    static boolean safeBool(Context c, String k, boolean def) {
        try { return p(c).getBoolean(k, def); }
        catch (ClassCastException e) {
            Object v = p(c).getAll().get(k);
            return v == null ? def : Boolean.parseBoolean(String.valueOf(v));
        }
    }

    // 播放
    public static long maxBitrate(Context c) { return safeLong(c, "maxBitrate", 0); }
    public static int playMode(Context c) { return safeInt(c, "playMode", 0); } // 0 直连优先 1 强制转码
    public static float defaultSpeed(Context c) { return p(c).getFloat("defaultSpeed", 1f); }
    public static int seekSec(Context c) { return safeInt(c, "seekSec", 15); } // Cuvee 图默认 15s
    // 1.9.20 大改：默认 MPV 内核（Cuvee/media_kit 同路线，libavformat 解复用
    // 时间戳 + libass 字幕，AC3 5.1(side)/ASS/PGS 原生处理）；EXO 保留可切，
    // Android 7（N1）MPV 不可用时自动 EXO。一次性迁移：旧内核选择、路线记忆、
    // 历次实验的音频延迟值全部清掉，不让污染状态带进新管线。
    public static int playerKernel(Context c) {
        SharedPreferences sp = p(c);
        if (!sp.getBoolean("kernelMigrated1920", false)) {
            SharedPreferences.Editor ed = sp.edit()
                .putInt("playerKernel", 1).putBoolean("kernelMigrated1920", true)
                .remove("audioDelayMs");
            for (String k : sp.getAll().keySet())
                if (k.startsWith("routeMem:") || k.startsWith("audioDelay:")) ed.remove(k);
            ed.apply();
        }
        return safeInt(c, "playerKernel", 1);
    } // 0 EXO 1 MPV
    public static boolean exoFallbackMpv(Context c) { return safeBool(c, "exoFallbackMpv", true); }
    public static int decodeMode(Context c) { return safeInt(c, "decodeMode", 0); } // 0自动(硬解优先失败软解) 1仅硬解 2仅软解
    public static boolean autoNext(Context c) { return autoNextMode(c) != 2; }
    // 连续播放（Cuvee 图）：0 仅剧集（默认） 1 全部 2 关；旧 autoNext=false 迁移为关
    public static int autoNextMode(Context c) {
        if (p(c).contains("autoNextMode")) return Math.max(0, Math.min(2, safeInt(c, "autoNextMode", 0)));
        return safeBool(c, "autoNext", true) ? 0 : 2;
    }
    // HDR 输出（Cuvee 图）：0 SDR 映射（不声明 HDR，服务器转码映射） 1 HDR 直通（默认，保画质）
    public static int hdrOutput(Context c) { return safeInt(c, "hdrOutput", 1); }
    public static boolean homeBigPoster(Context c) { return safeBool(c, "homeBigPoster", false); } // 首页大海报，Cuvee 默认关
    public static boolean autoUpdate(Context c) { return safeBool(c, "autoUpdate", true); }
    public static boolean resume(Context c) { return safeBool(c, "resumeOn", true); }

    // 字幕
    public static boolean subOn(Context c) { return safeBool(c, "subDefault", true); }
    public static String subLang(Context c) { return p(c).getString("subLang", "und"); } // und=自动(Cuvee 默认)/chi/eng
    public static int subSize(Context c) { return safeInt(c, "subSize", 1); } // 0小 1中 2大 3特大
    public static int subBottom(Context c) { return safeInt(c, "subBottom", 1); } // 0低 1中 2高
    public static int subColor(Context c) { return safeInt(c, "subColor", 0); } // 0白 1黄
    public static boolean subBg(Context c) { return safeBool(c, "subBg", true); }

    // 音频
    public static String audioLang(Context c) { return p(c).getString("audioLang", "und"); }
    public static int audioChannels(Context c) { return safeInt(c, "audioChannels", 2); } // 2 / 6

    public static int skipIntroSec(Context c) { return safeInt(c, "skipIntroSec", 0); }
    public static int skipOutroSec(Context c) { return safeInt(c, "skipOutroSec", 0); }
    public static int sleepTimer(Context c) { return safeInt(c, "sleepTimer", 0); } // 0关 1播完本集 2=30分钟 3=60分钟
    public static int resizeMode(Context c) { return safeInt(c, "resizeMode", 0); } // 0适应 1填充裁剪 2拉伸
    public static long subOffsetMs(Context c) { return safeLong(c, "subOffsetMs", 0); }
    // 音画同步（1.9.28 半秒系统延迟攻坚）：Emily 实测所有片声音比画面
    // 慢约 500ms——不是片源问题，是电视/HDMI 输出链路延迟未被内核时钟
    // 计入。1.9.20-1.9.27 的零偏移默认在这条链路上必然慢半秒；
    // 1.9.2-1.9.14 的固定提前 150→400ms 又是拍脑袋且按编码记忆，
    // 换片就丢。现在：自动补偿默认开，量由实测输出延迟决定
    // （AudioLatency.probeDetailed + SyncLogic.autoAdvanceMs，死区
    // 25ms 只滤探针噪声，1.9.33 模拟器另加宿主估算）；手动校准是全局总量
    // （系统延迟与编码无关，不再按编码分开记），手动优先于自动，
    // 重置回自动。符号：负=音频提前（治声音慢），见 SyncLogic。
    public static boolean syncAutoComp(Context c) { return safeBool(c, "syncAutoComp", true); }
    // 1.9.33 模拟器宿主音频估算（ms）：MuMu 等模拟器宿主机链路延迟
    // Android 不上报，实测补偿不够，检出模拟器时自动补偿额外加此量；
    // 真机电视不加。设置→音频可调档（关/200/350/500/650），默认 350
    // 保守档（她实测慢约半秒、未上报实测 63ms）。手动校准仍可覆盖。
    public static long emulatorHostAdvanceMs(Context c) {
        return Math.max(0, Math.min(1000, safeInt(c, "emulatorHostMs",
            (int) EmulatorLogic.DEFAULT_HOST_ADVANCE_MS)));
    }
    public static long audioDelayMs(Context c) {
        if (p(c).contains("audioDelayMs"))
            return SyncLogic.clampDelayMs(safeLong(c, "audioDelayMs", 0));
        return 0;
    }
    public static boolean audioDelayManual(Context c) { return p(c).contains("audioDelayMs"); }
    public static void setAudioDelayManual(Context c, long ms) {
        p(c).edit().putLong("audioDelayMs", SyncLogic.clampDelayMs(ms)).apply();
    }
    // 1.9.15 按片源校准：键=编码+声道档，正常片与软解片互不污染
    public static long audioDelayMsFor(Context c, String sig, long defMs) {
        String k = "audioDelay:" + sig;
        if (p(c).contains(k))
            return Math.max(-2000, Math.min(2000, safeLong(c, k, defMs)));
        return defMs;
    }
    public static void setAudioDelayFor(Context c, String sig, long ms) {
        p(c).edit().putLong("audioDelay:" + sig, ms).apply();
    }
    public static void resetAudioDelayFor(Context c, String sig) {
        p(c).edit().remove("audioDelay:" + sig).apply();
    }
    public static void resetAudioDelay(Context c) {
        p(c).edit().remove("audioDelayMs").putBoolean("audioDelayMigrated191", true)
            .putBoolean("audioDelayMigrated1912", true).apply();
    }

    // 界面
    public static int gridCols(Context c) { return Math.max(4, Math.min(7, safeInt(c, "gridCols", 6))); }
    public static boolean showResumeRow(Context c) { return safeBool(c, "showResumeRow", true); }
    public static int latestLimit(Context c) { return safeInt(c, "latestLimit", 20); }
    public static boolean showCarousel(Context c) { return safeBool(c, "showCarousel", true); }
    public static boolean showFavoritesRow(Context c) { return safeBool(c, "showFavoritesRow", true); }
    public static boolean showLatestRows(Context c) { return safeBool(c, "showLatestRows", true); }
    public static boolean audioPassthrough(Context c) { return safeBool(c, "audioPassthrough", false); }
    public static boolean rangePrefetch(Context c) { return safeBool(c, "rangePrefetch", false); } // 1.9.30 多路Range预取默认关（公益服限流/流量）
    public static boolean frameRateMatch(Context c) { return safeBool(c, "frameRateMatch", false); } // 1.9.12 默认关：setFrameRate 与电视刷新率打架会 judder 被误判不同步，Cuvee 亦不默认开
    public static int bufferSec(Context c) { return safeInt(c, "bufferSec", 30); }
    public static boolean exitWhenFinished(Context c) { return safeBool(c, "exitWhenFinished", false); }
    public static boolean subOutline(Context c) { return safeBool(c, "subOutline", true); }
    public static boolean bootStart(Context c) { return safeBool(c, "bootStart", false); }
    public static boolean screensaver(Context c) { return safeBool(c, "screensaver", false); }
    public static int theme(Context c) { return safeInt(c, "theme", 0); } // 0Cuvee深蓝黑 1深灰 2极简黑白 3浅色
    public static int cacheQuotaMb(Context c) { return safeInt(c, "cacheQuotaMb", 512); }
    public static boolean sub2On(Context c) { return p(c).getBoolean("sub2On", false); }
    public static int sub2Size(Context c) { return p(c).getInt("sub2Size", 0); }
    public static int sub2Color(Context c) { return p(c).getInt("sub2Color", 1); } // 0白 1黄 2青

    public static int subFont(Context c) { return safeInt(c, "subFont", 0); } // 0默认 1无衬线 2衬线 3等宽 4粗体
    // AI 字幕翻译默认源只在 personal 形态预置（BuildFlags 构建注入，
    // 源码内无地址/Key）；release 形态默认未配置，用户自备 Key 才启用。
    public static final String AI_FREE_URL = BuildFlags.AI_DEFAULT_URL;
    public static final String AI_FREE_MODEL = BuildFlags.AI_DEFAULT_MODEL;
    static final String AI_FREE_KEY = BuildFlags.AI_DEFAULT_KEY;
    public static boolean aiTransIsFree(Context c) {
        return !AI_FREE_URL.isEmpty() && AI_FREE_URL.equals(aiTransUrl(c));
    }
    public static String aiTransUrl(Context c) {
        return p(c).contains("aiTransUrl") ? p(c).getString("aiTransUrl", "") : AI_FREE_URL;
    }
    public static String aiTransKey(Context c) {
        if (p(c).contains("aiTransKey")) return SecureStore.get(p(c), "aiTransKey", "");
        return aiTransIsFree(c) ? AI_FREE_KEY : ""; // 预置 Key 只发给预置接口
    }
    public static String aiTransModel(Context c) {
        String m = p(c).getString("aiTransModel", "");
        if (!m.isEmpty()) return m;
        return aiTransIsFree(c) ? AI_FREE_MODEL : "gpt-4o-mini";
    }
    public static boolean osdInfo(Context c) { return safeBool(c, "osdInfo", true); }
    // TMDB / OMDb：用户自备 Key，填了才启用预告与多平台评分，无 Key 不请求不编数据
    public static String tmdbApiKey(Context c) { return SecureStore.get(p(c), "tmdbApiKey", "").trim(); }
    public static String omdbApiKey(Context c) { return SecureStore.get(p(c), "omdbApiKey", "").trim(); }
    // 杜比视界 P7 直连（播 HDR10 基础层）；关则 DeviceProfile 不声明 DOVIWithEL，交服务器转码
    public static boolean dvP7Direct(Context c) { return safeBool(c, "dvP7Direct", true); }
    // DV P5 本地纠色（MPV gpu-next 软解 RPU）：默认关——电视 GL ES 上
    // 实测仍发绿发紫（1.9.37/1.9.38 实拍），默认交服务器转码保颜色；
    // 开则本地直连纠色（画质保真但颜色可能偏，4K 软解吃 CPU）
    public static boolean dvLocalReshape(Context c) { return safeBool(c, "dvLocalReshape", false); }
    // 弹幕（1.9.27 Emily 主动要求加，推翻此前不要弹幕；默认开）
    // 弹幕默认地址只在 personal 形态预置（构建注入，源码内无 token 地址）；
    // release 形态为空，用户自己填；默认开也只限 personal。
    public static final String DANMAKU_DEFAULT_API = BuildFlags.DANMAKU_DEFAULT_API;
    public static boolean danmakuOn(Context c) { return safeBool(c, "danmakuOn", BuildFlags.PERSONAL); }
    public static String danmakuApi(Context c) {
        String v = p(c).contains("danmakuApi") ? SecureStore.get(p(c), "danmakuApi", "") : DANMAKU_DEFAULT_API;
        return DanmakuLogic.normalizeBase(v);
    }
    public static int danmakuOpacity(Context c) { return Math.max(0, Math.min(3, safeInt(c, "danmakuOpacity", 2))); }
    public static int danmakuSize(Context c) { return Math.max(0, Math.min(3, safeInt(c, "danmakuSize", 1))); }
    public static int danmakuSpeed(Context c) { return Math.max(0, Math.min(3, safeInt(c, "danmakuSpeed", 1))); }
    public static int danmakuArea(Context c) { return Math.max(0, Math.min(3, safeInt(c, "danmakuArea", 1))); }
    public static int danmakuDensity(Context c) { return Math.max(0, Math.min(2, safeInt(c, "danmakuDensity", 1))); }

    // 隐私同意版本：文本大改时递增，首启/升级重新弹窗确认
    public static final int PRIVACY_VERSION = 2;
    public static boolean privacyAgreed(Context c) {
        return safeInt(c, "privacyAgreedVersion", 0) >= PRIVACY_VERSION;
    }
    public static float subFraction(int sizeIdx) {
        return new float[]{0.035f, 0.0533f, 0.07f, 0.09f}[Math.max(0, Math.min(3, sizeIdx))];
    }
    public static float subBottomFraction(int idx) {
        return new float[]{0.02f, 0.08f, 0.16f}[Math.max(0, Math.min(2, idx))];
    }
}
