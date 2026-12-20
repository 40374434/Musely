package com.emily.musely;

import org.json.JSONObject;

/**
 * 自动更新选包纯逻辑：更新源 JSON 可带架构变体与 sha256，
 * 按设备 ABI 选包、下载后校验哈希才允许安装。
 * 兼容旧格式 {"versionCode","versionName","url","notes"}；
 * 新格式可加 "sha256":"..." 与
 * "variants":{"arm64-v8a":{"url":"...","sha256":"..."}, ...}。
 */
public final class UpdateLogic {
    private UpdateLogic() {}

    public static final class Pick {
        public final String url, sha256, abi;
        Pick(String u, String s, String a) { url = u; sha256 = s; abi = a; }
    }

    public static Pick pick(JSONObject o, String[] supportedAbis) {
        if (o == null) return new Pick("", "", "");
        JSONObject variants = o.optJSONObject("variants");
        if (variants != null && supportedAbis != null) {
            for (String abi : supportedAbis) {
                JSONObject v = variants.optJSONObject(abi);
                if (v != null && !v.optString("url").isEmpty())
                    return new Pick(v.optString("url"), v.optString("sha256").trim().toLowerCase(java.util.Locale.US), abi);
            }
            JSONObject uni = variants.optJSONObject("universal");
            if (uni != null && !uni.optString("url").isEmpty())
                return new Pick(uni.optString("url"), uni.optString("sha256").trim().toLowerCase(java.util.Locale.US), "universal");
        }
        return new Pick(o.optString("url"), o.optString("sha256").trim().toLowerCase(java.util.Locale.US), "");
    }

    public static boolean isSha256(String s) {
        return s != null && s.matches("[0-9a-f]{64}");
    }

    public static boolean hashMatches(String expected, String actualHex) {
        return isSha256(expected) && actualHex != null
            && expected.equalsIgnoreCase(actualHex.trim());
    }
}
