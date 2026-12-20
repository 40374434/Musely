package com.emily.musely;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;

public class MainActivity extends Activity {
    FrameLayout root;
    Deque<View> stack = new ArrayDeque<>();
    SharedPreferences prefs;
    boolean pinUnlocked = false;
    boolean hideUnlocked = false; // 隐藏空间本次会话是否已解锁
    long lastKeyMs = System.currentTimeMillis();
    View screensaverView = null;
    // 详情页轨道选择
    String detailItemId = "";
    int detailAudioIdx = -2, detailSubIdx = -2; // -2 默认 -1 关闭字幕
    // TMDB 预告（填 Key 才拉）：当前详情的预告列表 + 按钮行引用，异步到达后补按钮
    JSONArray tmdbTrailers = new JSONArray(); String tmdbTrailersFor = "";
    LinearLayout detailUserBar = null; boolean detailTrailerBtnShown = false;
    View detailPanelView = null;
    View detailPanelReturnFocus = null;
    final java.util.Map<View, View> lastFocus = new java.util.HashMap<>(); // 每页焦点记忆
    // 焦点同时记 itemId：原卡被回收/重建（如继续观看行刷新）后按 Id 找回同卡，不靠 View 引用
    final java.util.Map<View, String> lastFocusItemId = new java.util.HashMap<>();
    static final int MAX_STACK = 16; // 页面栈上限：详情→演员→详情链再深也不无限压栈占内存
    int homeGen = 0; // 首页代际：旧首页的异步回调不得往新首页/已销毁页写行
    // 影库筛选/分面后台单线程：万级条目过滤排序不卡主线程，串行保序
    final java.util.concurrent.ExecutorService libExec =
        java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "musely-lib-filter"); t.setDaemon(true); return t;
        });
    long lastBackMs = 0;
    LinearLayout resumeHolder = null; int resumeGen = 0; long pausedAtMs = 0; // 继续观看行自动刷新
    // 继续观看缓存稳定（1.9.38 实拍：首页一下来内容就变）：列表缓存后
    // 同步渲染、签名不变不重建、后台刷新只更新缓存不换正在看的内容；
    // 仅播放返回/切服务器/显式刷新（resumeDirty）才立即换新列表。
    JSONArray resumeCache = null; String resumeCacheKey = "";
    String resumeRenderedSig = ""; LinearLayout resumeRenderedHolder = null;
    boolean resumeDirty = true, resumeFetching = false;
    java.util.List<Button> homeNav = null; LinearLayout homeRowsRoot = null; // 首页确定性焦点链（1.9.35）
    static final int REQ_PLAYER = 77; // 播放器返回落点：详情/首页/来源页，不再一律回首页

    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("musely", 0);
        Ui.applyTheme(this);
        applyHighRefresh(); // 1.9.30 高刷：UI 滚动按设备最高刷新率（120Hz 电视）
        Api.init(this);
        root = new FrameLayout(this);
        root.setBackgroundColor(Ui.BG);
        Ui.noClip(root); // 焦点放大不被父容器裁切（1.9.37 安全区）
        setContentView(root);
        try {
        if (!Api.token.isEmpty() && !Api.server.isEmpty()) {
            showHome();
            // 进程在播放中被系统杀掉后重建（bundle 非空）：按持久化的返回记录落回详情/来源，
            // 不再只剩首页。冷启动（bundle 为空）清掉过期记录，不劫持正常启动。
            if (b != null) root.post(() -> { try { handlePlayerReturn(null); } catch (Throwable ignored) {} });
            else prefs.edit().remove("pendingReturn").apply();
        } else showLogin();
        } catch (Throwable t) { showStartupFallback(t); }
        maybeShowPrivacyConsent();
        startScreensaverWatch();
    }
    int loginGen = 0;
    /** 选同分辨率最高刷新率显示模式，让海报墙滚动吃满 120Hz；播放帧率匹配另行处理。 */
    void applyHighRefresh() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) return;
            android.view.Display d = getWindowManager().getDefaultDisplay();
            android.view.Display.Mode cur = d.getMode();
            android.view.Display.Mode best = cur;
            for (android.view.Display.Mode m : d.getSupportedModes()) {
                if (m.getPhysicalWidth() == cur.getPhysicalWidth()
                        && m.getPhysicalHeight() == cur.getPhysicalHeight()
                        && m.getRefreshRate() > best.getRefreshRate()) best = m;
            }
            if (best.getModeId() != cur.getModeId()) {
                android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.preferredDisplayModeId = best.getModeId();
                getWindow().setAttributes(lp);
            }
        } catch (Exception ignored) {}
    }
    String displayRefreshLabel() {
        try {
            float r = getWindowManager().getDefaultDisplay().getRefreshRate();
            return Math.round(r) + "Hz";
        } catch (Exception e) { return "未知"; }
    }
    // 启动兜底：首页/登录构建异常不崩进程，给重试/重新登录入口，并清可能毒化的返回记录
    void showStartupFallback(Throwable t) {
        try { prefs.edit().remove("pendingReturn").apply(); } catch (Throwable ignored) {}
        try {
            stack.clear(); root.removeAllViews();
            LinearLayout col = Ui.col(this);
            col.setGravity(Gravity.CENTER);
            col.setPadding(Ui.dp(this, 48), Ui.dp(this, 48), Ui.dp(this, 48), Ui.dp(this, 48));
            col.addView(Ui.text(this, "MUSELY", 34, Ui.ACCENT, true));
            col.addView(Ui.text(this, "首页加载出了点问题，已拦截不崩溃。", 18, Ui.TEXT, false),
                Ui.lpm(-2, -2, 0, Ui.dp(this, 16), 0, Ui.dp(this, 24)));
            Button retry = Ui.primaryButton(this, "重新加载首页");
            retry.setOnClickListener(v -> { try { showHome(); } catch (Throwable e) { showStartupFallback(e); } });
            col.addView(retry);
            Button relogin = Ui.button(this, "重新登录");
            relogin.setOnClickListener(v -> { try { showLogin(); } catch (Throwable e) { toast("登录页加载失败"); } });
            col.addView(relogin, Ui.lpm(-2, -2, 0, Ui.dp(this, 14), 0, 0));
            col.setTag("fallback");
            stack.push(col); root.addView(col);
            retry.requestFocus();
        } catch (Throwable ignored) { toast("Musely 启动异常，请重新打开"); }
    }
    void push(View v) {
        downloadsGen++; // 任何页面切换都停旧下载页自动刷新
        closeDetailPanel();
        // 同 tag 页面刷新（如设置页改主题重进）替换栈顶，不无限压栈
        if (!stack.isEmpty() && v.getTag() != null && v.getTag().equals(stack.peek().getTag())) {
            View old = stack.pop(); releasePage(old); root.removeView(old);
        }
        if (!stack.isEmpty()) {
            View f = getCurrentFocus();
            if (f != null) {
                lastFocus.put(stack.peek(), f); // 记住离开时的焦点，返回原地
                String fid = focusedItemId();
                if (fid != null) lastFocusItemId.put(stack.peek(), fid);
                else lastFocusItemId.remove(stack.peek());
            }
            stack.peek().setVisibility(View.GONE);
        }
        stack.push(v); root.addView(v);
        trimStack();
    }
    void replace(View v) {
        closeDetailPanel();
        while (!stack.isEmpty()) {
            View old = stack.pop(); releasePage(old); root.removeView(old);
        }
        push(v);
    }
    // 栈超上限：淘汰最旧的非根页（保留栈底首页/登录与当前页），返回时跳过被淘汰页
    void trimStack() {
        while (stack.size() > MAX_STACK) {
            View victim = null;
            java.util.Iterator<View> it = stack.descendingIterator(); // 栈底->栈顶
            if (it.hasNext()) it.next(); // 跳过根页
            if (it.hasNext()) victim = it.next();
            if (victim == null) return;
            stack.remove(victim);
            releasePage(victim);
            root.removeView(victim);
        }
    }
    // 销毁一页：海报卡回收进池 + 非池 ImageView 断开 Bitmap 引用并作废在途图片回调。
    // 不 recycle() Bitmap 本体——它与 Img LruCache/其他页共享，回收会让缓存里留已回收图。
    void releasePage(View page) {
        if (page == null) return;
        lastFocus.remove(page);
        lastFocusItemId.remove(page);
        recyclePosters(page);
        releaseBitmaps(page);
        // 页内网格状态（条目 List）随页释放，不被 WeakHashMap value 钉住
        java.util.List<LinearLayout> dead = new ArrayList<>();
        for (LinearLayout h : grids.keySet()) if (isDescendant(page, h)) dead.add(h);
        for (LinearLayout h : dead) grids.remove(h);
        if (libGridHolder != null && isDescendant(page, libGridHolder)) {
            libGridHolder = null; libScan = null; libEntryGen++; // 在途扫描/筛选作废
        }
        if (resumeHolder != null && isDescendant(page, resumeHolder)) resumeHolder = null;
    }
    void releaseBitmaps(View root) {
        if (root == null) return;
        if (root instanceof ImageView) {
            ImageView iv = (ImageView) root;
            iv.animate().cancel();
            iv.setTag(null); // Img 回调用 tag 校验，置空即作废
            iv.setImageDrawable(null);
            return;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) releaseBitmaps(g.getChildAt(i));
        }
    }
    // 清空一个容器前统一走这里：回收海报卡 + 断 Bitmap 引用，不裸 removeAllViews 漏池/漏图
    void clearHolder(LinearLayout holder) {
        holder.setMinimumHeight(0);
        recyclePosters(holder);
        releaseBitmaps(holder);
        holder.removeAllViews();
    }
    boolean isDescendant(View root, View v) {
        for (View cur = v; cur != null; cur = cur.getParent() instanceof View
                ? (View) cur.getParent() : null)
            if (cur == root) return true;
        return false;
    }
    // 当前焦点若在海报卡上返回其 itemId，否则 null
    String focusedItemId() {
        View f = getCurrentFocus();
        if (f != null && f.getTag() instanceof PosterHolder) {
            String id = ((PosterHolder) f.getTag()).itemId;
            return id == null || id.isEmpty() ? null : id;
        }
        return null;
    }
    // 按 itemId 在子树里找海报卡并聚焦（卡被回收重绑后仍能找回同一条目）
    boolean focusCardById(View root, String itemId) {
        if (root == null || itemId == null || itemId.isEmpty()) return false;
        if (root.getTag() instanceof PosterHolder
                && itemId.equals(((PosterHolder) root.getTag()).itemId)
                && root.isShown())
            return root.requestFocus();
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++)
                if (focusCardById(g.getChildAt(i), itemId)) return true;
        }
        return false;
    }
    // 异步回调写 UI 前的存活检查：页已被 pop/替换（detached）就丢弃，不往死页加行/抢焦点
    boolean alive(View v) { return v != null && v.isAttachedToWindow(); }
    // ---------- 播放返回落点 ----------
    String topTag() {
        if (stack.isEmpty() || stack.peek().getTag() == null) return "";
        return String.valueOf(stack.peek().getTag());
    }
    // 启动播放器统一走这里：记下来源与应回的详情，退出时按记录落点。
    // 记录持久化，进程在播放中被杀（低内存电视常见）重建后也能恢复落点。
    void launchPlayer(Intent it, String source, String returnDetailId, JSONObject item) {
        try {
            JSONObject r = new JSONObject()
                .put("source", source == null ? "page" : source)
                .put("returnDetailId", returnDetailId == null ? "" : returnDetailId)
                .put("launchId", item == null ? "" : item.optString("Id"))
                .put("curId", item == null ? "" : item.optString("Id"))
                .put("curType", item == null ? "" : item.optString("Type"))
                .put("curSeriesId", item == null ? "" : item.optString("SeriesId"))
                .put("ts", System.currentTimeMillis());
            prefs.edit().putString("pendingReturn", r.toString()).apply();
        } catch (Exception ignored) {}
        try { startActivityForResult(it, REQ_PLAYER); }
        catch (Exception e) { startActivity(it); }
    }
    // 播放退出落点：详情进→回详情（刷新进度、焦点回播放按钮）；首页继续观看/Hero 直播→开对应详情；
    // 连播/手动切集→当前集详情；IPTV/本地/下载/直播/预告→回来源页原地（栈顶本就是来源页）。
    void handlePlayerReturn(Intent data) {
        resumeDirty = true; // 播放返回：继续观看允许立即更新进度/顺序
        String raw = prefs.getString("pendingReturn", "");
        if (raw.isEmpty()) return;
        prefs.edit().remove("pendingReturn").apply();
        JSONObject r;
        try { r = new JSONObject(raw); } catch (Exception e) { return; }
        if (System.currentTimeMillis() - r.optLong("ts") > 12L * 3600 * 1000) return; // 过期记录不劫持
        String source = r.optString("source", "page");
        String returnDetailId = r.optString("returnDetailId", "");
        String launchId = r.optString("launchId", "");
        // 当前条目优先用播放器回传（连播切集后是新集），进程被杀时用持久化记录
        String curId = data != null && data.hasExtra("curId") ? data.getStringExtra("curId") : r.optString("curId", "");
        String curType = data != null && data.hasExtra("curType") ? data.getStringExtra("curType") : r.optString("curType", "");
        if (curId == null) curId = "";
        if (curType == null) curType = "";
        boolean localLike = curId.equals("local") || curId.equals("iptv")
            || source.equals("iptv") || source.equals("local") || source.equals("downloads")
            || source.equals("live") || source.equals("trailer");
        if (localLike) { // 回来源页：栈顶即来源页，恢复焦点；首页则刷新继续观看
            if ("home".equals(topTag())) loadResumeRow();
            View lf = stack.isEmpty() ? null : lastFocus.get(stack.peek());
            if (lf != null && lf.isAttachedToWindow() && lf.isShown()) lf.requestFocus();
            return;
        }
        boolean changed = !curId.isEmpty() && !curId.equals(launchId);
        // 目标详情：切了集→当前集详情；没切且从详情进→原详情；首页/其他页直播→该片（集）详情
        String target = changed ? curId
            : source.equals("detail") && !returnDetailId.isEmpty() ? returnDetailId
            : !curId.isEmpty() ? curId : returnDetailId;
        if (target.isEmpty()) { if ("home".equals(topTag())) loadResumeRow(); return; }
        // 直接落详情不经首页渲染（此前延迟700ms会先闪首页）；进度已在退出时上报，详情现拉即可
        showDetail(target);
    }
    public void onBackPressed() {
        loginGen++; // 作废进行中的登录请求，防取消后被异步结果劫持
        if (stack.size() > 1) {
            View top = stack.pop(); releasePage(top); root.removeView(top);
            if ("settings".equals(top.getTag())) { showHome(); return; }
            if ("login".equals(top.getTag()) && !Api.token.isEmpty() && !Api.server.isEmpty()) { showHome(); return; }
            stack.peek().setVisibility(View.VISIBLE);
            if ("home".equals(stack.peek().getTag())) loadResumeRow();
            // 先按 itemId 找回同卡（原卡可能已被行刷新回收重绑），再退回 View 引用
            String fid = lastFocusItemId.get(stack.peek());
            View lf = lastFocus.get(stack.peek());
            if (fid != null && focusCardById(stack.peek(), fid)) { /* 已恢复 */ }
            else if (lf != null && lf.isAttachedToWindow() && lf.isShown()) lf.requestFocus();
            else stack.peek().requestFocus();
        } else if (!stack.isEmpty() && "login".equals(stack.peek().getTag())
                && !Api.token.isEmpty() && !Api.server.isEmpty()) {
            showHome();
        }
        else { // 首页根页面：双击返回才退出，防遥控器误按
            long now = System.currentTimeMillis();
            if (now - lastBackMs < 2000) super.onBackPressed();
            else { lastBackMs = now; toast("再按一次返回退出 Musely"); }
        }
    }
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        Img.trim(level); // 分级 trim，赶在 OOM 前释放图片缓存
    }
    public void onLowMemory() { super.onLowMemory(); Img.clear(); }
    void toast(String s) {
        Toast t = Toast.makeText(this, s, Toast.LENGTH_LONG);
        t.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0,
            Ui.dp(this, Ui.safeY(this) + 24)); // 安全区内不贴边（1.9.37）
        t.show();
    }
    // PIN 只存加盐哈希：每次设置生成随机盐（sha256$盐$哈希），
    // 旧固定盐哈希/明文验证通过后自动升级为随机盐格式，旧 PIN 不用重设。
    static String hashPin(String pin) {
        if (pin == null || pin.isEmpty()) return "";
        try {
            byte[] salt = new byte[16];
            new java.security.SecureRandom().nextBytes(salt);
            return "sha256$" + hex(salt) + "$" + pinDigest(salt, pin);
        } catch (Exception e) { return ""; }
    }
    static String hex(byte[] bs) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bs) sb.append(String.format(Locale.US, "%02x", b));
        return sb.toString();
    }
    static byte[] unhex(String h) {
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(h.substring(i * 2, i * 2 + 2), 16);
        return out;
    }
    static String pinDigest(byte[] salt, String pin) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        md.update(salt);
        return hex(md.digest(pin.getBytes("UTF-8")));
    }
    boolean pinMatches(String input, String stored, String prefKey) {
        if (stored == null || stored.isEmpty() || input == null) return false;
        try {
            if (stored.startsWith("sha256$")) {
                String[] parts = stored.split("\\$");
                return parts.length == 3
                    && pinDigest(unhex(parts[1]), input).equals(parts[2]);
            }
            boolean legacyOk;
            if (stored.startsWith("sha256:")) { // 旧固定盐
                byte[] d = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(("musely-pin:" + input).getBytes("UTF-8"));
                legacyOk = ("sha256:" + hex(d)).equals(stored);
            } else legacyOk = input.equals(stored); // 旧明文
            if (legacyOk) prefs.edit().putString(prefKey, hashPin(input)).apply();
            return legacyOk;
        } catch (Exception e) { return false; }
    }
    ScrollView scroll(View inner) {
        // 1.9.36 纵向锚定滚动：上下换行逐行平滑、焦点行锚定上方约 30%
        // 完整可见（栏目题随行），回顶恒 0、滚到底钳制，不整页跳动
        ScrollView s = new Ui.AnchoredScrollView(this); s.setFillViewport(true); s.addView(inner);
        s.setClipChildren(false); s.setClipToPadding(false); // 焦点放大不被裁切
        return s;
    }

    // ---------- 登录 ----------
    void showLogin() { showLogin(false); }
    void showLogin(boolean adding) {
        final boolean hasSession = !Api.token.isEmpty() && !Api.server.isEmpty();
        LinearLayout rootL = Ui.row(this);
        rootL.setTag("login");
        rootL.setPadding(Ui.dp(this, Math.max(64, Ui.safeX(this))), Ui.dp(this, Math.max(48, Ui.safeY(this))), Ui.dp(this, Math.max(64, Ui.safeX(this))), Ui.dp(this, Math.max(48, Ui.safeY(this))));
        // 左：大图标 + 类型名 + 说明
        LinearLayout left = Ui.col(this);
        left.setGravity(Gravity.CENTER);
        TextView icon = Ui.text(this, "M", 96, Ui.ACCENT, true);
        icon.setGravity(Gravity.CENTER);
        icon.setBackground(Ui.round(Ui.CARD, 28, this));
        left.addView(icon, Ui.lp(Ui.dp(this, 200), Ui.dp(this, 200)));
        TextView typeName = Ui.text(this, "Emby", 34, Ui.TEXT, true);
        left.addView(typeName,
            Ui.lpm(-2, -2, 0, Ui.dp(this, 24), 0, Ui.dp(this, 10)));
        TextView desc = Ui.text(this, "添加你的 Emby / Jellyfin 服务器\n海报墙影库 · 电视大屏播放\n直连优先，解码失败自动转码", 16, Ui.SUB, false);
        desc.setGravity(Gravity.CENTER); desc.setLineSpacing(0, 1.4f);
        left.addView(desc);
        int screenDp = (int) (getResources().getDisplayMetrics().widthPixels / getResources().getDisplayMetrics().density);
        int leftW = Math.max(240, Math.min(420, screenDp * 32 / 100));
        rootL.addView(left, Ui.lp(Ui.dp(this, leftW), -1));
        // 右：表单
        LinearLayout col = Ui.col(this);
        col.setGravity(Gravity.CENTER_VERTICAL);
        col.setPadding(Ui.dp(this, 56), 0, 0, 0);
        col.addView(Ui.text(this, "添加资源", 26, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 18)));
        LinearLayout typeRow = Ui.row(this);
        final String[] srvType = {adding ? "emby" : Api.serverType};
        Button typeEmby = Ui.button(this, "Emby");
        Button typeJelly = Ui.button(this, "Jellyfin");
        Runnable paintType = () -> {
            boolean jf = srvType[0].equals("jellyfin");
            typeEmby.setText((jf ? "○ " : "● ") + "Emby");
            typeJelly.setText((jf ? "● " : "○ ") + "Jellyfin");
            typeName.setText(jf ? "Jellyfin" : "Emby");
        };
        typeEmby.setOnClickListener(v -> { srvType[0] = "emby"; paintType.run(); });
        typeJelly.setOnClickListener(v -> { srvType[0] = "jellyfin"; paintType.run(); });
        paintType.run();
        typeRow.addView(typeEmby, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 12), 0));
        typeRow.addView(typeJelly, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 12), 0));
        typeRow.addView(Ui.text(this, "服务器类型", 14, Ui.SUB, false));
        col.addView(typeRow, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 16)));
        EditText name = Ui.input(this, "服务器名称（可选，如：家里 NAS）", false);
        // 协议 / 地址 / 端口 分开填，预填 https + 443
        final boolean[] https = {true};
        LinearLayout addrRow = Ui.row(this);
        Button proto = Ui.button(this, "https://");
        EditText server = Ui.input(this, "服务器地址，如 emby.example.com", false);
        EditText port = Ui.input(this, "端口", false);
        port.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
        port.setText("443");
        proto.setOnClickListener(v -> {
            https[0] = !https[0];
            proto.setText(https[0] ? "https://" : "http://");
            String cur = port.getText().toString().trim();
            if (https[0] && (cur.equals("8096") || cur.isEmpty())) port.setText("443");
            if (!https[0] && (cur.equals("443") || cur.isEmpty())) port.setText("8096");
        });
        addrRow.addView(proto, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 10), 0));
        LinearLayout.LayoutParams serverLp = new LinearLayout.LayoutParams(0, -2, 1f);
        serverLp.setMargins(0, 0, Ui.dp(this, 10), 0);
        addrRow.addView(server, serverLp);
        addrRow.addView(Ui.text(this, ":", 20, Ui.SUB, true), Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 10), 0));
        addrRow.addView(port, Ui.lp(Ui.dp(this, 110), -2));
        EditText user = Ui.input(this, "用户名", false);
        LinearLayout passRow = Ui.row(this);
        EditText pass = Ui.input(this, "密码", true);
        Button eye = Ui.button(this, "👁 显示");
        final boolean[] passShown = {false};
        eye.setOnClickListener(v -> {
            passShown[0] = !passShown[0];
            pass.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | (passShown[0] ? android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                                : android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD));
            pass.setSelection(pass.getText().length());
            eye.setText(passShown[0] ? "🙈 隐藏" : "👁 显示");
        });
        LinearLayout.LayoutParams passLp = new LinearLayout.LayoutParams(0, -2, 1f);
        passLp.setMargins(0, 0, Ui.dp(this, 12), 0);
        passRow.addView(pass, passLp);
        passRow.addView(eye, Ui.lp(Ui.dp(this, 130), -2));
        // 地址智能识别：失焦即规范化回填（剥协议头/端口/尾斜杠，子路径保留）
        Runnable normalizeAddr = () -> {
            ServerAddress p = ServerAddress.parse(
                server.getText().toString(), https[0], port.getText().toString());
            if (p == null) return;
            https[0] = p.https;
            proto.setText(p.https ? "https://" : "http://");
            if (!server.getText().toString().equals(p.display())) server.setText(p.display());
            port.setText(String.valueOf(p.port));
        };
        server.setOnFocusChangeListener((v, hasFocus) -> {
            // 组合而非覆盖 Ui.input 的焦点描边
            android.graphics.drawable.GradientDrawable g = Ui.round(Ui.CARD, Ui.R_MD, this);
            g.setStroke(Ui.dp(this, hasFocus ? 3 : 1), hasFocus ? 0xFFFFFFFF : Ui.STROKE); // 焦点统一白描边
            server.setBackground(g);
            if (!hasFocus) normalizeAddr.run();
        });
        // 回填已保存服务器（添加新服务器时保持空白，避免误改当前服务器）：拆协议/主机/端口/路径
        if (!adding && !Api.server.isEmpty()) {
            // 已保存 URL 无显式端口时按协议标准端口回填（http=80），不套 Emby 8096 猜测
            ServerAddress p = ServerAddress.parse(Api.server, https[0],
                Api.server.startsWith("http://") ? "80" : "443");
            if (p != null) {
                https[0] = p.https;
                proto.setText(p.https ? "https://" : "http://");
                server.setText(p.display());
                port.setText(String.valueOf(p.port));
            } else server.setText(Api.server);
        }
        if (!adding && !Api.userName.isEmpty()) user.setText(Api.userName);
        if (!adding && !Api.serverName.isEmpty() && !Api.serverName.matches("[0-9a-fA-F-]{20,}"))
            name.setText(Api.serverName);
        int formDp = Math.max(320, Math.min(620, screenDp - 128 - leftW - 56));
        int w = Ui.dp(this, formDp);
        col.addView(name, Ui.lpm(w, -2, 0, 0, 0, Ui.dp(this, 14)));
        col.addView(addrRow, Ui.lpm(w, -2, 0, 0, 0, Ui.dp(this, 14)));
        col.addView(user, Ui.lpm(w, -2, 0, 0, 0, Ui.dp(this, 14)));
        col.addView(passRow, Ui.lpm(w, -2, 0, 0, 0, Ui.dp(this, 22)));
        LinearLayout btnRow = Ui.row(this);
        Button login = Ui.button(this, "保存并登录");
        Button cancel = Ui.button(this, "取消");
        int btnW = Math.max(140, (formDp - 16) / 2);
        btnRow.addView(login, Ui.lpm(Ui.dp(this, btnW), -2, 0, 0, Ui.dp(this, 16), 0));
        btnRow.addView(cancel, Ui.lp(Ui.dp(this, btnW), -2));
        col.addView(btnRow, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 12)));
        TextView msg = Ui.text(this, "", 15, 0xFFFF7A7A, false);
        col.addView(msg);
        cancel.setOnClickListener(v -> {
            loginGen++;
            if (!Api.token.isEmpty() && !Api.server.isEmpty()) showHome();
            else { server.setText(""); user.setText(""); pass.setText(""); name.setText(""); port.setText(https[0] ? "443" : "8096"); }
        });
        final boolean[] emptyPassConfirmed = {false};
        final boolean[] httpWarnConfirmed = {false};
        pass.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) { emptyPassConfirmed[0] = false; }
            public void afterTextChanged(android.text.Editable s) {}
        });
        login.setOnClickListener(v -> {
            // 保存前先智能识别地址并回填规范化显示（粘贴完整 URL 也能对）
            normalizeAddr.run();
            ServerAddress parsed = ServerAddress.parse(
                server.getText().toString(), https[0], port.getText().toString());
            final String targetType = srvType[0];
            final String targetUser = user.getText().toString().trim();
            if (parsed == null || targetUser.isEmpty()) {
                msg.setText(parsed == null ? "请填写有效的服务器地址" : "请填写用户名"); return;
            }
            if (pass.getText().toString().isEmpty() && !emptyPassConfirmed[0]) {
                // 空密码先明确提示，别让服务器 401 误导成地址/账号问题；无密码账号再点一次即可
                emptyPassConfirmed[0] = true;
                msg.setText("未填密码：请先填写密码（如账号确实无密码，再点一次「保存并登录」）");
                pass.requestFocus();
                return;
            }
            if (OriginLogic.isHttp(parsed.url()) && !httpWarnConfirmed[0]) {
                // http 明文登录警告：账号密码与 token 在网络上明文传输
                httpWarnConfirmed[0] = true;
                msg.setText("警告：当前是 http 明文连接，账号密码与令牌将明文传输，"
                    + "局域网外不建议使用。确认继续请再点一次「保存并登录」");
                return;
            }
            // 隔离登录：先用局部变量向目标服务器验证，成功后才切换当前会话；
            // 失败/取消不触碰 Api.server/token，当前服务器不会掉线
            final String targetServer = parsed.url();
            msg.setText("登录中…");
            login.setEnabled(false);
            final int gen = ++loginGen;
            Api.authenticate(targetServer, targetUser, pass.getText().toString(), new Api.Cb() {
                public void ok(JSONObject o) {
                    if (gen != loginGen) return;
                    JSONObject u0 = o.optJSONObject("User");
                    if (u0 == null || u0.optString("Id").isEmpty()) {
                        login.setEnabled(true);
                        msg.setText("登录失败：服务器未返回用户 ID");
                        return;
                    }
                    Api.server = o.optString("_resolvedServer", targetServer);
                    Api.serverType = targetType;
                    Api.token = o.optString("AccessToken");
                    JSONObject u = o.optJSONObject("User");
                    Api.userId = u == null ? "" : u.optString("Id");
                    Api.userName = targetUser;
                    String nm = name.getText().toString().trim();
                    Api.serverName = nm.isEmpty() ? o.optString("ServerId", "") : nm;
                    Api.save(MainActivity.this);
                    showHome();
                }
                public void err(String m) {
                    if (gen != loginGen) return;
                    login.setEnabled(true);
                    msg.setText("登录失败：" + m + (hasSession ? "（当前服务器未受影响，取消可返回）" : ""));
                }
            });
        });
        rootL.addView(col, Ui.lp(0, -1));
        ((LinearLayout.LayoutParams) col.getLayoutParams()).weight = 1;
        if (adding && hasSession) push(rootL); else replace(rootL);
        server.requestFocus();
    }

    static String buildServerUrl(boolean https, String addr, String portStr) {
        ServerAddress p = ServerAddress.parse(addr, https, portStr);
        return p != null ? p.url() : (https ? "https://" : "http://") + addr.trim();
    }

    // ---------- 首页（Cuvee 式：搜索左 / 导航居中 / 设置右，继续观看 + 我的媒体）----------
    void showHome() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(48, Ui.safeY(this))));
        LinearLayout bar = Ui.row(this);
        Button search = Ui.navButton(this, "\u2315", false);
        search.setTextSize(22); search.setPadding(Ui.dp(this, 10), 0, Ui.dp(this, 10), 0);
        bar.addView(search);
        View spacerL = new View(this); bar.addView(spacerL, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) spacerL.getLayoutParams()).weight = 1;
        LinearLayout navRow = Ui.row(this); // Cuvee 文字导航居中，无 MUSELY 字标、无金色胶囊
        Button navHome = Ui.navButton(this, "首页", true);
        Button navMovie = Ui.navButton(this, "电影", false);
        Button navSeries = Ui.navButton(this, "剧集", false);
        Button navFav = Ui.navButton(this, "收藏", false);
        Button navRes = Ui.navButton(this, "资源", false);
        for (Button nb : new Button[]{navHome, navMovie, navSeries, navFav, navRes})
            navRow.addView(nb, Ui.lpm(-2, -2, Ui.dp(this, 3), 0, Ui.dp(this, 3), 0)); // 间距足够不重叠
        bar.addView(navRow);
        navHome.setOnClickListener(v -> { resumeDirty = true; showHome(); }); // 点首页=显式刷新
        navMovie.setOnClickListener(v -> showAggregate("Movie", "电影"));
        navSeries.setOnClickListener(v -> showAggregate("Series", "剧集"));
        navFav.setOnClickListener(v -> showFavorites());
        navRes.setOnClickListener(v -> showResources());
        View spacer = new View(this); bar.addView(spacer, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) spacer.getLayoutParams()).weight = 1;
        Button settings = Ui.navButton(this, "⚙", false);
        settings.setTextSize(20);
        bar.addView(settings);
        col.addView(bar);
        search.setOnClickListener(v -> showSearch());
        settings.setOnClickListener(v -> showSettings());
        // 原「更多」菜单挂设置长按，顶栏保持 Cuvee 三区不堆按钮
        settings.setOnLongClickListener(v -> { showHomeMoreMenu(); return true; });

        // 首页三段（Cuvee 图）：继续观看 → 我的媒体 → 各库分类海报行。无 Hero 轮播。
        final int gen = ++homeGen;
        LinearLayout rows = Ui.col(this);
        col.addView(rows, Ui.lpm(-1, -2, 0, Ui.dp(this, 20), 0, 0));
        // 首页确定性焦点链：顶栏七项 + 各横排行，行异步到达后逐次重接线，
        // 不靠几何寻焦（向下曾丢焦点/落到屏外卡，继续观看无法选择）
        homeNav = java.util.Arrays.asList(search, navHome, navMovie, navSeries, navFav, navRes, settings);
        homeRowsRoot = rows;
        wireHomeFocus();
        if (Settings.homeBigPoster(this)) { // 首页大海报（通用设置，默认关）：最新一部大图，点开详情
            LinearLayout bigSlot = Ui.col(this);
            rows.addView(bigSlot);
            Api.get("/Users/" + Api.userId + "/Items?Recursive=true&IncludeItemTypes=Movie,Series&Limit=1"
                + "&SortBy=DateCreated&SortOrder=Descending&Fields=BackdropImageTags,ImageTags,ProductionYear,CommunityRating",
                new Api.Cb() {
                    public void ok(JSONObject o) {
                        if (gen != homeGen || !alive(bigSlot)) return;
                        JSONArray items = Ui.arr(o, "Items");
                        if (items.length() == 0) return;
                        JSONObject it = items.optJSONObject(0);
                        FrameLayout big = new FrameLayout(MainActivity.this);
                        big.setTag("homeBig");
                        big.setFocusable(true); big.setClickable(true); Ui.hoverFocus(big);
                        ImageView iv = new ImageView(MainActivity.this);
                        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        Img.load(iv, Api.imgTag(it, "Backdrop", 1280), Api.img(it.optString("Id"), "Primary", 800));
                        big.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                        TextView bt = Ui.text(MainActivity.this, it.optString("Name"), 34, 0xFFFFFFFF, true);
                        bt.setShadowLayer(8, 0, 2, 0xAA000000);
                        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.LEFT);
                        blp.setMargins(Ui.dp(MainActivity.this, 28), 0, 0, Ui.dp(MainActivity.this, 22));
                        big.addView(bt, blp);
                        big.setOnClickListener(v -> showDetail(it.optString("Id")));
                        bigSlot.addView(big, Ui.lpm(-1, Ui.dp(MainActivity.this, 360), 0, 0, 0, Ui.dp(MainActivity.this, 24)));
                        wireHomeFocus();
                    }
                    public void err(String m) {}
                });
        }
        resumeHolder = Ui.col(this);
        rows.addView(resumeHolder);
        loadResumeRow();
        LinearLayout mediaSlot = Ui.col(this); // 我的媒体库卡行（Views 回来填充）
        rows.addView(mediaSlot);
        LinearLayout libraryRowsSlot = Ui.col(this); // 各库分类海报行（我的媒体下方，Cuvee 图）
        rows.addView(libraryRowsSlot);
        LinearLayout skeleton = Ui.col(this);
        skeleton.addView(Ui.skeletonRow(this, 4));
        mediaSlot.addView(skeleton);
        Api.get("/Users/" + Api.userId + "/Views", new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != homeGen || !alive(mediaSlot)) return;
                mediaSlot.removeView(skeleton);
                addLibraryRow(mediaSlot, Ui.arr(o, "Items"), gen);
                addHomeLibraryRows(libraryRowsSlot, Ui.arr(o, "Items"), gen);
                wireHomeFocus();
                if (mediaSlot.getChildCount() == 0)
                    mediaSlot.addView(Ui.empty(MainActivity.this, "没有找到媒体库", "检查服务器上的媒体库设置后重试"));
            }
            public void err(String m) {
                if (gen != homeGen || !alive(mediaSlot)) return;
                mediaSlot.removeView(skeleton);
                mediaSlot.addView(Ui.empty(MainActivity.this, "连接服务器失败",
                    m + "\n检查服务器地址与网络后重试"));
                Button retry = Ui.primaryButton(MainActivity.this, "重新加载");
                retry.setOnClickListener(v -> showHome());
                LinearLayout rc = Ui.row(MainActivity.this);
                rc.setGravity(Gravity.CENTER_HORIZONTAL);
                rc.addView(retry);
                mediaSlot.addView(rc);
                retry.requestFocus();
            }
        });
        if (Settings.autoUpdate(this) && !autoUpdateChecked
                && !prefs.getString("updateUrl", "").isEmpty()) {
            autoUpdateChecked = true; checkUpdate(false);
        }
        ScrollView homePage = scroll(col); homePage.setTag("home");
        replace(homePage);
        homePage.post(() -> { homePage.scrollTo(0, 0); navHome.requestFocus(); homePage.scrollTo(0, 0); });
    }
    void showHomeMoreMenu() {
        new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(Api.userName + " @ " + Api.server.replaceFirst("https?://", ""))
            .setItems(new String[]{"切换服务器", "分类 / 排序浏览", "随机播放", "播放历史", "直播 TV", "IPTV 播放列表", "离线下载", "本地文件",
                    hideUnlocked ? "锁定隐藏空间" : "解锁隐藏空间", "退出登录"},
                (d, w) -> {
                    if (w == 0) showServerSwitch(); else if (w == 1) openFirstLibrary();
                    else if (w == 2) randomPlay(); else if (w == 3) showHistory();
                    else if (w == 4) showLiveTv(); else if (w == 5) showIptv();
                    else if (w == 6) showDownloads(); else if (w == 7) pickLocalFile();
                    else if (w == 8) unlockHideSpace(null);
                    else { hideUnlocked = false; pinUnlocked = false; Api.logout(this); showLogin(); }
                }).show();
    }

    // Lenna 图二左上圆形图标：玻璃圆 + 金色菱形播放标（Musely 品牌色，不抄 Lenna 绿标）
    // Emby 风格服务器图标（自绘近似：绿色渐变圆 + 白色播放三角，不使用商标素材）
    FrameLayout serverIcon(int sizeDp) {
        FrameLayout icon = new FrameLayout(this);
        android.graphics.drawable.GradientDrawable circle = new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
            new int[]{0xFF52B54B, 0xFF2E8B3A, 0xFF1F6B2E});
        circle.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        circle.setStroke(Ui.dp(this, 1), 0x66FFFFFF);
        icon.setBackground(circle);
        icon.setElevation(Ui.dp(this, 6));
        TextView play = Ui.text(this, "\u25B6", sizeDp * 0.40f, 0xFFFFFFFF, true);
        play.setGravity(Gravity.CENTER);
        play.setPadding(Ui.dp(this, Math.max(2, sizeDp / 12)), 0, 0, 0);
        icon.addView(play, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        return icon;
    }
    void showServerSwitch() {
        JSONArray servers = Api.serverList(this);
        if (servers.length() == 0) { toast("暂无已保存服务器"); return; }
        LinearLayout panel = Ui.col(this);
        panel.setBackground(Ui.glassCard(this, 28));
        panel.setPadding(Ui.dp(this, 28), Ui.dp(this, 24), Ui.dp(this, 28), Ui.dp(this, 24));
        panel.setElevation(Ui.dp(this, 16));
        LinearLayout head = Ui.row(this);
        head.addView(serverIcon(48), Ui.lp(Ui.dp(this, 48), Ui.dp(this, 48)));
        LinearLayout headTx = Ui.col(this);
        headTx.addView(Ui.text(this, "切换服务器", 24, Ui.TEXT, true));
        headTx.addView(Ui.text(this, "选择要连接的媒体服务器", 14, Ui.SUB, false),
            Ui.lpm(-2, -2, 0, Ui.dp(this, 4), 0, 0));
        head.addView(headTx, Ui.lpm(-2, -2, Ui.dp(this, 16), 0, 0, 0));
        panel.addView(head, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 18)));
        LinearLayout list = Ui.col(this);
        final android.app.AlertDialog[] dlg = new android.app.AlertDialog[1];
        View firstFocus = null;
        for (int i = 0; i < servers.length(); i++) {
            JSONObject o = servers.optJSONObject(i);
            if (o == null) continue;
            boolean cur = o.optString("server").equals(Api.server)
                && o.optString("userName").equals(Api.userName);
            String name = o.optString("serverName");
            if (name.isEmpty()) name = o.optString("server").replaceFirst("https?://", "");
            LinearLayout row = Ui.row(this);
            row.setFocusable(true); row.setClickable(true);
            row.setBackground(cur ? Ui.selectedCapsule(this) : Ui.glass(this, 20));
            row.setPadding(Ui.dp(this, 16), Ui.dp(this, 14), Ui.dp(this, 20), Ui.dp(this, 14));
            row.addView(serverIcon(44), Ui.lp(Ui.dp(this, 44), Ui.dp(this, 44)));
            LinearLayout tx = Ui.col(this);
            TextView nm = Ui.text(this, name, 20, cur ? Ui.FOCUS_TX : Ui.TEXT, true);
            nm.setSingleLine(true); nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tx.addView(nm);
            String sub = o.optString("userName")
                + (o.has("movieCount") ? " · 电影 " + o.optLong("movieCount") + " · 剧集 " + o.optLong("seriesCount") : "");
            TextView sb = Ui.text(this, sub, 14, cur ? 0xFF5A4310 : Ui.SUB, false);
            sb.setSingleLine(true); sb.setEllipsize(android.text.TextUtils.TruncateAt.END);
            tx.addView(sb, Ui.lpm(-2, -2, 0, Ui.dp(this, 4), 0, 0));
            LinearLayout.LayoutParams txLp = Ui.lp(0, -2); txLp.weight = 1;
            txLp.setMargins(Ui.dp(this, 16), 0, Ui.dp(this, 12), 0);
            row.addView(tx, txLp);
            TextView check = Ui.text(this, cur ? "✓" : "", 26, cur ? Ui.FOCUS_TX : Ui.ACCENT, true);
            row.addView(check);
            row.setOnFocusChangeListener((v, f) -> {
                row.setBackground(f ? Ui.round(Ui.FOCUS_BG, 20, this)
                    : (cur ? Ui.selectedCapsule(this) : Ui.glass(this, 20)));
                nm.setTextColor(f || cur ? Ui.FOCUS_TX : Ui.TEXT);
                sb.setTextColor(f ? 0xFF55555F : (cur ? 0xFF5A4310 : Ui.SUB));
                check.setTextColor(f || cur ? Ui.FOCUS_TX : Ui.ACCENT);
                Ui.focusFx(row, f, this);
            });
            row.setOnClickListener(v -> {
                if (dlg[0] != null) dlg[0].dismiss();
                if (cur) { toast("已是当前服务器"); return; }
                if (Api.switchServer(this, o)) { toast("已切换，重新加载首页"); showHome(); }
                else toast("该服务器登录信息已失效，请重新添加");
            });
            list.addView(row, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 12)));
            if (firstFocus == null || cur) firstFocus = row;
        }
        ScrollView sv = new Ui.AnchoredScrollView(this);
        sv.addView(list);
        int maxH = Ui.dp(this, Math.min(520, Ui.screenHDp(this) - 220));
        panel.addView(sv, Ui.lp(Ui.dp(this, Math.min(640, Ui.screenWDp(this) - 160)), Math.min(maxH, Ui.dp(this, 92) * servers.length())));
        dlg[0] = new android.app.AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setView(panel).create();
        if (dlg[0].getWindow() != null) {
            dlg[0].getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dlg[0].getWindow().setDimAmount(0.55f);
        }
        dlg[0].show();
        if (firstFocus != null) { View ff = firstFocus; ff.post(ff::requestFocus); }
    }
    // 继续观看签名：条目 Id 序 + 续播位置 + 隐藏集，任一变化才算内容变
    String resumeSig(JSONArray items) {
        StringBuilder sb = new StringBuilder();
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            JSONObject ud = it.optJSONObject("UserData");
            sb.append(it.optString("Id")).append(':')
              .append(ud == null ? 0 : ud.optLong("PlaybackPositionTicks")).append(';');
        }
        sb.append('|').append(hideUnlocked ? "U" : prefs.getString("hiddenIds", ""));
        return sb.toString();
    }
    String[] resumeIds(JSONArray items) {
        java.util.List<String> ids = new ArrayList<>();
        if (items != null) for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it != null && !it.optString("Id").isEmpty()) ids.add(it.optString("Id"));
        }
        return ids.toArray(new String[0]);
    }
    // 渲染继续观看行：同 holder 同签名直接跳过（零重建/零图片重载/零闪烁）；
    // 焦点在行内时按 Id 找回同卡，原卡消失落首卡，绝不丢焦点。
    void renderResumeRow(LinearLayout holder, JSONArray items) {
        String sig = resumeSig(items);
        if (holder == resumeRenderedHolder && sig.equals(resumeRenderedSig)
                && holder.getChildCount() > 0) return;
        boolean focusInside = isDescendant(holder, getCurrentFocus());
        String fid = focusInside ? focusedItemId() : null;
        clearHolder(holder);
        if (items != null && items.length() > 0) addResumeRow(holder, items);
        resumeRenderedHolder = holder; resumeRenderedSig = sig;
        wireHomeFocus(); // 新卡接进首页焦点链（顶栏向下/行间上下）
        if (focusInside) {
            boolean restored = fid != null && focusCardById(holder, fid);
            if (!restored) {
                View first = firstFocusableIn(holder);
                if (first != null) first.requestFocus();
                else if (homeNav != null && homeNav.size() > 1) homeNav.get(1).requestFocus();
            }
        }
    }
    // 继续观看稳定性（1.9.38）：此前每次进首页/onResume/返回都异步重拉并
    // 整行重建，用户从顶栏一下来正好撞上响应到达，内容当面换掉/重排/闪图。
    // 改缓存优先：有缓存同步渲染（行位置与内容进页即定），后台拉新数据
    // 只更新缓存不换正在看的列表；仅 resumeDirty（播放返回/切服务器/
    // 显式刷新/移除进度）或无缓存时立即渲染新列表。焦点移动零刷新。
    void loadResumeRow() {
        final LinearLayout holder = resumeHolder;
        if (holder == null || !Settings.showResumeRow(this)) return;
        String key = Api.server + "|" + Api.userId;
        if (!key.equals(resumeCacheKey)) { // 切服务器/换账号：旧缓存作废
            resumeCacheKey = key; resumeCache = null;
            resumeRenderedSig = ""; resumeRenderedHolder = null; resumeDirty = true;
        }
        if (resumeCache != null) renderResumeRow(holder, resumeCache);
        if (resumeFetching) return; // 在途请求不叠加
        resumeFetching = true;
        final int gen = ++resumeGen;
        final boolean dirtyAtFetch = resumeDirty;
        // 稳定排序（最近播放倒序）取 40 条去重后展示 20；返回后与缓存
        // 稳定合并（新条目在前、旧条目保序），服务器序抖动不换位。
        Api.get("/Users/" + Api.userId + "/Items?Filters=IsResumable&Recursive=true&Limit=40"
            + "&SortBy=DatePlayed&SortOrder=Descending"
            + "&Fields=PrimaryImageAspectRatio,UserData,CommunityRating,ProductionYear,RunTimeTicks,SeriesName,SeriesId,ParentIndexNumber,IndexNumber,BackdropImageTags,ImageTags", new Api.Cb() {
            public void ok(JSONObject o) {
                resumeFetching = false;
                JSONArray fresh = dedupResume(Ui.arr(o, "Items"));
                // 稳定合并：按 stableResumeOrder 重排 fresh（新在前、旧保序）
                if (resumeCache != null) {
                    String[] order = FocusLogic.stableResumeOrder(
                        resumeIds(resumeCache), resumeIds(fresh));
                    java.util.Map<String, JSONObject> byId = new HashMap<>();
                    for (int i = 0; i < fresh.length(); i++) {
                        JSONObject it = fresh.optJSONObject(i);
                        if (it != null) byId.put(it.optString("Id"), it);
                    }
                    JSONArray merged = new JSONArray();
                    for (String id : order) {
                        JSONObject it = byId.get(id);
                        if (it != null) merged.put(it);
                    }
                    fresh = merged;
                }
                boolean sigChanged = !resumeSig(fresh).equals(resumeRenderedSig);
                resumeCache = fresh;
                if (gen != resumeGen || holder != resumeHolder || !alive(holder)) {
                    resumeDirty = false; return; // 过期响应只进缓存，下次进首页生效
                }
                int decision = FocusLogic.resumeRenderDecision(
                    holder == resumeRenderedHolder && holder.getChildCount() > 0,
                    sigChanged, dirtyAtFetch || resumeDirty);
                resumeDirty = false;
                if (decision == FocusLogic.RESUME_RENDER) renderResumeRow(holder, fresh);
                // SKIP/DEFER：当前展示不动，用户正看的列表绝不当面变化
            }
            public void err(String m) { resumeFetching = false; }
        });
    }
    // 顶栏电影/剧集：全库聚合（Cuvee 式），不带 ParentId 跨所有库服务器真查，
    // IncludeItemTypes 定类 + StartIndex/Limit 分页 + TotalRecordCount 显示总数；
    // 库内页分类仍走 showLibrary 本库查询，两者互不影响。
    String aggSort = "DateCreated", aggFilter = "", aggGenre = "", aggYear = "";
    int aggGen = 0;
    void showAggregate(String itemType, String label) { showAggregate(itemType, label, false); }
    void showAggregate(String itemType, String label, boolean replaceTop) {
        aggSort = "DateCreated"; aggFilter = ""; aggGenre = ""; aggYear = "";
        final int gen = ++aggGen;
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        LinearLayout titleRow = Ui.row(this);
        titleRow.addView(Ui.text(this, label, 28, Ui.TEXT, true));
        View tsp = new View(this); titleRow.addView(tsp, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) tsp.getLayoutParams()).weight = 1;
        TextView totalView = Ui.text(this, "统计中…", 18, Ui.ACCENT, true);
        titleRow.addView(totalView, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        Button filterBtn = Ui.button(this, "筛选 ▴");
        titleRow.addView(filterBtn);
        col.addView(titleRow, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 12)));
        LinearLayout gridHolder = Ui.col(this);
        LinearLayout rowA = Ui.row(this);
        String[] sortLabels = {"最新", "评分", "年份", "名称"};
        String[] sortVals = {"DateCreated", "CommunityRating,SortName", "ProductionYear,SortName", "SortName"};
        View sortRow = capsuleRow("排序", sortLabels, 0, i -> {
            aggSort = sortVals[i];
            loadAggregateGrid(gridHolder, itemType, label, totalView, gen);
        });
        rowA.addView(sortRow, new LinearLayout.LayoutParams(0, -2, 1.4f));
        String[] filtLabels = {"全部", "未看", "已看", "收藏"};
        String[] filtVals = {"", "IsUnplayed", "IsPlayed", "IsFavorite"};
        View filtRow = capsuleRow("状态", filtLabels, 0, i -> {
            aggFilter = filtVals[i];
            loadAggregateGrid(gridHolder, itemType, label, totalView, gen);
        });
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1.1f); lp.leftMargin = Ui.dp(this, 18); rowA.addView(filtRow, lp); }
        // 筛选面板（Cuvee 式）：排序/状态/类型/年代收进玻璃面板，可折叠
        LinearLayout filterPanel = Ui.col(this);
        filterPanel.setBackground(Ui.glass(this, 24));
        filterPanel.setPadding(Ui.dp(this, 20), Ui.dp(this, 14), Ui.dp(this, 20), Ui.dp(this, 14));
        filterPanel.addView(rowA, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 8)));
        LinearLayout facetHolder = Ui.col(this);
        facetHolder.addView(Ui.text(this, "类型 / 年代加载中…", 14, Ui.SUB, false));
        filterPanel.addView(facetHolder);
        col.addView(filterPanel, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 4)));
        filterBtn.setOnClickListener(v -> {
            boolean show = filterPanel.getVisibility() != View.VISIBLE;
            filterPanel.setVisibility(show ? View.VISIBLE : View.GONE);
            filterBtn.setText(show ? "筛选 ▴" : "筛选 ▾");
        });
        col.addView(gridHolder, Ui.lpm(-1, -2, 0, Ui.dp(this, 8), 0, 0));
        if (replaceTop && !stack.isEmpty()) {
            View old = stack.pop(); releasePage(old); root.removeView(old);
        }
        push(scroll(col));
        loadAggregateGrid(gridHolder, itemType, label, totalView, gen);
        loadAggregateFacets(itemType, label, facetHolder, gridHolder, totalView, gen);
    }
    void loadAggregateGrid(LinearLayout holder, String itemType, String label,
            TextView totalView, int gen) {
        if (gen != aggGen) return;
        boolean refilter = countGridCards(holder) > 0;
        int keepH = holder.getHeight();
        clearHolder(holder);
        if (refilter && keepH > 0) holder.setMinimumHeight(keepH); // 重载期保高，页面不塌陷跳位
        holder.addView(Ui.skeletonRow(this, 7));
        totalView.setText("统计中…");
        final String sort = aggSort, filter = aggFilter, genre = aggGenre, year = aggYear;
        GridState st = newGrid(holder, startIdx ->
            "/Users/" + Api.userId + "/Items?Recursive=true&IncludeItemTypes=" + itemType
            + "&SortBy=" + sort + (sort.equals("SortName") ? "" : "&SortOrder=Descending")
            + (filter.isEmpty() ? "" : "&Filters=" + filter)
            + (genre.isEmpty() ? "" : "&Genres=" + Api.enc(genre))
            + (year.isEmpty() ? "" : "&Years=" + year)
            + "&StartIndex=" + startIdx + "&Limit=" + GRID_PAGE
            + "&Fields=CommunityRating,ProductionYear,UserData,RecursiveItemCount,ImageTags,BackdropImageTags",
            () -> {
                if (gen != aggGen || !alive(holder)) return;
                totalView.setText("0 部" + label);
                boolean filtered = !aggFilter.isEmpty() || !aggGenre.isEmpty() || !aggYear.isEmpty();
                holder.addView(Ui.text(this,
                    filtered ? "无符合内容" : "服务器上没有" + label, 18, Ui.TEXT, true),
                    Ui.lpm(-2, -2, 0, Ui.dp(this, 20), 0, Ui.dp(this, 12)));
                if (filtered) {
                    Button clear = Ui.button(this, "清除筛选");
                    clear.setOnClickListener(v -> showAggregate(itemType, label, true));
                    holder.addView(clear);
                    clear.requestFocus();
                }
            });
        st.focusFirst = refilter;
        st.onTotal = total -> {
            if (gen == aggGen && alive(totalView)) totalView.setText(total + " 部" + label);
        };
        fetchGridPage(holder, st);
    }
    // 聚合分面走服务器 /Genres /Years（按 IncludeItemTypes 定类），不扫全库条目；
    // 端点失败只收起分面行，网格照常。地区参数部分服务器不认且全库扫描太重，聚合页不设地区。
    void loadAggregateFacets(String itemType, String label, LinearLayout facetHolder,
            LinearLayout gridHolder, TextView totalView, int gen) {
        final String[] genreLabels = {null};
        final String[] yearLabels = {null};
        final int[] pending = {2};
        Runnable build = () -> {
            if (--pending[0] > 0 || gen != aggGen || !alive(facetHolder)) return;
            clearHolder(facetHolder);
            if (genreLabels[0] != null && !genreLabels[0].isEmpty()) {
                String[] vals = genreLabels[0].split("\n");
                String[] labels = new String[vals.length + 1];
                labels[0] = "全部";
                System.arraycopy(vals, 0, labels, 1, vals.length);
                facetHolder.addView(capsuleRow("类型", labels, 0, i -> {
                    aggGenre = i == 0 ? "" : vals[i - 1];
                    loadAggregateGrid(gridHolder, itemType, label, totalView, gen);
                }), Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 8)));
            }
            if (yearLabels[0] != null && !yearLabels[0].isEmpty()) {
                // 年代分组（Cuvee 式）：2020年代/2010年代…，Years 传该年代全部年份逗号列表服务器真查
                java.util.TreeMap<Integer, StringBuilder> decades = new java.util.TreeMap<>(Collections.reverseOrder());
                for (String ys : yearLabels[0].split("\n")) {
                    try {
                        int y = Integer.parseInt(ys.trim());
                        int d = y / 10 * 10;
                        StringBuilder sb = decades.computeIfAbsent(d, k -> new StringBuilder());
                        if (sb.length() > 0) sb.append(",");
                        sb.append(y);
                    } catch (Exception ignored) {}
                }
                String[] dvals = new String[decades.size()];
                String[] labels = new String[decades.size() + 1];
                labels[0] = "全部";
                int di = 0;
                for (java.util.Map.Entry<Integer, StringBuilder> e : decades.entrySet()) {
                    labels[di + 1] = e.getKey() + "年代";
                    dvals[di] = e.getValue().toString();
                    di++;
                }
                facetHolder.addView(capsuleRow("年代", labels, 0, i -> {
                    aggYear = i == 0 ? "" : dvals[i - 1];
                    loadAggregateGrid(gridHolder, itemType, label, totalView, gen);
                }));
            }
        };
        Api.get("/Genres?UserId=" + Api.userId + "&IncludeItemTypes=" + itemType
            + "&Recursive=true&SortBy=SortName", new Api.Cb() {
            public void ok(JSONObject o) {
                JSONArray items = Ui.arr(o, "Items");
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < items.length() && i < 30; i++) {
                    String n = items.optJSONObject(i) == null ? "" : items.optJSONObject(i).optString("Name");
                    if (!n.isEmpty()) { if (sb.length() > 0) sb.append("\n"); sb.append(n); }
                }
                genreLabels[0] = sb.toString();
                build.run();
            }
            public void err(String m) { genreLabels[0] = ""; build.run(); }
        });
        Api.get("/Years?UserId=" + Api.userId + "&IncludeItemTypes=" + itemType
            + "&Recursive=true", new Api.Cb() {
            public void ok(JSONObject o) {
                JSONArray items = Ui.arr(o, "Items");
                java.util.TreeSet<Integer> years = new java.util.TreeSet<>(Collections.reverseOrder());
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    try { int y = Integer.parseInt(it.optString("Name")); if (y > 1900) years.add(y); }
                    catch (Exception ignored) {}
                }
                StringBuilder sb = new StringBuilder();
                for (int y : years) {
                    if (sb.length() > 0) sb.append("\n");
                    sb.append(y);
                    if (sb.toString().split("\n").length >= 40) break;
                }
                yearLabels[0] = sb.toString();
                build.run();
            }
            public void err(String m) { yearLabels[0] = ""; build.run(); }
        });
    }
    static boolean isMediaView(JSONObject view) {
        String type = view.optString("CollectionType");
        return type.equals("movies") || type.equals("tvshows") || type.equals("mixed")
            || type.equals("homevideos") || type.isEmpty();
    }
    // 我的媒体行：每库一张玻璃卡（库名+类型+叠放海报），真库数据，点进库
    void addLibraryRow(LinearLayout parent, JSONArray views, int gen) {
        java.util.List<JSONObject> libs = new ArrayList<>();
        for (int i = 0; i < views.length(); i++) {
            JSONObject v = views.optJSONObject(i);
            if (v != null && isMediaView(v)) libs.add(v);
        }
        if (libs.isEmpty() || !alive(parent)) return;
        parent.addView(homeSectionTitle("我的媒体"),
            Ui.lpm(-2, -2, Ui.dp(this, 6), Ui.dp(this, 34), 0, Ui.dp(this, 2)));
        HorizontalScrollView hs = new Ui.AnchoredHScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipChildren(false); hs.setClipToPadding(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout rowL = Ui.row(this);
        rowL.setClipChildren(false); rowL.setClipToPadding(false);
        rowL.setPadding(Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14));
        for (JSONObject v : libs) {
            View card = libraryCard(v, gen);
            // 保留卡片显式宽高：addView 用 -2,-2 会覆盖成 wrap-content，卡被内容/图片固有尺寸撑变形
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
            lp.rightMargin = Ui.dp(this, 18);
            rowL.addView(card, lp);
        }
        wireRowFocus(rowL); // 此前我的媒体行漏接线，左右靠几何寻焦乱跳
        hs.addView(rowL);
        parent.addView(hs);
    }
    // Cuvee 首页栏目题：纯白粗体无金竖线（继续观看/我的媒体/各库名共用）
    TextView homeSectionTitle(String title) {
        TextView t = Ui.text(this, title, 22, Ui.TEXT, true);
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        return t;
    }
    // 各库分类海报行（Cuvee 图）：我的媒体下方逐库一行，题=库名，海报下标题+年份。
    // 槽位按 Views 顺序预占，响应乱序也不串行序；逐库串行请求，避免十几个库
    // 同时拉取+解图把首页顶卡/顶爆（1.8.2 OOM 教训）。空库/失败只收起该行，不留空题。
    void addHomeLibraryRows(LinearLayout parent, JSONArray views, int gen) {
        if (!Settings.showLatestRows(this)) return;
        java.util.List<JSONObject> libs = new ArrayList<>();
        for (int i = 0; i < views.length() && libs.size() < 12; i++) {
            JSONObject v = views.optJSONObject(i);
            if (v != null && isMediaView(v)) libs.add(v);
        }
        if (libs.isEmpty() || !alive(parent)) return;
        java.util.List<LinearLayout> slots = new ArrayList<>();
        for (int i = 0; i < libs.size(); i++) {
            LinearLayout slot = Ui.col(this);
            slots.add(slot);
            parent.addView(slot);
        }
        loadHomeLibraryRow(libs, slots, 0, gen);
    }
    void loadHomeLibraryRow(java.util.List<JSONObject> libs,
            java.util.List<LinearLayout> slots, int idx, int gen) {
        if (idx >= libs.size() || gen != homeGen) return;
        JSONObject view = libs.get(idx);
        LinearLayout slot = slots.get(idx);
        if (!alive(slot)) return;
        String vid = view.optString("Id"), vname = view.optString("Name");
        int limit = Math.max(10, Math.min(20, Settings.latestLimit(this)));
        // 本库递归真查电影/剧集/视频按入库时间倒序（不用 Latest：剧集库会返回单集）
        Api.get("/Users/" + Api.userId + "/Items?ParentId=" + vid
            + "&Recursive=true&IncludeItemTypes=Movie,Series,Video"
            + "&SortBy=DateCreated&SortOrder=Descending&Limit=" + limit
            + "&Fields=ProductionYear,ImageTags,PrimaryImageAspectRatio", new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != homeGen || !alive(slot)) return;
                JSONArray items = filterHidden(Ui.arr(o, "Items"));
                if (items.length() > 0) {
                    slot.addView(homeSectionTitle(vname),
                        Ui.lpm(-2, -2, Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 34),
                            0, Ui.dp(MainActivity.this, 2)));
                    HorizontalScrollView hs = new Ui.AnchoredHScrollView(MainActivity.this);
                    hs.setHorizontalScrollBarEnabled(false);
                    hs.setClipChildren(false); hs.setClipToPadding(false);
                    hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
                    LinearLayout rowL = Ui.row(MainActivity.this);
                    rowL.setClipChildren(false); rowL.setClipToPadding(false);
                    rowL.setPadding(Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 14),
                        Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 14));
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null) rowL.addView(posterCard(it, false, true),
                            Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 20), 0));
                    }
                    wireRowFocus(rowL);
                    hs.addView(rowL);
                    slot.addView(hs);
                    wireHomeFocus(); // 新行到达即接进首页上下焦点链
                }
                loadHomeLibraryRow(libs, slots, idx + 1, gen);
            }
            public void err(String m) { loadHomeLibraryRow(libs, slots, idx + 1, gen); }
        });
    }
    View libraryCard(JSONObject view0, int gen) {
        final JSONObject view = view0 == null ? new JSONObject() : view0;
        String vid = view.optString("Id"), vname = view.optString("Name");
        String type = view.optString("CollectionType");
        String typeLabel = type.equals("movies") ? "电影库" : type.equals("tvshows") ? "剧集库"
            : type.equals("homevideos") ? "家庭视频" : "媒体库";
        int w = Ui.dp(this, Ui.compact(this) ? 300 : 360), h = Ui.dp(this, Ui.compact(this) ? 150 : 180);
        FrameLayout card = new FrameLayout(this);
        card.setFocusable(true); card.setClickable(true); Ui.hoverFocus(card); // 鼠标悬停聚焦
        card.setBackground(Ui.glassCard(this, 20));
        card.setClipChildren(true); card.setClipToPadding(true); // 海报旋转不溢出卡外压文字/邻卡
        // 右侧叠放海报：三张错位小海报（该库最新入库，真数据）
        FrameLayout stackImgs = new FrameLayout(this);
        int pw = Ui.dp(this, 74), ph = Ui.dp(this, 111);
        ImageView[] posters = new ImageView[3];
        for (int i = 2; i >= 0; i--) {
            ImageView iv = new ImageView(this);
            iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            iv.setBackground(Ui.round(Ui.CARD2, 10, this));
            iv.setClipToOutline(true);
            iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(MainActivity.this, 10));
                }
            });
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(pw, ph,
                Gravity.CENTER_VERTICAL | Gravity.RIGHT);
            lp.rightMargin = Ui.dp(this, 18 + i * 34);
            iv.setRotation(i == 0 ? 0 : i == 1 ? -5 : 5);
            iv.setAlpha(i == 0 ? 1f : 0.75f);
            stackImgs.addView(iv, lp);
            posters[i] = iv;
        }
        card.addView(stackImgs, new FrameLayout.LayoutParams(-1, -1));
        LinearLayout info = Ui.col(this);
        info.setPadding(Ui.dp(this, 28), Ui.dp(this, 22), Ui.dp(this, 168), Ui.dp(this, 18));
        info.setGravity(Gravity.CENTER_VERTICAL); // Cuvee: 库名左侧垂直居中，只有库名
        TextView nm = Ui.text(this, vname, 24, Ui.TEXT, false);
        nm.setSingleLine(true); nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
        info.addView(nm);
        TextView cnt = Ui.text(this, "", 1, Ui.SUB, false); cnt.setVisibility(View.GONE);
        info.addView(cnt);
        info.setElevation(Ui.dp(this, 2)); // 文字层在叠放海报之上
        card.addView(info, new FrameLayout.LayoutParams(-1, -1));
        // 焦点白环层（1.9.36）：画在海报/文字上层，旧描边在 background
        // 被叠放海报盖住，电视距离看不出选中哪张
        View ring = new View(this);
        ring.setBackground(Ui.focusRing(this, 20, false));
        card.addView(ring, new FrameLayout.LayoutParams(-1, -1));
        card.setLayoutParams(Ui.lp(w, h));
        LinearLayout outerCard = Ui.col(this);
        outerCard.addView(card, Ui.lp(w, h));
        TextView below = Ui.text(this, vname, 17, 0xFF9AA3AD, false);
        below.setSingleLine(true);
        below.setEllipsize(android.text.TextUtils.TruncateAt.END);
        outerCard.addView(below, Ui.lpm(w, -2, Ui.dp(this, 2), Ui.dp(this, 10), 0, 0));
        outerCard.setLayoutParams(Ui.lp(w, -2));
        card.setOnFocusChangeListener((v, f) -> {
            ring.setBackground(Ui.focusRing(this, 20, f));
            Ui.focusFx(card, f, this);
            // 不 bringToFront：会把卡移到行末重排换位（1.9.36 整行跳动根源），
            // 焦点浮起靠 elevation
        });
        card.setOnClickListener(v -> showLibrary(vid, vname, type));
        Api.get("/Users/" + Api.userId + "/Items/Latest?ParentId=" + vid + "&Limit=3"
            + "&Fields=PrimaryImageAspectRatio", new Api.Cb() {
            public void ok(JSONObject o) {
                if ((gen >= 0 && gen != homeGen) || !alive(card)) return;
                JSONArray items = Ui.arr(o, "Items");
                for (int i = 0; i < Math.min(3, items.length()); i++) {
                    JSONObject pi = items.optJSONObject(i);
                    if (pi != null) Img.load(posters[i], Api.img(pi.optString("Id"), "Primary", 300));
                }
            }
            public void err(String m) {}
        });
        Api.get("/Users/" + Api.userId + "/Items?ParentId=" + vid
            + "&Recursive=true&IncludeItemTypes=Movie,Series,Video&Limit=0", new Api.Cb() {
            public void ok(JSONObject o) {
                if ((gen >= 0 && gen != homeGen) || !alive(card)) return;
                int total = o.optInt("TotalRecordCount", 0);
                if (total > 0) cnt.setText(total + " 部作品");
            }
            public void err(String m) {}
        });
        return outerCard;
    }
    void addResourceGroup(LinearLayout col, String title, String[] labels, Runnable[] acts) {
        col.addView(Ui.sectionTitle(this, title),
            Ui.lpm(-2, -2, 0, Ui.dp(this, 26), 0, Ui.dp(this, 10)));
        LinearLayout entries = Ui.row(this);
        for (int i = 0; i < labels.length; i++) {
            Button b = Ui.button(this, labels[i]);
            final int k = i;
            b.setOnClickListener(v -> acts[k].run());
            entries.addView(b, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        }
        HorizontalScrollView ehs = new Ui.AnchoredHScrollView(this);
        ehs.setHorizontalScrollBarEnabled(false);
        ehs.addView(entries);
        col.addView(ehs);
    }
    // 资源页：媒体库 / 文件 / IPTV 分组（Cuvee 式）
    void showResources() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, "资源", 26, Ui.TEXT, true));
        col.addView(Ui.sectionTitle(this, "媒体库"),
            Ui.lpm(-2, -2, 0, Ui.dp(this, 18), 0, Ui.dp(this, 4)));
        LinearLayout holder = Ui.col(this);
        col.addView(holder);
        holder.addView(Ui.skeletonRow(this, 4));
        // 资源分组（Cuvee 式）：媒体库 / 文件 / IPTV 与直播
        addResourceGroup(col, "文件", new String[]{"本地文件", "离线下载", "播放历史"},
            new Runnable[]{this::pickLocalFile, this::showDownloads, this::showHistory});
        addResourceGroup(col, "IPTV 与直播", new String[]{"直播 TV", "IPTV 播放列表", "随机播放"},
            new Runnable[]{this::showLiveTv, this::showIptv, this::randomPlay});
        View page = scroll(col); page.setTag("resources");
        push(page);
        Api.get("/Users/" + Api.userId + "/Views", new Api.Cb() {
            public void ok(JSONObject o) {
                if (!alive(holder)) return;
                clearHolder(holder);
                addLibraryRow(holder, Ui.arr(o, "Items"), -1);
                if (holder.getChildCount() == 0)
                    holder.addView(Ui.empty(MainActivity.this, "没有找到媒体库", "检查服务器上的媒体库设置后重试"));
            }
            public void err(String m) {
                if (!alive(holder)) return;
                errorState(holder, m, MainActivity.this::showResources);
            }
        });
    }
    // 继续观看横版卡：16:9 图+标题/季集+剩余分钟+进度条，点按直接续播，长按菜单
    void addResumeRow(LinearLayout parent, JSONArray items0) {
        JSONArray items = filterHidden(items0);
        if (items.length() == 0) return;
        parent.addView(homeSectionTitle("继续观看"),
            Ui.lpm(-2, -2, Ui.dp(this, 6), Ui.dp(this, 22), 0, Ui.dp(this, 2)));
        HorizontalScrollView hs = new Ui.AnchoredHScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipChildren(false); hs.setClipToPadding(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout rowL = Ui.row(this);
        rowL.setClipChildren(false); rowL.setClipToPadding(false);
        rowL.setPadding(Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14));
        for (int i = 0; i < Math.min(20, items.length()); i++) {
            JSONObject ri = items.optJSONObject(i);
            if (ri != null) {
                View card = resumeCard(ri);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) card.getLayoutParams();
                lp.rightMargin = Ui.dp(this, 18);
                rowL.addView(card, lp); // 显式 16:9 尺寸，不被海报固有尺寸撑成竖卡
            }
        }
        wireRowFocus(rowL);
        hs.addView(rowL);
        parent.addView(hs);
        parent.post(this::wirePageRowsVertical); // 行上屏后纵向接线
    }
    View resumeCard(JSONObject item0) {
        // Cuvee 继续观看：16:9 圆角图（底部内嵌白进度线）+ 图外标题 + 图外剩余时间
        final JSONObject item = item0 == null ? new JSONObject() : item0;
        int w = Ui.dp(this, Ui.compact(this) ? 300 : 360), h = (int) (w * 9 / 16f);
        LinearLayout outer = Ui.col(this);
        outer.setFocusable(true); outer.setClickable(true); Ui.hoverFocus(outer); // 鼠标悬停聚焦
        FrameLayout card = new FrameLayout(this);
        card.setBackground(Ui.glassCard(this, 20));
        card.setClipToOutline(true);
        card.setOutlineProvider(new android.view.ViewOutlineProvider() {
            public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(MainActivity.this, 20));
            }
        });
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        card.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        String imgId = item.optString("SeriesId");
        if (imgId.isEmpty() || imgId.equals("null")) imgId = item.optString("Id");
        Img.load(iv, Api.imgTag(item, "Backdrop", 800), Api.img(imgId, "Primary", 600));
        JSONObject ud = item.optJSONObject("UserData");
        long pos = ud == null ? 0 : ud.optLong("PlaybackPositionTicks");
        long tot = item.optLong("RunTimeTicks");
        long remainMin = tot > pos ? (tot - pos + 599999999L) / 600000000L : 0;
        if (tot > 0 && pos > 0) {
            View track = new View(this); track.setBackgroundColor(0x55FFFFFF);
            FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-1, Ui.dp(this, 4),
                Gravity.BOTTOM | Gravity.LEFT);
            tp.leftMargin = Ui.dp(this, 18); tp.rightMargin = Ui.dp(this, 18); tp.bottomMargin = Ui.dp(this, 14);
            card.addView(track, tp);
            View fill = new View(this); fill.setBackgroundColor(0xFFFFFFFF);
            int fw = (int) ((w - Ui.dp(this, 36)) * Math.min(1f, pos * 1f / tot));
            FrameLayout.LayoutParams fp = new FrameLayout.LayoutParams(Math.max(fw, Ui.dp(this, 8)),
                Ui.dp(this, 4), Gravity.BOTTOM | Gravity.LEFT);
            fp.leftMargin = Ui.dp(this, 18); fp.bottomMargin = Ui.dp(this, 14);
            card.addView(fill, fp);
        }
        // 焦点白环层（1.9.36）：旧描边在 card background 上被铺满的
        // 16:9 图盖住，电视上看不出选中哪张；环画在图片上层
        View ring = new View(this);
        ring.setBackground(Ui.focusRing(this, 20, false));
        card.addView(ring, new FrameLayout.LayoutParams(-1, -1));
        outer.addView(card, Ui.lp(w, h));
        String series = item.optString("SeriesName");
        String title = series.isEmpty() ? item.optString("Name") : series;
        TextView t = Ui.text(this, title, 18, 0xFFD9DEE4, false);
        t.setSingleLine(true); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        outer.addView(t, Ui.lpm(w, -2, 0, Ui.dp(this, 12), 0, 0));
        StringBuilder sub = new StringBuilder();
        if (!series.isEmpty())
            sub.append("S").append(item.optInt("ParentIndexNumber"))
               .append(":E").append(item.optInt("IndexNumber"));
        if (remainMin > 0) {
            if (sub.length() > 0) sub.append(" · ");
            if (remainMin >= 60) sub.append("还剩 ").append(remainMin / 60).append(" 小时 ")
                .append(remainMin % 60).append(" 分钟");
            else sub.append("还剩 ").append(remainMin).append(" 分钟");
        }
        TextView sv = Ui.text(this, sub.toString(), 14, 0xFF9AA3AD, false);
        sv.setSingleLine(true); sv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        outer.addView(sv, Ui.lpm(w, -2, 0, Ui.dp(this, 4), 0, 0));
        outer.setLayoutParams(Ui.lp(w, -2));
        PosterHolder holder = new PosterHolder();
        holder.iv = iv; holder.wide = true; holder.itemId = item.optString("Id");
        outer.setTag(holder);
        outer.setOnFocusChangeListener((v, f) -> {
            ring.setBackground(Ui.focusRing(this, 20, f));
            t.setTextColor(f ? 0xFFFFFFFF : 0xFFD9DEE4);
            t.setTypeface(android.graphics.Typeface.create("sans-serif",
                f ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
            Ui.focusFx(outer, f, this);
            // 不 bringToFront（移卡到行末换位跳动）；焦点不触发数据刷新/图片重载
            if (f) Api.warm();
        });
        outer.setOnClickListener(v -> play(item, pos, null));
        outer.setOnLongClickListener(v -> { showItemMenu(item); return true; });
        return outer;
    }
    void openFirstLibrary() {
        Api.get("/Users/" + Api.userId + "/Views", new Api.Cb() {
            public void ok(JSONObject o) {
                JSONArray views = Ui.arr(o, "Items");
                for (int i = 0; i < views.length(); i++) {
                    JSONObject view = views.optJSONObject(i);
                    if (view == null) continue;
                    String type = view.optString("CollectionType");
                    if (type.equals("movies") || type.equals("tvshows") || type.equals("mixed")
                            || type.equals("homevideos") || type.isEmpty()) {
                        showLibrary(view.optString("Id"), view.optString("Name"), type);
                        return;
                    }
                }
                toast("没有找到媒体库");
            }
            public void err(String m) { toast(m); }
        });
    }
    // ---- 隐藏资源：hiddenIds 本地记录，设了 hidePin 后需 PIN 解锁才显示 ----
    java.util.Set<String> hiddenIdSet() {
        java.util.Set<String> set = new java.util.HashSet<>();
        for (String id : prefs.getString("hiddenIds", "").split(","))
            if (!id.trim().isEmpty()) set.add(id.trim());
        return set;
    }
    boolean isHidden(JSONObject item) {
        if (hideUnlocked || item == null) return false;
        java.util.Set<String> set = hiddenIdSet();
        return set.contains(item.optString("Id")) || set.contains(item.optString("SeriesId"));
    }
    JSONArray filterHidden(JSONArray items) {
        if (hideUnlocked) return items;
        java.util.Set<String> hidden = hiddenIdSet(); // 只算一次，勿逐条目重解析
        if (hidden.isEmpty()) return items;
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it != null && !hidden.contains(it.optString("Id"))
                    && !hidden.contains(it.optString("SeriesId"))) out.put(it);
        }
        return out;
    }
    void toggleHidden(JSONObject item) {
        String id = item.optString("Id");
        java.util.Set<String> set = hiddenIdSet();
        boolean nowHidden;
        if (set.contains(id)) { set.remove(id); nowHidden = false; }
        else { set.add(id); nowHidden = true; }
        prefs.edit().putString("hiddenIds", String.join(",", set)).apply();
        toast(nowHidden
            ? (prefs.getString("hidePin", "").isEmpty()
                ? "已隐藏（还没设 PIN，去设置→接入与安全设置隐藏 PIN）"
                : "已隐藏，输入 PIN 解锁隐藏空间后才显示")
            : "已取消隐藏");
        resumeDirty = true; showHome();
    }
    void unlockHideSpace(Runnable after) {
        String pin = prefs.getString("hidePin", "");
        if (pin.isEmpty()) { toast("先在设置 → 接入与安全设置隐藏资源 PIN"); return; }
        if (hideUnlocked) { hideUnlocked = false; toast("隐藏空间已重新锁定"); showHome(); return; }
        EditText input = Ui.input(this, "输入隐藏资源 PIN", true);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
            | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("解锁隐藏空间（" + hiddenIdSet().size() + " 个隐藏资源）")
            .setView(input)
            .setPositiveButton("解锁", (d, w) -> {
                if (pinMatches(input.getText().toString(), pin, "hidePin")) {
                    hideUnlocked = true; toast("隐藏空间已解锁（本次打开 App 有效）");
                    if (after != null) after.run(); else showHome();
                } else toast("PIN 不对");
            })
            .setNegativeButton("取消", null).show();
        input.requestFocus();
    }
    void addRow(LinearLayout parent, String title, JSONArray items0, boolean resumable) {
        JSONArray items = filterHidden(items0);
        if (items.length() == 0) return;
        if (items.length() > 60) { // 横排行防御上限：调用方漏设 Limit 也不全量建卡
            JSONArray capped = new JSONArray();
            for (int i = 0; i < 60; i++) capped.put(items.optJSONObject(i));
            items = capped;
        }
        parent.addView(Ui.sectionTitle(this, title),
            Ui.lpm(-2, -2, 0, Ui.dp(this, 22), 0, Ui.dp(this, 6)));
        HorizontalScrollView hs = new Ui.AnchoredHScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipChildren(false); hs.setClipToPadding(false);
        hs.setOverScrollMode(View.OVER_SCROLL_NEVER);
        LinearLayout rowL = Ui.row(this);
        rowL.setClipChildren(false); rowL.setClipToPadding(false);
        rowL.setPadding(Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14));
        for (int i = 0; i < items.length(); i++)
            rowL.addView(posterCard(items.optJSONObject(i), resumable),
                Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 16), 0));
        wireRowFocus(rowL);
        hs.addView(rowL);
        parent.addView(hs);
    }

    // 海报卡 View 池：筛选/搜索/刷新重建网格时回收复用，不反复 inflate+分配
    static class PosterHolder {
        ImageView iv; TextView badge, epBadge, name, meta, fav; View track, fill, ring; FrameLayout wrap;
        boolean pooled, wide, clean; // wide=继续观看横卡，结构不同不进海报池；clean=首页各库行样式
        String itemId = ""; // 当前绑定的条目 Id：窗口滑动/行刷新后按 Id 恢复焦点
        int gridIndex = -1; // 网格绝对下标（1.9.34 确定性焦点/整行回收校准窗口起点）
    }
    final java.util.ArrayDeque<View> posterPool = new java.util.ArrayDeque<>();
    // 显式回收海报卡进池（detach 时 parent 恒非空，靠 detach 猜测回收不到）
    void recyclePosters(View root) {
        if (root == null) return;
        if (root.getTag() instanceof PosterHolder) {
            PosterHolder h = (PosterHolder) root.getTag();
            if (root.getParent() instanceof ViewGroup)
                ((ViewGroup) root.getParent()).removeView(root);
            if (!h.wide && !h.pooled && posterPool.size() < 60) {
                h.pooled = true;
                h.itemId = "";
                h.iv.animate().cancel(); h.iv.setAlpha(1f);
                h.iv.setTag(null); h.iv.setImageBitmap(null);
                root.animate().cancel();
                root.setScaleX(1f); root.setScaleY(1f); root.setElevation(0);
                root.setBackground(null);
                posterPool.offer(root);
            }
            return;
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            java.util.List<View> kids = new ArrayList<>();
            for (int i = 0; i < g.getChildCount(); i++) kids.add(g.getChildAt(i));
            for (View k : kids) recyclePosters(k);
        }
    }
    View posterCard(JSONObject item, boolean resumable) { return posterCard(item, resumable, false); }
    // clean=Cuvee 首页各库行：只有海报+标题+年份，无评分/集数/收藏徽标
    View posterCard(JSONObject item, boolean resumable, boolean clean) {
        LinearLayout card;
        PosterHolder h;
        View pooled = null;
        while (!posterPool.isEmpty()) {
            View cand = posterPool.poll();
            if (cand.getParent() == null) { pooled = cand; break; }
        }
        if (pooled != null) {
            card = (LinearLayout) pooled;
            h = (PosterHolder) card.getTag();
            h.pooled = false;
        } else {
            card = Ui.col(this);
            card.setFocusable(true); card.setClickable(true); Ui.hoverFocus(card); // 鼠标悬停聚焦
            card.setPadding(Ui.dp(this, 3), Ui.dp(this, 3), Ui.dp(this, 3), Ui.dp(this, 3));
            h = new PosterHolder();
            h.iv = new ImageView(this);
            h.iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
            android.graphics.drawable.GradientDrawable ivBg = Ui.round(Ui.CARD, 14, this);
            ivBg.setStroke(Ui.dp(this, 1), 0x24FFFFFF); // 海报淡描边（白 0.14）
            h.iv.setBackground(ivBg);
            h.iv.setClipToOutline(true);
            h.iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(MainActivity.this, 14));
                }
            });
            h.wrap = new FrameLayout(this);
            h.wrap.addView(h.iv, new FrameLayout.LayoutParams(-1, -1));
            h.badge = Ui.text(this, "", 13, Ui.ACCENT, true);
            h.badge.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
            h.badge.setBackground(Ui.glass(this, 999));
            FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.LEFT);
            bp.leftMargin = Ui.dp(this, 8); bp.topMargin = Ui.dp(this, 8);
            h.wrap.addView(h.badge, bp);
            // 集数角标（Lenna 式）：海报右上角玻璃胶囊「N 集」
            h.epBadge = Ui.text(this, "", 13, Ui.TEXT, true);
            h.epBadge.setPadding(Ui.dp(this, 10), Ui.dp(this, 4), Ui.dp(this, 10), Ui.dp(this, 4));
            h.epBadge.setBackground(Ui.glass(this, 999));
            FrameLayout.LayoutParams ep = new FrameLayout.LayoutParams(-2, -2,
                Gravity.TOP | Gravity.RIGHT);
            ep.rightMargin = Ui.dp(this, 8); ep.topMargin = Ui.dp(this, 8);
            h.wrap.addView(h.epBadge, ep);
            h.track = new View(this);
            h.track.setBackgroundColor(0x66FFFFFF);
            h.wrap.addView(h.track, new FrameLayout.LayoutParams(-1, Ui.dp(this, 4),
                Gravity.BOTTOM | Gravity.LEFT));
            h.fill = new View(this);
            h.fill.setBackgroundColor(Ui.ACCENT);
            h.wrap.addView(h.fill, new FrameLayout.LayoutParams(0, Ui.dp(this, 4),
                Gravity.BOTTOM | Gravity.LEFT));
            // 焦点白环层（1.9.36）：画在海报上层，旧描边在卡 background
            // 外圈且只有 3dp，电视距离看不出选中哪张
            h.ring = new View(this);
            h.ring.setBackground(Ui.focusRing(this, 14, false));
            h.wrap.addView(h.ring, new FrameLayout.LayoutParams(-1, -1));
            card.addView(h.wrap);
            h.name = Ui.text(this, "", 16, Ui.TEXT, true);
            h.name.setSingleLine(true);
            h.name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            card.addView(h.name);
            h.meta = Ui.text(this, "", 13, Ui.ACCENT, false);
            card.addView(h.meta);
            h.fav = Ui.text(this, "", 13, Ui.ACCENT, true);
            card.addView(h.fav);
            card.setTag(h);
            final LinearLayout fc = card; final PosterHolder fh = h;
            card.setOnFocusChangeListener((v, f) -> {
                if (fh.ring != null) fh.ring.setBackground(Ui.focusRing(this, 14, f));
                fh.name.setTextColor(f ? 0xFFFFFFFF : (fh.clean ? 0xFFD9DEE4 : Ui.TEXT));
                Ui.focusFx(fc, f, this); // 与全 App 焦点语言统一（放大+阴影）
                if (f) {
                    // 不 bringToFront：会把卡移到行/网格末尾重排换位
                    // （1.9.36 整行跳动/列位漂移根源），浮起靠 elevation；
                    // 焦点移动不触发图片重载，海报不闪不黑
                    Api.warm();
                    String fid = fh.itemId;
                    fc.postDelayed(() -> {
                        if (fc.isFocused() && fid.equals(fh.itemId)) prefetchDetail(fid);
                    }, 400);
                }
            });
            card.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                public void onViewAttachedToWindow(View v) {}
                public void onViewDetachedFromWindow(View v) {
                    // 被移除出页面后回收进池；仍挂在父容器（如切后台）不回收
                    if (v.getParent() == null && !fh.pooled && posterPool.size() < 60) {
                        fh.pooled = true;
                        fh.itemId = "";
                        fh.iv.setTag(null); // 作废在途图片回调，防串图
                        fh.iv.setImageBitmap(null);
                        v.setScaleX(1f); v.setScaleY(1f); v.setElevation(0);
                        v.setBackground(null);
                        posterPool.offer(v);
                    }
                }
            });
        }
        // ---- bind ----
        h.clean = clean;
        if (h.ring != null) h.ring.setBackground(Ui.focusRing(this, 14, card.isFocused()));
        h.itemId = item.optString("Id");
        h.iv.animate().cancel(); h.iv.setAlpha(1f); card.animate().cancel();
        card.setScaleX(1f); card.setScaleY(1f); card.setElevation(0); card.setBackground(null);
        int cols = effectiveGridCols();
        int screenDp = Ui.screenWDp(this);
        int wDp = Math.max(72, (screenDp - 96 - (cols - 1) * 16) / cols - 16);
        int w = Ui.dp(this, wDp), hh = (int) (w * 1.5f);
        h.wrap.setLayoutParams(Ui.lp(w, hh));
        double rating0 = clean ? 0 : item.optDouble("CommunityRating", 0);
        if (rating0 > 0) {
            h.badge.setText("★ " + String.format(Locale.US, "%.1f", rating0));
            h.badge.setVisibility(View.VISIBLE);
        } else h.badge.setVisibility(View.GONE);
        JSONObject udP = item.optJSONObject("UserData");
        long posP = udP == null ? 0 : udP.optLong("PlaybackPositionTicks");
        long totP = item.optLong("RunTimeTicks");
        if (resumable && totP > 0 && posP > 0) {
            h.track.setVisibility(View.VISIBLE); h.fill.setVisibility(View.VISIBLE);
            int fw = (int) (w * Math.min(1f, posP * 1f / totP));
            FrameLayout.LayoutParams fp = (FrameLayout.LayoutParams) h.fill.getLayoutParams();
            fp.width = Math.max(fw, Ui.dp(this, 6));
            h.fill.setLayoutParams(fp);
        } else { h.track.setVisibility(View.GONE); h.fill.setVisibility(View.GONE); }
        String imgId = item.optString("SeriesId");
        if (imgId.isEmpty() || imgId.equals("null")) imgId = item.optString("Id");
        // 带 ImageTags 的 URL 优先（部分服务器无 tag 404），失败回退无 tag 地址，不留黑卡
        int imgW = clean ? 300 : 400;
        Img.load(h.iv, Api.imgTag(item, "Primary", imgW), Api.img(imgId, "Primary", imgW));
        h.name.setText(item.optString("Name"));
        h.name.setTextSize(clean ? 17 : 16);
        h.name.setTextColor(clean ? 0xFFD9DEE4 : Ui.TEXT);
        h.name.setTypeface(android.graphics.Typeface.create("sans-serif",
            clean ? android.graphics.Typeface.NORMAL : android.graphics.Typeface.BOLD));
        h.name.setLayoutParams(Ui.lpm(w, -2, 0, Ui.dp(this, 8), 0, 0));
        String meta = "";
        if (rating0 > 0) meta = "★ " + String.format(Locale.US, "%.1f", rating0) + "  ";
        meta += item.optString("ProductionYear");
        if (!clean && resumable && totP > 0) meta = "已看 " + (posP * 100 / totP) + "%";
        if (!clean && prefs.getBoolean("badgeWatched", true) && udP != null && udP.optBoolean("Played"))
            meta = "✓ 已看  " + meta;
        if (!clean && prefs.getBoolean("badgeEpisodes", true) && item.optInt("RecursiveItemCount") > 0) {
            meta += "  · " + item.optInt("RecursiveItemCount") + " 集";
            if (h.epBadge != null) {
                h.epBadge.setText(item.optInt("RecursiveItemCount") + " 集");
                h.epBadge.setVisibility(View.VISIBLE);
            }
        } else if (h.epBadge != null) h.epBadge.setVisibility(View.GONE);
        h.meta.setText(meta);
        h.meta.setTextSize(clean ? 14 : 13);
        h.meta.setTextColor(clean ? 0xFF9AA3AD : Ui.ACCENT);
        h.meta.setVisibility(meta.isEmpty() ? View.GONE : View.VISIBLE);
        h.meta.setLayoutParams(Ui.lpm(w, -2, 0, Ui.dp(this, 2), 0, 0));
        if (!clean && udP != null && (udP.optBoolean("IsFavorite") || udP.optBoolean("Played"))) {
            String badge = (udP.optBoolean("IsFavorite") ? "♥ " : "")
                + (udP.optBoolean("Played") ? "✓ 已看" : "");
            h.fav.setText(badge.trim());
            h.fav.setVisibility(View.VISIBLE);
        } else h.fav.setVisibility(View.GONE);
        h.fav.setLayoutParams(Ui.lpm(w, -2, 0, Ui.dp(this, 2), 0, 0));
        card.setOnClickListener(v -> showDetail(item.optString("Id")));
        card.setOnLongClickListener(v -> { showItemMenu(item); return true; });
        return card;
    }

    // 统一错误态：清骨架 + 说明 + 重新加载（焦点落按钮），错误路径不再卡死骨架屏
    void errorState(LinearLayout holder, String msg, Runnable retry) {
        clearHolder(holder);
        holder.addView(Ui.empty(this, "加载失败", msg + "\n检查网络/服务器后重试"));
        Button b = Ui.button(this, "重新加载");
        b.setOnClickListener(v -> retry.run());
        LinearLayout wrap = Ui.row(this); wrap.setGravity(Gravity.CENTER_HORIZONTAL);
        wrap.addView(b);
        holder.addView(wrap);
        b.requestFocus();
    }

    // ---------- 网格滑动窗口（影库/收藏/搜索/历史/演员共用） ----------
    // 数据全量留在内存 List（JSONObject 便宜），View 只附着窗口内最多 GRID_MAX 张卡：
    // 加载更多时窗口下滑、顶部卡回收进海报池，万级影库也不会堆出万级 View/Bitmap。
    // 上一页把窗口滑回；焦点按 itemId 落到新页首卡/上一页首卡，不丢焦点。
    static final int GRID_PAGE = 60, GRID_MAX = 120; // 海报约1MB/张，附着上限按低内存电视收紧
    static class GridState {
        List<JSONObject> items = new ArrayList<>(); // 已拉到的可见条目（隐藏已过滤）
        int start = 0, end = 0;                     // 当前附着窗口 [start,end)
        int total = -1;                             // 服务器 TotalRecordCount（-1 未知）
        int fetchedRaw = 0;                         // 已拉原始条数（StartIndex 依据）
        boolean exhausted = false, loading = false, pendingExpand = false;
        java.util.function.IntFunction<String> urlFor; // 服务器分页 URL（null=纯本地数据）
        Runnable onEmpty;                           // 首屏拉完仍为空时
        Runnable onError;                           // 首屏失败时（分类策略回退用，null 走统一错误态）
        java.util.function.IntConsumer onTotal;     // 服务器总数回调（聚合页标题计数）
        Button moreBtn, prevBtn;
        View focusAbove; // 网格首行向上确定性落点（搜索页回最近搜索/输入框，1.9.41）
        boolean focusFirst; // 筛选变更重载后焦点落首卡（1.9.36）
    }
    final java.util.Map<LinearLayout, GridState> grids = new java.util.WeakHashMap<>();

    GridState newGrid(LinearLayout holder, java.util.function.IntFunction<String> urlFor,
            Runnable onEmpty) {
        GridState st = new GridState();
        st.urlFor = urlFor;
        st.onEmpty = onEmpty;
        grids.put(holder, st);
        return st;
    }
    boolean gridHasMore(GridState st) {
        return st.end < st.items.size() || !st.exhausted;
    }
    // 实际列数唯一来源：compact 减列必须与卡宽计算一致，此前 renderGrid 用
    // 设置列数、posterCard 用减列后列数算宽，720p 行溢出屏外、右移焦点错乱
    int effectiveGridCols() {
        int cols = Settings.gridCols(this);
        if (Ui.compact(this)) cols = Math.min(cols, Math.max(4, Ui.screenWDp(this) / 150));
        return cols;
    }
    // 确定性焦点接线（1.9.34）：不靠系统几何寻焦猜测（放大动画/横滚/末行
    // 不满时乱跳串组），按 FocusLogic 下标算术显式设四向 nextFocus。
    // 边缘指向自身=停住不绕行；首行上/末行下接上一页/加载更多按钮，
    // 无按钮时首行上交回几何寻焦（去上方标签行），末行下停住。
    void wireGridFocus(LinearLayout holder, int cols) {
        GridState st = grids.get(holder);
        List<View> cards = new ArrayList<>();
        for (int i = 0; i < holder.getChildCount(); i++) {
            View c = holder.getChildAt(i);
            if (!(c instanceof ViewGroup)) continue;
            ViewGroup g = (ViewGroup) c;
            for (int j = 0; j < g.getChildCount(); j++)
                if (g.getChildAt(j).getTag() instanceof PosterHolder) cards.add(g.getChildAt(j));
        }
        for (View card : cards) if (card.getId() == View.NO_ID) card.setId(View.generateViewId());
        if (st != null) {
            if (st.prevBtn != null && st.prevBtn.getId() == View.NO_ID)
                st.prevBtn.setId(View.generateViewId());
            if (st.moreBtn != null && st.moreBtn.getId() == View.NO_ID)
                st.moreBtn.setId(View.generateViewId());
        }
        for (int i = 0; i < cards.size(); i++) {
            View card = cards.get(i);
            int l = FocusLogic.gridNext(i, cards.size(), cols, FocusLogic.LEFT);
            int r = FocusLogic.gridNext(i, cards.size(), cols, FocusLogic.RIGHT);
            int u = FocusLogic.gridNext(i, cards.size(), cols, FocusLogic.UP);
            int d = FocusLogic.gridNext(i, cards.size(), cols, FocusLogic.DOWN);
            card.setNextFocusLeftId(l >= 0 ? cards.get(l).getId() : card.getId());
            card.setNextFocusRightId(r >= 0 ? cards.get(r).getId() : card.getId());
            card.setNextFocusUpId(u >= 0 ? cards.get(u).getId()
                : st != null && st.prevBtn != null ? st.prevBtn.getId()
                : st != null && st.focusAbove != null ? st.focusAbove.getId() : View.NO_ID);
            card.setNextFocusDownId(d >= 0 ? cards.get(d).getId()
                : st != null && st.moreBtn != null ? st.moreBtn.getId() : card.getId());
            if (u < 0 && (st == null || (st.prevBtn == null && st.focusAbove == null))) {
                card.setOnKeyListener((v, code, ev) -> {
                    if (code == android.view.KeyEvent.KEYCODE_DPAD_UP
                            && ev.getAction() == android.view.KeyEvent.ACTION_DOWN)
                        return focusCapsuleAbove(v);
                    return false;
                });
            } else card.setOnKeyListener(null); // 池复用卡清旧拦截
        }
        // 上一页/加载更多按钮：下/上回网格首/末卡，左右停住不乱窜
        if (st != null && st.prevBtn != null && !cards.isEmpty()) {
            st.prevBtn.setNextFocusDownId(cards.get(0).getId());
            if (st.focusAbove != null) st.prevBtn.setNextFocusUpId(st.focusAbove.getId());
            st.prevBtn.setNextFocusLeftId(st.prevBtn.getId());
            st.prevBtn.setNextFocusRightId(st.prevBtn.getId());
        }
        if (st != null && st.moreBtn != null && !cards.isEmpty()) {
            st.moreBtn.setNextFocusUpId(cards.get(cards.size() - 1).getId());
            st.moreBtn.setNextFocusLeftId(st.moreBtn.getId());
            st.moreBtn.setNextFocusRightId(st.moreBtn.getId());
        }
    }
    // 继续观看去重：同剧多集只留最近播放一集（首条），电影按自身 Id；
    // 此前同一剧两集并排、刷新换位，看着像内容乱变。
    JSONArray dedupResume(JSONArray items) {
        String[] keys = new String[items.length()];
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            String sid = it == null ? "" : it.optString("SeriesId");
            if (sid.isEmpty() || sid.equals("null"))
                sid = it == null ? "" : it.optString("Id");
            keys[i] = sid;
        }
        boolean[] keep = FocusLogic.dedupKeepFirst(keys);
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) if (keep[i]) out.put(items.optJSONObject(i));
        return out;
    }
    void collectFocusables(View v, List<View> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (v.isFocusable() && v.isShown()) { out.add(v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectFocusables(g.getChildAt(i), out);
        }
    }
    View firstFocusableIn(View root) {
        if (root == null) return null;
        if (root.isFocusable() && root.isShown()) return root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstFocusableIn(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }
    // 横排行卡片收集：直接子卡可聚焦取自身（海报/继续观看），
    // 外层不可聚焦取内层焦点卡（我的媒体库卡此前漏接线，左右靠几何乱跳）
    List<View> collectRowCards(LinearLayout rowL) {
        List<View> cards = new ArrayList<>();
        for (int j = 0; j < rowL.getChildCount(); j++) {
            View child = rowL.getChildAt(j);
            View card = child.isFocusable() ? child : firstFocusableIn(child);
            if (card != null) cards.add(card);
        }
        return cards;
    }
    // 横排行（收藏分组/首页/详情推荐）左右逐卡，边缘停住不串到其他分组；
    // 上下交几何寻焦去相邻行（首页行由 wireHomeFocus 覆盖为确定性接线）。
    void wireRowFocus(LinearLayout rowL) {
        List<View> cards = collectRowCards(rowL);
        for (View card : cards) if (card.getId() == View.NO_ID) card.setId(View.generateViewId());
        for (int i = 0; i < cards.size(); i++) {
            int l = FocusLogic.rowNext(i, cards.size(), FocusLogic.LEFT);
            int r = FocusLogic.rowNext(i, cards.size(), FocusLogic.RIGHT);
            cards.get(i).setNextFocusLeftId(l >= 0 ? cards.get(l).getId() : cards.get(i).getId());
            cards.get(i).setNextFocusRightId(r >= 0 ? cards.get(r).getId() : cards.get(i).getId());
            cards.get(i).setNextFocusUpId(View.NO_ID);
            cards.get(i).setNextFocusDownId(View.NO_ID);
        }
    }
    // 全页横排行纵向接线（1.9.36 全 App 审计）：收藏/历史分组、详情
    // 演员/选集/推荐、资源行上下同列落相邻行（短行落末卡），末行下停住；
    // 首行上交几何（标题/播放按钮）。首页随后被 wireHomeFocus 覆盖。
    void wirePageRowsVertical() {
        if (stack.isEmpty()) return;
        List<List<View>> rows = new ArrayList<>();
        collectPageRows(stack.peek(), rows);
        if (rows.size() < 2) return;
        for (List<View> row : rows)
            for (View c : row) if (c.getId() == View.NO_ID) c.setId(View.generateViewId());
        for (int ri = 0; ri < rows.size(); ri++) {
            List<View> row = rows.get(ri);
            for (int i = 0; i < row.size(); i++) {
                View card = row.get(i);
                if (ri > 0) {
                    List<View> up = rows.get(ri - 1);
                    card.setNextFocusUpId(up.get(FocusLogic.rowVertical(i, up.size())).getId());
                }
                if (ri == rows.size() - 1) card.setNextFocusDownId(card.getId());
                else {
                    List<View> dn = rows.get(ri + 1);
                    card.setNextFocusDownId(dn.get(FocusLogic.rowVertical(i, dn.size())).getId());
                }
            }
        }
    }
    void collectPageRows(View v, List<List<View>> rows) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if ("capsuleRow".equals(v.getTag())) return; // 胶囊行走专用进出逻辑
        if (v instanceof HorizontalScrollView) {
            ViewGroup hs = (ViewGroup) v;
            if (hs.getChildCount() > 0 && hs.getChildAt(0) instanceof LinearLayout) {
                List<View> cards = collectRowCards((LinearLayout) hs.getChildAt(0));
                if (!cards.isEmpty()) rows.add(cards);
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectPageRows(g.getChildAt(i), rows);
        }
    }
    // 首页确定性焦点链（1.9.35）：顶栏左右逐项、向下落首行首卡；
    // 各行左右逐卡、上下同列落相邻行（短行落末卡），首行上回「首页」，
    // 末行下停住。行异步到达/刷新后重扫重接，不靠几何寻焦猜测——
    // 此前向下几何寻焦落屏外/丢焦点，继续观看滚动换位且无法选择。
    void wireHomeFocus() {
        if (homeNav == null || homeRowsRoot == null) return;
        List<List<View>> rows = new ArrayList<>();
        collectHomeRows(homeRowsRoot, rows);
        for (Button b : homeNav) if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
        for (List<View> row : rows)
            for (View card : row) if (card.getId() == View.NO_ID) card.setId(View.generateViewId());
        View firstCard = rows.isEmpty() ? null : rows.get(0).get(0);
        for (int i = 0; i < homeNav.size(); i++) {
            Button b = homeNav.get(i);
            int l = FocusLogic.rowNext(i, homeNav.size(), FocusLogic.LEFT);
            int r = FocusLogic.rowNext(i, homeNav.size(), FocusLogic.RIGHT);
            b.setNextFocusLeftId(l >= 0 ? homeNav.get(l).getId() : b.getId());
            b.setNextFocusRightId(r >= 0 ? homeNav.get(r).getId() : b.getId());
            b.setNextFocusUpId(b.getId());
            b.setNextFocusDownId(firstCard != null ? firstCard.getId() : b.getId());
        }
        for (int ri = 0; ri < rows.size(); ri++) {
            List<View> row = rows.get(ri);
            for (int i = 0; i < row.size(); i++) {
                View card = row.get(i);
                int l = FocusLogic.rowNext(i, row.size(), FocusLogic.LEFT);
                int r = FocusLogic.rowNext(i, row.size(), FocusLogic.RIGHT);
                card.setNextFocusLeftId(l >= 0 ? row.get(l).getId() : card.getId());
                card.setNextFocusRightId(r >= 0 ? row.get(r).getId() : card.getId());
                if (ri == 0) card.setNextFocusUpId(homeNav.get(1).getId()); // 回「首页」
                else {
                    List<View> up = rows.get(ri - 1);
                    card.setNextFocusUpId(up.get(FocusLogic.rowVertical(i, up.size())).getId());
                }
                if (ri == rows.size() - 1) card.setNextFocusDownId(card.getId());
                else {
                    List<View> dn = rows.get(ri + 1);
                    card.setNextFocusDownId(dn.get(FocusLogic.rowVertical(i, dn.size())).getId());
                }
            }
        }
    }
    // 按视觉顺序收集首页各行：大海报（单卡行）+ 每个横滚行的卡片列
    void collectHomeRows(View v, List<List<View>> rows) {
        if (v == null) return;
        if ("homeBig".equals(v.getTag())) {
            List<View> one = new ArrayList<>(); one.add(v); rows.add(one);
            return;
        }
        if (v instanceof HorizontalScrollView) {
            ViewGroup hs = (ViewGroup) v;
            if (hs.getChildCount() > 0 && hs.getChildAt(0) instanceof LinearLayout) {
                List<View> cards = collectRowCards((LinearLayout) hs.getChildAt(0));
                if (!cards.isEmpty()) rows.add(cards);
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectHomeRows(g.getChildAt(i), rows);
        }
    }
    ScrollView ancestorScroll(View v) {
        for (View cur = v; cur != null; ) {
            if (cur instanceof ScrollView) return (ScrollView) cur;
            if (!(cur.getParent() instanceof View)) return null;
            cur = (View) cur.getParent();
        }
        return null;
    }
    void renderGrid(LinearLayout holder, String focusItemId) {
        GridState st = grids.get(holder);
        if (st == null) return;
        boolean focusInside = isDescendant(holder, getCurrentFocus());
        clearHolder(holder);
        st.moreBtn = null; st.prevBtn = null;
        if (st.start > 0) {
            Button prev = Ui.button(this, "↑ 上一页（第 " + (st.start + 1) + " 张起）");
            st.prevBtn = prev;
            prev.setOnClickListener(v -> {
                st.start = Math.max(0, st.start - GRID_PAGE);
                st.end = Math.min(st.end, st.start + GRID_MAX);
                renderGrid(holder, st.items.get(st.start).optString("Id"));
            });
            holder.addView(prev, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 16)));
        }
        int cols = effectiveGridCols();
        LinearLayout rowL = null;
        for (int i = st.start; i < st.end; i++) {
            if ((i - st.start) % cols == 0) { rowL = Ui.row(this); holder.addView(rowL); }
            View card = posterCard(st.items.get(i), false);
            ((PosterHolder) card.getTag()).gridIndex = i;
            rowL.addView(card, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 16), Ui.dp(this, 16)));
        }
        if (gridHasMore(st)) {
            int denom = Math.max(st.total, st.end);
            Button more = Ui.button(this, st.loading ? "加载中…"
                : "加载更多（" + st.end + (denom > st.end ? "/" + denom : "") + "）");
            more.setEnabled(!st.loading);
            more.setOnClickListener(v -> gridMore(holder));
            st.moreBtn = more;
            holder.addView(more, Ui.lpm(-2, -2, 0, Ui.dp(this, 4), 0, 0));
        }
        wireGridFocus(holder, cols);
        // 焦点恢复等布局完成再落（1.9.36）：未布局时卡顶坐标是旧值，
        // 锚定滚动按旧坐标算目标会整页跳一截
        final String fid = focusItemId != null ? focusItemId
            : (focusInside || st.focusFirst) && st.end > st.start
                ? st.items.get(st.start).optString("Id") : null;
        st.focusFirst = false;
        if (fid != null) holder.post(() -> focusCardById(holder, fid));
    }
    int countGridCards(LinearLayout holder) {
        int n = 0;
        for (int i = 0; i < holder.getChildCount(); i++) {
            View c = holder.getChildAt(i);
            if (c instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) c;
                for (int j = 0; j < g.getChildCount(); j++)
                    if (g.getChildAt(j).getTag() instanceof PosterHolder) n++;
            }
        }
        return n;
    }
    // 增量滑窗：只追加 [from,to) 新卡。1.9.34 修两处错乱源：
    // ①此前追加从新行起排，上一页末行不满时列位整体错开一截；
    // ②顶部逐卡回收把首行抽成残行、余卡左移与下行不对列。
    // 改为先补满现有末行、顶部整行回收并按首卡下标校准窗口起点。
    void appendGrid(LinearLayout holder, int from, int to, String focusItemId) {
        GridState st = grids.get(holder);
        if (st == null) return;
        if (st.moreBtn != null && st.moreBtn.getParent() == holder)
            holder.removeView(st.moreBtn);
        int cols = effectiveGridCols();
        LinearLayout rowL = null;
        for (int i = holder.getChildCount() - 1; i >= 0; i--) { // 现有末行
            View c = holder.getChildAt(i);
            if (c instanceof LinearLayout && countGridCards((LinearLayout) c) > 0) {
                rowL = (LinearLayout) c; break;
            }
        }
        int inRow = rowL == null ? cols : countGridCards(rowL);
        if (inRow >= cols) rowL = null;
        for (int i = from; i < to; i++) {
            if (rowL == null) { rowL = Ui.row(this); holder.addView(rowL); inRow = 0; }
            View card = posterCard(st.items.get(i), false);
            ((PosterHolder) card.getTag()).gridIndex = i;
            rowL.addView(card, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 16), Ui.dp(this, 16)));
            if (++inRow >= cols) rowL = null;
        }
        int removedH = 0; // 回收高度补偿（1.9.36）：顶部整行移除后内容上移，
        // 不补偿 scrollY 整页会跳一截、焦点列位漂移
        while (countGridCards(holder) > GRID_MAX) { // 顶部整行回收进池
            boolean removed = false;
            for (int i = 0; i < holder.getChildCount() && !removed; i++) {
                View c = holder.getChildAt(i);
                if (!(c instanceof LinearLayout) || countGridCards((LinearLayout) c) == 0) continue;
                int mh = c.getHeight();
                if (c.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) c.getLayoutParams();
                    mh += mlp.topMargin + mlp.bottomMargin;
                }
                removedH += mh;
                recyclePosters(c);
                holder.removeView(c);
                removed = true;
            }
            if (!removed) break;
        }
        if (removedH > 0) {
            ScrollView sv = ancestorScroll(holder);
            if (sv != null) {
                if (sv instanceof Ui.AnchoredScrollView
                        && ((Ui.AnchoredScrollView) sv).anim != null)
                    ((Ui.AnchoredScrollView) sv).anim.cancel();
                sv.scrollTo(sv.getScrollX(), Math.max(0, sv.getScrollY() - removedH));
            }
        }
        // 窗口起点以实际首卡为准（整行回收可能多回收几张）
        for (int i = 0; i < holder.getChildCount(); i++) {
            View c = holder.getChildAt(i);
            if (!(c instanceof ViewGroup)) continue;
            ViewGroup g = (ViewGroup) c;
            boolean found = false;
            for (int j = 0; j < g.getChildCount(); j++)
                if (g.getChildAt(j).getTag() instanceof PosterHolder) {
                    st.start = ((PosterHolder) g.getChildAt(j).getTag()).gridIndex;
                    found = true; break;
                }
            if (found) break;
        }
        if (st.start > 0) { // 上一页入口：有则更新文案，无则插到顶部
            if (st.prevBtn == null || st.prevBtn.getParent() != holder) {
                Button prev = Ui.button(this, "");
                prev.setOnClickListener(v -> {
                    st.start = Math.max(0, st.start - GRID_PAGE);
                    st.end = Math.min(st.end, st.start + GRID_MAX);
                    renderGrid(holder, st.items.get(st.start).optString("Id"));
                });
                st.prevBtn = prev;
                holder.addView(prev, 0, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 16)));
            }
            st.prevBtn.setText("↑ 上一页（第 " + (st.start + 1) + " 张起）");
        }
        if (gridHasMore(st)) {
            int denom = Math.max(st.total, st.end);
            if (st.moreBtn == null) {
                Button more = Ui.button(this, "");
                more.setOnClickListener(v -> gridMore(holder));
                st.moreBtn = more;
            }
            st.moreBtn.setEnabled(true);
            st.moreBtn.setText("加载更多（" + st.end + (denom > st.end ? "/" + denom : "") + "）");
            holder.addView(st.moreBtn, Ui.lpm(-2, -2, 0, Ui.dp(this, 4), 0, 0));
        } else st.moreBtn = null;
        wireGridFocus(holder, cols);
        if (focusItemId != null) holder.post(() -> focusCardById(holder, focusItemId));
    }
    void gridMore(LinearLayout holder) {
        GridState st = grids.get(holder);
        if (st == null || st.loading) return;
        if (st.end < st.items.size()) { // 本地已有下一页：增量滑窗
            int from = st.end;
            String fid = st.items.get(from).optString("Id");
            st.end = Math.min(st.items.size(), st.end + GRID_PAGE);
            if (st.end - st.start > GRID_MAX) st.start = st.end - GRID_MAX; // 顶卡回收
            appendGrid(holder, from, st.end, fid);
        } else if (!st.exhausted && st.urlFor != null) {
            st.pendingExpand = true;
            fetchGridPage(holder, st);
            if (st.moreBtn != null) { st.moreBtn.setEnabled(false); st.moreBtn.setText("加载中…"); }
        }
    }
    // 拉一页服务器数据追加进 state；整页被隐藏过滤掉时自动续拉下一页，不让用户点空页
    void fetchGridPage(LinearLayout holder, GridState st) {
        if (st.loading || st.exhausted) return;
        st.loading = true;
        Api.get(st.urlFor.apply(st.fetchedRaw), new Api.Cb() {
            public void ok(JSONObject o) {
                st.loading = false;
                if (grids.get(holder) != st || !alive(holder)) return; // 页已销毁/已换新查询
                JSONArray raw = Ui.arr(o, "Items");
                st.total = o.optInt("TotalRecordCount", st.fetchedRaw + raw.length());
                if (st.onTotal != null) st.onTotal.accept(st.total);
                st.fetchedRaw += raw.length();
                if (st.fetchedRaw >= st.total || raw.length() == 0) st.exhausted = true;
                JSONArray visible = filterHidden(raw);
                for (int i = 0; i < visible.length(); i++) st.items.add(visible.optJSONObject(i));
                if (visible.length() == 0 && !st.exhausted) { fetchGridPage(holder, st); return; }
                if (st.items.isEmpty()) {
                    clearHolder(holder);
                    if (st.onEmpty != null) st.onEmpty.run();
                    return;
                }
                if (st.pendingExpand) {
                    st.pendingExpand = false;
                    int from = st.end;
                    String fid = from < st.items.size()
                        ? st.items.get(from).optString("Id") : null;
                    st.end = Math.min(st.items.size(), st.end + GRID_PAGE);
                    if (st.end - st.start > GRID_MAX) st.start = st.end - GRID_MAX;
                    appendGrid(holder, from, st.end, fid);
                } else {
                    if (st.end == 0) st.end = Math.min(GRID_PAGE, st.items.size());
                    renderGrid(holder, null);
                }
            }
            public void err(String m) {
                st.loading = false;
                st.pendingExpand = false;
                if (grids.get(holder) != st || !alive(holder)) return;
                if (st.items.isEmpty() && st.onError != null) { st.onError.run(); return; }
                if (st.items.isEmpty()) {
                    // 首屏失败走统一错误态（重试由调用方 onEmpty 区分？此处直接给重试按钮）
                    errorState(holder, m, () -> {
                        clearHolder(holder);
                        holder.addView(Ui.skeletonRow(MainActivity.this, 7));
                        fetchGridPage(holder, st);
                    });
                } else {
                    toast("加载更多失败：" + m);
                    if (st.moreBtn != null) { // 恢复按钮可重试，焦点不丢
                        st.moreBtn.setEnabled(true);
                        st.moreBtn.setText("加载更多（" + st.end + "）");
                    }
                }
            }
        });
    }
    // 本地全量数据（影库客户端筛选结果）直接建窗，不走服务器分页
    void renderLocalGrid(LinearLayout holder, List<JSONObject> items, Runnable onEmpty) {
        GridState st = newGrid(holder, null, onEmpty);
        st.focusFirst = libRefilterFocus || countGridCards(holder) > 0;
        libRefilterFocus = false;
        st.items = items;
        st.total = items.size();
        st.fetchedRaw = items.size();
        st.exhausted = true;
        st.end = Math.min(GRID_PAGE, items.size());
        if (items.isEmpty()) { clearHolder(holder); if (onEmpty != null) onEmpty.run(); return; }
        renderGrid(holder, null);
    }

    // 收藏分组（Cuvee 式）：电影 / 剧集 / 单集与视频 分区横排，槽位顺序固定
    void showFavorites() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        LinearLayout favHead = Ui.row(this);
        favHead.addView(Ui.text(this, "♥ 我的收藏", 26, Ui.TEXT, true));
        View favSp = new View(this); favHead.addView(favSp, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) favSp.getLayoutParams()).weight = 1;
        Button favClear = Ui.button(this, "清除历史播放记录");
        favClear.setOnClickListener(v -> confirmClearHistory(this::showFavorites));
        favHead.addView(favClear);
        col.addView(favHead);
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        holder.addView(Ui.skeletonRow(this, 7));
        push(scroll(col));
        String[][] groups = {{"电影", "Movie"}, {"剧集", "Series"}, {"单集与视频", "Episode,Video"}};
        LinearLayout[] slots = new LinearLayout[groups.length];
        for (int i = 0; i < groups.length; i++) { slots[i] = Ui.col(this); }
        final int[] pending = {groups.length};
        final int[] found = {0};
        for (int i = 0; i < groups.length; i++) {
            final int gi = i;
            Api.get("/Users/" + Api.userId + "/Items?Filters=IsFavorite&Recursive=true"
                + "&IncludeItemTypes=" + groups[i][1] + "&Limit=60"
                + "&Fields=CommunityRating,ProductionYear,UserData,RecursiveItemCount,ImageTags&SortBy=SortName",
                new Api.Cb() {
                    public void ok(JSONObject o) {
                        if (!alive(holder)) return;
                        JSONArray items = filterHidden(Ui.arr(o, "Items"));
                        if (items.length() > 0) {
                            found[0] += items.length();
                            addRow(slots[gi], groups[gi][0] + "（" + o.optInt("TotalRecordCount", items.length()) + "）", items, false);
                        }
                        if (--pending[0] == 0) finishFavorites(holder, slots, found[0]);
                    }
                    public void err(String m) {
                        if (!alive(holder)) return;
                        if (--pending[0] == 0) finishFavorites(holder, slots, found[0]);
                    }
                });
        }
    }
    void finishFavorites(LinearLayout holder, LinearLayout[] slots, int found) {
        clearHolder(holder);
        if (found == 0) {
            holder.addView(Ui.empty(this, "还没有收藏", "在详情页点收藏，或长按海报添加"));
            return;
        }
        for (LinearLayout s : slots) if (s.getChildCount() > 0) holder.addView(s);
        holder.post(this::wirePageRowsVertical);
    }

    // ---------- 库浏览（筛选重做） ----------
    // 教训：旧版地区写死「中国大陆/美国」与条目实际值（China/USA 等）不匹配，
    // 且部分服务器不认 ProductionLocations 参数，筛选等于没生效；
    // 类型从 /Genres 拉会串入其他库（Music）。新版：进库重置全部筛选，
    // 类型/地区/年份只从本库条目实际值生成胶囊，筛选在客户端真过滤，列表必变。
    String libSort = "DateCreated", libFilter = "", libGenre = "", libYear = "", libRegion = "";
    String libViewId = "", libName = "", libType = "Movie,Series,Video", libCollType = "";
    boolean libScanTruncated = false;
    int libEntryGen = 0, libLoadGen = 0;
    List<JSONObject> libScan = null; // 本库条目扫描缓存（筛选/分面共用）
    int[] libDiagCounts = null; int libDiagTotal = 0; String libDiagStages = ""; // 空结果诊断
    LinearLayout libGridHolder = null;
    boolean libRefilterFocus = false; // 筛选变更后网格焦点落首卡

    Button capsule(String label) {
        Button b = Ui.button(this, label);
        b.setTextSize(13);
        b.setPadding(Ui.dp(this, 10), Ui.dp(this, 3), Ui.dp(this, 10), Ui.dp(this, 3));
        b.setMinHeight(Ui.dp(this, 32));
        b.setMinimumHeight(Ui.dp(this, 32));
        b.setMinWidth(0); b.setMinimumWidth(0); // 默认 minWidth 88dp 会把筛选行撑溢出压到下一组标签
        return b;
    }
    // 一行胶囊：选中白底黑字，焦点白底黑字，直接点选（不循环）
    View capsuleRow(String label, String[] labels, int sel, java.util.function.IntConsumer onPick) {
        LinearLayout rowL = Ui.row(this);
        rowL.setTag("capsuleRow");
        if (!label.isEmpty()) {
            TextView lab = Ui.text(this, label, 13, Ui.ACCENT, true);
            lab.setSingleLine(true);
            rowL.addView(lab, Ui.lpm(Ui.dp(this, 34), -2, 0, 0, Ui.dp(this, 5), 0));
        }
        LinearLayout caps = Ui.row(this);
        final int[] cur = {sel};
        List<Button> btns = new ArrayList<>();
        Runnable[] paint = new Runnable[1];
        paint[0] = () -> {
            for (int i = 0; i < btns.size(); i++) {
                boolean selected = i == cur[0];
                btns.get(i).setBackground(selected ? Ui.selectedCapsule(this) : Ui.glass(this, 999));
                btns.get(i).setElevation(selected ? Ui.dp(this, 8) : 0); // 选中金胶囊光晕
                btns.get(i).setTextColor(selected ? 0xFFFFFFFF : Ui.TEXT); // 选中深灰底白字
            }
        };
        for (int i = 0; i < labels.length; i++) {
            Button b = capsule(labels[i]);
            final int idx = i;
            b.setOnFocusChangeListener((v, f) -> {
                if (f) { lastCapsuleBtn = b; lastCapsuleIdx = idx;
                    // 焦点=白底黑字+浮起发光（与卡片白环同语言，无金边混搭），
                    // 选中=深灰胶囊白字，两者可辨
                    b.setBackground(Ui.round(0xFFFFFFFF, 999, this));
                    b.setTextColor(0xFF111111);
                } else paint[0].run();
                Ui.focusFx(b, f, this);
            });
            b.setOnKeyListener((v, code, ev) -> {
                if (ev.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
                if (code == android.view.KeyEvent.KEYCODE_DPAD_DOWN)
                    return moveCapsuleVertical(b, idx, 1);
                if (code == android.view.KeyEvent.KEYCODE_DPAD_UP)
                    return moveCapsuleVertical(b, idx, -1);
                return false;
            });
            b.setOnClickListener(v -> {
                if (cur[0] == idx) return;
                cur[0] = idx;
                paint[0].run();
                onPick.accept(idx);
            });
            btns.add(b);
            caps.addView(b, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 6), 0));
        }
        paint[0].run();
        for (Button b : btns) if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
        for (int i = 0; i < btns.size(); i++) {
            int l = FocusLogic.tabNext(i, btns.size(), FocusLogic.LEFT);
            int r = FocusLogic.tabNext(i, btns.size(), FocusLogic.RIGHT);
            btns.get(i).setNextFocusLeftId(l >= 0 ? btns.get(l).getId() : View.NO_ID);
            btns.get(i).setNextFocusRightId(r >= 0 ? btns.get(r).getId() : View.NO_ID);
        }
        HorizontalScrollView hs = new Ui.AnchoredHScrollView(this);
        hs.setHorizontalScrollBarEnabled(false);
        hs.setClipChildren(true); hs.setClipToPadding(true); // 胶囊溢出在本组内横滚，不压下一组标签
        hs.setFadingEdgeLength(Ui.dp(this, 24));
        hs.addView(caps);
        rowL.addView(hs, new LinearLayout.LayoutParams(0, -2, 1f));
        return rowL;
    }

    // ---- 筛选胶囊 ↔ 网格确定性进出（1.9.36，Emily 实拍：切换跳动）----
    // 胶囊行按视觉行分组（同排并列的分类/排序/状态算一行），上下逐视觉行、
    // 落点按横坐标就近；最后一行向下进网格首卡，网格首行向上回上次胶囊。
    Button lastCapsuleBtn; int lastCapsuleIdx = 0;
    void collectCapsuleRows(View v, List<View> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if ("capsuleRow".equals(v.getTag())) { out.add(v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectCapsuleRows(g.getChildAt(i), out);
        }
    }
    List<Button> capsuleButtons(View rowL) {
        List<Button> out = new ArrayList<>();
        collectButtons(rowL, out);
        return out;
    }
    void collectButtons(View v, List<Button> out) {
        if (v instanceof Button && v.isShown()) { out.add((Button) v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectButtons(g.getChildAt(i), out);
        }
    }
    static int[] locInWindow(View v) {
        int[] loc = new int[2]; v.getLocationInWindow(loc); return loc;
    }
    boolean moveCapsuleVertical(Button from, int idx, int dir) {
        if (stack.isEmpty()) return false;
        List<View> rows = new ArrayList<>();
        collectCapsuleRows(stack.peek(), rows);
        if (rows.isEmpty()) return false;
        int[] fl = locInWindow(from);
        int fromCx = fl[0] + from.getWidth() / 2, fromCy = fl[1] + from.getHeight() / 2;
        View bestRow = null; int bestDy = Integer.MAX_VALUE;
        for (View r : rows) {
            List<Button> bs = capsuleButtons(r);
            if (bs.isEmpty() || bs.contains(from)) continue;
            int[] rl = locInWindow(r);
            int cy = rl[1] + r.getHeight() / 2;
            int dy = (cy - fromCy) * dir;
            if (dy > Ui.dp(this, 10) && dy < bestDy) { bestDy = dy; bestRow = r; }
        }
        if (bestRow != null) {
            // 同一视觉行可能并列多组胶囊：取横坐标最近的按钮
            Button best = null; int bestDx = Integer.MAX_VALUE;
            for (View r : rows) {
                int[] rl = locInWindow(r);
                if (Math.abs(rl[1] + r.getHeight() / 2 - (fromCy + bestDy * dir)) > Ui.dp(this, 10))
                    continue;
                for (Button b : capsuleButtons(r)) {
                    int[] bl = locInWindow(b);
                    int dx = Math.abs(bl[0] + b.getWidth() / 2 - fromCx);
                    if (dx < bestDx) { bestDx = dx; best = b; }
                }
            }
            if (best != null) { best.requestFocus(); return true; }
        }
        if (dir > 0) { // 最后一行胶囊向下：进网格首卡，不靠几何猜
            View card = firstGridCardIn(stack.peek());
            if (card != null) { card.requestFocus(); return true; }
        }
        return false; // 向上无胶囊行：交几何去标题/筛选按钮
    }
    View firstGridCardIn(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) return null;
        if (v.getTag() instanceof PosterHolder && v.isFocusable()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = firstGridCardIn(g.getChildAt(i));
                if (f != null) return f;
            }
        }
        return null;
    }
    // 网格首行向上：回上次停留的胶囊（同页可见时），否则最后一行胶囊就近
    boolean focusCapsuleAbove(View fromCard) {
        if (stack.isEmpty()) return false;
        if (lastCapsuleBtn != null && lastCapsuleBtn.isShown()
                && isDescendant(stack.peek(), lastCapsuleBtn)) {
            lastCapsuleBtn.requestFocus(); return true;
        }
        List<View> rows = new ArrayList<>();
        collectCapsuleRows(stack.peek(), rows);
        if (rows.isEmpty()) return false;
        int[] cl = locInWindow(fromCard);
        int cx = cl[0] + fromCard.getWidth() / 2;
        View last = rows.get(rows.size() - 1);
        Button best = null; int bestDx = Integer.MAX_VALUE;
        for (Button b : capsuleButtons(last)) {
            int[] bl = locInWindow(b);
            int dx = Math.abs(bl[0] + b.getWidth() / 2 - cx);
            if (dx < bestDx) { bestDx = dx; best = b; }
        }
        if (best != null) { best.requestFocus(); return true; }
        return false;
    }
    boolean libFilterActive() {
        return !libGenre.isEmpty() || !libRegion.isEmpty() || !libYear.isEmpty()
            || !libFilter.isEmpty() || !libType.equals("Movie,Series,Video");
    }
    void showLibrary(String viewId, String name) { showLibrary(viewId, name, "", false); }
    void showLibrary(String viewId, String name, String collType) { showLibrary(viewId, name, collType, false); }
    void showLibrary(String viewId, String name, String collType, boolean replaceTop) {
        // 进库默认全部，绝不残留上个库筛选
        libSort = "DateCreated"; libFilter = ""; libGenre = ""; libYear = ""; libRegion = "";
        libType = "Movie,Series,Video";
        libViewId = viewId; libName = name; libCollType = collType == null ? "" : collType;
        libScan = null; libScanTruncated = false;
        libDiagCounts = null; libDiagTotal = 0; libDiagStages = "";
        final int entryGen = ++libEntryGen;
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, name, 24, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 8)));
        LinearLayout gridHolder = Ui.col(this);
        libGridHolder = gridHolder;
        // 第一行：分类 + 排序 + 状态（紧凑胶囊，横滚）
        LinearLayout rowA = Ui.row(this);
        // 所有库分类始终全显全部/电影/剧集，不按 CollectionType 隐藏入口；
        // 选电影/剧集走服务器 IncludeItemTypes 真查本库，查不到在空结果处明说
        String[] typeLabels = {"全部", "电影", "剧集"};
        String[] typeVals = {"Movie,Series,Video", "Movie", "Series"};
        View typeRow = capsuleRow("分类", typeLabels, 0, i -> {
            libType = typeVals[i];
            refreshLibGrid();
        });
        rowA.addView(typeRow, new LinearLayout.LayoutParams(0, -2, 1.1f));
        String[] sortLabels = {"最新", "评分", "年份", "名称"};
        String[] sortVals = {"DateCreated", "CommunityRating,SortName", "ProductionYear,SortName", "SortName"};
        View sortRow = capsuleRow("排序", sortLabels, 0, i -> {
            libSort = sortVals[i];
            refreshLibGrid();
        });
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1.4f); lp.leftMargin = Ui.dp(this, 18); rowA.addView(sortRow, lp); }
        String[] filtLabels = {"全部", "未看", "已看", "收藏"};
        String[] filtVals = {"", "IsUnplayed", "IsPlayed", "IsFavorite"};
        View filtRow = capsuleRow("状态", filtLabels, 0, i -> {
            libFilter = filtVals[i];
            refreshLibGrid();
        });
        { LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1.1f); lp.leftMargin = Ui.dp(this, 18); rowA.addView(filtRow, lp); }
        col.addView(rowA, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 6)));
        // 分面行（类型/地区/年份）：扫描本库条目后填充，只列本库实际有的值
        LinearLayout facetHolder = Ui.col(this);
        facetHolder.addView(Ui.text(this, "类型 / 地区 / 年份加载中…", 14, Ui.SUB, false));
        col.addView(facetHolder, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 4)));
        col.addView(gridHolder, Ui.lpm(-1, -2, 0, Ui.dp(this, 8), 0, 0));
        if (replaceTop && !stack.isEmpty()) {
            View old = stack.pop(); releasePage(old); root.removeView(old);
        }
        push(scroll(col));
        loadGrid(gridHolder, viewId, libType, 0);
        scanLibraryFacets(viewId, entryGen, facetHolder);
    }
    void scanLibraryFacets(String viewId, int entryGen, LinearLayout facetHolder) {
        scanLibraryPage(viewId, entryGen, facetHolder, 0, new ArrayList<>(), new java.util.HashSet<>());
    }
    void scanLibraryPage(String viewId, int entryGen, LinearLayout facetHolder,
            int start, List<JSONObject> acc, java.util.Set<String> seenIds) {
        String url = "/Users/" + Api.userId + "/Items?ParentId=" + viewId
            + "&Recursive=true&IncludeItemTypes=Movie,Series,Video&Limit=1000&StartIndex=" + start
            + "&Fields=Genres,ProductionLocations,ProductionYear,CommunityRating,UserData,DateCreated,SortName,RecursiveItemCount,ImageTags,BackdropImageTags";
        Api.get(url, new Api.Cb() {
            public void ok(JSONObject o) {
                if (entryGen != libEntryGen || !alive(facetHolder)) return; // 已切到别的库/已离页，丢弃防串扰
                JSONArray raw = Ui.arr(o, "Items");
                int total = o.optInt("TotalRecordCount", raw.length());
                JSONArray items = filterHidden(raw);
                int added = 0;
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    String id = it.optString("Id");
                    if (!id.isEmpty() && !seenIds.add(id)) continue; // 服务器忽略 StartIndex 时防重复/死循环
                    acc.add(it); added++;
                }
                // 分页扫完本库（上限 50000 防极端大库爆内存）；added==0 说明分页没推进，停
                if (start + raw.length() < total && acc.size() < 50000 && raw.length() > 0 && added > 0) {
                    scanLibraryPage(viewId, entryGen, facetHolder, start + raw.length(), acc, seenIds);
                    return;
                }
                final boolean truncated = start + raw.length() < total;
                libScanTruncated = truncated;
                libScan = acc;
                // 分面统计（遍历至多 10000 条 + 排序）放后台，主线程只建胶囊
                final List<JSONObject> scanSnap = new ArrayList<>(acc);
                libExec.execute(() -> {
                    Map<String, Integer> genres = new HashMap<>(), regions = new HashMap<>();
                    java.util.TreeSet<Integer> years = new java.util.TreeSet<>(Collections.reverseOrder());
                    for (JSONObject it : scanSnap) {
                        if (it == null) continue;
                        JSONArray g = Ui.arr(it, "Genres");
                        for (int j = 0; j < g.length(); j++)
                            if (!g.optString(j).isEmpty()) genres.merge(g.optString(j), 1, Integer::sum);
                        JSONArray r = Ui.arr(it, "ProductionLocations");
                        for (int j = 0; j < r.length(); j++)
                            if (!r.optString(j).isEmpty()) regions.merge(r.optString(j), 1, Integer::sum);
                        int y = it.optInt("ProductionYear", 0);
                        if (y > 1900) years.add(y);
                    }
                    List<String> genreVals = topKeys(genres, 30);
                    List<String> regionVals = topKeys(regions, 20);
                    List<String> yearVals = new ArrayList<>();
                    for (int y : years) { if (yearVals.size() >= 40) break; yearVals.add(String.valueOf(y)); }
                    Ui.main(() -> {
                        if (entryGen != libEntryGen || !alive(facetHolder)) return;
                        clearHolder(facetHolder);
                        if (!genreVals.isEmpty()) {
                            String[] labels = new String[genreVals.size() + 1];
                            labels[0] = "全部";
                            for (int i = 0; i < genreVals.size(); i++) labels[i + 1] = genreVals.get(i);
                            facetHolder.addView(capsuleRow("类型", labels, 0, i -> {
                                libGenre = i == 0 ? "" : genreVals.get(i - 1);
                                refreshLibGrid();
                            }), Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(MainActivity.this, 6)));
                        }
                        // 地区/年份各占一行整宽横滚（旧版挤一行互相溢出压标签）
                        if (!regionVals.isEmpty()) {
                            String[] labels = new String[regionVals.size() + 1];
                            labels[0] = "全部";
                            for (int i = 0; i < regionVals.size(); i++) labels[i + 1] = regionVals.get(i);
                            facetHolder.addView(capsuleRow("地区", labels, 0, i -> {
                                libRegion = i == 0 ? "" : regionVals.get(i - 1);
                                refreshLibGrid();
                            }), Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(MainActivity.this, 6)));
                        }
                        if (!yearVals.isEmpty()) {
                            String[] labels = new String[yearVals.size() + 1];
                            labels[0] = "全部";
                            for (int i = 0; i < yearVals.size(); i++) labels[i + 1] = yearVals.get(i);
                            facetHolder.addView(capsuleRow("年份", labels, 0, i -> {
                                libYear = i == 0 ? "" : yearVals.get(i - 1);
                                refreshLibGrid();
                            }));
                        }
                        if (truncated)
                            facetHolder.addView(Ui.text(MainActivity.this,
                                "本库条目超过 50000，地区筛选基于已扫描部分，分类/排序仍走服务器查询", 13, Ui.SUB, false),
                                Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 6), 0, 0));
                        if (facetHolder.getChildCount() == 0)
                            facetHolder.addView(Ui.text(MainActivity.this, "本库无类型/地区/年份信息", 14, Ui.SUB, false));
                        // 只有地区筛选依赖本地扫描；分类/排序/状态/类型/年份走服务器查询，
                        // 扫描完成绝不用本地子集覆盖服务器结果（电影出不来的根因之一）
                        if (!libRegion.isEmpty()) refreshLibGrid();
                    });
                });
            }
            public void err(String m) {
                if (entryGen != libEntryGen || !alive(facetHolder)) return;
                clearHolder(facetHolder);
                facetHolder.addView(Ui.text(MainActivity.this,
                    "类型/地区/年份加载失败：" + m, 14, Ui.SUB, false));
            }
        });
    }
    List<String> topKeys(Map<String, Integer> map, int limit) {
        List<String> keys = new ArrayList<>(map.keySet());
        keys.sort((a, b) -> {
            int c = Integer.compare(map.get(b), map.get(a));
            return c != 0 ? c : a.compareTo(b);
        });
        return keys.size() > limit ? keys.subList(0, limit) : keys;
    }
    void refreshLibGrid() {
        if (libGridHolder == null) return;
        libRefilterFocus = countGridCards(libGridHolder) > 0;
        // 分类/排序/状态/类型/年份：服务器真查本库（ParentId+Recursive+IncludeItemTypes），
        // 不用本地扫描子集判定有没有电影/剧集，扫描上限/分页/隐藏过滤都不会误杀。
        // 只有地区（部分服务器不认 ProductionLocations 参数）走本地扫描过滤。
        if (!libRegion.isEmpty() && libScan != null) renderLibScan();
        else loadGrid(libGridHolder, libViewId, libType, 0);
    }
    // 参数为筛选快照：后台过滤线程只读快照，用户连点胶囊改字段不影响在途计算
    static boolean libItemMatches(JSONObject it, String type, String genre,
            String region, String year, String filter) {
        if ((type.equals("Movie") || type.equals("Series"))
                && !LibQueryLogic.matchesCategory(it.optString("Type"),
                    it.optString("MediaType"), it.optBoolean("IsFolder"), type)) return false;
        if (!genre.isEmpty()) {
            boolean hit = false;
            JSONArray g = Ui.arr(it, "Genres");
            for (int i = 0; i < g.length(); i++) if (genre.equals(g.optString(i))) hit = true;
            if (!hit) return false;
        }
        if (!region.isEmpty()) {
            boolean hit = false;
            JSONArray r = Ui.arr(it, "ProductionLocations");
            for (int i = 0; i < r.length(); i++) if (region.equals(r.optString(i))) hit = true;
            if (!hit) return false;
        }
        if (!year.isEmpty() && !year.equals(String.valueOf(it.optInt("ProductionYear", 0))))
            return false;
        if (!filter.isEmpty()) {
            JSONObject ud = it.optJSONObject("UserData");
            boolean played = ud != null && ud.optBoolean("Played");
            boolean fav = ud != null && ud.optBoolean("IsFavorite");
            if (filter.equals("IsPlayed") && !played) return false;
            if (filter.equals("IsUnplayed") && played) return false;
            if (filter.equals("IsFavorite") && !fav) return false;
        }
        return true;
    }
    void renderLibScan() {
        final int gen = ++libLoadGen;
        final LinearLayout holder = libGridHolder;
        final List<JSONObject> scan = libScan;
        if (holder == null || scan == null) return;
        // 筛选条件快照，后台过滤+排序（至多 10000 条），主线程只建窗口内卡片
        final String type = libType, genre = libGenre, region = libRegion,
            year = libYear, filter = libFilter, sort = libSort;
        int[] counts = new int[6];
        for (JSONObject it : scan) counts[LibQueryLogic.bucketOf(
            it.optString("Type"), it.optBoolean("IsFolder"))]++;
        libDiagCounts = counts; libDiagTotal = scan.size();
        libDiagStages = "本地扫描" + scan.size() + "条筛选=0";
        libExec.execute(() -> {
            List<JSONObject> filtered = new ArrayList<>();
            for (JSONObject it : scan)
                if (libItemMatches(it, type, genre, region, year, filter)) filtered.add(it);
            filtered.sort((a, b) -> {
                if (sort.startsWith("CommunityRating"))
                    return Double.compare(b.optDouble("CommunityRating", 0), a.optDouble("CommunityRating", 0));
                if (sort.startsWith("ProductionYear"))
                    return Integer.compare(b.optInt("ProductionYear", 0), a.optInt("ProductionYear", 0));
                if (sort.equals("SortName"))
                    return a.optString("SortName", a.optString("Name"))
                        .compareTo(b.optString("SortName", b.optString("Name")));
                return b.optString("DateCreated").compareTo(a.optString("DateCreated"));
            });
            Ui.main(() -> {
                if (gen != libLoadGen || holder != libGridHolder || !alive(holder)) return;
                renderLocalGrid(holder, filtered, () -> addLibEmpty(holder));
            });
        });
    }
    void addLibEmpty(LinearLayout holder) {
        if (libFilterActive()) {
            String msg = "无符合内容";
            if (libType.equals("Movie") || libType.equals("Series")) {
                // 四策略真查后仍空：给构成+各策略诊断，不武断断言库类型
                boolean other = !libGenre.isEmpty() || !libRegion.isEmpty()
                    || !libYear.isEmpty() || !libFilter.isEmpty();
                msg = LibQueryLogic.emptyText(libType, libCollType, libDiagCounts,
                    libDiagTotal, libDiagStages, other);
            }
            holder.addView(Ui.text(this, msg, 18, Ui.TEXT, true),
                Ui.lpm(-2, -2, 0, Ui.dp(this, 20), 0, Ui.dp(this, 12)));
            Button clear = Ui.button(this, "清除筛选");
            clear.setOnClickListener(v -> showLibrary(libViewId, libName, libCollType, true));
            holder.addView(clear);
            clear.requestFocus();
        } else {
            holder.addView(Ui.text(this, "本库暂无内容", 17, Ui.SUB, false));
        }
    }
    void loadGrid(LinearLayout holder, String viewId, String types, int start) {
        // start 参数保留兼容旧调用点，实际分页由 GridState.fetchedRaw 驱动
        final int gen = ++libLoadGen;
        int keepH = holder.getHeight();
        boolean refilter = countGridCards(holder) > 0;
        clearHolder(holder);
        if (refilter && keepH > 0) holder.setMinimumHeight(keepH);
        holder.addView(Ui.skeletonRow(this, 7));
        libDiagCounts = null; libDiagTotal = 0; libDiagStages = "";
        if (types.equals("Movie") || types.equals("Series")) {
            // 分类四策略回退（LibQueryLogic）：A ParentId 严格类型 → B AncestorIds 放宽
            // → C 全类型扫描本地分类 → D 子文件夹逐个递归。任一命中即展示。
            loadLibStage(holder, viewId, types, LibQueryLogic.STAGE_A, gen, new StringBuilder());
            return;
        }
        // 服务器侧只带确认有效的参数（Genres/Years/Filters）；地区不带（部分服务器不认），靠客户端过滤
        final String sort = libSort, filter = libFilter, genre = libGenre, year = libYear;
        GridState st = newGrid(holder, startIdx ->
            "/Users/" + Api.userId + "/Items?ParentId=" + viewId + "&Recursive=true"
            + (types.equals("ALL") ? "" : "&IncludeItemTypes=" + types)
            + "&SortBy=" + sort + (sort.equals("SortName") ? "" : "&SortOrder=Descending")
            + (filter.isEmpty() ? "" : "&Filters=" + filter)
            + (genre.isEmpty() ? "" : "&Genres=" + Api.enc(genre))
            + (year.isEmpty() ? "" : "&Years=" + year)
            + "&StartIndex=" + startIdx + "&Limit=" + GRID_PAGE
            + "&Fields=CommunityRating,ProductionYear,UserData,RecursiveItemCount,ImageTags,BackdropImageTags",
            () -> {
                if (gen != libLoadGen) return;
                // 儿童库等内容可能是 Video/Episode 等类型：无筛选时放宽类型再查一次
                if (!libFilterActive() && !types.equals("ALL")) loadGrid(holder, viewId, "ALL", 0);
                else addLibEmpty(holder);
            });
        st.focusFirst = refilter;
        fetchGridPage(holder, st);
    }
    // 分类查询策略 A/B：服务器分页网格，空则进下一策略
    void loadLibStage(LinearLayout holder, String viewId, String category, int stage,
                      int gen, StringBuilder diag) {
        final String sort = libSort, filter = libFilter, genre = libGenre, year = libYear;
        GridState st = newGrid(holder, startIdx -> LibQueryLogic.stageUrl(
            Api.userId, viewId, category, stage, sort, filter, Api.enc(genre), year,
            startIdx, GRID_PAGE),
            () -> {
                if (gen != libLoadGen || !alive(holder)) return;
                diag.append(diag.length() == 0 ? "" : " · ")
                    .append(stage == LibQueryLogic.STAGE_A ? "A ParentId+" : "B AncestorIds+")
                    .append(LibQueryLogic.includeTypes(category, stage)).append("=0");
                if (stage == LibQueryLogic.STAGE_A)
                    loadLibStage(holder, viewId, category, LibQueryLogic.STAGE_B, gen, diag);
                else scanLibCategory(holder, viewId, category, gen, diag, 0,
                    new ArrayList<>(), new java.util.HashSet<>(), new int[6]);
            });
        st.onError = st.onEmpty; // 策略报错也回退下一策略，不直接甩错误页
        st.focusFirst = libRefilterFocus;
        fetchGridPage(holder, st);
    }
    // 策略 C：不限类型分页扫描本库（上限 20000 条防 TV 卡顿），本地按 Type/MediaType 分类，
    // 同时统计类型构成供空结果诊断。命中直接本地网格展示（含地区等全部筛选真过滤）。
    void scanLibCategory(LinearLayout holder, String viewId, String category, int gen,
                         StringBuilder diag, int start, List<JSONObject> acc,
                         java.util.Set<String> seen, int[] counts) {
        Api.get(LibQueryLogic.scanUrl(Api.userId, viewId, start, 1000), new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != libLoadGen || !alive(holder)) return;
                JSONArray raw = Ui.arr(o, "Items");
                int total = o.optInt("TotalRecordCount", start + raw.length());
                int added = 0;
                for (int i = 0; i < raw.length(); i++) {
                    JSONObject it = raw.optJSONObject(i);
                    if (it == null) continue;
                    String id = it.optString("Id");
                    if (!id.isEmpty() && !seen.add(id)) continue;
                    counts[LibQueryLogic.bucketOf(it.optString("Type"),
                        it.optBoolean("IsFolder"))]++;
                    acc.add(it); added++;
                }
                if (start + raw.length() < total && acc.size() < 20000
                        && raw.length() > 0 && added > 0) {
                    scanLibCategory(holder, viewId, category, gen, diag,
                        start + raw.length(), acc, seen, counts);
                    return;
                }
                libDiagCounts = counts; libDiagTotal = acc.size();
                final String type = category, g = libGenre, r = libRegion,
                    y = libYear, f = libFilter, sort = libSort;
                libExec.execute(() -> {
                    List<JSONObject> filtered = new ArrayList<>();
                    java.util.Set<String> hidden = hideUnlocked
                        ? java.util.Collections.emptySet() : hiddenIdSet();
                    for (JSONObject it : acc) {
                        if (hidden.contains(it.optString("Id"))) continue;
                        if (libItemMatches(it, type, g, r, y, f)) filtered.add(it);
                    }
                    filtered.sort((a, b) -> {
                        if (sort.startsWith("CommunityRating"))
                            return Double.compare(b.optDouble("CommunityRating", 0),
                                a.optDouble("CommunityRating", 0));
                        if (sort.startsWith("ProductionYear"))
                            return Integer.compare(b.optInt("ProductionYear", 0),
                                a.optInt("ProductionYear", 0));
                        if (sort.equals("SortName"))
                            return a.optString("SortName", a.optString("Name"))
                                .compareTo(b.optString("SortName", b.optString("Name")));
                        return b.optString("DateCreated").compareTo(a.optString("DateCreated"));
                    });
                    Ui.main(() -> {
                        if (gen != libLoadGen || !alive(holder)) return;
                        if (!filtered.isEmpty()) { renderLocalGrid(holder, filtered, null); return; }
                        diag.append(" · C 全类型扫描").append(acc.size()).append("条本地分类=0");
                        loadLibFolders(holder, viewId, category, gen, diag);
                    });
                });
            }
            public void err(String m) {
                if (gen != libLoadGen || !alive(holder)) return;
                diag.append(" · C 扫描失败");
                loadLibFolders(holder, viewId, category, gen, diag);
            }
        });
    }
    // 策略 D：枚举本库子文件夹（上限 50 个）逐个 Recursive 查分类类型，去重汇总
    void loadLibFolders(LinearLayout holder, String viewId, String category, int gen,
                        StringBuilder diag) {
        Api.get("/Users/" + Api.userId + "/Items?ParentId=" + viewId
            + "&IncludeItemTypes=Folder,BoxSet&Limit=50&Fields=IsFolder", new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != libLoadGen || !alive(holder)) return;
                List<String> folderIds = new ArrayList<>();
                JSONArray raw = Ui.arr(o, "Items");
                for (int i = 0; i < raw.length(); i++) {
                    JSONObject it = raw.optJSONObject(i);
                    if (it != null && !it.optString("Id").isEmpty()
                            && !it.optString("Id").equals(viewId))
                        folderIds.add(it.optString("Id"));
                }
                queryLibFolder(holder, category, gen, diag, folderIds, 0,
                    new ArrayList<>(), new java.util.HashSet<>());
            }
            public void err(String m) {
                if (gen != libLoadGen || !alive(holder)) return;
                diag.append(" · D 子文件夹枚举失败");
                libDiagStages = diag.toString();
                clearHolder(holder); addLibEmpty(holder);
            }
        });
    }
    void queryLibFolder(LinearLayout holder, String category, int gen, StringBuilder diag,
                        List<String> folderIds, int idx, List<JSONObject> acc,
                        java.util.Set<String> seen) {
        if (idx >= folderIds.size()) {
            if (gen != libLoadGen || !alive(holder)) return;
            diag.append(" · D 子文件夹").append(folderIds.size())
                .append("个递归=").append(acc.size());
            libDiagStages = diag.toString();
            if (!acc.isEmpty()) renderLocalGrid(holder, acc, null);
            else { clearHolder(holder); addLibEmpty(holder); }
            return;
        }
        final String sort = libSort, filter = libFilter, genre = libGenre, year = libYear;
        Api.get(LibQueryLogic.stageUrl(Api.userId, folderIds.get(idx), category,
            LibQueryLogic.STAGE_B, sort, filter, Api.enc(genre), year, 0, 60), new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != libLoadGen || !alive(holder)) return;
                JSONArray items = filterHidden(Ui.arr(o, "Items"));
                for (int i = 0; i < items.length(); i++) {
                    JSONObject it = items.optJSONObject(i);
                    if (it == null) continue;
                    // 本地再核分类，防服务器忽略 IncludeItemTypes 串入单集等
                    if (!LibQueryLogic.matchesCategory(it.optString("Type"),
                            it.optString("MediaType"), it.optBoolean("IsFolder"), category)
                            && !it.optString("Type").equals(category)) continue;
                    String id = it.optString("Id");
                    if (!id.isEmpty() && seen.add(id)) acc.add(it);
                }
                queryLibFolder(holder, category, gen, diag, folderIds, idx + 1, acc, seen);
            }
            public void err(String m) {
                if (gen != libLoadGen || !alive(holder)) return;
                queryLibFolder(holder, category, gen, diag, folderIds, idx + 1, acc, seen);
            }
        });
    }

    // ---------- 搜索（1.9.41：搜索区居中 + 防抖自动搜 + 确定性焦点）----------
    int searchGen = 0;
    void showSearch() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        Ui.noClip(col);
        // 顶部搜索区整体水平居中（电视安全区内）：标题/输入行/最近搜索
        // 同属一个居中容器，不再偏左贴边；结果网格保持全宽正常排布。
        LinearLayout head = Ui.col(this);
        head.setGravity(Gravity.CENTER_HORIZONTAL);
        Ui.noClip(head);
        col.addView(head, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 6)));
        TextView title = Ui.text(this, "搜索", 26, Ui.TEXT, true);
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams titleLp = Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 6));
        titleLp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(title, titleLp);
        TextView sub = Ui.text(this, "输入片名，搜索电影与剧集", 14, Ui.SUB, false);
        sub.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams subLp = Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 18));
        subLp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(sub, subLp);
        LinearLayout bar = Ui.row(this);
        bar.setGravity(Gravity.CENTER);
        Ui.noClip(bar);
        EditText q = Ui.input(this, "输入片名", false);
        q.setGravity(Gravity.CENTER_VERTICAL);
        q.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        Button go = Ui.button(this, "搜索");
        go.setMinWidth(Ui.dp(this, 104));
        // 输入框宽随屏宽收放并居中：大屏不无限拉长，小屏/720p 不溢出安全区
        int inputDp = Math.max(300, Math.min(640,
            Ui.screenWDp(this) - Ui.safeX(this) * 2 - 140));
        bar.addView(q, Ui.lpm(Ui.dp(this, inputDp), -2, 0, 0, Ui.dp(this, 14), 0));
        bar.addView(go);
        LinearLayout.LayoutParams barLp = Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 14));
        barLp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(bar, barLp);
        TextView status = Ui.text(this, "输入后自动搜索，或点「搜索」", 14, Ui.SUB, false);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusLp = Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 10));
        statusLp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(status, statusLp);
        // 最近搜索居中一行，词多时在本行内横滚（锚定滚动），不溢出压边
        LinearLayout histRow = Ui.row(this);
        histRow.setGravity(Gravity.CENTER);
        Ui.noClip(histRow);
        HorizontalScrollView histScroll = new Ui.AnchoredHScrollView(this);
        histScroll.setFillViewport(true);
        histScroll.addView(histRow, new FrameLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams histLp = Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 14));
        histLp.gravity = Gravity.CENTER_HORIZONTAL;
        head.addView(histScroll, histLp);
        LinearLayout results = Ui.col(this);
        col.addView(results, Ui.lpm(-1, -2, 0, 0, 0, 0));
        List<Button> histBtns = new ArrayList<>();
        try {
            JSONArray hist = new JSONArray(prefs.getString("searchHistory", "[]"));
            if (hist.length() > 0) histRow.addView(Ui.text(this, "最近搜索：", 14, Ui.SUB, false),
                Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 10), 0));
            for (int i = 0; i < hist.length(); i++) {
                String term = hist.optString(i);
                Button hb = Ui.button(this, term);
                hb.setTextSize(14);
                hb.setPadding(Ui.dp(this, 18), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 8));
                hb.setMinHeight(Ui.dp(this, 40));
                // 焦点白底纯黑字加粗（实拍白胶囊字发灰看不清）：显式锁死对比，不靠默认
                hb.setOnFocusChangeListener((v, f) -> {
                    hb.setBackground(f ? Ui.round(0xFFFFFFFF, 999, this) : Ui.glass(this, 999));
                    hb.setTextColor(f ? 0xFF000000 : Ui.TEXT);
                    hb.setTypeface(android.graphics.Typeface.create("sans-serif",
                        f ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
                    Ui.focusFx(hb, f, this);
                });
                hb.setOnClickListener(v -> { q.setText(term); q.setSelection(term.length()); go.performClick(); });
                hb.setOnLongClickListener(v -> { // 长按删单条最近搜索
                    try {
                        JSONArray cur = new JSONArray(prefs.getString("searchHistory", "[]"));
                        JSONArray out = new JSONArray();
                        for (int j = 0; j < cur.length(); j++)
                            if (!cur.optString(j).equals(term)) out.put(cur.optString(j));
                        prefs.edit().putString("searchHistory", out.toString()).apply();
                    } catch (Exception ignored) {}
                    int idx = histBtns.indexOf(hb);
                    histBtns.remove(hb);
                    histRow.removeView(hb); toast("已删除「" + term + "」");
                    if (histBtns.size() <= 1) showSearch(); // 只剩标签/清除钮则整页刷新
                    else histBtns.get(Math.min(idx, histBtns.size() - 1)).requestFocus();
                    return true;
                });
                histBtns.add(hb);
                histRow.addView(hb, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 10), 0));
            }
            if (hist.length() > 0) {
                Button clearHist = Ui.button(this, "清除");
                clearHist.setTextSize(13);
                clearHist.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
                clearHist.setMinHeight(Ui.dp(this, 40));
                clearHist.setBackground(null); clearHist.setTextColor(Ui.FAINT); // 清除入口低调
                clearHist.setOnFocusChangeListener((v, f) -> {
                    clearHist.setBackground(f ? Ui.round(0xFFFFFFFF, 999, this) : null);
                    clearHist.setTextColor(f ? 0xFF000000 : Ui.FAINT);
                    Ui.focusFx(clearHist, f, this);
                });
                clearHist.setOnClickListener(v -> {
                    prefs.edit().remove("searchHistory").apply();
                    toast("最近搜索已清除"); showSearch();
                });
                histBtns.add(clearHist);
                histRow.addView(clearHist, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 10), 0));
            }
        } catch (Exception ignored) {}
        if (histBtns.isEmpty()) histScroll.setVisibility(View.GONE);
        final String[] lastTerm = {""};
        final Runnable[] pendingAuto = {null};
        // record=true 才写最近搜索：防抖自动搜的半截词不污染历史
        java.util.function.Consumer<Boolean>[] runSearchBox = new java.util.function.Consumer[1];
        runSearchBox[0] = record -> {
            String term = q.getText().toString().trim();
            if (term.isEmpty()) {
                if (record) { toast("先输入片名"); q.requestFocus(); }
                return;
            }
            if (!record && term.equals(lastTerm[0])) return; // 同词不重复请求
            lastTerm[0] = term;
            if (record) try {
                JSONArray hist = new JSONArray(prefs.getString("searchHistory", "[]"));
                JSONArray out = new JSONArray().put(term);
                for (int i = 0; i < hist.length() && out.length() < 8; i++)
                    if (!hist.optString(i).equals(term)) out.put(hist.optString(i));
                prefs.edit().putString("searchHistory", out.toString()).apply();
            } catch (Exception ignored) {}
            final int gen = ++searchGen;
            status.setText("正在搜索「" + term + "」…");
            clearHolder(results);
            TextView rt = Ui.text(this, "「" + term + "」的结果", 21, Ui.TEXT, true);
            rt.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams rtLp = Ui.lpm(-2, -2, 0, Ui.dp(this, 10), 0, Ui.dp(this, 12));
            rtLp.gravity = Gravity.CENTER_HORIZONTAL;
            results.addView(rt, rtLp);
            LinearLayout gridHolder = Ui.col(this);
            results.addView(gridHolder, Ui.lpm(-1, -2, 0, 0, 0, 0));
            gridHolder.addView(Ui.skeletonRow(this, 7));
            GridState st = newGrid(gridHolder, start ->
                "/Users/" + Api.userId + "/Items?SearchTerm=" + Api.enc(term)
                + "&IncludeItemTypes=Movie,Series&Recursive=true&StartIndex=" + start
                + "&Limit=" + GRID_PAGE + "&Fields=CommunityRating,ProductionYear,UserData",
                () -> {
                    if (gen != searchGen) return;
                    status.setText("没有找到「" + term + "」");
                    clearHolder(results);
                    results.addView(Ui.empty(MainActivity.this,
                        "没有找到「" + term + "」", "换个关键词，或检查服务器媒体库"));
                });
            // 网格首行向上回最近搜索首个（无历史回输入框），不靠几何乱跳
            st.focusAbove = histBtns.isEmpty() ? q : histBtns.get(0);
            st.onTotal = total -> {
                if (gen == searchGen && total > 0)
                    status.setText("找到 " + total + " 个结果");
            };
            st.onError = () -> {
                if (gen != searchGen) return;
                status.setText("搜索失败");
                errorState(results, "搜索请求失败", () -> { lastTerm[0] = ""; runSearchBox[0].accept(record); });
            };
            fetchGridPage(gridHolder, st);
        };
        Runnable manual = () -> {
            if (pendingAuto[0] != null) { q.removeCallbacks(pendingAuto[0]); pendingAuto[0] = null; }
            lastTerm[0] = ""; // 手动点搜索同词也真查（刷新结果）
            runSearchBox[0].accept(true);
        };
        go.setOnClickListener(v -> manual.run());
        q.setOnEditorActionListener((v, a, e) -> { manual.run(); return true; });
        // 输入防抖：停打 700ms 自动搜，连续输入只发最后一次；清空即清结果
        q.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            public void onTextChanged(CharSequence s, int a, int b, int c) {}
            public void afterTextChanged(android.text.Editable s) {
                if (pendingAuto[0] != null) q.removeCallbacks(pendingAuto[0]);
                String term = s.toString().trim();
                if (term.isEmpty()) {
                    searchGen++; lastTerm[0] = "";
                    status.setText("");
                    clearHolder(results);
                    return;
                }
                pendingAuto[0] = () -> { if (alive(q)) runSearchBox[0].accept(false); };
                q.postDelayed(pendingAuto[0], 700);
            }
        });
        // 确定性焦点路径：输入框↔搜索按钮↔最近搜索↔结果网格，
        // 上下左右显式接线、边缘停住，不靠几何寻焦乱跳串组
        for (View v : new View[]{q, go}) if (v.getId() == View.NO_ID) v.setId(View.generateViewId());
        for (Button b : histBtns) if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
        q.setNextFocusRightId(go.getId());
        q.setNextFocusLeftId(q.getId());
        q.setNextFocusUpId(q.getId());
        go.setNextFocusLeftId(q.getId());
        go.setNextFocusRightId(go.getId());
        go.setNextFocusUpId(go.getId());
        java.util.function.Supplier<View> belowHead = () ->
            !histBtns.isEmpty() ? histBtns.get(0) : firstGridCardIn(results);
        q.setOnKeyListener((v, code, ev) -> {
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.getAction() == KeyEvent.ACTION_DOWN) {
                View t = belowHead.get();
                if (t != null) t.requestFocus();
                return true; // 无下方目标停住，不几何乱窜
            }
            return false; // 左右留给光标移动
        });
        go.setOnKeyListener((v, code, ev) -> {
            if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.getAction() == KeyEvent.ACTION_DOWN) {
                View t = belowHead.get();
                if (t != null) t.requestFocus();
                return true;
            }
            return false;
        });
        for (int i = 0; i < histBtns.size(); i++) {
            Button b = histBtns.get(i);
            b.setNextFocusLeftId(i > 0 ? histBtns.get(i - 1).getId() : b.getId());
            b.setNextFocusRightId(i < histBtns.size() - 1 ? histBtns.get(i + 1).getId() : b.getId());
            b.setNextFocusUpId(q.getId());
            b.setOnKeyListener((v, code, ev) -> {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN && ev.getAction() == KeyEvent.ACTION_DOWN) {
                    View card = firstGridCardIn(results);
                    if (card != null) card.requestFocus();
                    return true; // 无结果停住
                }
                return false;
            });
        }
        push(scroll(col));
        q.requestFocus();
    }

    // ---------- 设置 ----------
    LinearLayout settingsCol;
    final java.util.LinkedHashMap<String, LinearLayout> settingsGroups = new java.util.LinkedHashMap<>();
    String settingsCat = "通用";
    // 设置左分类导航（1.9.31，Emily：不要一条长列表滚到底）：
    // 通用/服务器/界面/播放/音频/字幕/弹幕/网络/备份与缓存/关于，无会员行；
    // 服务器靠前，退出/添加在该分类顶部一屏可见。观看统计归通用。
    static String settingsCatOf(String section) {
        switch (section) {
            case "服务器": return "服务器";
            case "界面": return "界面";
            case "播放": return "播放";
            case "音频": return "音频";
            case "字幕": return "字幕";
            case "弹幕": return "弹幕";
            case "网络": return "网络";
            case "备份": case "缓存": return "备份与缓存";
            case "关于": return "关于";
            default: return "通用"; // 通用/观看统计
        }
    }
    static boolean isEncryptedKey(String key) {
        switch (key) {
            case "danmakuApi": case "aiTransKey": case "tmdbApiKey": case "omdbApiKey":
            case "webdavPass": case "webdavUrl": case "socksProxyPass":
            case "httpProxy": case "socksProxy": case "updateUrl":
                return true;
            default:
                String k = key.toLowerCase(Locale.US);
                return k.contains("key") || k.contains("pass") || k.contains("token");
        }
    }
    // 首启/隐私版本升级弹窗：同意才记录版本，不同意退出
    void maybeShowPrivacyConsent() {
        if (Settings.privacyAgreed(this)) return;
        TextView tv = Ui.text(this, Diagnostics.PRIVACY, 16, Ui.TEXT, false);
        tv.setPadding(Ui.dp(this, 28), Ui.dp(this, 20), Ui.dp(this, 28), Ui.dp(this, 20));
        ScrollView sv = new Ui.AnchoredScrollView(this); sv.addView(tv);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("隐私说明").setView(sv).setCancelable(false)
            .setPositiveButton("同意并继续", (d, w) -> prefs.edit()
                .putInt("privacyAgreedVersion", Settings.PRIVACY_VERSION).apply())
            .setNegativeButton("不同意，退出", (d, w) -> finish())
            .show();
    }
    void editPrefText(String key, String title) {
        EditText et = Ui.input(this, title, false);
        boolean isPin = key.equals("hidePin") || key.equals("childPin");
        et.setText(isPin ? "" : key.equals("aiTransUrl") ? Settings.aiTransUrl(this)
            : key.equals("aiTransModel") ? Settings.aiTransModel(this) : prefs.getString(key, ""));
        if (isPin) et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
            | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        // 密钥类不明文回显/输入（大屏可见）
        // 含凭据/token 的键：不明文回显、加密落盘（SecureStore）
        boolean isSecret = isEncryptedKey(key);
        if (isSecret) {
            et.setText("");
            et.setHint("留空不修改，输入新值覆盖，点清除删除");
            et.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title).setView(et)
            .setPositiveButton("保存", (d, w) -> {
                String v = et.getText().toString().trim();
                if (!(isSecret && v.isEmpty())) {
                    if (isPin) prefs.edit().putString(key, hashPin(v)).apply();
                    else if (isSecret) SecureStore.put(prefs, key, v);
                    else prefs.edit().putString(key, v).apply();
                }
                Api.applyProxyProps(this); toast("已保存");
                showSettings(); // 刷新行文案（同 tag 替换栈顶，不压栈）
            })
            .setNeutralButton(isSecret || isPin ? "清除" : null, (d, w) -> {
                prefs.edit().remove(key).apply();
                Api.applyProxyProps(this); toast("已清除");
                showSettings();
            })
            .setNegativeButton("取消", null).show();
        et.requestFocus();
    }
    final java.util.Map<LinearLayout, String> lastSectionTitle = new java.util.HashMap<>();
    void section(String t) {
        String cat = settingsCatOf(t);
        LinearLayout g = settingsGroups.get(cat);
        if (g == null) { g = Ui.col(this); settingsGroups.put(cat, g); }
        settingsCol = g;
        if (!t.equals(cat)) return; // 子组（界面/音频/备份/缓存等）不另起标题，续排在大类下
        if (t.equals(lastSectionTitle.get(g))) return; // 同组续写不重复标题
        lastSectionTitle.put(g, t);
        // Cuvee 设置栏目题：纯白粗体，无竖线
        g.addView(Ui.text(this, t, 24, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, Ui.dp(this, 36), 0, Ui.dp(this, 14)));
    }
    // Cuvee 设置行：深色圆角行，标签左、值右灰、›（开关行无 ›），焦点白底
    LinearLayout settingsRow(String name, String value, boolean chevron, TextView[] valueOut) {
        LinearLayout row = Ui.row(this);
        row.setFocusable(true); row.setClickable(true); Ui.hoverFocus(row);
        row.setBackground(Ui.round(0xFF1B2831, 20, this));
        row.setPadding(Ui.dp(this, 28), Ui.dp(this, 20), Ui.dp(this, 28), Ui.dp(this, 20));
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView label = Ui.text(this, name, 20, Ui.TEXT, false);
        label.setMaxLines(2);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, -2, 1f);
        row.addView(label, llp);
        TextView val = Ui.text(this, value, 18, 0xFF9AA3AD, false);
        val.setSingleLine(true);
        row.addView(val, Ui.lpm(-2, -2, Ui.dp(this, 16), 0, 0, 0));
        if (valueOut != null) valueOut[0] = val;
        TextView chev = Ui.text(this, chevron ? "›" : "", 26, 0xFF9AA3AD, false);
        row.addView(chev, Ui.lpm(-2, -2, Ui.dp(this, 10), 0, 0, 0));
        row.setOnFocusChangeListener((v, f) -> {
            row.setBackground(Ui.round(f ? 0xFFFFFFFF : 0xFF1B2831, 20, this));
            label.setTextColor(f ? 0xFF111114 : Ui.TEXT);
            val.setTextColor(f ? 0xFF55555F : 0xFF9AA3AD);
            chev.setTextColor(f ? 0xFF55555F : 0xFF9AA3AD);
            Ui.focusFx(row, f, this);
        });
        settingsCol.addView(row, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 12)));
        return row;
    }
    // 点击循环切换的设置行
    void cycleRow(String name, String[] labels, int curIdx, java.util.function.IntConsumer apply) {
        cycleRow(name, labels, curIdx, apply, true);
    }
    void cycleRow(String name, String[] labels, int curIdx,
            java.util.function.IntConsumer apply, boolean chevron) {
        final int[] idx = {Math.max(0, Math.min(labels.length - 1, curIdx))};
        TextView[] val = new TextView[1];
        LinearLayout row = settingsRow(name, labels[idx[0]], chevron, val);
        row.setOnClickListener(v -> {
            idx[0] = (idx[0] + 1) % labels.length;
            apply.accept(idx[0]);
            val[0].setText(labels[idx[0]]);
        });
    }
    void boolRow(String name, boolean cur, java.util.function.Consumer<Boolean> apply) {
        cycleRow(name, new String[]{"关", "开"}, cur ? 1 : 0, i -> apply.accept(i == 1), false);
    }
    void actionRow(String name, Runnable r) {
        LinearLayout row = settingsRow(name, "", true, null);
        row.setOnClickListener(v -> r.run());
    }

    View findFirstFocusable(View v) {
        if (v == null) return null;
        if (v.isFocusable() && v.isShown()) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findFirstFocusable(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }
    void showSettings() {
        String pin = prefs.getString("childPin", "");
        if (!pin.isEmpty() && !pinUnlocked) {
            EditText input = Ui.input(this, "输入儿童锁 PIN", true);
            input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
                | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("儿童锁")
                .setView(input)
                .setPositiveButton("解锁", (d, w) -> {
                    if (pinMatches(input.getText().toString(), pin, "childPin")) { pinUnlocked = true; showSettings(); }
                    else toast("PIN 不对");
                })
                .setNegativeButton("取消", null).show();
            return;
        }
        settingsGroups.clear();
        lastSectionTitle.clear();
        LinearLayout col = Ui.col(this);
        settingsCol = col;

        // ===== 设置功能按 Cuvee 图顺序（1.9.11）：通用→播放→字幕→网络→关于，无会员行 =====
        // 每大类先排 Cuvee 图上的功能（同序同名），Musely 其余设置在下方续排进对应大类。
        section("通用");
        boolRow("首页大海报", Settings.homeBigPoster(this),
            v -> prefs.edit().putBoolean("homeBigPoster", v).apply());

        section("播放");
        cycleRow("连续播放", new String[]{"仅剧集", "全部", "关"}, Settings.autoNextMode(this),
            i -> prefs.edit().putInt("autoNextMode", i).putBoolean("autoNext", i != 2).apply());
        float[] spdVals = {0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f};
        String[] spdLabels = {"0.5x", "0.75x", "标准", "1.25x", "1.5x", "2x"};
        int spdIdx = 2; float curSpd = Settings.defaultSpeed(this);
        for (int i = 0; i < spdVals.length; i++) if (spdVals[i] == curSpd) spdIdx = i;
        cycleRow("播放速度", spdLabels, spdIdx,
            i -> prefs.edit().putFloat("defaultSpeed", spdVals[i]).apply());
        int[] seekVals = {5, 10, 15, 30};
        String[] seekLabels = {"5s", "10s", "15s", "30s"};
        int seekIdx = 2;
        for (int i = 0; i < seekVals.length; i++) if (seekVals[i] == Settings.seekSec(this)) seekIdx = i;
        cycleRow("快进 / 快退", seekLabels, seekIdx,
            i -> prefs.edit().putInt("seekSec", seekVals[i]).apply());
        boolRow("自动跳过片头片尾",
            Settings.skipIntroSec(this) > 0 || Settings.skipOutroSec(this) > 0,
            v -> prefs.edit()
                .putInt("skipIntroSec", v ? Math.max(90, Settings.skipIntroSec(this)) : 0)
                .putInt("skipOutroSec", v ? Math.max(30, Settings.skipOutroSec(this)) : 0).apply());
        cycleRow("HDR 输出", new String[]{"SDR 映射", "HDR 直通"}, Settings.hdrOutput(this),
            i -> prefs.edit().putInt("hdrOutput", i).apply());
        boolRow("音频直通", Settings.audioPassthrough(this),
            v -> prefs.edit().putBoolean("audioPassthrough", v).apply());

        section("字幕");
        String[] langVals = {"und", "chi", "eng"};
        String[] langLabels = {"自动", "中文", "英文"};
        int subLangIdx = 0;
        for (int i = 0; i < langVals.length; i++) if (langVals[i].equals(Settings.subLang(this))) subLangIdx = i;
        cycleRow("首选语言", langLabels, subLangIdx,
            i -> prefs.edit().putString("subLang", langVals[i]).apply());
        cycleRow("文字大小", new String[]{"小", "默认", "大", "特大"}, Settings.subSize(this),
            i -> prefs.edit().putInt("subSize", i).apply());
        cycleRow("文字颜色", new String[]{"默认", "黄色"}, Settings.subColor(this),
            i -> prefs.edit().putInt("subColor", i).apply());
        boolRow("加粗文字", Settings.subFont(this) == 4,
            v -> prefs.edit().putInt("subFont", v ? 4 : 0).apply());
        LinearLayout aiRow = settingsRow("\u2726 AI 字幕",
            Settings.aiTransUrl(this).isEmpty() ? "未配置" : "已配置", true, null);
        aiRow.setOnClickListener(v -> {
            if (!prefs.getBoolean("aiNoticeShown", false)) {
                new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("AI 字幕翻译")
                    .setMessage("使用翻译时，字幕文本将发送到你配置的 AI 接口。"
                        + (BuildFlags.PERSONAL ? "当前预置免费源，可改成自己的 API 或清空停用。"
                            : "需填写自己的 API 地址与 Key，未配置不请求。"))
                    .setPositiveButton("知道了", (d, w) -> {
                        prefs.edit().putBoolean("aiNoticeShown", true).apply();
                        aiRow.performClick();
                    })
                    .setNegativeButton("取消", null).show();
                return;
            }
            new AlertDialog.Builder(this,
                android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("AI 字幕")
            .setItems(new String[]{BuildFlags.PERSONAL
                        ? "API 地址（预置免费源，可改，清空停用）" : "API 地址（自备，清空停用）", "API Key",
                    "模型：" + Settings.aiTransModel(this),
                    BuildFlags.PERSONAL ? "恢复免费源默认" : "清除 AI 配置"}, (d, w) -> {
                if (w == 0) editPrefText("aiTransUrl", "AI 字幕 API 地址（OpenAI 兼容），清空停用");
                else if (w == 1) editPrefText("aiTransKey", "AI 字幕 API Key");
                else if (w == 2) editPrefText("aiTransModel", "AI 字幕模型名");
                else {
                    prefs.edit().remove("aiTransUrl").remove("aiTransKey").remove("aiTransModel").apply();
                    toast(BuildFlags.PERSONAL ? "已恢复免费源默认" : "已清除 AI 配置"); showSettings();
                }
            }).show();
        });

        section("弹幕");
        boolRow("弹幕", Settings.danmakuOn(this), v -> {
            if (v && !prefs.getBoolean("danmakuNoticeShown", false)) {
                new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("开启弹幕")
                    .setMessage("播放时将把片名/季集/文件名发送到你配置的弹幕 API 地址匹配弹幕，"
                        + "不发送服务器账号与 token。可随时在此关闭。")
                    .setPositiveButton("开启", (d, w) -> {
                        prefs.edit().putBoolean("danmakuOn", true)
                            .putBoolean("danmakuNoticeShown", true).apply();
                        showSettings();
                    })
                    .setNegativeButton("取消", (d, w) -> showSettings()).show();
            } else prefs.edit().putBoolean("danmakuOn", v).apply();
        });
        LinearLayout dmApiRow = settingsRow("弹幕 API 地址",
            Settings.danmakuApi(this).isEmpty() ? "未配置" : "已配置", true, null);
        dmApiRow.setOnClickListener(v -> editPrefText("danmakuApi",
            "弹幕 API 地址（弹弹play 兼容，含 token 路径）"));
        cycleRow("弹幕不透明度", new String[]{"50%", "70%", "85%", "100%"},
            Settings.danmakuOpacity(this),
            i -> prefs.edit().putInt("danmakuOpacity", i).apply());
        cycleRow("弹幕字号", new String[]{"小", "默认", "大", "特大"},
            Settings.danmakuSize(this),
            i -> prefs.edit().putInt("danmakuSize", i).apply());
        cycleRow("弹幕速度", new String[]{"慢", "标准", "快", "更快"},
            Settings.danmakuSpeed(this),
            i -> prefs.edit().putInt("danmakuSpeed", i).apply());
        cycleRow("弹幕显示区域", new String[]{"1/4 屏", "半屏", "3/4 屏", "全屏"},
            Settings.danmakuArea(this),
            i -> prefs.edit().putInt("danmakuArea", i).apply());
        cycleRow("弹幕密度", new String[]{"低", "中", "高"},
            Settings.danmakuDensity(this),
            i -> prefs.edit().putInt("danmakuDensity", i).apply());

        section("网络");
        boolRow("显示实时网速", Settings.osdInfo(this),
            v -> prefs.edit().putBoolean("osdInfo", v).apply());
        int[] cacheVals = {512, 256, 1024, 2048, 0};
        String[] cacheLabels = {"自动", "256 MB", "1 GB", "2 GB", "关"};
        int cacheIdx = 0;
        for (int i = 0; i < cacheVals.length; i++) if (cacheVals[i] == Settings.cacheQuotaMb(this)) cacheIdx = i;
        cycleRow("播放缓存", cacheLabels, cacheIdx,
            i -> prefs.edit().putInt("cacheQuotaMb", cacheVals[i]).apply());
        String[] proxyLabels = {"自动（SOCKS5 优先）", "HTTP", "SOCKS5", "不用代理", "跟随系统"};
        int proxyIdx = prefs.contains("proxyType") ? Math.max(0, Math.min(4, prefs.getInt("proxyType", 0)))
            : (prefs.getString("socksProxy", "").isEmpty() && prefs.getString("httpProxy", "").isEmpty() ? 4 : 0);
        cycleRow("代理", proxyLabels, proxyIdx,
            i -> { prefs.edit().putInt("proxyType", i).apply(); Api.applyProxyProps(this); });

        section("关于");
        String ver = "?";
        try { ver = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        int verCode = 0;
        try { verCode = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode; }
        catch (Exception ignored) {}
        LinearLayout verRow = settingsRow("版本 " + ver + " (" + verCode + ")",
            prefs.getString("updateUrl", "").isEmpty() ? "未配置更新源" : "检查更新", true, null);
        verRow.setOnClickListener(v -> checkUpdate());
        boolRow("自动更新", Settings.autoUpdate(this),
            v -> prefs.edit().putBoolean("autoUpdate", v).apply());
        actionRow("使用条款", () -> showTextPage("使用条款", Diagnostics.TERMS));
        actionRow("隐私政策", () -> showTextPage("隐私说明", Diagnostics.PRIVACY));
        actionRow("开源许可", () -> showTextPage("开源许可证", Diagnostics.LICENSES));

        section("播放");
        long[] bitVals = {0, 40000000, 20000000, 10000000, 5000000, 2000000};
        String[] bitLabels = {"不限", "40 Mbps", "20 Mbps", "10 Mbps", "5 Mbps", "2 Mbps"};
        int bitIdx = 0; long curBit = Settings.maxBitrate(this);
        for (int i = 0; i < bitVals.length; i++) if (bitVals[i] == curBit) bitIdx = i;
        cycleRow("画质 / 码率上限", bitLabels, bitIdx,
            i -> prefs.edit().putLong("maxBitrate", bitVals[i]).apply());
        cycleRow("播放模式", new String[]{"直连优先", "强制转码"}, Settings.playMode(this),
            i -> prefs.edit().putInt("playMode", i).apply());
        if (android.os.Build.VERSION.SDK_INT >= 26)
            cycleRow("默认播放内核", new String[]{"EXO", "MPV"}, Settings.playerKernel(this),
                i -> prefs.edit().putInt("playerKernel", i).apply());
        else
            cycleRow("默认播放内核（MPV 需 Android 8.0+，本机不可用）",
                new String[]{"EXO"}, 0, i -> prefs.edit().putInt("playerKernel", 0).apply());
        boolRow("EXO 失败自动切 MPV（解码失败/黑屏/无转码）", Settings.exoFallbackMpv(this),
            v -> prefs.edit().putBoolean("exoFallbackMpv", v).apply());
        cycleRow("解码模式", new String[]{"自动（硬解优先，失败软解）", "仅硬解", "仅软解"},
            Settings.decodeMode(this),
            i -> prefs.edit().putInt("decodeMode", i).apply());
        boolRow("杜比视界 P7 直连播 HDR10 基础层（关则交服务器转码）", Settings.dvP7Direct(this),
            v -> prefs.edit().putBoolean("dvP7Direct", v).apply());
        boolRow("杜比视界 P5 本地纠色直连（默认关交服务器转码保颜色；开则 MPV 软解纠色，颜色可能偏绿）",
            Settings.dvLocalReshape(this),
            v -> prefs.edit().putBoolean("dvLocalReshape", v).apply());
        boolRow("续播（关则每次从头播）", Settings.resume(this),
            v -> prefs.edit().putBoolean("resumeOn", v).apply());
        int[] introVals = {0, 30, 60, 90, 120, 180};
        String[] introLabels = {"关", "30 秒", "60 秒", "90 秒", "120 秒", "180 秒"};
        int introIdx = 0;
        for (int i = 0; i < introVals.length; i++) if (introVals[i] == Settings.skipIntroSec(this)) introIdx = i;
        cycleRow("跳过片头（播放开始自动跳）", introLabels, introIdx,
            i -> prefs.edit().putInt("skipIntroSec", introVals[i]).apply());
        int[] outroVals = {0, 15, 30, 60, 90};
        String[] outroLabels = {"关", "提前 15 秒", "提前 30 秒", "提前 60 秒", "提前 90 秒"};
        int outroIdx = 0;
        for (int i = 0; i < outroVals.length; i++) if (outroVals[i] == Settings.skipOutroSec(this)) outroIdx = i;
        cycleRow("跳过片尾（提前连播下一集）", outroLabels, outroIdx,
            i -> prefs.edit().putInt("skipOutroSec", outroVals[i]).apply());
        cycleRow("睡眠定时", new String[]{"关", "播完本集", "30 分钟", "60 分钟"}, Settings.sleepTimer(this),
            i -> prefs.edit().putInt("sleepTimer", i).apply());
        cycleRow("画面比例", new String[]{"适应（黑边）", "填充（裁剪）", "拉伸（铺满）", "按宽度", "按高度"},
            Math.max(0, Math.min(4, Settings.resizeMode(this))),
            i -> prefs.edit().putInt("resizeMode", i).apply());

        boolRow("刷新率匹配（Android 11+ 电视，EXO）", Settings.frameRateMatch(this),
            v -> prefs.edit().putBoolean("frameRateMatch", v).apply());
        boolRow("多路 Range 预取（起播/seek 加速，默认关）", Settings.rangePrefetch(this),
            v -> prefs.edit().putBoolean("rangePrefetch", v).apply());
        int[] bufVals = {10, 30, 60, 120};
        int bufIdx = 1;
        for (int i = 0; i < bufVals.length; i++) if (bufVals[i] == Settings.bufferSec(this)) bufIdx = i;
        cycleRow("缓冲时长", new String[]{"10 秒", "30 秒", "60 秒", "120 秒"}, bufIdx,
            i -> prefs.edit().putInt("bufferSec", bufVals[i]).apply());
        boolRow("播完自动退出播放器", Settings.exitWhenFinished(this),
            v -> prefs.edit().putBoolean("exitWhenFinished", v).apply());
        boolRow("FFmpeg 音频软解（DTS/TrueHD 等）", prefs.getBoolean("ffmpegAudio", true),
            v -> prefs.edit().putBoolean("ffmpegAudio", v).apply());

        section("字幕");
        boolRow("字幕默认开启", Settings.subOn(this),
            v -> prefs.edit().putBoolean("subDefault", v).apply());
        cycleRow("字幕位置（底部边距）", new String[]{"低", "中", "高"}, Settings.subBottom(this),
            i -> prefs.edit().putInt("subBottom", i).apply());
        boolRow("字幕半透明黑背景", Settings.subBg(this),
            v -> prefs.edit().putBoolean("subBg", v).apply());
        boolRow("字幕描边", Settings.subOutline(this),
            v -> prefs.edit().putBoolean("subOutline", v).apply());
        cycleRow("字幕字体", new String[]{"默认", "无衬线", "衬线", "等宽", "粗体"}, Settings.subFont(this),
            i -> prefs.edit().putInt("subFont", i).apply());

        section("音频");
        int audLangIdx = 0;
        for (int i = 0; i < langVals.length; i++) if (langVals[i].equals(Settings.audioLang(this))) audLangIdx = i;
        cycleRow("音轨首选语言", langLabels, audLangIdx,
            i -> prefs.edit().putString("audioLang", langVals[i]).apply());
        cycleRow("声道", new String[]{"立体声", "5.1 环绕"}, Settings.audioChannels(this) == 6 ? 1 : 0,
            i -> prefs.edit().putInt("audioChannels", i == 1 ? 6 : 2).apply());
        boolRow("音画自动补偿（实测输出延迟，治声音比画面慢）", Settings.syncAutoComp(this),
            v -> prefs.edit().putBoolean("syncAutoComp", v).apply());
        // 模拟器宿主估算：只在检出 MuMu 等模拟器时加入自动补偿，真机不加
        int[] emuVals = {0, 200, 350, 500, 650};
        String[] emuLabels = {"关", "200ms", "350ms（默认）", "500ms", "650ms"};
        int emuIdx = 2;
        for (int i = 0; i < emuVals.length; i++)
            if (emuVals[i] == Settings.emulatorHostAdvanceMs(this)) emuIdx = i;
        cycleRow("模拟器宿主延迟估算（仅 MuMu 等模拟器，真机不加）", emuLabels, emuIdx,
            i -> prefs.edit().putInt("emulatorHostMs", emuVals[i]).apply());

        section("界面");
        actionRow("TMDB API Key（可选，填了详情页多预告片与 TMDB 评分）："
                + (Settings.tmdbApiKey(this).isEmpty() ? "未填" : "已填"),
            () -> editPrefText("tmdbApiKey", "TMDB API Key（v3 Key 或 v4 读取令牌）"));
        actionRow("OMDb API Key（可选，填了详情页多 IMDb/烂番茄/Metacritic 评分）："
                + (Settings.omdbApiKey(this).isEmpty() ? "未填" : "已填"),
            () -> editPrefText("omdbApiKey", "OMDb API Key"));
        cycleRow("主题", new String[]{"Cuvee深蓝黑", "深灰", "极简黑白", "浅色"}, Settings.theme(this),
            i -> { prefs.edit().putInt("theme", i).apply(); Ui.applyTheme(this); root.setBackgroundColor(Ui.BG); showSettings(); });
        actionRow("显示刷新率：" + displayRefreshLabel() + "（已按设备最高档适配滚动）", () -> {});
        boolRow("双字幕（副字幕）默认开启", Settings.sub2On(this),
            v -> prefs.edit().putBoolean("sub2On", v).apply());
        cycleRow("副字幕字号", new String[]{"小", "中", "大", "特大"}, Settings.sub2Size(this),
            i -> prefs.edit().putInt("sub2Size", i).apply());
        cycleRow("副字幕颜色", new String[]{"白色", "黄色", "青色"}, Settings.sub2Color(this),
            i -> prefs.edit().putInt("sub2Color", i).apply());
        actionRow("IPTV 播放列表管理", this::showIptv);
        actionRow("离线下载管理", this::showDownloads);
        int[] colVals = {4, 5, 6, 7};
        int colIdx = 2;
        for (int i = 0; i < colVals.length; i++) if (colVals[i] == Settings.gridCols(this)) colIdx = i;
        cycleRow("海报墙列数", new String[]{"4 列", "5 列", "6 列", "7 列"}, colIdx,
            i -> prefs.edit().putInt("gridCols", colVals[i]).apply());
        boolRow("首页显示「继续观看」", Settings.showResumeRow(this),
            v -> prefs.edit().putBoolean("showResumeRow", v).apply());
        int[] limVals = {10, 20, 30};
        int limIdx = 1;
        for (int i = 0; i < limVals.length; i++) if (limVals[i] == Settings.latestLimit(MainActivity.this)) limIdx = i;
        cycleRow("各库分类行条数", new String[]{"10 条", "20 条", "30 条"}, limIdx,
            i -> prefs.edit().putInt("latestLimit", limVals[i]).apply());
        boolRow("首页各库分类行", Settings.showLatestRows(this),
            v -> prefs.edit().putBoolean("showLatestRows", v).apply());

        section("服务器");
        // 退出/添加置于服务器分类顶部，一屏可见不用长滚（Emily 00:03）
        actionRow("退出登录 / 退出服务器", () -> { hideUnlocked = false; pinUnlocked = false; Api.logout(this); showLogin(); });
        actionRow("＋ 添加服务器", () -> showLogin(true));
        actionRow("清除历史播放记录（继续观看 + 已看）", () -> confirmClearHistory(null));
        TextView srvInfo = Ui.text(this, "当前：" + Api.userName + " @ " + Api.server + "\n获取服务器信息中…", 15, Ui.SUB, false);
        settingsCol.addView(srvInfo, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 12)));
        Api.get("/System/Info", new Api.Cb() {
            public void ok(JSONObject o) {
                srvInfo.setText("当前：" + Api.userName + " @ " + Api.server
                    + "\n服务器：" + o.optString("ServerName") + " · " + ("jellyfin".equals(Api.serverType) ? "Jellyfin " : "Emby ") + o.optString("Version")
                    + "\n系统：" + o.optString("OperatingSystem"));
            }
            public void err(String m) { srvInfo.setText("当前：" + Api.userName + " @ " + Api.server + "\n服务器信息获取失败：" + m); }
        });
        JSONArray servers = Api.serverList(this);
        java.util.List<Runnable> probeAll = new java.util.ArrayList<>();
        for (int i = 0; i < servers.length(); i++) {
            JSONObject o = servers.optJSONObject(i);
            if (o == null) continue;
            boolean cur = o.optString("server").equals(Api.server) && o.optString("userName").equals(Api.userName);
            LinearLayout card = Ui.col(this);
            card.setBackground(Ui.glass(this, 16));
            card.setPadding(Ui.dp(this, 18), Ui.dp(this, 14), Ui.dp(this, 18), Ui.dp(this, 14));
            String name = o.optString("serverName");
            if (name.isEmpty()) name = o.optString("server").replaceFirst("https?://", "");
            card.addView(Ui.text(this, (cur ? "● " : "○ ") + name
                + "  ·  " + ("jellyfin".equals(o.optString("type")) ? "Jellyfin" : "Emby")
                + (cur ? "  ·  当前" : ""), 19, Ui.TEXT, true));
            card.addView(Ui.text(this, o.optString("userName") + " @ "
                + o.optString("server").replaceFirst("https?://", ""), 14, Ui.SUB, false),
                Ui.lpm(-2, -2, 0, Ui.dp(this, 4), 0, 0));
            TextView latTv = Ui.text(this, Extras.latencyLabel(o.has("latencyMs") ? o.optLong("latencyMs") : -1),
                16, Extras.latencyColor(o.has("latencyMs") ? o.optLong("latencyMs") : -1), true);
            TextView cntTv = Ui.text(this, Extras.countsLabel(
                o.has("movieCount") ? o.optLong("movieCount") : -1,
                o.has("seriesCount") ? o.optLong("seriesCount") : -1,
                o.has("episodeCount") ? o.optLong("episodeCount") : -1), 15, Ui.TEXT, false);
            TextView lastTv = Ui.text(this, Extras.lastAtLabel(o.optLong("lastAt"), System.currentTimeMillis()),
                14, Ui.SUB, false);
            LinearLayout statRow = Ui.row(this);
            statRow.addView(latTv); statRow.addView(cntTv, Ui.lpm(-2, -2, Ui.dp(this, 18), 0, 0, 0));
            statRow.addView(lastTv, Ui.lpm(-2, -2, Ui.dp(this, 18), 0, 0, 0));
            card.addView(statRow, Ui.lpm(-2, -2, 0, Ui.dp(this, 8), 0, 0));
            LinearLayout btnRow = Ui.row(this);
            Button sw = Ui.button(this, cur ? "当前服务器" : "切换到此服务器");
            sw.setOnClickListener(v -> {
                if (cur) { toast("已是当前服务器"); return; }
                if (Api.switchServer(this, o)) { toast("已切换，重新加载首页"); showHome(); }
                else toast("该服务器登录信息已失效，请重新添加");
            });
            btnRow.addView(sw);
            Runnable probe = () -> {
                latTv.setText("延迟 测速中…"); latTv.setTextColor(Ui.SUB);
                Api.probeServer(this, o, r -> {
                    if (!alive(card)) return;
                    if (r.has("error")) {
                        latTv.setText("连接失败"); latTv.setTextColor(0xFFF87171);
                        cntTv.setText(r.optString("error"));
                        return;
                    }
                    long ms = r.optLong("latencyMs", -1);
                    latTv.setText(Extras.latencyLabel(ms));
                    latTv.setTextColor(Extras.latencyColor(ms));
                    if (r.has("movieCount")) cntTv.setText(Extras.countsLabel(
                        r.optLong("movieCount"), r.optLong("seriesCount"), r.optLong("episodeCount")));
                    else if (r.has("countsErr")) cntTv.setText(r.optString("countsErr"));
                    lastTv.setText(Extras.lastAtLabel(r.optLong("lastAt"), System.currentTimeMillis()));
                });
            };
            probeAll.add(probe);
            Button refresh = Ui.button(this, "刷新延迟");
            refresh.setOnClickListener(v -> probe.run());
            btnRow.addView(refresh, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
            Button del = Ui.button(this, "删除");
            del.setOnClickListener(v -> {
                Api.deleteServer(this, o);
                if (cur) {
                    JSONArray rest = Api.serverList(this);
                    JSONObject next = rest.length() > 0 ? rest.optJSONObject(0) : null;
                    if (next != null && Api.switchServer(this, next)) { toast("已删除当前服务器，切换到已保存的服务器"); showHome(); }
                    else { hideUnlocked = false; pinUnlocked = false; Api.logout(this); showLogin(); }
                }
                else { toast("已删除"); showSettings(); }
            });
            btnRow.addView(del, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
            card.addView(btnRow, Ui.lpm(-2, -2, 0, Ui.dp(this, 10), 0, 0));
            settingsCol.addView(card, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 12)));
        }
        if (!probeAll.isEmpty()) {
            actionRow("刷新全部服务器延迟与资源统计", () -> { for (Runnable r : probeAll) r.run(); });
            for (Runnable r : probeAll) r.run(); // 打开设置自动实测
        }
        actionRow("网络测速（测到服务器带宽，推荐码率）", this::runSpeedTest);

        section("通用");
        boolRow("开机自启 Musely", Settings.bootStart(this),
            v -> prefs.edit().putBoolean("bootStart", v).apply());
        boolRow("屏保海报墙（闲置 5 分钟）", Settings.screensaver(this),
            v -> prefs.edit().putBoolean("screensaver", v).apply());
        actionRow(prefs.getString("childPin", "").isEmpty() ? "设置儿童锁 PIN（锁设置页）" : "修改 / 清除儿童锁 PIN",
            this::setupChildPin);
        section("观看统计（本地）");
        long watchSec = prefs.getLong("watchSeconds", 0);
        settingsCol.addView(Ui.text(this, "累计观看 " + (watchSec / 3600) + " 小时 " + (watchSec % 3600 / 60) + " 分钟"
            + " · 播放次数 " + prefs.getInt("watchCount", 0)
            + " · 看完 " + prefs.getInt("watchFinished", 0) + " 部/集",
            15, Ui.SUB, false), Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 12)));
        actionRow("清除观看统计", () -> {
            prefs.edit().remove("watchSeconds").remove("watchCount").remove("watchFinished").apply();
            toast("观看统计已清除"); showSettings();
        });

        section("关于");
        actionRow("更新日志", () -> showTextPage("更新日志", Diagnostics.CHANGELOG));
        actionRow("检查更新" + (prefs.getString("updateUrl", "").isEmpty()
                ? "（未配置更新源）" : ""), this::checkUpdate);
        actionRow("更新源地址（JSON，空为不检查）：" + (prefs.getString("updateUrl", "").isEmpty() ? "未设置" : "已配置"),
            () -> editPrefText("updateUrl", "更新源 JSON 地址"));
        actionRow("导出诊断包（不含账号密码）", this::exportDiagnostic);
        actionRow("导出 / 分享崩溃日志", this::exportCrashLog);
        section("网络");
        boolRow("忽略 HTTPS 证书错误（自签证书服务器）", prefs.getBoolean("ignoreCert", false),
            v -> prefs.edit().putBoolean("ignoreCert", v).apply());
        actionRow("HTTP 代理（host:port，空为不用）：" + (prefs.getString("httpProxy", "").isEmpty() ? "未设置" : "已配置"),
            () -> editPrefText("httpProxy", "HTTP 代理 host:port"));
        actionRow("SOCKS5 代理（host:port 或 user:pass@host:port，空为不用）："
                + (prefs.getString("socksProxy", "").isEmpty() ? "未设置" : "已配置"),
            () -> editPrefText("socksProxy", "SOCKS5 代理 host:port"));
        actionRow("SOCKS5 用户名（代理需认证时填，内嵌写法优先）："
                + (prefs.getString("socksProxyUser", "").isEmpty() ? "未填" : "已填"),
            () -> editPrefText("socksProxyUser", "SOCKS5 用户名"));
        actionRow("SOCKS5 密码（代理需认证时填）："
                + (prefs.getString("socksProxyPass", "").isEmpty() ? "未填" : "已填"),
            () -> editPrefText("socksProxyPass", "SOCKS5 密码"));
        boolRow("低性能模式（关轮播/动画，弱电视更流畅）", prefs.getBoolean("lowPerf", false),
            v -> prefs.edit().putBoolean("lowPerf", v).apply());
        boolRow("关闭界面动画", prefs.getBoolean("noAnim", false),
            v -> prefs.edit().putBoolean("noAnim", v).apply());
        section("界面");
        boolRow("封面显示已观看标记", prefs.getBoolean("badgeWatched", true),
            v -> prefs.edit().putBoolean("badgeWatched", v).apply());
        boolRow("封面显示集数角标", prefs.getBoolean("badgeEpisodes", true),
            v -> prefs.edit().putBoolean("badgeEpisodes", v).apply());
        section("播放");
        boolRow("记忆音轨选择（跨集）", prefs.getBoolean("rememberAudioTrack", true),
            v -> prefs.edit().putBoolean("rememberAudioTrack", v).apply());
        section("字幕");
        boolRow("记忆字幕轨道选择（跨集）", prefs.getBoolean("rememberSubTrack", true),
            v -> prefs.edit().putBoolean("rememberSubTrack", v).apply());
        section("网络");
        actionRow("手机配置助手（局域网网页添加服务器）", this::showPhoneAssistant);
        actionRow(prefs.getString("hidePin", "").isEmpty() ? "设置隐藏资源 PIN" : "修改 / 清除隐藏资源 PIN",
            () -> editPrefText("hidePin", "隐藏资源 PIN（空为清除）"));
        actionRow((hideUnlocked ? "锁定隐藏空间" : "解锁隐藏空间")
                + "（已隐藏 " + hiddenIdSet().size() + " 个，海报长按可隐藏）",
            () -> unlockHideSpace(null));
        section("备份");
        actionRow("备份设置到本地文件", this::backupSettings);
        actionRow("从本地文件恢复设置", this::restoreSettings);
        actionRow("WebDAV 备份地址：" + (prefs.getString("webdavUrl", "").isEmpty() ? "未设置" : "已配置"),
            () -> editPrefText("webdavUrl", "WebDAV 地址（含文件名）"));
        actionRow("WebDAV 用户名", () -> editPrefText("webdavUser", "WebDAV 用户名"));
        actionRow("WebDAV 密码", () -> editPrefText("webdavPass", "WebDAV 密码"));
        actionRow("备份到 WebDAV", () -> webdavBackup(true));
        actionRow("从 WebDAV 恢复", () -> webdavBackup(false));
        section("缓存");
        actionRow("清除图片缓存", () -> { Img.clearAll(this); toast("图片缓存已清除（内存+磁盘）"); });
        actionRow("清除播放预缓冲缓存", () -> {
            new Thread(() -> {
                // 先 release SimpleCache 单例再删目录，否则同进程后续播放报 IllegalState
                PlayerActivity.clearMediaCache(this);
                Ui.main(() -> toast("预缓冲缓存已清除"));
            }).start();
        });
        actionRow("查看崩溃日志", this::showCrashLog);
        actionRow("清除崩溃日志", () -> {
            java.io.File f = crashFile();
            toast(f != null && f.exists() && f.delete() ? "崩溃日志已清除" : "没有崩溃日志");
        });

        // 左分类导航 + 右内容（只显当前分类，不再一条长列表滚到底）；
        // 遥控器上下选分类（聚焦即切换）、右键进内容、左键回导航；鼠标点选。
        // 分类切换记住上次位置（settingsCat 字段跨 showSettings 保留）。
        String[] cats = {"通用", "服务器", "界面", "播放", "音频", "字幕", "弹幕", "网络", "备份与缓存", "关于"};
        boolean catOk = false;
        for (String c : cats) if (c.equals(settingsCat)) catOk = true;
        if (!catOk) settingsCat = "通用";
        // 左导航十类一屏全显（1.9.32，Emily：最下面「关于」被截断看不到）：
        // 按屏高自适应行高/间距/字号，compact 屏收紧；极小屏再靠导航滚动兜底。
        int screenH = Ui.screenHDp(this);
        boolean compactNav = screenH < 640;
        int padV = compactNav ? 14 : 24;
        int titleSp = compactNav ? 21 : 26;
        int titleBottom = compactNav ? 8 : 16;
        int navGap = compactNav ? 4 : 8;
        int navAvail = screenH - padV * 2 - (titleSp + titleBottom + 8);
        int navBtnH = Math.max(34, Math.min(52, navAvail / cats.length - navGap));
        int navFont = navBtnH < 40 ? 14 : (navBtnH < 46 ? 15 : 17);
        LinearLayout rootS = Ui.row(this);
        rootS.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, padV), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, padV));
        LinearLayout nav = Ui.col(this);
        nav.addView(Ui.text(this, "⚙ 设置", titleSp, Ui.TEXT, true),
            Ui.lpm(-2, -2, Ui.dp(this, 6), 0, 0, Ui.dp(this, titleBottom)));
        LinearLayout navList = Ui.col(this);
        navList.setClipChildren(false); navList.setClipToPadding(false);
        ScrollView navScroll = scroll(navList);
        nav.addView(navScroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        LinearLayout right = Ui.col(this);
        right.setPadding(Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, Math.max(48, Ui.safeY(this))));
        ScrollView rightScroll = scroll(right);
        List<Button> navBtns = new ArrayList<>();
        Runnable[] paintNav = new Runnable[1];
        paintNav[0] = () -> {
            for (int i = 0; i < navBtns.size(); i++) {
                boolean sel = cats[i].equals(settingsCat);
                Button b = navBtns.get(i);
                if (!b.isFocused()) {
                    // 选中深灰底必须白字粗体（1.9.32：此前黑字压深灰看不清）
                    b.setBackground(sel ? Ui.selectedCapsule(this) : Ui.glass(this, 16));
                    b.setTextColor(sel ? 0xFFFFFFFF : Ui.TEXT);
                    b.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                        sel ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL));
                }
            }
        };
        java.util.function.Consumer<String> showCat = cat -> {
            settingsCat = cat;
            clearHolder(right);
            LinearLayout g = settingsGroups.get(cat);
            if (g != null) {
                if (g.getParent() != null) ((ViewGroup) g.getParent()).removeView(g);
                right.addView(g);
            } else right.addView(Ui.text(this, "本分类暂无设置项", 16, Ui.SUB, false));
            if (rightScroll instanceof Ui.AnchoredScrollView
                    && ((Ui.AnchoredScrollView) rightScroll).anim != null)
                ((Ui.AnchoredScrollView) rightScroll).anim.cancel();
            rightScroll.scrollTo(0, 0);
            paintNav[0].run();
            // 右列表确定性焦点（1.9.36）：上下逐行边缘停住、左键回当前分类、
            // 导航右键进首行，不靠几何寻焦在左右两栏间乱窜
            List<View> focusables = new ArrayList<>();
            collectFocusables(right, focusables);
            Button navCur = null;
            for (int i = 0; i < navBtns.size(); i++)
                if (cats[i].equals(settingsCat)) navCur = navBtns.get(i);
            for (View f : focusables) if (f.getId() == View.NO_ID) f.setId(View.generateViewId());
            for (int i = 0; i < focusables.size(); i++) {
                View f = focusables.get(i);
                f.setNextFocusUpId(i > 0 ? focusables.get(i - 1).getId() : f.getId());
                f.setNextFocusDownId(i < focusables.size() - 1
                    ? focusables.get(i + 1).getId() : f.getId());
                if (navCur != null) f.setNextFocusLeftId(navCur.getId());
            }
            if (navCur != null && !focusables.isEmpty())
                navCur.setNextFocusRightId(focusables.get(0).getId());
        };
        for (String c : cats) {
            Button b = Ui.button(this, c);
            b.setTextSize(navFont);
            b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            b.setPadding(Ui.dp(this, 18), 0, Ui.dp(this, 18), 0);
            b.setMinHeight(Ui.dp(this, navBtnH));
            b.setOnFocusChangeListener((v, f) -> {
                if (f) {
                    // 聚焦白底黑字，与选中深灰底白字明确区分
                    b.setBackground(Ui.round(0xFFFFFFFF, 16, this));
                    b.setTextColor(0xFF111111);
                    b.setTypeface(android.graphics.Typeface.create("sans-serif-medium",
                        android.graphics.Typeface.BOLD));
                    // 极小屏导航滚动兜底：焦点自动滚到可见
                    b.post(() -> b.requestRectangleOnScreen(
                        new android.graphics.Rect(0, 0, b.getWidth(), b.getHeight()), false));
                    if (!c.equals(settingsCat)) showCat.accept(c); // 聚焦即切换分类
                } else paintNav[0].run();
                Ui.focusFx(b, f, this);
            });
            b.setOnClickListener(v -> { showCat.accept(c); b.requestFocus(); });
            navBtns.add(b);
            navList.addView(b, Ui.lpm(-1, Ui.dp(this, navBtnH), 0, 0, 0, Ui.dp(this, navGap)));
        }
        for (int i = 0; i < navBtns.size(); i++) { // 左导航上下逐项、边缘停住
            Button b = navBtns.get(i);
            if (b.getId() == View.NO_ID) b.setId(View.generateViewId());
            b.setNextFocusUpId(i > 0 ? navBtns.get(i - 1).getId() : b.getId());
            b.setNextFocusDownId(i < navBtns.size() - 1 ? navBtns.get(i + 1).getId() : b.getId());
            b.setNextFocusLeftId(b.getId());
        }
        rootS.addView(nav, new LinearLayout.LayoutParams(Ui.dp(this, compactNav ? 200 : 230), -1));
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(0, -1, 1f);
        rp.leftMargin = Ui.dp(this, 28);
        rootS.addView(rightScroll, rp);
        rootS.setTag("settings");
        showCat.accept(settingsCat);
        push(rootS);
        rootS.post(() -> {
            for (int i = 0; i < cats.length; i++)
                if (cats[i].equals(settingsCat)) { navBtns.get(i).requestFocus(); break; }
        });
    }


    static void deleteRec(java.io.File f) {
        if (f == null || !f.exists()) return;
        java.io.File[] kids = f.listFiles();
        if (kids != null) for (java.io.File k : kids) deleteRec(k);
        f.delete();
    }
    void webdavBackup(boolean upload) {
        String url = SecureStore.get(prefs, "webdavUrl", "");
        if (url.isEmpty()) { toast("先填 WebDAV 地址"); return; }
        toast(upload ? "备份到 WebDAV 中…" : "从 WebDAV 恢复中…");
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = Api.openConn(url);
                c.setConnectTimeout(10000); c.setReadTimeout(20000);
                String user = prefs.getString("webdavUser", ""), pass = SecureStore.get(prefs, "webdavPass", "");
                if (!user.isEmpty()) c.setRequestProperty("Authorization", "Basic "
                    + android.util.Base64.encodeToString((user + ":" + pass).getBytes("UTF-8"), android.util.Base64.NO_WRAP));
                if (upload) {
                    c.setRequestMethod("PUT"); c.setDoOutput(true);
                    JSONObject o = buildBackupJson();
                    try (java.io.OutputStream os = c.getOutputStream()) { os.write(o.toString().getBytes("UTF-8")); }
                    int code = c.getResponseCode();
                    Ui.main(() -> toast(code >= 200 && code < 300 ? "WebDAV 备份完成" : "WebDAV 备份失败 HTTP " + code));
                } else {
                    try (java.io.InputStream in = c.getInputStream()) {
                        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[8192]; int n;
                        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                        JSONObject o = new JSONObject(b.toString("UTF-8"));
                        applyBackupJson(o);
                    }
                    Ui.main(() -> { toast("WebDAV 恢复完成（部分项需重启）"); showSettings(); });
                }
            } catch (Exception e) { Ui.main(() -> toast("WebDAV 失败：" + e.getMessage())); }
        }).start();
    }
    void showPhoneAssistant() {
        new Thread(() -> {
            try {
                String ip = "";
                java.util.Enumeration<java.net.NetworkInterface> ifs = java.net.NetworkInterface.getNetworkInterfaces();
                while (ifs.hasMoreElements() && ip.isEmpty()) {
                    java.util.Enumeration<java.net.InetAddress> addrs = ifs.nextElement().getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        java.net.InetAddress a = addrs.nextElement();
                        if (!a.isLoopbackAddress() && a instanceof java.net.Inet4Address) { ip = a.getHostAddress(); break; }
                    }
                }
                final String fip = ip;
                final String token = String.valueOf(100000
                    + new java.security.SecureRandom().nextInt(900000));
                Ui.main(() -> showPhoneAssistantQr("http://" + fip + ":8899/?t=" + token));
                try (java.net.ServerSocket ss = new java.net.ServerSocket(8899)) {
                    ss.setSoTimeout(5 * 60 * 1000);
                    while (true) {
                        try (java.net.Socket sock = ss.accept()) {
                            sock.setSoTimeout(10000);
                            java.io.InputStream rawIn = sock.getInputStream();
                            java.io.ByteArrayOutputStream headBuf = new java.io.ByteArrayOutputStream();
                            int matched = 0; int ch;
                            while ((ch = rawIn.read()) != -1) {
                                headBuf.write(ch);
                                if (ch == '\r' || ch == '\n') matched++; else matched = 0;
                                if (matched >= 4) break;
                                if (headBuf.size() > 16384) break;
                            }
                            String head = headBuf.toString("UTF-8");
                            String[] headLines = head.split("\r?\n");
                            String line = headLines.length > 0 ? headLines[0] : "";
                            int len = 0;
                            for (String h : headLines)
                                if (h.toLowerCase().startsWith("content-length:"))
                                    try { len = Integer.parseInt(h.substring(15).trim()); }
                                    catch (Exception ignored) {}
                            len = Math.max(0, Math.min(len, 65536));
                            byte[] bodyBytes = new byte[len];
                            int readTotal = 0;
                            while (readTotal < len) {
                                int n = rawIn.read(bodyBytes, readTotal, len - readTotal);
                                if (n < 0) break;
                                readTotal += n;
                            }
                            String body = new String(bodyBytes, 0, readTotal, "UTF-8");
                            String resp;
                            if (line != null && line.startsWith("POST")) {
                                java.util.Map<String, String> form = new java.util.HashMap<>();
                                for (String pair : body.split("&")) {
                                    String[] kv = pair.split("=", 2);
                                    if (kv.length == 2) form.put(java.net.URLDecoder.decode(kv[0], "UTF-8"),
                                        java.net.URLDecoder.decode(kv[1], "UTF-8"));
                                }
                                if (!token.equals(form.getOrDefault("t", ""))) {
                                    resp = "<html><body><h2>链接已失效，请重新扫码</h2></body></html>";
                                    byte[] rb0 = resp.getBytes("UTF-8");
                                    java.io.OutputStream os0 = sock.getOutputStream();
                                    os0.write(("HTTP/1.1 403 Forbidden\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                                        + rb0.length + "\r\n\r\n").getBytes("UTF-8"));
                                    os0.write(rb0); os0.flush();
                                    continue;
                                }
                                String srvRaw = form.getOrDefault("server", "").trim();
                                // 与电视端同一套智能识别：完整 URL/域名:端口/IP/IPv6/子路径都行
                                ServerAddress parsedAddr = ServerAddress.parse(srvRaw, true, "443");
                                String formErr = parsedAddr == null ? "请填写有效的服务器地址"
                                    : form.getOrDefault("user", "").trim().isEmpty() ? "请填写用户名"
                                    : form.getOrDefault("pass", "").isEmpty() ? "未填密码：请填写密码后重新提交"
                                    : "";
                                if (!formErr.isEmpty()) {
                                    resp = "<html><head><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                                        + "</head><body style='font-family:sans-serif;padding:20px'><h2>Musely 添加服务器</h2>"
                                        + "<p style='color:#c00'>" + formErr + "</p>"
                                        + phoneAssistantFormHtml(token) + "</body></html>";
                                    byte[] rb1 = resp.getBytes("UTF-8");
                                    java.io.OutputStream os1 = sock.getOutputStream();
                                    os1.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                                        + rb1.length + "\r\n\r\n").getBytes("UTF-8"));
                                    os1.write(rb1); os1.flush();
                                    continue;
                                }
                                String srv = parsedAddr.url();
                                Ui.main(() -> Api.authenticate(srv, form.getOrDefault("user", ""),
                                    form.getOrDefault("pass", ""), new Api.Cb() {
                                    public void ok(JSONObject o) {
                                        Api.server = o.optString("_resolvedServer", srv); Api.token = o.optString("AccessToken");
                                        JSONObject u = o.optJSONObject("User");
                                        Api.userId = u == null ? "" : u.optString("Id");
                                        Api.userName = form.getOrDefault("user", "");
                                        Api.serverName = form.getOrDefault("name", "");
                                        Api.serverType = form.getOrDefault("type", "emby");
                                        Api.save(MainActivity.this);
                                        toast("手机助手已添加服务器");
                                        showHome();
                                    }
                                    public void err(String m) { toast("手机助手登录失败：" + m); }
                                }));
                                resp = "<html><body><h2>已提交，请看电视</h2></body></html>";
                            } else if (line == null || !line.contains("t=" + token)) {
                                resp = "<html><body><h2>请扫电视上的二维码打开</h2></body></html>";
                            } else {
                                resp = "<html><head><meta charset=utf-8><meta name=viewport content='width=device-width'>"
                                    + "</head><body style='font-family:sans-serif;padding:20px'><h2>Musely 添加服务器</h2>"
                                    + phoneAssistantFormHtml(token) + "</body></html>";
                            }
                            byte[] rb = resp.getBytes("UTF-8");
                            java.io.OutputStream os = sock.getOutputStream();
                            os.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: "
                                + rb.length + "\r\n\r\n").getBytes("UTF-8"));
                            os.write(rb); os.flush();
                            if (line != null && line.startsWith("POST")) break;
                        }
                    }
                }
            } catch (Exception e) { Ui.main(() -> toast("手机助手失败：" + e.getMessage())); }
        }).start();
    }
    static String phoneAssistantFormHtml(String token) {
        return "<form method=POST><input type=hidden name=t value='" + token + "'>"
            + "<p>名称 <input name=name></p><p>类型 <select name=type><option>emby</option><option>jellyfin</option></select></p>"
            + "<p>地址 <input name=server required placeholder='https://example.com:443 或 192.168.1.10:8096' size=36></p>"
            + "<p style='color:#666;font-size:14px'>可直接粘贴完整地址，协议/端口/子路径会自动识别</p>"
            + "<p>用户名 <input name=user required></p><p>密码 <input name=pass type=password required></p>"
            + "<button style='font-size:18px;padding:10px 28px'>保存并登录</button></form>";
    }
    void showPhoneAssistantQr(String url) {
        LinearLayout col = Ui.col(this);
        col.setGravity(Gravity.CENTER);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)));
        ImageView qr = new ImageView(this);
        qr.setBackgroundColor(0xFFFFFFFF);
        qr.setPadding(Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16), Ui.dp(this, 16));
        try {
            java.util.Map<com.google.zxing.EncodeHintType, Object> hints = new java.util.EnumMap<>(com.google.zxing.EncodeHintType.class);
            hints.put(com.google.zxing.EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(com.google.zxing.EncodeHintType.MARGIN, 1);
            com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter()
                .encode(url, com.google.zxing.BarcodeFormat.QR_CODE, 640, 640, hints);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                m.getWidth(), m.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            for (int y = 0; y < m.getHeight(); y++)
                for (int x = 0; x < m.getWidth(); x++)
                    bmp.setPixel(x, y, m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
            qr.setImageBitmap(bmp);
        } catch (Exception e) {
            qr.setVisibility(View.GONE);
        }
        col.addView(qr, Ui.lp(Ui.dp(this, 340), Ui.dp(this, 340)));
        TextView urlTv = Ui.text(this, "手机扫码，或浏览器打开\n" + url + "\n添加服务器（5 分钟内有效，同一 Wi-Fi）",
            16, Ui.TEXT, false);
        urlTv.setGravity(Gravity.CENTER);
        col.addView(urlTv, Ui.lpm(-2, -2, 0, Ui.dp(this, 16), 0, 0));
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("手机配置助手")
            .setView(col)
            .setPositiveButton("关闭", null)
            .show();
    }
    java.io.File crashFile() {
        java.io.File dir = getExternalFilesDir(null);
        return dir == null ? null : new java.io.File(dir, "crash.log");
    }
    void showCrashLog() {
        String txt = "没有崩溃日志";
        try {
            java.io.File f = crashFile();
            if (f != null && f.exists()) {
                byte[] b = java.nio.file.Files.readAllBytes(f.toPath());
                txt = new String(b, "UTF-8");
                if (txt.length() > 20000) txt = "…（仅显示最后部分）\n" + txt.substring(txt.length() - 20000);
            }
        } catch (Exception e) { txt = "读取失败：" + e.getMessage(); }
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, "崩溃日志", 24, Ui.TEXT, true));
        TextView tv = Ui.text(this, txt, 13, 0xFFD8D8E2, false);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        col.addView(tv, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        push(scroll(col));
    }
    void showTextPage(String title, String text) {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, title, 24, Ui.TEXT, true));
        TextView tv = Ui.text(this, text, 16, 0xFFD8D8E2, false);
        tv.setLineSpacing(0, 1.4f);
        col.addView(tv, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        push(scroll(col));
    }
    void exportDiagnostic() {
        new Thread(() -> {
            try {
                java.io.File f = Diagnostics.exportText(this, "musely-diagnostic",
                    Diagnostics.buildDiagnosticText(this));
                Ui.main(() -> {
                    if (!Diagnostics.shareFile(this, f, "Musely 诊断包"))
                        toast("诊断包已导出：" + f.getAbsolutePath());
                });
            } catch (Exception e) {
                Ui.main(() -> toast("导出失败：" + e.getMessage()));
            }
        }).start();
    }
    void exportCrashLog() {
        try {
            java.io.File f = crashFile();
            if (f == null || !f.exists()) { toast("没有崩溃日志"); return; }
            String txt = new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8");
            java.io.File out = Diagnostics.exportText(this, "musely-crash", Diagnostics.scrub(txt)); // 与诊断包同一套脱敏
            if (!Diagnostics.shareFile(this, out, "Musely 崩溃日志"))
                toast("崩溃日志已导出：" + out.getAbsolutePath());
        } catch (Exception e) { toast("导出失败：" + e.getMessage()); }
    }
    // 检查更新：手动点击，或配置了更新源且开启自动更新时启动后自动检查一次；只请求用户配置的更新源
    // 更新源 JSON 格式：{"versionCode":15,"versionName":"1.4.4","url":"https://.../Musely.apk","notes":"..."}
    boolean autoUpdateChecked = false;
    void checkUpdate() { checkUpdate(true); }
    void checkUpdate(boolean manual) {
        String url = SecureStore.get(prefs, "updateUrl", "").trim();
        if (url.isEmpty()) {
            if (manual) toast("未配置更新源：设置 → 关于 → 更新源地址填 JSON 地址后再检查");
            return;
        }
        if (manual) toast("检查更新中…");
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = Api.openConn(url);
                c.setConnectTimeout(10000); c.setReadTimeout(15000);
                c.setRequestProperty("User-Agent", Api.UA);
                int code = c.getResponseCode();
                if (code < 200 || code >= 300) throw new Exception("HTTP " + code);
                String txt;
                try (java.io.InputStream in = c.getInputStream()) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192]; int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    txt = b.toString("UTF-8");
                }
                JSONObject o = new JSONObject(txt);
                int remoteCode = o.optInt("versionCode", 0);
                String remoteName = o.optString("versionName", "");
                // 1.9.30 按架构选包 + sha256 校验（variants/sha256 可选，兼容旧格式）
                UpdateLogic.Pick pick = UpdateLogic.pick(o, android.os.Build.SUPPORTED_ABIS);
                String dlUrl = pick.url;
                String dlSha = pick.sha256;
                String notes = o.optString("notes", "");
                int curCode = Diagnostics.versionCode(this);
                Ui.main(() -> {
                    if (remoteCode > curCode) {
                        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("有新版本 " + remoteName)
                            .setMessage(notes.isEmpty() ? "当前 " + Diagnostics.versionName(this)
                                + "，可更新到 " + remoteName : notes)
                            .setPositiveButton("下载更新", (d, w) -> {
                                if (dlUrl.isEmpty()) { toast("更新源未提供下载地址"); return; }
                                if (UpdateLogic.isSha256(dlSha)) downloadUpdate(dlUrl, dlSha);
                                else try {
                                    startActivity(new Intent(Intent.ACTION_VIEW,
                                        android.net.Uri.parse(dlUrl)));
                                } catch (Exception e) { toast("打开下载地址失败：" + e.getMessage()); }
                            })
                            .setNegativeButton("以后再说", null).show();
                    } else if (manual) {
                        toast("已是最新版本 " + Diagnostics.versionName(this));
                    }
                });
            } catch (Exception e) {
                if (manual) Ui.main(() -> toast("检查更新失败：" + e.getMessage()));
            }
        }).start();
    }


    /** 下载更新包并校验 sha256，校验通过才拉起安装；不通过删包明说。 */
    void downloadUpdate(String dlUrl, String expectedSha) {
        toast("下载更新中…");
        new Thread(() -> {
            try {
                java.io.File out = new java.io.File(getExternalFilesDir(null), "Musely-update.apk");
                java.net.HttpURLConnection c = Api.openConn(dlUrl);
                c.setConnectTimeout(15000); c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", Api.UA);
                if (c.getResponseCode() < 200 || c.getResponseCode() >= 300)
                    throw new Exception("HTTP " + c.getResponseCode());
                java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                try (java.io.InputStream in = c.getInputStream();
                     java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = in.read(buf)) > 0) { fos.write(buf, 0, n); md.update(buf, 0, n); }
                }
                StringBuilder hex = new StringBuilder();
                for (byte b : md.digest()) hex.append(String.format(java.util.Locale.US, "%02x", b));
                if (!UpdateLogic.hashMatches(expectedSha, hex.toString())) {
                    out.delete();
                    Ui.main(() -> toast("更新包哈希校验失败，已删除不安装（可能被篡改或下载损坏）"));
                    return;
                }
                Ui.main(() -> {
                    try {
                        android.net.Uri uri = androidx.core.content.FileProvider.getUriForFile(
                            this, "com.emily.musely.fileprovider", out);
                        Intent it = new Intent(Intent.ACTION_VIEW);
                        it.setDataAndType(uri, "application/vnd.android.package-archive");
                        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(it);
                    } catch (Exception e) { toast("拉起安装失败：" + e.getMessage()); }
                });
            } catch (Exception e) {
                Ui.main(() -> toast("下载更新失败：" + e.getMessage()));
            }
        }).start();
    }

    // ---------- 详情 ----------
    // 详情右下圆形图标按钮（Cuvee 图）：玻璃圆，焦点白底
    Button detailIconButton(String glyph, String desc) {
        Button b = new Button(this);
        b.setText(glyph); b.setTextSize(22); b.setAllCaps(false);
        b.setTextColor(Ui.TEXT); b.setContentDescription(desc);
        b.setFocusable(true); b.setStateListAnimator(null);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0); b.setMinHeight(0);
        int sz = Ui.dp(this, 56);
        b.setLayoutParams(Ui.lp(sz, sz));
        b.setBackground(Ui.glass(this, 999));
        Ui.hoverFocus(b);
        b.setOnFocusChangeListener((v, f) -> {
            b.setBackground(f ? Ui.round(0xFFFFFFFF, 999, this) : Ui.glass(this, 999));
            if (!"♥".equals(b.getText().toString()) || f)
                b.setTextColor(f ? 0xFF111114 : Ui.TEXT);
            Ui.focusFx(b, f, this);
        });
        return b;
    }
    void showDetail(String itemId) {
        FrameLayout page = new FrameLayout(this);
        page.setBackgroundColor(0xFF000000);
        ImageView backdrop = new ImageView(this);
        backdrop.setScaleType(ImageView.ScaleType.CENTER_CROP);
        int backdropH = Ui.dp(this, Ui.screenHDp(this)); // 详情全屏背景（Cuvee 式）
        page.addView(backdrop, new FrameLayout.LayoutParams(-1, backdropH, Gravity.TOP));
        View fadeL = new View(this);
        fadeL.setBackground(new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{0xE6000000, 0x66000000, 0x00000000}));
        page.addView(fadeL, new FrameLayout.LayoutParams(-1, backdropH, Gravity.TOP));
        View fadeB = new View(this);
        fadeB.setBackground(new android.graphics.drawable.GradientDrawable(
            android.graphics.drawable.GradientDrawable.Orientation.BOTTOM_TOP,
            new int[]{0xFF000000, 0x00000000}));
        page.addView(fadeB, new FrameLayout.LayoutParams(-1, backdropH, Gravity.TOP));
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)),
            Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        TextView loading = Ui.text(this, "加载详情…", 17, Ui.SUB, false);
        col.addView(loading);
        page.addView(scroll(col));
        page.setTag("detail:" + itemId); // 播放返回落点靠 tag 识别当前详情页
        push(page);
        // Turbo 详情预热（对标 UHDNow/Moonglass）：海报聚焦时已预取详情，命中即刻渲染，
        // 后台仍刷新缓存供下次；未命中走正常请求
        JSONObject cachedDetail = detailCacheGet(itemId);
        if (cachedDetail != null) renderDetail(page, col, loading, backdrop, cachedDetail);
        Api.get("/Users/" + Api.userId + "/Items/" + itemId, new Api.Cb() {
            public void ok(JSONObject item) {
                detailCachePut(itemId, item);
                if (cachedDetail == null) renderDetail(page, col, loading, backdrop, item);
            }
            public void err(String m) {
                if (cachedDetail == null)
                    loading.setText("详情加载失败：" + m + "（按返回重试）");
            }
        });
    }
    // 详情预热缓存：TTL 2 分钟、上限 24 条，收藏/已看变更即失效
    final java.util.LinkedHashMap<String, Object[]> detailCache = new java.util.LinkedHashMap<>();
    final java.util.Set<String> detailPrefetching = new java.util.HashSet<>();
    JSONObject detailCacheGet(String id) {
        Object[] e = detailCache.get(id);
        if (e == null) return null;
        if (System.currentTimeMillis() - (Long) e[1] > 120000) { detailCache.remove(id); return null; }
        return (JSONObject) e[0];
    }
    void detailCachePut(String id, JSONObject item) {
        detailCache.put(id, new Object[]{item, System.currentTimeMillis()});
        while (detailCache.size() > 24) detailCache.remove(detailCache.keySet().iterator().next());
    }
    void prefetchDetail(String id) {
        if (id == null || id.isEmpty() || detailCacheGet(id) != null
                || detailPrefetching.contains(id) || Api.token.isEmpty()) return;
        detailPrefetching.add(id);
        Api.get("/Users/" + Api.userId + "/Items/" + id, new Api.Cb() {
            public void ok(JSONObject item) { detailPrefetching.remove(id); detailCachePut(id, item); }
            public void err(String m) { detailPrefetching.remove(id); }
        });
    }
    void renderDetail(FrameLayout page, LinearLayout col, TextView loading,
            ImageView backdrop, JSONObject item) {
            if (!alive(page)) return; // 已返回/被淘汰，不往死页建整页
            loading.setVisibility(View.GONE);
            Img.load(backdrop, Api.imgTag(item, "Backdrop", 96), Api.imgTag(item, "Primary", 96)); // 模糊背景：小图放大柔焦
            // 详情首屏（Cuvee 图）：居中海报 + 模糊背景 + 左下信息 + 右下图标/大播放胶囊
            FrameLayout hero = new FrameLayout(MainActivity.this);
            Ui.noClip(hero); // 焦点放大/海报阴影不裁切
            int heroH = Ui.dp(MainActivity.this, Ui.screenHDp(MainActivity.this));
            // 居中海报
            ImageView poster = new ImageView(MainActivity.this);
            poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
            poster.setBackground(Ui.round(Ui.CARD, 24, MainActivity.this));
            poster.setClipToOutline(true);
            poster.setOutlineProvider(new android.view.ViewOutlineProvider() {
                public void getOutline(View v, android.graphics.Outline o) {
                    o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), Ui.dp(MainActivity.this, 24));
                }
            });
            poster.setElevation(Ui.dp(MainActivity.this, 18));
            // 海报高按右下操作区反推（图标56+间距+播放胶囊+pills≈214dp）：
            // 此前固定 58% 屏高，540dp 屏上海报下缘压住图标行（实拍）
            int posterHDp = FocusLogic.detailPosterHeightDp(
                Ui.screenHDp(MainActivity.this), 214, Ui.safeY(MainActivity.this));
            int posterH = Ui.dp(MainActivity.this, posterHDp);
            int posterW = (int) (posterH * 2 / 3f);
            FrameLayout.LayoutParams posterLp = new FrameLayout.LayoutParams(posterW, posterH,
                Gravity.CENTER_HORIZONTAL | Gravity.TOP);
            posterLp.topMargin = Ui.dp(MainActivity.this, Ui.safeY(MainActivity.this));
            hero.addView(poster, posterLp);
            Img.load(poster, Api.imgTag(item, "Primary", 600));
            // 左下信息
            LinearLayout info = Ui.col(MainActivity.this);
            int infoW = Ui.dp(MainActivity.this,
                Math.min(680, Math.max(300, Ui.screenWDp(MainActivity.this) * 44 / 100)));
            TextView title = Ui.text(MainActivity.this, item.optString("Name"), Ui.compact(MainActivity.this) ? 34 : 46, Ui.TEXT, true);
            title.setShadowLayer(Ui.dp(MainActivity.this, 8), 0, Ui.dp(MainActivity.this, 2), 0xCC000000);
            title.setMaxLines(2); title.setEllipsize(android.text.TextUtils.TruncateAt.END);
            info.addView(title, Ui.lp(infoW, -2));
            StringBuilder meta = new StringBuilder();
            if (!item.optString("ProductionYear").isEmpty()) meta.append(item.optString("ProductionYear"));
            if (!item.optString("OfficialRating").isEmpty()) meta.append(meta.length()>0?"   ":"").append(item.optString("OfficialRating"));
            long rt = item.optLong("RunTimeTicks");
            if (rt > 0) meta.append(meta.length()>0?"   ":"").append(Ui.runtime(rt));
            String status = item.optString("Status");
            if (!status.isEmpty()) meta.append(meta.length()>0?"   ":"").append(status);
            if (meta.length() > 0) info.addView(Ui.text(MainActivity.this, meta.toString(), 17, 0xFFD8D8E2, false),
                Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 12), 0, 0));
            // 评分来源：服务器字段无法证实 IMDb/烂番茄，只标「服务器评分」不编多平台
            StringBuilder rate = new StringBuilder(Extras.ratingText(
                item.optDouble("CommunityRating", 0), item.optDouble("CriticRating", 0)));
            JSONArray genres = Ui.arr(item, "Genres");
            if (genres.length() > 0) {
                if (rate.length() > 0) rate.append("    ");
                for (int i = 0; i < Math.min(4, genres.length()); i++) {
                    if (i > 0) rate.append(" · ");
                    rate.append(genres.optString(i));
                }
            }
            if (rate.length() > 0) info.addView(Ui.text(MainActivity.this, rate.toString(), 16, Ui.ACCENT, false),
                Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 8), 0, 0));
            // 多平台评分 + TMDB 预告：填了 TMDB/OMDb Key 且条目有对应编号才请求，
            // 有数据才显示评分行/预告按钮；无 Key 不显示假入口、不编数据。
            tmdbTrailers = new JSONArray(); tmdbTrailersFor = item.optString("Id");
            detailTrailerBtnShown = false;
            if (Tmdb.canFetch(MainActivity.this, item)) {
                TextView extRate = Ui.text(MainActivity.this, "", 16, Ui.ACCENT, false);
                extRate.setVisibility(View.GONE);
                info.addView(extRate, Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 6), 0, 0));
                final String forId = item.optString("Id");
                Tmdb.fetch(MainActivity.this, item, result -> {
                    if (!forId.equals(detailItemId) && !forId.equals(tmdbTrailersFor)) return;
                    String extRt = result.optString("ratingText", "");
                    if (!extRt.isEmpty()) { extRate.setText(extRt); extRate.setVisibility(View.VISIBLE); }
                    tmdbTrailers = Ui.arr(result, "trailers");
                    tmdbTrailersFor = forId;
                    // 服务器无预告、TMDB 有：补预告按钮到用户按钮行
                    if (tmdbTrailers.length() > 0 && !detailTrailerBtnShown
                            && detailUserBar != null && forId.equals(detailItemId)) {
                        detailTrailerBtnShown = true;
                        Button trB = detailIconButton("🎬", "预告片");
                        trB.setOnClickListener(v -> showTrailers(item));
                        detailUserBar.addView(trB, Math.max(0, detailUserBar.getChildCount() - 1),
                            Ui.lpm(-2, -2, Ui.dp(MainActivity.this, 12), 0, 0, 0));
                    }
                });
            }
            String ov = item.optString("Overview", "");
            if (!ov.isEmpty()) {
                TextView overview = Ui.text(MainActivity.this, ov, 17, 0xFFE2E2EA, false);
                overview.setLineSpacing(0, 1.45f); overview.setMaxLines(3);
                overview.setEllipsize(android.text.TextUtils.TruncateAt.END);
                info.addView(overview, Ui.lpm(infoW, -2, 0, Ui.dp(MainActivity.this, 14), 0, 0));
            }
            // 规格徽标：分辨率/HDR/编码（服务器流真数据）
            JSONArray srcs0 = Ui.arr(item, "MediaSources");
            if (srcs0.length() > 0) {
                JSONArray streams0 = Ui.arr(srcs0.optJSONObject(0), "MediaStreams");
                for (int i = 0; i < streams0.length(); i++) {
                    JSONObject vs = streams0.optJSONObject(i);
                    if (vs == null || !"Video".equals(vs.optString("Type"))) continue;
                    LinearLayout badges = Ui.row(MainActivity.this);
                    int vh = vs.optInt("Height");
                    java.util.List<String> bl = new ArrayList<>();
                    if (vh >= 2000) bl.add("4K"); else if (vh >= 1000) bl.add("1080P");
                    else if (vh >= 700) bl.add("720P"); else if (vh > 0) bl.add(vh + "P");
                    String vr = vs.optString("VideoRange");
                    if (!vr.isEmpty() && !vr.equalsIgnoreCase("SDR")) bl.add(vr);
                    String vc = vs.optString("Codec").toUpperCase(Locale.US);
                    if (!vc.isEmpty()) bl.add(vc);
                    for (String btxt : bl) {
                        TextView badge = Ui.text(MainActivity.this, btxt, 13, Ui.TEXT, true);
                        badge.setPadding(Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 5),
                            Ui.dp(MainActivity.this, 12), Ui.dp(MainActivity.this, 5));
                        badge.setBackground(Ui.glass(MainActivity.this, 8));
                        badges.addView(badge, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 10), 0));
                    }
                    if (!bl.isEmpty()) info.addView(badges,
                        Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 14), 0, 0));
                    break;
                }
            }
            FrameLayout.LayoutParams infoLp = new FrameLayout.LayoutParams(infoW, -2,
                Gravity.BOTTOM | Gravity.LEFT);
            infoLp.leftMargin = Ui.dp(MainActivity.this, Ui.safeX(MainActivity.this));
            infoLp.bottomMargin = Ui.dp(MainActivity.this, Ui.safeY(MainActivity.this));
            hero.addView(info, infoLp);
            LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(-1, heroH);
            heroLp.setMargins(-Ui.dp(MainActivity.this, Ui.safeX(MainActivity.this)),
                -Ui.dp(MainActivity.this, Ui.safeY(MainActivity.this)),
                -Ui.dp(MainActivity.this, Ui.safeX(MainActivity.this)), 0);
            col.addView(hero, heroLp);
            String type = item.optString("Type");
            // 右下操作区：图标行（收藏/已看/预告/下载/更多）+ 大播放胶囊 + 音轨字幕
            LinearLayout actions = Ui.col(MainActivity.this);
            Ui.noClip(actions);
            actions.setGravity(Gravity.END);
            LinearLayout iconRow = Ui.row(MainActivity.this);
            iconRow.setGravity(Gravity.END);
            actions.addView(iconRow, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(MainActivity.this, 18)));
            LinearLayout bar = Ui.row(MainActivity.this); // 音轨/字幕 pills 行
            JSONObject ud = item.optJSONObject("UserData");
            long pos = ud == null ? 0 : ud.optLong("PlaybackPositionTicks");
            Button playB = null;
            if (!type.equals("BoxSet")) {
                playB = Ui.primaryButton(MainActivity.this, type.equals("Series") ? "▶ 播放"
                    : pos > 0 ? "▶ 继续播放（" + Ui.runtime(pos) + "）" : "▶ 播放");
                playB.setBackground(Ui.round(0xFFFFFFFF, 999, MainActivity.this));
                playB.setPadding(Ui.dp(MainActivity.this, 44), Ui.dp(MainActivity.this, 16),
                    Ui.dp(MainActivity.this, 44), Ui.dp(MainActivity.this, 16));
                playB.setTextSize(21);
                playB.setTextColor(0xFF000000);
                final Button pb = playB;
                if (type.equals("Series")) {
                    pb.setOnClickListener(v -> toast("加载下一集…"));
                    Api.get("/Shows/NextUp?UserId=" + Api.userId + "&SeriesId=" + item.optString("Id") + "&Limit=1",
                        new Api.Cb() {
                            public void ok(JSONObject o) {
                                JSONArray items = Ui.arr(o, "Items");
                                if (items.length() > 0) {
                                    JSONObject ep = items.optJSONObject(0);
                                    String lab = "▶ 播放 S" + ep.optInt("ParentIndexNumber") + " E" + ep.optInt("IndexNumber");
                                    JSONObject eud = ep.optJSONObject("UserData");
                                    long epos = eud == null ? 0 : eud.optLong("PlaybackPositionTicks");
                                    if (epos > 0) lab += "（" + Ui.runtime(epos) + "）";
                                    pb.setText(lab);
                                    pb.setOnClickListener(v -> Api.get("/Users/" + Api.userId + "/Items/" + ep.optString("Id"),
                                        new Api.Cb() {
                                            public void ok(JSONObject full) { play(full, epos, null); }
                                            public void err(String m) { toast(m); }
                                        }));
                                } else playFirstEpisode(pb, item); // 全看完：从头播放，不藏主入口
                            }
                            public void err(String m) { playFirstEpisode(pb, item); }
                        });
                } else {
                    pb.setOnClickListener(v -> play(item, pos, null));
                }
                actions.addView(pb, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(MainActivity.this, 16)));
            }
            Button moreB = detailIconButton("···", "更多");
            moreB.setOnClickListener(v -> showItemMenu(item));
            iconRow.addView(moreB, Ui.lpm(-2, -2, Ui.dp(MainActivity.this, 12), 0, 0, 0));
            detailItemId = item.optString("Id");
            detailAudioIdx = -2; detailSubIdx = -2;
            if (!type.equals("Series") && !type.equals("BoxSet"))
                addDetailTrackButtons(bar, item);
            if (bar.getChildCount() > 0) actions.addView(bar);
            FrameLayout.LayoutParams actLp = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.RIGHT);
            actLp.rightMargin = Ui.dp(MainActivity.this, Ui.safeX(MainActivity.this));
            actLp.bottomMargin = Ui.dp(MainActivity.this, Ui.safeY(MainActivity.this));
            hero.addView(actions, actLp);
            Ui.fadeIn(info, MainActivity.this);
            if (playB != null) playB.requestFocus(); else moreB.requestFocus();
            addUserButtons(iconRow, item);
            if (type.equals("Series")) { loadNextUp(col, item); loadSeasons(col, item); }
            else if (type.equals("BoxSet")) loadBoxSet(col, item);
            // 音轨/字幕已收进按钮行（点开右侧单选面板），详情页不再堆长列表
            // 演员与制作人员：圆形头像横排，紧跟上方内容
            JSONArray people = Ui.arr(item, "People");
            if (people.length() > 0) {
                col.addView(Ui.text(MainActivity.this, "演员与制作人员", 20, Ui.TEXT, true),
                    Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 28), 0, Ui.dp(MainActivity.this, 12)));
                LinearLayout prow = Ui.row(MainActivity.this);
                for (int i = 0; i < Math.min(12, people.length()); i++) {
                    JSONObject pp = people.optJSONObject(i);
                    String pname = pp.optString("Name"), pid = pp.optString("Id");
                    LinearLayout card = Ui.col(MainActivity.this);
                    card.setGravity(Gravity.CENTER_HORIZONTAL);
                    card.setFocusable(true); card.setClickable(true);
                    card.setPadding(Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6),
                        Ui.dp(MainActivity.this, 6), Ui.dp(MainActivity.this, 6));
                    FrameLayout av = new FrameLayout(MainActivity.this);
                    int avs = Ui.dp(MainActivity.this, 84);
                    android.graphics.drawable.GradientDrawable oval =
                        new android.graphics.drawable.GradientDrawable();
                    oval.setShape(android.graphics.drawable.GradientDrawable.OVAL);
                    oval.setColor(Ui.CARD);
                    av.setBackground(oval);
                    TextView init = Ui.text(MainActivity.this,
                        pname.isEmpty() ? "?" : pname.substring(0, 1), 30, Ui.TEXT, true);
                    init.setGravity(Gravity.CENTER);
                    av.addView(init, new FrameLayout.LayoutParams(-1, -1));
                    if (!pp.optString("PrimaryImageTag").isEmpty() && !pid.isEmpty()) {
                        ImageView iv = new ImageView(MainActivity.this);
                        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        iv.setClipToOutline(true);
                        iv.setOutlineProvider(new android.view.ViewOutlineProvider() {
                            public void getOutline(View v, android.graphics.Outline o) {
                                o.setOval(0, 0, v.getWidth(), v.getHeight());
                            }
                        });
                        av.addView(iv, new FrameLayout.LayoutParams(-1, -1));
                        Img.load(iv, Api.img(pid, "Primary", 200));
                    }
                    card.addView(av, Ui.lp(avs, avs));
                    TextView nm = Ui.text(MainActivity.this, pname, 14, Ui.TEXT, false);
                    nm.setGravity(Gravity.CENTER); nm.setMaxLines(2);
                    nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    card.addView(nm, Ui.lpm(Ui.dp(MainActivity.this, 110), -2, 0, Ui.dp(MainActivity.this, 8), 0, 0));
                    String role = pp.optString("Role");
                    if (role.isEmpty()) role = pp.optString("Type");
                    if (!role.isEmpty()) {
                        TextView rl = Ui.text(MainActivity.this, role, 12, Ui.SUB, false);
                        rl.setGravity(Gravity.CENTER); rl.setMaxLines(1);
                        rl.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        card.addView(rl, Ui.lpm(Ui.dp(MainActivity.this, 110), -2, 0, Ui.dp(MainActivity.this, 2), 0, 0));
                    }
                    card.setOnFocusChangeListener((v, f) -> {
                        card.setBackground(f ? Ui.round(Ui.CARD, 12, MainActivity.this) : null);
                        Ui.focusFx(card, f, MainActivity.this);
                    });
                    card.setOnClickListener(v -> showPerson(pid, pname));
                    prow.addView(card, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 10), 0));
                }
                HorizontalScrollView hs = new Ui.AnchoredHScrollView(MainActivity.this);
                hs.setHorizontalScrollBarEnabled(false);
                hs.addView(prow);
                wireRowFocus(prow);
                col.addView(hs);
                col.post(this::wirePageRowsVertical);
            }
            loadSimilar(col, item);
            if (genres.length() > 0) {
                LinearLayout caps = Ui.row(MainActivity.this);
                for (int i = 0; i < genres.length(); i++) {
                    TextView cap = Ui.text(MainActivity.this, genres.optString(i), 14, Ui.TEXT, false);
                    cap.setPadding(Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 8),
                        Ui.dp(MainActivity.this, 16), Ui.dp(MainActivity.this, 8));
                    cap.setBackground(Ui.round(Ui.CARD, 999, MainActivity.this));
                    caps.addView(cap, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 10), 0));
                }
                HorizontalScrollView hs = new Ui.AnchoredHScrollView(MainActivity.this);
                hs.setHorizontalScrollBarEnabled(false);
                hs.addView(caps);
                col.addView(hs, Ui.lpm(-1, -2, 0, Ui.dp(MainActivity.this, 24), 0, 0));
            }
    }

    void addPlayButtons(LinearLayout col, JSONObject item) {
        JSONObject ud = item.optJSONObject("UserData");
        long pos = ud == null ? 0 : ud.optLong("PlaybackPositionTicks");
        LinearLayout bar = Ui.row(this);
        if (pos > 0) {
            Button resume = Ui.primaryButton(this, "▶ 继续播放（" + Ui.runtime(pos) + "）");
            resume.setOnClickListener(v -> play(item, pos, null));
            bar.addView(resume, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        }
        Button play = Ui.button(this, pos > 0 ? "从头播放" : "▶ 播放");
        play.setOnClickListener(v -> play(item, 0, null));
        bar.addView(play, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        detailItemId = item.optString("Id");
        detailAudioIdx = -2; detailSubIdx = -2;
        addDetailTrackButtons(bar, item);
        col.addView(bar, Ui.lpm(-2, -2, 0, Ui.dp(this, 26), 0, 0));
        play.requestFocus();
    }

    // ---------- 详情页音轨/字幕选择 ----------
    List<JSONObject> detailStreams(JSONObject item, String type) {
        List<JSONObject> out = new ArrayList<>();
        JSONArray sources = Ui.arr(item, "MediaSources");
        if (sources.length() == 0) return out;
        JSONArray streams = Ui.arr(sources.optJSONObject(0), "MediaStreams");
        for (int i = 0; i < streams.length(); i++) {
            JSONObject st = streams.optJSONObject(i);
            if (st != null && st.optString("Type").equals(type)) out.add(st);
        }
        return out;
    }
    JSONObject detailSelectedStream(JSONObject item, String type, int wantIdx) {
        List<JSONObject> list = detailStreams(item, type);
        if (list.isEmpty()) return null;
        for (JSONObject st : list) if (st.optInt("Index") == wantIdx) return st;
        for (JSONObject st : list) if (st.optBoolean("IsDefault")) return st;
        return list.get(0);
    }
    String shortTrackName(JSONObject st) {
        if (st == null) return "无";
        String lang = st.optString("DisplayLanguage", "");
        if (lang.isEmpty()) {
            String l = st.optString("Language", "");
            lang = l.equals("chi") || l.equals("zho") ? "中文"
                : l.equals("eng") ? "英文" : l.equals("jpn") ? "日语"
                : l.equals("kor") ? "韩语" : l;
        }
        String dialect = TrackLogic.dialect(st.optString("Title"), st.optString("DisplayTitle"));
        StringBuilder sb = new StringBuilder(lang);
        if (!dialect.isEmpty() && !lang.contains(dialect)) sb.append(dialect);
        // Title 含 DDP 时真实编码 EAC3，服务器 Codec 可能误标 AC3（side 音轨实测）
        String codec = TrackLogic.normalizeCodec(st.optString("Codec"),
            st.optString("Title"), st.optString("DisplayTitle")).toUpperCase(Locale.US);
        if (!codec.isEmpty()) sb.append(sb.length() > 0 ? " " : "").append(codec);
        int ch = st.optInt("Channels", 0);
        String layout = st.optString("ChannelLayout");
        if (!layout.isEmpty()) sb.append(" ").append(layout);
        else if (ch == 6) sb.append(TrackLogic.isSideLayout("", st.optString("DisplayTitle")) ? " 5.1(side)" : " 5.1");
        else if (ch == 8) sb.append(" 7.1");
        else if (ch == 2) sb.append(" stereo");
        else if (ch > 0) sb.append(" ").append(ch).append("ch");
        if (st.optBoolean("IsExternal")) sb.append(" 外挂");
        String name = sb.toString().trim();
        if (name.isEmpty()) name = st.optString("DisplayTitle", "").trim();
        if (name.isEmpty()) name = "默认轨"; // pill 必须有值，不留「字幕：」空尾巴
        return name.length() > 20 ? name.substring(0, 20) + "…" : name;
    }
    void addDetailTrackButtons(LinearLayout bar, JSONObject item) {
        List<JSONObject> audios = detailStreams(item, "Audio");
        List<JSONObject> subs = detailStreams(item, "Subtitle");
        if (!audios.isEmpty()) {
            Button audioB = Ui.button(this, "");
            Runnable[] refreshA = new Runnable[1];
            refreshA[0] = () -> audioB.setText("♪ 音轨：" + shortTrackName(
                detailSelectedStream(item, "Audio", detailAudioIdx)));
            refreshA[0].run();
            audioB.setOnClickListener(v -> { detailPanelReturnFocus = audioB;
                showDetailTrackPanel(item, "Audio", refreshA[0]); });
            bar.addView(audioB, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 14), 0));
        }
        {
            Button subB = Ui.button(this, "");
            Runnable[] refreshS = new Runnable[1];
            refreshS[0] = () -> subB.setText("▤ 字幕：" + (subs.isEmpty() ? "无"
                : detailSubIdx == -1 ? "关闭"
                : shortTrackName(detailSelectedStream(item, "Subtitle", detailSubIdx))));
            refreshS[0].run();
            subB.setOnClickListener(v -> {
                if (subs.isEmpty()) { toast("本片无字幕轨"); return; }
                detailPanelReturnFocus = subB;
                showDetailTrackPanel(item, "Subtitle", refreshS[0]); });
            bar.addView(subB);
        }
    }
    void closeDetailPanel() {
        if (detailPanelView != null) {
            root.removeView(detailPanelView); detailPanelView = null;
            if (detailPanelReturnFocus != null && detailPanelReturnFocus.isAttachedToWindow())
                detailPanelReturnFocus.requestFocus();
            detailPanelReturnFocus = null;
        }
    }
    void showDetailTrackPanel(JSONObject item, String type, Runnable refreshBtn) {
        closeDetailPanel();
        boolean isAudio = type.equals("Audio");
        List<JSONObject> list = detailStreams(item, type);
        int wantIdx = isAudio ? detailAudioIdx : detailSubIdx;
        JSONObject selected = detailSelectedStream(item, type, wantIdx);
        int selectedIdx = wantIdx == -1 ? -1 : selected == null ? -2 : selected.optInt("Index");
        LinearLayout outer = Ui.col(this);
        outer.setBackground(Ui.round(0xF21B1B21, 24, this));
        outer.setPadding(Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 24), Ui.dp(this, 20));
        outer.addView(Ui.text(this, isAudio ? "音轨" : "字幕", 22, Ui.TEXT, true),
            Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 16)));
        ScrollView sv = new Ui.AnchoredScrollView(this);
        LinearLayout colP = Ui.col(this);
        List<View> rows = new ArrayList<>();
        int focusIdx = 0;
        // 字幕可关闭
        List<JSONObject> entries = new ArrayList<>();
        if (!isAudio) entries.add(null);
        entries.addAll(list);
        for (int i = 0; i < entries.size(); i++) {
            JSONObject st = entries.get(i);
            boolean sel = st == null ? selectedIdx == -1
                : st.optInt("Index") == selectedIdx;
            if (sel) focusIdx = i;
            LinearLayout rowL = Ui.row(this);
            rowL.setFocusable(true); rowL.setClickable(true);
            rowL.setPadding(Ui.dp(this, 16), Ui.dp(this, 13), Ui.dp(this, 16), Ui.dp(this, 13));
            rowL.addView(Ui.text(this, sel ? "●" : "○", 17,
                sel ? 0xFF111111 : Ui.SUB, false), Ui.lp(Ui.dp(this, 34), -2));
            LinearLayout texts = Ui.col(this);
            String title = st == null ? "关闭字幕" : st.optString("DisplayTitle", shortTrackName(st));
            if (st != null && isAudio) {
                // 同名 side 轨靠 Title 方言区分（普通话/粤语），不再两条一模一样
                String d = TrackLogic.dialect(st.optString("Title"), title);
                if (!d.isEmpty() && !title.contains(d)) title = title + " · " + d;
            }
            texts.addView(Ui.text(this, title, 18, sel ? 0xFF111111 : Ui.TEXT, sel));
            if (st != null) {
                boolean firstDefault = st.optBoolean("IsDefault")
                    && st == detailSelectedStream(item, type, -2);
                String sub = shortTrackName(st)
                    + (st.optString("Title").isEmpty() ? "" : " · " + st.optString("Title"))
                    + (firstDefault ? " · 默认" : "")
                    + (st.optBoolean("IsForced") ? " · 强制" : "");
                texts.addView(Ui.text(this, sub, 14, sel ? 0xFF444444 : Ui.SUB, false),
                    Ui.lpm(-2, -2, 0, Ui.dp(this, 2), 0, 0));
            }
            rowL.addView(texts, Ui.lp(0, -2));
            ((LinearLayout.LayoutParams) texts.getLayoutParams()).weight = 1;
            rowL.setBackground(Ui.round(sel ? 0xFFFFFFFF : 0x00000000, 14, this));
            rowL.setOnFocusChangeListener((v, f) -> {
                android.graphics.drawable.GradientDrawable g = Ui.round(
                    sel ? 0xFFFFFFFF : f ? 0xFF33333D : 0x00000000, 14, this);
                if (f) g.setStroke(Ui.dp(this, 2), sel ? Ui.FOCUS_TX : 0xFFFFFFFF); // 焦点白环/白底黑边统一
                rowL.setBackground(g);
            });
            final JSONObject fst = st;
            rowL.setOnClickListener(v -> {
                if (isAudio) {
                    detailAudioIdx = fst.optInt("Index");
                    prefs.edit().putString("audioTrackLabel", fst.optString("DisplayTitle"))
                        .putString("audioTrackLang", fst.optString("Language")).apply();
                } else {
                    detailSubIdx = fst == null ? -1 : fst.optInt("Index");
                    if (fst != null) prefs.edit()
                        .putString("subTrackLabel", fst.optString("DisplayTitle"))
                        .putString("subTrackLang", fst.optString("Language"))
                        .putBoolean("subOff", false).apply();
                    else prefs.edit().putBoolean("subOff", true).apply();
                }
                refreshBtn.run();
                closeDetailPanel();
                toast((isAudio ? "音轨" : "字幕") + "已选，播放时生效");
            });
            rows.add(rowL);
            colP.addView(rowL, Ui.lpm(-1, -2, Ui.dp(this, 8), 0, Ui.dp(this, 8), Ui.dp(this, 6)));
        }
        for (int i = 0; i < rows.size(); i++) {
            View r = rows.get(i);
            if (r.getId() == View.NO_ID) r.setId(View.generateViewId());
            r.setNextFocusUpId(i > 0 ? rows.get(i - 1).getId() : r.getId());
            r.setNextFocusDownId(i < rows.size() - 1 ? rows.get(i + 1).getId() : r.getId());
            r.setNextFocusLeftId(r.getId()); r.setNextFocusRightId(r.getId());
        }
        sv.addView(colP);
        outer.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1f));
        Button close = Ui.button(this, "关闭");
        close.setOnClickListener(v -> closeDetailPanel());
        outer.addView(close, Ui.lpm(-1, -2, Ui.dp(this, 8), Ui.dp(this, 12), Ui.dp(this, 8), 0));
        int w = Math.min(Ui.dp(this, 460),
            (int) (getResources().getDisplayMetrics().widthPixels * 0.44f));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, -1, Gravity.RIGHT);
        lp.rightMargin = Ui.dp(this, Ui.safeX(this)); lp.topMargin = Ui.dp(this, Ui.safeY(this));
        lp.bottomMargin = Ui.dp(this, Ui.safeY(this)); // 面板全在安全区（1.9.37）
        Ui.noClip(outer);
        detailPanelView = outer;
        root.addView(outer, lp);
        if (!rows.isEmpty()) rows.get(Math.min(focusIdx, rows.size() - 1)).requestFocus();
    }

    void loadSeasons(LinearLayout col, JSONObject series) {
        String sid = series.optString("Id");
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 24), 0, 0));
        Api.get("/Shows/" + sid + "/Seasons?UserId=" + Api.userId, new Api.Cb() {
            public void ok(JSONObject o) {
                if (!alive(holder)) return;
                JSONArray seasons = Ui.arr(o, "Items");
                java.util.List<JSONObject> seasonList = new java.util.ArrayList<>();
                for (int i = 0; i < seasons.length(); i++) seasonList.add(seasons.optJSONObject(i));
                seasonList.sort(java.util.Comparator.comparingInt(x -> x.optInt("IndexNumber", 0)));
                LinearLayout bar = Ui.row(MainActivity.this);
                LinearLayout eps = Ui.col(MainActivity.this);
                java.util.List<Button> seasonBtns = new java.util.ArrayList<>();
                final int[] selSeason = {0};
                Runnable paintSeasons = () -> {
                    for (int k = 0; k < seasonBtns.size(); k++) {
                        Button sb = seasonBtns.get(k);
                        boolean sel = k == selSeason[0];
                        android.graphics.drawable.GradientDrawable g =
                            Ui.round(sel ? 0xFFFFFFFF : Ui.CARD, 999, MainActivity.this);
                        if (sb.isFocused()) g.setStroke(Ui.dp(MainActivity.this, 2), sel ? Ui.FOCUS_TX : 0xFFFFFFFF);
                        else if (!sel) g.setStroke(Ui.dp(MainActivity.this, 1), Ui.STROKE);
                        sb.setBackground(g);
                        sb.setTextColor(sel ? 0xFF000000 : Ui.TEXT);
                    }
                };
                for (int i = 0; i < seasonList.size(); i++) {
                    JSONObject season = seasonList.get(i);
                    String sname = season.optString("Name");
                    if (sname.isEmpty()) sname = "第" + season.optInt("IndexNumber") + "季";
                    Button b = Ui.button(MainActivity.this, sname);
                    String seasonId = season.optString("Id");
                    final int si = i;
                    b.setOnFocusChangeListener((v, f) -> { paintSeasons.run(); Ui.focusFx(b, f, MainActivity.this); });
                    b.setOnClickListener(v -> {
                        selSeason[0] = si;
                        paintSeasons.run();
                        loadEpisodes(eps, sid, seasonId);
                    });
                    seasonBtns.add(b);
                    bar.addView(b, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 12), 0));
                    if (i == 0) loadEpisodes(eps, sid, seasonId);
                }
                HorizontalScrollView seasonScroll = new Ui.AnchoredHScrollView(MainActivity.this);
                seasonScroll.setHorizontalScrollBarEnabled(false);
                seasonScroll.addView(bar);
                wireRowFocus(bar);
                paintSeasons.run();
                holder.addView(seasonScroll);
                holder.addView(eps, Ui.lpm(-1, -2, 0, Ui.dp(MainActivity.this, 16), 0, 0));
            }
            public void err(String m) { toast(m); }
        });
    }
    int epLoadGen = 0;
    void loadEpisodes(LinearLayout holder, String seriesId, String seasonId) {
        final int gen = ++epLoadGen; // 快速切季：旧季慢响应不得覆盖新季
        clearHolder(holder); // 旧季集卡 Bitmap 断引用，不等整页销毁
        Api.get("/Shows/" + seriesId + "/Episodes?SeasonId=" + seasonId + "&UserId=" + Api.userId
            + "&Fields=Overview,UserData,PremiereDate", new Api.Cb() {
            public void ok(JSONObject o) {
                if (gen != epLoadGen || !alive(holder)) return;
                JSONArray eps = Ui.arr(o, "Items");
                // 下载索引只读一次建 Map（statusOf 逐集调用=逐集读文件解析 JSON，主线程卡顿）
                Map<String, JSONObject> dlMap = new HashMap<>();
                JSONArray dlList = Downloads.list(MainActivity.this);
                for (int i = 0; i < dlList.length(); i++) {
                    JSONObject rec = dlList.optJSONObject(i);
                    if (rec == null) continue;
                    long[] pr = Downloads.PROGRESS.get(rec.optString("id"));
                    if (pr != null && pr[2] == 0) try {
                        rec.put("status", "downloading").put("done", pr[0]).put("total", pr[1]);
                    } catch (Exception ignored) {}
                    dlMap.put(rec.optString("id"), rec);
                }
                // 整季下载入口 + 本季下载概况（已下载/下载中计数来自本地索引，不刷服务器）
                if (eps.length() > 0) {
                    int dlDone = 0, dlIng = 0;
                    for (int i = 0; i < eps.length(); i++) {
                        JSONObject rec = dlMap.get(eps.optJSONObject(i).optString("Id"));
                        if (rec == null) continue;
                        if (rec.optString("status").equals("done")) dlDone++;
                        else if (!rec.optString("status").startsWith("failed")) dlIng++;
                    }
                    LinearLayout seasonBar = Ui.row(MainActivity.this);
                    Button seasonDl = Ui.button(MainActivity.this,
                        "⬇ 下载本季（" + eps.length() + " 集）");
                    seasonDl.setOnClickListener(v -> confirmSeasonDownload(eps));
                    seasonBar.addView(seasonDl, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 14), 0));
                    if (dlDone + dlIng > 0) seasonBar.addView(Ui.text(MainActivity.this,
                        "已下载 " + dlDone + " 集" + (dlIng > 0 ? " · 下载中 " + dlIng + " 集" : ""),
                        15, Ui.SUB, false));
                    holder.addView(seasonBar, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(MainActivity.this, 12)));
                }
                List<String> ids = new ArrayList<>();
                for (int i = 0; i < eps.length(); i++) ids.add(eps.optJSONObject(i).optString("Id"));
                HorizontalScrollView hs = new Ui.AnchoredHScrollView(MainActivity.this);
                hs.setHorizontalScrollBarEnabled(false);
                LinearLayout rowL = Ui.row(MainActivity.this);
                rowL.setPadding(Ui.dp(MainActivity.this, 4), Ui.dp(MainActivity.this, 8),
                    Ui.dp(MainActivity.this, 4), Ui.dp(MainActivity.this, 8));
                hs.addView(rowL);
                holder.addView(hs);
                // 长季（如百集动画）只附着窗口内集卡：40/页、上限 80，滑窗回收旧卡 Bitmap
                final int EP_PAGE = 40, EP_MAX = 80;
                int[] win = {0, Math.min(EP_PAGE, eps.length())};
                Runnable[] renderEps = new Runnable[1];
                renderEps[0] = () -> {
                    clearHolder(rowL);
                    if (win[0] > 0) {
                        Button prev = Ui.button(MainActivity.this, "↑ 上一页");
                        prev.setOnClickListener(v -> {
                            win[0] = Math.max(0, win[0] - EP_PAGE);
                            win[1] = Math.min(win[1], win[0] + EP_MAX);
                            renderEps[0].run();
                            focusBtnByTag(rowL, ids.get(win[0]));
                        });
                        rowL.addView(prev, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 16), 0));
                    }
                    for (int i = win[0]; i < win[1]; i++) {
                        JSONObject ep = eps.optJSONObject(i);
                        JSONObject ud = ep.optJSONObject("UserData");
                        long pos = ud == null ? 0 : ud.optLong("PlaybackPositionTicks");
                        boolean played = ud != null && ud.optBoolean("Played");
                        LinearLayout card = Ui.col(MainActivity.this);
                        card.setTag(ep.optString("Id")); // 焦点按集 Id 恢复
                        card.setFocusable(true); card.setClickable(true);
                        card.setBackground(Ui.round(Ui.CARD, 12, MainActivity.this));
                        card.setPadding(Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 8),
                            Ui.dp(MainActivity.this, 8), Ui.dp(MainActivity.this, 8));
                        ImageView iv = new ImageView(MainActivity.this);
                        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                        int w = Ui.dp(MainActivity.this, 280), h = Ui.dp(MainActivity.this, 158);
                        card.addView(iv, Ui.lp(w, h));
                        Img.load(iv, Api.img(ep.optString("Id"), "Primary", 560));
                        String label = "E" + ep.optInt("IndexNumber") + ". " + ep.optString("Name")
                            + (played ? "  ✓" : pos > 0 ? "  （看到 " + Ui.runtime(pos) + "）" : "");
                        TextView nm = Ui.text(MainActivity.this, label, 15, Ui.TEXT, false);
                        nm.setSingleLine(true); nm.setEllipsize(android.text.TextUtils.TruncateAt.END);
                        card.addView(nm, Ui.lpm(w, -2, 0, Ui.dp(MainActivity.this, 8), 0, 0));
                        String meta = Ui.runtime(ep.optLong("RunTimeTicks"));
                        String date = ep.optString("PremiereDate");
                        if (date.length() >= 10) meta += "  ·  " + date.substring(0, 10);
                        JSONObject epDl = dlMap.get(ep.optString("Id"));
                        if (epDl != null) {
                            String ds = Extras.downloadStateLabel(epDl.optString("status"),
                                epDl.optLong("done"), epDl.optLong("total"));
                            if (!ds.isEmpty()) meta += "  ·  ⬇" + ds;
                        }
                        card.addView(Ui.text(MainActivity.this, meta, 13, Ui.SUB, false),
                            Ui.lpm(w, -2, 0, Ui.dp(MainActivity.this, 2), 0, 0));
                        card.setOnFocusChangeListener((v, f) -> {
                            android.graphics.drawable.GradientDrawable g = Ui.round(Ui.CARD, 12, MainActivity.this);
                            if (f) g.setStroke(Ui.dp(MainActivity.this, 2), 0xFFFFFFFF); // 焦点统一白环（1.9.40 收细）
                            card.setBackground(g);
                            Ui.focusFx(card, f, MainActivity.this);
                        });
                        int idx = i;
                        card.setOnClickListener(v -> {
                            Api.get("/Users/" + Api.userId + "/Items/" + ep.optString("Id"), new Api.Cb() {
                                public void ok(JSONObject full) { play(full, pos, ids.subList(idx, ids.size())); }
                                public void err(String m) { toast(m); }
                            });
                        });
                        card.setOnLongClickListener(v -> { showItemMenu(ep); return true; });
                        rowL.addView(card, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 16), 0));
                    }
                    if (win[1] < eps.length()) {
                        Button more = Ui.button(MainActivity.this,
                            "加载更多集（" + win[1] + "/" + eps.length() + "）");
                        more.setOnClickListener(v -> {
                            String firstNew = ids.get(win[1]);
                            win[1] = Math.min(eps.length(), win[1] + EP_PAGE);
                            if (win[1] - win[0] > EP_MAX) win[0] = win[1] - EP_MAX;
                            renderEps[0].run();
                            focusBtnByTag(rowL, firstNew);
                        });
                        rowL.addView(more, Ui.lpm(-2, -2, 0, 0, Ui.dp(MainActivity.this, 16), 0));
                    }
                    wireRowFocus(rowL);
                    rowL.post(MainActivity.this::wirePageRowsVertical);
                };
                renderEps[0].run();
            }
            public void err(String m) { toast(m); }
        });
    }
    void playFirstEpisode(Button pb, JSONObject series) {
        pb.setText("▶ 从头播放");
        pb.setOnClickListener(v -> Api.get("/Users/" + Api.userId + "/Items?ParentId=" + series.optString("Id")
            + "&Recursive=true&IncludeItemTypes=Episode&SortBy=ParentIndexNumber,IndexNumber&Limit=1",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    JSONArray items = Ui.arr(o, "Items");
                    if (items.length() == 0) { toast("本剧暂无剧集"); return; }
                    String epId = items.optJSONObject(0).optString("Id");
                    Api.get("/Users/" + Api.userId + "/Items/" + epId, new Api.Cb() {
                        public void ok(JSONObject full) { play(full, 0, null); }
                        public void err(String m) { toast(m); }
                    });
                }
                public void err(String m) { toast(m); }
            }));
    }
    void loadNextUp(LinearLayout col, JSONObject series) {
        TextView tv = Ui.text(this, "", 15, Ui.ACCENT, false);
        col.addView(tv, Ui.lpm(-2, -2, 0, Ui.dp(this, 16), 0, 0));
        Api.get("/Shows/NextUp?UserId=" + Api.userId + "&SeriesId=" + series.optString("Id") + "&Limit=1",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    JSONArray items = filterHidden(Ui.arr(o, "Items"));
                    if (items.length() > 0) {
                        JSONObject ep = items.optJSONObject(0);
                        tv.setText("下一集：S" + ep.optInt("ParentIndexNumber") + " E" + ep.optInt("IndexNumber")
                            + " " + ep.optString("Name"));
                    } else tv.setVisibility(View.GONE);
                }
                public void err(String m) { tv.setVisibility(View.GONE); }
            });
    }
    void loadBoxSet(LinearLayout col, JSONObject item) {
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 20), 0, 0));
        Api.get("/Users/" + Api.userId + "/Items?ParentId=" + item.optString("Id")
            + "&Limit=60&Fields=CommunityRating,ProductionYear,UserData&SortBy=ProductionYear,SortName",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    if (!alive(holder)) return;
                    JSONArray items = Ui.arr(o, "Items");
                    if (items.length() > 0) addRow(holder, "合集内容（"
                        + Math.max(items.length(), o.optInt("TotalRecordCount", items.length())) + "）", items, false);
                }
                public void err(String m) {}
            });
    }
    void loadSimilar(LinearLayout col, JSONObject item) {
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 20), 0, 0));
        Api.get("/Users/" + Api.userId + "/Items/" + item.optString("Id")
            + "/Similar?Limit=12&Fields=CommunityRating,ProductionYear,UserData",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    if (!alive(holder)) return;
                    JSONArray items = Ui.arr(o, "Items");
                    if (items.length() > 0) addRow(holder, "相似推荐", items, false);
                }
                public void err(String m) {}
            });
    }

    // ---------- 收藏 / 已看 ----------
    void toggleFavorite(JSONObject item, Runnable done) {
        detailCache.remove(item.optString("Id"));
        JSONObject ud = item.optJSONObject("UserData");
        boolean cur = ud != null && ud.optBoolean("IsFavorite");
        String path = "/Users/" + Api.userId + "/FavoriteItems/" + item.optString("Id");
        Api.Cb cb = new Api.Cb() {
            public void ok(JSONObject o) {
                try {
                    JSONObject u = item.optJSONObject("UserData");
                    if (u == null) { u = new JSONObject(); item.put("UserData", u); }
                    u.put("IsFavorite", !cur);
                } catch (Exception ignored) {}
                toast(!cur ? "已收藏 ♥" : "已取消收藏");
                if (done != null) done.run();
            }
            public void err(String m) { toast("操作失败：" + m); }
        };
        if (cur) Api.delete(path, cb); else Api.post(path, new JSONObject(), cb);
    }
    void togglePlayed(JSONObject item, Runnable done) {
        detailCache.remove(item.optString("Id"));
        JSONObject ud = item.optJSONObject("UserData");
        boolean cur = ud != null && ud.optBoolean("Played");
        String path = "/Users/" + Api.userId + "/PlayedItems/" + item.optString("Id");
        Api.Cb cb = new Api.Cb() {
            public void ok(JSONObject o) {
                try {
                    JSONObject u = item.optJSONObject("UserData");
                    if (u == null) { u = new JSONObject(); item.put("UserData", u); }
                    u.put("Played", !cur);
                    if (!cur) u.put("PlaybackPositionTicks", 0);
                } catch (Exception ignored) {}
                toast(!cur ? "已标记已看 ✓" : "已标记未看");
                if (done != null) done.run();
            }
            public void err(String m) { toast("操作失败：" + m); }
        };
        if (cur) Api.delete(path, cb); else Api.post(path, new JSONObject(), cb);
    }
    void showItemMenu(JSONObject item) {
        JSONObject ud = item.optJSONObject("UserData");
        boolean fav = ud != null && ud.optBoolean("IsFavorite");
        boolean played = ud != null && ud.optBoolean("Played");
        boolean hidden = hiddenIdSet().contains(item.optString("Id"));
        boolean downloadable = !"Series".equals(item.optString("Type"))
            && !"BoxSet".equals(item.optString("Type")) && !"Season".equals(item.optString("Type"));
        JSONObject dlRec = downloadable ? Downloads.statusOf(this, item.optString("Id")) : null;
        String dlState = dlRec == null ? "" : Extras.downloadStateLabel(
            dlRec.optString("status"), dlRec.optLong("done"), dlRec.optLong("total"));
        java.util.List<String> labelList = new java.util.ArrayList<>(java.util.Arrays.asList(
            fav ? "取消收藏" : "♥ 收藏", played ? "标记未看" : "✓ 标记已看",
            "移除继续观看进度", hidden ? "取消隐藏此资源" : "隐藏此资源"));
        if (downloadable) labelList.add(dlState.isEmpty() ? "⬇ 下载此集/此片"
            : "⬇ 下载状态：" + dlState + (dlState.equals("已下载") ? "（打开下载列表）" : "（点续传）"));
        labelList.add("查看详情");
        String[] labels = labelList.toArray(new String[0]);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(item.optString("Name"))
            .setItems(labels, (d, w) -> {
                if (w == 0) toggleFavorite(item, null);
                else if (w == 1) togglePlayed(item, null);
                else if (w == 2) clearResume(item);
                else if (w == 3) toggleHidden(item);
                else if (downloadable && w == 4) {
                    if ("已下载".equals(dlState)) showDownloads();
                    else startDownloadChecked(item);
                }
                else showDetail(item.optString("Id"));
            }).show();
    }
    // ---------- 清除历史播放记录（1.9.39，Emily 01:35 要求） ----------
    // 范围：继续观看（IsResumable）+ 已看（IsPlayed 的电影/单集/视频）。
    // 服务器逐条清：已看 DELETE PlayedItems 标记未看；续播未看完先 POST
    // 标记已看再 DELETE（与单条「移除继续观看进度」同语义，服务器清位置）。
    // 不动收藏（FavoriteItems 不碰）、不删文件。失败逐条计数明说保留。
    // 只在用户二次确认后执行，绝不自动发请求。
    boolean clearingHistory = false;
    void confirmClearHistory(Runnable after) {
        if (clearingHistory) { toast("正在清除，请稍候"); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("清除历史播放记录？")
            .setMessage("将清除服务器上的继续观看进度和已看标记（电影/单集/视频），"
                + "本地继续观看缓存同步清。收藏不会动，文件不会删。此操作不可恢复。")
            .setPositiveButton("清除", (d, w) -> clearPlayHistory(after))
            .setNegativeButton("取消", null)
            .show();
    }
    void clearPlayHistory(Runnable after) {
        clearingHistory = true;
        toast("正在清除历史播放记录…");
        java.util.List<String> resumable = new ArrayList<>();
        java.util.List<String> played = new ArrayList<>();
        fetchHistoryIds("IsResumable", "Movie,Episode,Video", 0, resumable, () ->
            fetchHistoryIds("IsPlayed", "Movie,Episode,Video", 0, played, () -> {
                java.util.LinkedHashMap<String, Boolean> merged =
                    HistoryLogic.merge(resumable, played);
                if (merged.isEmpty()) {
                    clearingHistory = false;
                    clearLocalHistoryCache();
                    toast("没有历史播放记录");
                    if (after != null) after.run();
                    return;
                }
                java.util.List<String> ids = HistoryLogic.idsOf(merged);
                int[] idx = {0}, done = {0}, failed = {0};
                Runnable[] pump = new Runnable[1];
                pump[0] = () -> {
                    if (idx[0] >= ids.size()) {
                        if (done[0] + failed[0] >= ids.size()) {
                            clearingHistory = false;
                            clearLocalHistoryCache();
                            toast(failed[0] == 0
                                ? "历史播放记录已清除（" + done[0] + " 条）"
                                : "已清除 " + done[0] + " 条，失败 " + failed[0] + " 条已保留，可重试");
                            if (after != null) after.run();
                        }
                        return;
                    }
                    String id = ids.get(idx[0]++);
                    boolean wasPlayed = Boolean.TRUE.equals(merged.get(id));
                    String path = "/Users/" + Api.userId + "/PlayedItems/" + id;
                    Api.Cb fin = new Api.Cb() {
                        public void ok(JSONObject o) { done[0]++; pump[0].run(); }
                        public void err(String m) { failed[0]++; pump[0].run(); }
                    };
                    if (HistoryLogic.actionFor(wasPlayed) == HistoryLogic.ACTION_UNPLAY) {
                        Api.delete(path, fin);
                    } else {
                        Api.post(path, new JSONObject(), new Api.Cb() {
                            public void ok(JSONObject o) { Api.delete(path, fin); }
                            public void err(String m) { failed[0]++; pump[0].run(); }
                        });
                    }
                };
                for (int i = 0; i < Math.min(4, ids.size()); i++) pump[0].run(); // 4 路并行
            }));
    }
    // 分页拉取某类历史条目 Id（200/页，满页续拉，防大库漏清）
    void fetchHistoryIds(String filter, String types, int start,
                         java.util.List<String> acc, Runnable done) {
        Api.get("/Users/" + Api.userId + "/Items?Filters=" + filter + "&Recursive=true"
            + "&IncludeItemTypes=" + types + "&StartIndex=" + start + "&Limit=200&Fields=UserData",
            new Api.Cb() {
                public void ok(JSONObject o) {
                    JSONArray items = Ui.arr(o, "Items");
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it != null && !it.optString("Id").isEmpty())
                            acc.add(it.optString("Id"));
                    }
                    int total = o.optInt("TotalRecordCount", -1);
                    if (items.length() == 200
                            && HistoryLogic.hasNextPage(acc.size(), 200, total))
                        fetchHistoryIds(filter, types, start + 200, acc, done);
                    else done.run();
                }
                public void err(String m) {
                    // 拉取失败不假装清完：已收集的照清，最终计数会暴露缺口
                    toast("历史列表拉取失败（" + m + "），按已拉到的清除");
                    done.run();
                }
            });
    }
    void clearLocalHistoryCache() {
        resumeCache = new JSONArray(); resumeDirty = true;
        resumeRenderedSig = ""; resumeRenderedHolder = null;
        detailCache.clear();
    }
    void clearResume(JSONObject item) {
        // 标记已看再取消，服务器会清掉续播位置
        String path = "/Users/" + Api.userId + "/PlayedItems/" + item.optString("Id");
        Api.post(path, new JSONObject(), new Api.Cb() {
            public void ok(JSONObject o) {
                Api.delete(path, new Api.Cb() {
                    public void ok(JSONObject oo) { toast("已移除继续观看进度"); resumeDirty = true; showHome(); }
                    public void err(String m) { toast("操作失败：" + m); }
                });
            }
            public void err(String m) { toast("操作失败：" + m); }
        });
    }
    // 右下图标行：收藏/已看/预告/下载（更多已在行尾），状态真切换
    void addUserButtons(LinearLayout bar, JSONObject item) {
        detailUserBar = bar;
        JSONObject ud = item.optJSONObject("UserData");
        boolean fav = ud != null && ud.optBoolean("IsFavorite");
        boolean played = ud != null && ud.optBoolean("Played");
        Button favB = detailIconButton(fav ? "♥" : "♡", fav ? "取消收藏" : "收藏");
        if (fav) favB.setTextColor(Ui.ACCENT);
        Button playedB = detailIconButton("✓", played ? "标记未看" : "标记已看");
        if (played) playedB.setTextColor(Ui.ACCENT);
        favB.setOnClickListener(v -> toggleFavorite(item, () -> {
            JSONObject u = item.optJSONObject("UserData");
            boolean f = u != null && u.optBoolean("IsFavorite");
            favB.setText(f ? "♥" : "♡");
            favB.setTextColor(f ? Ui.ACCENT : Ui.TEXT);
            favB.setContentDescription(f ? "取消收藏" : "收藏");
        }));
        playedB.setOnClickListener(v -> togglePlayed(item, () -> {
            JSONObject u = item.optJSONObject("UserData");
            boolean pl = u != null && u.optBoolean("Played");
            playedB.setTextColor(pl ? Ui.ACCENT : Ui.TEXT);
            playedB.setContentDescription(pl ? "标记未看" : "标记已看");
        }));
        int ins = Math.max(0, bar.getChildCount() - 1); // 更多图标保持行尾
        bar.addView(favB, ins, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
        bar.addView(playedB, ins + 1, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
        // 预告片：服务器确有 RemoteTrailers/本地预告，或 TMDB（填 Key）确有预告才显示入口
        if (Ui.arr(item, "RemoteTrailers").length() > 0 || item.optInt("LocalTrailerCount", 0) > 0
                || (item.optString("Id").equals(tmdbTrailersFor) && tmdbTrailers.length() > 0)) {
            detailTrailerBtnShown = true;
            Button trB = detailIconButton("🎬", "预告片");
            trB.setOnClickListener(v -> showTrailers(item));
            bar.addView(trB, Math.max(0, bar.getChildCount() - 1),
                Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
        }
        if (!"Series".equals(item.optString("Type")) && !"BoxSet".equals(item.optString("Type"))) {
            JSONObject dlRec = Downloads.statusOf(this, item.optString("Id"));
            String dlState = dlRec == null ? "" : Extras.downloadStateLabel(
                dlRec.optString("status"), dlRec.optLong("done"), dlRec.optLong("total"));
            Button dlB = detailIconButton("⬇", dlState.isEmpty() ? "下载" : "下载：" + dlState);
            dlB.setOnClickListener(v -> {
                if ("已下载".equals(dlState)) { showDownloads(); return; }
                startDownloadChecked(item);
                dlB.setContentDescription("已加入下载");
                toast("已加入下载");
            });
            bar.addView(dlB, Math.max(0, bar.getChildCount() - 1),
                Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
        }
    }

    // ---------- 演员页 ----------
    void showPerson(String personId, String name) {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, name, 28, Ui.TEXT, true));
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        holder.addView(Ui.text(this, "加载作品中…", 16, Ui.SUB, false));
        push(scroll(col));
        GridState st = newGrid(holder, start ->
            "/Users/" + Api.userId + "/Items?PersonIds=" + personId
            + "&Recursive=true&IncludeItemTypes=Movie,Series&StartIndex=" + start
            + "&Limit=" + GRID_PAGE
            + "&Fields=CommunityRating,ProductionYear,UserData&SortBy=ProductionYear,SortName&SortOrder=Descending",
            () -> holder.addView(Ui.text(MainActivity.this, "没有找到作品", 16, Ui.SUB, false)));
        fetchGridPage(holder, st);
    }

    // ---------- 网络测速 ----------
    void runSpeedTest() {
        toast("测速中，约 8 秒…");
        Api.speedTest(new Api.Cb() {
            public void ok(JSONObject o) {
                double mbps = o.optDouble("mbps", 0);
                long[] tiers = {40000000, 20000000, 10000000, 5000000, 2000000};
                String[] labels = {"40 Mbps", "20 Mbps", "10 Mbps", "5 Mbps", "2 Mbps"};
                long rec = 2000000; String recLabel = "2 Mbps";
                for (int i = 0; i < tiers.length; i++)
                    if (mbps * 0.7 * 1e6 >= tiers[i]) { rec = tiers[i]; recLabel = labels[i]; break; }
                final long recF = rec; final String recLabelF = recLabel;
                new AlertDialog.Builder(MainActivity.this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("测速结果")
                    .setMessage(String.format(Locale.US,
                        "到服务器下载速度约 %.1f Mbps（下载 %.1f MB / %.1f 秒）\n\n推荐码率上限：%s（留 30%% 余量）",
                        mbps, o.optLong("bytes") / 1048576.0, o.optDouble("seconds"), recLabel))
                    .setPositiveButton("应用推荐码率", (d, w) -> {
                        prefs.edit().putLong("maxBitrate", recF).apply();
                        toast("码率上限已设为 " + recLabelF);
                        showSettings();
                    })
                    .setNegativeButton("不改", null)
                    .show();
            }
            public void err(String m) { toast("测速失败：" + m); }
        });
    }

    void randomPlay() {
        Api.get("/Users/" + Api.userId + "/Items?Recursive=true&IncludeItemTypes=Movie,Episode"
            + "&SortBy=Random&Limit=20&Fields=UserData", new Api.Cb() {
            public void ok(JSONObject o) {
                JSONArray items = filterHidden(Ui.arr(o, "Items"));
                if (items.length() == 0) { toast("没有可随机播放的内容"); return; }
                JSONObject it = items.optJSONObject(0);
                Api.get("/Users/" + Api.userId + "/Items/" + it.optString("Id"), new Api.Cb() {
                    public void ok(JSONObject full) {
                        JSONObject ud = full.optJSONObject("UserData");
                        play(full, ud == null ? 0 : ud.optLong("PlaybackPositionTicks"), null);
                    }
                    public void err(String m) { toast(m); }
                });
            }
            public void err(String m) { toast(m); }
        });
    }
    void showHistory() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        LinearLayout histHead = Ui.row(this);
        histHead.addView(Ui.text(this, "播放历史（已看）", 28, Ui.TEXT, true));
        View histSp = new View(this); histHead.addView(histSp, Ui.lp(0, 1));
        ((LinearLayout.LayoutParams) histSp.getLayoutParams()).weight = 1;
        Button histClear = Ui.button(this, "清除历史播放记录");
        histClear.setOnClickListener(v -> confirmClearHistory(this::showHistory));
        histHead.addView(histClear);
        col.addView(histHead);
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        holder.addView(Ui.skeletonRow(this, 7));
        push(scroll(col));
        GridState st = newGrid(holder, start ->
            "/Users/" + Api.userId + "/Items?Filters=IsPlayed&Recursive=true&IncludeItemTypes=Movie,Episode"
            + "&SortBy=DatePlayed&SortOrder=Descending&StartIndex=" + start
            + "&Limit=" + GRID_PAGE + "&Fields=CommunityRating,ProductionYear,UserData",
            () -> holder.addView(Ui.text(MainActivity.this, "还没有播放历史", 16, Ui.SUB, false)));
        fetchGridPage(holder, st);
    }
    void showLiveTv() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, "直播 TV", 28, Ui.TEXT, true));
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        holder.addView(Ui.text(this, "加载频道中…", 16, Ui.SUB, false));
        push(scroll(col));
        Api.get("/LiveTv/Channels?UserId=" + Api.userId + "&Limit=1000", new Api.Cb() {
            public void ok(JSONObject o) {
                if (!alive(holder)) return;
                clearHolder(holder);
                JSONArray items = Ui.arr(o, "Items");
                if (items.length() == 0) {
                    holder.addView(Ui.text(MainActivity.this, "服务器没有直播频道（需 Emby Live TV 配置）", 16, Ui.SUB, false));
                    return;
                }
                List<JSONObject> channels = new ArrayList<>();
                for (int i = 0; i < items.length(); i++) channels.add(items.optJSONObject(i));
                int[] win = {0, Math.min(GRID_PAGE, channels.size())}; // [start,end)
                Runnable[] render = new Runnable[1];
                render[0] = () -> {
                    String fid = null;
                    View f = getCurrentFocus();
                    if (isDescendant(holder, f) && f.getTag() instanceof String) fid = (String) f.getTag();
                    clearHolder(holder);
                    if (win[0] > 0) {
                        Button prev = Ui.button(MainActivity.this, "↑ 上一页（第 " + (win[0] + 1) + " 个起）");
                        prev.setOnClickListener(v -> {
                            win[0] = Math.max(0, win[0] - GRID_PAGE);
                            win[1] = Math.min(win[1], win[0] + GRID_MAX);
                            render[0].run();
                            focusBtnByTag(holder, channels.get(win[0]).optString("Id"));
                        });
                        holder.addView(prev, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(MainActivity.this, 12)));
                    }
                    for (int i = win[0]; i < win[1]; i++) {
                        JSONObject ch = channels.get(i);
                        Button b = Ui.button(MainActivity.this,
                            ch.optString("Number") + "  " + ch.optString("Name"));
                        b.setTag(ch.optString("Id"));
                        b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
                        b.setOnClickListener(v -> Api.get("/Users/" + Api.userId + "/Items/" + ch.optString("Id"),
                            new Api.Cb() {
                                public void ok(JSONObject full) { play(full, 0, null); }
                                public void err(String m) { toast(m); }
                            }));
                        holder.addView(b, Ui.lpm(Ui.dp(MainActivity.this, 640), -2, 0, 0, 0, Ui.dp(MainActivity.this, 8)));
                    }
                    if (win[1] < channels.size()) {
                        Button more = Ui.button(MainActivity.this,
                            "加载更多（" + win[1] + "/" + channels.size() + "）");
                        more.setOnClickListener(v -> {
                            String firstNew = channels.get(win[1]).optString("Id");
                            win[1] = Math.min(channels.size(), win[1] + GRID_PAGE);
                            if (win[1] - win[0] > GRID_MAX) win[0] = win[1] - GRID_MAX;
                            render[0].run();
                            focusBtnByTag(holder, firstNew);
                        });
                        holder.addView(more, Ui.lpm(-2, -2, 0, Ui.dp(MainActivity.this, 4), 0, 0));
                    }
                    if (fid != null) focusBtnByTag(holder, fid);
                };
                render[0].run();
            }
            public void err(String m) {
                if (!alive(holder)) return;
                clearHolder(holder);
                holder.addView(Ui.text(MainActivity.this, "直播不可用：" + m + "（服务器可能未开 Live TV）", 16, Ui.SUB, false));
            }
        });
    }
    boolean focusBtnByTag(View root, String tag) {
        if (root == null || tag == null) return false;
        if (tag.equals(root.getTag()) && root.isShown()) return root.requestFocus();
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++)
                if (focusBtnByTag(g.getChildAt(i), tag)) return true;
        }
        return false;
    }
    void pickLocalFile() {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("本地文件")
            .setItems(new String[]{"选择单个视频文件", "浏览文件夹（USB/下载目录）"}, (d, w) -> {
                if (w == 0) {
                    Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    it.setType("video/*");
                    it.addCategory(Intent.CATEGORY_OPENABLE);
                    try { startActivityForResult(it, 42); }
                    catch (Exception e) { toast("没有可用的文件选择器"); }
                } else {
                    Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                    try { startActivityForResult(it, 43); }
                    catch (Exception e) { toast("没有可用的文件选择器"); }
                }
            }).show();
    }
    /** 1.9.30 本地文件夹浏览：DocumentsContract 列子项，文件夹下钻、视频播放。 */
    void showLocalFolder(android.net.Uri treeUri, String docId, String title) {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, title == null || title.isEmpty() ? "本地文件夹" : title, 28, Ui.TEXT, true));
        LinearLayout holder = Ui.col(this);
        col.addView(holder, Ui.lpm(-1, -2, 0, Ui.dp(this, 16), 0, 0));
        View page = scroll(col); page.setTag("localfolder:" + docId);
        push(page);
        new Thread(() -> {
            java.util.List<String[]> entries = new java.util.ArrayList<>(); // name, docId, mime
            try {
                android.net.Uri children = android.provider.DocumentsContract
                    .buildChildDocumentsUriUsingTree(treeUri, docId);
                try (android.database.Cursor cur = getContentResolver().query(children,
                        new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE},
                        null, null, null)) {
                    if (cur != null) while (cur.moveToNext())
                        entries.add(new String[]{cur.getString(1), cur.getString(0), cur.getString(2)});
                }
            } catch (Exception ignored) {}
            entries.sort((a, b) -> {
                boolean da = android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(a[2]);
                boolean db = android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(b[2]);
                if (da != db) return da ? -1 : 1;
                return String.valueOf(a[0]).compareToIgnoreCase(String.valueOf(b[0]));
            });
            Ui.main(() -> {
                if (!alive(holder)) return;
                if (entries.isEmpty()) {
                    holder.addView(Ui.empty(this, "空文件夹", "没有可播放的视频或子文件夹"));
                    return;
                }
                for (String[] e : entries) {
                    boolean dir = android.provider.DocumentsContract.Document.MIME_TYPE_DIR.equals(e[2]);
                    boolean video = e[2] != null && (e[2].startsWith("video/")
                        || e[0] != null && e[0].matches("(?i).*\\.(mkv|mp4|avi|mov|ts|m2ts|webm|flv|wmv|iso)$"));
                    if (!dir && !video) continue;
                    Button b = Ui.button(this, (dir ? "📁 " : "▶ ") + e[0]);
                    b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
                    b.setOnClickListener(v -> {
                        if (dir) showLocalFolder(treeUri, e[1], e[0]);
                        else {
                            android.net.Uri docUri = android.provider.DocumentsContract
                                .buildDocumentUriUsingTree(treeUri, e[1]);
                            Intent it = new Intent(this, PlayerActivity.class);
                            it.putExtra("localUri", docUri.toString());
                            it.putExtra("localName", e[0]);
                            launchPlayer(it, "local", "", null);
                        }
                    });
                    holder.addView(b, Ui.lpm(-1, -2, 0, 0, 0, Ui.dp(this, 8)));
                }
                if (holder.getChildCount() == 0)
                    holder.addView(Ui.empty(this, "没有视频文件", "此文件夹下无可播放格式"));
            });
        }).start();
    }
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PLAYER) { handlePlayerReturn(data); return; }
        if (req == 43 && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                getContentResolver().takePersistableUriPermission(data.getData(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            String docId = android.provider.DocumentsContract.getTreeDocumentId(data.getData());
            showLocalFolder(data.getData(), docId, "本地文件夹");
            return;
        }
        if (req == 42 && res == RESULT_OK && data != null && data.getData() != null) {
            try {
                getContentResolver().takePersistableUriPermission(data.getData(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {}
            Intent it = new Intent(this, PlayerActivity.class);
            it.putExtra("localUri", data.getData().toString());
            it.putExtra("localName", "本地文件");
            launchPlayer(it, "local", "", null);
        }
    }
    void setupChildPin() {
        EditText input = Ui.input(this, "新 PIN（留空清除）", true);
        input.setInputType(android.text.InputType.TYPE_CLASS_NUMBER
            | android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("儿童锁 PIN")
            .setView(input)
            .setPositiveButton("保存", (d, w) -> {
                String v = input.getText().toString().trim();
                prefs.edit().putString("childPin", hashPin(v)).apply();
                pinUnlocked = true;
                toast(v.isEmpty() ? "儿童锁已清除" : "儿童锁已设置，进设置页需输 PIN");
                showSettings();
            })
            .setNegativeButton("取消", null).show();
    }
    java.io.File backupFile() {
        java.io.File dir = getExternalFilesDir(null);
        return dir == null ? null : new java.io.File(dir, "musely-settings.json");
    }
    JSONObject buildBackupJson() throws Exception {
        JSONObject settings = new JSONObject();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (Diagnostics.isSensitiveKey(e.getKey())) continue;
            settings.put(e.getKey(), e.getValue());
        }
        return new JSONObject()
            .put("_muselyBackup", 1)
            .put("appVersion", Diagnostics.versionName(this))
            .put("versionCode", Diagnostics.versionCode(this))
            .put("exportedAt", new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                Locale.US).format(new java.util.Date()))
            .put("settings", settings);
    }
    // 按已知键强制类型恢复：Long 键不收窄、数值钳制、敏感键丢弃、旧扁平/WebDAV 字符串格式兼容
    void applyBackupJson(JSONObject rootO) throws Exception {
        JSONObject o = rootO.has("settings") && rootO.optJSONObject("settings") != null
            ? rootO.optJSONObject("settings") : rootO;
        java.util.Set<String> longKeys = new java.util.HashSet<>(java.util.Arrays.asList(
            "maxBitrate", "subOffsetMs", "watchSeconds", "audioDelayMs"));
        java.util.Set<String> floatKeys = new java.util.HashSet<>(
            java.util.Collections.singletonList("defaultSpeed"));
        java.util.Set<String> boolKeys = new java.util.HashSet<>(java.util.Arrays.asList(
            "autoNext", "resumeOn", "subDefault", "subBg", "audioPassthrough", "frameRateMatch", "rangePrefetch",
            "exitWhenFinished", "subOutline", "bootStart", "screensaver", "sub2On",
            "showResumeRow", "showCarousel", "showFavoritesRow", "showLatestRows", "ffmpegAudio",
            "exoFallbackMpv", "osdInfo", "ignoreCert", "lowPerf", "noAnim",
            "badgeWatched", "badgeEpisodes", "rememberAudioTrack", "rememberSubTrack", "subOff",
            "danmakuOn", "syncAutoComp", "homeBigPoster", "autoUpdate"));
        SharedPreferences.Editor ed = prefs.edit();
        Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (k.startsWith("_") || Diagnostics.isSensitiveKey(k)) continue;
            Object v = o.get(k);
            if (v instanceof JSONArray || v instanceof JSONObject) continue;
            String str = String.valueOf(v);
            try {
                if (longKeys.contains(k)) ed.putLong(k, Long.parseLong(str.trim()));
                else if (floatKeys.contains(k)) ed.putFloat(k, Float.parseFloat(str.trim()));
                else if (boolKeys.contains(k)) ed.putBoolean(k, Boolean.parseBoolean(str.trim()));
                else if (v instanceof Boolean) ed.putBoolean(k, (Boolean) v);
                else if (v instanceof Number) {
                    int iv = ((Number) v).intValue();
                    if (k.equals("gridCols")) iv = Math.max(4, Math.min(7, iv));
                    ed.putInt(k, iv);
                } else {
                    // 字符串里藏着数字/布尔的旧 WebDAV 格式：尝试按已知键类型还原
                    if (str.equals("true") || str.equals("false")) ed.putBoolean(k, Boolean.parseBoolean(str));
                    else ed.putString(k, str);
                }
            } catch (Exception ignored) {}
        }
        ed.apply();
    }
    void backupSettings() {
        try {
            JSONObject o = buildBackupJson();
            java.io.File f = backupFile();
            java.nio.file.Files.write(f.toPath(), o.toString(2).getBytes("UTF-8"));
            toast("已备份到 " + f.getAbsolutePath() + "（不含账号密码，恢复后需重新登录）");
        } catch (Exception e) { toast("备份失败：" + e.getMessage()); }
    }
    void restoreSettings() {
        try {
            java.io.File f = backupFile();
            if (f == null || !f.exists()) {
                // 兼容旧备份文件名：同目录任意 *-settings.json 取最新
                java.io.File dir = getExternalFilesDir(null);
                java.io.File[] cands = dir == null ? null
                    : dir.listFiles((d, n) -> n.endsWith("-settings.json"));
                if (cands != null && cands.length > 0) {
                    java.util.Arrays.sort(cands, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                    f = cands[0];
                }
            }
            if (f == null || !f.exists()) { toast("没有备份文件 musely-settings.json"); return; }
            JSONObject rootO = new JSONObject(new String(java.nio.file.Files.readAllBytes(f.toPath()), "UTF-8"));
            applyBackupJson(rootO);
            toast("设置已恢复，返回首页生效");
        } catch (Exception e) { toast("恢复失败：" + e.getMessage()); }
    }
    // 屏保海报墙：闲置 5 分钟显示海报轮播，任意键退出
    public boolean dispatchKeyEvent(KeyEvent e) {
        lastKeyMs = System.currentTimeMillis();
        if (detailPanelView != null && e.getAction() == KeyEvent.ACTION_DOWN
                && (e.getKeyCode() == KeyEvent.KEYCODE_BACK || e.getKeyCode() == KeyEvent.KEYCODE_MENU)) {
            closeDetailPanel();
            return true;
        }
        if (screensaverView != null) {
            releaseBitmaps(screensaverView); root.removeView(screensaverView);
            screensaverView = null;
            return true;
        }
        // 键盘适配：Esc 返回、/ 搜索、Home 回首页（遥控器方向/确认走系统焦点导航）
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            int k = e.getKeyCode();
            boolean editing = getCurrentFocus() instanceof EditText;
            if (k == KeyEvent.KEYCODE_ESCAPE) {
                dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK));
                dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK));
                return true;
            }
            if (!editing && k == KeyEvent.KEYCODE_SLASH) { showSearch(); return true; }
            if (!editing && k == KeyEvent.KEYCODE_HOME) { showHome(); return true; }
        }
        // tvOS 式边缘回弹：方向键按下后焦点没动（到边）→ 焦点卡轻弹
        View before = getCurrentFocus();
        boolean handled = super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN && before != null
                && getCurrentFocus() == before) {
            int dx = e.getKeyCode() == KeyEvent.KEYCODE_DPAD_LEFT ? -1
                : e.getKeyCode() == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            int dy = e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP ? -1
                : e.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
            if (dx != 0 || dy != 0) Ui.edgeNudge(before, dx, dy, this);
        }
        return handled;
    }
    boolean mainResumed = true;
    protected void onResume() {
        super.onResume(); mainResumed = true; lastKeyMs = System.currentTimeMillis();
        // 从播放器/后台回来：首页在栈顶时刷新继续观看（进度/已看完条目即时更新）
        if (pausedAtMs > 0 && !stack.isEmpty() && "home".equals(stack.peek().getTag()))
            loadResumeRow();
        pausedAtMs = 0;
    }
    protected void onPause() {
        super.onPause(); mainResumed = false; pausedAtMs = System.currentTimeMillis();
        if (screensaverView != null) { releaseBitmaps(screensaverView); root.removeView(screensaverView); screensaverView = null; }
    }
    void startScreensaverWatch() {
        android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
        Runnable check = new Runnable() {
            public void run() {
                if (mainResumed && Settings.screensaver(MainActivity.this) && screensaverView == null
                        && System.currentTimeMillis() - lastKeyMs > 5 * 60 * 1000L
                        && !Api.token.isEmpty()) showScreensaver();
                h.postDelayed(this, 30000);
            }
        };
        h.postDelayed(check, 30000);
    }
    void showScreensaver() {
        FrameLayout ss = new FrameLayout(this);
        ss.setBackgroundColor(0xFF000000);
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setAlpha(0.85f);
        ss.addView(iv, new FrameLayout.LayoutParams(-1, -1));
        TextView tip = Ui.text(this, "Musely · 按任意键返回", 18, Ui.SUB, false);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tp.bottomMargin = Ui.dp(this, Ui.safeY(this) + 12); tp.leftMargin = Ui.dp(this, Ui.safeX(this)); tp.rightMargin = Ui.dp(this, Ui.safeX(this));
        ss.addView(tip, tp);
        screensaverView = ss;
        root.addView(ss);
        Api.get("/Users/" + Api.userId + "/Items?Recursive=true&IncludeItemTypes=Movie,Series"
            + "&SortBy=Random&Limit=12", new Api.Cb() {
            public void ok(JSONObject o) {
                JSONArray items = Ui.arr(o, "Items");
                if (items.length() == 0) return;
                final int[] idx = {0};
                android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                Runnable rot = new Runnable() {
                    public void run() {
                        if (screensaverView == null) return;
                        Img.load(iv, Api.img(items.optJSONObject(idx[0] % items.length()).optString("Id"), "Backdrop", 1280));
                        idx[0]++;
                        h.postDelayed(this, 8000);
                    }
                };
                rot.run();
            }
            public void err(String m) {}
        });
    }


    // ---------- 预告片（服务器 RemoteTrailers / LocalTrailers + TMDB，填 Key 才有） ----------
    void showTrailers(JSONObject item) {
        JSONArray remote = Ui.arr(item, "RemoteTrailers");
        if (item.optInt("LocalTrailerCount", 0) <= 0) { showTrailerDialog(item, new JSONArray(), remote); return; }
        toast("加载本地预告…");
        Api.get("/Users/" + Api.userId + "/Items/" + item.optString("Id") + "/LocalTrailers",
            new Api.Cb() {
                public void ok(JSONObject o) { showTrailerDialog(item, Ui.arr(o, "Items"), remote); }
                public void err(String m) {
                    if (remote.length() > 0) showTrailerDialog(item, new JSONArray(), remote);
                    else toast("本地预告加载失败：" + m);
                }
            });
    }
    void showTrailerDialog(JSONObject item, JSONArray local, JSONArray remote) {
        java.util.List<String> labels = new java.util.ArrayList<>();
        java.util.List<Runnable> actions = new java.util.ArrayList<>();
        for (int i = 0; i < local.length(); i++) {
            JSONObject tr = local.optJSONObject(i);
            if (tr == null || tr.optString("Id").isEmpty()) continue;
            String nm = tr.optString("Name", "预告片");
            labels.add("▶ " + nm + "（" + Extras.trailerSourceLabel("", true) + "）");
            String trId = tr.optString("Id");
            actions.add(() -> Api.get("/Users/" + Api.userId + "/Items/" + trId, new Api.Cb() {
                public void ok(JSONObject full) { play(full, 0, null); } // 本地预告走现有播放器
                public void err(String m) { toast("预告加载失败：" + m); }
            }));
        }
        for (int i = 0; i < remote.length(); i++) {
            JSONObject tr = remote.optJSONObject(i);
            if (tr == null) continue;
            String url = tr.optString("Url");
            String kind = Extras.trailerKind(url);
            if (kind.isEmpty()) continue;
            String nm = tr.optString("Name", "预告片");
            labels.add("▶ " + nm + "（" + Extras.trailerSourceLabel(url, false) + "）");
            actions.add(() -> {
                if (kind.equals("direct")) { // 直链媒体走现有播放器
                    Intent it = new Intent(this, PlayerActivity.class);
                    it.putExtra("localUri", url);
                    it.putExtra("localName", item.optString("Name") + " · " + nm);
                    launchPlayer(it, "trailer", item.optString("Id"), null);
                } else { // YouTube 等网页预告：交系统应用，电视无浏览器/YouTube 时明示
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                    } catch (Exception e) {
                        toast("本机没有可打开该预告链接的应用（" + Extras.trailerSourceLabel(url, false) + "）");
                    }
                }
            });
        }
        if (item.optString("Id").equals(tmdbTrailersFor)) {
            for (int i = 0; i < tmdbTrailers.length(); i++) {
                JSONObject tr = tmdbTrailers.optJSONObject(i);
                if (tr == null || tr.optString("url").isEmpty()) continue;
                String url = tr.optString("url");
                String nm = tr.optString("name", "预告片");
                labels.add("▶ " + nm + "（TMDB · " + tr.optString("site") + "）");
                actions.add(() -> {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)));
                    } catch (Exception e) {
                        toast("本机没有可打开该预告链接的应用（TMDB · " + tr.optString("site") + "）");
                    }
                });
            }
        }
        if (labels.isEmpty()) { toast("没有这部作品的预告片"); return; }
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(item.optString("Name") + " · 预告片")
            .setItems(labels.toArray(new String[0]), (d, w) -> actions.get(w).run())
            .show();
    }

    // ---------- 离线下载 ----------
    // 条目缺 MediaSources（剧集列表/长按菜单）时先取详情再下，确保 STRM 拦截与容器判断真实
    void startDownloadChecked(JSONObject item) {
        if (Ui.arr(item, "MediaSources").length() > 0) { startDownload(item); return; }
        toast("获取下载信息…");
        Api.get("/Users/" + Api.userId + "/Items/" + item.optString("Id"), new Api.Cb() {
            public void ok(JSONObject full) { startDownload(full); }
            public void err(String m) { toast("获取下载信息失败：" + m); }
        });
    }
    void confirmSeasonDownload(JSONArray eps) {
        new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("下载本季")
            .setMessage("将逐集加入离线下载（共 " + eps.length()
                + " 集，已下载/下载中的自动跳过，STRM 远程源跳过）。\n下载在后台进行，进度在「更多 → 离线下载」自动刷新。")
            .setPositiveButton("开始下载", (d, w) -> downloadSeason(eps, 0, 0, 0, 0, 0))
            .setNegativeButton("取消", null)
            .show();
    }
    // 逐集串行取详情再入队：不并行刷服务器；跳过已下载/下载中/STRM 并汇总明示
    void downloadSeason(JSONArray eps, int idx, int queued, int skippedDone, int skippedStrm, int failed) {
        if (idx >= eps.length()) {
            toast(Extras.seasonDownloadSummary(queued, skippedDone, skippedStrm, failed));
            return;
        }
        JSONObject ep = eps.optJSONObject(idx);
        String epId = ep == null ? "" : ep.optString("Id");
        JSONObject rec = epId.isEmpty() ? null : Downloads.statusOf(this, epId);
        if (rec != null && (rec.optString("status").equals("done")
                || !rec.optString("status").startsWith("failed"))) {
            downloadSeason(eps, idx + 1, queued, skippedDone + 1, skippedStrm, failed);
            return;
        }
        Api.get("/Users/" + Api.userId + "/Items/" + epId, new Api.Cb() {
            public void ok(JSONObject full) {
                JSONArray sources = Ui.arr(full, "MediaSources");
                JSONObject src = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
                if (Ui.isStrm(src)) {
                    downloadSeason(eps, idx + 1, queued, skippedDone, skippedStrm + 1, failed);
                } else {
                    startDownloadQuiet(full);
                    downloadSeason(eps, idx + 1, queued + 1, skippedDone, skippedStrm, failed);
                }
            }
            public void err(String m) {
                downloadSeason(eps, idx + 1, queued, skippedDone, skippedStrm, failed + 1);
            }
        });
    }
    void startDownload(JSONObject item) {
        JSONArray sources = Ui.arr(item, "MediaSources");
        JSONObject src = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
        if (Ui.isStrm(src)) { toast("STRM 远程源不支持离线下载（文件在远程服务器上）"); return; }
        String msId = src.optString("Id", item.optString("Id"));
        String ext = src.optString("Container", "mkv").split(",")[0].trim();
        String url = Api.server + "/Videos/" + item.optString("Id") + "/stream?static=true&api_key="
            + Api.token + "&MediaSourceId=" + msId;
        String name = item.optString("Name");
        if (item.optInt("ParentIndexNumber") > 0)
            name = item.optString("SeriesName") + " S" + item.optInt("ParentIndexNumber")
                + "E" + item.optInt("IndexNumber") + " " + name;
        Downloads.start(this, item.optString("Id"), name, url, ext);
        toast("已加入下载（更多 → 离线下载看进度）");
    }
    void startDownloadQuiet(JSONObject item) {
        JSONArray sources = Ui.arr(item, "MediaSources");
        JSONObject src = sources.length() > 0 ? sources.optJSONObject(0) : new JSONObject();
        if (Ui.isStrm(src)) return; // 调用方已计数明示
        String msId = src.optString("Id", item.optString("Id"));
        String ext = src.optString("Container", "mkv").split(",")[0].trim();
        String url = Api.server + "/Videos/" + item.optString("Id") + "/stream?static=true&api_key="
            + Api.token + "&MediaSourceId=" + msId;
        String name = item.optString("Name");
        if (item.optInt("ParentIndexNumber") > 0)
            name = item.optString("SeriesName") + " S" + item.optInt("ParentIndexNumber")
                + "E" + item.optInt("IndexNumber") + " " + name;
        Downloads.start(this, item.optString("Id"), name, url, ext);
    }
    int downloadsGen = 0; // 下载页自动刷新代际：离开页面即失效，不空转
    void showDownloads() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, "离线下载", 28, Ui.TEXT, true));
        TextView storage = Ui.text(this, Downloads.storageText(this), 15, Ui.SUB, false);
        col.addView(storage, Ui.lpm(-2, -2, 0, Ui.dp(this, 8), 0, Ui.dp(this, 16)));
        LinearLayout holder = Ui.col(this);
        col.addView(holder);
        Button refresh = Ui.button(this, "刷新进度");
        refresh.setOnClickListener(v -> renderDownloads(holder, storage));
        col.addView(refresh, Ui.lpm(-2, -2, 0, Ui.dp(this, 14), 0, 0));
        View page = scroll(col);
        page.setTag("downloads");
        push(page);
        renderDownloads(holder, storage);
        // 自动刷新进度/完成状态（2 秒，只更新文本不重建列表、不抢焦点；离开本页自动停）
        final int gen = ++downloadsGen;
        Runnable[] tick = new Runnable[1];
        tick[0] = () -> {
            if (gen != downloadsGen || stack.isEmpty() || stack.peek() != page
                    || !page.isAttachedToWindow()) return;
            renderDownloads(holder, storage);
            col.postDelayed(tick[0], 2000);
        };
        col.postDelayed(tick[0], 2000);
    }
    // 渲染/刷新下载列表；焦点在列表内时只更新已有行文本，避免遥控器焦点被刷新打断
    void renderDownloads(LinearLayout holder, TextView storage) {
        storage.setText(Downloads.storageText(this));
        JSONArray list = Downloads.list(this);
        java.util.Map<String, Button> existing = new java.util.HashMap<>();
        for (int i = 0; i < holder.getChildCount(); i++) {
            View row = holder.getChildAt(i);
            if (row instanceof LinearLayout && row.getTag() instanceof String
                    && ((LinearLayout) row).getChildCount() > 0
                    && ((LinearLayout) row).getChildAt(0) instanceof Button)
                existing.put((String) row.getTag(), (Button) ((LinearLayout) row).getChildAt(0));
        }
        int shownDl = Math.min(list.length(), 200);
        boolean sameSet = existing.size() == shownDl;
        if (sameSet) for (int i = 0; i < shownDl; i++) {
            JSONObject o = list.optJSONObject(i);
            Button b = existing.get(o.optString("id"));
            if (b == null) { sameSet = false; break; }
            // 取消按钮有无须与运行状态一致（下完/失败后要重建行去掉取消按钮）
            View row = (View) b.getParent();
            int wantChildren = !o.optString("status").equals("done")
                && Downloads.isRunning(o.optString("id")) ? 3 : 2;
            if (((LinearLayout) row).getChildCount() != wantChildren) { sameSet = false; break; }
        }
        if (sameSet && list.length() > 0) { // 只更新状态文本，焦点/滚动不动
            for (int i = 0; i < shownDl; i++) {
                JSONObject o = list.optJSONObject(i);
                Button b = existing.get(o.optString("id"));
                if (b != null) b.setText(o.optString("name") + "\n" + downloadStatusText(o));
            }
            return;
        }
        clearHolder(holder);
        if (list.length() == 0)
            holder.addView(Ui.text(this, "还没有下载（详情页点「下载」，剧集季页可整季下载）", 16, Ui.SUB, false));
        for (int i = 0; i < shownDl; i++) {
            JSONObject o = list.optJSONObject(i);
            String id = o.optString("id"), name = o.optString("name"), file = o.optString("file");
            String status = o.optString("status");
            LinearLayout rowL = Ui.row(this);
            rowL.setTag(id);
            Button playB = Ui.button(this, name + "\n" + downloadStatusText(o));
            playB.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            playB.setOnClickListener(v -> {
                JSONObject cur = Downloads.statusOf(this, id);
                String st = cur == null ? status : cur.optString("status");
                java.io.File f = new java.io.File(Downloads.dir(this), file);
                if (st.equals("done") && f.exists()) {
                    Intent it = new Intent(this, PlayerActivity.class);
                    it.putExtra("localUri", android.net.Uri.fromFile(f).toString());
                    it.putExtra("localName", name);
                    launchPlayer(it, "downloads", "", null);
                } else if (!st.startsWith("failed") && Downloads.isRunning(id)) {
                    toast("下载中，进度自动刷新；点「取消」可暂停续传");
                } else {
                    // 续传现拼直连 URL（索引不存含令牌地址，令牌轮换也不失效）
                    String resumeUrl = Api.server + "/Videos/" + id + "/stream?static=true&api_key=" + Api.token;
                    Downloads.start(this, id, name, resumeUrl,
                        file.contains(".") ? file.substring(file.lastIndexOf('.') + 1) : "mkv");
                    toast("继续下载中，进度自动刷新");
                }
            });
            rowL.addView(playB, Ui.lp(Ui.dp(this, 700), -2));
            if (!status.equals("done") && Downloads.isRunning(id)) {
                Button cancel = Ui.button(this, "取消");
                cancel.setOnClickListener(v -> {
                    Downloads.cancel(this, id);
                    toast("已取消，保留已下部分可续传");
                    renderDownloads(holder, storage);
                });
                rowL.addView(cancel, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
            }
            Button del = Ui.button(this, "删除");
            del.setOnClickListener(v -> { Downloads.delete(this, id); renderDownloads(holder, storage); });
            rowL.addView(del, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
            holder.addView(rowL, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 10)));
        }
        if (list.length() > shownDl)
            holder.addView(Ui.text(this, "仅显示前 " + shownDl + " 条（共 " + list.length() + " 条）", 14, Ui.SUB, false));
    }
    String downloadStatusText(JSONObject o) {
        String id = o.optString("id");
        long[] pr = Downloads.PROGRESS.get(id);
        long done = pr != null ? pr[0] : o.optLong("done");
        long total = pr != null ? pr[1] : o.optLong("total");
        String status = o.optString("status");
        if (pr != null && pr[2] == 0) status = "downloading";
        if (pr != null && pr[2] == 1) status = "done";
        return status.equals("done") ? "已完成 " + Downloads.fmtSize(done)
            : status.startsWith("failed") ? "已暂停/失败（点此断点续传） " + Downloads.fmtSize(done)
                + (total > 0 ? " / " + Downloads.fmtSize(total) : "")
            : "下载中 " + Downloads.fmtSize(done) + (total > 0 ? " / " + Downloads.fmtSize(total)
                + "（" + (done * 100 / total) + "%）" : "");
    }

    // ---------- IPTV ----------
    static List<String[]> iptvCache = null; // name,url,group,logo,tvgId（静态缓存防 Intent 超限）
    static Map<String, String> iptvEpgNow = new HashMap<>(), iptvEpgNext = new HashMap<>();
    JSONArray iptvPlaylists() {
        try { return new JSONArray(prefs.getString("iptvPlaylists", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }
    void showIptv() {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, "IPTV", 28, Ui.TEXT, true));
        LinearLayout holder = Ui.col(this);
        Button add = Ui.button(this, "＋ 添加 M3U 播放列表");
        add.setOnClickListener(v -> {
            LinearLayout form = Ui.col(this);
            EditText nm = Ui.input(this, "名称（可选）", false);
            EditText url = Ui.input(this, "M3U 地址 https://…/playlist.m3u", false);
            form.addView(nm); form.addView(url, Ui.lpm(-1, -2, 0, Ui.dp(this, 12), 0, 0));
            new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("添加 IPTV 播放列表").setView(form)
                .setPositiveButton("添加", (d, w) -> {
                    String u = url.getText().toString().trim();
                    if (u.isEmpty()) { toast("地址不能为空"); return; }
                    try {
                        JSONArray a = iptvPlaylists();
                        a.put(new JSONObject().put("name",
                            nm.getText().toString().trim().isEmpty() ? "IPTV " + (a.length() + 1)
                                : nm.getText().toString().trim()).put("url", u));
                        prefs.edit().putString("iptvPlaylists", a.toString()).apply();
                    } catch (Exception ignored) {}
                    showIptv();
                }).setNegativeButton("取消", null).show();
        });
        col.addView(add, Ui.lpm(-2, -2, 0, Ui.dp(this, 16), 0, Ui.dp(this, 16)));
        col.addView(holder);
        JSONArray pls = iptvPlaylists();
        if (pls.length() == 0)
            holder.addView(Ui.text(this, "还没有播放列表，点上方添加 M3U 地址", 16, Ui.SUB, false));
        for (int i = 0; i < pls.length(); i++) {
            JSONObject pl = pls.optJSONObject(i);
            LinearLayout rowL = Ui.row(this);
            Button open = Ui.button(this, pl.optString("name"));
            open.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
            open.setOnClickListener(v -> loadIptv(pl.optString("name"), pl.optString("url")));
            rowL.addView(open, Ui.lp(Ui.dp(this, 640), -2));
            Button del = Ui.button(this, "删除");
            int idx = i;
            del.setOnClickListener(v -> {
                JSONArray a = iptvPlaylists(); JSONArray out = new JSONArray();
                for (int k = 0; k < a.length(); k++) if (k != idx) out.put(a.optJSONObject(k));
                prefs.edit().putString("iptvPlaylists", out.toString()).apply();
                showIptv();
            });
            rowL.addView(del, Ui.lpm(-2, -2, Ui.dp(this, 12), 0, 0, 0));
            holder.addView(rowL, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 10)));
        }
        View page = scroll(col); page.setTag("iptv");
        push(page);
    }
    void loadIptv(String plName, String url) {
        toast("加载频道中…");
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn = Api.openConn(url);
                conn.setConnectTimeout(15000); conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", Api.UA);
                if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300)
                    throw new Exception("HTTP " + conn.getResponseCode());
                String txt;
                try (java.io.InputStream in = conn.getInputStream()) {
                    java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[16384]; int n;
                    while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                    txt = b.toString("UTF-8");
                }
                List<String[]> channels = new ArrayList<>(); // name,url,group,logo,tvgId
                String name = "", group = "", logo = "", tvgId = "", epgUrl = "";
                for (String line : txt.split("\n")) {
                    line = line.trim();
                    if (line.startsWith("#EXTM3U")) {
                        epgUrl = attr(line, "x-tvg-url");
                        if (epgUrl.isEmpty()) epgUrl = attr(line, "url-tvg");
                    } else if (line.startsWith("#EXTINF")) {
                        int comma = line.lastIndexOf(',');
                        name = comma >= 0 ? line.substring(comma + 1).trim() : "频道";
                        group = attr(line, "group-title"); logo = attr(line, "tvg-logo");
                        tvgId = attr(line, "tvg-id");
                    } else if (!line.isEmpty() && !line.startsWith("#")) {
                        String chUrl = line;
                        try { chUrl = new java.net.URL(new java.net.URL(url), line).toString(); }
                        catch (Exception ignored) {}
                        channels.add(new String[]{name.isEmpty() ? "频道" : name, chUrl, group, logo, tvgId});
                        name = ""; group = ""; logo = ""; tvgId = "";
                    }
                }
                final String fEpg = epgUrl;
                Ui.main(() -> {
                    showIptvChannels(plName, channels);
                    if (!fEpg.isEmpty()) loadEpg(fEpg, plName, channels);
                });
            } catch (Exception e) {
                Ui.main(() -> toast("加载失败：" + e.getMessage()));
            }
        }).start();
    }
    static String attr(String line, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(key + "=\"([^\"]*)\"").matcher(line);
        return m.find() ? m.group(1) : "";
    }
    // XMLTV EPG：解析当前/下一节目，频道列表显示；失败静默不影响看台
    void loadEpg(String epgUrl, String plName, List<String[]> channels) {
        new Thread(() -> {
            try {
                java.net.HttpURLConnection conn = Api.openConn(epgUrl);
                conn.setConnectTimeout(15000); conn.setReadTimeout(30000);
                conn.setRequestProperty("User-Agent", Api.UA);
                if (conn.getResponseCode() < 200 || conn.getResponseCode() >= 300) return;
                java.io.InputStream in = conn.getInputStream();
                if (epgUrl.toLowerCase(Locale.US).endsWith(".gz"))
                    in = new java.util.zip.GZIPInputStream(in);
                org.xmlpull.v1.XmlPullParser parser = android.util.Xml.newPullParser();
                parser.setInput(in, "UTF-8");
                long now = System.currentTimeMillis();
                Map<String, String> nowMap = new HashMap<>(), nextMap = new HashMap<>();
                String channel = null, start = null, stop = null, title = null;
                int event;
                while ((event = parser.next()) != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                    if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                        String tag = parser.getName();
                        if (tag.equals("programme")) {
                            channel = parser.getAttributeValue(null, "channel");
                            start = parser.getAttributeValue(null, "start");
                            stop = parser.getAttributeValue(null, "stop");
                            title = null;
                        } else if (tag.equals("title") && channel != null) {
                            title = parser.nextText();
                        }
                    } else if (event == org.xmlpull.v1.XmlPullParser.END_TAG
                            && parser.getName().equals("programme")
                            && channel != null && title != null) {
                        long st = parseXmltvTime(start), en = parseXmltvTime(stop);
                        String label = new java.text.SimpleDateFormat("HH:mm", Locale.US)
                            .format(new java.util.Date(st)) + " " + title;
                        if (st <= now && now < en) nowMap.put(channel, label);
                        else if (st > now && !nextMap.containsKey(channel)) nextMap.put(channel, label);
                        channel = null;
                    }
                }
                in.close();
                Ui.main(() -> {
                    iptvEpgNow = nowMap; iptvEpgNext = nextMap;
                    if (!stack.isEmpty() && "iptvChannels".equals(stack.peek().getTag())) {
                        toast("EPG 节目单已加载（" + nowMap.size() + " 个频道有当前节目）");
                        showIptvChannels(plName, channels); // 同 tag 替换栈顶，不叠页
                    }
                });
            } catch (Exception ignored) {}
        }).start();
    }
    static long parseXmltvTime(String t) {
        if (t == null) return 0;
        try {
            String digits = t.replaceAll("[^0-9]", "");
            if (digits.length() < 14) return 0;
            java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("yyyyMMddHHmmss", Locale.US);
            long base = f.parse(digits.substring(0, 14)).getTime();
            // 时区偏移 +0800 形式
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([+-])(\\d{2})(\\d{2})\\s*$").matcher(t.trim());
            if (m.find()) {
                long off = (Long.parseLong(m.group(2)) * 60 + Long.parseLong(m.group(3))) * 60000L;
                long localOff = java.util.TimeZone.getDefault().getOffset(base);
                base += localOff - ("+".equals(m.group(1)) ? off : -off);
            }
            return base;
        } catch (Exception e) { return 0; }
    }
    void showIptvChannels(String plName, List<String[]> channels) {
        LinearLayout col = Ui.col(this);
        col.setPadding(Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Ui.safeY(this)), Ui.dp(this, Ui.safeX(this)), Ui.dp(this, Math.max(40, Ui.safeY(this))));
        col.addView(Ui.text(this, plName + "（" + channels.size() + " 个频道）", 28, Ui.TEXT, true));
        LinearLayout top = Ui.row(this);
        EditText q = Ui.input(this, "搜索频道", false);
        Button go = Ui.button(this, "搜索");
        Button favOnly = Ui.button(this, "只看收藏");
        final boolean[] favMode = {false};
        top.addView(q, Ui.lpm(Ui.dp(this, 420), -2, 0, 0, Ui.dp(this, 12), 0));
        top.addView(go, Ui.lpm(-2, -2, 0, 0, Ui.dp(this, 12), 0));
        top.addView(favOnly);
        col.addView(top, Ui.lpm(-2, -2, 0, Ui.dp(this, 16), 0, Ui.dp(this, 16)));
        LinearLayout holder = Ui.col(this);
        col.addView(holder);
        Set<String> favs = new HashSet<>(prefs.getStringSet("iptvFavs", new HashSet<>()));
        // 搜索键预计算一次（名+组小写），渲染/过滤不再逐频道 toLowerCase
        List<String> searchKeys = new ArrayList<>(channels.size());
        for (String[] ch : channels)
            searchKeys.add((ch[0] + "\n" + ch[2]).toLowerCase(Locale.US));
        final int IPTV_PAGE = 80, IPTV_MAX = 160;
        // visible 存原始下标：播放索引准确（旧 indexOf 对重复频道取错位且 O(n^2)）
        List<Integer> visible = new ArrayList<>();
        int[] win = {0, 0}; // [start,end) 于 visible 内
        Runnable[] renderRef = new Runnable[1];
        Runnable refilter = () -> {
            visible.clear();
            String kw = q.getText().toString().trim().toLowerCase(Locale.US);
            for (int i = 0; i < channels.size(); i++) {
                if (favMode[0] && !favs.contains(channels.get(i)[1])) continue;
                if (!kw.isEmpty() && !searchKeys.get(i).contains(kw)) continue;
                visible.add(i);
            }
            win[0] = 0;
            win[1] = Math.min(IPTV_PAGE, visible.size());
        };
        Runnable render = () -> {
            // 焦点频道按原始下标恢复（收藏切换重渲染不丢焦点/窗口位置）
            Integer focusIdx = null;
            View f = getCurrentFocus();
            if (isDescendant(holder, f) && f.getTag() instanceof Integer)
                focusIdx = (Integer) f.getTag();
            clearHolder(holder);
            if (visible.isEmpty()) {
                holder.addView(Ui.text(this, "没有匹配的频道", 16, Ui.SUB, false));
                return;
            }
            if (win[0] > 0) {
                Button prev = Ui.button(this, "↑ 上一页（第 " + (win[0] + 1) + " 个起）");
                prev.setOnClickListener(v -> {
                    win[0] = Math.max(0, win[0] - IPTV_PAGE);
                    win[1] = Math.min(win[1], win[0] + IPTV_MAX);
                    renderRef[0].run();
                    focusBtnByTag(holder, visible.get(win[0]));
                });
                holder.addView(prev, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 12)));
            }
            String lastGroup = null;
            for (int vi = win[0]; vi < win[1]; vi++) {
                int idx = visible.get(vi);
                String[] ch = channels.get(idx);
                if (!ch[2].isEmpty() && !ch[2].equals(lastGroup)) {
                    lastGroup = ch[2];
                    holder.addView(Ui.text(this, lastGroup, 19, Ui.ACCENT, true),
                        Ui.lpm(-2, -2, 0, Ui.dp(this, 18), 0, Ui.dp(this, 8)));
                }
                LinearLayout rowL = Ui.row(this);
                if (!ch[3].isEmpty()) {
                    ImageView iv = new ImageView(this);
                    iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                    Img.load(iv, ch[3]);
                    rowL.addView(iv, Ui.lpm(Ui.dp(this, 72), Ui.dp(this, 44), 0, 0, Ui.dp(this, 14), 0));
                }
                String epgNow = ch.length > 4 ? iptvEpgNow.get(ch[4]) : null;
                String epgNext = ch.length > 4 ? iptvEpgNext.get(ch[4]) : null;
                Button b = Ui.button(this, ch[0] + (favs.contains(ch[1]) ? "  ♥" : "")
                    + (epgNow != null ? "\n▶ " + epgNow : "")
                    + (epgNext != null ? "\n下一 " + epgNext : ""));
                b.setTag(idx);
                b.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
                b.setOnClickListener(v -> playIptv(channels, idx));
                b.setOnLongClickListener(v -> {
                    Set<String> nf = new HashSet<>(prefs.getStringSet("iptvFavs", new HashSet<>()));
                    if (nf.contains(ch[1])) nf.remove(ch[1]); else nf.add(ch[1]);
                    prefs.edit().putStringSet("iptvFavs", nf).apply();
                    favs.clear(); favs.addAll(nf);
                    toast(nf.contains(ch[1]) ? "已收藏频道 ♥" : "已取消收藏");
                    if (favMode[0]) { // 只看收藏时取消收藏需重过滤，窗口钳制不越界
                        int keepStart = win[0];
                        refilter.run();
                        win[0] = Math.min(keepStart, Math.max(0, visible.size() - IPTV_PAGE));
                        win[1] = Math.min(visible.size(), win[0] + IPTV_MAX);
                    }
                    if (renderRef[0] != null) renderRef[0].run();
                    return true;
                });
                rowL.addView(b, Ui.lp(Ui.dp(this, 640), -2));
                holder.addView(rowL, Ui.lpm(-2, -2, 0, 0, 0, Ui.dp(this, 8)));
            }
            if (win[1] < visible.size()) {
                Button more = Ui.button(this,
                    "加载更多（" + win[1] + "/" + visible.size() + "）");
                more.setOnClickListener(v -> {
                    int firstNew = visible.get(win[1]);
                    win[1] = Math.min(visible.size(), win[1] + IPTV_PAGE);
                    if (win[1] - win[0] > IPTV_MAX) win[0] = win[1] - IPTV_MAX;
                    renderRef[0].run();
                    focusBtnByTag(holder, firstNew);
                });
                holder.addView(more, Ui.lpm(-2, -2, 0, Ui.dp(this, 8), 0, 0));
            }
            if (focusIdx != null && !focusBtnByTag(holder, focusIdx)
                    && win[1] > win[0]) focusBtnByTag(holder, visible.get(win[0]));
        };
        renderRef[0] = render;
        go.setOnClickListener(v -> { refilter.run(); render.run(); });
        favOnly.setOnClickListener(v -> {
            favMode[0] = !favMode[0];
            favOnly.setText(favMode[0] ? "看全部" : "只看收藏");
            refilter.run();
            render.run();
        });
        refilter.run();
        render.run();
        View page = scroll(col); page.setTag("iptvChannels");
        push(page);
    }
    boolean focusBtnByTag(View root, Integer tag) {
        if (root == null || tag == null) return false;
        if (tag.equals(root.getTag()) && root.isShown()) return root.requestFocus();
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++)
                if (focusBtnByTag(g.getChildAt(i), tag)) return true;
        }
        return false;
    }
    void playIptv(List<String[]> channels, int idx) {
        iptvCache = channels; // 静态缓存，Intent 只传索引，防万级频道超 Binder 上限
        Intent it = new Intent(this, PlayerActivity.class);
        it.putExtra("iptvIndex", idx);
        it.putExtra("iptvFromCache", true);
        launchPlayer(it, "iptv", "", null);
    }

    void play(JSONObject item, long startTicks, List<String> queue) {
        if (!Settings.resume(this)) startTicks = 0;
        Intent it = new Intent(this, PlayerActivity.class);
        it.putExtra("item", item.toString());
        it.putExtra("startTicks", startTicks);
        if (item.optString("Id").equals(detailItemId)) {
            it.putExtra("audioStreamIndex", detailAudioIdx);
            it.putExtra("subStreamIndex", detailSubIdx);
        }
        if (queue != null) it.putStringArrayListExtra("queue", new ArrayList<>(queue));
        String tag = topTag();
        String type = item.optString("Type");
        String source, returnDetailId = "";
        if (type.equals("TvChannel")) source = "live"; // 直播频道退出回频道列表
        else if (type.equals("Trailer")) { source = "trailer"; returnDetailId = detailItemId; }
        else if (tag.startsWith("detail:")) { source = "detail"; returnDetailId = tag.substring(7); }
        else if (tag.equals("home")) source = "home"; // 继续观看/Hero 直播，退出开对应详情
        else source = "page";
        launchPlayer(it, source, returnDetailId, item);
    }
}
