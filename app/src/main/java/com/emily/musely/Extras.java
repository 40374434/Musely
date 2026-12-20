package com.emily.musely;

import java.util.List;
import java.util.Locale;

/**
 * 1.6.1 纯逻辑：预告片分类、评分来源标注、下载状态、字幕源状态、
 * 字幕缓存序列化、scrub 上限、章节定位。无 Android 依赖，可单测真编译运行。
 */
public class Extras {
    // ---- 预告片 ----
    /** direct=可走现有播放器直链；youtube/web=只能交系统应用打开；""=无效 */
    public static String trailerKind(String url) {
        if (url == null) return "";
        String u = url.trim().toLowerCase(Locale.US);
        if (!u.startsWith("http://") && !u.startsWith("https://")) return "";
        String path = u.split("[?#]")[0];
        if (path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm")
                || path.endsWith(".mov") || path.endsWith(".m3u8") || path.endsWith(".mpd"))
            return "direct";
        if (u.contains("youtube.com/") || u.contains("youtu.be/")) return "youtube";
        return "web";
    }
    public static String trailerSourceLabel(String url, boolean local) {
        if (local) return "本地预告";
        String k = trailerKind(url);
        if (k.equals("youtube")) return "远程预告 · YouTube";
        if (k.equals("direct")) return "远程预告 · 直链";
        return "远程预告";
    }

    // ---- 评分来源：服务器字段不能证实 IMDb/烂番茄时只标「服务器评分」，不编多平台 ----
    public static String ratingText(double community, double critic) {
        StringBuilder sb = new StringBuilder();
        if (community > 0) sb.append("服务器评分 ★ ")
            .append(String.format(Locale.US, "%.1f", community));
        if (critic > 0) sb.append(sb.length() > 0 ? "    " : "服务器评分 ")
            .append("影评 ").append((int) critic).append("%");
        return sb.toString();
    }

    // ---- 下载状态短标签（剧集卡/季按钮用）；无记录返回 "" ----
    public static String downloadStateLabel(String status, long done, long total) {
        if (status == null || status.isEmpty()) return "";
        if (status.equals("done")) return "已下载";
        if (status.startsWith("failed")) return "下载失败·可续传";
        if (total > 0 && done >= 0) return "下载中 " + Math.min(100, done * 100 / total) + "%";
        return "下载中";
    }
    public static String seasonDownloadSummary(int queued, int skippedDone, int skippedStrm, int failed) {
        StringBuilder sb = new StringBuilder();
        if (queued > 0) sb.append("已加入下载 ").append(queued).append(" 集");
        if (skippedDone > 0) sb.append(sb.length() > 0 ? "，" : "").append("跳过已下载/下载中 ")
            .append(skippedDone).append(" 集");
        if (skippedStrm > 0) sb.append(sb.length() > 0 ? "，" : "").append("STRM 远程源跳过 ")
            .append(skippedStrm).append(" 集");
        if (failed > 0) sb.append(sb.length() > 0 ? "，" : "").append("获取失败 ")
            .append(failed).append(" 集");
        return sb.length() == 0 ? "本季没有可下载的剧集" : sb.toString();
    }

    // ---- 字幕缓存：SRT 序列化 + 内容哈希（翻译缓存按源文哈希命中，不重复翻译） ----
    public static String srtText(List<long[]> times, List<String> texts) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(times.size(), texts.size());
        for (int i = 0; i < n; i++) {
            long[] t = times.get(i);
            sb.append(i + 1).append("\n")
              .append(srtTime(t[0])).append(" --> ").append(srtTime(Math.max(t[0], t[1]))).append("\n")
              .append(texts.get(i)).append("\n\n");
        }
        return sb.toString();
    }
    static String srtTime(long ms) {
        if (ms < 0) ms = 0;
        return String.format(Locale.US, "%02d:%02d:%02d,%03d",
            ms / 3600000, (ms / 60000) % 60, (ms / 1000) % 60, ms % 1000);
    }
    public static String contentHash(List<String> texts) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            for (String s : texts) {
                md.update(s.getBytes("UTF-8"));
                md.update((byte) 0);
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 6; i++) sb.append(String.format(Locale.US, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { return "nohash"; }
    }

    // ---- scrub 上限：不许落到片尾触发 ENDED 跳集（与 seekBy 一致留 3 秒） ----
    public static long scrubCap(long targetMs, long durMs) {
        long t = Math.max(0, targetMs);
        if (durMs > 3000) t = Math.min(t, durMs - 3000);
        else if (durMs > 0) t = Math.min(t, durMs);
        return t;
    }
    // ---- 章节定位：目标时刻之前最近且有图的章节（不假设服务器按序返回） ----
    public static int chapterIndexAt(long[] startsMs, boolean[] hasImage, long targetMs) {
        int best = -1; long bestStart = -1;
        if (startsMs == null) return -1;
        for (int i = 0; i < startsMs.length; i++) {
            boolean img = hasImage == null || (i < hasImage.length && hasImage[i]);
            if (img && startsMs[i] <= targetMs && startsMs[i] >= bestStart) {
                best = i; bestStart = startsMs[i];
            }
        }
        return best;
    }
    // ---- 章节定位（最近）：scrub 预览取时间上最近的有图章节，比只取之前更密；
    // 调用方须把章节图实际时刻标出来，图与目标差太远时不假装是当前帧 ----
    public static int nearestChapterIndex(long[] startsMs, boolean[] hasImage, long targetMs) {
        int best = -1; long bestDiff = Long.MAX_VALUE;
        if (startsMs == null) return -1;
        for (int i = 0; i < startsMs.length; i++) {
            boolean img = hasImage == null || (i < hasImage.length && hasImage[i]);
            if (!img || startsMs[i] == Long.MAX_VALUE) continue;
            long diff = Math.abs(startsMs[i] - targetMs);
            if (diff < bestDiff) { bestDiff = diff; best = i; }
        }
        return best;
    }

    // ---- Trickplay 瓦片数学（Jellyfin 10.9+）----
    // 清单 Trickplay[mediaSourceId][width] = {Width,Height,TileWidth,TileHeight,
    // ThumbnailCount,Interval(ms)}；瓦片图 /Videos/{id}/Trickplay/{width}/{index}.jpg
    // 一张是 TileWidth×TileHeight 张缩略图的拼图，按行优先排。
    // 返回 {tileIndex, col, row, thumbIndex, thumbTimeMs}，参数不合法返回 null。
    public static long[] trickplayTile(long targetMs, long intervalMs, int thumbCount,
            int tileW, int tileH) {
        if (intervalMs <= 0 || thumbCount <= 0 || tileW <= 0 || tileH <= 0) return null;
        long idx = Math.max(0, targetMs) / intervalMs;
        if (idx >= thumbCount) idx = thumbCount - 1;
        long perTile = (long) tileW * tileH;
        long tile = idx / perTile;
        long inTile = idx % perTile;
        return new long[]{tile, inTile % tileW, inTile / tileW, idx, idx * intervalMs};
    }
    // 从可用宽度里挑最接近目标宽度的（优先不小于目标的最小者，没有则最大者）
    public static int pickTrickplayWidth(int[] widths, int want) {
        int best = -1;
        if (widths == null) return -1;
        for (int w : widths) {
            if (w <= 0) continue;
            if (w >= want && (best < 0 || best < want || w < best)) best = w;
            else if (best < 0 || (best < want && w > best)) best = w;
        }
        return best;
    }

    // ---- 代理地址解析：host:port / user:pass@host:port / socks5://user:pass@host:port
    // / [::1]:1080。返回 {host, port, user, pass}，不合法返回 null。user/pass 做 % 解码 ----
    public static String[] parseProxySpec(String spec) {
        if (spec == null) return null;
        String s = spec.trim();
        if (s.isEmpty()) return null;
        int scheme = s.indexOf("://");
        if (scheme >= 0) s = s.substring(scheme + 3);
        int slash = s.indexOf('/');
        if (slash >= 0) s = s.substring(0, slash);
        String user = "", pass = "";
        int at = s.lastIndexOf('@');
        if (at >= 0) {
            String ui = s.substring(0, at);
            s = s.substring(at + 1);
            int colon = ui.indexOf(':');
            if (colon >= 0) { user = pctDecode(ui.substring(0, colon)); pass = pctDecode(ui.substring(colon + 1)); }
            else user = pctDecode(ui);
        }
        String host; int port;
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close < 0) return null;
            host = s.substring(1, close);
            String rest = s.substring(close + 1);
            if (!rest.startsWith(":")) return null;
            try { port = Integer.parseInt(rest.substring(1)); } catch (Exception e) { return null; }
        } else {
            int colon = s.lastIndexOf(':');
            if (colon <= 0) return null;
            host = s.substring(0, colon);
            try { port = Integer.parseInt(s.substring(colon + 1)); } catch (Exception e) { return null; }
        }
        if (host.isEmpty() || port <= 0 || port > 65535) return null;
        return new String[]{host, String.valueOf(port), user, pass};
    }
    static String pctDecode(String s) {
        try { return java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8"); }
        catch (Exception e) { return s; }
    }
    static String pctEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8")
                .replace("+", "%20").replace("%7E", "~");
        } catch (Exception e) { return s; }
    }
    // 组代理 URL（给 MPV http-proxy 用）；user 为空则不带凭据段
    public static String proxyUrl(String scheme, String host, int port, String user, String pass) {
        String h = host != null && host.contains(":") && !host.startsWith("[")
            ? "[" + host + "]" : host;
        StringBuilder sb = new StringBuilder(scheme).append("://");
        if (user != null && !user.isEmpty()) {
            sb.append(pctEncode(user));
            if (pass != null && !pass.isEmpty()) sb.append(':').append(pctEncode(pass));
            sb.append('@');
        }
        return sb.append(h).append(':').append(port).toString();
    }

    // ---- TMDB / OMDb（用户自备 Key，填了才启用；无 Key 不编数据）----
    // TMDB v4 Read Access Token 是 JWT（eyJ 开头），走 Authorization: Bearer；
    // v3 API Key 是 32 位十六进制，走 api_key 查询参数。两者都认。
    public static boolean isTmdbV4Token(String key) {
        return key != null && key.trim().startsWith("eyJ") && key.trim().length() > 40;
    }
    // type: movie / tv。一次拿详情+预告+外部 ID（补 IMDb 号给 OMDb 用）
    public static String tmdbDetailUrl(String type, String tmdbId, String key, String lang) {
        if (tmdbId == null || tmdbId.trim().isEmpty()) return "";
        String base = "https://api.themoviedb.org/3/" + ("tv".equals(type) ? "tv" : "movie")
            + "/" + tmdbId.trim() + "?append_to_response=videos,external_ids&language="
            + (lang == null || lang.isEmpty() ? "zh-CN" : lang);
        if (key != null && !key.trim().isEmpty() && !isTmdbV4Token(key))
            base += "&api_key=" + pctEncode(key.trim());
        return base;
    }
    public static String omdbUrl(String imdbId, String key) {
        if (imdbId == null || !imdbId.trim().startsWith("tt")
                || key == null || key.trim().isEmpty()) return "";
        return "https://www.omdbapi.com/?i=" + pctEncode(imdbId.trim())
            + "&apikey=" + pctEncode(key.trim());
    }
    // 多平台评分行：有源才显，-1/0 表示无数据直接跳过，绝不补假数
    public static String multiRatingText(double tmdb, double imdb, int rotten, int metacritic) {
        StringBuilder sb = new StringBuilder();
        if (tmdb > 0) sb.append("TMDB ★ ").append(String.format(Locale.US, "%.1f", tmdb));
        if (imdb > 0) sb.append(sb.length() > 0 ? "    " : "")
            .append("IMDb ").append(String.format(Locale.US, "%.1f", imdb));
        if (rotten >= 0) sb.append(sb.length() > 0 ? "    " : "")
            .append("烂番茄 ").append(rotten).append('%');
        if (metacritic >= 0) sb.append(sb.length() > 0 ? "    " : "")
            .append("Metacritic ").append(metacritic);
        return sb.toString();
    }
    // 预告排序分：正式预告 > 先导 > 片段，官方加分，中文加分，YouTube 优先于 Vimeo
    public static int trailerScore(String type, boolean official, String site, String lang) {
        int s = 0;
        String t = type == null ? "" : type;
        if (t.equalsIgnoreCase("Trailer")) s += 100;
        else if (t.equalsIgnoreCase("Teaser")) s += 60;
        else if (t.equalsIgnoreCase("Clip")) s += 20;
        else if (t.equalsIgnoreCase("Featurette")) s += 10;
        if (official) s += 30;
        if ("zh".equals(lang)) s += 15;
        if (site != null && site.equalsIgnoreCase("YouTube")) s += 5;
        return s;
    }
    public static String trailerWatchUrl(String site, String key) {
        if (key == null || key.trim().isEmpty()) return "";
        if (site != null && site.equalsIgnoreCase("YouTube"))
            return "https://www.youtube.com/watch?v=" + key.trim();
        if (site != null && site.equalsIgnoreCase("Vimeo"))
            return "https://vimeo.com/" + key.trim();
        return "";
    }

    // ---- AI 翻译编号解析：容忍 markdown/冒号/括号/续行/无编号等行数输出 ----
    public static int applyAiNumbered(String content, java.util.List<String> out, int start, int end) {
        if (content == null) return 0;
        String txt = content.replaceAll("(?s)<think>.*?</think>", "")
            .replace("```", "").trim();
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            "^\\s*(?:\\*\\*)?\\[?(\\d{1,4})\\]?\\s*(?:[.、):：]\\s*)?(?:\\*\\*)?\\s*(.+)$");
        int applied = 0; int last = -1;
        java.util.List<String> plain = new java.util.ArrayList<>();
        for (String raw : txt.split("\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            java.util.regex.Matcher m = p.matcher(line);
            if (m.find()) {
                int n = Integer.parseInt(m.group(1));
                int idx = (n >= 1 && n <= end - start) ? start + n - 1
                    : (n >= start + 1 && n <= end) ? n - 1 : -1;
                String v = m.group(2).trim();
                if (idx >= start && idx < end && !v.isEmpty()) {
                    out.set(idx, v); applied++; last = idx;
                } else last = -1;
            } else if (last >= 0) {
                out.set(last, out.get(last) + " " + line); // 续行拼回上一条
            } else plain.add(line);
        }
        if (applied == 0 && plain.size() == end - start) {
            for (int i = 0; i < plain.size(); i++) out.set(start + i, plain.get(i));
            applied = plain.size();
        }
        return applied;
    }

    // ---- 服务器卡片：延迟分级 / 资源统计 / 上次连接 ----
    public static String latencyLabel(long ms) {
        if (ms < 0) return "延迟 —";
        return "延迟 " + ms + " ms";
    }
    public static int latencyColor(long ms) {
        if (ms < 0) return 0xFFA7A7B3;
        if (ms < 100) return 0xFF4ADE80;
        if (ms < 300) return 0xFFFACC15;
        if (ms < 800) return 0xFFFB923C;
        return 0xFFF87171;
    }
    public static String countsLabel(long movie, long series, long episode) {
        if (movie < 0 && series < 0 && episode < 0) return "资源统计 —";
        return "电影 " + Math.max(0, movie) + " · 剧集 " + Math.max(0, series)
            + " · 单集 " + Math.max(0, episode);
    }
    public static String lastAtLabel(long atMs, long nowMs) {
        if (atMs <= 0) return "上次连接 —";
        long d = Math.max(0, nowMs - atMs);
        if (d < 60_000) return "上次连接 刚刚";
        if (d < 3600_000) return "上次连接 " + (d / 60_000) + " 分钟前";
        if (d < 86400_000) return "上次连接 " + (d / 3600_000) + " 小时前";
        return "上次连接 " + (d / 86400_000) + " 天前";
    }
}
