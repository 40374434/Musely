package com.emily.musely;

import java.util.Locale;

/**
 * 服务器地址智能识别：用户粘贴什么样都尽量解析对。
 * 支持完整 URL（https://host:443/emby）、域名:端口、纯 IP、
 * IPv6（[::1]:8096 或裸 ::1）、子路径反代（example.com/emby）、
 * Emby 网页地址（.../web/index.html 自动剥到根/子路径）。
 * 纯 Java 无 Android 依赖，可独立单元测试。
 */
public final class ServerAddress {
    public final boolean https;
    /** 显示用主机：域名/IPv4 原样，IPv6 带方括号。 */
    public final String host;
    /** 有效端口（显式 > 端口框 > 协议默认）。 */
    public final int port;
    /** 子路径："" 或 "/emby"（无尾斜杠）。 */
    public final String path;

    private ServerAddress(boolean https, String host, int port, String path) {
        this.https = https; this.host = host; this.port = port; this.path = path;
    }

    /** 回填地址框的规范化文本：host + 子路径（协议/端口在各自控件里）。 */
    public String display() { return host + path; }

    /** 最终保存/请求的服务器根 URL。https 443 省略，其余端口显式写出（与旧版一致）。 */
    public String url() {
        StringBuilder sb = new StringBuilder(https ? "https://" : "http://").append(host);
        if (!(https && port == 443)) sb.append(':').append(port);
        return sb.append(path).toString();
    }

    static int parsePort(String s) {
        if (s == null) return -1;
        s = s.trim();
        if (s.isEmpty()) return -1;
        try {
            int p = Integer.parseInt(s);
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) { return -1; }
    }

    /**
     * @param raw      地址框原文（可含协议/端口/路径）
     * @param curHttps 当前协议按钮状态（原文无协议时沿用）
     * @param portBox  端口框文本（原文无显式端口时用；与粘贴协议冲突的旧默认值会被忽略）
     * @return 解析结果；主机为空/无效时返回 null
     */
    public static ServerAddress parse(String raw, boolean curHttps, String portBox) {
        if (raw == null) return null;
        String a = raw.replaceAll("\\s+", "");
        if (a.isEmpty()) return null;

        boolean https = curHttps;
        boolean schemeGiven = false;
        String low = a.toLowerCase(Locale.US);
        if (low.startsWith("https://")) { https = true; schemeGiven = true; a = a.substring(8); }
        else if (low.startsWith("http://")) { https = false; schemeGiven = true; a = a.substring(7); }
        else if (a.startsWith("//")) { a = a.substring(2); }
        else if (low.startsWith("https:")) { https = true; schemeGiven = true; a = a.substring(6).replaceFirst("^/+", ""); }
        else if (low.startsWith("http:")) { https = false; schemeGiven = true; a = a.substring(5).replaceFirst("^/+", ""); }
        if (a.isEmpty()) return null;

        // 去掉 query / fragment（粘贴网页地址常见）
        int cut = a.length();
        int q = a.indexOf('?'); if (q >= 0) cut = Math.min(cut, q);
        int f = a.indexOf('#'); if (f >= 0) cut = Math.min(cut, f);
        a = a.substring(0, cut);
        if (a.isEmpty()) return null;

        // authority / path
        String authority = a, path = "";
        int slash = a.indexOf('/');
        if (slash >= 0) { authority = a.substring(0, slash); path = a.substring(slash); }
        // userinfo（user:pass@host）丢弃，不拿它当账号
        int at = authority.lastIndexOf('@');
        if (at >= 0) authority = authority.substring(at + 1);
        if (authority.isEmpty()) return null;

        // 子路径规范化：合并重复斜杠、去尾斜杠、剥 Emby 网页入口
        path = path.replaceAll("/+", "/");
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.equals("/")) path = "";
        String pl = path.toLowerCase(Locale.US);
        if (pl.endsWith("/web/index.html")) path = path.substring(0, path.length() - 15);
        else if (pl.endsWith("/web")) path = path.substring(0, path.length() - 4);
        while (path.length() > 1 && path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.equals("/")) path = "";

        // 主机 / 显式端口
        String host;
        int explicitPort = -1;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) return null;
            host = authority.substring(0, close + 1);
            String rest = authority.substring(close + 1);
            if (rest.startsWith(":")) explicitPort = parsePort(rest.substring(1));
            if (host.length() <= 2) return null;
        } else {
            int colons = 0;
            for (int i = 0; i < authority.length(); i++) if (authority.charAt(i) == ':') colons++;
            if (colons >= 2) {
                // 裸 IPv6（如 ::1、fe80::1）：整段是主机，无端口可言
                host = "[" + authority + "]";
            } else if (colons == 1) {
                int c = authority.indexOf(':');
                host = authority.substring(0, c);
                explicitPort = parsePort(authority.substring(c + 1));
            } else {
                host = authority;
            }
        }
        host = host.toLowerCase(Locale.US);
        if (host.endsWith(".") && !host.endsWith("]")) host = host.substring(0, host.length() - 1);
        if (host.isEmpty() || host.equals("[]")) return null;

        // 端口决策：显式 > 端口框 > 协议默认。
        // 粘贴的协议与当前按钮不同、且端口框还是旧协议默认值时，端口框视为残留，改用新协议默认
        //（例：按钮 https/443 时粘贴 http://host，应走 8096 而不是 http:443）。
        int boxPort = parsePort(portBox);
        if (schemeGiven && https != curHttps) {
            int staleDefault = curHttps ? 443 : 8096;
            if (boxPort == staleDefault) boxPort = -1;
        }
        int defPort = https ? 443 : 8096;
        int port = explicitPort > 0 ? explicitPort : (boxPort > 0 ? boxPort : defPort);
        return new ServerAddress(https, host, port, path);
    }
}
