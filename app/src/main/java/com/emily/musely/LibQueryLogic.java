package com.emily.musely;

/**
 * 库内分类（全部/电影/剧集）多策略查询的纯逻辑（1.9.31）。
 *
 * 背景：儿童库选「电影」反复为空。旧版只有一条查询
 * ParentId+Recursive+IncludeItemTypes=Movie，以下任一情况都会漏查：
 *  - 混合内容库里电影被服务器索引为 Type=Video（非 Movie）；
 *  - ParentId 是用户视图（UserView）ID 而非真实文件夹，Recursive 不下钻；
 *  - 电影在嵌套子文件夹里，改版 Emby 的 Recursive 语义不一致；
 *  - CollectionType=tvshows 但库里实际混有电影。
 * 因此分类查询改四策略回退，任一命中即展示，全部真查服务器：
 *  A ParentId+Recursive+IncludeItemTypes=分类类型
 *  B AncestorIds=库ID+IncludeItemTypes=分类类型(+Video)
 *  C ParentId+Recursive 不限类型分页拉取，本地按 Type/MediaType 分类
 *  D 枚举子文件夹逐个 Recursive 查分类类型
 * 空结果时输出构成+各策略结果诊断，不再武断断言库类型。
 */
public final class LibQueryLogic {
    private LibQueryLogic() {}

    public static final int STAGE_A = 0, STAGE_B = 1, STAGE_C = 2, STAGE_D = 3;

    /** 分类对应的服务器 IncludeItemTypes（策略 A 严格、B 放宽含 Video）。 */
    public static String includeTypes(String category, int stage) {
        if ("Movie".equals(category)) return stage >= STAGE_B ? "Movie,Video" : "Movie";
        if ("Series".equals(category)) return "Series";
        return "Movie,Series,Video";
    }

    /**
     * 本地分类判定（策略 C 与地区筛选共用）。
     * 电影 = Type Movie，或 Type Video 且 MediaType 为 Video/空（混合库电影常被索引为 Video）；
     * 文件夹本身不算电影/剧集（IsFolder 或 Type Folder/BoxSet/CollectionFolder）。
     */
    public static boolean matchesCategory(String type, String mediaType, boolean isFolder,
                                          String category) {
        if (type == null) type = "";
        if (mediaType == null) mediaType = "";
        if (isFolder || type.equals("Folder") || type.equals("BoxSet")
                || type.equals("CollectionFolder") || type.equals("UserView")) return false;
        if ("Movie".equals(category))
            return type.equals("Movie")
                || (type.equals("Video") && (mediaType.isEmpty() || mediaType.equals("Video")));
        if ("Series".equals(category)) return type.equals("Series");
        return type.equals("Movie") || type.equals("Series") || type.equals("Video");
    }

    /** 类型构成计数下标：电影/剧集/单集/视频/文件夹/其他。 */
    public static final int C_MOVIE = 0, C_SERIES = 1, C_EPISODE = 2,
            C_VIDEO = 3, C_FOLDER = 4, C_OTHER = 5;

    public static int bucketOf(String type, boolean isFolder) {
        if (type == null) type = "";
        if (isFolder || type.equals("Folder") || type.equals("BoxSet")
                || type.equals("CollectionFolder") || type.equals("UserView")) return C_FOLDER;
        switch (type) {
            case "Movie": return C_MOVIE;
            case "Series": return C_SERIES;
            case "Episode": return C_EPISODE;
            case "Video": return C_VIDEO;
            default: return C_OTHER;
        }
    }

    public static String compositionText(int[] counts, int total) {
        return "电影" + counts[C_MOVIE] + " / 剧集" + counts[C_SERIES]
            + " / 单集" + counts[C_EPISODE] + " / 视频" + counts[C_VIDEO]
            + " / 文件夹" + counts[C_FOLDER] + " / 其他" + counts[C_OTHER]
            + "（共" + total + "）";
    }

    /**
     * 空结果文案：只有 CollectionType 与类型构成互相证实时才断言库类型，
     * 否则只陈述查不到 + 诊断（构成 + 各策略结果），下一张截图即可定性。
     * stageResults 形如 "A=0 · B=0 · C扫描360条=0 · D子文件夹3个=0"。
     */
    public static String emptyText(String category, String collType, int[] counts, int total,
                                   String stageResults, boolean otherFilters) {
        String what = "Movie".equals(category) ? "电影" : "剧集";
        StringBuilder sb = new StringBuilder();
        sb.append("本库没查到").append(what);
        boolean provenTv = "Movie".equals(category) && "tvshows".equals(collType)
            && counts != null && counts[C_MOVIE] == 0 && counts[C_VIDEO] == 0
            && (counts[C_SERIES] > 0 || counts[C_EPISODE] > 0);
        boolean provenMovies = "Series".equals(category) && "movies".equals(collType)
            && counts != null && counts[C_SERIES] == 0 && counts[C_EPISODE] == 0
            && (counts[C_MOVIE] > 0 || counts[C_VIDEO] > 0);
        if (provenTv) sb.append("（服务器标记为剧集库，构成也证实）");
        else if (provenMovies) sb.append("（服务器标记为电影库，构成也证实）");
        if (otherFilters) sb.append("（当前还叠加了其他筛选）");
        sb.append("\n诊断：库类型 ")
          .append(collType == null || collType.isEmpty() ? "未标记/混合" : collType);
        if (counts != null) sb.append(" · 本库构成 ").append(compositionText(counts, total));
        if (stageResults != null && !stageResults.isEmpty())
            sb.append("\n查询：").append(stageResults);
        return sb.toString();
    }

    /** 策略 A/B 的分页 URL（genreEncoded 须已 URL 编码）。 */
    public static String stageUrl(String userId, String viewId, String category, int stage,
                                  String sort, String filter, String genreEncoded, String year,
                                  int start, int limit) {
        StringBuilder u = new StringBuilder("/Users/").append(userId).append("/Items?");
        if (stage == STAGE_B) u.append("AncestorIds=").append(viewId).append("&Recursive=true");
        else u.append("ParentId=").append(viewId).append("&Recursive=true");
        u.append("&IncludeItemTypes=").append(includeTypes(category, stage));
        u.append("&SortBy=").append(sort);
        if (!"SortName".equals(sort)) u.append("&SortOrder=Descending");
        if (filter != null && !filter.isEmpty()) u.append("&Filters=").append(filter);
        if (genreEncoded != null && !genreEncoded.isEmpty()) u.append("&Genres=").append(genreEncoded);
        if (year != null && !year.isEmpty()) u.append("&Years=").append(year);
        u.append("&StartIndex=").append(start).append("&Limit=").append(limit);
        u.append("&Fields=CommunityRating,ProductionYear,UserData,RecursiveItemCount,"
               + "ImageTags,BackdropImageTags,MediaType,IsFolder");
        return u.toString();
    }

    /** 策略 C 全类型扫描 URL（不限 IncludeItemTypes，本地分类）。 */
    public static String scanUrl(String userId, String viewId, int start, int limit) {
        return "/Users/" + userId + "/Items?ParentId=" + viewId
            + "&Recursive=true&StartIndex=" + start + "&Limit=" + limit
            + "&Fields=Genres,ProductionLocations,ProductionYear,CommunityRating,UserData,"
            + "DateCreated,SortName,RecursiveItemCount,ImageTags,BackdropImageTags,MediaType,IsFolder";
    }
}
