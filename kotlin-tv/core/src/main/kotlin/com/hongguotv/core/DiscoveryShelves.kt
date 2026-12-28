// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

/** Topics are derived from source metadata, never invented recommendations. */
object DiscoveryShelves {
    data class Shelf(val key: String,val title: String,val items: List<Series>)
    private val topics=listOf(
            Triple("fantasy","修仙与玄幻",listOf("修仙","玄幻","仙侠","奇幻")),
            Triple("costume","古装与穿越",listOf("古装","古代","穿越","古风")),
            Triple("urban","都市与逆袭",listOf("都市","逆袭","重生","战神")),
            Triple("romance","爱情与家庭",listOf("爱情","恋爱","甜宠","家庭","萌宝")),
            Triple("suspense","悬疑与冒险",listOf("悬疑","推理","冒险","末日","惊悚")),
            Triple("period","年代与传奇",listOf("年代","传奇","成长","民国")),
            Triple("family","家庭与萌宝",listOf("家庭","家族","萌宝","亲情")),
            Triple("comedy","喜剧与青春",listOf("喜剧","搞笑","青春","校园","综艺")),
            Triple("scifi","科幻与奇幻",listOf("科幻","奇幻","魔幻","灾难")),
            Triple("action","动作与战争",listOf("动作","战争","热血","武侠")),
            Triple("horror","惊悚与志怪",listOf("惊悚","恐怖","志怪","灵异")))
    private val topicCategorySlugs = mapOf(
        "fantasy" to "fantasy",
        "costume" to "costume",
        "urban" to "urban",
        "romance" to "romance",
        "suspense" to "suspense",
        "period" to "period",
        "family" to "family",
        "comedy" to "comedy",
        "scifi" to "sci-fi",
        "action" to "action",
        "horror" to "horror",
    )

    private class ChannelCache(val snapshot: Array<Series>, val result: List<Shelf>)

    @Volatile private var lastChannels: ChannelCache? = null

    /** Maps a Home discovery topic key to its official [CatalogTaxonomy] category slug, or null. */
    fun categorySlugFor(topicKey: String): String? = topicCategorySlugs[topicKey]

    private fun matchesCache(items: List<Series>, snapshot: Array<Series>): Boolean {
        val n = items.size
        if (n != snapshot.size) return false
        if (n > 0) {
            val first = items[0]
            val cachedFirst = snapshot[0]
            if (first !== cachedFirst && first != cachedFirst) return false
            if (n > 1) {
                val last = items[n - 1]
                val cachedLast = snapshot[n - 1]
                if (last !== cachedLast && last != cachedLast) return false
            }
        }
        for (i in 0 until n) {
            val cur = items[i]
            val old = snapshot[i]
            if (cur !== old && cur != old) return false
        }
        return true
    }

    /** Channels classify the whole loaded catalog, allowing genuine tag overlap. */
    fun channels(items: List<Series>): List<Shelf> {
        if (items.isEmpty()) return emptyList()
        val cached = lastChannels
        if (cached != null && matchesCache(items, cached.snapshot)) {
            return cached.result
        }
        val snapshot = items.toTypedArray()
        val catalog = items.distinctBy { it.id }
        if (catalog.isEmpty()) return emptyList()
        val result = listOf(Shelf("hot", "热门发现", catalog)) + topics.mapNotNull { (key, title, words) ->
            val matches = catalog.filter { item -> words.any { it in item.tags } }
            if (matches.isEmpty()) null else Shelf(key, title, matches)
        }
        lastChannels = ChannelCache(snapshot, result)
        return result
    }
    fun from(items: List<Series>): List<Shelf> {
        val remaining=items.distinctBy { it.id }.toMutableList()
        val result=mutableListOf<Shelf>()
        val hot=remaining.take(12); remaining.removeAll(hot.toSet())
        if(hot.isNotEmpty()) result+=Shelf("hot","热门发现",hot)
        for((key,title,words) in topics) {
            val matches=remaining.filter { item -> words.any { it in item.tags } }
            if(matches.size<3) continue
            result+=Shelf(key,title,matches); remaining.removeAll(matches.toSet())
        }
        if(remaining.isNotEmpty()) result+=Shelf("explore","更多好故事",remaining)
        return result
    }
}
