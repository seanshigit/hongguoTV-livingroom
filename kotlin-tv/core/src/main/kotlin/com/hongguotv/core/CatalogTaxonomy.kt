// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

enum class CategoryLibrary(val slug: String, val label: String) {
    REAL("real-drama", "真人短剧"),
    COMIC("comic-drama", "漫剧"),
    AI("ai-drama", "AI剧");

    companion object {
        fun fromContentType(type: ContentType): CategoryLibrary =
            if (type == ContentType.COMIC) COMIC else REAL
    }
}

data class CatalogCategory(val slug: String, val name: String)

enum class RankGroup(val id: String, val label: String) {
    ALL("all", "红果总榜"),
    REAL("real", "真人短剧"),
    COMIC("comic", "漫剧"),
    AI("ai", "AI剧"),
}

data class RankBoard(
    val slug: String,
    val rankKey: String,
    val title: String,
    val shortLabel: String,
    val group: RankGroup,
) {
    val routeKey: String get() = "rank_$slug/page"
    val path: String get() = "/rank/$slug"
}

object CatalogTaxonomy {
    val DEFAULT_COMIC_RANK = RankBoard("hot-comic-drama", "comic", "漫剧热播榜", "热播榜", RankGroup.COMIC)
    val DEFAULT_SHORT_RANK = RankBoard("hot-drama", "hongguo", "红果热播榜", "热播榜", RankGroup.ALL)

    val rankBoards: List<RankBoard> = listOf(
        DEFAULT_SHORT_RANK,
        RankBoard("new-drama", "hongguo-new", "红果新剧榜", "新剧榜", RankGroup.ALL),
        RankBoard("hot-search-drama", "hongguo-hot_search", "红果热搜榜", "热搜榜", RankGroup.ALL),
        RankBoard("must-watch-drama", "hongguo-must_watch", "红果必看榜", "必看榜", RankGroup.ALL),
        RankBoard("followed-drama", "hongguo-followed", "红果收藏榜", "收藏榜", RankGroup.ALL),
        RankBoard("prestige-drama", "hongguo-prestige", "高分臻果榜", "高分臻果榜", RankGroup.ALL),
        RankBoard("hot-real-drama", "real", "真人热播榜", "热播榜", RankGroup.REAL),
        RankBoard("new-real-drama", "real-new", "真人新剧榜", "新剧榜", RankGroup.REAL),
        RankBoard("hot-search-real-drama", "real-hot_search", "真人热搜榜", "热搜榜", RankGroup.REAL),
        RankBoard("must-watch-real-drama", "real-must_watch", "真人必看榜", "必看榜", RankGroup.REAL),
        RankBoard("followed-real-drama", "real-followed", "真人收藏榜", "收藏榜", RankGroup.REAL),
        DEFAULT_COMIC_RANK,
        RankBoard("new-comic-drama", "comic-new", "漫剧新剧榜", "新剧榜", RankGroup.COMIC),
        RankBoard("hot-search-comic-drama", "comic-hot_search", "漫剧热搜榜", "热搜榜", RankGroup.COMIC),
        RankBoard("hot-ai-drama", "ai", "AI剧热播榜", "热播榜", RankGroup.AI),
        RankBoard("new-ai-drama", "ai-new", "AI剧新剧榜", "新剧榜", RankGroup.AI),
        RankBoard("hot-search-ai-drama", "ai-hot_search", "AI剧热搜榜", "热搜榜", RankGroup.AI),
        RankBoard("must-watch-ai-drama", "ai-must_watch", "AI剧必看榜", "必看榜", RankGroup.AI),
        RankBoard("followed-ai-drama", "ai-followed", "AI剧收藏榜", "收藏榜", RankGroup.AI),
    )

    private val realCategories: List<CatalogCategory> = listOf(
        CatalogCategory("romance", "爱情"),
        CatalogCategory("period", "年代"),
        CatalogCategory("comeback", "逆袭"),
        CatalogCategory("legend", "传奇"),
        CatalogCategory("growth", "成长"),
        CatalogCategory("family", "家庭"),
        CatalogCategory("clan", "家族"),
        CatalogCategory("cute-kids", "萌宝"),
        CatalogCategory("suspense", "悬疑"),
        CatalogCategory("thriller", "惊悚"),
        CatalogCategory("horror", "恐怖"),
        CatalogCategory("supernatural", "志怪"),
        CatalogCategory("costume", "古装"),
        CatalogCategory("fantasy", "玄幻"),
        CatalogCategory("wonder", "奇幻"),
        CatalogCategory("urban", "都市"),
        CatalogCategory("youth", "青春"),
        CatalogCategory("comedy", "喜剧"),
        CatalogCategory("sci-fi", "科幻"),
        CatalogCategory("disaster", "灾难"),
        CatalogCategory("war", "战争"),
        CatalogCategory("variety", "综艺"),
        CatalogCategory("drama", "剧情"),
        CatalogCategory("action", "动作"),
        CatalogCategory("adventure", "冒险"),
    )

    private val comicAndAiCategories: List<CatalogCategory> = listOf(
        CatalogCategory("fantasy", "玄幻"),
        CatalogCategory("drama", "剧情"),
        CatalogCategory("wonder", "奇幻"),
        CatalogCategory("sci-fi", "科幻"),
        CatalogCategory("adventure", "冒险"),
        CatalogCategory("action", "动作"),
        CatalogCategory("variety", "综艺"),
        CatalogCategory("romance", "爱情"),
        CatalogCategory("period", "年代"),
        CatalogCategory("legend", "传奇"),
        CatalogCategory("growth", "成长"),
        CatalogCategory("family", "家庭"),
        CatalogCategory("clan", "家族"),
        CatalogCategory("cute-kids", "萌宝"),
        CatalogCategory("suspense", "悬疑"),
        CatalogCategory("thriller", "惊悚"),
        CatalogCategory("horror", "恐怖"),
        CatalogCategory("supernatural", "志怪"),
        CatalogCategory("costume", "古装"),
        CatalogCategory("urban", "都市"),
        CatalogCategory("youth", "青春"),
        CatalogCategory("comedy", "喜剧"),
        CatalogCategory("disaster", "灾难"),
        CatalogCategory("war", "战争"),
        CatalogCategory("magic-fantasy", "魔幻"),
    )

    fun boardsFor(group: RankGroup): List<RankBoard> = rankBoards.filter { it.group == group }

    fun defaultBoard(type: ContentType): RankBoard =
        if (type == ContentType.COMIC) DEFAULT_COMIC_RANK else DEFAULT_SHORT_RANK

    fun defaultCategories(library: CategoryLibrary): List<CatalogCategory> = when (library) {
        CategoryLibrary.REAL -> realCategories
        CategoryLibrary.COMIC, CategoryLibrary.AI -> comicAndAiCategories
    }
}
