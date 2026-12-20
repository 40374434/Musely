package com.emily.musely;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * TMDB 预告 + 多平台评分（TMDB / OMDb 的 IMDb·烂番茄·Metacritic）。
 * 用户自备 Key 填了才启用：无 Key 或条目无 ProviderIds 时直接回调空结果，
 * 不发请求、不编数据。请求走 Api.openConn（跟随代理含 SOCKS5 认证），
 * 绝不带 Emby token。结果按 服务器+条目+Key 指纹 内存缓存，详情页重进不重拉。
 */
public class Tmdb {
    public interface Cb { void ok(JSONObject result); }

    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Map<String, JSONObject> CACHE =
        Collections.synchronizedMap(new LinkedHashMap<String, JSONObject>() {
            protected boolean removeEldestEntry(Map.Entry<String, JSONObject> e) {
                return size() > 64;
            }
        });

    public static String providerId(JSONObject item, String name) {
        JSONObject ids = item == null ? null : item.optJSONObject("ProviderIds");
        if (ids == null) return "";
        String v = ids.optString(name, "");
        if (!v.isEmpty()) return v;
        // 不同服务器大小写不一（Tmdb/TMDB、Imdb/IMDb）
        Iterator<String> it = ids.keys();
        while (it.hasNext()) {
            String k = it.next();
            if (k.equalsIgnoreCase(name)) return ids.optString(k, "");
        }
        return "";
    }

    /** 是否值得发请求：电影/剧集且（有 TMDB Key+TMDB 号，或有 OMDb Key+IMDb 号） */
    public static boolean canFetch(Context c, JSONObject item) {
        if (item == null) return false;
        String type = item.optString("Type");
        if (!type.equals("Movie") && !type.equals("Series")) return false;
        boolean tmdb = !Settings.tmdbApiKey(c).isEmpty()
            && !providerId(item, "Tmdb").isEmpty();
        boolean omdb = !Settings.omdbApiKey(c).isEmpty()
            && providerId(item, "Imdb").startsWith("tt");
        return tmdb || omdb;
    }

    /**
     * 结果 JSONObject：trailers=[{name,url,site,type,official}]、
     * tmdbRating/imdbRating(double, 无=-1)、rotten/metacritic(int, 无=-1)、
     * ratingText（Extras.multiRatingText 拼好，可能为空串）。
     * 任何失败都回调空结果（详情页静默不显示），不弹错打扰浏览。
     */
    public static void fetch(Context c, JSONObject item, Cb cb) {
        final Context app = c.getApplicationContext();
        final String type = item.optString("Type");
        final String tmdbId = providerId(item, "Tmdb");
        final String imdbId0 = providerId(item, "Imdb");
        final String tmdbKey = Settings.tmdbApiKey(c);
        final String omdbKey = Settings.omdbApiKey(c);
        final String cacheKey = Api.server + "|" + item.optString("Id") + "|"
            + (tmdbKey.isEmpty() ? 0 : tmdbKey.hashCode()) + "|"
            + (omdbKey.isEmpty() ? 0 : omdbKey.hashCode());
        JSONObject hit = CACHE.get(cacheKey);
        if (hit != null) { Ui.main(() -> cb.ok(hit)); return; }
        POOL.execute(() -> {
            JSONObject result = emptyResult();
            String imdbId = imdbId0;
            try {
                if (!tmdbKey.isEmpty() && !tmdbId.isEmpty()) {
                    JSONObject detail = getJson(Extras.tmdbDetailUrl(
                        type.equals("Series") ? "tv" : "movie", tmdbId, tmdbKey, "zh-CN"),
                        tmdbKey);
                    if (detail != null) {
                        double vote = detail.optDouble("vote_average", -1);
                        if (vote > 0 && detail.optInt("vote_count", 0) > 0)
                            result.put("tmdbRating", vote);
                        JSONObject ext = detail.optJSONObject("external_ids");
                        if (imdbId.isEmpty() && ext != null)
                            imdbId = ext.optString("imdb_id", "");
                        if (imdbId.isEmpty()) imdbId = detail.optString("imdb_id", "");
                        JSONArray trailers = parseTrailers(detail);
                        if (trailers.length() == 0) {
                            // 中文无预告时再查英文版，只多这一次请求
                            JSONObject en = getJson(Extras.tmdbDetailUrl(
                                type.equals("Series") ? "tv" : "movie", tmdbId, tmdbKey, "en-US"),
                                tmdbKey);
                            if (en != null) trailers = parseTrailers(en);
                        }
                        result.put("trailers", trailers);
                    }
                }
                if (!omdbKey.isEmpty() && imdbId.startsWith("tt")) {
                    JSONObject om = getJson(Extras.omdbUrl(imdbId, omdbKey), "");
                    if (om != null && om.optBoolean("Response", false)) {
                        double imdb = parseDouble(om.optString("imdbRating", ""));
                        if (imdb > 0) result.put("imdbRating", imdb);
                        int meta = parseInt(om.optString("Metascore", ""));
                        if (meta >= 0) result.put("metacritic", meta);
                        JSONArray ratings = om.optJSONArray("Ratings");
                        if (ratings != null) for (int i = 0; i < ratings.length(); i++) {
                            JSONObject r = ratings.optJSONObject(i);
                            if (r == null) continue;
                            String src = r.optString("Source"), val = r.optString("Value");
                            if (src.equals("Rotten Tomatoes")) {
                                int rt = parseInt(val.replace("%", ""));
                                if (rt >= 0) result.put("rotten", rt);
                            } else if (src.equals("Internet Movie Database")
                                    && result.optDouble("imdbRating", -1) < 0) {
                                double v = parseDouble(val.split("/")[0]);
                                if (v > 0) result.put("imdbRating", v);
                            } else if (src.equals("Metacritic")
                                    && result.optInt("metacritic", -1) < 0) {
                                int v = parseInt(val.split("/")[0]);
                                if (v >= 0) result.put("metacritic", v);
                            }
                        }
                    }
                }
                result.put("ratingText", Extras.multiRatingText(
                    result.optDouble("tmdbRating", -1), result.optDouble("imdbRating", -1),
                    result.optInt("rotten", -1), result.optInt("metacritic", -1)));
            } catch (Exception ignored) {}
            CACHE.put(cacheKey, result);
            final JSONObject out = result;
            Ui.main(() -> cb.ok(out));
        });
    }

    static JSONObject emptyResult() {
        try {
            return new JSONObject().put("trailers", new JSONArray())
                .put("tmdbRating", -1).put("imdbRating", -1)
                .put("rotten", -1).put("metacritic", -1).put("ratingText", "");
        } catch (Exception e) { return new JSONObject(); }
    }

    static JSONArray parseTrailers(JSONObject detail) {
        JSONArray out = new JSONArray();
        JSONObject videos = detail.optJSONObject("videos");
        JSONArray results = videos == null ? null : videos.optJSONArray("results");
        if (results == null) return out;
        List<JSONObject> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < results.length(); i++) {
            JSONObject v = results.optJSONObject(i);
            if (v == null) continue;
            String site = v.optString("site"), key = v.optString("key");
            String url = Extras.trailerWatchUrl(site, key);
            if (url.isEmpty() || !seen.add(site + ":" + key)) continue;
            String type = v.optString("type");
            if (!type.equalsIgnoreCase("Trailer") && !type.equalsIgnoreCase("Teaser")
                    && !type.equalsIgnoreCase("Clip")) continue;
            try {
                list.add(new JSONObject()
                    .put("name", v.optString("name", "预告片"))
                    .put("url", url).put("site", site).put("type", type)
                    .put("official", v.optBoolean("official", false))
                    .put("score", Extras.trailerScore(type,
                        v.optBoolean("official", false), site,
                        v.optString("iso_639_1", ""))));
            } catch (Exception ignored) {}
        }
        list.sort((a, b) -> Integer.compare(b.optInt("score"), a.optInt("score")));
        for (int i = 0; i < Math.min(8, list.size()); i++) out.put(list.get(i));
        return out;
    }

    static JSONObject getJson(String url, String tmdbKey) {
        if (url == null || url.isEmpty()) return null;
        try {
            HttpURLConnection conn = Api.openConn(url);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("User-Agent", Api.UA);
            conn.setRequestProperty("Accept", "application/json");
            if (Extras.isTmdbV4Token(tmdbKey))
                conn.setRequestProperty("Authorization", "Bearer " + tmdbKey.trim());
            int code = conn.getResponseCode();
            InputStream in = code >= 200 && code < 300
                ? conn.getInputStream() : conn.getErrorStream();
            if (in == null) return null;
            String txt;
            try (InputStream is = in) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[8192]; int n;
                while ((n = is.read(buf)) > 0) {
                    b.write(buf, 0, n);
                    if (b.size() > 2 * 1024 * 1024) return null; // 防异常响应
                }
                txt = b.toString(StandardCharsets.UTF_8.name());
            }
            if (code < 200 || code >= 300) return null;
            return new JSONObject(txt);
        } catch (Exception e) { return null; }
    }

    static double parseDouble(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return -1; }
    }
    static int parseInt(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; }
    }
}
