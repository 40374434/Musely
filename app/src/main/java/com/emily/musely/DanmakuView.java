package com.emily.musely;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import java.util.Collections;
import java.util.List;

/**
 * 轻量弹幕渲染层：单个自绘 View + Canvas，一条弹幕不是一个 TextView。
 * 设计约束（不拖累音画/流畅）：
 * - 30fps 帧循环，只在有弹幕且在播时跑；暂停只画一帧停住。
 * - 播放头插值：内核位置快照有 200ms 缓存，直接用会跳步；
 *   本层用单调时钟插值、与真实位置漂移 >350ms 或 seek 跳变时重同步。
 * - 轨道预分配：setItems/改配置时一次性贪心分轨（同速滚动不追尾），
 *   每帧只二分定位活动窗口、最多画 MAX_DRAW 条，无每帧分配。
 */
public class DanmakuView extends View {
    public interface Clock {
        long positionMs();
        boolean playing();
        float speed();
    }

    // 1.9.30 GPU 渲染：硬件层加速（LAYER_TYPE_HARDWARE，Canvas 绘制走
    // GPU 显示列表），同屏上限按帧时自适应 60↔120：帧时持续超标自动
    // 降回 60（1.9.28 保守档），流畅设备放开到 120。低性能模式固定 60。
    private int maxDraw = 90;
    private float drawMsEma = 0;
    private int slowFrames = 0, fastFrames = 0;
    private static final long SCROLL_MS = 8000;   // 滚动全程（1x 速度档）
    private static final long FIXED_MS = 4500;    // 顶部/底部停留
    private static final long FRAME_MS = 33;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private List<DanmakuLogic.Item> items = Collections.emptyList();
    private Clock clock;
    private boolean enabled = true, looping = false;
    private int alpha = 217;
    private float fontPx = 40, areaFraction = 0.5f, speedFactor = 1f;
    private int laneCount = 0;
    private float lineHeight = 48;
    // 插值播放头
    private long interpPosMs = -1, interpAtUptime = 0;

    private final Runnable frame = new Runnable() {
        @Override public void run() {
            looping = false;
            if (!enabled || items.isEmpty() || getVisibility() != VISIBLE) return;
            invalidate();
            if (clock != null && clock.playing()) {
                looping = true;
                handler.postDelayed(this, FRAME_MS);
            }
        }
    };

    public DanmakuView(Context ctx) {
        super(ctx);
        setFocusable(false);
        setClickable(false);
        setLayerType(LAYER_TYPE_HARDWARE, null); // GPU 硬件层渲染
        if (ctx.getSharedPreferences("musely", 0).getBoolean("lowPerf", false)) maxDraw = 60;
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(3f);
        stroke.setColor(0xFF000000);
    }

    public void setClock(Clock c) { clock = c; }

    public void configure(int alpha, float fontPx, float areaFraction, float speedFactor) {
        this.alpha = alpha;
        this.fontPx = fontPx;
        this.areaFraction = areaFraction;
        this.speedFactor = speedFactor;
        fill.setTextSize(fontPx);
        stroke.setTextSize(fontPx);
        lineHeight = fontPx * 1.35f;
        assignLanes();
        invalidate();
    }

    public void setItems(List<DanmakuLogic.Item> list) {
        items = list == null ? Collections.emptyList() : list;
        interpPosMs = -1;
        assignLanes();
        kick();
    }

    public void clearItems() {
        items = Collections.emptyList();
        handler.removeCallbacks(frame);
        looping = false;
        invalidate();
    }

    public int itemCount() { return items.size(); }

    public void setDanmakuEnabled(boolean on) {
        enabled = on;
        setVisibility(on ? VISIBLE : GONE);
        if (on) kick(); else { handler.removeCallbacks(frame); looping = false; }
    }

    /** 播放状态变化（播/暂停/seek 后）调用，恢复帧循环。 */
    public void kick() {
        if (!enabled || items.isEmpty()) return;
        if (!looping) {
            looping = true;
            handler.removeCallbacks(frame);
            handler.post(frame);
        }
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        assignLanes();
    }

    @Override protected void onDetachedFromWindow() {
        handler.removeCallbacks(frame);
        looping = false;
        super.onDetachedFromWindow();
    }

    /**
     * 贪心分轨：滚动轨记录上一条尾巴完全进入屏幕的时刻
     * （同速不追尾，进入即安全）；顶部/底部轨记录停留结束时刻。
     * 无轨可用直接丢弃该条（密度上限），不挤占、不重叠。
     */
    private void assignLanes() {
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0 || items.isEmpty()) { laneCount = 0; return; }
        laneCount = Math.max(1, (int) (h * areaFraction / lineHeight));
        long scrollMs = (long) (SCROLL_MS / speedFactor);
        long[] scrollFreeAt = new long[laneCount];
        long[] topFreeAt = new long[laneCount];
        long[] bottomFreeAt = new long[laneCount];
        fill.setTextSize(fontPx);
        for (DanmakuLogic.Item it : items) {
            it.widthPx = fill.measureText(it.text);
            it.lane = -1;
            if (it.mode == DanmakuLogic.MODE_SCROLL) {
                // 尾巴进入所需时间 = 文本宽占全程（屏宽+文本宽）的比例
                long enterMs = (long) (scrollMs * it.widthPx / (w + it.widthPx)) + 120;
                for (int l = 0; l < laneCount; l++) {
                    if (it.timeMs >= scrollFreeAt[l]) {
                        it.lane = l;
                        scrollFreeAt[l] = it.timeMs + enterMs;
                        break;
                    }
                }
            } else {
                long[] freeAt = it.mode == DanmakuLogic.MODE_TOP ? topFreeAt : bottomFreeAt;
                for (int l = 0; l < laneCount; l++) {
                    if (it.timeMs >= freeAt[l]) {
                        it.lane = l;
                        freeAt[l] = it.timeMs + FIXED_MS;
                        break;
                    }
                }
            }
        }
    }

    /** 插值播放头：平滑推进，seek/漂移大时吸附真实位置。 */
    private long playheadMs() {
        if (clock == null) return 0;
        long real = clock.positionMs();
        long now = SystemClock.uptimeMillis();
        if (interpPosMs < 0 || !clock.playing()) {
            interpPosMs = real;
            interpAtUptime = now;
            return real;
        }
        long predicted = interpPosMs + (long) ((now - interpAtUptime) * clock.speed());
        if (Math.abs(predicted - real) > 350) {
            interpPosMs = real;
            interpAtUptime = now;
            return real;
        }
        interpPosMs = predicted;
        interpAtUptime = now;
        return predicted;
    }

    @Override protected void onDraw(Canvas canvas) {
        long drawStart = SystemClock.uptimeMillis();
        super.onDraw(canvas);
        if (!enabled || items.isEmpty() || laneCount == 0) return;
        int w = getWidth(), h = getHeight();
        long pos = playheadMs();
        long scrollMs = (long) (SCROLL_MS / speedFactor);
        long window = Math.max(scrollMs, FIXED_MS);
        int from = DanmakuLogic.lowerBound(items, (int) Math.max(0, pos - window));
        int drawn = 0;
        float topPad = lineHeight * 0.25f;
        for (int i = from; i < items.size() && drawn < maxDraw; i++) {
            DanmakuLogic.Item it = items.get(i);
            if (it.timeMs > pos) break;
            if (it.lane < 0) continue;
            long age = pos - it.timeMs;
            float x, y;
            if (it.mode == DanmakuLogic.MODE_SCROLL) {
                if (age > scrollMs) continue;
                float frac = (float) age / scrollMs;
                x = w - frac * (w + it.widthPx);
                y = topPad + (it.lane + 1) * lineHeight - lineHeight * 0.28f;
            } else {
                if (age > FIXED_MS) continue;
                x = (w - it.widthPx) / 2f;
                y = it.mode == DanmakuLogic.MODE_TOP
                    ? topPad + (it.lane + 1) * lineHeight - lineHeight * 0.28f
                    : h - topPad - it.lane * lineHeight - lineHeight * 0.28f;
            }
            int a = alpha;
            // 固定弹幕尾段淡出，避免硬消失
            if (it.mode != DanmakuLogic.MODE_SCROLL && age > FIXED_MS - 500)
                a = (int) (alpha * (FIXED_MS - age) / 500f);
            stroke.setAlpha(Math.min(200, a));
            canvas.drawText(it.text, x, y, stroke);
            fill.setColor(0xFF000000 | it.colorRgb);
            fill.setAlpha(a);
            canvas.drawText(it.text, x, y, fill);
            drawn++;
        }
        // 帧时自适应：慢则降档保音画，快则放开密度（低性能模式不升）
        long drawMs = SystemClock.uptimeMillis() - drawStart;
        drawMsEma = drawMsEma == 0 ? drawMs : drawMsEma * 0.85f + drawMs * 0.15f;
        boolean lowPerf = getContext().getSharedPreferences("musely", 0).getBoolean("lowPerf", false);
        if (drawMsEma > 18 && maxDraw > 60) {
            if (++slowFrames >= 30) { maxDraw = Math.max(60, maxDraw - 30); slowFrames = 0; }
        } else slowFrames = 0;
        if (!lowPerf && drawMsEma < 8 && maxDraw < 120 && drawn >= maxDraw - 2) {
            if (++fastFrames >= 90) { maxDraw = Math.min(120, maxDraw + 30); fastFrames = 0; }
        } else fastFrames = 0;
    }
    public int currentMaxDraw() { return maxDraw; }
}
