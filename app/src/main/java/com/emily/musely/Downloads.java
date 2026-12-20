package com.emily.musely;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** 离线下载：直连流下载到本地，.part 断点续传（Range），索引 downloads.json。 */
public class Downloads {
    // id -> [doneBytes, totalBytes, statusCode] 0下载中 1完成 2失败
    public static final ConcurrentHashMap<String, long[]> PROGRESS = new ConcurrentHashMap<>();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();
    private static final Set<String> CANCELLED = ConcurrentHashMap.newKeySet();
    private static final ConcurrentHashMap<String, HttpURLConnection> CONNS = new ConcurrentHashMap<>();

    public static File dir(Context c) {
        File d = new File(c.getExternalFilesDir(null), "downloads");
        if (!d.exists()) d.mkdirs();
        return d;
    }
    static File indexFile(Context c) { return new File(dir(c), "downloads.json"); }

    public static synchronized JSONArray list(Context c) {
        try {
            File f = indexFile(c);
            if (!f.exists()) return new JSONArray();
            return new JSONArray(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
        } catch (Exception e) { return new JSONArray(); }
    }
    static synchronized void saveList(Context c, JSONArray a) {
        // 原子写：临时文件 + rename，防写一半进程被杀导致索引损坏全丢
        try {
            File tmp = new File(dir(c), "downloads.json.tmp");
            java.nio.file.Files.write(tmp.toPath(), a.toString().getBytes("UTF-8"));
            if (!tmp.renameTo(indexFile(c))) {
                java.nio.file.Files.write(indexFile(c).toPath(), a.toString().getBytes("UTF-8"));
                tmp.delete();
            }
        } catch (Exception ignored) {}
    }
    static synchronized void upsert(Context c, JSONObject entry) {
        JSONArray a = list(c); JSONArray out = new JSONArray();
        out.put(entry);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && !o.optString("id").equals(entry.optString("id"))) out.put(o);
        }
        saveList(c, out);
    }
    public static synchronized void delete(Context c, String id) {
        CANCELLED.add(id); // 先取消：下载线程见标记即停，不再 upsert 复活条目
        HttpURLConnection conn = CONNS.remove(id);
        if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        JSONArray a = list(c); JSONArray out = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o == null) continue;
            if (o.optString("id").equals(id)) {
                new File(dir(c), o.optString("file")).delete();
                new File(dir(c), o.optString("file") + ".part").delete();
            } else out.put(o);
        }
        PROGRESS.remove(id);
        saveList(c, out);
    }
    /** 查某条目的下载记录（无返回 null）；PROGRESS 优先反映实时进度。 */
    public static JSONObject statusOf(Context c, String id) {
        JSONArray a = list(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && o.optString("id").equals(id)) {
                long[] pr = PROGRESS.get(id);
                if (pr != null && pr[2] == 0) {
                    try { o.put("status", "downloading").put("done", pr[0]).put("total", pr[1]); }
                    catch (Exception ignored) {}
                }
                return o;
            }
        }
        return null;
    }
    public static boolean isRunning(String id) { return RUNNING.contains(id); }
    /** 取消下载但保留 .part 与索引，可断点续传（区别于 delete 全删）。 */
    public static synchronized void cancel(Context c, String id) {
        CANCELLED.add(id);
        HttpURLConnection conn = CONNS.remove(id);
        if (conn != null) try { conn.disconnect(); } catch (Exception ignored) {}
        JSONArray a = list(c);
        for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null && o.optString("id").equals(id)
                    && !o.optString("status").equals("done")) {
                long[] pr = PROGRESS.get(id);
                upsert(c, entry(id, o.optString("name"), o.optString("file"), "",
                    "failed:已取消，可续传",
                    pr != null ? pr[0] : o.optLong("done"),
                    pr != null ? pr[1] : o.optLong("total")));
                break;
            }
        }
        long[] pr = PROGRESS.get(id);
        if (pr != null) PROGRESS.put(id, new long[]{pr[0], pr[1], 2});
    }
    public static String storageText(Context c) {
        try {
            android.os.StatFs sf = new android.os.StatFs(dir(c).getPath());
            long free = sf.getAvailableBytes(), total = sf.getTotalBytes();
            long used = 0;
            File[] fs = dir(c).listFiles();
            if (fs != null) for (File f : fs) used += f.length();
            return "下载占用 " + fmtSize(used) + " · 设备可用 " + fmtSize(free) + " / 共 " + fmtSize(total);
        } catch (Exception e) { return ""; }
    }
    public static String fmtSize(long b) {
        if (b >= 1L << 30) return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
        if (b >= 1L << 20) return String.format(Locale.US, "%.0f MB", b / 1048576.0);
        return (b / 1024) + " KB";
    }

    /** 开始/继续下载。url 为直连流地址（含 api_key），ext 为容器扩展名。 */
    public static void start(Context c, String id, String name, String url, String ext) {
        if (url == null || url.isEmpty()) return;
        if (RUNNING.contains(id)) {
            // 刚取消、旧线程还没退出就点续传：等它退出后自动重新入队，不吞掉这次点击
            if (CANCELLED.contains(id)) new Thread(() -> {
                for (int i = 0; i < 20 && RUNNING.contains(id); i++)
                    try { Thread.sleep(250); } catch (Exception ignored) {}
                if (!RUNNING.contains(id)) start(c, id, name, url, ext);
            }).start();
            return;
        }
        CANCELLED.remove(id);
        // ext 来自服务器 Container，必须消毒防路径穿越
        String safeExt = ext == null ? "" : ext.toLowerCase(Locale.US).replaceAll("[^a-z0-9]", "");
        if (safeExt.isEmpty() || safeExt.length() > 8) safeExt = "mkv";
        String file = id.replaceAll("[^A-Za-z0-9_-]", "_") + "." + safeExt;
        try {
            upsert(c, new JSONObject().put("id", id).put("name", name).put("file", file)
                .put("url", "").put("status", "downloading").put("time", System.currentTimeMillis()));
        } catch (Exception ignored) {}
        RUNNING.add(id);
        POOL.execute(() -> {
            File part = new File(dir(c), file + ".part");
            File dest = new File(dir(c), file);
            try {
                long done = part.exists() ? part.length() : 0;
                HttpURLConnection conn = Api.openConn(url); // 走代理（含 SOCKS5 认证），此前直连
                CONNS.put(id, conn);
                conn.setConnectTimeout(15000); conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", Api.UA);
                conn.setInstanceFollowRedirects(true);
                if (done > 0) conn.setRequestProperty("Range", "bytes=" + done + "-");
                int code = conn.getResponseCode();
                if (code == 416) { // Range 越界：仅当 part 非空才视为已下完
                    if (!part.exists() || part.length() == 0) throw new IOException("HTTP 416 且无本地数据");
                    if (dest.exists()) dest.delete();
                    if (!part.renameTo(dest)) throw new IOException("文件落盘失败");
                    finish(c, id, name, file, url, "done", dest.length(), dest.length());
                    return;
                }
                if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                boolean append = code == 206 && done > 0;
                if (!append) done = 0;
                long total = conn.getContentLengthLong();
                if (total > 0) total += done;
                PROGRESS.put(id, new long[]{done, total, 0});
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new FileOutputStream(part, append)) {
                    byte[] buf = new byte[65536]; int n; long lastSave = System.currentTimeMillis();
                    while ((n = in.read(buf)) > 0) {
                        if (CANCELLED.contains(id)) throw new IOException("已取消");
                        out.write(buf, 0, n); done += n;
                        PROGRESS.put(id, new long[]{done, total, 0});
                        if (!CANCELLED.contains(id)
                                && System.currentTimeMillis() - lastSave > 5000) {
                            lastSave = System.currentTimeMillis();
                            upsert(c, entry(id, name, file, url, "downloading", done, total));
                        }
                    }
                }
                if (CANCELLED.contains(id)) throw new IOException("已取消");
                // 断流校验：已知总长时下不满不许标完成（保留 .part 可续传）
                if (total > 0 && done < total)
                    throw new IOException("连接中断，已下 " + done + "/" + total + "，可续传");
                if (dest.exists()) dest.delete();
                if (!part.renameTo(dest)) throw new IOException("文件落盘失败");
                finish(c, id, name, file, url, "done", dest.length(), dest.length());
            } catch (Exception e) {
                if (CANCELLED.contains(id)) return; // 已删除：不写回索引
                long[] p = PROGRESS.get(id);
                PROGRESS.put(id, new long[]{p == null ? 0 : p[0], p == null ? 0 : p[1], 2});
                upsert(c, entry(id, name, file, url, "failed:" + e.getMessage(),
                    part.exists() ? part.length() : 0, p == null ? 0 : p[1]));
            } finally { RUNNING.remove(id); CONNS.remove(id); }
        });
    }
    static JSONObject entry(String id, String name, String file, String url, String status, long done, long total) {
        try {
            return new JSONObject().put("id", id).put("name", name).put("file", file).put("url", "") // 不落盘含令牌 URL，续传现拼
                .put("status", status).put("done", done).put("total", total)
                .put("time", System.currentTimeMillis());
        } catch (Exception e) { return new JSONObject(); }
    }
    static void finish(Context c, String id, String name, String file, String url, String status, long done, long total) {
        PROGRESS.put(id, new long[]{done, total, 1});
        upsert(c, entry(id, name, file, url, status, done, total));
    }
}
