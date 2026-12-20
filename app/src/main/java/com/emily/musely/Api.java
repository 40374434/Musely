package com.emily.musely;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.*;
import java.util.ArrayList;
import java.util.List;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.*;

public class Api {
    public static String UA = "Wiby/1.9.12 (Android)";
    // 对外协议身份恢复 Wiby 时期原样：实测 Wiby 身份能进该线路、改名 Musely 后
    // 首次真登录即被网关回 Unauthorized（公开接口 200）。应用名仍 Musely，
    // 只是发给服务器的 Client/UA/Device/Version 与能进时逐字一致。
    public static final String clientName = "Wiby";
    public static String server = "", token = "", userId = "", userName = "", serverName = "";
    public static String serverType = "emby"; // emby / jellyfin
    public static String deviceId = "";
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    // 起播快速通道：PlaybackInfo 不排在首页一堆 Latest/收藏请求后面
    private static final ExecutorService FAST = Executors.newFixedThreadPool(2);
    private static volatile long lastWarmMs = 0;
    // 焦点落在播放按钮/继续观看时预热连接（节流 20s），点下去省 DNS/TLS 握手
    public static void warm() {
        long now = System.currentTimeMillis();
        if (server.isEmpty() || now - lastWarmMs < 20000) return;
        lastWarmMs = now;
        final String snap = server, tok = token;
        FAST.execute(() -> {
            try {
                HttpURLConnection c = openConn(snap + "/System/Ping");
                c.setConnectTimeout(4000); c.setReadTimeout(4000);
                c.setRequestProperty("User-Agent", UA);
                if (!tok.isEmpty()) c.setRequestProperty("X-Emby-Token", tok);
                c.getResponseCode();
                try { readAll(c.getInputStream()); } catch (Exception ignored) {}
            } catch (Exception ignored) {}
        });
    }
    public interface Cb { void ok(JSONObject o); void err(String m); }

    static android.content.Context appCtx;
    // 代理：proxyType 0自动(SOCKS5优先) 1 HTTP 2 SOCKS5 3不用。
    // httpProxy/socksProxy 可写 host:port 或 user:pass@host:port（SOCKS5 账号密码
    // 也可单独填 socksProxyUser/socksProxyPass，内嵌写法优先）。
    // 选中结果：{type(HTTP/SOCKS), host, port, user, pass}，无代理返回 null。
    public static String[] proxySelection(Context c) {
        if (c == null) return null;
        SharedPreferences p = c.getSharedPreferences("musely", 0);
        // 代理（Cuvee 图）：4 跟随系统（默认，未配过手动代理时） 0 自动 1 HTTP 2 SOCKS5 3 不用
        int type = p.contains("proxyType") ? p.getInt("proxyType", 0)
            : (p.getString("socksProxy", "").isEmpty() && p.getString("httpProxy", "").isEmpty() ? 4 : 0);
        if (type == 3) return null;
        if (type == 4) {
            String sh = System.getProperty("socksProxyHost", "");
            String sp = System.getProperty("socksProxyPort", "");
            if (!sh.isEmpty() && !sp.isEmpty()) return new String[]{"SOCKS", sh, sp, "", ""};
            String hh = System.getProperty("https.proxyHost", System.getProperty("http.proxyHost", ""));
            String hp = System.getProperty("https.proxyPort", System.getProperty("http.proxyPort", ""));
            if (!hh.isEmpty() && !hp.isEmpty()) return new String[]{"HTTP", hh, hp, "", ""};
            return null;
        }
        String[] socks = Extras.parseProxySpec(SecureStore.get(p, "socksProxy", ""));
        String[] http = Extras.parseProxySpec(SecureStore.get(p, "httpProxy", ""));
        if ((type == 2 || type == 0) && socks != null) {
            String user = socks[2], pass = socks[3];
            if (user.isEmpty()) {
                user = p.getString("socksProxyUser", "").trim();
                pass = SecureStore.get(p, "socksProxyPass", "");
            }
            return new String[]{"SOCKS", socks[0], socks[1], user, pass};
        }
        if ((type == 1 || type == 0) && http != null)
            return new String[]{"HTTP", http[0], http[1], http[2], http[3]};
        return null;
    }
    public static java.net.Proxy proxyFor(Context c) {
        String[] sel = proxySelection(c);
        if (sel == null) return java.net.Proxy.NO_PROXY;
        try {
            return new java.net.Proxy(
                sel[0].equals("SOCKS") ? java.net.Proxy.Type.SOCKS : java.net.Proxy.Type.HTTP,
                new java.net.InetSocketAddress(sel[1], Integer.parseInt(sel[2])));
        } catch (Exception e) { return java.net.Proxy.NO_PROXY; }
    }
    // SOCKS5 RFC1929 凭据：Android libcore 的 SocksSocketImpl 在代理要求
    // 用户名/密码认证时经 Authenticator 取凭据（协议名 "SOCKS5"）。
    // 只对当前配置的 SOCKS5 代理主机应答，源站 401/HTTP 代理绝不拿到这组凭据。
    private static boolean authenticatorInstalled = false;
    static synchronized void installAuthenticator() {
        if (authenticatorInstalled) return;
        authenticatorInstalled = true;
        java.net.Authenticator.setDefault(new java.net.Authenticator() {
            @Override protected java.net.PasswordAuthentication getPasswordAuthentication() {
                try {
                    if (!"SOCKS5".equalsIgnoreCase(getRequestingProtocol())) return null;
                    String[] sel = proxySelection(appCtx);
                    if (sel == null || !sel[0].equals("SOCKS") || sel[3].isEmpty()) return null;
                    // 主机名可能已被解析成 IP 与配置的域名对不上，只认协议+端口
                    // （进程内只有我们这一条 SOCKS5 出口，不会答给别的代理）
                    if (getRequestingPort() > 0
                            && getRequestingPort() != Integer.parseInt(sel[2])) return null;
                    return new java.net.PasswordAuthentication(sel[3], sel[4].toCharArray());
                } catch (Exception e) { return null; }
            }
        });
    }
    // 同步到系统属性，让 ExoPlayer 的 HttpURLConnection 也走代理（SOCKS 认证靠上面 Authenticator）
    public static void applyProxyProps(Context c) {
        try {
            installAuthenticator();
            java.net.Proxy proxy = proxyFor(c);
            String[] keys = {"http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort",
                "socksProxyHost", "socksProxyPort"};
            for (String k : keys) System.clearProperty(k);
            if (proxy.type() == java.net.Proxy.Type.HTTP && proxy.address() instanceof java.net.InetSocketAddress) {
                java.net.InetSocketAddress a = (java.net.InetSocketAddress) proxy.address();
                System.setProperty("http.proxyHost", a.getHostString());
                System.setProperty("http.proxyPort", String.valueOf(a.getPort()));
                System.setProperty("https.proxyHost", a.getHostString());
                System.setProperty("https.proxyPort", String.valueOf(a.getPort()));
            } else if (proxy.type() == java.net.Proxy.Type.SOCKS && proxy.address() instanceof java.net.InetSocketAddress) {
                java.net.InetSocketAddress a = (java.net.InetSocketAddress) proxy.address();
                System.setProperty("socksProxyHost", a.getHostString());
                System.setProperty("socksProxyPort", String.valueOf(a.getPort()));
            }
        } catch (Exception ignored) {}
    }
    // MPV 代理地址：HTTP 代理直接给（含内嵌凭据）；SOCKS5 经本地桥转 HTTP CONNECT
    // （FFmpeg 的 http-proxy 不认 socks5://，给了会静默直连）。无代理返回 ""，
    // SOCKS 桥起不来返回 null（调用方应回退 EXO，不许静默直连泄漏）。
    private static SocksBridge socksBridge = null;
    public static synchronized String mpvProxyUrl(Context c) {
        String[] sel = proxySelection(c);
        if (sel == null) return "";
        int port = Integer.parseInt(sel[2]);
        if (sel[0].equals("HTTP"))
            return Extras.proxyUrl("http", sel[1], port, sel[3], sel[4]);
        try {
            if (socksBridge == null || !socksBridge.matches(sel[1], port, sel[3], sel[4])) {
                if (socksBridge != null) socksBridge.stop();
                socksBridge = SocksBridge.start(sel[1], port, sel[3], sel[4]);
            }
            return "http://127.0.0.1:" + socksBridge.port();
        } catch (Exception e) {
            socksBridge = null;
            return null;
        }
    }
    // 正在登录的目标服务器（用户手填，登录成功前不在已保存列表里）
    static volatile String pendingLoginServer = "";
    // 证书放宽范围：只限用户填写的 Emby/Jellyfin 服务器 origin；
    // 弹幕/AI/TMDB/更新/IPTV/第三方图片永不放宽，防全局关校验被中间人利用。
    static boolean certRelaxAllowed(String url) {
        if (appCtx == null) return false;
        if (!appCtx.getSharedPreferences("musely", 0).getBoolean("ignoreCert", false)) return false;
        java.util.List<String> bases = new ArrayList<>();
        if (!server.isEmpty()) bases.add(server);
        if (!pendingLoginServer.isEmpty()) bases.add(pendingLoginServer);
        try {
            JSONArray a = serverList(appCtx);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o != null) bases.add(o.optString("server"));
            }
        } catch (Exception ignored) {}
        return OriginLogic.isConfiguredOrigin(url, bases);
    }
    public static java.net.HttpURLConnection openConn(String url) throws Exception {
        java.net.Proxy proxy = proxyFor(appCtx);
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new URL(url).openConnection(proxy);
        if (conn instanceof javax.net.ssl.HttpsURLConnection && certRelaxAllowed(url)) {
            javax.net.ssl.TrustManager[] tm = {new javax.net.ssl.X509TrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            }};
            javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
            sc.init(null, tm, new java.security.SecureRandom());
            ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(sc.getSocketFactory());
            ((javax.net.ssl.HttpsURLConnection) conn).setHostnameVerifier((h, sess) -> true);
        }
        return conn;
    }
    public static void init(Context c) {
        appCtx = c.getApplicationContext();
        SharedPreferences p = c.getSharedPreferences("musely", 0);
        server = p.getString("server", ""); token = SecureStore.get(p, "token", "");
        userId = p.getString("userId", ""); userName = p.getString("userName", "");
        serverName = p.getString("serverName", "");
        serverType = p.getString("serverType", "emby");
        deviceId = p.getString("deviceId", "");
        // 未登录时换 v4 格式稳定 ID（1.9.21-1.9.25 是 v3 UUID，
        // 与 Wiby 时期 randomUUID 的 v4 格式不同，网关按格式校验时会拒；且那串 ID
        // 已连试失败多次，可能已被网关标记）。已登录不动，防 token 失效。
        if (token.isEmpty() && !p.getBoolean("stableDeviceIdV4", false)) deviceId = "";
        if (deviceId.isEmpty()) {
            // 稳定设备 ID：由 ANDROID_ID 派生（卸载重装不变，不被当新设备限登），
            // 但置 version/variant 位成 v4 格式，与 randomUUID 外观一致。拿不到才随机。
            String aid = "";
            try { aid = android.provider.Settings.Secure.getString(c.getContentResolver(),
                android.provider.Settings.Secure.ANDROID_ID); } catch (Exception ignored) {}
            deviceId = (aid != null && !aid.isEmpty() && !"9774d56d682e549c".equals(aid))
                ? stableV4(aid) : UUID.randomUUID().toString();
            p.edit().putString("deviceId", deviceId).putBoolean("stableDeviceIdV4", true).apply();
        }
        p.edit().remove("clientIdentity").apply(); // 清旧身份残留
        UA = "Wiby/1.9.12 (Android)";
        applyProxyProps(c);
        upsertServer(c);
    }
    public static void save(Context c) {
        SharedPreferences p = c.getSharedPreferences("musely", 0);
        p.edit().putString("server", server)
            .putString("userId", userId)
            .putString("userName", userName).putString("serverName", serverName).putString("serverType", serverType).apply();
        SecureStore.put(p, "token", token); // token Keystore 加密落盘，不再明文
        upsertServer(c);
    }
    // 多服务器列表：只存地址+用户名+token，不存密码
    public static JSONArray serverList(Context c) {
        try { return new JSONArray(SecureStore.get(c.getSharedPreferences("musely", 0), "servers", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }
    static void writeServerList(Context c, JSONArray a) {
        SecureStore.put(c.getSharedPreferences("musely", 0), "servers", a.toString());
    }
    public static void upsertServer(Context c) {
        if (server.isEmpty() || token.isEmpty()) return;
        JSONArray a = serverList(c); JSONArray out = new JSONArray();
        try {
            JSONObject cur = new JSONObject().put("server", server).put("userName", userName)
                .put("userId", userId).put("token", token).put("serverName", serverName).put("type", serverType)
                .put("lastAt", System.currentTimeMillis());
            for (int i = 0; i < a.length(); i++) { // 保留已测延迟/资源统计
                JSONObject o = a.optJSONObject(i);
                if (o != null && o.optString("server").equals(server) && o.optString("userName").equals(userName)) {
                    for (String k : new String[]{"latencyMs","movieCount","seriesCount","episodeCount","statsAt"})
                        if (o.has(k)) cur.put(k, o.opt(k));
                    if (cur.optString("serverName").isEmpty()) cur.put("serverName", o.optString("serverName"));
                }
            }
            out.put(cur);
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) continue;
                if (o.optString("server").equals(server) && o.optString("userName").equals(userName)) continue;
                out.put(o);
            }
        } catch (Exception ignored) {}
        writeServerList(c, out);
    }
    public static boolean switchServer(Context c, JSONObject o) {
        if (o == null || o.optString("server").isEmpty() || o.optString("token").isEmpty()) return false;
        server = o.optString("server"); token = o.optString("token");
        userId = o.optString("userId"); userName = o.optString("userName");
        serverName = o.optString("serverName");
        serverType = o.optString("type", "emby");
        save(c);
        return true;
    }

    // 服务器卡片探测：实测请求延迟 + /Items/Counts 资源统计（真数据，失败明说）
    public interface ProbeCb { void done(JSONObject r); }
    public static void probeServer(Context c, JSONObject srv, ProbeCb cb) {
        final String base = srv.optString("server"), tok = srv.optString("token");
        final String uid = srv.optString("userId"), uname = srv.optString("userName");
        POOL.execute(() -> {
            JSONObject r = new JSONObject();
            try {
                long t0 = System.nanoTime();
                HttpURLConnection conn = openConn(base + "/System/Ping");
                conn.setConnectTimeout(8000); conn.setReadTimeout(8000);
                conn.setRequestProperty("User-Agent", UA);
                if (!tok.isEmpty()) { conn.setRequestProperty("X-Emby-Token", tok); conn.setRequestProperty("X-MediaBrowser-Token", tok); }
                int code = conn.getResponseCode();
                try { readAll(conn.getInputStream()); } catch (Exception ignored) {}
                long ms = (System.nanoTime() - t0) / 1_000_000;
                if (code / 100 != 2) throw new Exception("HTTP " + code);
                r.put("latencyMs", ms).put("lastAt", System.currentTimeMillis());
                // 资源统计：Emby/Jellyfin /Items/Counts
                try {
                    HttpURLConnection cc = openConn(base + "/Items/Counts");
                    cc.setConnectTimeout(8000); cc.setReadTimeout(15000);
                    cc.setRequestProperty("User-Agent", UA);
                    if (!tok.isEmpty()) { cc.setRequestProperty("X-Emby-Token", tok); cc.setRequestProperty("X-MediaBrowser-Token", tok); }
                    if (cc.getResponseCode() / 100 == 2) {
                        JSONObject o = new JSONObject(readAll(cc.getInputStream()));
                        r.put("movieCount", o.optLong("MovieCount", -1))
                         .put("seriesCount", o.optLong("SeriesCount", -1))
                         .put("episodeCount", o.optLong("EpisodeCount", -1))
                         .put("statsAt", System.currentTimeMillis());
                    } else r.put("countsErr", "统计接口 HTTP " + cc.getResponseCode());
                } catch (Exception e) { r.put("countsErr", "统计获取失败"); }
                // 落盘缓存，卡片下次打开先显示上次结果再刷新
                try {
                    JSONArray a = serverList(c);
                    for (int i = 0; i < a.length(); i++) {
                        JSONObject o = a.optJSONObject(i);
                        if (o != null && o.optString("server").equals(base) && o.optString("userName").equals(uname)) {
                            o.put("latencyMs", r.optLong("latencyMs")).put("lastAt", r.optLong("lastAt"));
                            if (r.has("movieCount")) o.put("movieCount", r.optLong("movieCount"))
                                .put("seriesCount", r.optLong("seriesCount"))
                                .put("episodeCount", r.optLong("episodeCount"))
                                .put("statsAt", r.optLong("statsAt"));
                        }
                    }
                    writeServerList(c, a);
                } catch (Exception ignored) {}
            } catch (Exception e) {
                try { r.put("error", e.getMessage() == null ? "连接失败" : e.getMessage()); } catch (Exception ignored) {}
            }
            Ui.main(() -> cb.done(r));
        });
    }
    // 隔离登录：只向目标服务器发请求，成功前绝不触碰当前会话。
    // 一次性恢复 Wiby 时期能进的登录请求原样（1.9.12 实证）：UA=Wiby/1.9.12、
    // 双发 X-Emby-Authorization+Authorization（MediaBrowser Client="Wiby"、
    // Device="AndroidTV"、Version="1.9.12"）、无 query/离散头、body 只
    // Username+Pw。改名后 Musely 身份首登即被 EdgeOne 后网关回
    // {"error":"Unauthorized"}，逐项改格式（官方头/哈希 body/子路径）均无效，
    // 故整套回退且只提交一次，防登录失败防护（常见 5 次封 IP 1 小时）被多路烧满。
    // ANDROID_ID 派生的稳定 v4 格式 UUID（MD5 后置 version=4/variant 位）
    static String stableV4(String aid) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("MD5")
                .digest(("musely:" + aid).getBytes(StandardCharsets.UTF_8));
            d[6] = (byte) ((d[6] & 0x0f) | 0x40);
            d[8] = (byte) ((d[8] & 0x3f) | 0x80);
            long msb = 0, lsb = 0;
            for (int i = 0; i < 8; i++) msb = (msb << 8) | (d[i] & 0xffL);
            for (int i = 8; i < 16; i++) lsb = (lsb << 8) | (d[i] & 0xffL);
            return new UUID(msb, lsb).toString();
        } catch (Exception e) { return UUID.randomUUID().toString(); }
    }
    static String authValue() {
        return "MediaBrowser Client=\"" + clientName + "\", Device=\"AndroidTV\""
            + ", DeviceId=\"" + deviceId + "\", Version=\"1.9.12\"";
    }
    public static void authenticate(String targetServer, String username, String password, Cb cb) {
        // 电视/模拟器键盘常带首尾空格，账号密码都去空格（真密码带首尾空格极罕见）
        final String user = username == null ? "" : username.trim();
        final String pass = password == null ? "" : password.trim();
        pendingLoginServer = targetServer;
        POOL.execute(() -> {
            // 与 Wiby 时期完全一致的请求序列：单个 POST，不先发公开信息探测
            // （1.9.22 起登录前多发 GET，序列指纹与能进时不同，一并去掉）
            StringBuilder diag = new StringBuilder("设备ID尾号")
                .append(deviceId.length() > 4 ? deviceId.substring(deviceId.length() - 4) : deviceId);
            String lastErr = "登录失败";
            try {
                HttpURLConnection conn = openConn(targetServer + "/Users/AuthenticateByName");
                conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
                conn.setRequestMethod("POST");
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("X-Emby-Authorization", authValue());
                conn.setRequestProperty("Authorization", authValue());
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                JSONObject body = new JSONObject().put("Username", user).put("Pw", pass);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes(StandardCharsets.UTF_8));
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                String txt = in == null ? "" : readAll(in);
                diag.append("；Wiby身份登录→HTTP ").append(code);
                String srv = conn.getHeaderField("Server");
                if (srv != null && !srv.isEmpty())
                    diag.append("(Server:").append(srv.replaceAll("[^A-Za-z0-9 ._/-]", "").trim()).append(")");
                if (code >= 200 && code < 300) {
                    JSONObject o = new JSONObject(txt);
                    if (o.optString("AccessToken").isEmpty()) lastErr = "服务器未返回登录令牌";
                    else {
                        pendingLoginServer = "";
                        o.put("_resolvedServer", targetServer);
                        Ui.main(() -> { try { cb.ok(o); } catch (Throwable ignored) {} });
                        return;
                    }
                } else if (code == 429) lastErr = "HTTP 429 登录太频繁被限流，请等一小时再试";
                else lastErr = "HTTP " + code + (code == 401 ? " 登录被拒" : "") + serverMsg(txt);
            } catch (Exception e) {
                diag.append("；Wiby身份登录→").append(String.valueOf(e.getMessage()));
                lastErr = String.valueOf(e.getMessage());
            }
            pendingLoginServer = "";
            final String err = lastErr + "【诊断：" + diag + "】"
                + "。身份/格式/设备ID格式已与 Wiby 时期能进时逐项一致且只提交一次；"
                + "若仍被拒，请先用同一密码登录网页端确认密码无误，"
                + "并在面板删掉旧的重复设备记录后再试（别连点）";
            Ui.main(() -> { try { cb.err(err); } catch (Throwable ignored) {} });
        });
    }
    // 服务器错误原文摘录（脱敏+截断）：只留可读短句，不带 token/地址
    static String serverMsg(String txt) {
        if (txt == null) return "";
        String s = txt.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").trim();
        try {
            JSONObject o = new JSONObject(txt);
            String m = o.optString("Message", o.optString("message", o.optString("ErrorMessage", "")));
            if (!m.isEmpty()) s = m;
        } catch (Exception ignored) {}
        s = s.replaceAll("(?i)(token|api_key|password|pw)\\s*[:=]\\s*\\S+", "$1=<已脱敏>");
        if (s.length() > 120) s = s.substring(0, 120) + "…";
        return s.isEmpty() ? "" : "（服务器：" + s + "）";
    }
    public static void deleteServer(Context c, JSONObject o) {
        JSONArray a = serverList(c); JSONArray out = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x == null) continue;
            if (x.optString("server").equals(o.optString("server"))
                && x.optString("userName").equals(o.optString("userName"))) continue;
            out.put(x);
        }
        writeServerList(c, out);
    }
    public static void logout(Context c) {
        // 同步清掉服务器列表里当前账号的 token，退出后不留令牌
        JSONArray a = serverList(c); JSONArray out = new JSONArray();
        for (int i = 0; i < a.length(); i++) {
            JSONObject x = a.optJSONObject(i);
            if (x == null) continue;
            if (x.optString("server").equals(server) && x.optString("userName").equals(userName)) continue;
            out.put(x);
        }
        writeServerList(c, out);
        token = ""; userId = "";
        c.getSharedPreferences("musely", 0).edit().remove("token").remove("userId").apply();
    }
    public static String authHeader() {
        return authValue()
            + (token.isEmpty() ? "" : ", Token=\"" + token + "\"");
    }
    public static String normServer(String s) {
        s = s.trim();
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "http://" + s;
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }
    public static void req(String method, String path, JSONObject body, Cb cb) {
        reqOn(POOL, method, path, body, cb, 10000, 20000);
    }
    static void reqOn(ExecutorService pool, String method, String path, JSONObject body, Cb cb,
                      int connectMs, int readMs) {
        // 入队前快照会话，防排队请求在切服务器后发到新服务器
        final String snapServer = server, snapToken = token, snapAuth = authHeader();
        pool.execute(() -> {
            try {
                HttpURLConnection conn = openConn(snapServer + path);
                conn.setConnectTimeout(connectMs); conn.setReadTimeout(readMs);
                conn.setRequestMethod(method);
                conn.setRequestProperty("User-Agent", UA);
                conn.setRequestProperty("X-Emby-Authorization", snapAuth);
                conn.setRequestProperty("Authorization", snapAuth);
                if (!snapToken.isEmpty()) { conn.setRequestProperty("X-Emby-Token", snapToken); conn.setRequestProperty("X-MediaBrowser-Token", snapToken); }
                if (body != null) {
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    try (OutputStream os = conn.getOutputStream()) { os.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
                }
                int code = conn.getResponseCode();
                InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
                String txt = in == null ? "" : readAll(in);
                if (code >= 200 && code < 300) {
                    JSONObject o = txt.trim().startsWith("{") ? new JSONObject(txt)
                        : new JSONObject().put("Items", txt.trim().startsWith("[") ? new org.json.JSONArray(txt) : new org.json.JSONArray());
                    Ui.main(() -> { try { cb.ok(o); } catch (Throwable ignored) {} });
                } else Ui.main(() -> { try { cb.err("HTTP " + code + (code == 401 ? " 登录失效或密码错误" : "")); } catch (Throwable ignored) {} });
            } catch (Exception e) { Ui.main(() -> { try { cb.err(String.valueOf(e.getMessage())); } catch (Throwable ignored) {} }); }
        });
    }
    public static void get(String path, Cb cb) { req("GET", path, null, cb); }
    public static void postFast(String path, JSONObject body, Cb cb) { reqOn(FAST, "POST", path, body, cb, 5000, 10000); }
    public static void post(String path, JSONObject body, Cb cb) { req("POST", path, body, cb); }
    public static void delete(String path, Cb cb) { req("DELETE", path, null, cb); }

    // 网络测速：反复下载一张大图（加随机参数防缓存）计时，测到当前服务器的实际下载带宽
    public static void speedTest(Cb cb) {
        POOL.execute(() -> {
            try {
                // 先拿一个有图的条目
                String itemId = "";
                HttpURLConnection c0 = open("/Users/" + userId + "/Items?Recursive=true&IncludeItemTypes=Movie,Series&Limit=1&Fields=PrimaryImageAspectRatio");
                JSONObject o = new JSONObject(readAll(c0.getInputStream()));
                JSONArray items = o.optJSONArray("Items");
                if (items != null && items.length() > 0) itemId = items.optJSONObject(0).optString("Id");
                if (itemId.isEmpty()) { Ui.main(() -> { try { cb.err("影库为空，无法测速"); } catch (Throwable ignored) {} }); return; }
                long total = 0; long t0 = System.nanoTime(); long limitNs = 8_000_000_000L;
                byte[] buf = new byte[65536];
                while (System.nanoTime() - t0 < limitNs && total < 40L * 1024 * 1024) {
                    String url = server + "/Items/" + itemId + "/Images/Backdrop?maxWidth=3840&quality=100&api_key="
                        + token + "&_t=" + System.nanoTime();
                    HttpURLConnection conn = openConn(url);
                    conn.setConnectTimeout(8000); conn.setReadTimeout(15000);
                    conn.setRequestProperty("User-Agent", UA);
                    conn.setRequestProperty("Cache-Control", "no-cache");
                    try (InputStream in = conn.getInputStream()) {
                        int n; while ((n = in.read(buf)) > 0) { total += n; if (System.nanoTime() - t0 >= limitNs) break; }
                    }
                }
                double sec = (System.nanoTime() - t0) / 1e9;
                double mbps = total * 8.0 / sec / 1e6;
                JSONObject r = new JSONObject().put("mbps", mbps).put("bytes", total).put("seconds", sec);
                Ui.main(() -> cb.ok(r));
            } catch (Exception e) { Ui.main(() -> { try { cb.err(String.valueOf(e.getMessage())); } catch (Throwable ignored) {} }); }
        });
    }
    static HttpURLConnection open(String path) throws Exception {
        HttpURLConnection conn = openConn(server + path);
        conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
        conn.setRequestProperty("User-Agent", UA);
        conn.setRequestProperty("X-Emby-Authorization", authHeader());
        conn.setRequestProperty("Authorization", authHeader());
        if (!token.isEmpty()) { conn.setRequestProperty("X-Emby-Token", token); conn.setRequestProperty("X-MediaBrowser-Token", token); }
        return conn;
    }
    private static String readAll(InputStream in) throws IOException {
        // 关流让 keep-alive 连接可复用；16MB 上限防异常响应 OOM
        try (InputStream is = in) {
            ByteArrayOutputStream b = new ByteArrayOutputStream(); byte[] buf = new byte[8192]; int n;
            while ((n = is.read(buf)) > 0) {
                b.write(buf, 0, n);
                if (b.size() > 16 * 1024 * 1024) throw new IOException("响应过大");
            }
            return b.toString("UTF-8");
        }
    }
    public static String img(String itemId, String type, int w) {
        return server + "/Items/" + itemId + "/Images/" + type + "?maxWidth=" + Math.min(1280, w) + "&quality=90&api_key=" + token;
    }
    // 带 tag 的图片 URL：Backdrop 必须走 /Backdrop/0 并带 BackdropImageTags，否则部分服务器 404
    public static String imgTag(org.json.JSONObject item, String type, int w) {
        String id = item.optString("Id");
        if ("Backdrop".equals(type)) {
            org.json.JSONArray tags = item.optJSONArray("BackdropImageTags");
            String tag = tags != null && tags.length() > 0 ? tags.optString(0) : "";
            return server + "/Items/" + id + "/Images/Backdrop/0?maxWidth=" + Math.min(1280, w) + "&quality=90"
                + (tag.isEmpty() ? "" : "&tag=" + tag) + "&api_key=" + token;
        }
        org.json.JSONObject tags = item.optJSONObject("ImageTags");
        String tag = tags == null ? "" : tags.optString(type, "");
        return server + "/Items/" + id + "/Images/" + type + "?maxWidth=" + Math.min(1280, w) + "&quality=90"
            + (tag.isEmpty() ? "" : "&tag=" + tag) + "&api_key=" + token;
    }
    public static String enc(String s) { try { return URLEncoder.encode(s, "UTF-8"); } catch (Exception e) { return s; } }
}
