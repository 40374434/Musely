package com.emily.musely;

/**
 * 字幕时间轴自动对齐纯逻辑（能量检测式 VAD，自研实现，不是 Silero）。
 * 思路借鉴语音活动对齐：音频能量包络 -> 语音活动序列，与字幕条
 * 活动序列做互相关，找最佳偏移。Silero VAD 模型（MIT）需 ONNX
 * Runtime（约 +10MB 以上原生库）且电视 CPU 持续推理与播放抢资源，
 * 本版用能量 VAD 零依赖实现，精度到 100ms 级，足够校准外挂字幕
 * 常见 0.5-5s 错位；音乐/音效重的片源置信度低时不自动套用。
 */
public final class VadLogic {
    private VadLogic() {}
    public static final int STEP_MS = 100;

    /** 能量包络 -> 语音活动：自适应阈值（中位数噪声底 + 动态范围比例）。 */
    public static boolean[] speechActivity(float[] energy) {
        int n = energy == null ? 0 : energy.length;
        boolean[] out = new boolean[n];
        if (n == 0) return out;
        float[] sorted = energy.clone();
        java.util.Arrays.sort(sorted);
        float noise = sorted[(int) (n * 0.2)]; // 噪声底取低分位，台词占比高时中位数会失效
        float p90 = sorted[Math.min(n - 1, (int) (n * 0.9))];
        float threshold = noise + Math.max(0.02f, (p90 - noise) * 0.25f);
        for (int i = 0; i < n; i++) out[i] = energy[i] > threshold;
        // 平滑：孤立单点噪声去掉，短间隙（<300ms）填上（词间停顿）
        for (int i = 1; i < n - 1; i++)
            if (!out[i] && out[i - 1] && out[i + 1]) out[i] = true;
        for (int i = 1; i < n - 1; i++)
            if (out[i] && !out[i - 1] && !out[i + 1]) out[i] = false;
        return out;
    }

    /** 字幕条 [startMs,endMs] 列表 -> 活动序列（长度 frames，每帧 STEP_MS）。 */
    public static boolean[] cueActivity(long[][] cues, int frames) {
        boolean[] out = new boolean[Math.max(0, frames)];
        if (cues == null) return out;
        for (long[] c : cues) {
            if (c == null || c.length < 2) continue;
            int a = (int) Math.max(0, c[0] / STEP_MS);
            int b = (int) Math.min(out.length - 1, c[1] / STEP_MS);
            for (int i = a; i <= b; i++) out[i] = true;
        }
        return out;
    }

    public static final class Result {
        public final long offsetMs;    // 字幕应移动的量：正=字幕延后
        public final double confidence; // 0..1，低置信不套用
        Result(long o, double c) { offsetMs = o; confidence = c; }
    }

    /**
     * 互相关找偏移：在 ±maxOffsetMs 内逐 100ms 平移字幕活动序列，
     * 与语音活动算 F1，取最佳。置信度=最佳 F1 与次佳（相邻峰外）的差距。
     */
    public static Result bestOffset(boolean[] speech, boolean[] cues, long maxOffsetMs) {
        if (speech == null || cues == null || speech.length == 0 || cues.length == 0)
            return new Result(0, 0);
        int maxShift = (int) (maxOffsetMs / STEP_MS);
        double best = -1, second = -1;
        int bestShift = 0;
        double[] scores = new double[maxShift * 2 + 1];
        for (int shift = -maxShift; shift <= maxShift; shift++) {
            double f1 = f1(speech, cues, shift);
            scores[shift + maxShift] = f1;
            if (f1 > best) { best = f1; bestShift = shift; }
        }
        for (int shift = -maxShift; shift <= maxShift; shift++) {
            if (Math.abs(shift - bestShift) <= 2) continue; // 相邻峰不算次佳
            second = Math.max(second, scores[shift + maxShift]);
        }
        double conf = best <= 0 ? 0 : Math.max(0, Math.min(1, (best - Math.max(0, second)) * 2 + best * 0.5));
        return new Result((long) bestShift * STEP_MS, conf);
    }

    static double f1(boolean[] speech, boolean[] cues, int shift) {
        long tp = 0, fp = 0, fn = 0;
        int n = Math.min(speech.length, cues.length);
        for (int i = 0; i < n; i++) {
            int j = i - shift; // 字幕平移 shift 后与语音 i 对齐的原下标
            boolean cue = j >= 0 && j < cues.length && cues[j];
            if (cue && speech[i]) tp++;
            else if (cue) fp++;
            else if (speech[i]) fn++;
        }
        if (tp == 0) return 0;
        double precision = (double) tp / (tp + fp);
        double recall = (double) tp / (tp + fn);
        return 2 * precision * recall / (precision + recall);
    }
}
