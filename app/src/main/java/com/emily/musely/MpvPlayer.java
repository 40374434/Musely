package com.emily.musely;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import dev.jdtech.mpv.MPVLib;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * libmpv 封装（dev.jdtech.mpv:libmpv 1.1.0）。
 * 只在 Android 8.0+（API 26+）实例化：AAR 的 minSdk 是 26，
 * PlayerActivity 必须先做 SDK 门控再触碰本类，避免 N1（Android 7.1.2）加载失败。
 */
public class MpvPlayer {
    public interface Listener {
        void onFileLoaded();
        void onEndFile(int reason, int error);
    }
    public static class Track {
        public int id; public String type = "", lang = "", title = "", codec = "";
        public boolean selected, external;
        public int samplerate, channels;
    }

    private MPVLib mpv;
    private final SurfaceView view;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean surfaceReady = false, destroyed = false, loaded = false;
    private SurfaceHolder.Callback holderCallback;
    private String pendingUrl = null;
    private long pendingSeekMs = 0;
    private float pendingSpeed = 1f;
    private boolean wantPlay = true;
    // 主线程 JNI 降频：位置/时长/缓冲/暂停态快照缓存 200ms，
    // tick(250ms)+OSD+字幕渲染多次读只打一次 JNI；seek/load/暂停立即失效
    private long snapAtMs = 0, snapPos = 0, snapDur = 0, snapBuf = 0;
    private boolean snapPaused = false, snapBuffering = false;
    private void invalidateSnap() { snapAtMs = 0; }
    private void refreshSnap() {
        long now = android.os.SystemClock.uptimeMillis();
        if (snapAtMs != 0 && now - snapAtMs < 200) return;
        snapAtMs = now;
        Double pos = getDouble("time-pos"), dur = getDouble("duration"), cache = getDouble("demuxer-cache-time");
        snapPos = pos == null ? 0 : (long) (pos * 1000);
        snapDur = dur == null ? 0 : (long) (dur * 1000);
        snapBuf = pos == null ? 0 : (long) ((cache == null ? pos : Math.max(pos, cache)) * 1000);
        Boolean pause = getBool("pause");
        snapPaused = pause != null && pause;
        Boolean cf = getBool("paused-for-cache"), idle = getBool("core-idle");
        snapBuffering = (cf != null && cf) || (loaded && idle != null && idle && !snapPaused);
    }
    private final List<String> logTail = new ArrayList<>();
    private volatile String hwdecObserved = "";

    public MpvPlayer(Context ctx, SurfaceView view, Map<String, String> preOptions, Listener listener) {
        this.view = view;
        this.listener = listener;
        mpv = MPVLib.create(ctx.getApplicationContext());
        if (mpv == null) throw new IllegalStateException("MPVLib.create 返回空");
        // init 前选项
        setOpt("config", "no");
        setOpt("gpu-context", "android");
        setOpt("vo", "gpu");
        setOpt("osc", "no");
        setOpt("input-default-bindings", "no");
        setOpt("sub-auto", "no"); // 外挂字幕由我们 sub-add，避免 mpv 自己乱找
        if (preOptions != null)
            for (Map.Entry<String, String> e : preOptions.entrySet()) setOpt(e.getKey(), e.getValue());
        mpv.addObserver(new MPVLib.EventObserver() {
            @Override public void event(int eventId) {
                if (eventId == 8) { // MPV_EVENT_FILE_LOADED
                    loaded = true; invalidateSnap();
                    main.post(() -> {
                        if (destroyed) return;
                        if (pendingSeekMs > 0) seekTo(pendingSeekMs);
                        setSpeed(pendingSpeed);
                        setPaused(!wantPlay);
                        if (listener != null) listener.onFileLoaded();
                    });
                }
            }
            @Override public void eventProperty(String name, double value) {
                // 属性观察回调直接更新快照，减少主线程 JNI 轮询
                if ("time-pos".equals(name)) snapPos = (long) (value * 1000);
                else if ("duration".equals(name)) snapDur = (long) (value * 1000);
                else if ("demuxer-cache-time".equals(name))
                    snapBuf = Math.max(snapPos, (long) (value * 1000));
                snapAtMs = android.os.SystemClock.uptimeMillis();
            }
            @Override public void eventProperty(String name, boolean value) {
                if ("pause".equals(name)) snapPaused = value;
                else if ("paused-for-cache".equals(name)) snapBuffering = value;
                snapAtMs = android.os.SystemClock.uptimeMillis();
            }
            @Override public void eventProperty(String name, String value) {
                if ("hwdec-current".equals(name)) hwdecObserved = value == null ? "" : value;
            }
            @Override public void eventEndFile(int reason, int error) {
                loaded = false;
                main.post(() -> { if (!destroyed && listener != null) listener.onEndFile(reason, error); });
            }
        });
        try {
            mpv.addLogObserver(new MPVLib.LogObserver() {
                @Override public void logMessage(String prefix, int level, String text) {
                    // warn 及以上全留，info 只留关键行（打开失败/TLS/VO/解码），供诊断定位
                    if (text == null || text.trim().isEmpty()) return;
                    String t = text.trim();
                    boolean key = level <= 20 || t.contains("Failed") || t.contains("failed")
                        || t.contains("TLS") || t.contains("tls") || t.contains("certificate")
                        || t.contains("VO:") || t.contains("hwdec") || t.contains("Opening")
                        || t.contains("error") || t.contains("Error");
                    if (key) {
                        synchronized (logTail) {
                            logTail.add((prefix == null ? "" : prefix + ": ") + t);
                            while (logTail.size() > 40) logTail.remove(0);
                        }
                    }
                }
            });
            mpv.requestLogMessages("info");
        } catch (Throwable ignored) {}
        try {
            mpv.init();
            // 属性观察（mpv_format: FLAG=3, DOUBLE=5, STRING=1）
            try {
                mpv.observeProperty("time-pos", 5);
                mpv.observeProperty("duration", 5);
                mpv.observeProperty("pause", 3);
                mpv.observeProperty("paused-for-cache", 3);
                mpv.observeProperty("core-idle", 3);
                mpv.observeProperty("demuxer-cache-time", 5);
                mpv.observeProperty("hwdec-current", 1);
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { mpv.destroy(); } catch (Throwable ignored) {}
            mpv = null; destroyed = true;
            throw t instanceof RuntimeException ? (RuntimeException) t
                : new IllegalStateException("MPV init 失败", t);
        }
        holderCallback = new SurfaceHolder.Callback() {
            public void surfaceCreated(SurfaceHolder holder) {
                if (destroyed || mpv == null) return;
                try {
                    mpv.attachSurface(holder.getSurface());
                    setRuntime("force-window", "yes");
                    setRuntime("vo", "gpu");
                } catch (Throwable ignored) {}
                surfaceReady = true;
                if (pendingUrl != null) { String u = pendingUrl; pendingUrl = null; doLoad(u); }
            }
            public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {
                if (destroyed || mpv == null) return;
                try { setRuntime("android-surface-size", w + "x" + h); } catch (Throwable ignored) {}
            }
            public void surfaceDestroyed(SurfaceHolder holder) {
                surfaceReady = false;
                if (destroyed || mpv == null) return;
                try { setRuntime("vo", "null"); mpv.detachSurface(); } catch (Throwable ignored) {}
            }
        };
        view.getHolder().addCallback(holderCallback);
        if (view.getHolder().getSurface() != null && view.getHolder().getSurface().isValid()) {
            try {
                mpv.attachSurface(view.getHolder().getSurface());
                setRuntime("force-window", "yes");
                surfaceReady = true;
            } catch (Throwable ignored) {}
        }
    }

    private void doLoad(String url) {
        if (destroyed || mpv == null) return;
        loaded = false;
        try { mpv.command(new String[]{"loadfile", url, "replace"}); } catch (Throwable ignored) {}
    }

    public void load(String url, long startMs, float speed) {
        invalidateSnap();
        pendingSeekMs = Math.max(0, startMs);
        pendingSpeed = speed;
        wantPlay = true;
        if (surfaceReady) doLoad(url);
        else pendingUrl = url;
    }

    public void setOpt(String k, String v) {
        if (mpv == null || destroyed) return;
        try { mpv.setOptionString(k, v); } catch (Throwable ignored) {}
    }
    // 运行时变更走 property（set_option 对部分选项 init 后不生效），失败回退 option
    public void setRuntime(String k, String v) {
        if (mpv == null || destroyed) return;
        try { mpv.setPropertyString(k, v); }
        catch (Throwable t) { try { mpv.setOptionString(k, v); } catch (Throwable ignored) {} }
    }
    public boolean isBuffering() { refreshSnap(); return snapBuffering; }
    public String getStr(String k) {
        if (mpv == null || destroyed) return null;
        try { return mpv.getPropertyString(k); } catch (Throwable t) { return null; }
    }
    private Double getDouble(String k) {
        if (mpv == null || destroyed) return null;
        try { return mpv.getPropertyDouble(k); } catch (Throwable t) { return null; }
    }
    private Boolean getBool(String k) {
        if (mpv == null || destroyed) return null;
        try { return mpv.getPropertyBoolean(k); } catch (Throwable t) { return null; }
    }

    public long positionMs() { refreshSnap(); return snapPos; }
    public long durationMs() { refreshSnap(); return snapDur; }
    public long bufferedMs() { refreshSnap(); return snapBuf; }
    public boolean isPlaying() { refreshSnap(); return loaded && !snapPaused; }
    public boolean isLoaded() { return loaded; }
    public boolean wantPlay() { return wantPlay; }
    public void setPaused(boolean paused) {
        wantPlay = !paused; invalidateSnap();
        if (mpv == null || destroyed) return;
        try { mpv.setPropertyBoolean("pause", paused); } catch (Throwable ignored) {}
    }
    public void seekTo(long ms) {
        invalidateSnap();
        if (mpv == null || destroyed) return;
        pendingSeekMs = ms;
        try {
            mpv.command(new String[]{"seek", String.valueOf(ms / 1000.0), "absolute"});
        } catch (Throwable ignored) {}
    }
    public Double avsyncSec() { return getDouble("avsync"); }
    public void setAudioDelayMs(long ms) { setRuntime("audio-delay", SyncLogic.mpvAudioDelaySec(ms)); }
    /** audio-delay 属性回读（ms，读不到返回 Long.MIN_VALUE）：验证偏移真生效。 */
    public long audioDelayReadbackMs() {
        Double ad = getDouble("audio-delay");
        return ad == null ? Long.MIN_VALUE : Math.round(ad * 1000);
    }
    public void setSpeed(float speed) {
        pendingSpeed = speed;
        if (mpv == null || destroyed) return;
        try { mpv.setPropertyDouble("speed", speed); } catch (Throwable ignored) {}
    }
    public void command(String... args) {
        if (mpv == null || destroyed) return;
        try { mpv.command(args); } catch (Throwable ignored) {}
    }
    public void setAid(int id) { setRuntime("aid", id < 0 ? "no" : String.valueOf(id)); }
    public void setSid(int id) { setRuntime("sid", id < 0 ? "no" : String.valueOf(id)); }
    public void setSecondarySid(int id) { setRuntime("secondary-sid", id < 0 ? "no" : String.valueOf(id)); }
    public void subAdd(String url, boolean select) {
        command("sub-add", url, select ? "select" : "auto");
    }
    public String hwdecCurrent() {
        if (!hwdecObserved.isEmpty()) return hwdecObserved;
        String s = getStr("hwdec-current");
        return s == null ? "" : s;
    }
    public void setVolume(float vol) { setRuntime("volume", String.valueOf(vol * 100)); }
    public void setMute(boolean mute) { setRuntime("mute", mute ? "yes" : "no"); }
    public Double getFps() { return getDouble("estimated-vf-fps"); }
    // 1.9.27 音画诊断一行：截图即可分辨是时钟偏（avsync 大）、渲染跟不上
    //（实际 fps 低于容器 fps/丢帧涨）、还是输出链路问题（AO/采样率异常）。
    public String syncDiagLine() {
        StringBuilder sb = new StringBuilder("MPV诊断");
        String ao = getStr("current-ao");
        if (ao != null && !ao.isEmpty()) sb.append(" AO ").append(ao);
        String hw = hwdecCurrent();
        if (!hw.isEmpty()) sb.append(" · hwdec ").append(hw);
        // 实际 AO 输出参数（audio-out-params，1.9.33 修正：此前误读
        // audio-params，那是解码器输出格式——截图 floatp 6ch 是解码
        // 形态，不代表 AO 真在 float 6ch 输出，s16 强制可能已生效
        // 却被误报）。float 5.1 与 s16 立体声在电视 HAL/模拟器宿主
        // 是两条延迟完全不同的路，截图必须能分辨真实 AO 形态。
        String afmt = getStr("audio-out-params/format");
        String ach = getStr("audio-out-params/channel-count");
        String asr = getStr("audio-out-params/samplerate");
        if (afmt != null && !afmt.isEmpty()) {
            sb.append(" · AO输出 ").append(afmt);
            if (ach != null && !ach.isEmpty()) sb.append(" ").append(ach).append("ch");
            if (asr != null && !asr.isEmpty()) sb.append(" ").append(asr).append("Hz");
        } else {
            String dfmt = getStr("audio-params/format");
            if (dfmt != null && !dfmt.isEmpty())
                sb.append(" · 解码格式 ").append(dfmt).append("（AO参数读不到）");
        }
        Double ad = getDouble("audio-delay");
        if (ad != null) sb.append(String.format(java.util.Locale.US, " · audio-delay回读 %+.0fms", ad * 1000));
        for (Track t : tracks()) {
            if (t.type.equals("audio") && t.selected) {
                sb.append(" · 音轨 ").append(t.codec.isEmpty() ? "?" : t.codec);
                if (t.channels > 0) sb.append(" ").append(t.channels).append("ch");
                if (t.samplerate > 0) sb.append(" ").append(t.samplerate / 1000).append("kHz");
                break;
            }
        }
        Double vf = getDouble("estimated-vf-fps"), cf = getDouble("container-fps");
        if (vf != null && vf > 0) {
            sb.append(String.format(java.util.Locale.US, " · 实际 %.1ffps", vf));
            if (cf != null && cf > 0)
                sb.append(String.format(java.util.Locale.US, "/容器 %.3ffps", cf));
        }
        Double disp = getDouble("estimated-display-fps");
        if (disp != null && disp > 0)
            sb.append(String.format(java.util.Locale.US, " · 显示 %.1fHz", disp));
        Integer voDrop = null, decDrop = null;
        try { voDrop = mpv == null ? null : mpv.getPropertyInt("vo-drop-frame-count"); } catch (Throwable ignored) {}
        try { decDrop = mpv == null ? null : mpv.getPropertyInt("drop-frame-count"); } catch (Throwable ignored) {}
        if (voDrop != null || decDrop != null)
            sb.append(" · 丢帧 VO ").append(voDrop == null ? 0 : voDrop)
              .append("/解码 ").append(decDrop == null ? 0 : decDrop);
        Double cache = getDouble("demuxer-cache-duration");
        if (cache != null && cache >= 0)
            sb.append(String.format(java.util.Locale.US, " · 缓冲 %.1fs", cache));
        return sb.toString();
    }
    public String getHwdecCurrent() { return hwdecCurrent(); }
    public boolean isIdle() {
        Boolean idle = getBool("core-idle");
        return idle != null && idle;
    }
    public String videoCodec() {
        String s = getStr("video-codec");
        return s == null ? "" : s;
    }
    public String lastLog() {
        synchronized (logTail) {
            return logTail.isEmpty() ? "" : logTail.get(logTail.size() - 1);
        }
    }
    // 诊断用日志尾部（脱敏：去掉 URL 里的 api_key/token 与完整地址）
    public String logTailText() {
        synchronized (logTail) {
            StringBuilder sb = new StringBuilder();
            for (String l : logTail) sb.append(sanitize(l)).append("\n");
            return sb.toString();
        }
    }
    static String sanitize(String s) {
        if (s == null) return "";
        return s.replaceAll("(?i)(api_key|apikey|token)=[^&\s]+", "$1=***")
                .replaceAll("(?i)(https?|socks5)://[^@\\s'\"]+@", "$1://***@")
                .replaceAll("https?://[^\s'\"]+", "https://***");
    }

    public List<Track> tracks() {
        List<Track> out = new ArrayList<>();
        if (mpv == null || destroyed) return out;
        Integer count = null;
        try { count = mpv.getPropertyInt("track-list/count"); } catch (Throwable ignored) {}
        if (count == null) return out;
        for (int i = 0; i < count; i++) {
            Track t = new Track();
            String base = "track-list/" + i + "/";
            Integer id = null;
            try { id = mpv.getPropertyInt(base + "id"); } catch (Throwable ignored) {}
            t.id = id == null ? i + 1 : id;
            t.type = str(base + "type");
            t.lang = str(base + "lang");
            t.title = str(base + "title");
            t.codec = str(base + "codec");
            Boolean sel = getBool(base + "selected");
            t.selected = sel != null && sel;
            Boolean ext = getBool(base + "external");
            t.external = ext != null && ext;
            Integer sr = null, ch = null;
            try { sr = mpv.getPropertyInt(base + "demux-samplerate"); } catch (Throwable ignored) {}
            try { ch = mpv.getPropertyInt(base + "demux-channel-count"); } catch (Throwable ignored) {}
            t.samplerate = sr == null ? 0 : sr;
            t.channels = ch == null ? 0 : ch;
            out.add(t);
        }
        return out;
    }
    private String str(String k) { String s = getStr(k); return s == null ? "" : s; }

    public void destroy() {
        if (destroyed) return;
        destroyed = true; // 先标记，防止回调再进来
        main.removeCallbacksAndMessages(null);
        if (holderCallback != null) {
            try { view.getHolder().removeCallback(holderCallback); } catch (Throwable ignored) {}
            holderCallback = null;
        }
        if (mpv != null) {
            try { mpv.command(new String[]{"stop"}); } catch (Throwable ignored) {}
            try { mpv.setPropertyString("vo", "null"); } catch (Throwable ignored) {}
            try { mpv.detachSurface(); } catch (Throwable ignored) {}
        }
        if (mpv != null) {
            try { mpv.destroy(); } catch (Throwable ignored) {}
            mpv = null;
        }
    }
}
