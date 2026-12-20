package com.emily.musely;

import android.os.Build;
import java.util.Locale;

/**
 * 模拟器检测纯逻辑（1.9.33，可单测真编译运行；Build 读取在
 * isEmulator() 薄封装里，判定本体 isEmulatorFields 不依赖 Android）。
 *
 * 为什么要检：MuMu 等模拟器的宿主机音频链路（虚拟声卡→宿主混音→
 * 物理声卡）延迟 Android 完全不上报，AudioTrack.getLatency 只报
 * 模拟器内部一段，实测补偿必然不够（Emily MuMu 实测声音慢，
 * getLatency 127ms/未上报仅 63ms，自动量被死区吃光）。检出模拟器
 * 后在自动补偿里加宿主估算（设置→音频可调/可关）；真机电视
 * （海信/三星等）绝不加此估算。
 *
 * 保守匹配防误判真机：只认强特征 token（MuMu/网易、goldfish/
 * ranchu、vbox、genymotion、sdk_gphone 等），不单凭 "generic"
 * 一词（部分真机 fingerprint 也带 generic），generic 须与
 * x86/goldfish/ranchu/qemu 等组合出现才算。
 */
public final class EmulatorLogic {
    private EmulatorLogic() {}

    /** 模拟器宿主音频链路估算默认值（ms）：她实测慢约半秒、未上报
     *  实测 63ms，宿主段约 400ms 量级，取保守档 350，宁少勿过头，
     *  不够再手动校准/设置里调档。 */
    public static final long DEFAULT_HOST_ADVANCE_MS = 350;

    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.US);
    }

    /** 强特征 token：任一字段命中即判定模拟器。 */
    private static final String[] STRONG = {
        "mumu", "nemu", "netease",           // MuMu（网易）
        "goldfish", "ranchu", "qemu",        // AOSP 模拟器
        "sdk_gphone", "sdk_x86", "emulator", // Google 模拟器
        "vbox", "genymotion",                // VirtualBox / Genymotion
        "bluestacks", "bst_x86", "nox",      // BlueStacks / 夜神
        "ldplayer", "memu", "droid4x",       // 雷电 / 逍遥
        "android_x86", "x86_64",             // x86 镜像（电视真机为 ARM）
    };

    public static boolean isEmulatorFields(String fingerprint, String model,
            String manufacturer, String brand, String device, String product,
            String hardware, String board) {
        String all = norm(fingerprint) + '|' + norm(model) + '|' + norm(manufacturer)
            + '|' + norm(brand) + '|' + norm(device) + '|' + norm(product)
            + '|' + norm(hardware) + '|' + norm(board);
        for (String t : STRONG) if (all.contains(t)) return true;
        // generic 组合：fingerprint/product 以 generic 开头且带 x86 特征
        String fp = norm(fingerprint), pr = norm(product), hw = norm(hardware);
        if ((fp.startsWith("generic") || pr.startsWith("generic"))
                && (all.contains("x86") || hw.contains("goldfish")
                    || hw.contains("ranchu") || hw.contains("qemu")))
            return true;
        // 品牌/厂商自报 unknown + model 含 sdk（AOSP 模拟器经典组合）
        if (norm(brand).contains("generic") && norm(model).contains("sdk"))
            return true;
        return false;
    }

    private static Boolean cached = null;

    public static boolean isEmulator() {
        if (cached == null) {
            try {
                cached = isEmulatorFields(Build.FINGERPRINT, Build.MODEL,
                    Build.MANUFACTURER, Build.BRAND, Build.DEVICE, Build.PRODUCT,
                    Build.HARDWARE, Build.BOARD);
            } catch (Throwable t) {
                cached = false;
            }
        }
        return cached;
    }

    /** 诊断展示名：模拟器明示，真机给厂商+型号。 */
    public static String deviceLabel() {
        try {
            return (isEmulator() ? "模拟器 " : "")
                + Build.MANUFACTURER + " " + Build.MODEL;
        } catch (Throwable t) {
            return isEmulator() ? "模拟器" : "真机";
        }
    }
}
