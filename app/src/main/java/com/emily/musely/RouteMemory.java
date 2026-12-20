package com.emily.musely;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 起播路线记忆 + 缓存 key / 静默文案的纯逻辑（无 Android 依赖，可真编译单测）。
 *
 * 路线 = 内核(0 EXO / 1 MPV) + 是否绕过预缓冲缓存 + 解码模式(0自动/1仅硬/2仅软)
 *        + MPV 分级重试阶段。成功播放后记住，下次同集 / 同剧同编码 / 同编码
 * 直接走成功路线，不再先失败一圈；路线一失败即失效清除，走完整自愈链。
 * 用户手动选的内核/解码设置优先级高于记忆（apply 时以 -1 表示跟随设置）。
 */
public final class RouteMemory {
    private RouteMemory() {}

    public static final class Route {
        public int kernel;      // 0 EXO 1 MPV，apply 后 -1 = 跟随手动设置
        public boolean bypass;  // 绕过预缓冲缓存直连
        public int decode;      // 0自动 1仅硬 2仅软，apply 后 -1 = 跟随手动设置
        public int mpvStage;    // MPV 分级重试阶段 0..3
        public long savedAt;    // 保存时间（毫秒），用于条目修剪
        public Route(int kernel, boolean bypass, int decode, int mpvStage, long savedAt) {
            this.kernel = kernel; this.bypass = bypass; this.decode = decode;
            this.mpvStage = mpvStage; this.savedAt = savedAt;
        }
        public String encode() {
            return kernel + "," + (bypass ? 1 : 0) + "," + decode + "," + mpvStage + "," + savedAt;
        }
    }

    public static Route decode(String s) {
        if (s == null) return null;
        try {
            String[] p = s.trim().split(",");
            if (p.length < 4) return null;
            int kernel = Integer.parseInt(p[0]);
            int decode = Integer.parseInt(p[2]);
            int stage = Integer.parseInt(p[3]);
            if (kernel < 0 || kernel > 1 || decode < 0 || decode > 2 || stage < 0 || stage > 3)
                return null;
            long at = p.length > 4 ? Long.parseLong(p[4]) : 0;
            return new Route(kernel, "1".equals(p[1]), decode, stage, at);
        } catch (Exception e) { return null; }
    }

    static String norm(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.US);
    }

    /** 编码签名：容器+视频编码+音频编码，如 mkv/h264/flac；缺失返回空串。 */
    public static String codecSig(String container, String vcodec, String acodec) {
        String c = norm(container), v = norm(vcodec), a = norm(acodec);
        if (v.isEmpty()) return "";
        return c + "/" + v + "/" + a;
    }

    /**
     * 记忆键（优先级从高到低）：同集 > 同剧同编码 > 同编码。
     * 保存时写入全部可用键，读取时按此顺序取第一个命中的。
     */
    public static List<String> keys(String itemId, String seriesId, String sig) {
        List<String> out = new ArrayList<>();
        if (itemId != null && !itemId.isEmpty() && !"local".equals(itemId) && !"iptv".equals(itemId))
            out.add("item:" + itemId);
        if (seriesId != null && !seriesId.isEmpty() && sig != null && !sig.isEmpty())
            out.add("series:" + seriesId + ":" + sig);
        if (sig != null && !sig.isEmpty())
            out.add("codec:" + sig);
        return out;
    }

    /**
     * 把记忆路线套到本次起播：手动内核/解码设置优先（对应字段置 -1 跟随设置），
     * MPV 不可用（Android 7）时记忆的 MPV 路线降级 EXO；绕缓存始终生效。
     * 无记忆返回 null。
     */
    public static Route apply(Route remembered, boolean manualKernel, boolean manualDecode,
                              boolean mpvAvailable) {
        if (remembered == null) return null;
        int kernel = manualKernel ? -1
            : (remembered.kernel == 1 && !mpvAvailable ? 0 : remembered.kernel);
        int decode = manualDecode ? -1 : remembered.decode;
                // stage 3 是临时跳过证书校验，绝不跨次记忆静默生效，上限 2
        return new Route(kernel, remembered.bypass, decode,
            Math.min(remembered.mpvStage, 2), remembered.savedAt);
    }

    /** 已套用记忆路线但尚未证明成功就失败 -> 失效清除；已成功证明的路线不因后续网络抖动清除。 */
    public static boolean shouldInvalidate(boolean routeApplied, boolean routeProven) {
        return routeApplied && !routeProven;
    }

    // ---- 静默自愈文案 ----
    /** 内部自愈（换会话/绕缓存/切内核/软解/转码/重连/黑屏重试）一律低调加载提示，不刷失败胶囊。 */
    public static String recoveryText(String kind) {
        if ("tls".equals(kind)) return "证书校验失败，已临时跳过校验（仅本次播放）";
        return "正在准备播放…";
    }
    /** 该自愈是否静默（只显示加载指示）；证书跳过涉及安全取舍，明示但不吓人。 */
    public static boolean isSilentRecovery(String kind) {
        return !"tls".equals(kind) && !"final".equals(kind);
    }

    // ---- 预缓冲缓存 key（根因修复）----
    /**
     * 只有主媒体直连流用稳定 key（条目+源，不含 token，换会话可复用预取）；
     * 字幕等其它资源必须用各自 URL 作 key。此前所有资源共用同一 key，
     * 外挂字幕字节会写进视频 span、同 key 并发读写抢锁，报 IO_UNSPECIFIED /
     * IllegalState 后只能绕缓存。key 带版本号 musely2，弃用旧版可能已污染的 span。
     */
    public static String cacheKeyFor(String specUri, String mainUri,
                                     String itemId, String msId, boolean isTranscode) {
        if (isTranscode || specUri == null || mainUri == null || !specUri.equals(mainUri))
            return specUri;
        return "musely2:" + itemId + ":" + msId;
    }
    public static String prefetchKey(String itemId, String msId) {
        return "musely2:" + itemId + ":" + msId;
    }
    /** 高码率直连不写磁盘缓存：42Mbps 边播边写+淘汰 churn，电视/模拟器 IO 抢占致卡；
     *  低码率保留缓存收益。bitrate 未知（0）按旧行为。 */
    public static boolean shouldDiskCache(long bitrateBps) {
        return bitrateBps <= 0 || bitrateBps <= 20000000L;
    }

    /** 缓冲时长按码率封顶字节量（约 48MB）：30 秒×42Mbps=157MB 驻留内存 GC/IO 抖动致卡。
     *  返回 {minBufferMs, maxBufferMs}；低码率保持用户 bufSec。 */
    public static int[] bufferDurationsMs(long bitrateBps, int bufSec) {
        int maxMs = Math.max(30000, bufSec * 1000);
        if (bitrateBps > 0) {
            long byBytes = 48L * 1024 * 1024 * 8 * 1000 / bitrateBps;
            maxMs = (int) Math.max(12000, Math.min(maxMs, byBytes));
        }
        int minMs = Math.min(Math.min(15000, bufSec * 1000), Math.max(5000, maxMs / 2));
        return new int[]{minMs, maxMs};
    }

    /** 转码/HLS/DASH 是会话相关分片流，不进磁盘缓存（与直连同 key 必撞 span）。 */
    public static boolean shouldUseCache(String url, boolean isTranscode, boolean bypass) {
        if (bypass || isTranscode || url == null) return false;
        String u = url.toLowerCase(Locale.US);
        if (!u.startsWith("http")) return false;
        return !u.contains(".m3u8") && !u.contains(".mpd");
    }
}
