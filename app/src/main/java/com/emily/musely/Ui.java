package com.emily.musely;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import org.json.*;

public class Ui {
    // ---- 设计令牌（大厂标准统一）：间距 4/8/12/16/24/32/48，圆角 12/16/24/胶囊 ----
    public static int BG = 0xFF000000, CARD = 0xFF16161C;
    public static int ACCENT = 0xFFE8B34B,
        TEXT = 0xFFF5F5F7, SUB = 0xFFA7A7B3, FAINT = 0xFF6E6E7A,
        CARD2 = 0xFF26262F, STROKE = 0xFF33333F, FOCUS_BG = 0xFFFFFFFF, FOCUS_TX = 0xFF111114;
    public static final float R_SM = 12, R_MD = 16, R_LG = 24, R_PILL = 999;
    private static final Handler H = new Handler(Looper.getMainLooper());
    // 1.9.30 主题：0 Cuvee深蓝黑（默认） 1 深灰 2 极简黑白 3 浅色
    // 浅色仅作用于界面表面（海报/详情背景图上文字仍白字压暗层）
    public static void applyTheme(Context c) {
        int t = Settings.theme(c);
        ACCENT = 0xFFE8B34B; TEXT = 0xFFF5F5F7; SUB = 0xFFA7A7B3; FAINT = 0xFF6E6E7A;
        CARD2 = 0xFF26262F; STROKE = 0xFF33333F; FOCUS_BG = 0xFFFFFFFF; FOCUS_TX = 0xFF111114;
        if (t == 1) { BG = 0xFF101014; CARD = 0xFF1E1E26; }
        else if (t == 2) { // 极简黑白：纯黑底、白强调、无彩色
            BG = 0xFF000000; CARD = 0xFF141414; CARD2 = 0xFF222222; STROKE = 0xFF333333;
            ACCENT = 0xFFFFFFFF; SUB = 0xFFBDBDBD; FAINT = 0xFF8A8A8A;
        } else if (t == 3) { // 浅色
            BG = 0xFFF2F4F7; CARD = 0xFFFFFFFF; CARD2 = 0xFFE6EAF0; STROKE = 0xFFD4DAE2;
            TEXT = 0xFF14181E; SUB = 0xFF4E5866; FAINT = 0xFF7A8494;
            ACCENT = 0xFFB57E14; FOCUS_BG = 0xFF14181E; FOCUS_TX = 0xFFFFFFFF;
        } else { BG = 0xFF05090E; CARD = 0xFF0E151C; } // Cuvee 深蓝黑底（1.9.40 去蓝紫，实拍搜索页亮蓝）
    }
    public static boolean lightTheme(Context c) { return Settings.theme(c) == 3; }
    public static void main(Runnable r) { H.post(r); }
    // STRM 远程源识别：Container=strm 或 Path 为 .strm/远程 http 地址
    public static boolean isStrm(JSONObject src) {
        if (src == null) return false;
        String cont = src.optString("Container").toLowerCase(java.util.Locale.US);
        String path = src.optString("Path");
        return cont.equals("strm") || path.toLowerCase(java.util.Locale.US).endsWith(".strm");
    }
    public static String strmUrl(JSONObject src) {
        if (!isStrm(src)) return "";
        String path = src.optString("Path");
        return (path.startsWith("http://") || path.startsWith("https://")) ? path : "";
    }
    public static int dp(Context c, float v) { return (int) (v * c.getResources().getDisplayMetrics().density); }
    // 720p/小屏适配：电视 density 常见 2.0，1280x720 只有 640x360dp，
    // 520dp Hero/720dp 详情背景会溢出屏幕。compact 时按屏高比例收缩。
    public static int screenWDp(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        return (int) (dm.widthPixels / dm.density);
    }
    public static int screenHDp(Context c) {
        android.util.DisplayMetrics dm = c.getResources().getDisplayMetrics();
        return (int) (dm.heightPixels / dm.density);
    }
    public static boolean compact(Context c) { return screenHDp(c) < 600 || screenWDp(c) < 1100; }
    /** 期望高度 dp 与屏高比例取小：compact 屏不溢出，大屏保持原设计 */
    public static int cappedH(Context c, int wantDp, float fracOfScreen) {
        return Math.min(wantDp, Math.max(200, (int) (screenHDp(c) * fracOfScreen)));
    }
    // 电视安全区（1.9.37 overscan 实拍：内容贴边/裁切）：横 4% 屏宽、
    // 纵 4% 屏高，顶栏/网格/详情/OSD/Toast 全在安全区内
    public static int safeX(Context c) { return FocusLogic.safePadX(screenWDp(c)); }
    public static int safeY(Context c) { return FocusLogic.safePadY(screenHDp(c)); }
    public static int pagePad(Context c) { return safeX(c); }
    /** 父容器不裁切焦点放大（安全边距内放大完整可见）。 */
    public static void noClip(android.view.ViewGroup g) {
        if (g == null) return;
        g.setClipChildren(false); g.setClipToPadding(false);
    }

    public static GradientDrawable round(int color, float r, Context c) {
        GradientDrawable g = new GradientDrawable(); g.setColor(color); g.setCornerRadius(dp(c, r)); return g;
    }
    public static TextView text(Context c, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(c); t.setText(s); t.setTextSize(sp); t.setTextColor(color);
        t.setLineSpacing(0, 1.18f);
        t.setIncludeFontPadding(false);
        if (bold) t.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
            android.graphics.Typeface.BOLD));
        return t;
    }
    // 空状态：居中大字 + 说明，不再一行灰字贴边
    public static LinearLayout empty(Context c, String title, String sub) {
        LinearLayout col = col(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(dp(c, 48), dp(c, 72), dp(c, 48), dp(c, 72));
        TextView t = text(c, title, 22, TEXT, true); t.setGravity(Gravity.CENTER);
        col.addView(t);
        if (sub != null && !sub.isEmpty()) {
            TextView s = text(c, sub, 15, SUB, false); s.setGravity(Gravity.CENTER);
            col.addView(s, lpm(-2, -2, 0, dp(c, 10), 0, 0));
        }
        return col;
    }
    // 焦点态统一（1.9.38）：放大克制 1.03 + 强浮起阴影。白环电视距离
    // 不够醒目（实拍），靠加粗均匀白环（focusRing）+ elevation/translationZ
    // 发光浮起一起识别；纯 transform 不触发布局，滚动不抖、不裁安全区。
    public static void focusFx(View v, boolean f, Context c) {
        // 关系统默认焦点高亮（电视上是蓝圈，与白环/白底语言冲突，1.9.38 实拍）
        if (android.os.Build.VERSION.SDK_INT >= 26) v.setDefaultFocusHighlightEnabled(false);
        if (v.getWidth() > 0) { v.setPivotX(v.getWidth() / 2f); v.setPivotY(v.getHeight() / 2f); }
        boolean noAnim = c.getSharedPreferences("musely", 0).getBoolean("noAnim", false)
            || c.getSharedPreferences("musely", 0).getBoolean("lowPerf", false);
        if (!noAnim) {
            v.setElevation(dp(c, 14));
            v.animate().scaleX(f ? 1.03f : 1f).scaleY(f ? 1.03f : 1f)
                .translationZ(f ? dp(c, 10) : 0)
                .setDuration(180)
                .setInterpolator(new android.view.animation.OvershootInterpolator(0.9f))
                .start();
        } else {
            v.setElevation(f ? dp(c, 14) : 0);
            v.setScaleX(f ? 1.03f : 1f); v.setScaleY(f ? 1.03f : 1f);
            v.setTranslationZ(0);
        }
    }
    // 边缘轻微回弹（tvOS 式，1.9.36）：方向键到边焦点不动时，焦点卡
    // 朝按键方向轻 nudging 10dp 再弹回，给「到头了」的触感反馈；
    // 长按连发节流 280ms 不连抖。纯 transform，不影响布局/滚动。
    private static long lastNudgeMs = 0;
    public static void edgeNudge(View v, int dx, int dy, Context c) {
        if (v == null || !animEnabled(c)) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastNudgeMs < 280) return;
        lastNudgeMs = now;
        float nx = dx * dp(c, 10), ny = dy * dp(c, 10);
        float sc = v.isFocused() ? 1.03f : 1f;
        v.animate().translationX(nx).translationY(ny).scaleX(sc).scaleY(sc).setDuration(90)
            .setInterpolator(new android.view.animation.DecelerateInterpolator())
            .withEndAction(() -> v.animate().translationX(0).translationY(0).scaleX(sc).scaleY(sc)
                .setDuration(160)
                .setInterpolator(new android.view.animation.OvershootInterpolator(1.6f))
                .start())
            .start();
    }
    // 卡片焦点白环（1.9.40 收细）：3dp 均匀圆角矩形描边贴合海报圆角。
    // 旧 4dp 描边贴在环 View 边界上，外半圈被图片圆角裁切/与亮海报
    // 融合，看着像左右两根白条、圆角处断裂、粗细不均。改内嵌描边：
    // LayerDrawable 把描边整体内缩半个线宽，四边等粗完整落在图内；
    // 白环 6dp + 外侧 2dp 暗衬（亮海报上也分得清）+ 内侧细暗线收边，
    // 角半径随内缩递减与海报圆角同心连续。非焦点保留 1dp 淡描边定形。
    public static android.graphics.drawable.Drawable focusRing(Context c, float r, boolean focused) {
        if (!focused) {
            GradientDrawable g = new GradientDrawable();
            g.setColor(0x00000000);
            g.setCornerRadius(dp(c, r));
            g.setStroke(dp(c, 1), 0x24FFFFFF);
            return g;
        }
        // 1.9.40 收细精致（实拍 6dp 白环+暗衬像粗相框）：白环 3dp，
        // 暗衬总宽 5dp（外 1dp + 白环 3dp + 内 1dp 暗线收边），
        // 四边等粗、角半径同心递减贴合海报圆角，轻发光靠浮起阴影
        GradientDrawable halo = new GradientDrawable();
        halo.setColor(0x00000000);
        halo.setCornerRadius(dp(c, r));
        halo.setStroke(dp(c, 5), 0x66000000);
        GradientDrawable white = new GradientDrawable();
        white.setColor(0x00000000);
        white.setCornerRadius(dp(c, Math.max(2, r - 1)));
        white.setStroke(dp(c, 3), 0xFFFFFFFF);
        android.graphics.drawable.LayerDrawable layers =
            new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{halo, white});
        int inWhite = dp(c, 1);
        layers.setLayerInset(1, inWhite, inWhite, inWhite, inWhite);
        return layers;
    }

    // ---- 1.9.36 锚定滚动容器（电视实拍：行跳动/焦点落点乱）----
    // 旧实现全靠系统 requestRectangleOnScreen 最小滚动：焦点卡半出屏才滚、
    // 一滚一大截、与放大动画叠加显整行跳变。改锚定：横排行焦点卡固定
    // 左起第二位、纵向页焦点行固定上方约 30%，逐卡平滑滚动、长按连发
    // 逐卡重定向动画（不排队飞行），滚到底/回顶钳制稳定。
    static void animateScroll(final View sv, final boolean horizontal,
            int target, Context c) {
        noteScrollActivity();
        int cur = horizontal ? sv.getScrollX() : sv.getScrollY();
        if (Math.abs(target - cur) < 2) return;
        if (!animEnabled(c)) {
            if (horizontal) sv.scrollTo(target, sv.getScrollY());
            else sv.scrollTo(sv.getScrollX(), target);
            return;
        }
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofInt(cur, target);
        a.setDuration(FocusLogic.scrollAnimMs(target - cur,
            c.getResources().getDisplayMetrics().density));
        a.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
        a.addUpdateListener(an -> {
            int v = (Integer) an.getAnimatedValue();
            if (horizontal) sv.scrollTo(v, sv.getScrollY());
            else sv.scrollTo(sv.getScrollX(), v);
        });
        if (sv instanceof AnchoredHScrollView) {
            AnchoredHScrollView h = (AnchoredHScrollView) sv;
            if (h.anim != null) h.anim.cancel();
            h.anim = a;
        } else if (sv instanceof AnchoredScrollView) {
            AnchoredScrollView s = (AnchoredScrollView) sv;
            if (s.anim != null) s.anim.cancel();
            s.anim = a;
        }
        a.start();
    }

    /** 横排行锚定滚动：焦点卡锚定左起第二位，逐卡平滑、不整行跳变。 */
    public static class AnchoredHScrollView extends HorizontalScrollView {
        android.animation.ValueAnimator anim;
        public AnchoredHScrollView(Context c) {
            super(c);
            setHorizontalScrollBarEnabled(false);
            setOverScrollMode(View.OVER_SCROLL_NEVER);
            setClipChildren(false); setClipToPadding(false); // 焦点放大不裁切
        }
        public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
            if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN && anim != null)
                anim.cancel(); // 手指/鼠标拖动接管，不与锚定动画打架
            return super.dispatchTouchEvent(ev);
        }
        public boolean requestChildRectangleOnScreen(View child,
                android.graphics.Rect rectangle, boolean immediate) {
            if (getChildCount() == 0) return super.requestChildRectangleOnScreen(child, rectangle, immediate);
            View content = getChildAt(0);
            View card = child;
            while (card != null && card.getParent() != content) {
                if (!(card.getParent() instanceof View)) { card = null; break; }
                card = (View) card.getParent();
            }
            if (card == null || card == content)
                return super.requestChildRectangleOnScreen(child, rectangle, immediate);
            int gap = card.getLayoutParams() instanceof MarginLayoutParams
                ? ((MarginLayoutParams) card.getLayoutParams()).rightMargin : dp(getContext(), 18);
            int anchor = FocusLogic.rowAnchor(card.getWidth(), gap, getWidth());
            int target = FocusLogic.rowScrollTarget(card.getLeft(), card.getWidth(),
                getWidth(), content.getWidth() + getPaddingLeft() + getPaddingRight(), anchor);
            if (immediate) { if (anim != null) anim.cancel(); scrollTo(target, getScrollY()); }
            else animateScroll(this, true, target, getContext());
            return true;
        }
    }

    /** 纵向页锚定滚动：焦点行锚定上方约 30%（栏目题随行可见），
     *  上下换行逐行平滑、回顶恒 0 不跳、滚到底钳制。 */
    public static class AnchoredScrollView extends ScrollView {
        android.animation.ValueAnimator anim;
        public AnchoredScrollView(Context c) {
            super(c);
            setVerticalScrollBarEnabled(false);
            setOverScrollMode(View.OVER_SCROLL_NEVER);
            setClipChildren(false); setClipToPadding(false); // 焦点放大不裁切
        }
        public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
            if (ev.getAction() == android.view.MotionEvent.ACTION_DOWN && anim != null)
                anim.cancel();
            return super.dispatchTouchEvent(ev);
        }
        public boolean requestChildRectangleOnScreen(View child,
                android.graphics.Rect rectangle, boolean immediate) {
            if (getChildCount() == 0) return super.requestChildRectangleOnScreen(child, rectangle, immediate);
            View content = getChildAt(0);
            int top = rectangle.top;
            for (View cur = child; cur != null && cur != content; ) {
                top += cur.getTop();
                if (!(cur.getParent() instanceof View)) break;
                cur = (View) cur.getParent();
            }
            int anchor = FocusLogic.pageAnchor(getHeight(), dp(getContext(), 170));
            int target = FocusLogic.pageScrollTarget(top, rectangle.height(),
                getHeight(), content.getHeight() + getPaddingTop() + getPaddingBottom(), anchor);
            if (immediate) { if (anim != null) anim.cancel(); scrollTo(getScrollX(), target); }
            else animateScroll(this, false, target, getContext());
            return true;
        }
    }
    // 鼠标悬停聚焦：键鼠/遥控器焦点语言统一。1.9.34 改为指针真移动才聚焦：
    // 此前 HOVER_ENTER 即抢焦点，遥控器移动时页面滚动、静止鼠标下的卡片
    // 被滚入指针下方触发 ENTER，焦点被鼠标偷走，与遥控焦点打架显错乱。
    private static float lastHoverX = -1, lastHoverY = -1;
    private static long lastScrollActivityMs = 0;
    static void noteScrollActivity() { lastScrollActivityMs = android.os.SystemClock.uptimeMillis(); }
    public static void hoverFocus(View v) {
        v.setOnHoverListener((view, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_HOVER_MOVE) {
                float x = ev.getRawX(), y = ev.getRawY();
                boolean moved = lastHoverX >= 0
                    && (Math.abs(x - lastHoverX) > 6 || Math.abs(y - lastHoverY) > 6);
                lastHoverX = x; lastHoverY = y;
                // 滚动中/刚停 150ms 内不抢焦点：遥控滚动时卡片从静止鼠标下
                // 滑过，悬停与遥控焦点打架是全页焦点错乱源之一（1.9.36）
                boolean scrollQuiet = android.os.SystemClock.uptimeMillis()
                    - lastScrollActivityMs >= 150;
                if (moved && scrollQuiet && view.isFocusable() && !view.isFocused())
                    view.requestFocus();
            }
            return false;
        });
    }
    public static Button button(Context c, String s) {
        Button b = new Button(c); b.setText(s); b.setTextSize(15); b.setAllCaps(false);
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
            android.graphics.Typeface.NORMAL));
        b.setTextColor(TEXT); b.setFocusable(true);
        b.setStateListAnimator(null);
        b.setBackground(glass(c, R_PILL));
        b.setPadding(dp(c, 22), dp(c, 10), dp(c, 22), dp(c, 10));
        b.setMinHeight(dp(c, 46));
        b.setOnFocusChangeListener((v, f) -> {
            b.setBackground(f ? round(FOCUS_BG, R_PILL, c) : glass(c, R_PILL));
            b.setTextColor(f ? FOCUS_TX : TEXT);
            focusFx(b, f, c);
        });
        hoverFocus(b);
        return b;
    }
    // 设置行按钮：全宽圆角矩形（非胶囊），焦点白底黑字
    public static Button rowButton(Context c, String s) {
        Button b = button(c, s);
        b.setBackground(glass(c, R_MD));
        b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        b.setPadding(dp(c, 24), dp(c, 14), dp(c, 24), dp(c, 14));
        b.setOnFocusChangeListener((v, f) -> {
            b.setBackground(f ? round(FOCUS_BG, R_MD, c) : glass(c, R_MD));
            b.setTextColor(f ? FOCUS_TX : TEXT);
            focusFx(b, f, c);
        });
        return b;
    }
    // 主按钮（播放等）：常态白底黑字；焦点同为白底黑字+深色描边环
    // （1.9.37：此前焦点金色填充+放大成巨大金块贴边裁切，电视实拍；
    // 与全 App 焦点语言一致，靠描边+1.03 放大区分）
    public static Button primaryButton(Context c, String s) {
        Button b = button(c, s);
        b.setBackground(round(FOCUS_BG, R_PILL, c));
        b.setTextColor(FOCUS_TX);
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setOnFocusChangeListener((v, f) -> {
            GradientDrawable g = round(FOCUS_BG, R_PILL, c);
            if (f) g.setStroke(dp(c, 2), FOCUS_TX);
            b.setBackground(g);
            b.setTextColor(FOCUS_TX);
            focusFx(b, f, c);
        });
        return b;
    }
    public static EditText input(Context c, String hint, boolean password) {
        EditText e = new EditText(c); e.setHint(hint); e.setTextSize(17); e.setTextColor(TEXT);
        e.setHintTextColor(FAINT);
        e.setGravity(Gravity.CENTER_VERTICAL);
        e.setBackground(glass(c, R_PILL)); // 深色玻璃胶囊（1.9.40 实拍蓝框太丑）
        e.setPadding(dp(c, 26), dp(c, 13), dp(c, 26), dp(c, 13));
        e.setMinHeight(dp(c, 52));
        e.setSingleLine(true);
        e.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            | (password ? android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD : android.text.InputType.TYPE_TEXT_VARIATION_NORMAL));
        e.setOnFocusChangeListener((v, f) -> {
            GradientDrawable g = glass(c, R_PILL);
            g.setStroke(dp(c, f ? 2 : 1), f ? 0xFFFFFFFF : 0x24FFFFFF); // 焦点白描边克制
            e.setBackground(g);
            // 光标与占位不重叠（1.9.40 实拍）：聚焦时收起占位只剩光标，
            // 失焦且为空才恢复占位
            e.setHint(f ? "" : hint);
        });
        return e;
    }
    public static LinearLayout col(Context c) { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.VERTICAL); return l; }
    public static LinearLayout row(Context c) { LinearLayout l = new LinearLayout(c); l.setOrientation(LinearLayout.HORIZONTAL); l.setGravity(Gravity.CENTER_VERTICAL); return l; }
    public static LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }
    public static LinearLayout.LayoutParams lpm(int w, int h, int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h); p.setMargins(l, t, r, b); return p;
    }
    public static String str(JSONObject o, String k) { return o == null ? "" : o.optString(k, ""); }
    public static JSONArray arr(JSONObject o, String k) { JSONArray a = o == null ? null : o.optJSONArray(k); return a == null ? new JSONArray() : a; }
    public static String runtime(long ticks) {
        long min = ticks / 600000000L;
        return min >= 60 ? (min / 60) + "小时" + (min % 60) + "分" : min + "分钟";
    }

    public static boolean animEnabled(Context c) {
        return !c.getSharedPreferences("musely", 0).getBoolean("noAnim", false)
            && !c.getSharedPreferences("musely", 0).getBoolean("lowPerf", false);
    }
    // 入场淡入+轻微上浮（页面内容/行/卡片共用）
    public static void fadeIn(View v, Context c) {
        if (!animEnabled(c)) return;
        v.setAlpha(0f); v.setTranslationY(dp(c, 14));
        v.animate().alpha(1f).translationY(0f).setDuration(280)
            .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
    }
    // 玻璃拟态：半透明渐变（上亮下暗模拟高光）+ 白色细描边。低性能/关动画设备降级不透明，
    // 不做真模糊（电视 GPU 弱、真 RenderEffect 模糊易掉帧），靠渐变+描边出玻璃感。
    public static boolean glassEnabled(Context c) {
        return !c.getSharedPreferences("musely", 0).getBoolean("lowPerf", false);
    }
    public static GradientDrawable glass(Context c, float r) {
        if (!glassEnabled(c)) {
            GradientDrawable g = round(CARD, r, c);
            g.setStroke(dp(c, 1), STROKE);
            return g;
        }
        // 深色玻璃 0.55-0.65 + 顶部内高光（渐变上亮）+ 1px 描边白 0.18
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0x991E242B, 0x80141A20, 0x8C0E1319});
        g.setCornerRadius(dp(c, r));
        g.setStroke(dp(c, 1), 0x24FFFFFF);
        return g;
    }
    // 玻璃卡片（库卡/继续观看/顶栏）：更亮的顶高光 + 更强描边
    public static GradientDrawable glassCard(Context c, float r) {
        if (!glassEnabled(c)) {
            GradientDrawable g = round(CARD, r, c);
            g.setStroke(dp(c, 1), STROKE);
            return g;
        }
        // 玻璃面白 0.06-0.12 叠深底 + 顶部高光 + 描边白 0.22
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0xA6262E36, 0x8C1A2129, 0x9912181F});
        g.setCornerRadius(dp(c, r));
        g.setStroke(dp(c, 1), 0x2EFFFFFF);
        return g;
    }
    // 选中胶囊：Cuvee 深灰玻璃（不用金色）。1.9.35 加深：电视实拍选中态
    // 浅紫发飘、与焦点胶囊分不清，深炭灰与白色焦点底拉开差距。
    public static GradientDrawable selectedCapsule(Context c) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{0xFF333A44, 0xFF20262E});
        g.setCornerRadius(dp(c, R_PILL));
        g.setStroke(dp(c, 1), 0x4DFFFFFF);
        return g;
    }
    // 顶栏极简文字导航（1.9.35 状态唯一）：当前页=深灰胶囊白字，
    // 焦点=白底黑字（全 App 焦点语言），焦点优先、同一时刻只出一种胶囊；
    // 普通项无背景（此前透明 GradientDrawable 在电视上残留上下横线）。
    // 不放大（1.04 倍会压邻项胶囊显双胶囊并排），只抬阴影。
    public static Button navButton(Context c, String s, boolean selected) {
        Button b = new Button(c); b.setText(s); b.setTextSize(14); b.setAllCaps(false); // 1.9.40 顶栏收小（实拍胶囊巨大重叠）
        b.setFocusable(true); b.setStateListAnimator(null);
        b.setBackgroundTintList(null);
        if (android.os.Build.VERSION.SDK_INT >= 26) b.setDefaultFocusHighlightEnabled(false);
        applyNavState(b, c, selected, false);
        b.setPadding(dp(c, 12), dp(c, 5), dp(c, 12), dp(c, 5));
        b.setMinHeight(dp(c, 36)); b.setMinWidth(0);
        b.setOnFocusChangeListener((v, f) -> {
            applyNavState(b, c, selected, f);
            b.setElevation(f ? dp(c, 18) : 0); // 白底胶囊+浮起发光，与卡片白环同语言
        });
        hoverFocus(b);
        return b;
    }
    static void applyNavState(Button b, Context c, boolean selected, boolean focused) {
        int st = FocusLogic.navState(selected, focused);
        if (st == 2) { b.setBackground(round(FOCUS_BG, R_PILL, c)); b.setTextColor(FOCUS_TX); }
        else if (st == 1) { b.setBackground(selectedCapsule(c)); b.setTextColor(0xFFFFFFFF); }
        else { b.setBackground(null); b.setTextColor(SUB); }
        b.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
            st == 0 ? android.graphics.Typeface.NORMAL : android.graphics.Typeface.BOLD));
    }
    // 骨架屏：一行海报占位（呼吸闪烁），替代「加载中…」文字
    public static LinearLayout skeletonRow(Context c, int cards) {
        LinearLayout col = col(c);
        View titleBar = new View(c);
        titleBar.setBackground(round(CARD2, 6, c));
        col.addView(titleBar, lpm(dp(c, 180), dp(c, 22), 0, dp(c, 18), 0, dp(c, 14)));
        LinearLayout rowL = row(c);
        int w = dp(c, 150), h = (int) (w * 1.5f);
        for (int i = 0; i < cards; i++) {
            View card = new View(c);
            card.setBackground(round(CARD, 14, c));
            rowL.addView(card, lpm(w, h, 0, 0, dp(c, 16), 0));
        }
        col.addView(rowL);
        if (animEnabled(c)) {
            android.animation.ObjectAnimator a = android.animation.ObjectAnimator
                .ofFloat(col, "alpha", 0.45f, 1f);
            a.setDuration(700); a.setRepeatMode(android.animation.ValueAnimator.REVERSE);
            a.setRepeatCount(android.animation.ValueAnimator.INFINITE);
            col.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                public void onViewAttachedToWindow(View v) { a.start(); }
                public void onViewDetachedFromWindow(View v) { a.cancel(); }
            });
        }
        return col;
    }
    // 栏目行标题：奈飞式左对齐粗体 + 金色小竖线
    public static LinearLayout sectionTitle(Context c, String title) {
        LinearLayout rowL = row(c);
        View bar = new View(c);
        bar.setBackground(round(ACCENT, 2, c));
        rowL.addView(bar, lpm(dp(c, 4), dp(c, 22), 0, 0, dp(c, 12), 0));
        TextView t = text(c, title, 21, TEXT, true);
        t.setLetterSpacing(0.01f);
        rowL.addView(t);
        return rowL;
    }
}
