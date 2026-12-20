package com.emily.musely;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.*;
import androidx.media3.common.*;
import androidx.media3.exoplayer.*;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.datasource.DefaultHttpDataSource;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.PlayerView;
import androidx.media3.ui.CaptionStyleCompat;
import android.graphics.Color;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import org.json.*;
import java.util.*;

public class PlayerActivity extends Activity {
    ExoPlayer player;
    PlayerView view;
    DefaultTrackSelector selector;
    JSONObject item, source;
    String itemId, msId, playSessionId;
    long startTicks;
    ArrayList<String> queue;
    Handler handler = new Handler(Looper.getMainLooper());
    TextView hud, infoView;
    FrameLayout rootView; View drawerView; Button skipBtn;
    androidx.media3.ui.SubtitleView subView;
    boolean infoOn = false, introSkipped = false, outroDone = false;
    long subOffsetMs = 0, sleepDeadlineMs = 0;
    long audioDelayMs = 0; // 生效延迟（负=音频提前）：手动全局值或自动补偿
    long autoAdvanceMs = 0, probeLatencyMs = -1, probeBufferMs = 0, deviceExtraMs = 0;
    long emulatorHostMs = 0; // 1.9.33 模拟器宿主估算（真机恒 0），信息浮层明示
    boolean audioRemuxed = false; // 1.9.15 软解音频已改服务器转 AAC
    long netRxLast = -1, netRxAtMs = 0; double netMbps = 0; // OSD 实时网速（TrafficStats 增量） // 负=音频提前，默认提前300ms+设备补偿，面板手动校准记忆
    int audioUnderrunCount = 0; int droppedVideoFrames = 0;
    int mpvDriftStreak = 0; long lastMpvDriftFixUptime = 0;
    boolean subOffSession = false; // 关字幕只管本次播放，不再持久化覆盖设置
    // 字幕 cue 缓冲：按 presentationTime 存，渲染时按偏移取，双向可调
    static class CueEntry { long timeUs; List<androidx.media3.common.text.Cue> cues; }
    final List<CueEntry> cueBuffer = new ArrayList<>();
    List<androidx.media3.common.text.Cue> lastShownCues = null;
    boolean reported = false, triedTranscode = false;
    int networkRetries = 0;
    boolean trackRestorePending = true;
    String currentUrl; JSONObject currentSrc; boolean currentIsTranscode = false;
    long transcodeOffsetTicks = 0; // 转码流在服务器端的起始偏移，播放器内 seek 需扣除
    float[] speeds = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
    int speedIdx = 2;
    // IPTV
    ArrayList<String> iptvUrls, iptvNames; int iptvIndex = -1;
    // 双字幕：副字幕自解析外挂字幕文件渲染
    TextView sub2View;
    final List<long[]> sub2Times = new ArrayList<>();
    final List<String> sub2Texts = new ArrayList<>();
    int sub2StreamIndex = -1;
    long calibMarkMs = -1;
    int drawerTab = 0;
    // ---- OSD（卡皮巴拉式）----
    View osdView, epStripView;
    TextView osdSeries, osdEpLine, osdNet, osdCur, osdRemain, playPauseBtn;
    ProgressBarView osdProgress;
    boolean osdVisible = false;
    long osdHideAt = 0;
    final java.util.List<TextView> osdIcons = new ArrayList<>(); // 右上图标行（音轨/字幕/版本/更多）
    int lastOsdIcon = 0; // 中央暂停向上回到的图标（记忆上次图标位）
    // 长按 scrub 预览：累积目标+章节缩略图，停顿 700ms 才真正 seek，返回取消
    long scrubTargetMs = -1;
    View scrubView; android.widget.ImageView scrubImg; TextView scrubTime;
    // 本地帧预览兜底（1.9.40，Emily：服务器无 Trickplay/章节图也要有预览图）：
    // 后台 MediaMetadataRetriever 按 5 秒桶抽帧缓存（上限 24 张），
    // 节流 250ms 单线程不抢播放；转码流不抽（时间轴偏移），拿不到只显时间
    final java.util.LinkedHashMap<Long, android.graphics.Bitmap> frameCache =
        new java.util.LinkedHashMap<Long, android.graphics.Bitmap>(32, 0.75f, true) {
            protected boolean removeEldestEntry(java.util.Map.Entry<Long, android.graphics.Bitmap> e) {
                if (size() > 24) { if (e.getValue() != null) e.getValue().recycle(); return true; }
                return false;
            }
        };
    java.util.concurrent.ExecutorService frameExec;
    long frameReqBucket = -1, frameLastReqMs = 0;
    void requestLocalFrame(long targetMs, String label) {
        if (currentUrl == null || currentIsTranscode) return;
        long bucket = targetMs / 5000;
        android.graphics.Bitmap hit;
        synchronized (frameCache) { hit = frameCache.get(bucket); }
        if (hit != null && !hit.isRecycled()) {
            scrubImg.setImageBitmap(hit); scrubImg.setVisibility(View.VISIBLE);
            scrubTime.setText(label); return;
        }
        long now = SystemClock.uptimeMillis();
        if (bucket == frameReqBucket || now - frameLastReqMs < 250) return; // 节流防卡
        frameReqBucket = bucket; frameLastReqMs = now;
        if (frameExec == null) frameExec = java.util.concurrent.Executors.newSingleThreadExecutor();
        final String url = currentUrl; final long atUs = targetMs * 1000;
        frameExec.execute(() -> {
            android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
            android.graphics.Bitmap bmp = null;
            try {
                if (url.startsWith("http://") || url.startsWith("https://"))
                    r.setDataSource(url, new java.util.HashMap<>());
                else r.setDataSource(url);
                if (android.os.Build.VERSION.SDK_INT >= 27)
                    bmp = r.getScaledFrameAtTime(atUs,
                        android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180);
                else bmp = r.getFrameAtTime(atUs,
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            } catch (Exception ignored) {
            } finally { try { r.release(); } catch (Exception ignored) {} }
            if (bmp == null) return;
            synchronized (frameCache) { frameCache.put(bucket, bmp); }
            final android.graphics.Bitmap fb = bmp;
            handler.post(() -> {
                if (activityDestroyed || scrubView == null
                        || scrubView.getVisibility() != View.VISIBLE) return;
                if (frameReqBucket != bucket) return; // 已 scrub 到别处，不串图
                scrubImg.setImageBitmap(fb); scrubImg.setVisibility(View.VISIBLE);
                scrubTime.setText(label);
            });
        });
    }
    final Runnable commitScrub = () -> {
        if (scrubTargetMs < 0) return;
        long t = scrubTargetMs; scrubTargetMs = -1;
        if (scrubView != null) scrubView.setVisibility(View.GONE);
        seekAbs(t); showOsd(false);
    };
    JSONArray epList = null;
    String epListFor = "";
    static class ProgressBarView extends View {
        float played = 0, buffered = 0;
        float[] chapterFracs = null; // 章节刻度位置（0..1）
        ProgressBarView(Context c) { super(c); setFocusable(true); setClickable(true);
            if (android.os.Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false); }
        protected void onDraw(Canvas cv) {
            // 焦点态明显化（1.9.38 实拍：下到进度条看不出已选中）：
            // 条 3→8dp 加粗、轨道提亮、滑块放大+发光光晕+暗描边，
            // 与中央暂停/图标白底焦点同语言；非焦点保持细条清爽
            boolean foc = isFocused();
            float w = getWidth(), cy = getHeight() / 2f;
            float th = Ui.dp(getContext(), foc ? 8 : 3);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setStrokeCap(Paint.Cap.ROUND); p.setStrokeWidth(th);
            p.setColor(foc ? 0x88FFFFFF : 0x55FFFFFF); cv.drawLine(0, cy, w, cy, p);
            p.setColor(foc ? 0xCCFFFFFF : 0x99FFFFFF);
            cv.drawLine(0, cy, w * Math.max(0, Math.min(1, buffered)), cy, p);
            p.setColor(0xFFFFFFFF); cv.drawLine(0, cy, w * Math.max(0, Math.min(1, played)), cy, p);
            if (chapterFracs != null) { p.setColor(0xCCFFFFFF);
                for (float f : chapterFracs) if (f > 0.001f && f < 0.999f)
                    cv.drawLine(w * f, cy - th, w * f, cy + th, p); }
            p.setStyle(Paint.Style.FILL);
            float thumbR = Ui.dp(getContext(), foc ? 13 : 8);
            float glowR = Ui.dp(getContext(), foc ? 22 : 8);
            float thumbX = Math.max(glowR, Math.min(w - glowR,
                w * Math.max(0, Math.min(1, played)))); // 滑块+光晕整圆不贴边裁切
            if (foc) { // 发光光晕两层
                p.setColor(0x33FFFFFF); cv.drawCircle(thumbX, cy, glowR, p);
                p.setColor(0x55FFFFFF); cv.drawCircle(thumbX, cy, Ui.dp(getContext(), 17), p);
            }
            p.setColor(0xFFFFFFFF); cv.drawCircle(thumbX, cy, thumbR, p);
            if (foc) { // 暗描边收边，亮画面上也分得清
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(Ui.dp(getContext(), 2));
                p.setColor(0x8C000000); cv.drawCircle(thumbX, cy, thumbR, p);
            }
        }
    }
    static class PanelItem {
        String title, sub; boolean selected, radio; Runnable action;
        PanelItem(String t, String s2, boolean sel, boolean r, Runnable a) {
            title = t; sub = s2; selected = sel; radio = r; action = a;
        }
    }
    // 外挂字幕（主字幕自绘渲染）
    final List<long[]> extSubTimes = new ArrayList<>();
    final List<String> extSubTexts = new ArrayList<>();
    boolean extSubActive = false;
    int extSubStreamIdx = -1; // 自绘字幕来自哪条服务器轨（-1=缓存/AI），面板选中态与去重靠它
    String prefetchedFor = "";
    String chapterFracsFor = ""; // 章节刻度所属条目，切集必须重算
    // Trickplay（Jellyfin 瓦片预览图）：清单 + 所属条目；探测过无清单的条目记负缓存
    JSONObject trickplayInfo = null; String trickplayFor = "";
    static final java.util.Set<String> trickplayNegative =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    String sub2LoadedFor = ""; // 副字幕已加载 key，起播并行/重试不重复请求
    // ---- 双内核 EXO/MPV + 解码模式 + 失败自愈 ----
    android.view.SurfaceView mpvView;
    DanmakuView danmakuView;
    int danmakuGen = 0; // 弹幕请求代际：切集/关弹幕后旧请求结果作废
    String danmakuStatus = ""; // 信息浮层/更多面板显示（匹配中/已加载N条/未匹配）
    String danmakuForItem = "";
    MpvPlayer mpv;
    boolean useMpv = false;
    int kernelOverride = -1; // -1 跟随设置 0 EXO 1 MPV
    int decodeOverride = -1; // -1 跟随设置，临时强制软解重试时用
    boolean triedMpv = false, triedExoSw = false, triedFreshSession = false,
            triedCacheClear = false, triedFromStart = false;
    boolean bypassCache = false; // 缓存异常后绕过 SimpleCache 直连，防 span 锁/损坏反复报错
    int mpvStage = 0; // MPV 分级重试：0 正常 1 软解 2 软解+gpu-next 3 证书放宽(明示)
    View errorCardView;
    View loadingView; // 低调加载指示（转圈+正在准备播放…），自愈静默化
    volatile androidx.media3.datasource.cache.CacheWriter prefetchWriter;
    volatile int prefetchGen = 0; // 预取代际：取消后旧线程不得再写缓存与在播抢 span 锁
    boolean routeApplied = false, routeProven = false, routeApplyDone = false; // 路线记忆已套用 / 已证明成功
    boolean speculativeActive = false; // 投机直连已抢跑、PlaybackInfo 并行协商中
    java.util.List<String> appliedRouteKeys = new java.util.ArrayList<>();
    String caCertPath = null;
    boolean firstFrame = false, blackWatchdogDone = false;
    long playStartUptime = 0, lastSeekUptime = 0;
    String exoDecoderName = ""; boolean exoDecoderHw = false;
    String lastFailureDetail = "";
    int wantAudioIdx = -2, wantSubIdx = -2; // 详情页选的轨道 Index，-2 默认 -1 关闭字幕
    boolean graphicSubNotified = false; // PGS 自动切 MPV 提示只弹一次
    long mpvLastPos = -1, mpvLastAdvanceUptime = 0; boolean mpvStallDone = false;
    long stallLastPos = -1, stallSinceUptime = 0; boolean stallWatchdogDone = false;
    int playGen = 0; boolean activityDestroyed = false; // 异步回调代际守卫，防退出后复活播放器
    boolean isForeground = true, wasPlayingBeforePause = false;
    android.os.PowerManager.WakeLock wakeLock;
    android.net.wifi.WifiManager.WifiLock wifiLock;
    void acquirePlaybackLocks() {
        try {
            if (wakeLock == null) {
                android.os.PowerManager pm = (android.os.PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = pm.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "musely:playback");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) wakeLock.acquire(4 * 60 * 60 * 1000L);
        } catch (Throwable ignored) {}
        try {
            if (wifiLock == null) {
                android.net.wifi.WifiManager wm = (android.net.wifi.WifiManager)
                    getApplicationContext().getSystemService(WIFI_SERVICE);
                int mode = android.os.Build.VERSION.SDK_INT >= 29
                    ? android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    : android.net.wifi.WifiManager.WIFI_MODE_FULL;
                wifiLock = wm.createWifiLock(mode, "musely:playback");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {}
    }
    void releasePlaybackLocks() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
    }
    boolean flagsResetDone = false; long stableSinceUptime = 0;
    String lastExtText = null;
    static androidx.media3.datasource.cache.SimpleCache exoCache;
    static int exoCacheQuotaMb = -1;
    static synchronized androidx.media3.datasource.cache.SimpleCache cache(android.content.Context c) {
        int quotaMb = Settings.cacheQuotaMb(c);
        if (quotaMb <= 0) return null;
        // 配额变更或实例已释放/目录被删：重建，绝不复用已 release 的实例
        if (exoCache != null && exoCacheQuotaMb != quotaMb) releaseCacheLocked();
        if (exoCache == null) {
            java.io.File dir = new java.io.File(c.getCacheDir(), "exo-media");
            if (!dir.exists()) dir.mkdirs();
            try {
                exoCache = new androidx.media3.datasource.cache.SimpleCache(dir,
                    new androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(quotaMb * 1024L * 1024L),
                    new androidx.media3.database.StandaloneDatabaseProvider(c));
                exoCacheQuotaMb = quotaMb;
            } catch (Throwable t) {
                // 缓存目录损坏/被锁：本次不用缓存直连，不拖垮播放
                exoCache = null; exoCacheQuotaMb = -1;
                return null;
            }
        }
        return exoCache;
    }
    static synchronized void releaseCacheLocked() {
        if (exoCache != null) {
            try { exoCache.release(); } catch (Throwable ignored) {}
            exoCache = null; exoCacheQuotaMb = -1;
        }
    }
    // 设置页清缓存：必须先 release 单例再删目录，否则同进程后续播放必报 IllegalState
    public static synchronized void clearMediaCache(android.content.Context c) {
        releaseCacheLocked();
        deleteRec(new java.io.File(c.getCacheDir(), "exo-media"));
    }
    static void deleteRec(java.io.File f) {
        if (f == null || !f.exists()) return;
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteRec(k);
        f.delete();
    }
    void cancelPrefetch() {
        prefetchGen++; // 先失效代际，尚未 assign writer 的预取线程也不会再开写
        if (prefetchWriter != null) {
            try { prefetchWriter.cancel(); } catch (Throwable ignored) {}
            prefetchWriter = null;
        }
    }

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Api.init(this);
        Img.cancelPrefetchQueue(); // 图片预加载让路在播流
        iptvUrls = getIntent().getStringArrayListExtra("iptvUrls");
        iptvNames = getIntent().getStringArrayListExtra("iptvNames");
        iptvIndex = getIntent().getIntExtra("iptvIndex", -1);
        if (iptvUrls == null && getIntent().getBooleanExtra("iptvFromCache", false)
                && MainActivity.iptvCache != null) {
            iptvUrls = new ArrayList<>(); iptvNames = new ArrayList<>();
            for (String[] ch : MainActivity.iptvCache) {
                iptvNames.add(ch[0]); iptvUrls.add(ch[1]);
            }
        }
        String localUri = getIntent().getStringExtra("localUri");
        if (iptvUrls != null && iptvIndex >= 0 && iptvIndex < iptvUrls.size())
            localUri = iptvUrls.get(iptvIndex);
        if (localUri != null) {
            String lname = iptvUrls != null && iptvNames != null && iptvIndex >= 0 && iptvIndex < iptvNames.size()
                ? iptvNames.get(iptvIndex) : getIntent().getStringExtra("localName");
            try { item = new JSONObject().put("Id", iptvUrls != null ? "iptv" : "local").put("Name", lname); }
            catch (Exception e) { item = new JSONObject(); }
            startTicks = 0; queue = null; itemId = iptvUrls != null ? "iptv" : "local"; source = new JSONObject(); msId = "local";
            FrameLayout root0 = new FrameLayout(this);
            root0.setBackgroundColor(0xFF000000); Ui.noClip(root0);
            view = new PlayerView(this);
            view.setUseController(false); view.setFocusable(false);
            root0.addView(view, new FrameLayout.LayoutParams(-1, -1));
            addMpvView(root0);
            hud = Ui.text(this, "", 15, Ui.TEXT, true); // 深色玻璃小卡（1.9.40 实拍紫色大卡压暂停）
            hud.setBackground(Ui.glass(this, 999));
            hud.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
            hud.setVisibility(View.GONE);
            FrameLayout.LayoutParams hp0 = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
            hp0.bottomMargin = Ui.dp(this, Ui.safeY(this) + 64); hp0.leftMargin = Ui.dp(this, Ui.safeX(this)); hp0.rightMargin = Ui.dp(this, Ui.safeX(this)); // 安全区内、进度条上方
            root0.addView(hud, hp0);
            try { if (view.getSubtitleView() != null) view.getSubtitleView().setVisibility(View.GONE); } catch (Exception ignored) {}
            subView = new androidx.media3.ui.SubtitleView(this);
            root0.addView(subView, new FrameLayout.LayoutParams(-1, -1));
            addSub2View(root0);
            addDanmakuView(root0);
            infoView = Ui.text(this, "", 15, 0xFFE8E8F0, false);
            infoView.setBackground(Ui.round(0xCC000000, 10, this));
            infoView.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 12));
            infoView.setVisibility(View.GONE);
            FrameLayout.LayoutParams ip0 = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
            ip0.topMargin = Ui.dp(this, Ui.safeY(this) + 82); ip0.leftMargin = Ui.dp(this, Ui.safeX(this));
            root0.addView(infoView, ip0);
            rootView = root0; setContentView(root0); buildOsd(); addLoadingView(root0); applyImmersive();
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            applyResizeMode(); applySubtitleStyle();
            subOffsetMs = loadSubOffset();
            handler.postDelayed(tickLoop, 250);
            buildPlayer(localUri, null, false);
            return;
        }
        try { item = new JSONObject(getIntent().getStringExtra("item")); } catch (Exception e) { finish(); return; }
        startTicks = getIntent().getLongExtra("startTicks", 0);
        wantAudioIdx = getIntent().getIntExtra("audioStreamIndex", -2);
        wantSubIdx = getIntent().getIntExtra("subStreamIndex", -2);
        queue = getIntent().getStringArrayListExtra("queue");
        itemId = item.optString("Id");
        JSONArray sources = Ui.arr(item, "MediaSources");
        source = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
        msId = source.optString("Id", itemId);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000); Ui.noClip(root);
        view = new PlayerView(this);
        view.setUseController(false); view.setFocusable(false);
        view.setControllerShowTimeoutMs(4000);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));
        addMpvView(root);
        applyResizeMode();
        // 自绘字幕层（隐藏 PlayerView 内置的），以便做字幕偏移
        try { if (view.getSubtitleView() != null) view.getSubtitleView().setVisibility(View.GONE); } catch (Exception ignored) {}
        subView = new androidx.media3.ui.SubtitleView(this);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(-1, -1);
        sp.bottomMargin = Ui.dp(this, Ui.safeY(this)); sp.leftMargin = Ui.dp(this, Ui.safeX(this)); sp.rightMargin = Ui.dp(this, Ui.safeX(this));
        root.addView(subView, sp);
        addSub2View(root);
        addDanmakuView(root);
        infoView = Ui.text(this, "", 15, 0xFFE8E8F0, false);
        infoView.setBackground(Ui.round(0xCC000000, 10, this));
        infoView.setPadding(Ui.dp(this, 18), Ui.dp(this, 12), Ui.dp(this, 18), Ui.dp(this, 12));
        infoView.setVisibility(View.GONE);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        // 浮层下移到 OSD 标题行之下（标题 top 36dp+两行约 64dp），不叠字
        ip.topMargin = Ui.dp(this, Ui.safeY(this) + 82); ip.leftMargin = Ui.dp(this, Ui.safeX(this));
        root.addView(infoView, ip);
        hud = Ui.text(this, "", 15, Ui.TEXT, true); // 深色玻璃小卡（1.9.40 实拍紫色大卡压暂停）
        hud.setBackground(Ui.glass(this, 999));
        hud.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 14), Ui.dp(this, 7));
        hud.setVisibility(View.GONE);
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hp.bottomMargin = Ui.dp(this, Ui.safeY(this) + 64); hp.leftMargin = Ui.dp(this, Ui.safeX(this)); hp.rightMargin = Ui.dp(this, Ui.safeX(this)); // 安全区内、进度条上方
        root.addView(hud, hp);
        rootView = root; setContentView(root); buildOsd(); addLoadingView(root); applyImmersive();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        float ds = Settings.defaultSpeed(this);
        for (int i = 0; i < speeds.length; i++) if (speeds[i] == ds) speedIdx = i;
        applySubtitleStyle();
        subOffsetMs = loadSubOffset();
        int sleep = Settings.sleepTimer(this);
        if (sleep == 2) sleepDeadlineMs = SystemClock.uptimeMillis() + 30 * 60 * 1000L;
        else if (sleep == 3) sleepDeadlineMs = SystemClock.uptimeMillis() + 60 * 60 * 1000L;
        handler.postDelayed(tickLoop, 250);
        startPlayback(false);
        startDanmakuAuto(); // 弹幕自动匹配（后台，不抢起播；失败静默）
    }

    // 字幕偏移按条目记忆：旧全局偏移会串到下一部片，台词整体对不上
    long loadSubOffset() {
        if (itemId == null || itemId.isEmpty()) return 0;
        return getSharedPreferences("musely", 0).getLong("subOffsetMs:" + itemId, 0);
    }
    void saveSubOffset() {
        if (itemId == null || itemId.isEmpty()) return;
        getSharedPreferences("musely", 0).edit().putLong("subOffsetMs:" + itemId, subOffsetMs).apply();
    }
    void applySubtitleStyle() {
        if (useMpv) applyMpvSubStyle();
        try {
            androidx.media3.ui.SubtitleView sv = subView;
            if (sv == null) return;
            sv.setFractionalTextSize(Settings.subFraction(Settings.subSize(this)));
            sv.setBottomPaddingFraction(Settings.subBottomFraction(Settings.subBottom(this)));
            int fg = Settings.subColor(this) == 1 ? 0xFFFFFF00 : Color.WHITE;
            int bg = Settings.subBg(this) ? 0xB3000000 : Color.TRANSPARENT;
            sv.setStyle(new CaptionStyleCompat(fg, bg, Color.TRANSPARENT,
                Settings.subOutline(this) ? CaptionStyleCompat.EDGE_TYPE_OUTLINE : CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, subTypeface()));
        } catch (Exception ignored) {}
    }

    Typeface subTypeface() {
        switch (Settings.subFont(this)) {
            case 1: return Typeface.SANS_SERIF;
            case 2: return Typeface.SERIF;
            case 3: return Typeface.MONOSPACE;
            case 4: return Typeface.DEFAULT_BOLD;
            default: return Typeface.DEFAULT;
        }
    }
    void showHud(String s) {
        hud.setText(s); hud.setVisibility(View.VISIBLE);
        handler.removeCallbacksAndMessages("hud");
        handler.postAtTime(() -> hud.setVisibility(View.GONE), "hud", SystemClock.uptimeMillis() + 2500);
    }

    // 播放沉浸式：隐藏状态栏/导航栏（immersive sticky），退出恢复；TV/模拟器均安全
    void applyImmersive() {
        try {
            android.view.Window w = getWindow();
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(
                        android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(android.view.WindowInsets.Type.statusBars()
                        | android.view.WindowInsets.Type.navigationBars());
                }
            } else {
                w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            }
        } catch (Throwable ignored) {}
    }
    void restoreImmersive() {
        try {
            android.view.Window w = getWindow();
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                android.view.WindowInsetsController c = w.getInsetsController();
                if (c != null) c.show(android.view.WindowInsets.Type.statusBars()
                    | android.view.WindowInsets.Type.navigationBars());
            } else {
                w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
            }
        } catch (Throwable ignored) {}
    }
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !activityDestroyed) applyImmersive();
    }
    // 低调加载指示：小转圈 + 正在准备播放…（内部自愈不再刷失败胶囊）
    void addLoadingView(FrameLayout root) {
        LinearLayout box = Ui.row(this);
        box.setBackground(Ui.round(0xCC1B1B21, 999, this));
        box.setPadding(Ui.dp(this, 20), Ui.dp(this, 12), Ui.dp(this, 22), Ui.dp(this, 12));
        box.setGravity(Gravity.CENTER_VERTICAL);
        ProgressBar spin = new ProgressBar(this);
        spin.setIndeterminate(true);
        box.addView(spin, new LinearLayout.LayoutParams(Ui.dp(this, 28), Ui.dp(this, 28)));
        TextView t = Ui.text(this, RouteMemory.recoveryText("prepare"), 17, Ui.TEXT, false);
        box.addView(t, Ui.lpm(-2, -2, Ui.dp(this, 14), 0, 0, 0));
        box.setVisibility(View.GONE);
        box.setFocusable(false);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        loadingView = box;
        root.addView(box, lp);
    }
    void showPreparing() { if (loadingView != null) loadingView.setVisibility(View.VISIBLE); }
    void hidePreparing() { if (loadingView != null) loadingView.setVisibility(View.GONE); }
    // 内部自愈静默化：只显示加载指示，详情进诊断；最终失败才弹错误卡
    void silentRecovery(String kind, String detail) {
        if (detail != null && !detail.isEmpty())
            Diagnostics.lastPlaybackDetail = "自愈[" + kind + "] " + detail + "\n" + streamCodecInfo();
        if (RouteMemory.isSilentRecovery(kind)) { hud.setVisibility(View.GONE); showPreparing(); }
        else showHud(RouteMemory.recoveryText(kind));
    }
    void addMpvView(FrameLayout root) {
        mpvView = new android.view.SurfaceView(this);
        mpvView.setVisibility(View.GONE);
        mpvView.setFocusable(false);
        root.addView(mpvView, new FrameLayout.LayoutParams(-1, -1));
    }
    boolean mpvAvailable() { return android.os.Build.VERSION.SDK_INT >= 26; }
    int desiredKernel() { return kernelOverride >= 0 ? kernelOverride : Settings.playerKernel(this); }
    int effectiveDecodeMode() { return decodeOverride >= 0 ? decodeOverride : Settings.decodeMode(this); }
    boolean hasPlayer() { return useMpv ? mpv != null : player != null; }
    long curPos() {
        if (useMpv && mpv != null) return mpv.positionMs();
        return player != null ? player.getCurrentPosition() : startTicks / 10000;
    }
    // 转码流位置是相对流起点的，绝对位置 = 流内位置 + 服务器偏移
    long absPos() { return curPos() + (currentIsTranscode ? transcodeOffsetTicks / 10000 : 0); }
    long absDur() { long d = curDur(); return d > 0 && currentIsTranscode ? d + transcodeOffsetTicks / 10000 : d; }
    long absBuf() { long b = curBuf(); return currentIsTranscode ? b + transcodeOffsetTicks / 10000 : b; }
    void seekAbs(long absMs) {
        if (currentIsTranscode && absMs < transcodeOffsetTicks / 10000 && !isLocal()) {
            // 目标在转码流起点之前：换新会话从该位置重新转码
            startTicks = Math.max(0, absMs) * 10000;
            reported = false; resetFailureFlags();
            startPlayback(true);
            return;
        }
        curSeek(currentIsTranscode ? Math.max(0, absMs - transcodeOffsetTicks / 10000) : absMs);
    }
    long curDur() {
        if (useMpv && mpv != null) return mpv.durationMs();
        return player != null ? player.getDuration() : 0;
    }
    long curBuf() {
        if (useMpv && mpv != null) return mpv.bufferedMs();
        return player != null ? player.getBufferedPosition() : 0;
    }
    boolean curPlaying() {
        if (useMpv && mpv != null) return mpv.isPlaying();
        return player != null && player.isPlaying();
    }
    void curPlay() { if (useMpv && mpv != null) mpv.setPaused(false); else if (player != null) player.play(); if (danmakuView != null) danmakuView.kick(); }
    void curPause() { if (useMpv && mpv != null) mpv.setPaused(true); else if (player != null) player.pause(); }
    void curSeek(long ms) {
        lastSeekUptime = SystemClock.uptimeMillis();
        synchronized (cueBuffer) { cueBuffer.clear(); } // seek 后旧 cue 无序挡路，字幕消失
        lastShownCues = null; lastExtText = null;
        if (useMpv && mpv != null) mpv.seekTo(ms);
        else if (player != null) player.seekTo(ms);
        if (danmakuView != null) danmakuView.kick(); // seek 后弹幕按新时间重排
    }
    String kernelName() { return useMpv ? "MPV" : "EXO"; }
    String actualDecoderDesc() {
        if (useMpv && mpv != null) {
            String hw = mpv.hwdecCurrent();
            String codec = mpv.videoCodec();
            if (hw.isEmpty() || hw.equals("no"))
                return "软解" + (codec.isEmpty() ? "" : " · " + codec);
            return "硬解 · " + hw + (codec.isEmpty() ? "" : " · " + codec);
        }
        if (!exoDecoderName.isEmpty())
            return (exoDecoderHw ? "硬解 · " : "软解 · ") + exoDecoderName;
        return "解码器初始化中";
    }
    String streamCodecInfo() {
        StringBuilder sb = new StringBuilder();
        JSONObject src = currentSrc != null ? currentSrc : source;
        if (src != null && !src.optString("Container").isEmpty())
            sb.append(src.optString("Container").toUpperCase(Locale.US));
        JSONArray streams = Ui.arr(src, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null) continue;
            String t = st.optString("Type");
            if (t.equals("Video")) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(st.optString("Codec", "?").toUpperCase(Locale.US));
                if (!st.optString("Profile").isEmpty()) sb.append(" ").append(st.optString("Profile"));
                if (st.optInt("Width") > 0) sb.append(" ").append(st.optInt("Width"))
                    .append("×").append(st.optInt("Height"));
                double fps = st.optDouble("RealFrameRate", st.optDouble("AverageFrameRate", 0));
                if (fps > 0) sb.append(" ").append(String.format(Locale.US, "%.0ffps", fps));
                if (st.optLong("BitRate") > 0)
                    sb.append(" ").append(String.format(Locale.US, "%.1fMbps", st.optLong("BitRate") / 1e6));
                String range = dvRangeField(st);
                if (!range.isEmpty() && !range.equalsIgnoreCase("SDR")) sb.append(" ").append(range);
            } else if (t.equals("Audio") && st.optBoolean("IsDefault")
                    && sb.indexOf(" · 音频 ") < 0) {
                sb.append(" · 音频 ").append(TrackLogic.normalizeCodec(st.optString("Codec"),
                    st.optString("Title"), st.optString("DisplayTitle")).toUpperCase(Locale.US));
                if (st.optInt("Channels") > 0) sb.append(" ").append(st.optInt("Channels")).append("ch");
            }
        }
        return sb.toString();
    }
    // ---- 1.9.15 按片源查音画 ----
    JSONObject selectedAudioStream() {
        // 1.9.20 官方路线：显式选轨 > 第一个默认轨 > 第一条，不再自动
        // 改选 AAC 立体声绕路（MPV 原生解 5.1(side)，语言/音质不被偷换）
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        JSONObject first = null, def = null;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null || !st.optString("Type").equals("Audio")) continue;
            if (wantAudioIdx >= 0 && st.optInt("Index", -1) == wantAudioIdx) return st;
            if (first == null) first = st;
            if (def == null && st.optBoolean("IsDefault")) def = st;
        }
        return def != null ? def : first;
    }
    int effectiveWantAudioIdx() {
        return wantAudioIdx >= 0 ? wantAudioIdx : -2;
    }
    boolean sourceIsDovi() { return dvProfile() != 0; }
    // 服务器 DV 字段写法不一：VideoRangeType=DOVIWithEL、VideoRange=
    // DolbyVision（Emby 实拍）、ExtendedVideoType=DolbyVisionProfile5 等，
    // 全收集喂 Dovi.parseProfile，漏认一处 MPV 就不纠色发绿（1.9.37）
    String dvRangeField(JSONObject st) {
        StringBuilder sb = new StringBuilder();
        for (String k : new String[]{"VideoRangeType", "VideoRange", "ExtendedVideoType"}) {
            String v = st.optString(k, "");
            if (!v.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(v);
        }
        String ext = st.optString("ExtendedVideoType", "");
        return ext.toLowerCase(Locale.US).contains("profile5") ? "DOVI"
            : ext.toLowerCase(Locale.US).contains("profile7") ? "DOVIWithEL"
            : ext.toLowerCase(Locale.US).contains("profile8") ? "DOVIWithHDR10"
            : sb.toString();
    }
    String audioSig() {
        JSONObject a = selectedAudioStream();
        return a == null ? "unknown-st"
            : AudioSourceLogic.sig(TrackLogic.normalizeCodec(a.optString("Codec"),
                a.optString("Title"), a.optString("DisplayTitle")), a.optInt("Channels"));
    }
    /** 实际输出声道：模拟器默认立体声下混（宿主多声道 float 转换
     *  缓冲大、延迟不可控），真机按用户声道选择不改。 */
    int effectiveAudioChannels() {
        return EmulatorLogic.isEmulator() ? 2 : Settings.audioChannels(this);
    }
    String syncSourceLabel() {
        if (Settings.audioDelayManual(this)) return "手动全局";
        if (!Settings.syncAutoComp(this)) return "零偏移";
        return emulatorHostMs > 0 ? "自动补偿+模拟器宿主估算" : "自动补偿";
    }
    /**
     * 生效延迟：手动全局校准优先；否则自动补偿——实测输出延迟
     * （AudioTrack.getLatency 减探针缓冲）+ 路由设备估算 + 模拟器
     * 宿主估算（1.9.33，检出模拟器才加，真机恒 0），死区 25ms
     * 只滤探针噪声（1.9.28 的 120 死区把未上报 63ms 全吃掉，
     * 自动量=0，MuMu 实测证伪），上限 600ms。avsync≈0 说明内核
     * 时钟自洽，慢在输出链路不可见延迟，补偿只动 audio-delay/
     * EXO 偏移层，不动解码/时钟架构。
     */
    long resolveAudioDelayMs() {
        long[] probe = AudioLatency.probeDetailed(effectiveAudioChannels());
        probeLatencyMs = probe[0]; probeBufferMs = probe[1];
        deviceExtraMs = AudioLatency.deviceExtraMs(this);
        emulatorHostMs = EmulatorLogic.isEmulator()
            ? Settings.emulatorHostAdvanceMs(this) : 0;
        autoAdvanceMs = Settings.syncAutoComp(this)
            ? SyncLogic.autoAdvanceMs(probeLatencyMs, probeBufferMs,
                deviceExtraMs + emulatorHostMs) : 0;
        return SyncLogic.effectiveDelayMs(Settings.audioDelayManual(this),
            Settings.audioDelayMs(this), autoAdvanceMs);
    }
    // 播放错误：居中卡片，不与左上集名/OSD 重叠；英文异常只进诊断
    void showErrorHud(String msg) { showErrorCard(msg); }
    void hideErrorCard() {
        if (errorCardView != null && rootView != null) rootView.removeView(errorCardView);
        errorCardView = null;
    }
    void showErrorCard(String msg) {
        hideErrorCard(); hideOsd(); closeDrawer(); hideEpStrip(); curPause();
        hud.setVisibility(View.GONE); hidePreparing();
        LinearLayout card = Ui.col(this);
        android.graphics.drawable.GradientDrawable bg = Ui.round(0xF21B1B21, 24, this);
        bg.setStroke(Ui.dp(this, 1), Ui.STROKE);
        card.setBackground(bg);
        card.setElevation(Ui.dp(this, 16));
        card.setPadding(Ui.dp(this, 40), Ui.dp(this, 36), Ui.dp(this, 40), Ui.dp(this, 32));
        card.addView(Ui.text(this, "播放失败", 26, Ui.TEXT, true));
        TextView body = Ui.text(this, msg, 16, Ui.SUB, false);
        body.setLineSpacing(0, 1.35f);
        card.addView(body, Ui.lpm(Ui.dp(this, 640), -2, 0, Ui.dp(this, 14), 0, Ui.dp(this, 26)));
        LinearLayout btns = Ui.row(this);
        Button retry = Ui.primaryButton(this, "重试");
        retry.setOnClickListener(v -> {
            hideErrorCard(); resetFailureFlags(); kernelOverride = -1;
            if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
            else startPlayback(false);
        });
        Button swap = Ui.button(this, useMpv ? "切 EXO 内核" : "切 MPV 内核");
        swap.setOnClickListener(v -> {
            hideErrorCard(); resetFailureFlags();
            kernelOverride = useMpv ? 0 : 1;
            if (kernelOverride == 1 && !mpvAvailable()) {
                showHud("MPV 内核需要 Android 8.0+，本机只能用 EXO");
                kernelOverride = 0;
            }
            if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
            else startPlayback(false);
        });
        Button back = Ui.button(this, "返回");
        back.setOnClickListener(v -> finish());
        btns.addView(retry, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        btns.addView(swap, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        btns.addView(back);
        card.addView(btns);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        errorCardView = card;
        rootView.addView(card, lp);
        retry.requestFocus();
    }
    // 英文异常 -> 用户能懂的中文；详情写诊断
    String friendlyError(String detail, int httpCode) {
        Diagnostics.lastPlaybackDetail = "内核 " + kernelName() + "（" + actualDecoderDesc() + "）\n"
            + detail + "\n" + streamCodecInfo()
            + (mpv != null ? "\nMPV 日志:\n" + mpv.logTailText() : "");
        if (httpCode == 401 || httpCode == 403) return "服务器拒绝了播放请求（登录可能失效），请重新登录或换个账号试试。";
        if (httpCode == 404) return "服务器上找不到这个媒体文件，可能已被删除或移动。";
        if (httpCode == 429 || httpCode >= 500) return "服务器繁忙或限流，稍等一会儿再重试。";
        String d = detail == null ? "" : detail;
        if (d.contains("DECODING") || d.contains("DECODER") || d.contains("黑屏"))
            return "这台设备解不了这个视频的编码，已自动尝试软解/换内核仍失败。";
        if (d.contains("IO_") || d.contains("网络") || d.contains("end-file"))
            return "读取播放流失败，可能是网络中断或服务器连接被重置。";
        return "播放没能开始，已自动重试多次仍失败。";
    }
    void resetFailureFlags() {
        triedTranscode = false; triedMpv = false; triedExoSw = false;
        triedFreshSession = false; triedCacheClear = false; triedFromStart = false;
        networkRetries = 0; decodeOverride = -1; blackWatchdogDone = false; mpvStallDone = false; stallWatchdogDone = false; stallLastPos = -1;
        bypassCache = false; mpvStage = 0;
        routeApplyDone = false; // 新一轮起播可重新套用记忆路线（自愈链内不重复套用）
    }
    String directStreamUrl() {
        // STRM：Path 即远程直链，直接播远程源，省一跳服务器中转（也不触发转码协商误判）
        String strm = Ui.strmUrl(currentSrc != null ? currentSrc : source);
        if (!strm.isEmpty()) return strm;
        // 官方 Emby Android TV 调用：/Videos/{Id}/stream.{Container}
        // ?DeviceId=..&MediaSourceId=..&Static=true&PlaySessionId=..
        // Static=true = 原文件原样下发（Direct Play），服务器不改封装；
        // 带容器扩展名帮解复用器正确识别（mkv/mp4/ts）。
        JSONObject src = currentSrc != null ? currentSrc : source;
        String cont = src == null ? "" : src.optString("Container").toLowerCase(Locale.US)
            .replaceAll("[^a-z0-9]", "");
        StringBuilder u = new StringBuilder(Api.server + "/Videos/" + itemId + "/stream"
            + (cont.isEmpty() ? "" : "." + cont)
            + "?Static=true&api_key=" + Api.token + "&MediaSourceId=" + msId
            + "&DeviceId=" + Api.deviceId);
        if (playSessionId != null && !playSessionId.isEmpty())
            u.append("&PlaySessionId=").append(playSessionId);
        return u.toString();
    }

    void startPlayback(boolean transcode) {
        showPreparing();
        // 1.9.20 大改（参考官方 Emby）：先 PlaybackInfo 协商再起播，
        // 不投机抢跑、不套路线记忆、不在起播时预载字幕/副字幕抢带宽。
        // 缓存/AI 字幕与副字幕延后到播放稳定后（见 buildExo/MPV 出画后调度），
        // 且服务器已有文本轨时缓存不覆盖（1.9.19 规则保留）。
        long maxBitrate = getSharedPreferences("musely", 0).getLong("maxBitrate", 0);
        fetchTranscode(maxBitrate, transcode || Settings.playMode(this) == 1);
    }

    // force=true：解码失败回退，必须真正转码，禁止直连/直通，拿不到转码流就明示原因
    void fetchTranscode(long maxBitrate, boolean force) {
        final int gen = playGen;
        try {
            JSONObject profile = MuselyDeviceProfile.build(this, maxBitrate);
            // 1.9.20：不再剔除软解/AC3 音频声明逼服务器转 AAC——那条 remux
            // 路线实测又卡又慢。按官方：声明真实能力，服务器判定直连就原文件播。
            JSONObject body = new JSONObject().put("DeviceProfile", profile)
                .put("UserId", Api.userId).put("MediaSourceId", msId)
                .put("StartTimeTicks", startTicks)
                .put("EnableDirectPlay", !force).put("EnableDirectStream", !force).put("EnableTranscoding", true)
                .put("AllowVideoStreamCopy", !force).put("AllowAudioStreamCopy", !force)
                .put("AutoOpenLiveStream", true);
            int effAudioIdx = effectiveWantAudioIdx();
            if (effAudioIdx >= 0) body.put("AudioStreamIndex", effAudioIdx);
            if (wantSubIdx >= -1) body.put("SubtitleStreamIndex", wantSubIdx);
            Api.postFast("/Items/" + itemId + "/PlaybackInfo", body, new Api.Cb() { // 快速通道不排队
                public void ok(JSONObject o) {
                    if (activityDestroyed || gen != playGen) return;
                    playSessionId = o.optString("PlaySessionId");
                    JSONArray ms = Ui.arr(o, "MediaSources");
                    JSONObject s = ms.length() > 0 ? ms.optJSONObject(0) : source;
                    if (s == null) s = source != null ? source : new JSONObject();
                    if (!s.optString("Id").isEmpty()) msId = s.optString("Id");
                    currentSrc = s;
                    String tUrl = s.optString("TranscodingUrl");
                    String dsu = s.optString("DirectStreamUrl");
                    // 官方 Emby 顺序：Direct Play（原文件 Static=true）优先；
                    // Direct Stream 是服务器实时改封装（transmux），只在不能
                    // 直连时才用——此前优先 remux 是音画慢+卡的嫌疑源，废弃。
                    if (!force && (s.optBoolean("SupportsDirectPlay", false)
                            || !Ui.strmUrl(s).isEmpty())) {
                        audioRemuxed = false;
                        buildPlayer(directStreamUrl(), s, false);
                    } else if (!force && s.optBoolean("SupportsDirectStream", false)
                            && !dsu.isEmpty()) {
                        audioRemuxed = true;
                        buildPlayer(dsu.startsWith("http") ? dsu : Api.server + dsu, s, false);
                    } else if (!tUrl.isEmpty()) {
                        audioRemuxed = false;
                        transcodeOffsetTicks = startTicks;
                        buildPlayer(tUrl.startsWith("http") ? tUrl : Api.server + tUrl, s, true);
                    } else if (force) {
                        boolean supports = s.optBoolean("SupportsTranscoding", true);
                        lastFailureDetail = (supports ? "服务器未提供转码流" : "服务器标记此媒体不支持转码")
                            + " · " + streamCodecInfo();
                        if (!tryMpvFallback("无转码可用"))
                            showErrorCard("服务器不支持转码，换内核直连也失败了。\n"
                                + streamCodecInfo()
                                + "\n详情已记录，可在设置→关于导出诊断包。");
                    } else {
                        audioRemuxed = false;
                        buildPlayer(directStreamUrl(), s, false);
                    }
                }
                public void err(String m) {
                    if (activityDestroyed || gen != playGen) return;
                    if (!force && !isLocal()) {
                        silentRecovery("negotiate", "播放协商失败 " + m);
                        buildPlayer(directStreamUrl(), null, false);
                    } else {
                        Diagnostics.lastPlaybackDetail = "PlaybackInfo 失败: " + m + "\n" + streamCodecInfo();
                        showErrorCard("获取播放信息失败，请检查网络后重试。\n" + streamCodecInfo());
                    }
                }
            });
        } catch (Exception e) { showHud(e.getMessage()); }
    }

    String causeSummary(PlaybackException e) {
        Throwable c = e.getCause();
        if (c == null) return "";
        String m = c.getMessage();
        if (m != null && m.length() > 120) m = m.substring(0, 120) + "…";
        return "（" + c.getClass().getSimpleName() + (m == null ? "" : ": " + m) + "）";
    }

    int httpCodeOf(Throwable t) {
        while (t != null) {
            if (t instanceof androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)
                return ((androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) t).responseCode;
            t = t.getCause();
        }
        return 0;
    }
    // EXO 失败 → MPV 直连重试（默认开）。成功发起返回 true
    boolean tryMpvFallback(String why) {
        if (isLocal() && iptvUrls == null && (currentUrl == null)) return false;
        if (!Settings.exoFallbackMpv(this) && kernelOverride != 1) return false;
        if (!mpvAvailable() || triedMpv) return false;
        triedMpv = true;
        kernelOverride = 1;
        if (absPos() > 0) startTicks = absPos() * 10000;
        silentRecovery("mpv", "EXO 失败切 MPV: " + why);
        String url = isLocal() ? currentUrl : directStreamUrl();
        buildPlayer(url, currentSrc, false);
        return true;
    }
    // 间歇性失败自愈链：换新会话 → 清该条目缓存 → 从头播 → MPV/软解/转码
    boolean tryRecovery(String why, boolean decodeErr, int httpCode) {
        if (absPos() > 0) startTicks = absPos() * 10000;
        // 1) 重新请求 PlaybackInfo 换新 PlaySessionId（旧会话过期/限流/会话数满时最有效）
        if (!isLocal() && !triedFreshSession) {
            triedFreshSession = true;
            long delay = (httpCode == 429 || httpCode == 503) ? 3000 : 600;
            silentRecovery("fresh", "换新会话: " + why);
            reportStoppedForce();
            final int gen = playGen; final String forItem = itemId;
            handler.postDelayed(() -> {
                if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                if (useMpv) { // MPV 同样换新会话后仍用 MPV 直连
                    fetchTranscode(getSharedPreferences("musely", 0).getLong("maxBitrate", 0), false);
                } else startPlayback(false);
            }, delay);
            return true;
        }
        // 3) 续播 seek 失败：从头播
        if (!triedFromStart && startTicks > 0 && !firstFrame) {
            triedFromStart = true;
            silentRecovery("fromStart", "续播起播失败改从头");
            startTicks = 0;
            if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
            else startPlayback(false);
            return true;
        }
        return false;
    }
    void reportStoppedForce() {
        if (isLocal()) return;
        try { Api.post("/Sessions/Playing/Stopped", reportBody(), noop()); } catch (Exception ignored) {}
        reported = false; // 新会话重新上报，避免服务器会话数堆积
    }
    void finalPlaybackError(String detail) {
        showErrorCard(friendlyError(detail, 0) + "\n" + streamCodecInfo()
            + " · 内核 " + kernelName() + "（" + actualDecoderDesc() + "）"
            + "\n详情已记录，可在设置→关于导出诊断包。");
    }

    void onPlaybackError(PlaybackException e) {
        int code = e.errorCode;
        boolean formatUnsupported = code == PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED
            || code == PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES;
        boolean decodeErr = formatUnsupported
            || code == PlaybackException.ERROR_CODE_DECODING_FAILED
            || code == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED
            || code == PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED;
        boolean networkErr = code >= 2000 && code < 3000; // ERROR_CODE_IO_*
        int httpCode = httpCodeOf(e);
        String detail = e.getErrorCodeName() + (httpCode > 0 ? " HTTP " + httpCode : "") + causeSummary(e);
        lastFailureDetail = detail;
        Diagnostics.lastPlaybackDetail = "EXO " + detail + "\n" + streamCodecInfo();
        if (absPos() > 0) startTicks = absPos() * 10000;
        if (httpCode == 401 || httpCode == 403 || httpCode == 404) {
            finalPlaybackError(detail); return; // 鉴权/不存在走自愈链无意义
        }
        // 解码/编码不支持：直达换内核/软解，不先同解码器黑三轮
        if ((formatUnsupported || decodeErr) && tryMpvFallback(detail)) return;
        if (decodeErr && effectiveDecodeMode() == 0 && !triedExoSw && !useMpv) {
            triedExoSw = true; decodeOverride = 2;
            silentRecovery("sw", "EXO 硬解失败改软解: " + detail);
            buildPlayer(currentUrl, currentSrc, currentIsTranscode);
            return;
        }
        // 间歇性/网络失败自愈：换会话/绕缓存/从头
        if (tryRecovery(detail, decodeErr, httpCode)) return;
        // MPV 不可用（Android 7 的 N1）：自动模式下 EXO 硬解失败改软解重试
        if (decodeErr && effectiveDecodeMode() == 0 && !triedExoSw && !useMpv) {
            triedExoSw = true; decodeOverride = 2;
            silentRecovery("sw", "EXO 硬解失败改软解: " + detail);
            buildPlayer(currentUrl, currentSrc, currentIsTranscode);
            return;
        }
        if (!currentIsTranscode && !triedTranscode && !isLocal()) {
            triedTranscode = true;
            silentRecovery("transcode", "直连失败切强制转码");
            startPlayback(true);
            return;
        }
        if (networkErr && networkRetries < 2 && currentUrl != null) {
            networkRetries++;
            silentRecovery("network", "网络中断重连 " + networkRetries);
            String u = currentUrl; JSONObject src = currentSrc; boolean tr = currentIsTranscode;
            final int gen = playGen; final String forItem = itemId;
            handler.postDelayed(() -> {
                if (!activityDestroyed && gen == playGen && forItem.equals(itemId))
                    buildPlayer(u, src, tr);
            },
                networkRetries * 3000L);
            return;
        }
        finalPlaybackError(detail);
    }
    // MPV 失败：同样先自愈（换会话/从头），再回退 EXO，最后报错带编码与错误码
    void onMpvError(String detail) {
        triedMpv = true; // 已试过 MPV，防 MPV->EXO->MPV 乒乓一轮
        lastFailureDetail = detail;
        if (mpv != null) Diagnostics.lastPlaybackDetail =
            "MPV " + detail + "\n" + streamCodecInfo() + "\nMPV 日志:\n" + mpv.logTailText();
        if (absPos() > 0) startTicks = absPos() * 10000;
        // MPV 分级自救（本地便宜重试先于换会话）：软解 -> gpu-next -> 证书放宽
        if (currentUrl != null && mpvStage < 3) {
            String log = mpv != null ? mpv.logTailText().toLowerCase(Locale.US) : "";
            boolean tlsErr = log.contains("tls") || log.contains("certificate")
                || log.contains("ssl") || detail.toLowerCase(Locale.US).contains("tls");
            if (mpvStage == 0 && effectiveDecodeMode() != 2) {
                mpvStage = 1;
                silentRecovery("sw", "MPV 硬解失败改软解");
                buildPlayer(currentUrl, currentSrc, currentIsTranscode);
                return;
            }
            if (mpvStage <= 1) {
                mpvStage = 2;
                silentRecovery("gpu", dvProfile() != 0
                    ? "MPV gpu-next 失败降 gpu 基础层" : "MPV 换 gpu-next 重试");
                buildPlayer(currentUrl, currentSrc, currentIsTranscode);
                return;
            }
            if (mpvStage == 2 && currentUrl.startsWith("https") && tlsErr
                    && OriginLogic.sameOrigin(currentUrl, Api.server)) {
                mpvStage = 3;
                Toast.makeText(this, "证书校验失败，已临时跳过校验重试（仅自家服务器本次播放）", Toast.LENGTH_LONG).show();
                silentRecovery("tls", "MPV 证书校验失败临时跳过");
                buildPlayer(currentUrl, currentSrc, currentIsTranscode);
                return;
            }
            // 非 TLS 错误不进 stage3：证书放宽只在确诊 TLS 时、且明示
        }
        if (tryRecovery(detail, true, 0)) return;
        if (kernelOverride != 0 && Settings.playerKernel(this) != 1) {
            // 本就是 EXO 回退过来的 MPV 又失败：不再回 EXO 打转
            if (!currentIsTranscode && !triedTranscode && !isLocal()) {
                triedTranscode = true; kernelOverride = 0;
                silentRecovery("transcode", "MPV 失败切强制转码");
                startPlayback(true);
                return;
            }
            finalPlaybackError("MPV " + detail);
            return;
        }
        kernelOverride = 0;
        silentRecovery("exo", "MPV 失败切 EXO: " + detail);
        if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
        else startPlayback(false);
    }

    void releaseExo() {
        if (player != null) {
            try { view.setPlayer(null); } catch (Exception ignored) {}
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {} // 必须释放解码器实例
            player = null;
        }
    }
    void destroyMpv() {
        if (mpv != null) { mpv.destroy(); mpv = null; }
        if (mpvView != null) mpvView.setVisibility(View.GONE);
    }
    // 当前源的杜比视界 profile（0=非 DV/未知，-1=是 DV 但 profile 不明）
    int dvProfile() {
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null || !st.optString("Type").equals("Video")) continue;
            int prof = Dovi.parseProfile(
                dvRangeField(st),
                st.optString("CodecTag", ""), st.optInt("DvProfile", 0));
            if (prof != 0) return prof;
        }
        return 0;
    }
    int dvCompat() {
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null || !st.optString("Type").equals("Video")) continue;
            return Dovi.compatId(dvRangeField(st),
                st.optString("CodecTag", ""));
        }
        return 0;
    }
    String dvBaseCodec() {
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st != null && st.optString("Type").equals("Video"))
                return st.optString("Codec", "hevc");
        }
        return "hevc";
    }
    boolean isDolbyVisionP5() { return dvProfile() == 5; }
    // 本机 DV 解码器声明支持的 profile 集合（MediaCodec profileLevels），进程内缓存
    static java.util.Set<Integer> dvDecoderProfilesCache = null;
    static synchronized java.util.Set<Integer> dvDecoderProfiles() {
        if (dvDecoderProfilesCache != null) return dvDecoderProfilesCache;
        java.util.Set<Integer> out = new java.util.HashSet<>();
        try {
            for (android.media.MediaCodecInfo info
                    : new android.media.MediaCodecList(
                        android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if (info.isEncoder()) continue;
                for (String mime : info.getSupportedTypes()) {
                    if (!mime.equals("video/dolby-vision")) continue;
                    try {
                        android.media.MediaCodecInfo.CodecCapabilities caps =
                            info.getCapabilitiesForType(mime);
                        if (caps.profileLevels == null) continue;
                        for (android.media.MediaCodecInfo.CodecProfileLevel pl : caps.profileLevels) {
                            if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheStn) out.add(5);
                            else if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb) out.add(7);
                            else if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheSt) out.add(8);
                            else if (pl.profile == android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtr) out.add(4);
                        }
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
        dvDecoderProfilesCache = out;
        return out;
    }
    String exoDvStrategy() {
        int prof = dvProfile();
        java.util.Set<Integer> dec = dvDecoderProfiles();
        return Dovi.exoStrategy(prof, dec.contains(prof), !dec.isEmpty(), dvBaseCodec());
    }
    boolean dvNativeDecoder() {
        int prof = dvProfile();
        java.util.Set<Integer> dec = dvDecoderProfiles();
        return dec.contains(prof) || (prof == -1 && !dec.isEmpty());
    }
    // P5/未知最终通路（1.9.38）：原生解码 > 本地纠色(显式开/本地文件) > 服务器转码
    String p5Route() {
        return Dovi.p5Route(dvProfile(), dvNativeDecoder(),
            isLocal(), Settings.dvLocalReshape(this));
    }
    boolean displaySupportsDv() {
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            if (android.os.Build.VERSION.SDK_INT >= 24 && d != null) {
                android.view.Display.HdrCapabilities hc = d.getHdrCapabilities();
                if (hc != null) for (int t : hc.getSupportedHdrTypes())
                    if (t == android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION)
                        return true;
            }
        } catch (Exception ignored) {}
        return false;
    }
    // 当前 DV 处理方式明示（详情面板/播放信息）：不冒充完整 DV
    boolean displaySupportsHdr() {
        try {
            android.view.Display d = getWindowManager().getDefaultDisplay();
            if (android.os.Build.VERSION.SDK_INT >= 24 && d != null) {
                android.view.Display.HdrCapabilities hc = d.getHdrCapabilities();
                if (hc != null) for (int t : hc.getSupportedHdrTypes())
                    if (t == android.view.Display.HdrCapabilities.HDR_TYPE_HDR10
                            || t == android.view.Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS
                            || t == android.view.Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION
                            || t == android.view.Display.HdrCapabilities.HDR_TYPE_HLG)
                        return true;
            }
        } catch (Exception ignored) {}
        return false;
    }
    // 内容色彩类型：SDR/HDR10/HLG/DV（浮层定位 + EXO HDR 色模式门控）
    String contentRange() {
        if (dvProfile() != 0) return Dovi.label(dvProfile(), dvCompat());
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null || !st.optString("Type").equals("Video")) continue;
            String r = (st.optString("VideoRangeType") + " " + st.optString("VideoRange"))
                .toUpperCase(Locale.US);
            if (r.contains("HDR10")) return "HDR10";
            if (r.contains("HLG")) return "HLG";
            return "SDR";
        }
        return "SDR";
    }
    boolean contentIsHdr() { return !contentRange().equals("SDR"); }
    void applyMpvColorOpts(java.util.Map<String, String> opts) {
        // 1.9.38 偏灰回归修复：1.9.37 强设 target bt.2020/PQ/1000nit，
        // 但 MPV 的 Android Surface 不带 HDR 元数据，电视按 SDR 显示
        // PQ 画面必然发灰，SDR 片也被套 HDR 目标一起灰。MPV 通路
        // 回归默认 SDR 目标（bt.709，libplacebo 自动色调映射 HDR/DV），
        // 不强设 target/tone-mapping——1.9.36 前无灰即此形态。
        // HDR 直通只在 EXO 通路经 COLOR_MODE_HDR 真生效（见 buildExoPlayer），
        // MPV 无法向电视信号 HDR，不假装直通。
    }
    String colorPathText() {
        // 实际通路回读（1.9.38）：不再报意图值——vo/hwdec/色彩参数读
        // mpv 实际 property，截图即可定位走的哪条路、纠色是否真生效
        int prof = dvProfile();
        String hdrSet = Settings.hdrOutput(this) == 0 ? "SDR映射" : "HDR直通";
        String disp = (displaySupportsDv() ? "电视支持DV" : "电视不支持DV")
            + "/" + (displaySupportsHdr() ? "支持HDR" : "未声明HDR");
        String route = p5Route();
        String content = "内容 " + contentRange() + " · ";
        String routeTx = route.isEmpty() ? "" : " · P5通路 " + route;
        if (currentIsTranscode)
            return "色彩通路 " + content + "服务器转码" + routeTx + "（" + hdrSet + " · " + disp + "）";
        if (useMpv && mpv != null) {
            String vo = mpv.getStr("vo"), prim = mpv.getStr("video-params/primaries");
            String gamma = mpv.getStr("video-params/gamma");
            String hw = mpv.hwdecCurrent();
            return "色彩通路 " + content + "MPV 实际vo " + (vo == null || vo.isEmpty() ? "?" : vo)
                + " · hwdec " + (hw.isEmpty() ? "?" : hw)
                + " · primaries " + (prim == null ? "?" : prim)
                + " · gamma " + (gamma == null ? "?" : gamma)
                + routeTx + "（" + hdrSet + " · " + disp + "）";
        }
        return "色彩通路 " + content + "EXO " + exoDvStrategy() + routeTx
            + " · DV解码器 " + dvDecoderProfiles() + "（" + hdrSet + " · " + disp + "）";
    }
    String dvHandlingText() {
        int prof = dvProfile();
        if (prof == 0) return "";
        if (currentIsTranscode)
            return Dovi.label(prof, dvCompat()) + " · 服务器转码/色调映射（颜色正确优先）";
        return Dovi.handlingText(prof, dvCompat(), useMpv, exoDvStrategy(),
            Dovi.mpvVo(prof, mpvStage));
    }
    JSONObject subStreamByIndex(int idx) {
        for (JSONObject st : serverSubStreams())
            if (st.optInt("Index") == idx) return st;
        return null;
    }
    // 当前实际生效的字幕流：显式选轨优先；默认时取 IsDefault（与详情页显示一致）
    JSONObject effectiveSubStream() {
        if (wantSubIdx >= 0) return subStreamByIndex(wantSubIdx);
        if (wantSubIdx == -1 || subOffSession || !Settings.subOn(this)) return null;
        for (JSONObject st : serverSubStreams())
            if (st.optBoolean("IsDefault")) return st;
        return null;
    }
    void buildPlayer(String url, JSONObject srcOverride, boolean isTranscode) {
        speculativeActive = false; // 任何重建都作废旧投机协商（投机路径在 build 后重新置位）
        if (activityDestroyed) return;
        cancelPrefetch(); hideErrorCard(); showPreparing();
        routeProven = false; // 每次新构建重新证明，成功后重新记住当前路线
        if (url == null || url.isEmpty()) { finalPlaybackError("播放地址为空"); return; }
        playGen++;
        flagsResetDone = false; stableSinceUptime = 0;
        currentUrl = url; currentSrc = srcOverride; currentIsTranscode = isTranscode;
        // DV P5/未知通路守卫（1.9.38 实拍仍绿）：无原生 DV 解码且未开
        // 本地纠色时绝不直连本地播（必绿/紫），强制服务器转码保颜色；
        // 转码已试过仍失败时放行 MPV 纠色作最后兜底，不死循环。
        if (!isTranscode && !isLocal() && iptvUrls == null
                && "transcode".equals(p5Route()) && !triedTranscode) {
            triedTranscode = true;
            silentRecovery("transcode", "杜比视界 P5 无原生解码，服务器转码保颜色");
            showHud("杜比视界 P5：本机无 DV 解码，服务器转码保颜色");
            startPlayback(true);
            return;
        }
        // 有原生 DV 解码器：走 EXO 原生 DV 真通路，不走 MPV 纠色
        if (!isTranscode && "native".equals(p5Route()) && desiredKernel() == 1) {
            kernelOverride = 0;
            silentRecovery("exo", "杜比视界原生解码走 EXO");
        }
        // 1.9.30 多路 Range 预取（设置开才走）：直连文件经本地代理分片
        // 并行拉取+稀疏缓存；启动失败静默回退直连。转码/HLS/本地/IPTV 不走。
        String playUrl = url;
        if (Settings.rangePrefetch(this) && !isTranscode && !isLocal() && iptvUrls == null
                && (url.startsWith("http://") || url.startsWith("https://"))
                && !url.contains(".m3u8")) {
            try {
                java.util.Map<String, String> hdrs = null;
                if (OriginLogic.sameOrigin(url, Api.server) && Api.token != null && !Api.token.isEmpty()) {
                    hdrs = new java.util.HashMap<>();
                    hdrs.put("X-Emby-Token", Api.token);
                }
                playUrl = RangeProxy.start(this, url, hdrs);
                silentRecovery("range", "多路Range预取代理已启用");
            } catch (Exception e) {
                playUrl = url; // 回退单连接直连
                silentRecovery("range", "Range代理启动失败回退直连: " + e.getMessage());
            }
        } else {
            RangeProxy.stop();
        }
        // 组播/RTSP EXO 支持弱，MPV 原生支持：自动走 MPV
        String lower = url == null ? "" : url.toLowerCase(Locale.US);
        if ((lower.startsWith("udp://") || lower.startsWith("rtp://") || lower.startsWith("rtsp://"))
                && desiredKernel() == 0 && mpvAvailable()) {
            kernelOverride = 1;
            silentRecovery("mpv", "组播/RTSP 自动 MPV");
        }
        // 杜比视界 P5 无 HDR10 兼容层：本机无 P5 DV 解码器时 EXO 只能绿/紫或黑屏，
        // 自动 MPV（gpu-next 纠色）；有原生 P5 解码器则留 EXO 原生 DV。
        // P7/P8 不强制切内核：EXO 以基础层解码器播 HDR10 BL，MPV 以 gpu-next 播 BL+RPU。
        if (!isTranscode && desiredKernel() == 0 && mpvAvailable()
                && "reshape".equals(p5Route())) {
            kernelOverride = 1;
            silentRecovery("mpv", "杜比视界 P5/未知profile 自动 MPV 纠色");
        }
        // PGS 等图形字幕：EXO 渲染不可靠（选了也不出字），本次自动切 MPV 原生渲染，
        // 不改用户内核设置；MPV 不可用（Android 7）则留在 EXO 并明说。
        JSONObject effSub = isLocal() ? null : effectiveSubStream();
        if (effSub != null && SubtitleLogic.shouldAutoMpvForGraphic(
                effSub.optString("Codec"), effSub.optBoolean("IsExternal"),
                mpvAvailable(), desiredKernel(), isTranscode,
                wantSubIdx == -1 || subOffSession, extSubActive)) {
            kernelOverride = 1;
            silentRecovery("mpv", "PGS 图形字幕自动 MPV: " + effSub.optString("Codec"));
            if (!graphicSubNotified) {
                graphicSubNotified = true;
                showHud("PGS 图形字幕已自动切换 MPV 内核渲染");
            }
        } else if (effSub != null && SubtitleLogic.isGraphicCodec(effSub.optString("Codec"))
                && !effSub.optBoolean("IsExternal") && !mpvAvailable() && !graphicSubNotified) {
            graphicSubNotified = true;
            showHud("PGS 图形字幕：本机无 MPV（需 Android 8+），EXO 可能无法渲染");
        }
        // 1.9.20：起播不探测 Trickplay/不预取章节图，scrub 时再按需探测，不抢带宽
        if (desiredKernel() == 1) {
            if (!mpvAvailable()) {
                silentRecovery("exo", "MPV 不可用改 EXO");
                kernelOverride = 0;
            } else if (buildMpvPlayer(playUrl, srcOverride, isTranscode)) {
                return;
            } else {
                kernelOverride = 0;
                silentRecovery("exo", "MPV 初始化失败改 EXO");
            }
        }
        buildExoPlayer(playUrl, srcOverride, isTranscode);
    }
    String ensureCaCert() {
        if (caCertPath != null) return caCertPath;
        try {
            java.io.File f = new java.io.File(getFilesDir(), "cacert.pem");
            if (!f.exists() || f.length() < 100000) {
                try (java.io.InputStream in = getAssets().open("cacert.pem");
                     java.io.OutputStream out = new java.io.FileOutputStream(f)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            caCertPath = f.getAbsolutePath();
            return caCertPath;
        } catch (Throwable t) { return null; }
    }
    boolean isLowEndDevice() {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                if (am.isLowRamDevice()) return true;
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0 && mi.totalMem < 2_500_000_000L) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
    boolean buildMpvPlayer(String url, JSONObject srcOverride, boolean isTranscode) {
        try {
            releaseExo();
            destroyMpv();
            useMpv = true;
            view.setVisibility(View.GONE);
            mpvView.setVisibility(View.VISIBLE);
            if (subView != null) subView.setCues(Collections.emptyList());
            // 1.9.27：选项顺序敏感（profile 必须先于 scale 等覆盖项），用 LinkedHashMap
            java.util.Map<String, String> opts = new java.util.LinkedHashMap<>();
            // mpv-android 原厂做法：profile=fast（bilinear 缩放、关 dither/
            // correct/linear-downscaling/sigmoid/hdr-compute-peak）。此前无 profile
            // 时走 mpv 桌面默认（lanczos/mitchell+线性缩放+HDR 峰值计算），电视
            // SoC 每帧渲染超时→晚帧被丢/judder，观感即轻微音画对不上。
            opts.put("profile", "fast");
            opts.put("user-agent", Api.UA);
            // 请求头：只给自家服务器带 token（IPTV 第三方不外泄）。
            // X-Emby-Authorization 含逗号会破坏 mpv list 选项解析，只发无逗号的 token 头。
            if (!Api.token.isEmpty() && OriginLogic.sameOrigin(url, Api.server))
                opts.put("http-header-fields",
                    "X-Emby-Token: " + Api.token + ",X-MediaBrowser-Token: " + Api.token);
            int dm = effectiveDecodeMode();
            boolean lowEnd = isLowEndDevice();
            // 硬解顺序：仅硬解优先 copy 保兼容；自动时高端机先 mediacodec 直通省拷贝，
            // 低端机 copy 更稳。仅软解/分级重试 stage>=1 强制软解。
            String hwdec;
            if (dm == 2 || mpvStage >= 1) hwdec = "no";
            else if (dm == 1) hwdec = "mediacodec-copy,mediacodec";
            // 自动档与 mpv-android 原厂 HWDECS 一致：mediacodec 直通优先
            // （零拷贝、帧延迟最低），copy 兜底；不再尾随 auto-safe 引入
            // 白名单外解码路径。低端机同样直通优先，失败有分级重试兜底。
            else hwdec = "mediacodec,mediacodec-copy";
            opts.put("hwdec", hwdec);
            opts.put("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1");
            opts.put("vd-lavc-software-fallback", dm == 1 && mpvStage == 0 ? "no" : "yes");
            opts.put("vd-lavc-threads", "0"); // 自动线程
            opts.put("ad-lavc-threads", "0");
            // 显示层丢帧比 decoder+vo 温和：软解跟不上时保同步少花屏
            opts.put("framedrop", "vo");
            // 缩放：profile=fast 已给 bilinear（软解/低端机原样用，保帧时）；
            // 仅非低端硬解把 scale/cscale 提到 spline36（dscale 保持 bilinear，
            // 4K 下缩不再走 mitchell+correct-downscaling 的重路径）。
            if (dm != 2 && mpvStage < 1 && !lowEnd) {
                opts.put("scale", "spline36"); opts.put("cscale", "spline36");
            }
            // DV 内容直接 gpu-next（libplacebo 做 RPU reshaping，P5 纠色靠它；
            // P7 为 BL+RPU，EL 未叠加）；gpu-next 失败分级降回 gpu 播基础层。
            opts.put("vo", Dovi.mpvVo(dvProfile(), mpvStage));
            // P5/未知 profile 强制软解：硬解帧 RPU 到不了 libplacebo，
            // gpu-next 纠不了色发绿发紫（1.9.37 实拍）；软解 RPU 完整到达
            String dvHwdec = Dovi.mpvHwdecOverride(dvProfile());
            if (dvHwdec != null) opts.put("hwdec", dvHwdec);
            // HDR 输出真生效：SDR 映射=bt.709 色调映射；HDR 直通且电视
            // 支持 HDR 才 bt.2020/PQ，电视不支持也映射 SDR 不发绿
            applyMpvColorOpts(opts);
            // 缓存/demuxer 精细化：中等缓冲兼顾低内存电视与流畅（低端档减半）
            if (bypassCache) {
                opts.put("cache", "no");
            } else {
                opts.put("cache", "yes");
                opts.put("demuxer-max-bytes", lowEnd ? "32M" : "64M"); // mpv-android 原厂上限，减电视内存压力
                opts.put("demuxer-max-back-bytes", lowEnd ? "15M" : "30M");
                opts.put("demuxer-readahead-secs", lowEnd ? "12" : "20");
                opts.put("cache-secs", lowEnd ? "12" : "20");
            }
            // 网络重连：弱网/线路抖动自动重连，15s 读写超时防假死
            opts.put("network-timeout", "30");
            opts.put("stream-lavf-o",
                "reconnect=1,reconnect_streamed=1,reconnect_delay_max=8,"
                + "reconnect_on_network_error=1,reconnect_on_http_error=4xx,5xx,"
                + "rw_timeout=15000000");
            opts.put("ytdl", "no");
            // TLS：libmpv 的 FFmpeg 是 mbedTLS 且不带 CA 库，不给 tls-ca-file 时
            // HTTPS 校验必失败（MPV 回退黑屏根因）。内置 Mozilla CA 包解到 filesDir。
            boolean ignoreCert = getSharedPreferences("musely", 0).getBoolean("ignoreCert", false);
            // 证书放宽只限自家服务器 origin；第三方流（IPTV 等）永不放宽。
            // stage>=3 是证书失败后的临时降级，进这里前已 toast 明示（见 onMpvError）。
            boolean ownOrigin = OriginLogic.sameOrigin(url, Api.server);
            if (ownOrigin && (ignoreCert || mpvStage >= 3)) {
                opts.put("tls-verify", "no");
            } else {
                String ca = ensureCaCert();
                if (ca != null) opts.put("tls-ca-file", ca);
                opts.put("tls-verify", "yes"); // CA 解包失败也 fail-closed，不静默关校验
            }
            // 代理与 Api.proxySelection 对齐：HTTP 代理直接给 MPV（含凭据）；
            // SOCKS5 经本地桥转 HTTP CONNECT（FFmpeg 不认 socks5://，给了会静默直连），
            // 桥含 RFC1929 账号密码认证。桥起不来则本次 MPV 构建失败回退 EXO
            //（EXO 走系统属性+Authenticator 的 SOCKS5），绝不静默直连泄漏。
            String mpvProxy = Api.mpvProxyUrl(this);
            if (mpvProxy == null) {
                useMpv = false;
                destroyMpv();
                view.setVisibility(View.VISIBLE);
                lastFailureDetail = "SOCKS5 代理桥启动失败";
                silentRecovery("exo", "SOCKS5 代理桥失败改 EXO");
                return false;
            }
            if (!mpvProxy.isEmpty()) opts.put("http-proxy", mpvProxy);
            String subLang = Settings.subLang(this);
            if (!subLang.equals("und")) opts.put("slang", subLang);
            String audLang = Settings.audioLang(this);
            if (!audLang.equals("und")) opts.put("alang", audLang);
            // 输出形态：非直通强制 audio-format=s16（1.9.33 明确 6ch
            // 也不放行 float——float 多声道在电视 HAL/模拟器宿主转换
            // 路径延迟大且不可控，s16 是已知稳定路）；声道按实际输出
            // 声道显式声明（模拟器立体声下混、真机按用户选择 2/5.1），
            // 与 EXO 的 maxAudioChannelCount 一致。直通不设，免挡 spdif。
            // 信息浮层回读 audio-out-params 验证实际 AO 格式（此前误读
            // audio-params 解码器格式，floatp 是解码输出非 AO 输出）。
            if (Settings.audioPassthrough(this)) {
                opts.put("audio-spdif", "ac3,eac3,dts,truehd");
            } else {
                opts.put("audio-format", "s16");
                opts.put("audio-channels",
                    effectiveAudioChannels() >= 6 ? "5.1" : "stereo");
            }
            // 音画同步：以音频时钟为准、倍速保音调、音频延迟校准（负=提前，治声音慢）
            audioDelayMs = resolveAudioDelayMs();
            // 1.9.27 音画审计（对照 mpv 官方默认 + mpv-android 原厂）：
            // 此前 1.9.23 外部建议加的三项全是偏离官方默认的嫌疑源，已删——
            // audio-wait-open=0.5（官方默认 0：开音频设备后等 0.5s 才送数据，
            // 无 audio-stream-silence 时纯属人为推迟音频起点）；
            // audio-buffer=0.15（官方默认 0.2：缩小 AudioTrack 最小缓冲，
            // 欠载与时间戳粒度都变差）；video-sync-max-video-change=1
            // （本就是默认值且只对 display-* 同步模式生效，audio 模式下惰性）。
            // 回到官方默认即不设这三项。video-sync=audio 是官方默认（音频
            // 主时钟），显式保留防未来默认变化。1.9.28：audio-delay =
            // 生效延迟（手动全局值或实测自动补偿，负=音频提前治声音慢，
            // 符号见 SyncLogic），不再是零偏移——所有片慢约半秒证明
            // 输出链路延迟没被时钟计入，零偏移必然对不上嘴型。
            opts.put("video-sync", "audio");
            opts.put("audio-pitch-correction", "yes");
            // mpv-android 原厂音频输出链：audiotrack 优先、opensles 兜底，
            // 并声明 media role 让系统按媒体通路给延迟/路由。
            opts.put("ao", "audiotrack,opensles");
            opts.put("audio-set-media-role", "yes");
            opts.put("opengl-es", "yes"); // mpv-android 原厂
            // mpv-android 原厂：把 Android 报告的刷新率告诉 mpv，
            // framedrop=vo 的晚帧判定才有真实 display FPS 可依
            //（不给时 VO 可能按无限 FPS 估，晚帧不丢、画面拖着走）。
            try {
                float rr = 0;
                if (android.os.Build.VERSION.SDK_INT >= 30 && getDisplay() != null)
                    rr = getDisplay().getRefreshRate();
                else if (getWindowManager() != null
                        && getWindowManager().getDefaultDisplay() != null)
                    rr = getWindowManager().getDefaultDisplay().getRefreshRate();
                if (rr > 10 && rr < 240)
                    opts.put("display-fps-override", String.valueOf(rr));
            } catch (Throwable ignored) {}
            opts.put("audio-delay", SyncLogic.mpvAudioDelaySec(audioDelayMs));
            mpv = new MpvPlayer(this, mpvView, opts, new MpvPlayer.Listener() {
                public void onFileLoaded() {
                    firstFrame = true; mpvStallDone = false; hidePreparing();
                    mpvLastPos = -1; mpvLastAdvanceUptime = SystemClock.uptimeMillis();
                    applyMpvSubStyle(); applyResizeMode(); applyMpvTrackSelection();
                    reportPlaying(); showOsd(false);
                }
                public void onEndFile(int reason, int error) {
                    if (reason == 0) { // EOF
                        android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
                        prefs.edit().putInt("watchFinished", prefs.getInt("watchFinished", 0) + 1).apply();
                        reportStopped(); nextEpisode();
                    } else if (reason == 4) { // ERROR
                        String log = mpv != null ? mpv.lastLog() : "";
                        onMpvError("end-file error=" + error + (log.isEmpty() ? "" : "（" + log + "）"));
                    }
                }
            });
            long seekMs = isTranscode
                ? Math.max(0, startTicks / 10000 - transcodeOffsetTicks / 10000)
                : startTicks / 10000;
            int intro = Settings.skipIntroSec(this);
            if (intro > 0 && !introSkipped && startTicks / 10000 < intro * 1000L) {
                introSkipped = true;
                seekMs = isTranscode ? Math.max(0, intro * 1000L - transcodeOffsetTicks / 10000) : intro * 1000L;
                showHud("跳过片头 " + intro + " 秒");
            }
            firstFrame = false; playStartUptime = SystemClock.uptimeMillis();
            mpv.load(url, seekMs, speeds[speedIdx]);
            if (!isTranscode || !triedTranscode) {
                android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
                prefs.edit().putInt("watchCount", prefs.getInt("watchCount", 0) + 1).apply();
            }
            reportPlaying();
            handler.removeCallbacks(progressLoop); handler.postDelayed(progressLoop, 10000);
            // 1.9.20：字幕缓存/副字幕/选集延后 12 秒，不与起播抢带宽
            handler.postDelayed(() -> { if (!activityDestroyed && !isLocal()) {
                loadCachedSubs(); loadSecondarySub(); ensureEpList(null); } }, 12000);
            showOsd(false);
            return true;
        } catch (Throwable t) {
            useMpv = false;
            destroyMpv();
            view.setVisibility(View.VISIBLE);
            lastFailureDetail = "MPV 初始化失败：" + t;
            return false;
        }
    }
    // MPV 加载后：外挂字幕 sub-add + 详情页轨道选择 + 字幕开关
    void applyMpvTrackSelection() {
        if (mpv == null) return;
        boolean subOn = wantSubIdx >= 0 || (Settings.subOn(this) && !subOffSession);
        // 外挂字幕逐个加入，选中的 select
        if (!currentIsTranscode && !isLocal()) {
            for (JSONObject es : externalSubs()) {
                int idx = es.optInt("Index");
                String subUrl = Api.server + "/Videos/" + itemId + "/" + msId + "/Subtitles/"
                    + idx + "/Stream." + (es.optString("Codec", "srt").toLowerCase().contains("ass") ? "ass" : "srt")
                    + "?api_key=" + Api.token;
                mpv.subAdd(subUrl, subOn && !extSubActive
                    && (wantSubIdx == idx || (wantSubIdx == -2 && es.optBoolean("IsDefault"))));
            }
        }
        // 音轨/内嵌字幕按序号对应（mpv track 顺序与流顺序一致，外挂字幕在后）
        List<MpvPlayer.Track> tracks = mpv.tracks();
        if (wantAudioIdx >= 0) {
            int ordinal = streamOrdinal("Audio", wantAudioIdx), seen = -1;
            for (MpvPlayer.Track t : tracks) if (t.type.equals("audio")) {
                seen++;
                if (seen == ordinal) { mpv.setAid(t.id); break; }
            }
        }
        if (wantAudioIdx == -2)
            applyMpvTrackMemory(tracks, "audio", "audioTrackLabel", "audioTrackLang", true);
        if (!subOn || wantSubIdx == -1 || extSubActive) mpv.setSid(-1);
        else if (wantSubIdx == -2)
            applyMpvTrackMemory(tracks, "sub", "subTrackLabel", "subTrackLang", false);
        else if (wantSubIdx >= 0) {
            // 若选的是外挂字幕上面已 select；内嵌则按序号选
            boolean external = false;
            for (JSONObject es : externalSubs()) if (es.optInt("Index") == wantSubIdx) external = true;
            if (!external) {
                int ordinal = streamOrdinal("Subtitle", wantSubIdx), seen = -1;
                for (MpvPlayer.Track t : tracks) if (t.type.equals("sub") && !t.external) {
                    seen++;
                    if (seen == ordinal) { mpv.setSid(t.id); break; }
                }
            }
        }
    }
    int streamOrdinal(String type, int streamIndex) {
        // MPV 内嵌轨顺序只数内嵌流：字幕序号必须排除外挂，否则外挂排前面时错位
        JSONArray streams = Ui.arr(source, "MediaStreams");
        int ord = -1;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st != null && st.optString("Type").equals(type)
                    && !(type.equals("Subtitle") && st.optBoolean("IsExternal"))) {
                ord++;
                if (st.optInt("Index") == streamIndex) return ord;
            }
        }
        return -1;
    }
    // MPV 跨集记忆：按保存的 label/lang 匹配轨道
    void applyMpvTrackMemory(List<MpvPlayer.Track> tracks, String type,
            String labelKey, String langKey, boolean isAudio) {
        android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
        String wantLabel = prefs.getString(labelKey, ""), wantLang = prefs.getString(langKey, "");
        if (wantLabel.isEmpty() && wantLang.isEmpty()) return;
        MpvPlayer.Track best = null;
        for (MpvPlayer.Track t : tracks) {
            if (!t.type.equals(type)) continue;
            if (!wantLabel.isEmpty() && wantLabel.equals(t.title)) { best = t; break; }
            if (best == null && !wantLang.isEmpty() && wantLang.equals(t.lang)) best = t;
        }
        if (best != null) { if (isAudio) mpv.setAid(best.id); else mpv.setSid(best.id); }
    }
    void applyMpvSubStyle() {
        if (mpv == null) return;
        float[] sizes = {36f, 48f, 60f, 72f};
        mpv.setRuntime("sub-font-size", String.valueOf(sizes[Math.max(0, Math.min(3, Settings.subSize(this)))]));
        mpv.setRuntime("sub-color", Settings.subColor(this) == 1 ? "#FFFFFF00" : "#FFFFFFFF");
        mpv.setRuntime("sub-back-color", Settings.subBg(this) ? "#B3000000" : "#00000000");
        mpv.setRuntime("sub-border-size", Settings.subOutline(this) ? "2" : "0");
        int[] pos = {100, 95, 88};
        mpv.setRuntime("sub-pos", String.valueOf(pos[Math.max(0, Math.min(2, Settings.subBottom(this)))]));
        String[] fonts = {"sans-serif", "sans-serif", "serif", "monospace", "sans-serif"};
        mpv.setRuntime("sub-font", fonts[Math.max(0, Math.min(4, Settings.subFont(this)))]);
        mpv.setRuntime("sub-bold", Settings.subFont(this) == 4 ? "yes" : "no");
        mpv.setRuntime("sub-delay", String.valueOf(subOffsetMs / 1000.0));
    }
    void buildExoPlayer(String url, JSONObject srcOverride, boolean isTranscode) {
        currentUrl = url; currentSrc = srcOverride; currentIsTranscode = isTranscode;
        // HDR 输出真生效（EXO）：直通且电视支持 HDR 才开窗口 HDR 色模式，
        // SDR 映射/电视不支持走默认色模式由系统色调映射，不发绿
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26)
                getWindow().setColorMode(Settings.hdrOutput(this) == 1 && displaySupportsHdr()
                        && contentIsHdr()
                    ? android.content.pm.ActivityInfo.COLOR_MODE_HDR
                    : android.content.pm.ActivityInfo.COLOR_MODE_DEFAULT);
        } catch (Exception ignored) {}
        trackRestorePending = true;
        useMpv = false;
        destroyMpv();
        view.setVisibility(View.VISIBLE);
        JSONObject src = srcOverride != null ? srcOverride : source;
        releaseExo();
        selector = new DefaultTrackSelector(this);
        boolean subOn = Settings.subOn(this);
        String subLang = Settings.subLang(this);
        DefaultTrackSelector.Parameters.Builder pb = selector.buildUponParameters()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, wantSubIdx == -1 || extSubActive
                || (wantSubIdx < 0 && (!subOn || subOffSession))) // 详情页显式选轨优先级最高；在线/缓存字幕渲染时关内嵌防双行
            .setSelectUndeterminedTextLanguage(subOn)
            .setMaxAudioChannelCount(effectiveAudioChannels()); // 模拟器立体声下混，真机按设置
        if (!subLang.equals("und")) pb.setPreferredTextLanguage(subLang);
        String audLang = Settings.audioLang(this);
        if (!audLang.equals("und")) pb.setPreferredAudioLanguage(audLang);
        selector.setParameters(pb);
        DefaultHttpDataSource.Factory httpFactory = new DefaultHttpDataSource.Factory()
            .setUserAgent(Api.UA).setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15000).setReadTimeoutMs(30000);
        // 自家服务器带 token 头（部分公益服只认头不认 api_key）；第三方 IPTV 不外泄
        if (!Api.token.isEmpty() && OriginLogic.sameOrigin(url, Api.server)) {
            java.util.Map<String, String> hdrs = new java.util.HashMap<>();
            hdrs.put("X-Emby-Token", Api.token);
            hdrs.put("X-MediaBrowser-Token", Api.token);
            hdrs.put("X-Emby-Authorization", Api.authHeader());
            httpFactory.setDefaultRequestProperties(hdrs);
        }
        // 1.9.20 大改：播放不走 SimpleCache 磁盘缓存（边播边写盘+span 锁
        // 是卡顿/报错源，官方 Emby 亦不缓存直连流）；LoadControl 用
        // Media3 原厂默认，不再自调缓冲时长/字节上限。
        androidx.media3.datasource.DataSource.Factory dsFactory = httpFactory;
        androidx.media3.exoplayer.LoadControl loadControl =
            new androidx.media3.exoplayer.DefaultLoadControl.Builder().build();
        final int decodeMode = effectiveDecodeMode();
        audioDelayMs = resolveAudioDelayMs();
        AudioSyncSink.delayMs = audioDelayMs;
        androidx.media3.exoplayer.DefaultRenderersFactory renderers =
            new androidx.media3.exoplayer.DefaultRenderersFactory(this) {
                @Override protected androidx.media3.exoplayer.audio.AudioSink buildAudioSink(
                        android.content.Context ctx, boolean floatOut, boolean playbackParams) {
                    // 原厂 DefaultAudioSink（Sonic/静音跳过/时间戳换算全
                    // 原厂）。1.9.28 修真 bug：此前起播延迟为 0 时不套
                    // AudioSyncSink，播放中手动校准只改静态字段、链路里
                    // 根本没有偏移层，EXO 下校准完全不生效——历次"调了
                    // 没用"的一部分原因。现在恒套偏移层（延迟 0 时位置
                    // 原样透传，零干预），自动补偿与手动校准都实时生效。
                    androidx.media3.exoplayer.audio.AudioSink sink =
                        super.buildAudioSink(ctx, floatOut, playbackParams);
                    return new AudioSyncSink(sink);
                }
            }
                // ON（非 PREFER）：MediaCodec 音频优先、FFmpeg 只兜底不支持的编码。
                // 此前 PREFER 让 AAC/AC3 等也走 FFmpeg 软解，缓冲更大、时间戳漂移，
                // 是声音比画面慢的根因之一；DTS/TrueHD/FLAC 无硬解时仍自动用 FFmpeg。
                .setExtensionRendererMode(ffmpegOn()
                    ? androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                    : androidx.media3.exoplayer.DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                // 自动模式：硬解初始化失败自动回退下一个解码器（含软解），不再直接黑屏报错
                .setEnableDecoderFallback(decodeMode == 0)
                .setMediaCodecSelector((mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
                    // 杜比视界基础层回退：Media3 1.5 只对 P4/P8 自动回退 HEVC，
                    // P7 双层会无解码器黑屏。本机无该 profile 的 DV 解码器时，
                    // 把 video/dolby-vision 的解码器列表换成基础层（HEVC/AV1）列表：
                    // 渲染器按 codecInfo.codecMimeType 配置 MediaFormat，于是以
                    // video/hevc 打开同一码流，EL/RPU NAL 被跳过，得到 HDR10 BL。
                    // P5 无兼容层不走这条（exoDvStrategy=none，已路由 MPV/转码）。
                    String queryMime = mimeType;
                    if (mimeType.equals("video/dolby-vision")
                            && exoDvStrategy().equals("bl"))
                        queryMime = Dovi.blMime(dvBaseCodec());
                    java.util.List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> all =
                        androidx.media3.exoplayer.mediacodec.MediaCodecUtil.getDecoderInfos(
                            queryMime, requiresSecureDecoder, requiresTunnelingDecoder);
                    if (decodeMode == 0 || !mimeType.startsWith("video/")) return all;
                    java.util.List<androidx.media3.exoplayer.mediacodec.MediaCodecInfo> filtered =
                        new java.util.ArrayList<>();
                    for (androidx.media3.exoplayer.mediacodec.MediaCodecInfo info : all) {
                        boolean hw = info.hardwareAccelerated && !info.softwareOnly;
                        if (decodeMode == 1 ? hw : !hw) filtered.add(info);
                    }
                    return filtered.isEmpty() ? all : filtered;
                });
        player = new ExoPlayer.Builder(this).setTrackSelector(selector).setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK) // 防电视盒子 WiFi 休眠断流卡顿
            .setRenderersFactory(renderers)
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                // 1.9.14 回滚 1.9.13 FLAG_LOW_LATENCY：低延迟通路小缓冲在
                // 模拟器/电视上欠载卡顿且对音画无帮助，恢复普通媒体通路。
                .build(), false)
            .setMediaSourceFactory(new DefaultMediaSourceFactory(this).setDataSourceFactory(dsFactory)).build();
        view.setPlayer(player);

        MediaItem.Builder mb = new MediaItem.Builder().setUri(Uri.parse(url));
        if (isTranscode || url.contains(".m3u8")) mb.setMimeType(MimeTypes.APPLICATION_M3U8);
        else if (url.contains(".mpd")) mb.setMimeType(MimeTypes.APPLICATION_MPD); // MPEG-DASH
        // 外挂字幕 sidecar：仅直连模式加第一个外挂字幕；转码模式不加，
        // 避免字幕流加载失败拖垮转码播放（转码流自带/内嵌字幕走轨道选择）
        List<MediaItem.SubtitleConfiguration> subs = new ArrayList<>();
        JSONArray streams = isTranscode ? new JSONArray() : Ui.arr(src, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject s = streams.optJSONObject(i);
            if (s != null && s.optString("Type").equals("Subtitle") && s.optBoolean("IsExternal")
                    && SubtitleLogic.exoSidecarOk(s.optString("Codec"))) {
                // 只挂想要的那条（或第一条）外挂 sidecar：全挂时任一加载失败
                // 都可能拖垮播放报错+自愈重建致卡；ASS 不进 sidecar 走自绘下载
                if (wantSubIdx >= 0 ? s.optInt("Index") != wantSubIdx : !subs.isEmpty()) continue;
                String codec = s.optString("Codec", "srt").toLowerCase();
                String mime = codec.contains("ass") || codec.contains("ssa") ? MimeTypes.TEXT_SSA
                    : codec.contains("vtt") ? MimeTypes.TEXT_VTT : MimeTypes.APPLICATION_SUBRIP;
                String subUrl = Api.server + "/Videos/" + itemId + "/" + msId + "/Subtitles/"
                    + s.optInt("Index") + "/Stream." + (mime.equals(MimeTypes.TEXT_SSA) ? "ass" : "srt")
                    + "?api_key=" + Api.token;
                boolean isWanted = wantSubIdx >= 0 ? s.optInt("Index") == wantSubIdx
                    : subs.isEmpty();
                subs.add(new MediaItem.SubtitleConfiguration.Builder(Uri.parse(subUrl))
                    .setId("musely-ext-" + s.optInt("Index"))
                    .setMimeType(mime).setLanguage(s.optString("Language", Settings.subLang(this)))
                    .setLabel(s.optString("DisplayTitle", "字幕"))
                    .setSelectionFlags(subOn && !extSubActive && wantSubIdx != -1 && isWanted
                        ? C.SELECTION_FLAG_DEFAULT : 0).build());
            }
        }
        if (!subs.isEmpty()) mb.setSubtitleConfigurations(subs);
        player.setMediaItem(mb.build());
        synchronized (cueBuffer) { cueBuffer.clear(); }
        lastShownCues = null;
        if (subView != null) subView.setCues(Collections.emptyList());
        firstFrame = false; blackWatchdogDone = false;
        playStartUptime = SystemClock.uptimeMillis();
        exoDecoderName = "";
        player.addAnalyticsListener(new androidx.media3.exoplayer.analytics.AnalyticsListener() {
            public void onAudioUnderrun(EventTime eventTime, int bufferSize,
                    long bufferSizeMs, long elapsedSinceLastFeedMs) {
                // 1.9.12：欠载只计数进诊断，不再原地 seek"重同步"——seek 本身
                // 会打断音频时钟重新对齐，制造新的音画差；原厂 ExoPlayer 靠
                // 音频主时钟自愈。计数在信息浮层可见，定位卡顿/漂移来源。
                audioUnderrunCount++;
            }
            public void onDroppedVideoFrames(EventTime eventTime, int droppedFrames,
                    long elapsedMs) {
                droppedVideoFrames += droppedFrames;
            }
            public void onVideoDecoderInitialized(EventTime eventTime, String decoderName,
                    long initializedTimestampMs, long initializationDurationMs) {
                exoDecoderName = decoderName;
                exoDecoderHw = !(decoderName.startsWith("OMX.google.") || decoderName.startsWith("c2.android.")
                    || decoderName.contains(".google.") || decoderName.toLowerCase(Locale.US).contains("ffmpeg"));
            }
        });
        player.addListener(new Player.Listener() {
            public void onRenderedFirstFrame() { firstFrame = true; hidePreparing(); }
            public void onPlayerError(PlaybackException e) { onPlaybackError(e); }
            public void onCues(androidx.media3.common.text.CueGroup cg) {
                CueEntry e = new CueEntry();
                e.timeUs = cg.presentationTimeUs;
                e.cues = new ArrayList<>(cg.cues);
                synchronized (cueBuffer) {
                    cueBuffer.add(e);
                    while (cueBuffer.size() > 400) cueBuffer.remove(0);
                }
            }
            public void onPlaybackStateChanged(int state) {
                if (state == Player.STATE_ENDED) {
                    android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
                    prefs.edit().putInt("watchFinished", prefs.getInt("watchFinished", 0) + 1).apply();
                    reportStopped(); nextEpisode();
                }
            }
            public void onTracksChanged(Tracks tracks) {
                applyFrameRate();
                applyExoWantTracks(tracks); // 详情/面板显式选轨真覆盖，不只靠语言偏好
                if (!trackRestorePending) return;
                trackRestorePending = false;
                restoreTrack(tracks, C.TRACK_TYPE_AUDIO, "audioTrackLabel", "audioTrackLang");
                restoreTrack(tracks, C.TRACK_TYPE_TEXT, "subTrackLabel", "subTrackLang");
            }
        });
        player.prepare();
        // 直连：seek 到续播位置；转码：服务器已按 StartTimeTicks 偏移，
        // 仅当目标位置超过偏移（网络重试场景）时 seek 差值，避免双重偏移
        long seekMs = isTranscode
            ? Math.max(0, startTicks / 10000 - transcodeOffsetTicks / 10000)
            : startTicks / 10000;
        // 跳过片头：从头播（或续播位置还在片头内）时自动跳
        int intro = Settings.skipIntroSec(this);
        if (intro > 0 && !introSkipped && startTicks / 10000 < intro * 1000L) {
            introSkipped = true;
            seekMs = isTranscode ? Math.max(0, intro * 1000L - transcodeOffsetTicks / 10000) : intro * 1000L;
            showHud("跳过片头 " + intro + " 秒");
        }
        if (seekMs > 0) player.seekTo(seekMs);
        player.setPlaybackParameters(new androidx.media3.common.PlaybackParameters(speeds[speedIdx], 1f)); // 保音调
        player.setPlayWhenReady(true);
        if (!isTranscode || !triedTranscode) {
            android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
            prefs.edit().putInt("watchCount", prefs.getInt("watchCount", 0) + 1).apply();
        }
        reportPlaying();
        // 1.9.20：播放中不预取下一集（抢带宽致卡），连播时再起播
        handler.removeCallbacks(progressLoop); handler.postDelayed(progressLoop, 10000);
        // 1.9.20：副字幕/选集/缓存字幕延后 12 秒播放稳定后再加载，不抢起播带宽
        handler.postDelayed(() -> { if (!activityDestroyed && !isLocal()) {
            loadCachedSubs(); loadSecondarySub(); ensureEpList(null); } }, 12000);
        // 有效字幕是外挂 ASS/SSA：不进 sidecar（防报错拖垮播放），下载自绘渲染
        JSONObject effExt = isLocal() || isTranscode ? null : effectiveSubStream();
        if (effExt != null && effExt.optBoolean("IsExternal")
                && !SubtitleLogic.exoSidecarOk(effExt.optString("Codec"))
                && SubtitleLogic.isTextCodec(effExt.optString("Codec"))
                && !extSubActive && wantSubIdx != -1 && !subOffSession) {
            final JSONObject st = effExt; final int gen2 = playGen;
            handler.postDelayed(() -> {
                if (!activityDestroyed && gen2 == playGen && !extSubActive && !useMpv)
                    downloadServerSub(st);
            }, 600);
        }
        showOsd(false);
    }

    int outroCountdown = -1;
    void startOutroCountdown() {
        outroCountdown = 5;
        Runnable step = new Runnable() {
            public void run() {
                if (outroCountdown < 0) return; // 已取消
                if (!curPlaying() || !isForeground) { handler.postDelayed(this, 1000); return; }
                if (outroCountdown == 0) { outroCountdown = -1; reportStopped(); nextEpisode(); return; }
                showHud(outroCountdown + " 秒后连播下一集（返回键取消）");
                outroCountdown--;
                handler.postDelayed(this, 1000);
            }
        };
        handler.post(step);
    }
    void applyResizeMode() {
        int m = Settings.resizeMode(this);
        if (useMpv && mpv != null) {
            // MPV 近似对应：适应/填充(panscan裁剪)/拉伸(强制宽高比)；按宽/按高 MPV 无直接等价，按适应
            mpv.setRuntime("panscan", m == 1 ? "1.0" : "0");
            if (m == 2) {
                android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
                mpv.setRuntime("video-aspect-override",
                    String.valueOf((double) dm.widthPixels / Math.max(1, dm.heightPixels)));
            } else mpv.setRuntime("video-aspect-override", "-1");
            return;
        }
        view.setResizeMode(m == 1 ? androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            : m == 2 ? androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL
            : m == 3 ? androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH
            : m == 4 ? androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT
            : androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT);
    }
    Runnable tickLoop = new Runnable() {
        public void run() {
            if (activityDestroyed) return;
            if (hasPlayer()) {
                renderCues(); renderSub2();
                if (danmakuView != null && curPlaying()) danmakuView.kick();
                if (osdVisible) {
                    updateOsd();
                    if (drawerView == null && (epStripView == null || epStripView.getVisibility() != View.VISIBLE)
                            && curPlaying() && SystemClock.uptimeMillis() > osdHideAt) hideOsd();
                }
                if (infoOn) updateInfo();
                long pos = absPos(), dur = absDur();
                boolean ready = useMpv ? (mpv != null && mpv.isLoaded())
                    : player.getPlaybackState() == Player.STATE_READY;
                // 黑屏看门狗：EXO 在播、进度在走，但 7 秒没渲染出首帧（硬解选错/Surface 问题）
                if (!useMpv && !firstFrame && !blackWatchdogDone && ready && curPlaying()
                        && SystemClock.uptimeMillis() - playStartUptime > 7000 && pos > 1500) {
                    blackWatchdogDone = true;
                                lastFailureDetail = "EXO 黑屏无画面（进度在走、无首帧，解码器 "
                        + (exoDecoderName.isEmpty() ? "未知" : exoDecoderName) + "）";
                    if (!tryRecovery(lastFailureDetail, true, 0)
                            && !tryMpvFallback("黑屏无画面")) {
                        if (effectiveDecodeMode() == 0 && !triedExoSw) {
                            triedExoSw = true; decodeOverride = 2;
                            silentRecovery("sw", "黑屏改 EXO 软解");
                            buildPlayer(currentUrl, currentSrc, currentIsTranscode);
                        } else if (!currentIsTranscode && !triedTranscode && !isLocal()) {
                            // N1 等无 MPV 设备黑屏的最后手段：服务器转码
                            triedTranscode = true;
                            silentRecovery("transcode", "黑屏切强制转码");
                            startPlayback(true);
                        } else finalPlaybackError(lastFailureDetail);
                    }
                }
                // 起播成功证明（有画面、在播、>3 秒）：记住本次路线，下次一次到位
                if (!routeProven && ready && curPlaying() && firstFrame
                        && SystemClock.uptimeMillis() - playStartUptime > 3000) {
                    hidePreparing(); routeProven = true; // 1.9.20 不再记路线
                }
                // 稳定播放 8 秒后重置失败标志：之后再故障仍有完整自愈链
                if (!flagsResetDone && ready && curPlaying() && (useMpv || firstFrame)) {
                    if (stableSinceUptime == 0) stableSinceUptime = SystemClock.uptimeMillis();
                    else if (SystemClock.uptimeMillis() - stableSinceUptime > 8000) {
                        flagsResetDone = true;
                        boolean wasTranscode = triedTranscode;
                        boolean keepBypass = bypassCache; int keepDecode = decodeOverride;
                        int keepStage = mpvStage;
                        resetFailureFlags();
                        // 保留正在生效的成功路线，只重置 tried 计数
                        bypassCache = keepBypass; decodeOverride = keepDecode; mpvStage = keepStage;
                        triedTranscode = wasTranscode && currentIsTranscode;
                    }
                } else if (!curPlaying()) stableSinceUptime = 0;
                // 通用停滞看门狗：想播但位置 20 秒不动（起播卡缓冲/网络假死）→ 自愈链，不无限转圈
                boolean wantPlay = useMpv ? (mpv != null && mpv.wantPlay())
                    : (player != null && player.getPlayWhenReady()
                        && player.getPlaybackState() != Player.STATE_ENDED);
                if (wantPlay && errorCardView == null && scrubTargetMs < 0) {
                    if (pos != stallLastPos) {
                        stallLastPos = pos;
                        stallSinceUptime = SystemClock.uptimeMillis();
                    } else if (!stallWatchdogDone && stallSinceUptime > 0
                            && SystemClock.uptimeMillis() - stallSinceUptime > 20000
                            && SystemClock.uptimeMillis() - playStartUptime > 20000
                            && SystemClock.uptimeMillis() - lastSeekUptime > 20000) {
                        stallWatchdogDone = true;
                                        lastFailureDetail = "播放停滞 20 秒（位置不动，内核 " + kernelName() + "）";
                        silentRecovery("stall", lastFailureDetail);
                        if (useMpv) onMpvError(lastFailureDetail);
                        else if (!tryRecovery(lastFailureDetail, false, 0)
                                && !tryMpvFallback("播放停滞"))
                            finalPlaybackError(lastFailureDetail);
                    }
                } else {
                    stallLastPos = pos;
                    stallSinceUptime = SystemClock.uptimeMillis();
                }
                // MPV 卡死看门狗：已加载未暂停未缓冲但位置 12 秒不动
                if (useMpv && mpv != null && mpv.isLoaded() && curPlaying() && !mpv.isBuffering()) {
                    if (pos != mpvLastPos) {
                        mpvLastPos = pos;
                        mpvLastAdvanceUptime = SystemClock.uptimeMillis();
                    } else if (!mpvStallDone
                            && SystemClock.uptimeMillis() - mpvLastAdvanceUptime > 12000
                            && SystemClock.uptimeMillis() - playStartUptime > 15000) {
                        mpvStallDone = true;
                        onMpvError("播放卡死（位置 12 秒不动）");
                    }
                } else if (useMpv) {
                    // 暂停/缓冲期间刷新计时，恢复播放不误判卡死
                    mpvLastPos = curPos();
                    mpvLastAdvanceUptime = SystemClock.uptimeMillis();
                }
                // Lenna/KSPlayer 思路：不做 avsync 漂移自动校准（旧逻辑会累积污染共享延迟），信音频主时钟。
                if (skipBtn != null) {
                    int introSec = Settings.skipIntroSec(PlayerActivity.this);
                    boolean showSkip = introSec > 0 && pos < introSec * 1000L && ready
                        && drawerView == null;
                    skipBtn.setVisibility(showSkip ? View.VISIBLE : View.GONE);
                }
                // 跳过片尾：提前连播/结束
                int outro = Settings.skipOutroSec(PlayerActivity.this);
                if (outro > 0 && !outroDone && dur > 0 && pos > 0 && dur - pos <= outro * 1000L
                        && ready && curPlaying() && isForeground) {
                    outroDone = true;
                    startOutroCountdown();
                }
                if (isForeground && sleepDeadlineMs > 0 && SystemClock.uptimeMillis() >= sleepDeadlineMs) {
                    sleepDeadlineMs = 0;
                    showHud("睡眠定时到，停止播放");
                    reportStopped(); finish(); return;
                }
            }
            // 自适应 tick：OSD/信息浮层/自绘字幕在场才 250ms 高频；
            // 纯播放只跑看门狗/片尾/睡眠，降到 1000ms，主线程与 JNI 都省
            boolean needFast = osdVisible || infoOn || extSubActive || !cueBuffer.isEmpty()
                || !sub2Times.isEmpty() || (skipBtn != null && skipBtn.getVisibility() == View.VISIBLE)
                || !firstFrame;
            handler.postDelayed(this, needFast ? 250 : 1000);
        }
    };
    void renderCues() {
        if (subView == null || !hasPlayer()) return;
        if (useMpv && !extSubActive) {
            // MPV 自己渲染内嵌/外挂字幕（libass），自绘层清空防双行
            if (lastShownCues != null && !lastShownCues.isEmpty()) {
                lastShownCues = Collections.emptyList();
                subView.setCues(lastShownCues);
            }
            return;
        }
        if (subOffSession && !extSubActive) {
            if (lastShownCues != null && !lastShownCues.isEmpty()) {
                lastShownCues = Collections.emptyList(); subView.setCues(lastShownCues);
            }
            return;
        }
        if (extSubActive) {
            long eff = absPos() - subOffsetMs;
            String show = null;
            synchronized (extSubTimes) {
                for (int i = 0; i < extSubTimes.size(); i++) {
                    long[] t = extSubTimes.get(i);
                    if (eff >= t[0] && eff <= t[1] && i < extSubTexts.size()) { show = extSubTexts.get(i); break; }
                    if (t[0] > eff) break;
                }
            }
            if (show == null ? lastExtText != null : !show.equals(lastExtText)) {
                lastExtText = show;
                lastShownCues = show == null ? Collections.emptyList()
                    : Collections.singletonList(new androidx.media3.common.text.Cue.Builder().setText(show).build());
                subView.setCues(lastShownCues);
            }
            return;
        }
        long effUs = (curPos() - subOffsetMs) * 1000L;
        List<androidx.media3.common.text.Cue> show = null;
        synchronized (cueBuffer) {
            for (CueEntry e : cueBuffer) {
                if (e.timeUs <= effUs) show = e.cues; else break;
            }
        }
        if (show != lastShownCues) {
            lastShownCues = show;
            subView.setCues(show == null ? Collections.emptyList() : show);
        }
    }
    void updateInfo() {
        StringBuilder sb = new StringBuilder();
        sb.append(currentIsTranscode ? "转码播放" : "直连播放");
        JSONArray vs = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < vs.length(); i++) {
            JSONObject s = vs.optJSONObject(i);
            if (s.optString("Type").equals("Video") && !s.optString("VideoRange").isEmpty()
                    && !s.optString("VideoRange").equalsIgnoreCase("SDR"))
                sb.append(" · ").append(s.optString("VideoRange"));
        }
        JSONObject src = currentSrc != null ? currentSrc : source;
        if (!src.optString("Container").isEmpty()) sb.append(" · ").append(src.optString("Container").toUpperCase(Locale.US));
        sb.append("\n内核 ").append(kernelName()).append(" · ").append(actualDecoderDesc());
        String dvText = dvHandlingText();
        if (!dvText.isEmpty()) sb.append("\n").append(dvText);
        if (dvProfile() != 0) sb.append("\n").append(colorPathText());
        Format vf = useMpv ? null : player.getVideoFormat();
        if (vf != null) {
            sb.append("\n视频 ").append(vf.codecs != null ? vf.codecs : vf.sampleMimeType);
            if (vf.width > 0) sb.append(" ").append(vf.width).append("×").append(vf.height);
            if (vf.bitrate > 0) sb.append(" ").append(String.format(Locale.US, "%.1f Mbps", vf.bitrate / 1e6));
            if (vf.frameRate > 0) sb.append(" ").append(String.format(Locale.US, "%.0f fps", vf.frameRate));
        }
        Format af = useMpv ? null : player.getAudioFormat();
        if (af != null) {
            sb.append("\n音频 ").append(af.codecs != null ? af.codecs : af.sampleMimeType);
            if (af.channelCount > 0) sb.append(" ").append(af.channelCount).append(" 声道");
            if (af.bitrate > 0) sb.append(" ").append(af.bitrate / 1000).append(" kbps");
        }
        JSONArray streams = Ui.arr(src, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject s = streams.optJSONObject(i);
            if (s != null && s.optString("Type").equals("Video") && s.optLong("BitRate") > 0 && (vf == null || vf.bitrate <= 0))
                sb.append("\n源视频码率 ").append(String.format(Locale.US, "%.1f Mbps", s.optLong("BitRate") / 1e6));
        }
        long dur = absDur(), buf = absBuf();
        sb.append("\n位置 ").append(fmt(absPos()))
          .append(" / ").append(dur > 0 ? fmt(dur) : "--:--")
          .append(" · 已缓冲 ").append(fmt(Math.max(0, buf)));
        if (dur > 0) sb.append("（").append(Math.min(100, buf * 100 / dur)).append("%）");
        sb.append("\n字幕偏移 ").append(String.format(Locale.US, "%+.1f", subOffsetMs / 1000f)).append(" 秒");
        // 音画诊断：延迟值应为 0（原厂时钟）；MPV avsync 接近 0 为同步，
        // EXO 丢帧/欠载计数高说明解码跟不上（漂移来源），截图即可定位。
        JSONObject _a = selectedAudioStream();
        sb.append("\n片源音轨 ").append(_a == null ? "未知"
            : AudioSourceLogic.describe(TrackLogic.normalizeCodec(_a.optString("Codec"), _a.optString("Title"), _a.optString("DisplayTitle")), _a.optInt("Channels")))
          .append(audioRemuxed ? " · DirectStream" : currentIsTranscode ? " · 转码" : " · 直连原文件");
        // 1.9.28 音画全诊断：生效延迟+来源、实测探针（原始/缓冲/未上报）、
        // 路由设备与估算——截图即可判断补偿量对不对、探针测到了什么
        sb.append("\n音画延迟 ").append(audioDelayMs).append("ms（")
          .append(syncSourceLabel())
          .append("，负=声音提前）· 自动量 ").append(autoAdvanceMs).append("ms")
          .append("\n输出实测 getLatency ").append(probeLatencyMs < 0 ? "测不到" : probeLatencyMs + "ms")
          .append(" · 探针缓冲 ").append(probeBufferMs).append("ms")
          .append(" · 未上报 ").append(probeLatencyMs < 0 ? "?"
              : Math.max(0, probeLatencyMs - probeBufferMs) + "ms")
          .append(" · 路由 ").append(AudioLatency.routedDeviceLabel(this))
          .append(" 估算 ").append(deviceExtraMs).append("ms");
        if (EmulatorLogic.isEmulator())
            sb.append("\n模拟器宿主估算 ").append(emulatorHostMs)
              .append("ms（宿主链路延迟不上报，设置→音频可调）· 输出声道 立体声下混");
        if (useMpv && mpv != null) {
            Double av = mpv.avsyncSec();
            if (av != null) sb.append(" · avsync ").append(String.format(Locale.US, "%+.0fms", av * 1000));
            sb.append("\n").append(mpv.syncDiagLine());
        } else {
            sb.append(" · 丢帧 ").append(droppedVideoFrames)
              .append(" · 音频欠载 ").append(audioUnderrunCount);
        }
        if (!danmakuStatus.isEmpty()) sb.append("\n弹幕 ").append(danmakuStatus);
        infoView.setText(sb.toString());
    }

    void applyFrameRate() {
        if (!Settings.frameRateMatch(this) || android.os.Build.VERSION.SDK_INT < 30 || player == null) return;
        try {
            Format vf = player.getVideoFormat();
            if (vf == null || vf.frameRate <= 0) return;
            View sv = view.getVideoSurfaceView();
            if (sv instanceof android.view.SurfaceView) {
                android.view.Surface surface = ((android.view.SurfaceView) sv).getHolder().getSurface();
                if (surface != null && surface.isValid())
                    surface.setFrameRate(vf.frameRate, android.view.Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE);
            }
        } catch (Exception ignored) {}
    }
    boolean isSidecarFormat(Format f) {
        return f != null && f.id != null && f.id.startsWith("musely-ext-");
    }
    // EXO 显式选轨：音轨/内嵌字幕按服务器流序号映射（排除 sidecar 外挂），
    // 外挂字幕按 sidecar id 精确选。已选中则不动，避免 onTracksChanged 循环。
    void applyExoWantTracks(Tracks tracks) {
        if (selector == null || tracks == null) return;
        // 1.9.20：不再自动改选 AAC 轨，默认轨原样播（官方路线）
        if (wantAudioIdx >= 0) {
            int ordinal = streamOrdinal("Audio", wantAudioIdx), n = -1;
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < g.length; i++) {
                    if (++n == ordinal && g.isTrackSupported(i) && !g.isTrackSelected(i))
                        selector.setParameters(selector.buildUponParameters()
                            .setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), i)));
                }
            }
        }
        if (wantSubIdx < 0 || extSubActive) return;
        JSONObject want = subStreamByIndex(wantSubIdx);
        boolean external = want != null && want.optBoolean("IsExternal");
        int ordinal = external ? -1 : streamOrdinal("Subtitle", wantSubIdx), n = -1;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_TEXT) continue;
            for (int i = 0; i < g.length; i++) {
                Format f = g.getTrackFormat(i);
                boolean hit = external
                    ? ("musely-ext-" + wantSubIdx).equals(f.id)
                    : (!isSidecarFormat(f) && ++n == ordinal);
                if (hit && g.isTrackSupported(i)) {
                    if (!g.isTrackSelected(i))
                        selector.setParameters(selector.buildUponParameters()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                            .setOverrideForType(new TrackSelectionOverride(g.getMediaTrackGroup(), i)));
                    return;
                }
            }
        }
    }
    void restoreTrack(Tracks tracks, int type, String labelKey, String langKey) {
        // 详情页显式选轨优先，不被跨集记忆覆盖
        if (type == C.TRACK_TYPE_AUDIO && wantAudioIdx >= 0) return;
        if (type == C.TRACK_TYPE_TEXT && wantSubIdx >= -1) return;
        if (type == C.TRACK_TYPE_AUDIO
                && !getSharedPreferences("musely", 0).getBoolean("rememberAudioTrack", true)) return;
        if (type == C.TRACK_TYPE_TEXT
                && !getSharedPreferences("musely", 0).getBoolean("rememberSubTrack", true)) return;
        android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
        String wantLabel = prefs.getString(labelKey, ""), wantLang = prefs.getString(langKey, "");
        if (wantLabel.isEmpty() && wantLang.isEmpty()) return;
        for (Tracks.Group group : tracks.getGroups()) {
            if (group.getType() != type) continue;
            int best = -1;
            for (int i = 0; i < group.length; i++) {
                if (!group.isTrackSupported(i)) continue;
                Format f = group.getTrackFormat(i);
                if (!wantLabel.isEmpty() && wantLabel.equals(f.label)) { best = i; break; }
                if (best < 0 && !wantLang.isEmpty() && wantLang.equals(f.language)) best = i;
            }
            if (best >= 0 && !group.isTrackSelected(best))
                selector.setParameters(selector.buildUponParameters()
                    .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), best)));
        }
    }

    Runnable progressLoop = new Runnable() {
        public void run() {
            // 1.9.27：删动态 readahead 运行时改参（每 10s 改 demuxer 回读
            // 秒数是非官方 fiddling，固定 20s/低端 12s 与起播一致更稳）。
            if (hasPlayer() && curPlaying()) {
                reportProgress();
                android.content.SharedPreferences prefs = getSharedPreferences("musely", 0);
                prefs.edit().putLong("watchSeconds", prefs.getLong("watchSeconds", 0) + 10).apply();
            }
            handler.postDelayed(this, 10000);
        }
    };

    JSONObject reportBody() throws Exception {
        JSONObject o = new JSONObject().put("ItemId", itemId).put("MediaSourceId", msId)
            .put("PositionTicks", hasPlayer() ? absPos() * 10000 : startTicks)
            .put("IsPaused", !curPlaying())
            .put("PlayMethod", currentIsTranscode ? "Transcode" : "DirectPlay");
        if (playSessionId != null) o.put("PlaySessionId", playSessionId);
        return o;
    }
    boolean isLocal() { return "local".equals(itemId) || "iptv".equals(itemId); }
    void clearSubCues() { // 切集清旧字幕 cue，防上一集字幕串到新集
        extSubStreamIdx = -1; subOffsetMs = loadSubOffset();
        synchronized (extSubTimes) { extSubTimes.clear(); extSubTexts.clear(); }
        synchronized (sub2Times) { sub2Times.clear(); sub2Texts.clear(); }
        sub2LoadedFor = ""; lastExtText = null;
        if (sub2View != null) sub2View.setVisibility(View.GONE);
    }
    void switchChannel(int delta) {
        if (iptvUrls == null || iptvUrls.isEmpty()) return;
        iptvIndex = (iptvIndex + delta + iptvUrls.size()) % iptvUrls.size();
        try { item.put("Name", iptvNames.get(iptvIndex)); } catch (Exception ignored) {}
        showHud((iptvIndex + 1) + "/" + iptvUrls.size() + "  " + iptvNames.get(iptvIndex) + "（上下键换台）");
        resetFailureFlags(); kernelOverride = -1; outroCountdown = -1;
        buildPlayer(iptvUrls.get(iptvIndex), null, false);
    }
    // 1.9.20：删下一集预取（播放中抢带宽致卡）

    boolean vadRunning = false;
    /** 1.9.30 字幕自动对齐：能量 VAD（自研，非 Silero）+ 互相关找偏移。 */
    void runVadAlign() {
        if (vadRunning) { showHud("字幕对齐分析中…"); return; }
        if (!extSubActive || extSubTimes.isEmpty()) {
            showHud("先加载外挂/在线字幕再自动对齐（内嵌字幕请用手动校准）");
            return;
        }
        final String url = currentUrl;
        if (url == null || url.isEmpty()) { showHud("当前播放地址不可采样"); return; }
        final java.util.List<long[]> cues;
        synchronized (extSubTimes) { cues = new java.util.ArrayList<>(extSubTimes); }
        vadRunning = true;
        showHud("正在分析台词活动对齐字幕…（约1分钟，可继续看）");
        closeDrawer();
        new Thread(() -> {
            try {
                java.util.Map<String, String> headers = null;
                if (OriginLogic.sameOrigin(url, Api.server) && Api.token != null && !Api.token.isEmpty()) {
                    headers = new java.util.HashMap<>();
                    headers.put("X-Emby-Token", Api.token);
                }
                float[] energy = VadSampler.sampleEnergy(url, headers, 15 * 60_000L);
                boolean[] speech = VadLogic.speechActivity(energy);
                boolean[] cueAct = VadLogic.cueActivity(cues.toArray(new long[0][]), energy.length);
                VadLogic.Result r = VadLogic.bestOffset(speech, cueAct, 10_000);
                runOnUiThread(() -> {
                    vadRunning = false;
                    if (activityDestroyed) return;
                    if (r.confidence < 0.35) {
                        showHud("对齐置信度低（" + Math.round(r.confidence * 100)
                            + "%），未套用，请用手动校准");
                        return;
                    }
                    subOffsetMs = Math.max(-30000, Math.min(30000, r.offsetMs));
                    saveSubOffset();
                    lastShownCues = null;
                    if (useMpv) applyMpvSubStyle();
                    renderCues();
                    showHud("字幕已自动对齐，偏移 "
                        + String.format(Locale.US, "%+.1f", subOffsetMs / 1000f)
                        + " 秒（置信度 " + Math.round(r.confidence * 100) + "%）");
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    vadRunning = false;
                    if (!activityDestroyed)
                        showHud("字幕对齐失败：音轨无法采样（" + e.getMessage() + "），请手动校准");
                });
            }
        }, "musely-vad").start();
    }
    // ---------- 双字幕 ----------
    void addSub2View(FrameLayout root) {
        sub2View = Ui.text(this, "", 20, 0xFFFFFF00, true);
        sub2View.setGravity(Gravity.CENTER);
        sub2View.setShadowLayer(4, 2, 2, 0xFF000000);
        sub2View.setVisibility(View.GONE);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        lp.bottomMargin = Ui.dp(this, Ui.safeY(this) + 68); lp.leftMargin = Ui.dp(this, Ui.safeX(this)); lp.rightMargin = Ui.dp(this, Ui.safeX(this));
        root.addView(sub2View, lp);
        applySub2Style();
    }
    void applySub2Style() {
        if (sub2View == null) return;
        // 1.9.30 双语合成：副字幕默认比主字幕小一档、半透明底衬，
        // 位置在主字幕上方避让（主字幕底部边距 + 副字幕高度估算）
        sub2View.setTextSize(new float[]{15, 18, 21, 25}[Math.max(0, Math.min(3, Settings.sub2Size(this)))]);
        sub2View.setBackground(Ui.round(0x66000000, 8, this));
        sub2View.setPadding(Ui.dp(this, 14), Ui.dp(this, 4), Ui.dp(this, 14), Ui.dp(this, 4));
        if (sub2View.getLayoutParams() instanceof FrameLayout.LayoutParams) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sub2View.getLayoutParams();
            lp.bottomMargin = Ui.dp(this, 92 + Settings.subBottom(this) * 10);
            sub2View.setLayoutParams(lp);
        }
        sub2View.setTextColor(new int[]{0xFFFFFFFF, 0xFFFFFF00, 0xFF00E5FF}[Math.max(0, Math.min(2, Settings.sub2Color(this)))]);
        sub2View.setTypeface(subTypeface());
    }
    List<JSONObject> externalSubs() {
        List<JSONObject> out = new ArrayList<>();
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject s = streams.optJSONObject(i);
            if (s != null && s.optString("Type").equals("Subtitle") && s.optBoolean("IsExternal")) out.add(s);
        }
        return out;
    }
    // 文本型字幕轨（外挂+内嵌）：可经 Stream.srt 端点抽取作副字幕；图形字幕 PGS/VobSub 不行
    List<JSONObject> textSubs() {
        List<JSONObject> out = new ArrayList<>();
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject s = streams.optJSONObject(i);
            if (s == null || !s.optString("Type").equals("Subtitle")) continue;
            String codec = s.optString("Codec").toLowerCase(Locale.US);
            if (s.optBoolean("IsExternal") || codec.contains("srt") || codec.contains("subrip")
                    || codec.contains("ass") || codec.contains("ssa") || codec.contains("mov_text")
                    || codec.contains("webvtt") || codec.equals("text"))
                out.add(s);
        }
        return out;
    }
    void loadSecondarySub() {
        if (sub2LoadedFor.equals("cache:" + itemId)) return; // 用户下载的副字幕缓存优先，不被服务器轨覆盖
        if (!Settings.sub2On(this) || isLocal()) {
            synchronized (sub2Times) { sub2Times.clear(); sub2Texts.clear(); }
            sub2LoadedFor = "";
            if (sub2View != null) sub2View.setVisibility(View.GONE);
            return;
        }
        List<JSONObject> ext = textSubs(); // 内嵌文本轨也可作副字幕
        if (ext.isEmpty()) return;
        // 主字幕轨：详情页选的，或默认外挂轨；副字幕必须避开它，否则同文双行
        int mainIdx = wantSubIdx >= 0 ? wantSubIdx : -1;
        if (mainIdx < 0) for (JSONObject s : ext)
            if (s.optBoolean("IsDefault")) { mainIdx = s.optInt("Index"); break; }
        if (mainIdx < 0 && Settings.subOn(this)
                && !subOffSession)
            mainIdx = ext.get(0).optInt("Index");
        List<JSONObject> cand = new ArrayList<>();
        for (JSONObject s : ext) if (s.optInt("Index") != mainIdx) cand.add(s);
        if (cand.isEmpty()) return; // 只有一轨且是主字幕：不启用副字幕
        int want = getSharedPreferences("musely", 0).getInt("sub2StreamIndex", -1);
        JSONObject pick = null;
        for (JSONObject s : cand) if (s.optInt("Index") == want) pick = s;
        if (pick == null) pick = cand.get(0);
        sub2StreamIndex = pick.optInt("Index");
        // 起播并行预取与 buildPlayer 都会调到这里：同集同轨已加载/加载中不重复请求服务器
        String loadKey = itemId + "/" + msId + "/" + sub2StreamIndex;
        synchronized (sub2Times) {
            if (loadKey.equals(sub2LoadedFor) && !sub2Texts.isEmpty()) return;
        }
        if (loadKey.equals(sub2LoadedFor)) return; // 加载中
        sub2LoadedFor = loadKey;
        synchronized (sub2Times) { sub2Times.clear(); sub2Texts.clear(); }
        String url = Api.server + "/Videos/" + itemId + "/" + msId + "/Subtitles/"
            + sub2StreamIndex + "/Stream." + SubtitleLogic.streamExt(pick.optString("Codec")) + "?api_key=" + Api.token;
        final int gen = playGen; final String forItem = itemId;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn = Api.openConn(url);
                conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
                conn.setRequestProperty("User-Agent", Api.UA);
                String txt;
                try (java.io.InputStream in = conn.getInputStream()) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    txt = b.toString("UTF-8");
                }
                if (gen == playGen && forItem.equals(itemId)) {
                    List<long[]> t2 = new ArrayList<>(); List<String> x2 = new ArrayList<>();
                    parseSubText(txt, t2, x2); // ASS/SRT 都认，不再只认 srt
                    synchronized (sub2Times) {
                        sub2Times.clear(); sub2Texts.clear();
                        sub2Times.addAll(t2); sub2Texts.addAll(x2);
                    }
                }
            } catch (Exception ignored) {
                if (loadKey.equals(sub2LoadedFor)) sub2LoadedFor = ""; // 失败可重试
            }
        }).start();
    }
    static long fracMs(String frac) {
        if (frac == null || frac.isEmpty()) return 0;
        String f = (frac + "000").substring(0, 3);
        try { return Long.parseLong(f); } catch (Exception e) { return 0; }
    }
    void parseSrt(String txt) {
        List<long[]> times = new ArrayList<>(); List<String> texts = new ArrayList<>();
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            "(\\d+):(\\d+):(\\d+)[,.](\\d+)\\s*-->\\s*(\\d+):(\\d+):(\\d+)[,.](\\d+)");
        String[] blocks = txt.replace("\r", "").split("\n\n+");
        for (String block : blocks) {
            String[] lines = block.split("\n");
            for (int i = 0; i < lines.length; i++) {
                java.util.regex.Matcher m = p.matcher(lines[i]);
                if (m.find()) {
                    long start = ((Long.parseLong(m.group(1)) * 3600 + Long.parseLong(m.group(2)) * 60
                        + Long.parseLong(m.group(3))) * 1000 + fracMs(m.group(4)));
                    long end = ((Long.parseLong(m.group(5)) * 3600 + Long.parseLong(m.group(6)) * 60
                        + Long.parseLong(m.group(7))) * 1000 + fracMs(m.group(8)));
                    StringBuilder sb = new StringBuilder();
                    for (int k = i + 1; k < lines.length; k++) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(lines[k].replaceAll("<[^>]+>", "").trim());
                    }
                    if (sb.length() > 0) { times.add(new long[]{start, end}); texts.add(sb.toString()); }
                    break;
                }
            }
        }
        synchronized (sub2Times) {
            sub2Times.clear(); sub2Texts.clear();
            sub2Times.addAll(times); sub2Texts.addAll(texts);
        }
    }
    void renderSub2() {
        if (sub2View == null || !hasPlayer()) return;
        if (!Settings.sub2On(this)) { sub2View.setVisibility(View.GONE); return; }
        long eff = absPos() - subOffsetMs;
        String show = null;
        synchronized (sub2Times) {
            for (int i = 0; i < sub2Times.size(); i++) {
                long[] t = sub2Times.get(i);
                if (eff >= t[0] && eff <= t[1] && i < sub2Texts.size()) { show = sub2Texts.get(i); break; }
                if (t[0] > eff) break;
            }
        }
        if (show == null) sub2View.setVisibility(View.GONE);
        else {
            if (!show.equals(sub2View.getText().toString())) sub2View.setText(show);
            sub2View.setVisibility(View.VISIBLE);
        }
    }
    String lastReportedPlayingKey = "";
    void reportPlaying() { if (isLocal()) return;
        String key = itemId + "|" + playSessionId;
        if (key.equals(lastReportedPlayingKey)) return; // rebuild 不重复刷会话
        lastReportedPlayingKey = key;
        try { Api.post("/Sessions/Playing", reportBody(), noop()); } catch (Exception ignored) {}
    }
    void reportProgress() { if (isLocal()) return;
        try { Api.post("/Sessions/Playing/Progress", reportBody(), noop()); } catch (Exception ignored) {}
    }
    void reportStopped() {
        if (isLocal() || reported) return; reported = true;
        try { Api.post("/Sessions/Playing/Stopped", reportBody(), noop()); } catch (Exception ignored) {}
    }
    Api.Cb noop() { return new Api.Cb() { public void ok(JSONObject o) {} public void err(String m) {} }; }

    void nextEpisode() {
        if (Settings.exitWhenFinished(this) && (queue == null || queue.size() < 2)) { finish(); return; }
        if (Settings.sleepTimer(this) == 1) { showHud("睡眠定时：播完本集，停止"); finish(); return; }
        if (!Settings.autoNext(this)) { showHud("播放结束（连续播放已关）"); finish(); return; }
        if (Settings.autoNextMode(this) == 0 && item != null
                && !"Episode".equals(item.optString("Type"))) { finish(); return; } // 仅剧集：电影播完不连播
        doNextFromQueue();
    }
    boolean nextInFlight = false;
    void doNextFromQueue() {
        if (nextInFlight) return; // ENDED+倒计时双触发防跳集
        if (queue == null || queue.size() < 2) { finish(); return; }
        nextInFlight = true;
        String nextId = queue.get(1);
        final int gen = playGen;
        Api.get("/Users/" + Api.userId + "/Items/" + nextId, new Api.Cb() {
            public void ok(JSONObject next) {
                nextInFlight = false;
                if (activityDestroyed || gen != playGen) return;
                item = next; itemId = nextId;
                JSONArray sources = Ui.arr(next, "MediaSources");
                source = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
                msId = source.optString("Id", itemId);
                queue.remove(0); startTicks = 0; reported = false; speculativeActive = false; resetFailureFlags(); extSubActive = false; clearSubCues();
                saveReturnState(); // 连播切集：退出落点跟到当前集
                kernelOverride = -1; outroCountdown = -1; lastExtText = null;
                wantAudioIdx = -2; wantSubIdx = -2;
                introSkipped = false; outroDone = false;
                networkRetries = 0; transcodeOffsetTicks = 0;
                startPlayback(false);
                startDanmakuAuto(); // 切集重新匹配弹幕
            }
            public void err(String m) {
                nextInFlight = false;
                if (!activityDestroyed && gen == playGen)
                    showErrorCard("获取下一集失败，请检查网络后重试。");
            }
        });
    }

    float dragStartX = -1, dragStartY = -1; long dragStartPos = 0; boolean dragSeek = false;
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        if (hasPlayer() && drawerView == null && errorCardView == null) {
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                    dragStartX = ev.getX(); dragStartY = ev.getY();
                    dragStartPos = absPos(); dragSeek = false;
                    break;
                case android.view.MotionEvent.ACTION_MOVE:
                    if (dragStartX >= 0) {
                        float dx = ev.getX() - dragStartX, dy = ev.getY() - dragStartY;
                        if (Math.abs(dx) > Ui.dp(this, 48) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            dragSeek = true;
                            long target = Math.max(0, dragStartPos + (long) (dx / Ui.dp(this, 10)) * 1000L);
                            if (absDur() > 0) target = Math.min(target, absDur() - 3000);
                            showHud((dx >= 0 ? "⏩ " : "⏪ ") + fmtShort(target) + "（松手跳转）");
                            return true;
                        }
                        if (Math.abs(dy) > Ui.dp(this, 48) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                            android.media.AudioManager am = (android.media.AudioManager)
                                getSystemService(AUDIO_SERVICE);
                            if (am != null) {
                                int max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC);
                                int cur = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC);
                                int nv = Math.max(0, Math.min(max,
                                    cur + (dy < 0 ? 1 : -1)));
                                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, nv, 0);
                                showHud("音量 " + Math.round(nv * 100f / Math.max(1, max)) + "%");
                                dragStartY = ev.getY();
                            }
                            return true;
                        }
                    }
                    break;
                case android.view.MotionEvent.ACTION_UP:
                    if (dragSeek) {
                        float dx = ev.getX() - dragStartX;
                        long target = Math.max(0, dragStartPos + (long) (dx / Ui.dp(this, 10)) * 1000L);
                        if (absDur() > 0) target = Math.min(target, absDur() - 3000);
                        seekAbs(target);
                        showOsd(false);
                        dragStartX = -1; dragSeek = false;
                        return true;
                    }
                    dragStartX = -1;
                    break;
            }
        }
        return super.dispatchTouchEvent(ev);
    }
    // 鼠标滚轮：OSD 显示时调进度（±5s/格），隐藏时显示 OSD
    public boolean dispatchGenericMotionEvent(android.view.MotionEvent ev) {
        if (ev.getAction() == android.view.MotionEvent.ACTION_SCROLL && hasPlayer()
                && drawerView == null) {
            float v = ev.getAxisValue(android.view.MotionEvent.AXIS_VSCROLL);
            if (v != 0) { seekBy(v > 0 ? 5 : -5); return true; }
        }
        return super.dispatchGenericMotionEvent(ev);
    }
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getKeyCode() == KeyEvent.KEYCODE_BACK
                && outroCountdown >= 0) {
            outroCountdown = -1;
            showHud("已取消连播，继续看片尾");
            return true;
        }
        if (e.getAction() != KeyEvent.ACTION_DOWN || (!hasPlayer() && errorCardView == null))
            return super.dispatchKeyEvent(e);
        // 长按 repeat 只允许左右 seek（scrub 累积），其余键忽略防连环 toggle/换台
        if (e.getRepeatCount() > 0 && e.getKeyCode() != KeyEvent.KEYCODE_DPAD_LEFT
                && e.getKeyCode() != KeyEvent.KEYCODE_DPAD_RIGHT
                && e.getKeyCode() != KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
                && e.getKeyCode() != KeyEvent.KEYCODE_MEDIA_REWIND)
            return true;
        int k = e.getKeyCode();
        // 错误卡打开：只做焦点导航与确认，返回键退出播放页
        if (errorCardView != null) {
            if (k == KeyEvent.KEYCODE_BACK) { finish(); return true; }
            return super.dispatchKeyEvent(e);
        }
        // 面板打开：返回/菜单关闭，其余交给焦点导航（即时响应）。
        // drawerView 已脱离窗口（重建/切集残留）时清掉，不许吞上下键。
        if (drawerView != null && !drawerView.isAttachedToWindow()) drawerView = null;
        if (drawerView != null) {
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_MENU) { closeDrawer(); showOsd(false); return true; }
            return super.dispatchKeyEvent(e);
        }
        // 选集条打开：返回/上收起，其余焦点导航选集
        if (epStripView != null && epStripView.getVisibility() == View.VISIBLE) {
            if (k == KeyEvent.KEYCODE_BACK || k == KeyEvent.KEYCODE_DPAD_UP) { hideEpStrip(); showOsd(false); return true; }
            return super.dispatchKeyEvent(e);
        }
        switch (k) {
            case KeyEvent.KEYCODE_MENU:
                showMorePanel(); return true;
            case KeyEvent.KEYCODE_BACK:
                if (scrubTargetMs >= 0) { // 取消 scrub 预览，不 seek
                    scrubTargetMs = -1; handler.removeCallbacks(commitScrub);
                    if (scrubView != null) scrubView.setVisibility(View.GONE);
                    showHud("已取消快进"); return true;
                }
                if (osdVisible) { hideOsd(); return true; }
                return super.dispatchKeyEvent(e);
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_CHANNEL_DOWN: {
                if (iptvUrls != null) { switchChannel(1); showOsd(false); return true; }
                // OSD 逐级向下：图标行→中央暂停→进度条→选集条；
                // OSD 隐藏时向下先唤出落中央暂停。目标区只认
                // FocusLogic.osdKeyTarget（1.9.37：此前 skipBtn 焦点时
                // break 交几何寻焦、焦点不在 OSD 时落点不确定，
                // 出现「只能左右、遥控不到进度条」）。
                if (!osdVisible) { showOsd(true); return true; }
                int next = FocusLogic.osdKeyTarget(osdZoneOf(getCurrentFocus()), FocusLogic.DOWN);
                if (next == FocusLogic.OSD_EPSTRIP) showEpStrip();
                else focusOsdZone(next);
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_CHANNEL_UP: {
                if (iptvUrls != null) { switchChannel(-1); showOsd(false); return true; }
                if (!osdVisible) { showOsd(true); return true; }
                focusOsdZone(FocusLogic.osdKeyTarget(osdZoneOf(getCurrentFocus()), FocusLogic.UP));
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                int dir = k == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1;
                View f = getCurrentFocus();
                if (osdVisible && osdIcons.contains(f)) { // 图标行左右逐个，边缘停住
                    int idx = osdIcons.indexOf(f);
                    int n = FocusLogic.rowNext(idx, osdIcons.size(),
                        dir < 0 ? FocusLogic.LEFT : FocusLogic.RIGHT);
                    if (n >= 0) osdIcons.get(n).requestFocus();
                    return true;
                }
                // 隐藏/中央暂停/进度条：左右 seek（seekBy 唤出 OSD 落进度条）
                if (!osdVisible || f == osdProgress || f == playPauseBtn) {
                    seekStep(dir, e.getRepeatCount()); return true;
                }
                break;
            }
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER: {
                if (!osdVisible) { togglePlay(); showOsd(true); return true; }
                View f = getCurrentFocus();
                if (f == osdProgress || f == playPauseBtn) { togglePlay(); return true; }
                if (osdIcons.contains(f)) { f.performClick(); return true; }
                break;
            }
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                togglePlay(); showOsd(false); return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                curPlay(); showOsd(false); return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                curPause(); reportProgress(); showOsd(true); return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                seekStep(1, e.getRepeatCount()); return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                seekStep(-1, e.getRepeatCount()); return true;
            // 键盘适配（遥控器媒体键同效）：空格/K 播放暂停、J/L 快退快进、S 字幕、A 音频、I 信息、Esc 返回、0-9 百分比跳转
            case KeyEvent.KEYCODE_SPACE:
            case KeyEvent.KEYCODE_K:
                togglePlay(); showOsd(false); return true;
            case KeyEvent.KEYCODE_J:
                seekStep(-1, e.getRepeatCount()); return true;
            case KeyEvent.KEYCODE_L:
                seekStep(1, e.getRepeatCount()); return true;
            case KeyEvent.KEYCODE_S:
                showSubPanel(); return true;
            case KeyEvent.KEYCODE_A:
                showAudioPanel(); return true;
            case KeyEvent.KEYCODE_I:
                infoOn = !infoOn; infoView.setVisibility(infoOn ? View.VISIBLE : View.GONE);
                if (infoOn) { infoView.bringToFront(); updateInfo(); } return true;
            case KeyEvent.KEYCODE_ESCAPE:
                if (osdVisible) { hideOsd(); return true; }
                finish(); return true;
            case KeyEvent.KEYCODE_0: case KeyEvent.KEYCODE_1: case KeyEvent.KEYCODE_2:
            case KeyEvent.KEYCODE_3: case KeyEvent.KEYCODE_4: case KeyEvent.KEYCODE_5:
            case KeyEvent.KEYCODE_6: case KeyEvent.KEYCODE_7: case KeyEvent.KEYCODE_8:
            case KeyEvent.KEYCODE_9:
                if (absDur() > 0) {
                    long t = absDur() * (k - KeyEvent.KEYCODE_0) / 10;
                    seekAbs(Math.min(t, Math.max(0, absDur() - 3000))); showOsd(false);
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                nextManual(); return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                prevManual(); return true;
        }
        if (osdVisible) osdHideAt = SystemClock.uptimeMillis() + 4000;
        return super.dispatchKeyEvent(e);
    }
    boolean isDescendantOf(View v, View parent) {
        while (v != null) { if (v == parent) return true; v = v.getParent() instanceof View ? (View) v.getParent() : null; }
        return false;
    }
    // 单按立即 seek；长按（repeat）加速累积目标只预览，停顿才落地，避免连环网络 seek
    void seekStep(int dir, int repeat) {
        int base = Settings.seekSec(this);
        if (repeat == 0 && scrubTargetMs < 0) { seekBy(dir * base); return; }
        int mult = repeat >= 14 ? 8 : repeat >= 8 ? 4 : repeat >= 3 ? 2 : 1;
        long from = scrubTargetMs >= 0 ? scrubTargetMs : absPos();
        long target = Extras.scrubCap(from + dir * (long) base * mult * 1000L, absDur()); // 不落片尾防跳集
        scrubTargetMs = target;
        showScrubPreview(target, dir, base * mult);
        handler.removeCallbacks(commitScrub);
        handler.postDelayed(commitScrub, 700);
        osdHideAt = SystemClock.uptimeMillis() + 4000;
    }
    // ---- Trickplay 替代增强 ----
    // Jellyfin 10.9+ 服务器生成瓦片预览图，清单在条目 Trickplay 字段；
    // Emby 无 Trickplay，靠章节图（最近章节+实际时刻标注+邻图预取加密反馈）。
    // 探测只发一次/条目（负缓存防切集反复问），不阻塞起播，失败静默走章节图。
    void probeTrickplay() {
        if (isLocal() || itemId == null || itemId.equals(trickplayFor)) return;
        trickplayFor = itemId;
        trickplayInfo = parseTrickplay(item);
        // 章节图预取延后到播放稳定后，不与起播/高码率流抢带宽致卡
        handler.postDelayed(() -> { if (!activityDestroyed) prefetchChapterImages(); }, 20000);
        if (trickplayInfo != null) return;
        String negKey = Api.server + "|" + itemId;
        if (trickplayNegative.contains(negKey)) return;
        if (!"jellyfin".equals(Api.serverType)) { trickplayNegative.add(negKey); return; }
        final String forItem = itemId;
        Api.get("/Users/" + Api.userId + "/Items/" + itemId + "?Fields=Trickplay,Chapters",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    if (!forItem.equals(itemId) || activityDestroyed) return;
                    // 详情 DTO 没带章节时一并补上（scrub 章节图/刻度共用）
                    try {
                        if (Ui.arr(item, "Chapters").length() == 0
                                && Ui.arr(o, "Chapters").length() > 0) {
                            item.put("Chapters", Ui.arr(o, "Chapters"));
                            chapterFracsFor = ""; // 刻度重算
                            prefetchChapterImages();
                        }
                        if (o.has("Trickplay")) item.put("Trickplay", o.optJSONObject("Trickplay"));
                    } catch (Exception ignored) {}
                    trickplayInfo = parseTrickplay(item);
                    if (trickplayInfo == null) trickplayNegative.add(negKey);
                }
                public void err(String m) { trickplayNegative.add(negKey); }
            });
    }
    // 从 item.Trickplay[msId][width] 挑最接近 320 的宽度清单；无清单返回 null
    JSONObject parseTrickplay(JSONObject it) {
        try {
            JSONObject all = it == null ? null : it.optJSONObject("Trickplay");
            if (all == null) return null;
            JSONObject byWidth = all.optJSONObject(msId);
            if (byWidth == null) { // msId 对不上时取任一媒体源的清单
                java.util.Iterator<String> keys = all.keys();
                if (keys.hasNext()) byWidth = all.optJSONObject(keys.next());
            }
            if (byWidth == null) return null;
            java.util.List<Integer> widths = new java.util.ArrayList<>();
            java.util.Iterator<String> keys = byWidth.keys();
            while (keys.hasNext()) {
                try { widths.add(Integer.parseInt(keys.next())); } catch (Exception ignored) {}
            }
            int[] arr = new int[widths.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = widths.get(i);
            int pick = Extras.pickTrickplayWidth(arr, 320);
            if (pick < 0) return null;
            JSONObject info = byWidth.optJSONObject(String.valueOf(pick));
            if (info == null || info.optInt("ThumbnailCount") <= 0
                    || info.optLong("Interval") <= 0) return null;
            info.put("_width", pick);
            return info;
        } catch (Exception e) { return null; }
    }
    String chapterImageUrl(JSONArray chapters, int idx) {
        return Api.server + "/Items/" + itemId + "/Images/Chapter/" + idx
            + "?tag=" + chapters.optJSONObject(idx).optString("ImageTag")
            + "&maxWidth=480&api_key=" + Api.token;
    }
    // 章节图预取（上限 48 张小图）：scrub 时直接命中缓存，预览跟手不转圈
    void prefetchChapterImages() {
        if (isLocal() || item == null) return;
        JSONArray chapters = Ui.arr(item, "Chapters");
        int n = 0;
        for (int i = 0; i < chapters.length() && n < 16; i++) {
            JSONObject ch = chapters.optJSONObject(i);
            if (ch == null || ch.optString("ImageTag").isEmpty()) continue;
            Img.prefetch(this, chapterImageUrl(chapters, i));
            n++;
        }
    }
    void showScrubPreview(long targetMs, int dir, int stepSec) {
        probeTrickplay(); // 1.9.20 按需探测：第一次 scrub 才问服务器
        if (scrubView == null) { showHud(fmtShort(targetMs)); return; }
        String label = (dir >= 0 ? "⏩ " : "⏪ ") + fmtShort(targetMs)
            + (absDur() > 0 ? " / " + fmtShort(absDur()) : "") + "  ·" + stepSec + "s/步";
        scrubView.setVisibility(View.VISIBLE);
        // 1) Jellyfin Trickplay 瓦片：按间隔定位缩略图，区域裁剪显示
        if (trickplayInfo != null && !isLocal()) {
            long[] tile = Extras.trickplayTile(targetMs,
                trickplayInfo.optLong("Interval"), trickplayInfo.optInt("ThumbnailCount"),
                Math.max(1, trickplayInfo.optInt("TileWidth", 10)),
                Math.max(1, trickplayInfo.optInt("TileHeight", 10)));
            if (tile != null) {
                int w = trickplayInfo.optInt("_width", trickplayInfo.optInt("Width", 320));
                int h = trickplayInfo.optInt("Height", w * 9 / 16);
                String url = Api.server + "/Videos/" + itemId + "/Trickplay/" + w + "/"
                    + tile[0] + ".jpg?MediaSourceId=" + msId + "&api_key=" + Api.token;
                scrubImg.setVisibility(View.VISIBLE);
                Img.loadRegion(scrubImg, url,
                    (int) (tile[1] * w), (int) (tile[2] * h),
                    (int) ((tile[1] + 1) * w), (int) ((tile[2] + 1) * h));
                // 预取下一张瓦片，长按连 scrub 不等网络
                Img.prefetch(this, Api.server + "/Videos/" + itemId + "/Trickplay/" + w + "/"
                    + (tile[0] + 1) + ".jpg?MediaSourceId=" + msId + "&api_key=" + Api.token);
                scrubTime.setText(label);
                showOsd(false);
                if (osdProgress != null) osdProgress.requestFocus();
                return;
            }
        }
        // 2) 章节图：取时间最近的有图章节，图标注实际时刻（差太远不假装当前帧）
        JSONArray chapters = item == null ? new JSONArray() : Ui.arr(item, "Chapters");
        long[] chStarts = new long[chapters.length()];
        boolean[] chImg = new boolean[chapters.length()];
        for (int i = 0; i < chapters.length(); i++) {
            JSONObject ch = chapters.optJSONObject(i);
            chStarts[i] = ch == null ? Long.MAX_VALUE : ch.optLong("StartPositionTicks") / 10000;
            chImg[i] = ch != null && !ch.optString("ImageTag").isEmpty();
        }
        int best = Extras.nearestChapterIndex(chStarts, chImg, targetMs);
        if (best >= 0 && !isLocal()) {
            scrubImg.setVisibility(View.VISIBLE);
            Img.load(scrubImg, chapterImageUrl(chapters, best));
            String chName = chapters.optJSONObject(best).optString("Name", "");
            long diffSec = Math.abs(chStarts[best] - targetMs) / 1000;
scrubTime.setText(label); // 只显时间不解释（1.9.40）
        } else {
            scrubImg.setVisibility(View.GONE);
            scrubTime.setText(label); // 无服务器预览图：本地抽帧兜底，拿不到只显时间
            requestLocalFrame(targetMs, label);
        }
        showOsd(false);
        if (osdProgress != null) osdProgress.requestFocus();
    }
    void seekBy(int sec) {
        if (outroCountdown >= 0 && sec < 0) outroCountdown = -1; // 倒计时中回退取消连播
        if (!hasPlayer()) return;
        long target = Math.max(0, absPos() + sec * 1000L);
        if (absDur() > 3000) target = Math.min(target, absDur() - 3000); // 不快进到片尾触发跳集
        seekAbs(target);
        showOsd(false);
        if (osdProgress != null) osdProgress.requestFocus();
        showHud((sec >= 0 ? "⏩ +" : "⏪ ") + sec + "s  " + fmtShort(target));
    }
    void togglePlay() {
        if (!hasPlayer()) return;
        if (curPlaying()) { curPause(); reportProgress(); }
        else curPlay();
        updateOsd();
    }
    String fmt(long ms) {
        long s = ms / 1000;
        return String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60);
    }
    String fmtShort(long ms) {
        long s = Math.max(0, ms / 1000);
        return s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
            : String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
    }

    // ================= OSD =================
    TextView osdBtn(String icon, String label, boolean big, Runnable action) {
        // Cuvee OSD 图标：无底色白图标，焦点蓝圈
        TextView b = Ui.text(this, icon, big ? 28 : 22, Ui.TEXT, false);
        b.setGravity(Gravity.CENTER);
        b.setFocusable(true); b.setClickable(true);
        if (android.os.Build.VERSION.SDK_INT >= 26) b.setDefaultFocusHighlightEnabled(false);
        int h = Ui.dp(this, big ? 72 : 48); // 焦点圈克制不裁切（1.9.37 实拍蓝圈巨大）
        b.setMinWidth(h); b.setMinHeight(h);
        b.setPadding(Ui.dp(this, 6), 0, Ui.dp(this, 6), 0);
        b.setBackgroundColor(0x00000000);
        b.setOnFocusChangeListener((v, f) -> {
            osdHideAt = SystemClock.uptimeMillis() + 4000;
            if (f) { // 焦点=白底圆+黑图标（与胶囊白底同语言，无蓝圈混搭）
                b.setBackground(Ui.round(0xFFFFFFFF, 999, this));
                if (b.getTag() instanceof Integer) { // 记忆图标位，暂停向上回此图标
                    lastOsdIcon = (Integer) b.getTag();
                    if (playPauseBtn != null && b.getId() != View.NO_ID)
                        playPauseBtn.setNextFocusUpId(b.getId());
                }
            }
            else b.setBackgroundColor(0x00000000);
            b.setTextColor(f ? 0xFF111114 : Ui.TEXT);
            Ui.focusFx(b, f, this);
        });
        Ui.hoverFocus(b); // 鼠标真移动才聚焦，与遥控焦点不打架
        b.setOnClickListener(v -> { osdHideAt = SystemClock.uptimeMillis() + 4000; action.run(); });
        return b;
    }
    void buildOsd() {
        // scrub 预览卡：章节缩略图 + 目标时间（无章节图时只显时间）
        LinearLayout scrub = Ui.col(this);
        scrub.setBackground(Ui.glass(this, 16));
        scrub.setPadding(Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 10), Ui.dp(this, 8));
        scrub.setGravity(Gravity.CENTER_HORIZONTAL);
        scrubImg = new android.widget.ImageView(this);
        scrubImg.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        scrub.addView(scrubImg, new LinearLayout.LayoutParams(Ui.dp(this, 256), Ui.dp(this, 144))); // 小卡不压中央暂停
        scrubTime = Ui.text(this, "", 16, Ui.TEXT, true);
        scrubTime.setGravity(Gravity.CENTER);
        scrub.addView(scrubTime, Ui.lpm(-2, -2, 0, Ui.dp(this, 6), 0, 0));
        scrub.setVisibility(View.GONE);
        scrubView = scrub;
        if (rootView instanceof FrameLayout) {
            FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.CENTER_HORIZONTAL | Gravity.BOTTOM);
            slp.bottomMargin = Ui.dp(this, Ui.safeY(this) + 104);
            ((FrameLayout) rootView).addView(scrub, slp);
        }
        FrameLayout osd = new FrameLayout(this); Ui.noClip(osd);
        // Cuvee OSD：左上标题 / 右上网速+音轨+字幕+版本+更多 / 中央暂停圆 / 底部细进度条
        LinearLayout top = Ui.row(this);
        top.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), 0);
        top.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titleCol = Ui.col(this);
        osdSeries = Ui.text(this, "", 15, 0xFFC9D2DB, false);
        osdEpLine = Ui.text(this, "", 22, Ui.TEXT, false);
        osdEpLine.setSingleLine(true);
        osdEpLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleCol.addView(osdSeries);
        titleCol.addView(osdEpLine);
        top.addView(titleCol);
        View topSpacer = new View(this); top.addView(topSpacer, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) topSpacer.getLayoutParams()).weight = 1;
        osdNet = Ui.text(this, "", 19, Ui.TEXT, false);
        top.addView(osdNet, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 26), 0));
        osdIcons.clear();
        osdIcons.add(osdBtn("≋", "音频", false, this::showAudioPanel));
        osdIcons.add(osdBtn("▭", "字幕", false, this::showSubPanel));
        osdIcons.add(osdBtn("▦", "版本", false, () -> {
                if (Ui.arr(item, "MediaSources").length() > 1) showVersionPanel();
                else showHud("只有一个播放版本");
            }));
        osdIcons.add(osdBtn("···", "更多", false, this::showMorePanel));
        for (int i = 0; i < osdIcons.size(); i++) {
            osdIcons.get(i).setTag(i);
            top.addView(osdIcons.get(i),
                Ui.lpm(-2, -2, 0, 0, i < osdIcons.size() - 1 ? Ui.dp(this, 18) : 0, 0));
        }
        osd.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        // 中央暂停圆（半透明圆 + ▶/❚❚）
        playPauseBtn = Ui.text(this, "▶", 30, Ui.TEXT, true);
        playPauseBtn.setGravity(Gravity.CENTER);
        playPauseBtn.setFocusable(true); playPauseBtn.setClickable(true);
        if (android.os.Build.VERSION.SDK_INT >= 26)
            playPauseBtn.setDefaultFocusHighlightEnabled(false); // 无蓝圈，白底焦点
        playPauseBtn.setPadding(Ui.dp(this, 4), 0, 0, 0); // ▶ 字形光学居中
        playPauseBtn.setBackground(Ui.round(0x33FFFFFF, 999, this));
        playPauseBtn.setOnFocusChangeListener((v, f) -> {
            osdHideAt = SystemClock.uptimeMillis() + 4000;
            if (f) playPauseBtn.setBackground(Ui.round(0xFFFFFFFF, 999, this));
            else playPauseBtn.setBackground(Ui.round(0x33FFFFFF, 999, this));
            playPauseBtn.setTextColor(f ? 0xFF111114 : Ui.TEXT);
            Ui.focusFx(playPauseBtn, f, this);
        });
        Ui.hoverFocus(playPauseBtn);
        playPauseBtn.setOnClickListener(v -> {
            osdHideAt = SystemClock.uptimeMillis() + 4000; togglePlay(); });
        osd.addView(playPauseBtn, new FrameLayout.LayoutParams(
            Ui.dp(this, 88), Ui.dp(this, 88), Gravity.CENTER));
        // 底部：当前时间 / 细进度条 / 剩余时间（无控制栏、无技术信息行）
        LinearLayout progRow = Ui.row(this); Ui.noClip(progRow); // 时间胶囊焦点底不裁
        progRow.setGravity(Gravity.CENTER_VERTICAL);
        progRow.setPadding(Ui.dp(this, Ui.safeX(this)), 0, Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this))); // 安全区内完整可见
        osdCur = Ui.text(this, "00:00", 16, Ui.TEXT, false);
        osdRemain = Ui.text(this, "--:--", 16, Ui.TEXT, false);
        osdCur.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        osdRemain.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        osdProgress = new ProgressBarView(this);
        osdProgress.setOnFocusChangeListener((v, f) -> {
            osdHideAt = SystemClock.uptimeMillis() + 4000; osdProgress.invalidate();
            // 时间文字同步高亮：焦点时白底胶囊黑字粗体（与图标白底同语言），
            // padding 预置不跳布局
            for (TextView tv : new TextView[]{osdCur, osdRemain}) {
                if (tv == null) continue;
                tv.setBackground(f ? Ui.round(0xFFFFFFFF, 999, this) : null);
                tv.setTextColor(f ? 0xFF111114 : Ui.TEXT);
                tv.setTypeface(android.graphics.Typeface.create("sans-serif",
                    f ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
            }
            // 进度条不整体放大（防溢出安全区），靠加粗+滑块发光+时间高亮
        });
        osdProgress.setOnTouchListener((v, ev) -> {
            long dur = absDur();
            if (dur <= 0 || v.getWidth() <= 0) return false;
            float frac = Math.max(0f, Math.min(1f, ev.getX() / v.getWidth()));
            long target = (long) (frac * dur);
            switch (ev.getActionMasked()) {
                case android.view.MotionEvent.ACTION_DOWN:
                case android.view.MotionEvent.ACTION_MOVE:
                    v.requestFocus();
                    osdProgress.played = frac; osdProgress.invalidate();
                    osdHideAt = SystemClock.uptimeMillis() + 4000;
                    showHud(fmtShort(target) + " / " + fmtShort(dur));
                    return true;
                case android.view.MotionEvent.ACTION_UP:
                    seekAbs(Math.min(target, Math.max(0, dur - 3000)));
                    showOsd(false); osdProgress.requestFocus();
                    return true;
                case android.view.MotionEvent.ACTION_CANCEL:
                    updateOsd(); return true;
            }
            return false;
        });
        osdProgress.setOnHoverListener((v, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_HOVER_MOVE && absDur() > 0 && v.getWidth() > 0) {
                float frac = Math.max(0f, Math.min(1f, ev.getX() / v.getWidth()));
                showHud(fmtShort((long) (frac * absDur())) + " / " + fmtShort(absDur()));
            }
            return false;
        });
        progRow.addView(osdCur, Ui.lpm(-2, -2, Ui.dp(this, 4), 0, Ui.dp(this, 14), 0));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(0, Ui.dp(this, 36), 1f); // 滑块直径16dp完整不裁
        progRow.addView(osdProgress, pp);
        progRow.addView(osdRemain, Ui.lpm(-2, -2, Ui.dp(this, 14), 0, Ui.dp(this, 4), 0));
        osd.addView(progRow, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        osd.setVisibility(View.GONE);
        osdView = osd;
        rootView.addView(osd, new FrameLayout.LayoutParams(-1, -1));
        wireOsdFocus();
        // 跳过片头按钮（OSD 上方右下）
        skipBtn = Ui.button(this, "跳过片头");
        skipBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams skp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT);
        skp.rightMargin = Ui.dp(this, Ui.safeX(this)); skp.bottomMargin = Ui.dp(this, Ui.safeY(this) + 64);
        skipBtn.setOnClickListener(v -> {
            int sec = Settings.skipIntroSec(this);
            if (hasPlayer() && sec > 0) { seekAbs(sec * 1000L); introSkipped = true; }
            skipBtn.setVisibility(View.GONE);
        });
        rootView.addView(skipBtn, skp);
    }
    // OSD 确定性焦点路径（1.9.35）：右上图标行左右逐个 → 向下中央暂停
    // → 向下进度条（左右 seek/OK 暂停）→ 向下选集条；向上逐级回图标行
    // （暂停向上回上次图标）。此前方向下写死打开选集，电影无选集只弹
    // 提示，焦点困在图标行下不去暂停/进度条（电视实拍）。
    void wireOsdFocus() {
        for (TextView b : osdIcons) if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
        if (playPauseBtn.getId() == View.NO_ID) playPauseBtn.setId(View.generateViewId());
        if (osdProgress.getId() == View.NO_ID) osdProgress.setId(View.generateViewId());
        for (int i = 0; i < osdIcons.size(); i++) {
            TextView b = osdIcons.get(i);
            int l = FocusLogic.rowNext(i, osdIcons.size(), FocusLogic.LEFT);
            int r = FocusLogic.rowNext(i, osdIcons.size(), FocusLogic.RIGHT);
            b.setNextFocusLeftId(l >= 0 ? osdIcons.get(l).getId() : b.getId());
            b.setNextFocusRightId(r >= 0 ? osdIcons.get(r).getId() : b.getId());
            b.setNextFocusUpId(b.getId());
            b.setNextFocusDownId(playPauseBtn.getId());
        }
        playPauseBtn.setNextFocusLeftId(playPauseBtn.getId());
        playPauseBtn.setNextFocusRightId(playPauseBtn.getId());
        playPauseBtn.setNextFocusUpId(osdIcons.get(
            Math.min(lastOsdIcon, osdIcons.size() - 1)).getId());
        playPauseBtn.setNextFocusDownId(osdProgress.getId());
        osdProgress.setNextFocusLeftId(osdProgress.getId());
        osdProgress.setNextFocusRightId(osdProgress.getId());
        osdProgress.setNextFocusUpId(playPauseBtn.getId());
        osdProgress.setNextFocusDownId(osdProgress.getId()); // 向下选集走 dispatch
    }
    int osdZoneOf(View f) {
        if (f == osdProgress) return FocusLogic.OSD_PROGRESS;
        if (f == playPauseBtn) return FocusLogic.OSD_PAUSE;
        if (osdIcons.contains(f)) return FocusLogic.OSD_ICONS;
        return -1;
    }
    void focusOsdZone(int zone) {
        if (!osdVisible) showOsd(false);
        View target = zone == FocusLogic.OSD_PROGRESS ? osdProgress
            : zone == FocusLogic.OSD_ICONS && !osdIcons.isEmpty()
                ? osdIcons.get(Math.min(lastOsdIcon, osdIcons.size() - 1))
                : playPauseBtn;
        if (target != null && !target.requestFocus() && playPauseBtn != null)
            playPauseBtn.requestFocus();
        osdHideAt = SystemClock.uptimeMillis() + 4000;
    }
    void showOsd(boolean focusPlay) {
        if (osdView == null) return;
        osdVisible = true;
        osdView.setVisibility(View.VISIBLE);
        osdHideAt = SystemClock.uptimeMillis() + 4000;
        updateOsd();
        // 抽屉/选集打开时不抢焦点（自愈 rebuild 后台完成会把焦点抢到面板底下）
        if (drawerView == null && (epStripView == null || epStripView.getVisibility() != View.VISIBLE)
                && playPauseBtn != null && (focusPlay || getCurrentFocus() == null
                || !isDescendantOf(getCurrentFocus(), osdView))) playPauseBtn.requestFocus();
    }
    void hideOsd() {
        osdVisible = false;
        if (osdView != null) osdView.setVisibility(View.GONE);
        // 焦点不留在隐藏的 OSD 上：否则下次唤出焦点随机落在图标行乱跳，
        // 唤出统一默认中央暂停（seek 键唤出落进度条，见 seekBy）
        View f = getCurrentFocus();
        if (f != null && osdView != null && isDescendantOf(f, osdView)) f.clearFocus();
    }
    String osdNetText() {
        // Cuvee 右上实时网速 MB/s（本应用下行增量，1 秒窗口平滑）
        try {
            long rx = android.net.TrafficStats.getUidRxBytes(android.os.Process.myUid());
            long now = SystemClock.uptimeMillis();
            if (rx >= 0 && netRxLast >= 0 && now > netRxAtMs)
                netMbps = (rx - netRxLast) * 8.0 / ((now - netRxAtMs) / 1000.0) / 1e6;
            if (rx >= 0) { netRxLast = rx; netRxAtMs = now; }
        } catch (Throwable ignored) {}
        return "◎ " + String.format(Locale.US, "%.1f MB/s", Math.max(0, netMbps) / 8.0);
    }
    void updateOsd() {
        if (osdView == null || item == null) return;
        String name = item.optString("Name");
        String series = item.optString("SeriesName");
        int sn = item.optInt("ParentIndexNumber"), en = item.optInt("IndexNumber");
        osdSeries.setText(series);
        osdSeries.setVisibility(series.isEmpty() ? View.GONE : View.VISIBLE);
        osdEpLine.setText(sn > 0 && en > 0 ? "S" + sn + "E" + en + "  " + name : name);
        if (osdNet != null) {
            osdNet.setVisibility(Settings.osdInfo(this) ? View.VISIBLE : View.GONE);
            if (Settings.osdInfo(this)) osdNet.setText(osdNetText());
        }
        long pos = absPos();
        long dur = absDur();
        long buf = absBuf();
        osdCur.setText(fmtShort(pos));
        osdRemain.setText(dur > 0 ? "-" + fmtShort(Math.max(0, dur - pos)) : "--:--");
        if (osdProgress != null) {
            osdProgress.played = dur > 0 ? (float) pos / dur : 0;
            osdProgress.buffered = dur > 0 ? (float) buf / dur : 0;
            if (dur > 0 && item != null && !itemId.equals(chapterFracsFor)) {
                chapterFracsFor = itemId; // 切集重算，旧集刻度不串到新集
                JSONArray chs = Ui.arr(item, "Chapters");
                if (chs.length() > 1) {
                    float[] fr = new float[chs.length()];
                    for (int i = 0; i < chs.length(); i++)
                        fr[i] = (float) (chs.optJSONObject(i).optLong("StartPositionTicks") / 10000) / dur;
                    osdProgress.chapterFracs = fr;
                } else osdProgress.chapterFracs = null;
            }
            osdProgress.invalidate();
        }
        if (playPauseBtn != null)
            playPauseBtn.setText(curPlaying() ? "❚❚" : "▶");
            playPauseBtn.setPadding(curPlaying() ? 0 : Ui.dp(this, 4), 0, 0, 0);
    }
    // ================= 选集 =================
    void ensureEpList(Runnable after) {
        if (isLocal() || item == null) { if (after != null) after.run(); return; }
        String seriesId = item.optString("SeriesId"), seasonId = item.optString("SeasonId");
        if (seriesId.isEmpty() || seasonId.isEmpty()) { if (after != null) after.run(); return; }
        String key = seriesId + "/" + seasonId;
        if (epList != null && key.equals(epListFor)) { if (after != null) after.run(); return; }
        Api.get("/Shows/" + seriesId + "/Episodes?SeasonId=" + seasonId + "&UserId=" + Api.userId
            + "&Fields=UserData", new Api.Cb() {
            public void ok(JSONObject o) {
                epList = Ui.arr(o, "Items"); epListFor = key;
                if (after != null) after.run();
            }
            public void err(String m) { if (after != null) after.run(); }
        });
    }
    int currentEpIndex() {
        if (epList == null) return -1;
        for (int i = 0; i < epList.length(); i++)
            if (epList.optJSONObject(i).optString("Id").equals(itemId)) return i;
        return -1;
    }
    void showEpStrip() {
        if (iptvUrls != null) { showHud("直播频道用上下键换台"); return; }
        ensureEpList(() -> {
            if (epList == null || epList.length() == 0) { showHud("本片没有选集"); showOsd(false); return; }
            hideOsd();
            if (epStripView != null) rootView.removeView(epStripView);
            FrameLayout strip = new FrameLayout(this);
            View shade = new View(this);
            shade.setBackground(new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
                new int[]{0xF2000000, 0x99000000, 0x00000000}));
            strip.addView(shade, new FrameLayout.LayoutParams(-1, Ui.dp(this, 360), Gravity.BOTTOM));
            HorizontalScrollView hs = new Ui.AnchoredHScrollView(this);
            hs.setHorizontalScrollBarEnabled(false);
            LinearLayout rowL = Ui.row(this);
            rowL.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, 16), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)));
            int cur = currentEpIndex();
            List<View> cards = new ArrayList<>();
            for (int i = 0; i < epList.length(); i++) {
                JSONObject ep = epList.optJSONObject(i);
                if (ep == null) continue;
                boolean isCur = i == cur;
                LinearLayout card = Ui.col(this);
                card.setFocusable(true); card.setClickable(true);
                card.setPadding(Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4), Ui.dp(this, 4));
                ImageView iv = new ImageView(this);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                int w = Ui.dp(this, 260), h = Ui.dp(this, 146);
                card.addView(iv, Ui.lp(w, h));
                Img.load(iv, Api.img(ep.optString("Id"), "Primary", 520),
                    Api.img(ep.optString("SeriesId", ep.optString("Id")), "Primary", 520));
                int en = ep.optInt("IndexNumber", i + 1);
                TextView nm = Ui.text(this, "第 " + en + " 集" + (isCur ? "  · 正在播放" : ""), 17,
                    isCur ? Ui.ACCENT : Ui.TEXT, true);
                card.addView(nm, Ui.lpm(w, -2, 0, Ui.dp(this, 8), 0, 0));
                TextView sub = Ui.text(this, ep.optString("Name"), 14, Ui.SUB, false);
                sub.setSingleLine(true); sub.setEllipsize(android.text.TextUtils.TruncateAt.END);
                card.addView(sub, Ui.lpm(w, -2, 0, Ui.dp(this, 2), 0, 0));
                card.setOnFocusChangeListener((v, f) -> {
                    android.graphics.drawable.GradientDrawable g = Ui.round(0x00000000, 12, this);
                    if (f || isCur) g.setStroke(Ui.dp(this, f ? 5 : 2), 0xFFFFFFFF); // 焦点粗白环/当前集细白环
                    card.setBackground(g);
                    Ui.focusFx(card, f, this);
                });
                if (isCur) {
                    android.graphics.drawable.GradientDrawable g = Ui.round(0x00000000, 12, this);
                    g.setStroke(Ui.dp(this, 2), 0xFFFFFFFF);
                    card.setBackground(g);
                }
                final int idx = i;
                card.setOnClickListener(v -> playEpisode(idx));
                cards.add(card);
                rowL.addView(card, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 18), 0));
            }
            for (int i = 0; i < cards.size(); i++) {
                View c = cards.get(i);
                if (c.getId() == View.NO_ID) c.setId(View.generateViewId());
                c.setNextFocusLeftId(i > 0 ? cards.get(i - 1).getId() : c.getId());
                c.setNextFocusRightId(i < cards.size() - 1 ? cards.get(i + 1).getId() : c.getId());
                c.setNextFocusUpId(c.getId()); c.setNextFocusDownId(c.getId());
            }
            hs.addView(rowL);
            FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
            strip.addView(hs, hp);
            epStripView = strip;
            rootView.addView(strip, new FrameLayout.LayoutParams(-1, -1));
            if (cur >= 0 && cur < cards.size()) cards.get(cur).requestFocus();
            else if (!cards.isEmpty()) cards.get(0).requestFocus();
        });
    }
    void hideEpStrip() {
        if (epStripView != null) { epStripView.setVisibility(View.GONE); rootView.removeView(epStripView); epStripView = null; }
    }
    void playEpisode(int idx) {
        if (epList == null || idx < 0 || idx >= epList.length()) return;
        JSONObject ep = epList.optJSONObject(idx);
        if (ep == null) return;
        if (ep.optString("Id").equals(itemId)) { hideEpStrip(); showOsd(false); return; }
        JSONObject ud = ep.optJSONObject("UserData");
        long pos = ud == null ? 0 : ud.optLong("PlaybackPositionTicks");
        List<String> ids = new ArrayList<>();
        for (int i = idx; i < epList.length(); i++) ids.add(epList.optJSONObject(i).optString("Id"));
        final int gen = playGen;
        Api.get("/Users/" + Api.userId + "/Items/" + ep.optString("Id"), new Api.Cb() {
            public void ok(JSONObject full) {
                if (activityDestroyed || gen != playGen) return;
                reportStopped();
                item = full; itemId = full.optString("Id");
                JSONArray sources = Ui.arr(full, "MediaSources");
                source = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
                msId = source.optString("Id", itemId);
                queue = new ArrayList<>(ids);
                startTicks = Settings.resume(PlayerActivity.this) ? pos : 0;
                reported = false; resetFailureFlags(); introSkipped = false; outroDone = false;
                outroCountdown = -1; networkRetries = 0; transcodeOffsetTicks = 0; extSubActive = false; clearSubCues();
                kernelOverride = -1; lastExtText = null;
                wantAudioIdx = -2; wantSubIdx = -2; subOffSession = false; // 手动切集不串详情选轨/关字幕
                saveReturnState(); // 手动切集：退出落点跟到当前集
                hideEpStrip();
                startPlayback(false);
                startDanmakuAuto(); // 手动切集重新匹配弹幕
            }
            public void err(String m) { showHud("加载剧集失败：" + m); }
        });
    }
    void prevManual() {
        if (iptvUrls != null) { switchChannel(-1); showOsd(false); return; }
        ensureEpList(() -> {
            int cur = currentEpIndex();
            if (cur > 0) playEpisode(cur - 1);
            else if (hasPlayer() && absPos() > 10000) { seekAbs(0); showOsd(false); }
            else showHud(cur == 0 ? "已是第一集" : "没有上一集");
        });
    }
    void nextManual() {
        if (iptvUrls != null) { switchChannel(1); showOsd(false); return; }
        ensureEpList(() -> {
            int cur = currentEpIndex();
            if (cur >= 0 && epList != null && cur + 1 < epList.length()) playEpisode(cur + 1);
            else if (queue != null && queue.size() > 1) { reportStopped(); outroDone = true; doNextFromQueue(); }
            else showHud("没有下一集");
        });
    }
    // ================= 右侧面板 =================
    void showPanel(String title, List<PanelItem> items) {
        closeDrawer();
        hideOsd();
        if (skipBtn != null) skipBtn.setVisibility(View.GONE);
        LinearLayout outer = Ui.col(this);
        outer.setBackground(Ui.glass(this, 28)); // 玻璃拟态：半透明+细描边
        outer.setElevation(Ui.dp(this, 18));
        outer.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 20));
        outer.addView(Ui.text(this, title, 22, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 6)));
        // 右侧面板统计头（Lenna 式）：版本/音轨/字幕轨数量一眼看清
        String panelStats = panelStatsLine();
        if (!panelStats.isEmpty())
            outer.addView(Ui.text(this, panelStats, 14, Ui.SUB, false),
                Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 14)));
        ScrollView sv = new Ui.AnchoredScrollView(this);
        LinearLayout col = Ui.col(this);
        List<View> rows = new ArrayList<>();
        int focusIdx = 0;
        for (int i = 0; i < items.size(); i++) {
            PanelItem it = items.get(i);
            if (it.selected && focusIdx == 0) focusIdx = i;
            LinearLayout rowL = Ui.row(this);
            rowL.setFocusable(true); rowL.setClickable(true);
            rowL.setPadding(Ui.dp(this, 16), Ui.dp(this, 13), Ui.dp(this, 16), Ui.dp(this, 13));
            TextView radio = Ui.text(this, it.radio ? (it.selected ? "●" : "○") : "", 17,
                it.selected ? 0xFF111111 : Ui.SUB, false);
            if (it.radio) rowL.addView(radio, Ui.lp(Ui.dp(this, 34), -2));
            LinearLayout texts = Ui.col(this);
            TextView t = Ui.text(this, it.title, 18, it.selected ? 0xFF111111 : Ui.TEXT, it.selected);
            texts.addView(t);
            TextView sub = null;
            if (it.sub != null && !it.sub.isEmpty()) {
                sub = Ui.text(this, it.sub, 14, it.selected ? 0xFF444444 : Ui.SUB, false);
                texts.addView(sub, Ui.lpm(-2, -2, 0, Ui.dp(this, 2), 0, 0));
            }
            rowL.addView(texts, Ui.lp(0, -2));
            ((LinearLayout.LayoutParams) texts.getLayoutParams()).weight = 1;
            final TextView ft = t, fs = sub, fr = radio;
            Runnable paint = () -> {};
            rowL.setBackground(Ui.round(it.selected ? 0xFFFFFFFF : 0x00000000, 14, this));
            rowL.setOnFocusChangeListener((v, f) -> {
                // 焦点白底黑字（与全局一致），选中态保持白底
                boolean white = it.selected || f;
                android.graphics.drawable.GradientDrawable bg =
                    Ui.round(white ? 0xFFFFFFFF : 0x00000000, 14, this);
                if (f) bg.setStroke(Ui.dp(this, 2), Ui.FOCUS_TX); // 焦点白底黑边≠选中白底无边
                rowL.setBackground(bg);
                ft.setTextColor(white ? 0xFF111111 : Ui.TEXT);
                if (fs != null) fs.setTextColor(white ? 0xFF55555F : Ui.SUB);
                fr.setTextColor(white ? 0xFF111111 : Ui.SUB);
                Ui.focusFx(rowL, f, this);
            });
            rowL.setOnClickListener(v -> { if (it.action != null) it.action.run(); });
            rows.add(rowL);
            col.addView(rowL, Ui.lpm(-1, -2, Ui.dp(this, 8), 0, Ui.dp(this, 8), Ui.dp(this, 6)));
        }
        Button close = Ui.button(this, "关闭");
        if (close.getId() == View.NO_ID) close.setId(View.generateViewId());
        for (int i = 0; i < rows.size(); i++) {
            View r = rows.get(i);
            if (r.getId() == View.NO_ID) r.setId(View.generateViewId());
            r.setNextFocusUpId(i > 0 ? rows.get(i - 1).getId() : r.getId());
            r.setNextFocusDownId(i < rows.size() - 1 ? rows.get(i + 1).getId() : close.getId());
            r.setNextFocusLeftId(r.getId()); r.setNextFocusRightId(r.getId());
        }
        if (!rows.isEmpty()) close.setNextFocusUpId(rows.get(rows.size() - 1).getId());
        close.setNextFocusDownId(close.getId());
        sv.addView(col);
        outer.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        close.setOnClickListener(v -> { closeDrawer(); showOsd(false); });
        outer.addView(close, Ui.lpm(-1, -2, Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8), 0));
        int w = Math.min(Ui.dp(this, 460),
            (int) (getResources().getDisplayMetrics().widthPixels * 0.44f));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -1, Gravity.RIGHT);
        lp.rightMargin = Ui.dp(this, Ui.safeX(this)); lp.topMargin = Ui.dp(this, Ui.safeY(this));
        lp.bottomMargin = Ui.dp(this, Ui.safeY(this)); // 面板全在安全区，关闭完整可见
        Ui.noClip(outer);
        drawerView = outer;
        rootView.addView(outer, lp);
        if (Ui.animEnabled(this)) { // 面板右侧滑入
            outer.setTranslationX(Ui.dp(this, 60)); outer.setAlpha(0f);
            outer.animate().translationX(0f).alpha(1f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        }
        if (!rows.isEmpty()) rows.get(Math.min(focusIdx, rows.size() - 1)).requestFocus();
        else close.requestFocus();
    }
    String panelStatsLine() {
        JSONObject src = currentSrc != null ? currentSrc : source;
        int versions = item != null ? Ui.arr(item, "MediaSources").length() : 0;
        int audio = 0, subs = 0;
        if (src != null) {
            JSONArray streams = Ui.arr(src, "MediaStreams");
            for (int i = 0; i < streams.length(); i++) {
                JSONObject st = streams.optJSONObject(i);
                if (st == null) continue;
                if (st.optString("Type").equals("Audio")) audio++;
                else if (st.optString("Type").equals("Subtitle")) subs++;
            }
        }
        if (versions == 0 && audio == 0 && subs == 0) return "";
        return "版本 " + Math.max(1, versions) + " · 音轨 " + audio + " · 字幕 " + subs
            + " · " + kernelName() + (currentIsTranscode ? " · 转码" : " · 直连");
    }
    // 版本面板（Cuvee 式）：多 MediaSources 列表，切换保留进度重新协商
    void showVersionPanel() {
        JSONArray sources = Ui.arr(item, "MediaSources");
        List<PanelItem> items = new ArrayList<>();
        for (int i = 0; i < sources.length(); i++) {
            JSONObject s = sources.optJSONObject(i);
            if (s == null) continue;
            String name = s.optString("Name");
            if (name.isEmpty()) name = "版本 " + (i + 1);
            StringBuilder sub = new StringBuilder();
            if (!s.optString("Container").isEmpty()) sub.append(s.optString("Container").toUpperCase(Locale.US));
            if (s.optLong("BitRate") > 0) sub.append(sub.length() > 0 ? " · " : "")
                .append(String.format(Locale.US, "%.1f Mbps", s.optLong("BitRate") / 1e6));
            if (s.optLong("Size") > 0) sub.append(sub.length() > 0 ? " · " : "")
                .append(String.format(Locale.US, "%.1f GB", s.optLong("Size") / 1e9));
            final JSONObject fs = s;
            boolean sel = s.optString("Id").equals(msId);
            items.add(new PanelItem(name, sub.toString(), sel, true, () -> {
                if (fs.optString("Id").equals(msId)) { closeDrawer(); showOsd(false); return; }
                source = fs; currentSrc = fs;
                msId = fs.optString("Id", itemId);
                startTicks = Math.max(0, absPos()) * 10000;
                reported = false; resetFailureFlags();
                closeDrawer();
                showHud("切换版本：" + fs.optString("Name", "版本"));
                startPlayback(false);
            }));
        }
        if (items.isEmpty()) items.add(new PanelItem("只有一个版本", "", true, true, () -> { closeDrawer(); showOsd(false); }));
        showPanel("播放版本", items);
    }
    void showTrackMenu() { showMorePanel(); }
    void showSpeedPanel() {
        List<PanelItem> items = new ArrayList<>();
        for (int i = 0; i < speeds.length; i++) {
            final int idx = i;
            items.add(new PanelItem(i == 2 ? "标准" : speeds[i] + "x", "", i == speedIdx, true, () -> {
                speedIdx = idx;
                if (useMpv && mpv != null) mpv.setSpeed(speeds[idx]);
                else if (player != null) player.setPlaybackParameters(new androidx.media3.common.PlaybackParameters(speeds[idx], 1f));
                showHud("倍速 " + speeds[idx] + "x"); showSpeedPanel();
            }));
        }
        showPanel("播放速度", items);
    }
    void selectTrack(Tracks.Group group, int i, int type) {
        Format f = group.getTrackFormat(i);
        selector.setParameters(selector.buildUponParameters()
            .setOverrideForType(new TrackSelectionOverride(group.getMediaTrackGroup(), i)));
        android.content.SharedPreferences.Editor ed = getSharedPreferences("musely", 0).edit();
        if (type == C.TRACK_TYPE_AUDIO)
            ed.putString("audioTrackLabel", f.label == null ? "" : f.label)
              .putString("audioTrackLang", f.language == null ? "" : f.language);
        else
            ed.putString("subTrackLabel", f.label == null ? "" : f.label)
              .putString("subTrackLang", f.language == null ? "" : f.language);
        ed.apply();
    }
    String trackSub(Format f, int type) {
        StringBuilder sb = new StringBuilder();
        if (f.language != null && !f.language.isEmpty() && !"und".equals(f.language)) sb.append(f.language);
        String codec = f.codecs != null ? f.codecs : f.sampleMimeType;
        if (codec != null && !codec.isEmpty()) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(codec.replace("audio/", "").replace("text/", "").replace("application/", "").toUpperCase(Locale.US));
        }
        if (type == C.TRACK_TYPE_AUDIO && f.channelCount > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(f.channelCount == 6 ? "5.1 声道" : f.channelCount + " 声道");
        }
        if (type == C.TRACK_TYPE_AUDIO && f.bitrate > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(f.bitrate / 1000).append(" kbps");
        }
        return sb.toString();
    }
    // 服务器声明的全部字幕流（内嵌+外挂）：播放器轨道枚举为空/不全时面板靠它列全，不只剩关闭/样式/AI
    List<JSONObject> serverSubStreams() {
        List<JSONObject> out = new ArrayList<>();
        JSONArray streams = Ui.arr(currentSrc != null ? currentSrc : source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st != null && st.optString("Type").equals("Subtitle")) out.add(st);
        }
        return out;
    }
    void selectServerSub(JSONObject st, int ordinal) {
        int idx = st.optInt("Index");
        wantSubIdx = idx; subOffSession = false; clearExtSubOff();
        // 先解除缓存/自绘字幕接管：否则 applyExoWantTracks 见 extSubActive 直接返回，
        // 选轨永远不生效，最后走下载兜底还可能报错（实测外挂字幕报错根因）
        extSubActive = false; extSubStreamIdx = -1; lastExtText = null; lastShownCues = null;
        getSharedPreferences("musely", 0).edit()
            .putString("subTrackLabel", st.optString("DisplayTitle"))
            .putString("subTrackLang", st.optString("Language")).apply();
        String codec = st.optString("Codec");
        boolean external = st.optBoolean("IsExternal");
        // 图形字幕（PGS 等）在 EXO 下选了也不出字：切 MPV 并保留进度，提示明说
        if (!useMpv && SubtitleLogic.isGraphicCodec(codec) && !external && !isLocal()) {
            if (mpvAvailable()) {
                if (absPos() > 0) startTicks = absPos() * 10000;
                kernelOverride = 1; graphicSubNotified = true;
                extSubActive = false; lastShownCues = null;
                showHud("PGS 图形字幕已切换 MPV 内核渲染");
                buildPlayer(directStreamUrl(), currentSrc, false);
            } else {
                showHud("PGS 图形字幕：本机无 MPV（需 Android 8+），EXO 可能无法渲染");
                if (player != null) applyExoWantTracks(player.getCurrentTracks());
                showSubPanel();
            }
            return;
        }
        // MPV：外挂轨 sub-add 已加入按 external 顺序选，内嵌按序号选
        if (useMpv && mpv != null) {
            if (external) {
                // 已加入的外挂轨在 track-list 里 external=true；没找到（转码时未加入）则现场 sub-add
                int extOrd = 0;
                for (JSONObject es : externalSubs()) {
                    if (es.optInt("Index") == idx) break;
                    extOrd++;
                }
                int n = -1;
                for (MpvPlayer.Track t : mpv.tracks()) {
                    if (!t.type.equals("sub") || !t.external) continue;
                    if (++n == extOrd) { mpv.setSid(t.id); extSubActive = false; showHud("字幕已切换"); showSubPanel(); return; }
                }
                String subUrl = Api.server + "/Videos/" + itemId + "/" + msId + "/Subtitles/"
                    + idx + "/Stream." + (codec.toLowerCase(Locale.US).contains("ass") ? "ass" : "srt")
                    + "?api_key=" + Api.token;
                mpv.subAdd(subUrl, true);
                extSubActive = false; showHud("字幕已切换"); showSubPanel(); return;
            }
            int n = -1;
            for (MpvPlayer.Track t : mpv.tracks()) {
                if (!t.type.equals("sub") || t.external) continue;
                if (++n == ordinal) { mpv.setSid(t.id); extSubActive = false; showHud("字幕已切换"); showSubPanel(); return; }
            }
        } else if (player != null && selector != null) {
            // EXO：显式覆盖真生效（内嵌按序号排除 sidecar，外挂按 sidecar id）
            selector.setParameters(selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false));
            applyExoWantTracks(player.getCurrentTracks());
            // 校验是否真选中；选上了就收工
            for (Tracks.Group g : player.getCurrentTracks().getGroups()) {
                if (g.getType() != C.TRACK_TYPE_TEXT) continue;
                for (int i = 0; i < g.length; i++) {
                    Format f = g.getTrackFormat(i);
                    boolean hit = external ? ("musely-ext-" + idx).equals(f.id)
                        : !isSidecarFormat(f);
                    if (hit && g.isTrackSelected(i) && (external || true)) {
                        // 内嵌需核对序号，避免误判别的轨已选
                        if (!external) {
                            int n = -1; boolean mine = false;
                            for (Tracks.Group g2 : player.getCurrentTracks().getGroups()) {
                                if (g2.getType() != C.TRACK_TYPE_TEXT) continue;
                                for (int j = 0; j < g2.length; j++) {
                                    if (isSidecarFormat(g2.getTrackFormat(j))) continue;
                                    if (++n == ordinal) mine = g2.isTrackSelected(j);
                                }
                            }
                            if (!mine) break;
                        }
                        extSubActive = false; lastShownCues = null;
                        showHud("字幕已切换"); showSubPanel(); return;
                    }
                }
            }
        }
        // 播放器没枚举到该轨：文本轨经 Stream.srt 抽取自绘；图形轨明说
        boolean text = external || SubtitleLogic.isTextCodec(codec);
        if (!text || isLocal()) { showHud("当前内核未枚举到该图形字幕轨，可切 MPV 内核再试"); return; }
        final String forItem = itemId; final int gen = playGen;
        showHud("正在加载字幕轨…");
        new Thread(() -> {
            try {
                String subUrl = Api.server + "/Videos/" + forItem + "/" + msId
                    + "/Subtitles/" + idx + "/Stream." + SubtitleLogic.streamExt(codec) + "?api_key=" + Api.token;
                java.net.HttpURLConnection conn = Api.openConn(subUrl);
                conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
                conn.setRequestProperty("User-Agent", Api.UA);
                if (conn.getResponseCode() / 100 != 2) throw new Exception("HTTP " + conn.getResponseCode());
                String txt;
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] raw = readAllBytes(in);
                    txt = new String(raw, "UTF-8");
                    if (txt.contains("�")) txt = new String(raw, "GBK");
                }
                final String subTxt = txt;
                Ui.main(() -> {
                    if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                    applyDownloadedSub(subTxt, false);
                    if (extSubActive) extSubStreamIdx = idx;
                    showHud("字幕已切换"); showSubPanel();
                });
            } catch (Exception e) {
                Ui.main(() -> { if (!activityDestroyed) showHud("字幕轨加载失败：" + safeAiErr(e)); });
            }
        }).start();
    }
    // 下载服务器文本字幕轨自绘（ASS 原格式取流，不强转 srt 防服务器报错）
    void downloadServerSub(JSONObject st) {
        final int idx = st.optInt("Index");
        final String codec = st.optString("Codec");
        final String forItem = itemId; final int gen = playGen;
        new Thread(() -> {
            try {
                String subUrl = Api.server + "/Videos/" + forItem + "/" + msId
                    + "/Subtitles/" + idx + "/Stream." + SubtitleLogic.streamExt(codec)
                    + "?api_key=" + Api.token;
                java.net.HttpURLConnection conn = Api.openConn(subUrl);
                conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
                conn.setRequestProperty("User-Agent", Api.UA);
                if (conn.getResponseCode() / 100 != 2) throw new Exception("HTTP " + conn.getResponseCode());
                String txt;
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] raw = readAllBytes(in);
                    txt = new String(raw, "UTF-8");
                    if (txt.contains("�")) txt = new String(raw, "GBK");
                }
                final String subTxt = txt;
                Ui.main(() -> {
                    if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                    applyDownloadedSub(subTxt, false);
                    if (extSubActive) extSubStreamIdx = idx;
                });
            } catch (Exception e) {
                Ui.main(() -> { if (!activityDestroyed) showHud("外挂字幕加载失败：" + safeAiErr(e)); });
            }
        }).start();
    }
    void addServerSubItems(List<PanelItem> items, boolean subOff) {
        // 与详情页一致：列全部服务器字幕轨（内嵌+外挂，含 PGS/ASS）单选
        List<JSONObject> subs = serverSubStreams();
        JSONObject eff = effectiveSubStream();
        int effIdx = eff == null ? -2 : eff.optInt("Index");
        int ordinal = -1;
        for (JSONObject st : subs) {
            if (!st.optBoolean("IsExternal")) ordinal++;
            final int ord = ordinal;
            String name = st.optString("DisplayTitle");
            if (name.isEmpty()) name = st.optString("Language", "字幕轨道 " + st.optInt("Index"));
            String sub = (st.optString("Language").isEmpty() ? "" : st.optString("Language") + " · ")
                + st.optString("Codec").toUpperCase(Locale.US)
                + (st.optBoolean("IsExternal") ? " · 外挂" : " · 内嵌")
                + (st.optBoolean("IsDefault") ? " · 默认" : "")
                + (st.optBoolean("IsForced") ? " · 强制" : "")
                + (SubtitleLogic.isGraphicCodec(st.optString("Codec")) && !st.optBoolean("IsExternal")
                    ? " · 图形字幕(MPV渲染)" : "");
            boolean sel = !subOff && effIdx == st.optInt("Index")
                && (!extSubActive || extSubStreamIdx == st.optInt("Index"));
            items.add(new PanelItem(name, sub, sel, true, () -> selectServerSub(st, ord)));
        }
    }
    void showSubPanel() {
        List<PanelItem> items = new ArrayList<>();
        boolean subOff = subOffSession || wantSubIdx == -1;
        items.add(new PanelItem("关闭字幕", "", subOff && !extSubActive, true, () -> {
            wantSubIdx = -1;
            if (useMpv && mpv != null) mpv.setSid(-1);
            else if (selector != null) selector.setParameters(
                selector.buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true));
            subOffSession = true; markExtSubOff();
            extSubActive = false; extSubStreamIdx = -1; lastShownCues = null; lastExtText = null;
            synchronized (cueBuffer) { cueBuffer.clear(); }
            if (subView != null) subView.setCues(Collections.emptyList());
            showSubPanel();
        }));
        if (!serverSubStreams().isEmpty()) {
            // 服务器轨为准：全部列出单选，切换走 selectServerSub 真生效（含 PGS 切 MPV）
            addServerSubItems(items, subOff);
        } else if (useMpv && mpv != null) {
            for (MpvPlayer.Track t : mpv.tracks()) {
                if (!t.type.equals("sub")) continue;
                String name = !t.title.isEmpty() ? t.title
                    : !t.lang.isEmpty() ? t.lang : "字幕轨道 " + t.id;
                String sub = (t.lang.isEmpty() ? "" : t.lang + " · ")
                    + t.codec.toUpperCase(Locale.US) + (t.external ? " · 外挂" : "");
                items.add(new PanelItem(name, sub, t.selected && !subOff && !extSubActive, true, () -> {
                    mpv.setSid(t.id);
                    subOffSession = false;
                    getSharedPreferences("musely", 0).edit()
                        .putString("subTrackLabel", t.title).putString("subTrackLang", t.lang).apply();
                    extSubActive = false; lastShownCues = null; markExtSubOff();
                    showHud("字幕已切换（跨集记忆）"); showSubPanel();
                }));
            }
        } else if (player != null) {
            for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
                if (group.getType() != C.TRACK_TYPE_TEXT) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSupported(i)) continue;
                    Format f = group.getTrackFormat(i);
                    String name = f.label != null ? f.label : (f.language != null ? f.language : "字幕轨道");
                    final int ti = i;
                    items.add(new PanelItem(name, trackSub(f, C.TRACK_TYPE_TEXT),
                        group.isTrackSelected(i) && !subOff && !extSubActive, true, () -> {
                        if (selector != null) selector.setParameters(selector.buildUponParameters()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false));
                        selectTrack(group, ti, C.TRACK_TYPE_TEXT);
                        subOffSession = false;
                        extSubActive = false; lastShownCues = null; markExtSubOff();
                        showHud("字幕已切换（跨集记忆）"); showSubPanel();
                    }));
                }
            }
        }
        addSubPanelTail(items);
        showPanel("字幕", items);
    }
    void addSubPanelTail(List<PanelItem> items) {
        if (extSubActive && extSubStreamIdx < 0)
            items.add(new PanelItem("缓存字幕（已加载）", "当前主字幕为缓存/AI 字幕，选上方服务器轨可切换", true, true, this::showSubPanel));
        items.add(new PanelItem("双语字幕：" + (Settings.sub2On(this) ? "开" : "关"),
            textSubs().isEmpty() ? "本片无文本字幕轨，无法双语" : "主字幕+副字幕双行（Lenna 式双语）",
            Settings.sub2On(this), false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putBoolean("sub2On", !Settings.sub2On(this)).apply();
            loadSecondarySub();
            showHud("双语字幕已" + (Settings.sub2On(this) ? "开" : "关"));
            showSubPanel();
        }));
        items.add(new PanelItem("字幕样式", "字号 / 位置 / 颜色 / 字体 / 偏移 / 双字幕", false, false,
            this::showSubStylePanel));
        String aiUrl = Settings.aiTransUrl(this);
        items.add(new PanelItem("AI 翻译字幕",
            aiUrl.isEmpty() ? "未配置（设置 → 字幕填翻译 API 地址 / Key）"
                : (Settings.aiTransIsFree(this) ? "免费源 · " : "已配置 · ") + Settings.aiTransModel(this) + " · 翻译当前外挂字幕为中文",
            false, false, this::aiTranslateSubs));
    }
    void showAudioPanel() {
        List<PanelItem> items = new ArrayList<>();
        if (useMpv && mpv != null) {
            for (MpvPlayer.Track t : mpv.tracks()) {
                if (!t.type.equals("audio")) continue;
                String name = !t.title.isEmpty() ? t.title
                    : !t.lang.isEmpty() ? t.lang : "音轨 " + t.id;
                String sub = (t.lang.isEmpty() ? "" : t.lang + " · ")
                    + t.codec.toUpperCase(Locale.US);
                items.add(new PanelItem(name, sub, t.selected, true, () -> {
                    mpv.setAid(t.id);
                    getSharedPreferences("musely", 0).edit()
                        .putString("audioTrackLabel", t.title)
                        .putString("audioTrackLang", t.lang).apply();
                    showHud("音轨已切换（跨集记忆）"); showAudioPanel();
                }));
            }
        } else if (player != null) {
            for (Tracks.Group group : player.getCurrentTracks().getGroups()) {
                if (group.getType() != C.TRACK_TYPE_AUDIO) continue;
                for (int i = 0; i < group.length; i++) {
                    if (!group.isTrackSupported(i)) continue;
                    Format f = group.getTrackFormat(i);
                    String name = f.label != null ? f.label : (f.language != null ? f.language : "音轨");
                    final int ti = i;
                    items.add(new PanelItem(name, trackSub(f, C.TRACK_TYPE_AUDIO),
                        group.isTrackSelected(i), true, () -> {
                        selectTrack(group, ti, C.TRACK_TYPE_AUDIO);
                        showHud("音轨已切换（跨集记忆）"); showAudioPanel();
                    }));
                }
            }
        }
        if (items.isEmpty())
            items.add(new PanelItem("暂无可选音轨", "等播放开始后再打开", false, false, this::showAudioPanel));
        items.add(new PanelItem("声道：" + (effectiveAudioChannels() == 6 ? "5.1" : "立体声")
                + (EmulatorLogic.isEmulator() ? "（模拟器下混）" : ""),
            EmulatorLogic.isEmulator() ? "模拟器默认立体声下混降延迟，设置值真机生效"
                : "点切换，重新播放生效", false, false, () -> {
            int nv = Settings.audioChannels(this) == 6 ? 2 : 6;
            getSharedPreferences("musely", 0).edit().putInt("audioChannels", nv).apply();
            showHud("声道 " + (nv == 6 ? "5.1" : "立体声") + "，重新播放生效"); showAudioPanel();
        }));
        items.add(new PanelItem("音频直通：" + (Settings.audioPassthrough(this) ? "开" : "关"),
            "AC3 / DTS / TrueHD 直通声明，重新播放生效", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putBoolean("audioPassthrough", !Settings.audioPassthrough(this)).apply();
            showAudioPanel();
        }));
        items.add(new PanelItem("FFmpeg 音频软解：" + (ffmpegOn() ? "开" : "关"),
            ffmpegAvailable() ? "DTS / TrueHD 等本机不支持时软解，重新播放生效" : "本机 FFmpeg 库不可用",
            false, false, () -> {
            getSharedPreferences("musely", 0).edit().putBoolean("ffmpegAudio", !ffmpegOn()).apply();
            showHud("FFmpeg 音频软解已" + (ffmpegOn() ? "开" : "关") + "，重新播放生效"); showAudioPanel();
        }));
        // 音画同步校准（1.9.28）：系统延迟约半秒量级，大步 100ms +
        // 细步 25ms 双档，不能指望连点 25ms 二十次。校准是全局总量
        // （所有片同一输出链路），从当前生效值（自动补偿或手动）起调，
        // 实时生效、全局记忆；重置回自动补偿（实测量）。
        String syncSrc = syncSourceLabel();
        items.add(new PanelItem("声音慢了：提前 100ms（当前 " + audioDelayMs + "ms · " + syncSrc + "）",
            "大步，可连点，实时生效，全局记忆", false, false, () -> adjustAudioDelay(-100)));
        items.add(new PanelItem("声音慢了：提前 25ms", "细步微调嘴型",
            false, false, () -> adjustAudioDelay(-25)));
        items.add(new PanelItem("声音快了：延后 100ms", "大步，可连点，实时生效并记忆",
            false, false, () -> adjustAudioDelay(100)));
        items.add(new PanelItem("声音快了：延后 25ms", "细步微调嘴型",
            false, false, () -> adjustAudioDelay(25)));
        items.add(new PanelItem("一键重置音画校准", "清掉手动值，恢复自动补偿（实测 " + autoAdvanceMs + "ms）",
            false, false, () -> { Settings.resetAudioDelayFor(this, audioSig()); Settings.resetAudioDelay(this); audioDelayMs = resolveAudioDelayMs(); AudioSyncSink.delayMs = audioDelayMs; if (useMpv && mpv != null) mpv.setAudioDelayMs(audioDelayMs); showHud("音画校准已重置为 " + audioDelayMs + "ms（自动补偿）"); showAudioPanel(); }));
        showPanel("音频", items);
    }
    void adjustAudioDelay(long deltaMs) {
        // 全局总量记忆：输出链路延迟与片源编码无关，按编码记会换片就丢
        audioDelayMs = SyncLogic.clampDelayMs(audioDelayMs + deltaMs);
        Settings.setAudioDelayManual(this, audioDelayMs);
        AudioSyncSink.delayMs = audioDelayMs; // EXO 实时生效（偏移层恒在链路里）
        if (useMpv && mpv != null) mpv.setAudioDelayMs(audioDelayMs); // MPV 实时生效
        showHud("音频延迟 " + audioDelayMs + "ms" + (audioDelayMs < 0 ? "（声音提前）" : audioDelayMs > 0 ? "（声音延后）" : ""));
        showAudioPanel();
    }
    boolean ffmpegOn() { return getSharedPreferences("musely", 0).getBoolean("ffmpegAudio", true); }
    boolean ffmpegAvailable() {
        try { return androidx.media3.decoder.ffmpeg.FfmpegLibrary.isAvailable(); }
        catch (Throwable t) { return false; }
    }
    void showRatioPanel() {
        String[] labels = {"适应", "填充", "拉伸", "按宽度", "按高度"};
        String[] subs = {"完整画面，留黑边", "裁剪铺满屏幕", "拉伸铺满，可能变形", "宽度铺满", "高度铺满"};
        List<PanelItem> items = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int v = i;
            items.add(new PanelItem(labels[i], subs[i], i == Settings.resizeMode(this), true, () -> {
                getSharedPreferences("musely", 0).edit().putInt("resizeMode", v).apply();
                applyResizeMode(); showHud("画面比例 " + labels[v]); showRatioPanel();
            }));
        }
        showPanel("画面比例", items);
    }
    void showQualityPanel() {
        long[] vals = {0, 40000000, 20000000, 10000000, 5000000, 2000000};
        String[] labels = {"不限（直连优先）", "40 Mbps", "20 Mbps", "10 Mbps", "5 Mbps", "2 Mbps"};
        List<PanelItem> items = new ArrayList<>();
        for (int i = 0; i < vals.length; i++) {
            final long bv = vals[i]; final String bl = labels[i];
            items.add(new PanelItem(bl, bv == 0 ? "原画直连" : "限速转码", bv == Settings.maxBitrate(this), true, () -> {
                getSharedPreferences("musely", 0).edit().putLong("maxBitrate", bv).apply();
                if (absPos() > 0) startTicks = absPos() * 10000;
                resetFailureFlags(); reported = false;
                closeDrawer(); showHud("切换画质 " + bl + "，重新连接…");
                startPlayback(false);
            }));
        }
        items.add(new PanelItem("播放模式：" + (Settings.playMode(this) == 1 ? "强制转码" : "直连优先"),
            "点切换并重新连接", false, false, () -> {
            int nv = Settings.playMode(this) == 1 ? 0 : 1;
            getSharedPreferences("musely", 0).edit().putInt("playMode", nv).apply();
            if (absPos() > 0) startTicks = absPos() * 10000;
            resetFailureFlags(); reported = false;
            closeDrawer(); startPlayback(false);
        }));
        showPanel("画质", items);
    }
    void showSleepPanel() {
        String[] labels = {"关", "播完本集", "30 分钟", "60 分钟"};
        List<PanelItem> items = new ArrayList<>();
        for (int i = 0; i < labels.length; i++) {
            final int v = i;
            items.add(new PanelItem(labels[i], "", i == Settings.sleepTimer(this), true, () -> {
                getSharedPreferences("musely", 0).edit().putInt("sleepTimer", v).apply();
                sleepDeadlineMs = v == 2 ? SystemClock.uptimeMillis() + 30 * 60 * 1000L
                    : v == 3 ? SystemClock.uptimeMillis() + 60 * 60 * 1000L : 0;
                showHud("睡眠定时 " + labels[v]); showSleepPanel();
            }));
        }
        showPanel("睡眠定时", items);
    }
    void showSkipPanel() {
        List<PanelItem> items = new ArrayList<>();
        int[] introVals = {0, 30, 60, 90, 120, 180};
        items.add(new PanelItem("跳过片头：" + (Settings.skipIntroSec(this) > 0
                ? Settings.skipIntroSec(this) + " 秒" : "关"),
            "点循环切换，播放开始自动跳", false, false, () -> {
            int cur = Settings.skipIntroSec(this), nv = 0;
            for (int i = 0; i < introVals.length; i++) if (introVals[i] == cur) nv = introVals[(i + 1) % introVals.length];
            getSharedPreferences("musely", 0).edit().putInt("skipIntroSec", nv).apply();
            showSkipPanel();
        }));
        int[] outroVals = {0, 15, 30, 60, 90};
        items.add(new PanelItem("跳过片尾：" + (Settings.skipOutroSec(this) > 0
                ? "提前 " + Settings.skipOutroSec(this) + " 秒" : "关"),
            "点循环切换，提前连播下一集", false, false, () -> {
            int cur = Settings.skipOutroSec(this), nv = 0;
            for (int i = 0; i < outroVals.length; i++) if (outroVals[i] == cur) nv = outroVals[(i + 1) % outroVals.length];
            getSharedPreferences("musely", 0).edit().putInt("skipOutroSec", nv).apply();
            showSkipPanel();
        }));
        showPanel("片头片尾", items);
    }
    void showDetailPanel() {
        List<PanelItem> items = new ArrayList<>();
        String series = item.optString("SeriesName");
        if (!series.isEmpty()) items.add(new PanelItem(series, "剧集", false, false, this::showDetailPanel));
        items.add(new PanelItem(item.optString("Name"),
            (item.optInt("ParentIndexNumber") > 0
                ? "S" + item.optInt("ParentIndexNumber") + "E" + item.optInt("IndexNumber") + " · " : "")
                + item.optString("ProductionYear")
                + (item.optLong("RunTimeTicks") > 0 ? " · " + Ui.runtime(item.optLong("RunTimeTicks")) : ""),
            false, false, this::showDetailPanel));
        String ratingText = Extras.ratingText(item.optDouble("CommunityRating", 0),
            item.optDouble("CriticRating", 0));
        if (!ratingText.isEmpty()) items.add(new PanelItem(ratingText,
            "来源为服务器元数据，未标注平台不冒充 IMDb/烂番茄", false, false, this::showDetailPanel));
        String dvText = dvHandlingText();
        if (!dvText.isEmpty()) items.add(new PanelItem(dvText,
            "P7 转 P8.1 需离线重封装，播放器实时只能播基础层；完整 DV 需原生解码设备",
            false, false, this::showDetailPanel));
        String ov = item.optString("Overview", "");
        if (!ov.isEmpty()) items.add(new PanelItem("简介", ov, false, false, this::showDetailPanel));
        JSONArray streams = Ui.arr(source, "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st == null) continue;
            String t = st.optString("Type");
            if (t.equals("Video") || t.equals("Audio") || t.equals("Subtitle"))
                items.add(new PanelItem(
                    (t.equals("Video") ? "视频" : t.equals("Audio") ? "音轨" : "字幕")
                        + " " + st.optString("DisplayTitle"),
                    st.optString("Codec").toUpperCase(Locale.US)
                        + (st.optLong("BitRate") > 0
                            ? " · " + String.format(Locale.US, "%.1f Mbps", st.optLong("BitRate") / 1e6) : ""),
                    false, false, this::showDetailPanel));
        }
        showPanel("影片详情", items);
    }
    void showKernelPanel() {
        List<PanelItem> items = new ArrayList<>();
        items.add(new PanelItem("EXO 内核", "ExoPlayer/Media3 · 硬解优先 · 预缓冲缓存",
            !useMpv, true, () -> switchKernel(0)));
        items.add(new PanelItem("MPV 内核",
            mpvAvailable() ? "libmpv · 格式兼容最强 · ASS/PGS 字幕原生渲染"
                : "本机 Android " + android.os.Build.VERSION.RELEASE + " 不支持（需 8.0+）",
            useMpv, true, () -> {
            if (!mpvAvailable()) { showHud("MPV 需要 Android 8.0+，本机不可用"); return; }
            switchKernel(1);
        }));
        items.add(new PanelItem("EXO 失败自动切 MPV：" + (Settings.exoFallbackMpv(this) ? "开" : "关"),
            "解码失败/黑屏/无转码时自动直连重试", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putBoolean("exoFallbackMpv", !Settings.exoFallbackMpv(this)).apply();
            showKernelPanel();
        }));
        showPanel("播放内核", items);
    }
    void switchKernel(int kernel) {
        if ((kernel == 1) == useMpv) { closeDrawer(); showOsd(false); return; }
        if (absPos() > 0) startTicks = absPos() * 10000;
        kernelOverride = kernel;
        resetFailureFlags();
        reported = false;
        closeDrawer();
        showHud("切换到 " + (kernel == 1 ? "MPV" : "EXO") + " 内核，保留进度重播…");
        if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
        else if (kernel == 1) buildPlayer(directStreamUrl(), currentSrc, false);
        else startPlayback(false);
    }
    void showDecodePanel() {
        String[] labels = {"自动", "仅硬解", "仅软解"};
        String[] subs = {"硬解优先，失败自动软解（推荐）", "只用硬件解码器，失败报错/切内核",
            "只用软件解码，兼容性强但耗电/可能卡"};
        List<PanelItem> items = new ArrayList<>();
        items.add(new PanelItem("当前实际：" + actualDecoderDesc(),
            kernelName() + " 内核", false, false, this::showDecodePanel));
        for (int i = 0; i < labels.length; i++) {
            final int v = i;
            items.add(new PanelItem(labels[i], subs[i], i == Settings.decodeMode(this), true,
                () -> switchDecodeMode(v)));
        }
        showPanel("解码模式", items);
    }
    void switchDecodeMode(int mode) {
        getSharedPreferences("musely", 0).edit().putInt("decodeMode", mode).apply();
        decodeOverride = -1;
        if (absPos() > 0) startTicks = absPos() * 10000;
        resetFailureFlags();
        reported = false;
        closeDrawer();
        String[] labels = {"自动", "仅硬解", "仅软解"};
        showHud("解码模式 " + labels[mode] + "，保留进度重播…");
        if (isLocal()) buildPlayer(currentUrl, currentSrc, currentIsTranscode);
        else if (useMpv) buildPlayer(directStreamUrl(), currentSrc, false);
        else startPlayback(false);
    }
    void showMorePanel() {
        // 播放更多面板也按 Cuvee 图顺序：播放→字幕→网络（同设置页），其余续排，无会员
        List<PanelItem> items = new ArrayList<>();
        // 音画校准置顶显眼（1.9.33）：当前生效值+来源一行看清，点进音频面板调
        items.add(new PanelItem("音画校准：当前 " + audioDelayMs + "ms · " + syncSourceLabel(),
            "声音慢了/快了点这里调（大步 100ms / 细步 25ms，实时生效）",
            false, false, this::showAudioPanel));
        android.content.SharedPreferences sp = getSharedPreferences("musely", 0);
        String[] contL = {"仅剧集", "全部", "关"};
        items.add(new PanelItem("连续播放", contL[Settings.autoNextMode(this)], false, false, () -> {
            int nv = (Settings.autoNextMode(this) + 1) % 3;
            sp.edit().putInt("autoNextMode", nv).putBoolean("autoNext", nv != 2).apply();
            showMorePanel();
        }));
        items.add(new PanelItem("播放速度", speedIdx == 2 ? "标准" : speeds[speedIdx] + "x",
            false, false, this::showSpeedPanel));
        items.add(new PanelItem("快进 / 快退", Settings.seekSec(this) + "s", false, false, () -> {
            int[] vals = {5, 10, 15, 30}; int idx = 2;
            for (int i = 0; i < vals.length; i++) if (vals[i] == Settings.seekSec(this)) idx = i;
            sp.edit().putInt("seekSec", vals[(idx + 1) % vals.length]).apply();
            showMorePanel();
        }));
        boolean skipOn = Settings.skipIntroSec(this) > 0 || Settings.skipOutroSec(this) > 0;
        items.add(new PanelItem("自动跳过片头片尾", skipOn ? "开" : "关", false, false, () -> {
            sp.edit().putInt("skipIntroSec", skipOn ? 0 : Math.max(90, Settings.skipIntroSec(this)))
                .putInt("skipOutroSec", skipOn ? 0 : Math.max(30, Settings.skipOutroSec(this))).apply();
            showMorePanel();
        }));
        items.add(new PanelItem("HDR 输出", Settings.hdrOutput(this) == 0 ? "SDR 映射" : "HDR 直通",
            false, false, () -> {
            sp.edit().putInt("hdrOutput", Settings.hdrOutput(this) == 0 ? 1 : 0).apply();
            if (useMpv && mpv != null) { // 运行时即改色彩目标，不等下次播放
                java.util.Map<String, String> co = new java.util.LinkedHashMap<>();
                applyMpvColorOpts(co);
                for (java.util.Map.Entry<String, String> e : co.entrySet())
                    mpv.setRuntime(e.getKey(), e.getValue());
                showHud("HDR 输出已生效：" + (Settings.hdrOutput(this) == 0 ? "SDR 映射" : "HDR 直通"));
            } else showHud("HDR 输出下次播放生效");
            showMorePanel();
        }));
        items.add(new PanelItem("音频直通", Settings.audioPassthrough(this) ? "开" : "关",
            false, false, () -> {
            sp.edit().putBoolean("audioPassthrough", !Settings.audioPassthrough(this)).apply();
            showHud("音频直通下次播放生效"); showMorePanel();
        }));
        String[] subLangV = {"und", "chi", "eng"}; String[] subLangL = {"自动", "中文", "英文"};
        int slIdx = 0;
        for (int i = 0; i < subLangV.length; i++) if (subLangV[i].equals(Settings.subLang(this))) slIdx = i;
        final int fSl = slIdx;
        items.add(new PanelItem("首选语言", subLangL[slIdx], false, false, () -> {
            sp.edit().putString("subLang", subLangV[(fSl + 1) % 3]).apply(); showMorePanel();
        }));
        String[] subSizeL = {"小", "默认", "大", "特大"};
        items.add(new PanelItem("文字大小", subSizeL[Math.max(0, Math.min(3, Settings.subSize(this)))],
            false, false, () -> {
            sp.edit().putInt("subSize", (Settings.subSize(this) + 1) % 4).apply();
            applySubtitleStyle(); showMorePanel();
        }));
        items.add(new PanelItem("文字颜色", Settings.subColor(this) == 1 ? "黄色" : "默认",
            false, false, () -> {
            sp.edit().putInt("subColor", Settings.subColor(this) == 1 ? 0 : 1).apply();
            applySubtitleStyle(); showMorePanel();
        }));
        items.add(new PanelItem("加粗文字", Settings.subFont(this) == 4 ? "开" : "关",
            false, false, () -> {
            sp.edit().putInt("subFont", Settings.subFont(this) == 4 ? 0 : 4).apply();
            applySubtitleStyle(); if (useMpv) applyMpvSubStyle(); showMorePanel();
        }));
        items.add(new PanelItem("\u2726 AI 字幕",
            Settings.aiTransUrl(this).isEmpty() ? "未配置" : "已配置", false, false, this::showSubPanel));
        items.add(new PanelItem("弹幕", Settings.danmakuOn(this)
                ? ("开" + (danmakuStatus.isEmpty() ? "" : " · " + danmakuStatus)) : "关",
            false, false, () -> {
            boolean nv = !Settings.danmakuOn(this);
            sp.edit().putBoolean("danmakuOn", nv).apply();
            if (danmakuView != null) danmakuView.setDanmakuEnabled(nv);
            if (nv && danmakuView != null && danmakuView.itemCount() == 0) startDanmakuAuto();
            if (!nv) { danmakuGen++; danmakuStatus = "已关"; }
            showMorePanel();
        }));
        items.add(new PanelItem("弹幕手动搜索", "自动匹配不对时手动选番剧/集",
            false, false, this::showDanmakuSearch));
        items.add(new PanelItem("显示实时网速", Settings.osdInfo(this) ? "开" : "关",
            false, false, () -> {
            sp.edit().putBoolean("osdInfo", !Settings.osdInfo(this)).apply(); showMorePanel();
        }));
        int[] cacheV = {512, 256, 1024, 2048, 0};
        String[] cacheL = {"自动", "256 MB", "1 GB", "2 GB", "关"};
        int cIdx = 0;
        for (int i = 0; i < cacheV.length; i++) if (cacheV[i] == Settings.cacheQuotaMb(this)) cIdx = i;
        final int fC = cIdx;
        items.add(new PanelItem("播放缓存", cacheL[cIdx], false, false, () -> {
            sp.edit().putInt("cacheQuotaMb", cacheV[(fC + 1) % cacheV.length]).apply();
            showHud("播放缓存下次播放生效"); showMorePanel();
        }));
        String[] proxyL = {"自动（SOCKS5 优先）", "HTTP", "SOCKS5", "不用代理", "跟随系统"};
        int pIdx = sp.contains("proxyType") ? Math.max(0, Math.min(4, sp.getInt("proxyType", 0)))
            : (sp.getString("socksProxy", "").isEmpty() && sp.getString("httpProxy", "").isEmpty() ? 4 : 0);
        final int fP = pIdx;
        items.add(new PanelItem("代理", proxyL[pIdx], false, false, () -> {
            sp.edit().putInt("proxyType", (fP + 1) % proxyL.length).apply();
            Api.applyProxyProps(this); showMorePanel();
        }));
        items.add(new PanelItem("选集", "本季剧集列表", false, false, this::showEpStrip));
        items.add(new PanelItem("上一集 / 下一集", "切换剧集", false, false, () -> {
            List<PanelItem> nav = new ArrayList<>();
            nav.add(new PanelItem("上一集", "", false, false, this::prevManual));
            nav.add(new PanelItem("下一集", "", false, false, this::nextManual));
            showPanel("剧集切换", nav);
        }));
        items.add(new PanelItem("播放内核", kernelName() + " · 点切换（保留进度）",
            false, false, this::showKernelPanel));
        String[] decodeL = {"自动", "仅硬解", "仅软解"};
        items.add(new PanelItem("解码模式",
            decodeL[Math.max(0, Math.min(2, Settings.decodeMode(this)))]
                + " · 当前 " + actualDecoderDesc(),
            false, false, this::showDecodePanel));
        String[] ratioL = {"适应", "填充", "拉伸", "按宽度", "按高度"};
        items.add(new PanelItem("画面比例", ratioL[Math.max(0, Math.min(4, Settings.resizeMode(this)))],
            false, false, this::showRatioPanel));
        items.add(new PanelItem("片头片尾秒数",
            "片头 " + (Settings.skipIntroSec(this) > 0 ? Settings.skipIntroSec(this) + "秒" : "关")
                + " · 片尾 " + (Settings.skipOutroSec(this) > 0 ? "提前" + Settings.skipOutroSec(this) + "秒" : "关"),
            false, false, this::showSkipPanel));
        JSONArray verSources = Ui.arr(item, "MediaSources");
        if (verSources.length() > 1)
            items.add(new PanelItem("播放版本", verSources.length() + " 个版本 · 点切换保留进度",
                false, false, this::showVersionPanel));
        items.add(new PanelItem("影片详情", item.optString("Name"), false, false, this::showDetailPanel));
        items.add(new PanelItem("画质",
            Settings.maxBitrate(this) == 0 ? "不限（直连优先）" : (Settings.maxBitrate(this) / 1000000) + " Mbps",
            false, false, this::showQualityPanel));
        String[] sleepL = {"关", "播完本集", "30 分钟", "60 分钟"};
        items.add(new PanelItem("睡眠定时", sleepL[Math.max(0, Math.min(3, Settings.sleepTimer(this)))],
            false, false, this::showSleepPanel));
        items.add(new PanelItem("播放信息：" + (infoOn ? "显示中" : "关"),
            "直连/转码、编码、缓冲等调试信息", false, false, () -> {
            infoOn = !infoOn;
            infoView.setVisibility(infoOn ? View.VISIBLE : View.GONE);
            if (infoOn) { infoView.bringToFront(); updateInfo(); }
            showMorePanel();
        }));
        JSONArray chapters = Ui.arr(item, "Chapters");
        if (chapters.length() > 0)
            items.add(new PanelItem("章节跳转", chapters.length() + " 个章节", false, false, () -> {
                List<PanelItem> chItems = new ArrayList<>();
                for (int i = 0; i < chapters.length(); i++) {
                    JSONObject ch = chapters.optJSONObject(i);
                    final long cpos = ch.optLong("StartPositionTicks") / 10000;
                    chItems.add(new PanelItem(ch.optString("Name", "第" + (i + 1) + "章"),
                        fmtShort(cpos), false, false, () -> {
                        seekAbs(cpos); closeDrawer(); showOsd(false);
                    }));
                }
                showPanel("章节", chItems);
            }));
        showPanel("更多", items);
    }
    void showSubStylePanel() {
        List<PanelItem> items = new ArrayList<>();
        String[] sizeL = {"小", "中", "大", "特大"};
        items.add(new PanelItem("字幕字号：" + sizeL[Math.max(0, Math.min(3, Settings.subSize(this)))],
            "点循环切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("subSize", (Settings.subSize(this) + 1) % 4).apply();
            applySubtitleStyle(); showSubStylePanel();
        }));
        String[] posL = {"低", "中", "高"};
        items.add(new PanelItem("字幕位置：" + posL[Math.max(0, Math.min(2, Settings.subBottom(this)))],
            "底部边距，点循环切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("subBottom", (Settings.subBottom(this) + 1) % 3).apply();
            applySubtitleStyle(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕颜色：" + (Settings.subColor(this) == 1 ? "黄色" : "白色"),
            "点切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("subColor", Settings.subColor(this) == 1 ? 0 : 1).apply();
            applySubtitleStyle(); showSubStylePanel();
        }));
        String[] fontL = {"默认", "无衬线", "衬线", "等宽", "粗体"};
        items.add(new PanelItem("字幕字体：" + fontL[Math.max(0, Math.min(4, Settings.subFont(this)))],
            "系统字体族，点循环切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("subFont", (Settings.subFont(this) + 1) % 5).apply();
            applySubtitleStyle(); applySub2Style(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕背景：" + (Settings.subBg(this) ? "开" : "关"), "半透明黑背景",
            false, false, () -> {
            getSharedPreferences("musely", 0).edit().putBoolean("subBg", !Settings.subBg(this)).apply();
            applySubtitleStyle(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕描边：" + (Settings.subOutline(this) ? "开" : "关"), "",
            false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putBoolean("subOutline", !Settings.subOutline(this)).apply();
            applySubtitleStyle(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕偏移 " + String.format(Locale.US, "%+.1f", subOffsetMs / 1000f) + " 秒",
            "点 +0.5 秒（长按菜单归零在下方）", false, false, () -> {
            subOffsetMs = Math.max(-30000, Math.min(30000, subOffsetMs + 500));
            saveSubOffset();
            lastShownCues = null; if (useMpv) applyMpvSubStyle(); renderCues(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕偏移 -0.5 秒", "", false, false, () -> {
            subOffsetMs = Math.max(-30000, Math.min(30000, subOffsetMs - 500));
            saveSubOffset();
            lastShownCues = null; if (useMpv) applyMpvSubStyle(); renderCues(); showSubStylePanel();
        }));
        items.add(new PanelItem("字幕偏移归零", "", false, false, () -> {
            subOffsetMs = 0;
            saveSubOffset();
            lastShownCues = null; if (useMpv) applyMpvSubStyle(); renderCues(); showSubStylePanel();
        }));
        items.add(new PanelItem("自动对齐字幕（语音检测）",
            extSubActive ? "分析前15分钟台词活动，一键校准外挂字幕偏移" : "需先加载外挂/在线字幕",
            false, false, () -> runVadAlign()));
        items.add(new PanelItem("字幕校准① 标记台词时刻", "听到台词时点", false, false, () -> {
            calibMarkMs = absPos();
            showHud("已标记 " + fmtShort(calibMarkMs) + "，字幕出现时点校准②");
            closeDrawer(); showOsd(false);
        }));
        items.add(new PanelItem("字幕校准② 字幕已出现，对齐", "", false, false, () -> {
            if (calibMarkMs < 0) { showHud("先点校准①标记台词时刻"); return; }
            long cueMs = -1;
            if (extSubActive) {
                long eff = absPos() - subOffsetMs;
                synchronized (extSubTimes) {
                    for (int i = 0; i < extSubTimes.size(); i++) {
                        if (extSubTimes.get(i)[0] <= eff) cueMs = extSubTimes.get(i)[0]; else break;
                    }
                }
            } else synchronized (cueBuffer) {
                long effUs = (curPos() - subOffsetMs) * 1000L;
                for (CueEntry e : cueBuffer) { if (e.timeUs <= effUs) cueMs = e.timeUs / 1000; else break; }
                if (cueMs >= 0 && currentIsTranscode) cueMs += transcodeOffsetTicks / 10000;
            }
            if (cueMs < 0) { showHud(useMpv && !extSubActive
                ? "MPV 内嵌字幕无法校准，先加载在线/外挂字幕" : "还没捕捉到字幕，先播一会儿再校准"); return; }
            subOffsetMs = Math.max(-30000, Math.min(30000, calibMarkMs - cueMs));
            saveSubOffset();
            calibMarkMs = -1; lastShownCues = null; renderCues();
            showHud("校准完成，偏移 " + String.format(Locale.US, "%+.1f", subOffsetMs / 1000f) + " 秒");
            showSubStylePanel();
        }));
        items.add(new PanelItem("副字幕（双字幕）：" + (Settings.sub2On(this) ? "开" : "关"),
            textSubs().isEmpty() ? "本片无文本字幕轨（图形字幕不支持副轨）" : "文本字幕轨（外挂/内嵌）渲染在主字幕上方",
            false, false, () -> {
            getSharedPreferences("musely", 0).edit().putBoolean("sub2On", !Settings.sub2On(this)).apply();
            loadSecondarySub(); showSubStylePanel();
        }));
        for (JSONObject es : textSubs()) {
            final int eidx = es.optInt("Index");
            items.add(new PanelItem("副字幕轨 " + es.optString("DisplayTitle", "字幕" + eidx), "",
                Settings.sub2On(this) && eidx == sub2StreamIndex, true, () -> {
                getSharedPreferences("musely", 0).edit().putBoolean("sub2On", true)
                    .putInt("sub2StreamIndex", eidx).apply();
                loadSecondarySub(); showSubStylePanel();
            }));
        }
        items.add(new PanelItem("副字幕字号：" + sizeL[Math.max(0, Math.min(3, Settings.sub2Size(this)))],
            "点循环切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("sub2Size", (Settings.sub2Size(this) + 1) % 4).apply();
            applySub2Style(); showSubStylePanel();
        }));
        String[] s2colL = {"白色", "黄色", "青色"};
        items.add(new PanelItem("副字幕颜色：" + s2colL[Math.max(0, Math.min(2, Settings.sub2Color(this)))],
            "点循环切换", false, false, () -> {
            getSharedPreferences("musely", 0).edit()
                .putInt("sub2Color", (Settings.sub2Color(this) + 1) % 3).apply();
            applySub2Style(); showSubStylePanel();
        }));
        showPanel("字幕样式", items);
    }
    // AI 翻译：翻译已有文本字幕（已加载外挂/副字幕，或直接抽取内嵌/外挂文本轨）
    volatile boolean aiTransRunning = false;
    void aiTranslateSubs() {
        String url = Settings.aiTransUrl(this).trim();
        if (url.isEmpty()) {
            showHud("AI 翻译已停用：设置 → 字幕可恢复免费源默认");
            return;
        }
        if (aiTransRunning) { showHud("AI 翻译进行中，请稍候"); return; }
        List<String> src = null; List<long[]> srcTimes = null; boolean toExt = true;
        synchronized (extSubTimes) {
            if (extSubActive && !extSubTexts.isEmpty()) {
                src = new ArrayList<>(extSubTexts); srcTimes = new ArrayList<>(extSubTimes);
            }
        }
        if (src == null) synchronized (sub2Times) {
            if (!sub2Texts.isEmpty()) {
                src = new ArrayList<>(sub2Texts); srcTimes = new ArrayList<>(sub2Times); toExt = false;
            }
        }
        closeDrawer();
        if (src != null) { startAiTranslate(src, srcTimes, toExt, url); return; }
        // 未预加载外挂文本：直接从服务器抽取文本轨（内嵌/外挂均可），不用先手动加载
        List<JSONObject> cand = isLocal() ? new ArrayList<>() : textSubs();
        if (cand.isEmpty()) {
            showHud("本片没有可翻译的文本字幕轨（图形字幕不支持）；AI 只能翻译已有字幕，不能凭空生成");
            return;
        }
        JSONObject pick = null;
        for (JSONObject s : cand) if (s.optInt("Index") == wantSubIdx) pick = s;
        if (pick == null) for (JSONObject s : cand) if (s.optBoolean("IsDefault")) { pick = s; break; }
        if (pick == null) pick = cand.get(0);
        // 已是中文轨且有其他语言轨时优先翻其他轨；只有中文轨则明说
        if (isChineseLang(pick)) {
            JSONObject other = null;
            for (JSONObject s : cand) if (!isChineseLang(s)) { other = s; break; }
            if (other == null) { showHud("当前字幕已是中文，无需 AI 翻译"); return; }
            pick = other;
        }
        final int idx = pick.optInt("Index");
        final String pickCodec = pick.optString("Codec");
        final String forItem = itemId; final int gen = playGen;
        aiTransRunning = true;
        showHud("正在读取字幕轨，准备 AI 翻译…");
        new Thread(() -> {
            try {
                String subUrl = Api.server + "/Videos/" + forItem + "/" + msId
                    + "/Subtitles/" + idx + "/Stream." + SubtitleLogic.streamExt(pickCodec) + "?api_key=" + Api.token;
                java.net.HttpURLConnection conn = Api.openConn(subUrl);
                conn.setConnectTimeout(10000); conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", Api.UA);
                if (conn.getResponseCode() / 100 != 2)
                    throw new Exception("字幕轨读取失败 HTTP " + conn.getResponseCode());
                String txt;
                try (java.io.InputStream in = conn.getInputStream()) {
                    byte[] raw = readAllBytes(in);
                    if (raw.length > 8 * 1024 * 1024) throw new Exception("字幕轨过大");
                    txt = new String(raw, "UTF-8");
                    if (txt.contains("�")) txt = new String(raw, "GBK");
                }
                List<long[]> times = new ArrayList<>(); List<String> texts = new ArrayList<>();
                parseSubText(txt, times, texts);
                if (texts.isEmpty()) throw new Exception("字幕轨无文本内容");
                final String subTxt = txt;
                Ui.main(() -> {
                    aiTransRunning = false;
                    if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                    applyDownloadedSub(subTxt, false); // 先加载原文，翻译失败也保留原文
                    startAiTranslate(texts, times, true, url);
                });
            } catch (Exception e) {
                Ui.main(() -> {
                    aiTransRunning = false;
                    if (!activityDestroyed && gen == playGen && forItem.equals(itemId))
                        showHud("AI 翻译准备失败，已保留原字幕：" + safeAiErr(e));
                });
            }
        }).start();
    }
    static boolean isChineseLang(JSONObject s) {
        String l = (s.optString("Language") + " " + s.optString("DisplayTitle")).toLowerCase(Locale.US);
        return l.contains("chi") || l.contains("zho") || l.contains("中文") || l.contains("简体") || l.contains("繁体");
    }
    static String safeAiErr(Exception e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) m = e.getClass().getSimpleName();
        return m.length() > 80 ? m.substring(0, 80) : m;
    }
    void startAiTranslate(List<String> src, List<long[]> srcTimes, boolean toExt, String url) {
        if (aiTransRunning) { showHud("AI 翻译进行中，请稍候"); return; }
        String aiCacheSuffix = "-ai-" + Extras.contentHash(src);
        String cachedAi = readSubCache(aiCacheSuffix);
        if (cachedAi != null) {
            List<long[]> ct = new ArrayList<>(); List<String> cx = new ArrayList<>();
            parseSubText(cachedAi, ct, cx);
            if (cx.size() == src.size()) {
                applyAiResult(cx, toExt);
                showHud("已加载缓存的 AI 翻译字幕（未重复翻译）");
                return;
            }
        }
        final String forItem = itemId; final int gen = playGen;
        aiTransRunning = true;
        showHud("AI 翻译中… 0/" + src.size() + "（免费源较慢，可继续观看）");
        new Thread(() -> {
            try {
                String endpoint = url.trim();
                if (!endpoint.contains("/chat/completions")) {
                    while (endpoint.endsWith("/")) endpoint = endpoint.substring(0, endpoint.length() - 1);
                    endpoint += endpoint.endsWith("/v1") ? "/chat/completions" : "/v1/chat/completions";
                }
                List<String> out = new ArrayList<>(src);
                int chunk = 25, translated = 0;
                for (int start = 0; start < src.size(); start += chunk) {
                    if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                    int end = Math.min(src.size(), start + chunk);
                    StringBuilder numbered = new StringBuilder();
                    for (int i = start; i < end; i++)
                        numbered.append(i - start + 1).append(". ")
                            .append(src.get(i).replace("\n", " ")).append("\n");
                    JSONObject body = new JSONObject()
                        .put("model", Settings.aiTransModel(this))
                        .put("temperature", 0.2)
                        .put("messages", new JSONArray()
                            .put(new JSONObject().put("role", "system").put("content",
                                "你是字幕翻译。把用户给的编号字幕逐行翻译成简体中文，保持编号和行数一一对应，只输出编号译文，不要解释。"))
                            .put(new JSONObject().put("role", "user").put("content", numbered.toString())));
                    String txt = null;
                    for (int attempt = 0; attempt < 3 && txt == null; attempt++) {
                        try {
                            java.net.HttpURLConnection c = Api.openConn(endpoint);
                            c.setRequestMethod("POST"); c.setDoOutput(true);
                            c.setConnectTimeout(15000); c.setReadTimeout(90000);
                            c.setRequestProperty("Content-Type", "application/json");
                            c.setRequestProperty("User-Agent", Api.UA);
                            String key = Settings.aiTransKey(this);
                            if (!key.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + key);
                            try (java.io.OutputStream os = c.getOutputStream()) {
                                os.write(body.toString().getBytes("UTF-8"));
                            }
                            int code = c.getResponseCode();
                            java.io.InputStream in = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
                            String resp = in == null ? "" : new String(readAllBytes(in), "UTF-8");
                            if (code >= 200 && code < 300) txt = resp;
                            else if (code == 401 || code == 403)
                                throw new Exception("翻译接口拒绝（HTTP " + code + "，检查 API Key）");
                            else if ((code == 429 || code >= 500) && attempt < 2)
                                Thread.sleep(3000L * (attempt + 1));
                            else throw new Exception("翻译接口 HTTP " + code);
                        } catch (java.io.IOException ioe) {
                            if (attempt >= 2) throw new Exception("翻译接口连接失败（超时/网络）");
                            Thread.sleep(3000L * (attempt + 1));
                        }
                    }
                    JSONObject msg = new JSONObject(txt).optJSONArray("choices") == null ? null
                        : new JSONObject(txt).optJSONArray("choices").optJSONObject(0) == null ? null
                        : new JSONObject(txt).optJSONArray("choices").optJSONObject(0).optJSONObject("message");
                    String content = msg == null ? "" : msg.optString("content");
                    if (content.isEmpty() && msg != null) content = msg.optString("reasoning_content");
                    int applied = Extras.applyAiNumbered(content, out, start, end);
                    translated += applied; // 解析不到的行保留原文，不丢字幕
                    final int done = end;
                    Ui.main(() -> {
                        if (!activityDestroyed && gen == playGen && forItem.equals(itemId))
                            showHud("AI 翻译中… " + done + "/" + src.size()
                                + "（" + (done * 100 / Math.max(1, src.size())) + "%）");
                    });
                }
                if (translated == 0) throw new Exception("翻译接口无有效译文");
                String aiSrt = Extras.srtText(srcTimes, out);
                saveSubCache(aiCacheSuffix, aiSrt);
                saveSubCache("-ai", aiSrt);
                final int tr = translated;
                Ui.main(() -> {
                    if (activityDestroyed || gen != playGen || !forItem.equals(itemId)) return;
                    applyAiResult(out, toExt);
                    showHud("AI 翻译完成（" + tr + "/" + src.size() + " 条），已加载中文"
                        + (toExt ? "主" : "副") + "字幕");
                });
            } catch (Exception e) {
                Ui.main(() -> {
                    if (!activityDestroyed && gen == playGen && forItem.equals(itemId))
                        showHud("AI 翻译失败，已保留原字幕：" + safeAiErr(e));
                });
            } finally {
                aiTransRunning = false;
            }
        }).start();
    }
    void applyAiResult(List<String> out, boolean toExt) {
        if (toExt) synchronized (extSubTimes) {
            extSubTexts.clear(); extSubTexts.addAll(out);
        } else synchronized (sub2Times) {
            sub2Texts.clear(); sub2Texts.addAll(out);
        }
        lastShownCues = null; renderCues(); renderSub2();
    }
    static byte[] readAllBytes(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toByteArray();
    }

    static int drawerCat(String label) {
        if (label.startsWith("字幕") || label.startsWith("副字幕") || label.startsWith("关闭字幕")
            || label.startsWith("开启字幕") || label.startsWith("外挂字幕")) return 0;
        if (label.startsWith("音轨") || label.startsWith("声道") || label.startsWith("音频")) return 1;
        if (label.startsWith("画质") || label.startsWith("播放模式")) return 2;
        if (label.startsWith("倍速")) return 3;
        return 4;
    }
    void showDrawer(List<String> labels, List<Runnable> actions) {
        closeDrawer();
        String[] tabs = {"字幕", "音频", "画质", "播放", "更多"};
        LinearLayout outer = Ui.col(this);
        outer.setBackground(Ui.round(0xE6121218, 28, this));
        outer.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24));
        outer.addView(Ui.text(this, "播放设置", 24, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 14)));
        LinearLayout tabRow = Ui.row(this);
        List<Button> tabBtns = new ArrayList<>();
        for (int i = 0; i < tabs.length; i++) {
            final int ti = i;
            Button tb = Ui.button(this, tabs[i]);
            tb.setOnClickListener(v -> { drawerTab = ti; showDrawer(labels, actions); });
            tabBtns.add(tb);
            tabRow.addView(tb, Ui.lpm(0, -2, 0, 0, Ui.dp(this, 8), 0));
            ((LinearLayout.LayoutParams) tb.getLayoutParams()).weight = 1;
        }
        outer.addView(tabRow, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 14)));
        ScrollView sv = new Ui.AnchoredScrollView(this);
        LinearLayout col = Ui.col(this);
        List<Button> drawerBtns = new ArrayList<>();
        boolean any = false;
        for (int i = 0; i < labels.size(); i++) {
            if (drawerCat(labels.get(i)) != drawerTab) continue;
            any = true;
            final int idx = i;
            Button b = Ui.button(this, labels.get(i));
            b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            b.setOnClickListener(v -> { actions.get(idx).run(); if (drawerView != null) showTrackMenu(); });
            drawerBtns.add(b);
            col.addView(b, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 8)));
        }
        if (!any) col.addView(Ui.text(this, "本类暂无选项", 16, Ui.SUB, false));
        Button close = Ui.button(this, "关闭");
        close.setOnClickListener(v -> closeDrawer());
        drawerBtns.add(close);
        for (int i = 0; i < tabBtns.size(); i++) {
            Button tb = tabBtns.get(i);
            if (tb.getId() == View.NO_ID) tb.setId(View.generateViewId());
            tb.setNextFocusLeftId(i > 0 ? tabBtns.get(i - 1).getId() : tb.getId());
            tb.setNextFocusRightId(i < tabBtns.size() - 1 ? tabBtns.get(i + 1).getId() : tb.getId());
            tb.setNextFocusUpId(tb.getId());
            if (!drawerBtns.isEmpty()) {
                if (drawerBtns.get(0).getId() == View.NO_ID)
                    drawerBtns.get(0).setId(View.generateViewId());
                tb.setNextFocusDownId(drawerBtns.get(0).getId());
            }
        }
        for (int i = 0; i < drawerBtns.size(); i++) {
            Button b = drawerBtns.get(i);
            if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
            b.setNextFocusUpId(i > 0 ? drawerBtns.get(i - 1).getId()
                : tabBtns.get(Math.max(0, Math.min(4, drawerTab))).getId());
            b.setNextFocusDownId(i < drawerBtns.size() - 1 ? drawerBtns.get(i + 1).getId() : b.getId());
            b.setNextFocusLeftId(b.getId()); b.setNextFocusRightId(b.getId());
        }
        col.addView(close, Ui.lpm(-1, -2, 0, Ui.dp(this, 10), 0, 0));
        sv.addView(col);
        outer.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        int w = Math.min(Ui.dp(this, 520),
            (int) (getResources().getDisplayMetrics().widthPixels * 0.46f));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -1, Gravity.RIGHT);
        lp.rightMargin = Ui.dp(this, Ui.safeX(this)); lp.topMargin = Ui.dp(this, Ui.safeY(this));
        lp.bottomMargin = Ui.dp(this, Ui.safeY(this));
        Ui.noClip(outer);
        drawerView = outer;
        rootView.addView(outer, lp);
        if (Ui.animEnabled(this)) { // 面板右侧滑入
            outer.setTranslationX(Ui.dp(this, 60)); outer.setAlpha(0f);
            outer.animate().translationX(0f).alpha(1f).setDuration(220)
                .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
        }
        tabBtns.get(Math.max(0, Math.min(4, drawerTab))).requestFocus();
    }
    // ---------- 字幕缓存回读：已下载/已翻译同集重播直接复用，不重复请求/翻译 ----------
    java.io.File subCacheFile(String suffix) {
        return new java.io.File(new java.io.File(getFilesDir(), "subtitles"),
            itemId.replaceAll("[^A-Za-z0-9_-]", "_") + suffix + ".srt");
    }
    void saveSubCache(String suffix, String txt) {
        try {
            java.io.File f = subCacheFile(suffix);
            f.getParentFile().mkdirs();
            try (java.io.FileOutputStream fo = new java.io.FileOutputStream(f)) {
                fo.write(txt.getBytes("UTF-8"));
            }
        } catch (Exception ignored) {}
    }
    String readSubCache(String suffix) {
        try {
            java.io.File f = subCacheFile(suffix);
            if (!f.exists() || f.length() == 0 || f.length() > 8 * 1024 * 1024) return null;
            return new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
        } catch (Exception e) { return null; }
    }
    void loadCachedSubs() {
        if (isLocal() || itemId == null || itemId.isEmpty()) return;
        // 详情页显式选轨/关字幕优先于缓存；用户此前在本集明确关掉外挂字幕也不强塞
        if (wantSubIdx != -2) return;
        // 服务器已有文本字幕轨（外挂 ASS 等）时缓存字幕不自动覆盖：缓存可能是
        // 别的版本/AI 译文，台词对不上；AI 缓存用户点 AI 翻译仍可命中复用
        if (!SubtitleLogic.shouldAutoLoadCachedSub(!textSubs().isEmpty())) return;
        if (getSharedPreferences("musely", 0).getBoolean("extSubOff:" + itemId, false)) return;
        if (extSubActive) return; // 已加载（重试链不重复读盘覆盖）
        final String forItem = itemId;
        new Thread(() -> {
            // AI 译文缓存优先于原字幕缓存（用户翻译过就是想看中文）；
            // 有原字幕缓存时按其内容哈希找对应译文，换过字幕不串旧译文
            String orig = readSubCache("");
            String ai = null;
            if (orig != null) {
                List<long[]> t0 = new ArrayList<>(); List<String> x0 = new ArrayList<>();
                parseSubText(orig, t0, x0);
                if (!x0.isEmpty()) ai = readSubCache("-ai-" + Extras.contentHash(x0));
            }
            if (ai == null && orig == null) ai = readSubCache("-ai");
            String main = ai != null ? ai : orig;
            if (main != null) { // 时间轴远超片长=别的版本缓存，弃用防台词错位
                List<long[]> mt = new ArrayList<>(); List<String> mx = new ArrayList<>();
                parseSubText(main, mt, mx);
                long durMs = item == null ? 0 : item.optLong("RunTimeTicks") / 10000;
                long lastEnd = mt.isEmpty() ? 0 : mt.get(mt.size() - 1)[1];
                if (mx.isEmpty() || !SubtitleLogic.cacheSpanFits(lastEnd, durMs)) main = null;
            }
            String sub2 = readSubCache("-sub2");
            final String mainSub = main;
            final boolean aiUsed = ai != null && mainSub != null;
            Ui.main(() -> {
                if (activityDestroyed || !forItem.equals(itemId) || extSubActive) return;
                if (mainSub != null && Settings.subOn(this)) {
                    applyDownloadedSub(mainSub, false);
                    if (extSubActive) showHud(aiUsed
                        ? "已加载缓存的 AI 翻译字幕（未重复翻译）" : "已加载缓存的外挂字幕");
                }
                if (sub2 != null && Settings.sub2On(this)) {
                    applyDownloadedSub(sub2, true);
                    sub2LoadedFor = "cache:" + itemId;
                }
            });
        }).start();
    }
    void markExtSubOff() { // 用户明确关字幕/改选内嵌轨：本集不再自动回读缓存
        if (!isLocal() && itemId != null && !itemId.isEmpty())
            getSharedPreferences("musely", 0).edit().putBoolean("extSubOff:" + itemId, true).apply();
    }
    void clearExtSubOff() {
        if (itemId != null && !itemId.isEmpty())
            getSharedPreferences("musely", 0).edit().remove("extSubOff:" + itemId).apply();
    }

    void applyDownloadedSub(String txt, boolean asSecondary) {
        List<long[]> times = new ArrayList<>(); List<String> texts = new ArrayList<>();
        parseSubText(txt, times, texts);
        if (times.isEmpty()) { showHud("字幕解析失败"); return; }
        if (asSecondary) {
            synchronized (sub2Times) {
                sub2Times.clear(); sub2Texts.clear();
                sub2Times.addAll(times); sub2Texts.addAll(texts);
            }
            getSharedPreferences("musely", 0).edit().putBoolean("sub2On", true).apply();
        } else {
            synchronized (extSubTimes) {
                extSubTimes.clear(); extSubTexts.clear();
                extSubTimes.addAll(times); extSubTexts.addAll(texts);
            }
            extSubActive = true; lastShownCues = null; lastExtText = null;
            synchronized (cueBuffer) { cueBuffer.clear(); }
            // 关掉内嵌文本轨避免双行
            if (useMpv && mpv != null) mpv.setSid(-1);
            else try { selector.setParameters(selector.buildUponParameters()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)); } catch (Exception ignored) {}
        }
    }
    void parseSubText(String txt, List<long[]> times, List<String> texts) {
        if (txt.contains("Dialogue:") && txt.contains("[Events]")) {
            // ASS/SSA
            for (String line : txt.replace("\r", "").split("\n")) {
                if (!line.startsWith("Dialogue:")) continue;
                String[] parts = line.substring(9).split(",", 10);
                if (parts.length < 10) continue;
                long start = parseAssTime(parts[1].trim()), end = parseAssTime(parts[2].trim());
                String text = parts[9].replaceAll("\\{[^}]*\\}", "")
                    .replace("\\N", "\n").replace("\\n", "\n").trim();
                if (start >= 0 && !text.isEmpty()) { times.add(new long[]{start, end}); texts.add(text); }
            }
            return;
        }
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
            "(\\d+):(\\d+):(\\d+)[,.](\\d+)\\s*-->\\s*(\\d+):(\\d+):(\\d+)[,.](\\d+)");
        for (String block : txt.replace("\r", "").split("\n\n+")) {
            String[] lines = block.split("\n");
            for (int i = 0; i < lines.length; i++) {
                java.util.regex.Matcher m = p.matcher(lines[i]);
                if (m.find()) {
                    long start = (Long.parseLong(m.group(1)) * 3600 + Long.parseLong(m.group(2)) * 60
                        + Long.parseLong(m.group(3))) * 1000 + fracMs(m.group(4));
                    long end = (Long.parseLong(m.group(5)) * 3600 + Long.parseLong(m.group(6)) * 60
                        + Long.parseLong(m.group(7))) * 1000 + fracMs(m.group(8));
                    StringBuilder sb = new StringBuilder();
                    for (int k = i + 1; k < lines.length; k++) {
                        if (sb.length() > 0) sb.append("\n");
                        sb.append(lines[k].replaceAll("<[^>]+>", "").trim());
                    }
                    if (sb.length() > 0) { times.add(new long[]{start, end}); texts.add(sb.toString()); }
                    break;
                }
            }
        }
    }
    long parseAssTime(String t) {
        try {
            String[] a = t.split("[:.]");
            return ((Long.parseLong(a[0]) * 3600 + Long.parseLong(a[1]) * 60
                + Long.parseLong(a[2])) * 1000 + fracMs(a[3]));
        } catch (Exception e) { return -1; }
    }
    void closeDrawer() {
        if (drawerView != null && rootView != null) rootView.removeView(drawerView);
        drawerView = null;
    }
    protected void onPause() {
        super.onPause();
        isForeground = false;
        releasePlaybackLocks();
        // 按播放意图判断：缓冲中 isPlaying=false 也要暂停，防退后台继续出声
        wasPlayingBeforePause = hasPlayer() && (useMpv ? (mpv != null && mpv.wantPlay())
            : (player != null && player.getPlayWhenReady()));
        if (hasPlayer()) { curPause(); if (wasPlayingBeforePause) reportProgress(); }
    }
    protected void onResume() {
        super.onResume();
        isForeground = true;
        acquirePlaybackLocks();
        applyImmersive();
        if (wasPlayingBeforePause && hasPlayer() && !activityDestroyed) {
            wasPlayingBeforePause = false;
            curPlay();
            mpvLastAdvanceUptime = SystemClock.uptimeMillis();
            showOsd(false);
        }
    }
    // 退出时把当前条目回传 Main 决定落点（连播切集后是新集），并同步持久化记录，
    // 进程在播放中被杀时 Main 重建也能按记录落回详情。所有 finish 路径统一走这里。
    boolean returnSaved = false;
    void saveReturnState() {
        try {
            Intent d = new Intent();
            d.putExtra("curId", itemId == null ? "" : itemId);
            d.putExtra("curType", item == null ? "" : item.optString("Type"));
            d.putExtra("curSeriesId", item == null ? "" : item.optString("SeriesId"));
            setResult(RESULT_OK, d);
            SharedPreferences p = getSharedPreferences("musely", 0);
            String raw = p.getString("pendingReturn", "");
            if (!raw.isEmpty()) {
                JSONObject r = new JSONObject(raw);
                r.put("curId", itemId == null ? "" : itemId);
                r.put("curType", item == null ? "" : item.optString("Type"));
                r.put("curSeriesId", item == null ? "" : item.optString("SeriesId"));
                p.edit().putString("pendingReturn", r.toString()).apply();
            }
        } catch (Exception ignored) {}
    }
    public void finish() {
        if (!returnSaved) { returnSaved = true; saveReturnState(); }
        super.finish();
    }
    // ================= 弹幕（1.9.27，弹弹play 兼容 API） =================
    void addDanmakuView(FrameLayout root) {
        danmakuView = new DanmakuView(this);
        danmakuView.setClock(new DanmakuView.Clock() {
            public long positionMs() { return absPos(); }
            public boolean playing() { return hasPlayer() && curPlaying(); }
            public float speed() { return speeds[speedIdx]; }
        });
        root.addView(danmakuView, new FrameLayout.LayoutParams(-1, -1));
        applyDanmakuConfig();
        danmakuView.setDanmakuEnabled(Settings.danmakuOn(this));
    }
    void applyDanmakuConfig() {
        if (danmakuView == null) return;
        float density = getResources().getDisplayMetrics().density;
        danmakuView.configure(
            DanmakuLogic.opacityAlpha(Settings.danmakuOpacity(this)),
            DanmakuLogic.fontSp(Settings.danmakuSize(this)) * density,
            DanmakuLogic.areaFraction(Settings.danmakuArea(this)),
            DanmakuLogic.speedFactor(Settings.danmakuSpeed(this)));
    }
    String danmakuTitle() {
        if (item == null) return "";
        String series = item.optString("SeriesName");
        return series.isEmpty() ? item.optString("Name") : series;
    }
    /** 自动匹配：候选 fileName 逐个试，命中拉弹幕；全程后台、失败静默。 */
    void startDanmakuAuto() {
        if (danmakuView == null || isLocal() || item == null) return;
        if (!Settings.danmakuOn(this)) { danmakuStatus = "已关"; return; }
        String base = Settings.danmakuApi(this);
        if (base.isEmpty()) { danmakuStatus = "未配置 API"; return; }
        final int gen = ++danmakuGen;
        final String forItem = itemId;
        danmakuForItem = forItem;
        danmakuView.clearItems();
        danmakuStatus = "匹配中…";
        String path = source == null ? "" : source.optString("Path");
        if (path.isEmpty() && currentSrc != null) path = currentSrc.optString("Path");
        final java.util.List<String> candidates = DanmakuLogic.matchCandidates(
            danmakuTitle(), item.optInt("ParentIndexNumber"), item.optInt("IndexNumber"),
            item.optInt("ProductionYear"), path);
        final int cap = DanmakuLogic.densityCap(Settings.danmakuDensity(this));
        new Thread(() -> {
            try {
                DanmakuApi.Match m = null;
                for (String cand : candidates) {
                    if (gen != danmakuGen || activityDestroyed) return;
                    try { m = DanmakuApi.match(base, cand); } catch (Exception ignored) {}
                    if (m != null) break;
                }
                if (m == null) {
                    Ui.main(() -> { if (gen == danmakuGen && !activityDestroyed)
                        danmakuStatus = "未匹配（更多→弹幕手动搜索）"; });
                    return;
                }
                loadDanmakuEpisode(base, m.episodeId,
                    m.animeTitle + " " + m.episodeTitle, gen, forItem, cap);
            } catch (Throwable ignored) {
                Ui.main(() -> { if (gen == danmakuGen && !activityDestroyed)
                    danmakuStatus = "加载失败（静默）"; });
            }
        }).start();
    }
    void loadDanmakuEpisode(String base, long episodeId, String label,
                            int gen, String forItem, int cap) {
        try {
            java.util.List<DanmakuLogic.Item> list =
                DanmakuApi.comments(base, episodeId, cap);
            Ui.main(() -> {
                if (gen != danmakuGen || activityDestroyed || !forItem.equals(itemId)) return;
                applyDanmakuConfig();
                danmakuView.setItems(list);
                danmakuView.setDanmakuEnabled(Settings.danmakuOn(this));
                danmakuStatus = list.isEmpty() ? "本集暂无弹幕"
                    : "已加载 " + list.size() + " 条 · " + label;
                if (!list.isEmpty()) showHud("弹幕已加载 " + list.size() + " 条");
            });
        } catch (Throwable t) {
            Ui.main(() -> { if (gen == danmakuGen && !activityDestroyed)
                danmakuStatus = "加载失败（静默）"; });
        }
    }
    /** 手动搜索：输关键词 → 选番剧 → 选集 → 拉弹幕（遥控器焦点可达）。 */
    void showDanmakuSearch() {
        String base = Settings.danmakuApi(this);
        if (base.isEmpty()) { showHud("先在设置→弹幕填 API 地址"); return; }
        android.widget.EditText et = Ui.input(this, "弹幕搜索关键词", false);
        et.setText(danmakuTitle());
        et.setSelection(et.getText().length());
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("弹幕手动搜索").setView(et)
            .setPositiveButton("搜索", (d, w) -> {
                String kw = et.getText().toString().trim();
                if (kw.isEmpty()) return;
                showHud("弹幕搜索中…");
                final int gen = ++danmakuGen;
                new Thread(() -> {
                    try {
                        java.util.List<DanmakuApi.Anime> animes =
                            DanmakuApi.searchAnime(base, kw);
                        Ui.main(() -> {
                            if (activityDestroyed || gen != danmakuGen) return;
                            if (animes.isEmpty()) { showHud("没搜到，换个关键词"); return; }
                            List<PanelItem> items = new ArrayList<>();
                            for (DanmakuApi.Anime a : animes) {
                                items.add(new PanelItem(a.title,
                                    a.type + (a.episodeCount > 0 ? " · " + a.episodeCount + " 集" : ""),
                                    false, false, () -> showDanmakuEpisodes(base, a)));
                            }
                            showPanel("选择番剧", items);
                        });
                    } catch (Throwable t) {
                        Ui.main(() -> { if (!activityDestroyed) showHud("弹幕搜索失败，检查 API 地址"); });
                    }
                }).start();
            })
            .setNegativeButton("取消", null).show();
        et.requestFocus();
    }
    void showDanmakuEpisodes(String base, DanmakuApi.Anime anime) {
        showHud("加载集列表…");
        final int gen = danmakuGen;
        final String forItem = itemId;
        new Thread(() -> {
            try {
                java.util.List<DanmakuApi.Episode> eps =
                    DanmakuApi.episodes(base, anime.animeId);
                Ui.main(() -> {
                    if (activityDestroyed || gen != danmakuGen) return;
                    if (eps.isEmpty()) { showHud("该番剧无集列表"); return; }
                    List<PanelItem> items = new ArrayList<>();
                    int wantEp = item == null ? 0 : item.optInt("IndexNumber");
                    for (DanmakuApi.Episode e : eps) {
                        boolean cur = wantEp > 0 && String.valueOf(wantEp).equals(e.number);
                        items.add(new PanelItem(
                            (e.number.isEmpty() ? "" : "第" + e.number + "集 ") + e.title,
                            cur ? "当前集" : "", cur, false, () -> {
                            closeDrawer(); showOsd(false);
                            // 手动选集即视为要看弹幕：自动打开开关
                            getSharedPreferences("musely", 0).edit()
                                .putBoolean("danmakuOn", true).apply();
                            if (danmakuView != null) danmakuView.setDanmakuEnabled(true);
                            danmakuStatus = "加载中…";
                            int cap = DanmakuLogic.densityCap(Settings.danmakuDensity(this));
                            new Thread(() -> loadDanmakuEpisode(base, e.episodeId,
                                anime.title + " " + e.title, gen, forItem, cap)).start();
                        }));
                    }
                    showPanel(anime.title, items);
                });
            } catch (Throwable t) {
                Ui.main(() -> { if (!activityDestroyed) showHud("集列表加载失败"); });
            }
        }).start();
    }

    protected void onDestroy() {
        restoreImmersive(); // 退出播放恢复系统栏
        activityDestroyed = true;
        playGen++;
        handler.removeCallbacksAndMessages(null);
        reportStopped();
        cancelPrefetch();
        danmakuGen++;
        if (frameExec != null) frameExec.shutdownNow();
        synchronized (frameCache) { for (android.graphics.Bitmap b : frameCache.values()) if (b != null) b.recycle(); frameCache.clear(); }
        if (danmakuView != null) danmakuView.clearItems();
        releaseExo();
        destroyMpv();
        super.onDestroy();
    }
}
