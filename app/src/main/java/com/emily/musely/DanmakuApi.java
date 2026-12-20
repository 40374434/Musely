package com.emily.musely;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 弹幕 API 客户端（弹弹play 兼容，LogVar danmu_api）。
 * 只发片名/集数给弹幕服务，绝不带 Emby token/服务器地址。
 * 全部同步调用，调用方放后台线程；失败抛异常由调用方静默降级。
 */
public final class DanmakuApi {
    private DanmakuApi() {}

    public static class Match {
        public long episodeId, animeId;
        public String animeTitle = "", episodeTitle = "";
    }
    public static class Anime {
        public long animeId;
        public String title = "", type = "";
        public int episodeCount;
    }
    public static class Episode {
        public long episodeId;
        public String title = "", number = "";
    }

    private static JSONObject httpJson(String method, String url, JSONObject body) throws Exception {
        HttpURLConnection c = Api.openConn(url);
        c.setConnectTimeout(8000);
        c.setReadTimeout(20000);
        c.setRequestMethod(method);
        c.setRequestProperty("User-Agent", "Musely/1.9.30 (Android)");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Accept-Encoding", "gzip");
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream os = c.getOutputStream()) {
                os.write(body.toString().getBytes("UTF-8"));
            }
        }
        int code = c.getResponseCode();
        InputStream raw = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        if (raw == null) throw new Exception("HTTP " + code);
        InputStream in = "gzip".equalsIgnoreCase(c.getContentEncoding())
            ? new java.util.zip.GZIPInputStream(raw) : raw;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        byte[] chunk = new byte[16384];
        int n, total = 0;
        while ((n = in.read(chunk)) > 0) {
            total += n;
            if (total > 32 * 1024 * 1024) throw new Exception("弹幕数据过大");
            buf.write(chunk, 0, n);
        }
        in.close();
        if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
        return new JSONObject(buf.toString("UTF-8"));
    }

    /** POST /api/v2/match（fileNameOnly，不算文件 hash 不抢带宽）。无命中返回 null。 */
    public static Match match(String base, String fileName) throws Exception {
        JSONObject body = new JSONObject()
            .put("fileName", fileName)
            .put("matchMode", "fileNameOnly");
        JSONObject o = httpJson("POST", base + "/api/v2/match", body);
        JSONArray ms = o.optJSONArray("matches");
        if (ms == null || ms.length() == 0) return null;
        JSONObject m = ms.optJSONObject(0);
        if (m == null || m.optLong("episodeId") == 0) return null;
        Match r = new Match();
        r.episodeId = m.optLong("episodeId");
        r.animeId = m.optLong("animeId");
        r.animeTitle = m.optString("animeTitle");
        r.episodeTitle = m.optString("episodeTitle");
        return r;
    }

    /** GET /api/v2/search/anime?keyword= 手动搜索第一步。 */
    public static List<Anime> searchAnime(String base, String keyword) throws Exception {
        String url = base + "/api/v2/search/anime?keyword="
            + URLEncoder.encode(keyword, "UTF-8");
        JSONObject o = httpJson("GET", url, null);
        List<Anime> out = new ArrayList<>();
        JSONArray arr = o.optJSONArray("animes");
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 30; i++) {
            JSONObject a = arr.optJSONObject(i);
            if (a == null || a.optLong("animeId") == 0) continue;
            Anime r = new Anime();
            r.animeId = a.optLong("animeId");
            r.title = a.optString("animeTitle");
            r.type = a.optString("typeDescription", a.optString("type"));
            r.episodeCount = a.optInt("episodeCount");
            out.add(r);
        }
        return out;
    }

    /** GET /api/v2/bangumi/:animeId 手动搜索第二步：选集。 */
    public static List<Episode> episodes(String base, long animeId) throws Exception {
        JSONObject o = httpJson("GET", base + "/api/v2/bangumi/" + animeId, null);
        JSONObject bg = o.optJSONObject("bangumi");
        List<Episode> out = new ArrayList<>();
        JSONArray arr = bg == null ? null : bg.optJSONArray("episodes");
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject e = arr.optJSONObject(i);
            if (e == null || e.optLong("episodeId") == 0) continue;
            Episode r = new Episode();
            r.episodeId = e.optLong("episodeId");
            r.title = e.optString("episodeTitle");
            r.number = e.optString("episodeNumber");
            out.add(r);
        }
        return out;
    }

    /** GET /api/v2/comment/:id 拉全集弹幕，解析+排序+按密度抽稀。 */
    public static List<DanmakuLogic.Item> comments(String base, long episodeId, int cap)
            throws Exception {
        String url = base + "/api/v2/comment/" + episodeId
            + "?withRelated=true&chConvert=1";
        JSONObject o = httpJson("GET", url, null);
        JSONArray arr = o.optJSONArray("comments");
        List<DanmakuLogic.Item> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject cm = arr.optJSONObject(i);
            if (cm == null) continue;
            DanmakuLogic.Item it = DanmakuLogic.parse(cm.optString("p"), cm.optString("m"));
            if (it != null) out.add(it);
        }
        Collections.sort(out, (a, b) -> Integer.compare(a.timeMs, b.timeMs));
        return DanmakuLogic.thin(out, cap);
    }
}
