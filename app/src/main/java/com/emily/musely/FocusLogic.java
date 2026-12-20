package com.emily.musely;

/**
 * 确定性焦点顺序纯逻辑（1.9.34，可单测真编译运行）。
 * 此前网格/横排行全靠系统几何寻焦：卡片放大动画、横滚偏移、末行不满、
 * 追加页行列错位时焦点乱跳/跳行/串组。改由下标算术决定目标：
 * 网格左右逐格（行首尾停住不绕行）、上下逐行（末行不满落到末卡），
 * 横排行左右逐卡（边缘停住不串到其他分组）。
 * 返回值：>=0 目标下标；STAY 原地停住；ESCAPE_UP/ESCAPE_DOWN 交给
 * 上方标签行/下方加载按钮（调用方接线），不做几何猜测。
 */
public final class FocusLogic {
    private FocusLogic() {}

    public static final int LEFT = 0, RIGHT = 1, UP = 2, DOWN = 3;
    public static final int STAY = -1, ESCAPE_UP = -2, ESCAPE_DOWN = -3;

    /** 网格内一步。index 为窗口内下标（0 起），count 窗口卡数，cols 列数。 */
    public static int gridNext(int index, int count, int cols, int dir) {
        if (count <= 0 || cols <= 0 || index < 0 || index >= count) return STAY;
        int col = index % cols;
        switch (dir) {
            case LEFT:  return col > 0 ? index - 1 : STAY;
            case RIGHT: return col < cols - 1 && index + 1 < count ? index + 1 : STAY;
            case UP:    return index - cols >= 0 ? index - cols : ESCAPE_UP;
            case DOWN: {
                int lastRowStart = (count - 1) / cols * cols;
                if (index >= lastRowStart) return ESCAPE_DOWN;
                return Math.min(index + cols, count - 1); // 末行不满落末卡，不跳空
            }
            default: return STAY;
        }
    }

    /** 横排行（收藏分组/首页行）左右一步，边缘停住不串组。 */
    public static int rowNext(int index, int count, int dir) {
        if (count <= 0 || index < 0 || index >= count) return STAY;
        if (dir == LEFT) return index > 0 ? index - 1 : STAY;
        if (dir == RIGHT) return index + 1 < count ? index + 1 : STAY;
        return STAY;
    }

    /** 标签/胶囊行左右一步，边缘交回调用方（相邻分组），不绕行。 */
    public static int tabNext(int index, int count, int dir) {
        if (count <= 0 || index < 0 || index >= count) return STAY;
        if (dir == LEFT) return index > 0 ? index - 1 : ESCAPE_UP;
        if (dir == RIGHT) return index + 1 < count ? index + 1 : ESCAPE_DOWN;
        return STAY;
    }

    // ---- 1.9.35 首页导航/行间焦点 ----
    /** 顶栏导航视觉状态唯一：焦点优先于选中，同一时刻只出一种胶囊。
     *  0=普通（无底） 1=当前页选中（深灰胶囊） 2=焦点（白底黑字）。 */
    public static int navState(boolean selected, boolean focused) {
        if (focused) return 2;
        return selected ? 1 : 0;
    }

    /** 首页行间上下落点：同列优先，目标行更短落末卡，目标行空返回 STAY。 */
    public static int rowVertical(int index, int targetCount) {
        if (targetCount <= 0 || index < 0) return STAY;
        return Math.min(index, targetCount - 1);
    }

    // ---- 1.9.36 行/页锚定滚动（电视实拍：整行跳动、焦点环看不出）----
    /** 横排行锚点（px）：焦点卡锚定左起第二位（首卡+间距处），
     *  视口太窄时收锚点保证焦点卡完整可见并露下一张边。 */
    public static int rowAnchor(int cardWidth, int gap, int viewportWidth) {
        if (cardWidth <= 0 || viewportWidth <= 0) return 0;
        int want = cardWidth + Math.max(0, gap);
        int cap = viewportWidth - cardWidth - Math.max(0, gap) / 2;
        return Math.max(0, Math.min(want, cap));
    }

    /** 横排行目标 scrollX：焦点卡左缘对齐锚点，钳制在可滚范围；
     *  内容不满一屏恒 0（不无谓滚动）；焦点卡比视口还宽时左缘对齐。 */
    public static int rowScrollTarget(int cardLeft, int cardWidth,
            int viewportWidth, int contentWidth, int anchor) {
        int max = Math.max(0, contentWidth - viewportWidth);
        if (max == 0 || cardLeft < 0) return 0;
        int want = cardLeft - Math.max(0, anchor);
        // 焦点卡右缘必须完整可见（锚点过大/卡过宽时右对齐兜底）
        if (want + viewportWidth < cardLeft + cardWidth)
            want = cardLeft + cardWidth - viewportWidth;
        return Math.max(0, Math.min(want, max));
    }

    /** 纵向页锚点（px）：焦点行顶缘锚定视口上方约 30% 处，
     *  栏目题（行上方约 40dp）随行完整可见；小屏按比例收。 */
    public static int pageAnchor(int viewportHeight, int maxAnchorPx) {
        if (viewportHeight <= 0) return 0;
        return Math.max(0, Math.min(maxAnchorPx, viewportHeight * 3 / 10));
    }

    /** 纵向页目标 scrollY：焦点顶缘对齐锚点，钳制可滚范围；
     *  顶栏/首行（顶缘在锚点上方）恒回 0 不跳；焦点底缘必须完整可见。 */
    public static int pageScrollTarget(int childTop, int childHeight,
            int viewportHeight, int contentHeight, int anchor) {
        int max = Math.max(0, contentHeight - viewportHeight);
        if (max == 0 || childTop < 0) return 0;
        int want = childTop - Math.max(0, anchor);
        if (want + viewportHeight < childTop + childHeight)
            want = childTop + childHeight - viewportHeight;
        return Math.max(0, Math.min(want, max));
    }

    /** 锚定滚动动画时长：随距离增长但封顶，长按连发逐卡重定向不排队飞行。 */
    public static int scrollAnimMs(int deltaPx, float density) {
        int dp = density > 0 ? (int) (Math.abs(deltaPx) / density) : Math.abs(deltaPx);
        return Math.max(130, Math.min(260, 130 + dp / 3));
    }

    // ---- 1.9.35 播放 OSD 焦点区 ----
    public static final int OSD_ICONS = 0, OSD_PAUSE = 1, OSD_PROGRESS = 2, OSD_EPSTRIP = 3;
    /** OSD 上下逐级：图标行→中央暂停→进度条→选集条；向上逐级回图标行，顶层停住。 */
    public static int osdZoneNext(int zone, int dir) {
        if (dir == DOWN) return zone < OSD_EPSTRIP ? zone + 1 : OSD_EPSTRIP;
        if (dir == UP) return zone > OSD_ICONS ? zone - 1 : OSD_ICONS;
        return zone;
    }

    // ---- 1.9.37 电视安全区（overscan）/详情布局/OSD 目标区 ----
    /** 横向安全边距 dp：屏宽 4%，钳制 40–80（960dp→40，1280→51，1920→77）。 */
    public static int safePadX(int screenWDp) {
        return Math.max(40, Math.min(80, Math.round(screenWDp * 0.04f)));
    }
    /** 纵向安全边距 dp：屏高 4%，钳制 28–52（540dp→28，1080→43）。 */
    public static int safePadY(int screenHDp) {
        return Math.max(28, Math.min(52, Math.round(screenHDp * 0.04f)));
    }
    /** 详情居中海报高 dp：顶在安全区、海报底与右下操作区顶至少留 16dp，
     *  此前固定 58% 屏高在 540dp 屏上压住图标行（电视实拍）。
     *  actionsH 为图标行+播放胶囊+pills 的估高。 */
    public static int detailPosterHeightDp(int screenHDp, int actionsH, int safeY) {
        int avail = screenHDp - safeY - Math.max(0, actionsH) - 16;
        int want = Math.round(screenHDp * 0.52f);
        return Math.max(160, Math.min(want, avail));
    }
    /** OSD 上下键目标区：焦点不在 OSD（zone<0）先落中央暂停，
     *  否则逐级 图标→暂停→进度→选集，向上逐级回、顶层停住。
     *  dispatch 只认此结果，不再几何寻焦（1.9.37 遥控不到进度条回归锁）。 */
    public static int osdKeyTarget(int zone, int dir) {
        if (zone < 0) return OSD_PAUSE;
        return osdZoneNext(zone, dir);
    }

    /** 继续观看去重：同剧多集只留第一条（最近播放），电影按自身 Id。
     *  keys 与条目一一对应（SeriesId 优先、否则 Id），返回每条是否保留。 */
    public static boolean[] dedupKeepFirst(String[] keys) {
        boolean[] keep = new boolean[keys == null ? 0 : keys.length];
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < keep.length; i++) {
            String k = keys[i] == null ? "" : keys[i];
            keep[i] = k.isEmpty() || seen.add(k);
        }
        return keep;
    }

    // ---- 1.9.38 继续观看稳定性（电视实拍：首页一下来内容就变）----
    /** 稳定合并顺序：新条目（不在旧列表）按服务器序排前面，
     *  旧条目仍在的保持旧相对顺序不换位，已消失的剔除。
     *  服务器 DatePlayed 序抖动/同刻并列不再让已展示卡片换位。 */
    public static String[] stableResumeOrder(String[] prevIds, String[] newIds) {
        java.util.LinkedHashSet<String> prev = new java.util.LinkedHashSet<>();
        if (prevIds != null) for (String id : prevIds)
            if (id != null && !id.isEmpty()) prev.add(id);
        java.util.LinkedHashSet<String> cur = new java.util.LinkedHashSet<>();
        if (newIds != null) for (String id : newIds)
            if (id != null && !id.isEmpty()) cur.add(id);
        java.util.List<String> out = new java.util.ArrayList<>();
        for (String id : cur) if (!prev.contains(id)) out.add(id); // 新条目在前
        for (String id : prev) if (cur.contains(id)) out.add(id);  // 旧条目保序
        return out.toArray(new String[0]);
    }

    public static final int RESUME_SKIP = 0, RESUME_RENDER = 1, RESUME_DEFER = 2;
    /** 继续观看刷新决策：签名没变绝不重建（图片不重载不闪）；
     *  脏（播放返回/切服务器/显式刷新）或尚未渲染才立即渲染；
     *  否则只更新缓存、当前展示不动，下次进首页再用新数据。
     *  焦点移动本身永不触发刷新（调用方不因焦点调 load）。 */
    public static int resumeRenderDecision(boolean hasRendered,
            boolean sigChanged, boolean dirty) {
        if (!sigChanged && hasRendered) return RESUME_SKIP;
        if (dirty || !hasRendered) return RESUME_RENDER;
        return RESUME_DEFER;
    }
}
