package com.emily.musely;

import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * 凭据加密存储：Android Keystore 托管的 AES-256-GCM 密钥加密后落
 * SharedPreferences，格式 enc:v1:&lt;base64(iv+ciphertext)&gt;。
 * 读到旧明文时先验证可加密再迁移重写，迁移失败保留明文不丢登录；
 * 解密失败返回空（等同未登录），不回退明文。
 */
public final class SecureStore {
    private SecureStore() {}
    static final String PREFIX = "enc:v1:";
    private static final String ALIAS = "musely_secure_v1";

    public static boolean isEncrypted(String v) {
        return v != null && v.startsWith(PREFIX);
    }

    private static SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        if (ks.containsAlias(ALIAS)) {
            return ((KeyStore.SecretKeyEntry) ks.getEntry(ALIAS, null)).getSecretKey();
        }
        KeyGenerator kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        kg.init(new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build());
        return kg.generateKey();
    }

    static String encrypt(String plain) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key());
        byte[] iv = c.getIV();
        byte[] ct = c.doFinal((plain == null ? "" : plain).getBytes(StandardCharsets.UTF_8));
        byte[] out = new byte[iv.length + ct.length];
        System.arraycopy(iv, 0, out, 0, iv.length);
        System.arraycopy(ct, 0, out, iv.length, ct.length);
        return PREFIX + Base64.encodeToString(out, Base64.NO_WRAP);
    }

    static String decrypt(String stored) throws Exception {
        byte[] all = Base64.decode(stored.substring(PREFIX.length()), Base64.NO_WRAP);
        byte[] iv = new byte[12];
        System.arraycopy(all, 0, iv, 0, 12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, iv));
        return new String(c.doFinal(all, 12, all.length - 12), StandardCharsets.UTF_8);
    }

    /** 读凭据：密文解密；旧明文迁移为密文后返回原值。 */
    public static String get(SharedPreferences p, String k, String def) {
        String v = p.getString(k, null);
        if (v == null) return def;
        if (isEncrypted(v)) {
            try { return decrypt(v); } catch (Exception e) { return def; }
        }
        if (!v.isEmpty()) {
            try {
                String enc = encrypt(v);
                if (v.equals(decrypt(enc))) p.edit().putString(k, enc).apply();
            } catch (Exception ignored) { /* 迁移失败保留明文，下次再试 */ }
        }
        return v;
    }

    /** 写凭据（空值也加密存储，保留 contains 语义，如 AI Key 清空停用）。 */
    public static void put(SharedPreferences p, String k, String v) {
        try {
            p.edit().putString(k, encrypt(v == null ? "" : v)).apply();
        } catch (Exception e) {
            // Keystore 不可用时不落明文：删键等同未配置，宁可重登不泄漏
            p.edit().remove(k).apply();
        }
    }
}
