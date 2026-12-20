package com.emily.musely;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 清除历史播放记录的纯逻辑（可单测）：合并继续观看/已看条目并定清除动作。 */
public final class HistoryLogic {
    private HistoryLogic() {}

    public static final int ACTION_UNPLAY = 1;        // 已看：DELETE PlayedItems 标记未看（同时清进度）
    public static final int ACTION_RESET_RESUME = 2;  // 续播未看完：POST 标记已看再 DELETE，服务器清续播位置

    /** 合并两类条目：id -> 是否已看。同 id 出现多次，已看优先（DELETE 一次即可）。空 id 跳过，保序。 */
    public static LinkedHashMap<String, Boolean> merge(List<String> resumableIds,
                                                       List<String> playedIds) {
        LinkedHashMap<String, Boolean> out = new LinkedHashMap<>();
        if (resumableIds != null) for (String id : resumableIds)
            if (id != null && !id.isEmpty()) out.put(id, Boolean.FALSE);
        if (playedIds != null) for (String id : playedIds)
            if (id != null && !id.isEmpty()) out.put(id, Boolean.TRUE);
        return out;
    }

    public static int actionFor(boolean played) {
        return played ? ACTION_UNPLAY : ACTION_RESET_RESUME;
    }

    /** 分页是否还有下一页：本页满页且未达总数（总数未知 -1 时满页继续）。 */
    public static boolean hasNextPage(int fetchedSoFar, int pageSize, int total) {
        if (pageSize <= 0) return false;
        if (total >= 0) return fetchedSoFar < total;
        return true; // 调用方以本页条数 < Limit 停
    }

    public static List<String> idsOf(Map<String, Boolean> merged) {
        return new ArrayList<>(merged.keySet());
    }
}
