package com.emily.musely;

import java.net.URL;
import java.util.Locale;

/**
 * Origin 严格比对纯逻辑（可单测）。
 * 旧写法 url.startsWith(server) 可被 https://自家域名.evil.com 绕过，
 * token 头会发给仿冒域名；这里按 scheme+host+有效端口三元组比对，
 * userinfo 伪装（https://自家域名@evil.com）也因 host 不同被拒。
 */
public final class OriginLogic {
    private OriginLogic() {}

    static int effectivePort(URL u) {
        int p = u.getPort();
        if (p > 0) return p;
        return "https".equalsIgnoreCase(u.getProtocol()) ? 443 : 80;
    }

    public static String originOf(String url) {
        if (url == null) return "";
        try {
            URL u = new URL(url.trim());
            String scheme = u.getProtocol().toLowerCase(Locale.US);
            if (!scheme.equals("http") && !scheme.equals("https")) return "";
            String host = u.getHost();
            if (host == null || host.isEmpty()) return "";
            return scheme + "://" + host.toLowerCase(Locale.US) + ":" + effectivePort(u);
        } catch (Exception e) {
            return "";
        }
    }

    /** url 是否与 base（服务器地址，可带子路径）同 origin。 */
    public static boolean sameOrigin(String url, String base) {
        String a = originOf(url), b = originOf(base);
        return !a.isEmpty() && a.equals(b);
    }

    /** url 的 origin 是否在用户已配置服务器 origin 集合内（证书放宽范围）。 */
    public static boolean isConfiguredOrigin(String url, java.util.Collection<String> bases) {
        if (bases == null) return false;
        for (String base : bases) if (sameOrigin(url, base)) return true;
        return false;
    }

    public static boolean isHttp(String url) {
        return url != null && url.trim().toLowerCase(Locale.US).startsWith("http://");
    }
}
