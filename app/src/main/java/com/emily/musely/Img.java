package com.emily.musely;

import android.graphics.*;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.*;
import java.security.MessageDigest;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.*;

public class Img {
    // 内存缓存按堆封顶（1/10 堆，8~32MB）：192MB 堆约 19MB。显示中的图不靠缓存保活，
    // 缓存再大只会和页面 Bitmap 叠加把堆顶爆（1.8.2 首页 OOM 教训）
    private static final int CACHE_BYTES = (int) Math.max(8 * 1024 * 1024,
        Math.min(32 * 1024 * 1024, Runtime.getRuntime().maxMemory() / 10));
    // 单图像素硬上限约 1.2MP（1280×720 背景 0.92MP）：再大的原图也只解到这个量级
    static final int MAX_PIXELS = 1200 * 1000;
    static final int MAX_EDGE = 1280;
    // token 头只发自家服务器：IPTV 台标/第三方图绝不外泄 Emby token
    static boolean ownServer(String url) {
        return OriginLogic.sameOrigin(url, Api.server); // origin 严格比对，防 自家域名.evil.com 前缀绕过
    }
    static void authHeaders(HttpURLConnection c, String url) {
        c.setRequestProperty("User-Agent", Api.UA);
        if (!Api.token.isEmpty() && ownServer(url)) {
            c.setRequestProperty("X-Emby-Token", Api.token);
            c.setRequestProperty("X-MediaBrowser-Token", Api.token);
            c.setRequestProperty("X-Emby-Authorization", Api.authHeader());
        }
    }
    private static final LruCache<String, Bitmap> CACHE = new LruCache<String, Bitmap>(CACHE_BYTES) {
        protected int sizeOf(String k, Bitmap b) { return b.getByteCount(); }
    };
    // 优先级队列：可见图(load)优先于预加载(prefetch)，进影库时海报不排在首页预加载后面黑半天
    static class PrioTask implements Runnable, Comparable<PrioTask> {
        final int prio; final Runnable r;
        PrioTask(int prio, Runnable r) { this.prio = prio; this.r = r; }
        public void run() { r.run(); }
        public int compareTo(PrioTask o) { return Integer.compare(o.prio, prio); }
    }
    private static final ExecutorService POOL = new ThreadPoolExecutor(4, 4, 0L,
        TimeUnit.MILLISECONDS, new PriorityBlockingQueue<>(),
        r -> { Thread t = new Thread(r, "musely-img"); t.setDaemon(true); return t; });
    static void submit(int prio, Runnable r) { POOL.execute(new PrioTask(prio, r)); }
    // 播放开始：清掉排队中的图片预加载（prio0），不与在播流抢带宽/CPU；
    // 可见图 load(prio1) 不动，免得回首页留黑卡
    public static void cancelPrefetchQueue() {
        try { ((ThreadPoolExecutor) POOL).getQueue().removeIf(t -> t instanceof PrioTask && ((PrioTask) t).prio <= 0); }
        catch (Throwable ignored) {}
    }
    private static final java.util.Set<String> INFLIGHT =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    // 预加载（下一张 Hero/下一行海报）：只暖缓存，不绑 View
    public static void prefetch(android.content.Context ctx, String url) {
        if (url == null || url.isEmpty() || CACHE.get(url) != null || INFLIGHT.contains(url)) return;
        INFLIGHT.add(url);
        submit(0, () -> {
            try {
                File f = diskFileCtx(ctx, url);
                if (f != null && f.exists() && f.length() > 0) {
                    Bitmap b = decodeDownsampled(new FileInputStream(f), MAX_EDGE);
                    if (b != null) { CACHE.put(url, b); return; }
                    f.delete();
                }
                HttpURLConnection c = Api.openConn(url);
                authHeaders(c, url);
                c.setConnectTimeout(8000); c.setReadTimeout(15000);
                if (c.getResponseCode() < 200 || c.getResponseCode() >= 300) return;
                try (InputStream in = c.getInputStream()) {
                    byte[] data = readAll(in);
                    Bitmap b = data == null ? null : decodeDownsampled(data, MAX_EDGE);
                    if (b != null) {
                        CACHE.put(url, b);
                        if (f != null) try { f.getParentFile().mkdirs();
                            try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(data); }
                        } catch (Exception ignored) {}
                    }
                }
            } catch (OutOfMemoryError oom) { CACHE.evictAll(); System.gc();
            } catch (Exception ignored) {
            } finally { INFLIGHT.remove(url); }
        });
    }
    static void setBitmapFade(ImageView iv, Bitmap b) {
        // 不做 alpha 淡入：动画被回收/detach 取消时会停在 alpha=0，图已加载却全黑
        iv.animate().cancel();
        iv.setAlpha(1f);
        iv.setImageBitmap(b);
    }
    public static void load(ImageView iv, String url, String fallbackUrl) {
        loadInternal(iv, url, fallbackUrl);
    }
    public static void load(ImageView iv, String url) { loadInternal(iv, url, null); }
    static void loadInternal(ImageView iv, String url, String fallbackUrl) {
        loadInternal(iv, url, fallbackUrl, false);
    }
    static void loadInternal(ImageView iv, String url, String fallbackUrl, boolean retried) {
        iv.setTag(url);
        Bitmap hit = CACHE.get(url);
        if (hit != null) { iv.setImageBitmap(hit); return; }
        iv.setImageBitmap(null);
        if (!INFLIGHT.add(url)) { // 已有同图在拉：主线程定时查缓存，不占图片线程池睡觉堵队列
            waitForCached(iv, url, fallbackUrl, 0);
            return;
        }
        submit(1, () -> {
            try { loadFetch(iv, url, fallbackUrl, retried); } finally { INFLIGHT.remove(url); }
        });
    }
    static void waitForCached(ImageView iv, String url, String fallbackUrl, int tries) {
        if (!url.equals(iv.getTag())) return;
        Bitmap b = CACHE.get(url);
        if (b != null) { setBitmapFade(iv, b); return; }
        if (tries >= 24) { loadInternal(iv, url, fallbackUrl); return; }
        new android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed(() -> waitForCached(iv, url, fallbackUrl, tries + 1), 150);
    }
    static void loadFetch(ImageView iv, String url, String fallbackUrl, boolean retried) {
            try {
                int targetEdge = iv.getWidth() > 0 ? Math.min(MAX_EDGE, Math.max(320, iv.getWidth())) : 800; // 按显示宽解码，不再×2（Hero 曾解 3400px 原图）
                java.util.regex.Matcher mw = java.util.regex.Pattern.compile("maxWidth=(\\d+)").matcher(url);
                if (mw.find()) targetEdge = Math.min(targetEdge, Math.max(240, Integer.parseInt(mw.group(1)))); // 海报请求400就只解400，不解800占堆拖慢队列
                File cacheFile = diskFile(iv, url);
                if (cacheFile != null && cacheFile.exists() && cacheFile.length() > 0) {
                    Bitmap b = null;
                    try { b = decodeDownsampled(new FileInputStream(cacheFile), targetEdge); } catch (Exception ignored) {}
                    if (b != null) { CACHE.put(url, b); final Bitmap fb = b;
                        Ui.main(() -> { if (url.equals(iv.getTag())) setBitmapFade(iv, fb); }); return; }
                    cacheFile.delete(); // 损坏/失败残留不入缓存，删掉重新拉
                }
                HttpURLConnection c = Api.openConn(url);
                authHeaders(c, url);
                c.setConnectTimeout(8000); c.setReadTimeout(15000);
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code);
                try (InputStream in = c.getInputStream()) {
                    byte[] data = readAll(in);
                    Bitmap b = data == null ? null : decodeDownsampled(data, targetEdge);
                    if (b != null && cacheFile != null) {
                        try { cacheFile.getParentFile().mkdirs();
                            try (FileOutputStream fo = new FileOutputStream(cacheFile)) { fo.write(data); }
                        } catch (Exception ignored) {}
                    }
                    if (b != null) { CACHE.put(url, b); Ui.main(() -> { if (url.equals(iv.getTag())) setBitmapFade(iv, b); }); }
                    else if (fallbackUrl != null && !fallbackUrl.equals(url)) Ui.main(() -> { if (url.equals(iv.getTag())) loadInternal(iv, fallbackUrl, null); });
                }
            } catch (OutOfMemoryError oom) {
                CACHE.evictAll(); System.gc(); // 不崩：清缓存保首页，下次焦点回来重拉小图
            } catch (Exception e) {
                if (fallbackUrl != null && !fallbackUrl.equals(url))
                    Ui.main(() -> { if (url.equals(iv.getTag())) loadInternal(iv, fallbackUrl, null); });
                else if (!retried) // 无回退时延迟重试一次，瞬时失败不留黑卡
                    new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                        if (url.equals(iv.getTag())) loadInternal(iv, url, null, true);
                    }, 1200);
            }
            pruneDisk(iv.getContext());
    }
    // Trickplay 瓦片裁剪：整张拼图只下一次进磁盘缓存，按矩形区域解码出单张缩略图，
    // 不把 3200×1800 整图解进内存。rect 为拼图内像素坐标。
    public static void loadRegion(ImageView iv, String url, int left, int top, int right, int bottom) {
        String key = url + "#" + left + "," + top + "," + right + "," + bottom;
        iv.setTag(key);
        Bitmap hit = CACHE.get(key);
        if (hit != null) { iv.setImageBitmap(hit); return; }
        submit(1, () -> {
            // 同一瓦片并发 scrub 只下一次，避免多线程写同一缓存文件写坏
            synchronized (INFLIGHT) {
                while (INFLIGHT.contains(url)) {
                    try { INFLIGHT.wait(3000); } catch (Exception ignored) { break; }
                }
                INFLIGHT.add(url);
            }
            try {
                File f = diskFileCtx(iv.getContext(), url);
                if (f == null || !f.exists() || f.length() == 0) {
                    HttpURLConnection c = Api.openConn(url);
                    authHeaders(c, url);
                    c.setConnectTimeout(8000); c.setReadTimeout(15000);
                    int code = c.getResponseCode();
                    if (code < 200 || code >= 300) return;
                    try (InputStream in = c.getInputStream()) {
                        byte[] data = readAll(in);
                        if (f != null) {
                            f.getParentFile().mkdirs();
                            try (FileOutputStream fo = new FileOutputStream(f)) { fo.write(data); }
                        }
                    }
                }
                if (f == null || !f.exists()) return;
                BitmapRegionDecoder dec = BitmapRegionDecoder.newInstance(
                    new FileInputStream(f), false);
                if (dec == null) return;
                int w = dec.getWidth(), h = dec.getHeight();
                Rect rect = new Rect(Math.max(0, Math.min(left, w - 1)),
                    Math.max(0, Math.min(top, h - 1)),
                    Math.max(1, Math.min(right, w)), Math.max(1, Math.min(bottom, h)));
                Bitmap b = dec.decodeRegion(rect, new BitmapFactory.Options());
                dec.recycle();
                if (b != null) {
                    CACHE.put(key, b);
                    Ui.main(() -> { if (key.equals(iv.getTag())) iv.setImageBitmap(b); });
                }
            } catch (OutOfMemoryError oom) { CACHE.evictAll(); System.gc();
            } catch (Exception ignored) {
            } finally {
                synchronized (INFLIGHT) { INFLIGHT.remove(url); INFLIGHT.notifyAll(); }
            }
        });
    }
    public static void clear() { CACHE.evictAll(); }
    // 系统内存告警分级 trim：先砍半，严重时全清，赶在 OOM 前
    public static void trim(int level) {
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE) CACHE.evictAll();
        else if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || level == android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            CACHE.trimToSize(CACHE_BYTES / 2);
    }
    // 真清除：内存+磁盘一起清（此前只清内存，设置里说已清除是假的）
    public static void clearAll(android.content.Context ctx) {
        CACHE.evictAll();
        submit(0, () -> {
            try {
                File d = new File(ctx.getCacheDir(), "img");
                File[] fs = d.listFiles();
                if (fs != null) for (File f : fs) f.delete();
            } catch (Exception ignored) {}
        });
    }
    // 磁盘配额 200MB 按 mtime 淘汰最旧，写新图后偶发触发
    private static volatile long lastPruneMs = 0;
    static void pruneDisk(android.content.Context ctx) {
        long now = System.currentTimeMillis();
        if (now - lastPruneMs < 60000) return; // 每分钟最多扫一次目录，不每张图都 listFiles
        lastPruneMs = now;
        try {
            File d = new File(ctx.getCacheDir(), "img");
            File[] fs = d.listFiles();
            if (fs == null) return;
            long total = 0; for (File f : fs) total += f.length();
            long cap = 200L * 1024 * 1024;
            if (total <= cap) return;
            java.util.Arrays.sort(fs, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : fs) { if (total <= cap) break; total -= f.length(); f.delete(); }
        } catch (Exception ignored) {}
    }
    static File diskFile(ImageView iv, String url) { return diskFileCtx(iv.getContext(), url); }
    static File diskFileCtx(android.content.Context ctx, String url) {
        try {
            String keyUrl = url.replaceAll("([?&]api_key=)[^&]*", "$1");
            byte[] h = MessageDigest.getInstance("MD5").digest(keyUrl.getBytes("UTF-8"));
            StringBuilder sb = new StringBuilder();
            for (byte x : h) sb.append(String.format("%02x", x));
            return new File(ctx.getCacheDir(), "img/" + sb);
        } catch (Exception e) { return null; }
    }
    static byte[] readAll(InputStream in) throws Exception {
        // 限流 8MB：背景图请求已限宽 1280，超限多半异常源，不许占堆
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
            if (bo.size() > 8 * 1024 * 1024) throw new java.io.IOException("图片过大");
        }
        return bo.toByteArray();
    }
    // 降采样解码：边长+像素双上限，OOM 时清缓存加大采样重试一次，绝不把 Error 抛出去崩首页
    static Bitmap decodeDownsampled(InputStream in, int maxEdge) throws Exception {
        return decodeDownsampled(readAll(in), maxEdge);
    }
    static Bitmap decodeDownsampled(byte[] data, int maxEdge) {
        if (data == null) return null;
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int edge = Math.min(MAX_EDGE, Math.max(240, maxEdge));
        int sample = 1;
        while (Math.max(o.outWidth, o.outHeight) / sample > edge
                || (long) (o.outWidth / sample) * (o.outHeight / sample) > MAX_PIXELS) sample *= 2;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = sample;
                return BitmapFactory.decodeByteArray(data, 0, data.length, o2);
            } catch (OutOfMemoryError oom) {
                CACHE.evictAll(); System.gc(); sample *= 2; // 降一档再试，还不行返回 null 不崩
            }
        }
        return null;
    }
}
