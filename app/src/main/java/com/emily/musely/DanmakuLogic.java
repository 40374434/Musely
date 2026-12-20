package com.emily.musely;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 弹幕纯逻辑（无 Android 依赖，可真编译单测）。
 * 接口为弹弹play 兼容格式（LogVar danmu_api）：comment 的 p 字段
 * "出现时间秒,模式,颜色RGB十进制,来源"，m 为文本。
 * 模式：1 滚动、4 底部、5 顶部（其余按滚动处理，7 高级弹幕丢弃）。
 */
public final class DanmakuLogic {
    private DanmakuLogic() {}

    public static final int MODE_SCROLL = 1, MODE_BOTTOM = 4, MODE_TOP = 5;

    public static class Item {
        public int timeMs;
        public int mode = MODE_SCROLL;
        public int colorRgb = 0xFFFFFF;
        public String text = "";
        // 渲染期缓存（DanmakuView 填）：轨道号（-1=被密度上限丢弃）、文本宽
        public int lane = -2;
        public float widthPx;
    }

    /** 解析一条 p/m；非法返回 null（调用方跳过，不打扰播放）。 */
    public static Item parse(String p, String m) {
        if (p == null || m == null) return null;
        String text = m.trim();
        if (text.isEmpty()) return null;
        if (text.length() > 120) text = text.substring(0, 120);
        String[] parts = p.split(",", 4);
        if (parts.length < 3) return null;
        try {
            double sec = Double.parseDouble(parts[0].trim());
            if (sec < 0 || sec > 24 * 3600) return null;
            int mode = Integer.parseInt(parts[1].trim());
            if (mode == 7) return null; // 高级/定位弹幕不渲染
            if (mode != MODE_BOTTOM && mode != MODE_TOP) mode = MODE_SCROLL;
            long color = Long.parseLong(parts[2].trim());
            Item it = new Item();
            it.timeMs = (int) Math.round(sec * 1000);
            it.mode = mode;
            it.colorRgb = (int) (color & 0xFFFFFF);
            it.text = text;
            return it;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 规范化 API 基址：去尾斜杠，去用户误粘的 /api/v2 后缀。 */
    public static String normalizeBase(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        String low = s.toLowerCase(Locale.US);
        int i = low.indexOf("/api/v2");
        if (i > 0) s = s.substring(0, i);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (!s.isEmpty() && !low.startsWith("http://") && !low.startsWith("https://"))
            s = "https://" + s;
        return s;
    }

    static String stripExt(String name) {
        if (name == null) return "";
        String s = name.trim();
        int slash = Math.max(s.lastIndexOf('/'), s.lastIndexOf('\\'));
        if (slash >= 0) s = s.substring(slash + 1);
        int dot = s.lastIndexOf('.');
        if (dot > 0) {
            String ext = s.substring(dot + 1).toLowerCase(Locale.US);
            if (ext.matches("mkv|mp4|avi|mov|wmv|flv|ts|m2ts|webm|rmvb|strm"))
                s = s.substring(0, dot);
        }
        return s.trim();
    }

    /**
     * 自动匹配候选 fileName（按优先级，逐个试到命中为止）：
     * 1) 原文件名（网盘/Emby 命名 LogVar 能解析 SxxExx 与标题）；
     * 2) 剧名 SxxExx（剧集）/ 片名+年份（电影）；
     * 3) 纯剧名/片名兜底。
     * 去重、去空。fileName 不带扩展名（弹弹play 规范要求）。
     */
    public static List<String> matchCandidates(String title, int season, int episode,
                                               int year, String pathOrFile) {
        List<String> out = new ArrayList<>();
        String file = stripExt(pathOrFile);
        if (file.length() >= 2) addUnique(out, file);
        String t = title == null ? "" : title.trim();
        if (!t.isEmpty()) {
            if (episode > 0) {
                int s = season > 0 ? season : 1;
                addUnique(out, String.format(Locale.US, "%s S%02dE%02d", t, s, episode));
            } else if (year > 1900) {
                addUnique(out, t + " " + year);
            }
            addUnique(out, t);
        }
        return out;
    }

    private static void addUnique(List<String> out, String s) {
        if (s != null && !s.isEmpty() && !out.contains(s)) out.add(s);
    }

    /**
     * 密度抽稀：条数超上限时等距抽样（保时间分布均匀），
     * 单集数万条弹幕在电视上全量解析/渲染必卡，抽稀后仍满屏。
     * 输入须已按 timeMs 升序。cap<=0 表示不限。
     */
    public static List<Item> thin(List<Item> items, int cap) {
        if (items == null) return new ArrayList<>();
        if (cap <= 0 || items.size() <= cap) return items;
        List<Item> out = new ArrayList<>(cap);
        double stride = (double) items.size() / cap;
        for (int i = 0; i < cap; i++) out.add(items.get((int) (i * stride)));
        return out;
    }

    /** 密度档 → 全集保留上限（低/中/高）。 */
    public static int densityCap(int densityIdx) {
        return new int[]{6000, 12000, 24000}[Math.max(0, Math.min(2, densityIdx))];
    }

    /** 显示区域档 → 占屏高比例（1/4、1/2、3/4、全屏）。 */
    public static float areaFraction(int areaIdx) {
        return new float[]{0.25f, 0.5f, 0.75f, 1f}[Math.max(0, Math.min(3, areaIdx))];
    }

    /** 不透明度档 → alpha（0-255）。 */
    public static int opacityAlpha(int opacityIdx) {
        return new int[]{128, 179, 217, 255}[Math.max(0, Math.min(3, opacityIdx))];
    }

    /** 字号档 → sp。 */
    public static int fontSp(int sizeIdx) {
        return new int[]{16, 20, 24, 28}[Math.max(0, Math.min(3, sizeIdx))];
    }

    /** 速度档 → 倍率（滚动时长除以它）。 */
    public static float speedFactor(int speedIdx) {
        return new float[]{0.75f, 1f, 1.25f, 1.5f}[Math.max(0, Math.min(3, speedIdx))];
    }

    /** 二分找第一条 timeMs >= t 的下标（items 已升序）。 */
    public static int lowerBound(List<Item> items, int t) {
        int lo = 0, hi = items.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (items.get(mid).timeMs < t) lo = mid + 1; else hi = mid;
        }
        return lo;
    }
}
