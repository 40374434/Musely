package com.emily.musely;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/**
 * SOCKS5（RFC 1928 + RFC 1929 用户名/密码认证）客户端 + 本地 HTTP 代理桥。
 *
 * 为什么需要桥：MPV 的 http-proxy 直接交给 FFmpeg 的 HTTP 协议，只认
 * HTTP CONNECT，给 socks5:// 会被忽略并静默直连（流量不走代理还不报错）。
 * 所以 SOCKS5 选定时在 127.0.0.1 起一个极小 HTTP 代理：MPV 以
 * http://127.0.0.1:<port> 连它，桥再经 SOCKS5（含账号密码）连目标。
 * 只绑回环、随机端口，外部不可达。
 *
 * EXO/API/图片不走桥：它们是 HttpURLConnection，Android libcore 的
 * SocksSocketImpl 原生支持 RFC1929（凭据经 Authenticator 提供，见 Api）。
 */
public class SocksBridge {
    private final String proxyHost, user, pass;
    private final int proxyPort;
    private ServerSocket server;
    private volatile boolean running = false;
    private Thread acceptThread;

    private SocksBridge(String host, int port, String user, String pass) {
        this.proxyHost = host; this.proxyPort = port;
        this.user = user == null ? "" : user;
        this.pass = pass == null ? "" : pass;
    }

    public boolean matches(String host, int port, String user, String pass) {
        return running && proxyHost.equals(host) && proxyPort == port
            && this.user.equals(user == null ? "" : user)
            && this.pass.equals(pass == null ? "" : pass);
    }

    public static SocksBridge start(String host, int port, String user, String pass)
            throws IOException {
        SocksBridge b = new SocksBridge(host, port, user, pass);
        b.server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        b.running = true;
        b.acceptThread = new Thread(b::acceptLoop, "musely-socks-bridge");
        b.acceptThread.setDaemon(true);
        b.acceptThread.start();
        return b;
    }

    public int port() { return server == null ? -1 : server.getLocalPort(); }
    public boolean isRunning() { return running; }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
    }

    private void acceptLoop() {
        while (running) {
            try {
                Socket client = server.accept();
                Thread t = new Thread(() -> handle(client), "musely-socks-conn");
                t.setDaemon(true);
                t.start();
            } catch (Exception e) {
                if (!running) return;
            }
        }
    }

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(client.getInputStream());
            String head = readHead(in);
            if (head == null) { client.close(); return; }
            String[] lines = head.split("\r\n");
            String[] req = lines[0].split(" ");
            if (req.length < 2) { reply(client, 400, "Bad Request"); return; }
            String method = req[0], target = req[1];
            if (method.equalsIgnoreCase("CONNECT")) {
                String[] hp = splitHostPort(target, 443);
                if (hp == null) { reply(client, 400, "Bad Request"); return; }
                upstream = socksConnect(proxyHost, proxyPort, user, pass,
                    hp[0], Integer.parseInt(hp[1]), 20000);
                OutputStream out = client.getOutputStream();
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n"
                    .getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                relay(client, in, upstream);
            } else if (target.startsWith("http://")) {
                // 明文 HTTP 绝对形式：FFmpeg 经 HTTP 代理拉 http:// 流走这条
                URI uri = new URI(target);
                String host = uri.getHost();
                int port = uri.getPort() > 0 ? uri.getPort() : 80;
                if (host == null) { reply(client, 400, "Bad Request"); return; }
                upstream = socksConnect(proxyHost, proxyPort, user, pass, host, port, 20000);
                String path = uri.getRawPath() == null || uri.getRawPath().isEmpty()
                    ? "/" : uri.getRawPath();
                if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
                StringBuilder fwd = new StringBuilder();
                fwd.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
                for (int i = 1; i < lines.length; i++) {
                    String l = lines[i];
                    String low = l.toLowerCase(java.util.Locale.US);
                    if (low.startsWith("proxy-connection:") || low.startsWith("proxy-authorization:"))
                        continue;
                    if (!l.isEmpty()) fwd.append(l).append("\r\n");
                }
                fwd.append("\r\n");
                OutputStream uout = upstream.getOutputStream();
                uout.write(fwd.toString().getBytes(StandardCharsets.ISO_8859_1));
                uout.flush();
                relay(client, in, upstream);
            } else {
                reply(client, 405, "Method Not Allowed");
            }
        } catch (Exception e) {
            try { reply(client, 502, "Bad Gateway"); } catch (Exception ignored) {}
        } finally {
            try { client.close(); } catch (Exception ignored) {}
            try { if (upstream != null) upstream.close(); } catch (Exception ignored) {}
        }
    }

    private static void reply(Socket client, int code, String text) throws IOException {
        OutputStream out = client.getOutputStream();
        out.write(("HTTP/1.1 " + code + " " + text + "\r\nContent-Length: 0\r\n\r\n")
            .getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    /** 读到 \r\n\r\n 为止（上限 64KB 防异常请求吃内存），返回不含结尾空行的头。 */
    public static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int matched = 0;
        int c;
        while ((c = in.read()) >= 0) {
            buf.write(c);
            if (buf.size() > 65536) return null;
            // 匹配 \r\n\r\n
            if ((matched == 0 || matched == 2) && c == '\r') matched++;
            else if ((matched == 1 || matched == 3) && c == '\n') {
                matched++;
                if (matched == 4) break;
            } else matched = c == '\r' ? 1 : 0;
        }
        if (buf.size() == 0) return null;
        String s = buf.toString("ISO-8859-1");
        return s.endsWith("\r\n\r\n") ? s.substring(0, s.length() - 4) : s;
    }

    static String[] splitHostPort(String target, int defPort) {
        if (target == null || target.isEmpty()) return null;
        if (target.startsWith("[")) {
            int close = target.indexOf(']');
            if (close < 0) return null;
            String host = target.substring(1, close);
            String rest = target.substring(close + 1);
            int port = defPort;
            if (rest.startsWith(":")) {
                try { port = Integer.parseInt(rest.substring(1)); }
                catch (Exception e) { return null; }
            }
            return new String[]{host, String.valueOf(port)};
        }
        int colon = target.lastIndexOf(':');
        if (colon <= 0) return new String[]{target, String.valueOf(defPort)};
        try {
            return new String[]{target.substring(0, colon),
                String.valueOf(Integer.parseInt(target.substring(colon + 1)))};
        } catch (Exception e) { return null; }
    }

    private static void relay(Socket client, InputStream clientIn, Socket upstream)
            throws IOException {
        client.setSoTimeout(0);
        upstream.setSoTimeout(0);
        Thread up = new Thread(() -> {
            try { copy(upstream.getInputStream(), client.getOutputStream()); }
            catch (Exception ignored) {}
            try { client.shutdownOutput(); } catch (Exception ignored) {}
        }, "musely-socks-relay");
        up.setDaemon(true);
        up.start();
        try { copy(clientIn, upstream.getOutputStream()); }
        catch (Exception ignored) {}
        try { upstream.shutdownOutput(); } catch (Exception ignored) {}
        try { up.join(10000); } catch (Exception ignored) {}
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }
    }

    /**
     * 经 SOCKS5 连目标。域名用 ATYP=3 交代理端解析（socks5h 语义），
     * 本机不做目标 DNS，避免污染/泄漏。user 非空时只提供 RFC1929 方法，
     * 代理若只接受无认证则明确失败，不静默降级成无认证连接。
     */
    public static Socket socksConnect(String proxyHost, int proxyPort,
            String user, String pass, String targetHost, int targetPort,
            int timeoutMs) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(proxyHost, proxyPort), timeoutMs);
        s.setSoTimeout(timeoutMs);
        try {
            // 不用缓冲流：握手后调用方直接用 socket 的流，缓冲预读会吞应用数据
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            boolean auth = user != null && !user.isEmpty();
            // 问候：VER=5, NMETHODS, METHODS（0=无认证, 2=用户名/密码）
            if (auth) out.write(new byte[]{5, 1, 2});
            else out.write(new byte[]{5, 2, 0, 2});
            out.flush();
            int ver = readByte(in), method = readByte(in);
            if (ver != 5) throw new IOException("SOCKS5 握手失败（版本 " + ver + "）");
            if (method == 2) {
                // RFC1929：VER=1, ULEN, UNAME, PLEN, PASSWD（ISO-8859-1，长度 1..255）
                byte[] u = (user == null ? "" : user).getBytes(StandardCharsets.ISO_8859_1);
                byte[] p = (pass == null ? "" : pass).getBytes(StandardCharsets.ISO_8859_1);
                if (u.length == 0 || u.length > 255 || p.length > 255)
                    throw new IOException("SOCKS5 账号/密码长度不合法");
                out.write(1); out.write(u.length); out.write(u);
                out.write(p.length); out.write(p);
                out.flush();
                int aver = readByte(in), status = readByte(in);
                if (aver != 1 || status != 0)
                    throw new IOException("SOCKS5 账号密码认证失败（状态 " + status + "）");
            } else if (method != 0) {
                throw new IOException("SOCKS5 代理要求不支持的认证方法 " + method);
            } else if (auth) {
                throw new IOException("SOCKS5 代理未接受账号密码认证");
            }
            // CONNECT 请求
            ByteArrayOutputStream req = new ByteArrayOutputStream();
            req.write(5); req.write(1); req.write(0);
            InetAddress addr = parseIpLiteral(targetHost);
            if (addr instanceof Inet4Address) {
                req.write(1); req.write(addr.getAddress());
            } else if (addr instanceof Inet6Address) {
                req.write(4); req.write(addr.getAddress());
            } else {
                byte[] h = targetHost.getBytes(StandardCharsets.UTF_8);
                if (h.length == 0 || h.length > 255) throw new IOException("目标主机名不合法");
                req.write(3); req.write(h.length); req.write(h);
            }
            req.write((targetPort >> 8) & 0xFF); req.write(targetPort & 0xFF);
            out.write(req.toByteArray());
            out.flush();
            int rver = readByte(in), rep = readByte(in);
            readByte(in); // RSV
            int atyp = readByte(in);
            if (rver != 5) throw new IOException("SOCKS5 响应版本异常 " + rver);
            if (rep != 0) throw new IOException("SOCKS5 连接目标失败（REP=" + rep + "）");
            int addrLen = atyp == 1 ? 4 : atyp == 4 ? 16 : atyp == 3 ? readByte(in) : -1;
            if (addrLen < 0) throw new IOException("SOCKS5 响应地址类型异常 " + atyp);
            readFully(in, addrLen + 2); // BND.ADDR + BND.PORT
            s.setSoTimeout(0);
            return s;
        } catch (IOException e) {
            try { s.close(); } catch (Exception ignored) {}
            throw e;
        }
    }

    private static InetAddress parseIpLiteral(String host) {
        if (host == null) return null;
        boolean v4 = host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+");
        boolean v6 = host.contains(":");
        if (!v4 && !v6) return null;
        try { return InetAddress.getByName(host); } catch (Exception e) { return null; }
    }

    private static int readByte(InputStream in) throws IOException {
        int c = in.read();
        if (c < 0) throw new IOException("SOCKS5 连接被关闭");
        return c;
    }
    private static void readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new IOException("SOCKS5 连接被关闭");
            off += r;
        }
    }
}
