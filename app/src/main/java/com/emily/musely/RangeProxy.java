package com.emily.musely;

import android.content.Context;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/**
 * 多路 Range 预取本地代理（1.9.30，自研）。
 * 播放器连 127.0.0.1 代理，代理按 2MB 分片向源站并行 Range 拉取
 * （最多 4 路）、稀疏缓存到 cacheDir，seek 命中缓存即回、未命中
 * 优先拉目标片并预取后续片。默认关（设置可开），公益服限流与
 * 流量考虑：并发保守、只预取播放点前方 4 片。
 * 失败回退：代理启动失败调用方直连；播放中代理拉取失败返回 502，
 * 播放器错误链会重建（调用方已备直连回退）。
 * 仅用于直连文件（非转码/HLS/本地/IPTV）。
 */
public final class RangeProxy {
    private RangeProxy() {}
    static final int SEGMENT = 2 * 1024 * 1024;
    static final int PARALLEL = 4;
    static final long CACHE_CAP = 512L * 1024 * 1024;

    private static ServerSocket server;
    private static String upstream;
    private static Map<String, String> upstreamHeaders;
    private static File cacheFile;
    private static long totalLength = -1;
    private static String contentType = "application/octet-stream";
    private static final Set<Integer> have = ConcurrentHashMap.newKeySet();
    private static final Set<Integer> fetching = ConcurrentHashMap.newKeySet();
    private static final ExecutorService pool = Executors.newFixedThreadPool(PARALLEL, r -> {
        Thread t = new Thread(r, "musely-range"); t.setDaemon(true); return t;
    });
    private static volatile boolean running = false;

    public static synchronized String start(Context ctx, String url, Map<String, String> headers) throws Exception {
        stop();
        upstream = url;
        upstreamHeaders = headers;
        File dir = new File(ctx.getCacheDir(), "range");
        if (!dir.exists()) dir.mkdirs();
        trimCache(dir);
        cacheFile = new File(dir, sha(url) + ".bin");
        have.clear(); fetching.clear();
        totalLength = -1;
        // 探测总长（Range 0-0）；不支持 Range 直接抛错回退直连
        HttpURLConnection c = open(url, "bytes=0-0");
        int code = c.getResponseCode();
        if (code != 206) { c.disconnect(); throw new IOException("源站不支持 Range: " + code); }
        String cr = c.getHeaderField("Content-Range");
        if (cr != null && cr.contains("/")) totalLength = Long.parseLong(cr.substring(cr.indexOf('/') + 1).trim());
        String ct = c.getContentType();
        if (ct != null) contentType = ct;
        c.disconnect();
        if (totalLength <= 0) throw new IOException("源站未给总长");
        if (!cacheFile.exists() || cacheFile.length() != totalLength) {
            RandomAccessFile raf = new RandomAccessFile(cacheFile, "rw");
            raf.setLength(totalLength); // 稀疏文件
            raf.close();
            have.clear();
        } else {
            // 同 URL 缓存文件已存在：分片是否齐全无元数据，保守视为未缓存
            // （稀疏空洞读出零字节会花屏，不能猜）
            have.clear();
        }
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        running = true;
        Thread accept = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    pool.execute(() -> serve(s));
                } catch (Exception e) {
                    if (!running) break;
                }
            }
        }, "musely-range-accept");
        accept.setDaemon(true);
        accept.start();
        return "http://127.0.0.1:" + server.getLocalPort() + "/stream";
    }

    public static synchronized void stop() {
        running = false;
        if (server != null) { try { server.close(); } catch (Exception ignored) {} server = null; }
    }

    private static void trimCache(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return;
        long total = 0;
        for (File f : files) total += f.length();
        if (total <= CACHE_CAP) return;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified));
        for (File f : files) {
            if (total <= CACHE_CAP / 2) break;
            long len = f.length();
            if (f.delete()) total -= len;
        }
    }

    private static String sha(String s) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 12; i++) sb.append(String.format(Locale.US, "%02x", d[i]));
            return sb.toString();
        } catch (Exception e) { return String.valueOf(s.hashCode()); }
    }

    private static HttpURLConnection open(String url, String range) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(30000);
        c.setRequestProperty("User-Agent", Api.UA);
        if (range != null) c.setRequestProperty("Range", range);
        if (upstreamHeaders != null)
            for (Map.Entry<String, String> e : upstreamHeaders.entrySet())
                c.setRequestProperty(e.getKey(), e.getValue());
        return c;
    }

    /** 拉取一个分片写入稀疏缓存；已在拉/已有直接返回。 */
    private static boolean fetchSegment(int seg) {
        if (have.contains(seg)) return true;
        if (!fetching.add(seg)) {
            // 等别人拉完（上限 30s）
            long deadline = System.currentTimeMillis() + 30000;
            while (fetching.contains(seg) && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(50); } catch (InterruptedException e) { return false; }
            }
            return have.contains(seg);
        }
        try {
            long start = (long) seg * SEGMENT;
            long end = Math.min(totalLength - 1, start + SEGMENT - 1);
            HttpURLConnection c = open(upstream, "bytes=" + start + "-" + end);
            int code = c.getResponseCode();
            if (code != 206 && code != 200) { c.disconnect(); return false; }
            try (InputStream in = c.getInputStream();
                 RandomAccessFile raf = new RandomAccessFile(cacheFile, "rw")) {
                raf.seek(start);
                byte[] buf = new byte[65536];
                long remain = end - start + 1;
                int n;
                while (remain > 0 && (n = in.read(buf, 0, (int) Math.min(buf.length, remain))) > 0) {
                    raf.write(buf, 0, n);
                    remain -= n;
                }
                if (remain > 0) return false;
            } finally { c.disconnect(); }
            have.add(seg);
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            fetching.remove(seg);
        }
    }

    private static void prefetchAhead(int fromSeg) {
        for (int i = 1; i <= PARALLEL; i++) {
            final int seg = fromSeg + i;
            if ((long) seg * SEGMENT >= totalLength) break;
            if (!have.contains(seg) && !fetching.contains(seg))
                pool.execute(() -> fetchSegment(seg));
        }
    }

    private static void serve(Socket s) {
        try {
            s.setSoTimeout(30000);
            BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
            String line = br.readLine();
            if (line == null) { s.close(); return; }
            String range = null;
            String h;
            while ((h = br.readLine()) != null && !h.isEmpty()) {
                if (h.toLowerCase(Locale.US).startsWith("range:"))
                    range = h.substring(6).trim();
            }
            long start = 0, end = totalLength - 1;
            boolean partial = false;
            if (range != null && range.startsWith("bytes=")) {
                partial = true;
                String spec = range.substring(6);
                int dash = spec.indexOf('-');
                if (dash > 0) start = Long.parseLong(spec.substring(0, dash).trim());
                if (dash >= 0 && dash < spec.length() - 1)
                    end = Math.min(end, Long.parseLong(spec.substring(dash + 1).trim()));
            }
            OutputStream out = s.getOutputStream();
            String head = "HTTP/1.1 " + (partial ? "206 Partial Content" : "200 OK") + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Accept-Ranges: bytes\r\n"
                + (partial ? "Content-Range: bytes " + start + "-" + end + "/" + totalLength + "\r\n" : "")
                + "Content-Length: " + (end - start + 1) + "\r\n"
                + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.US_ASCII));
            long pos = start;
            byte[] buf = new byte[65536];
            try (RandomAccessFile raf = new RandomAccessFile(cacheFile, "r")) {
                while (pos <= end && running) {
                    int seg = (int) (pos / SEGMENT);
                    if (!fetchSegment(seg)) break; // 拉取失败断开，播放器走错误回退
                    prefetchAhead(seg);
                    long segEnd = Math.min(end, (long) (seg + 1) * SEGMENT - 1);
                    raf.seek(pos);
                    long remain = segEnd - pos + 1;
                    while (remain > 0) {
                        int n = raf.read(buf, 0, (int) Math.min(buf.length, remain));
                        if (n <= 0) break;
                        out.write(buf, 0, n);
                        remain -= n;
                        pos += n;
                    }
                    out.flush();
                }
            }
            out.flush();
            s.close();
        } catch (Exception ignored) {
            try { s.close(); } catch (Exception ignored2) {}
        }
    }
}
