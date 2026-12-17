// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

/**
 * [season] is display text: Hongguo's own `tag_info.text`, or 「第N季」 synthesised from `season_index`
 * when the tag is missing. [rawTag] keeps the tag exactly as Hongguo sent it (empty when missing).
 */
data class RelatedWork(
    val series: Series,
    val season: String,
    val upcoming: Boolean,
    val seasonIndex: Int = 0,
    val rawTag: String = "",
    val episodeCount: Int = 0,
) {
    val label
        get() =
            listOf(season, if (upcoming) "待上线" else if (episodeCount > 0) "全 $episodeCount 集" else "已上线")
                .filter { it.isNotBlank() }
                .joinToString(" · ")
}

/**
 * A multi-season collection grouping all seasons of the same series (e.g. 第1季…第10季)
 * ordered chronologically so viewers never need to search each season individually.
 */
data class SeasonCollection(
    val stem: String,
    val title: String,
    val seasons: List<RelatedWork>,
) {
    val playableCount: Int get() = seasons.count { !it.upcoming }
    val latestPlayable: RelatedWork? get() = seasons.lastOrNull { !it.upcoming }
}

/**
 * Computes monotonic multi-season episode totals so opening a single season's Detail page
 * or hitting a transient `related()` failure never collapses a collection's tracked total
 * down to Season 1's episode count.
 */
fun trackedCollectionEpisodes(
    seriesId: String,
    singleSeasonCount: Int,
    collection: SeasonCollection?,
    existingTrackedTotal: Int = 0,
): Int {
    val safeSingle = singleSeasonCount.coerceAtLeast(1)
    if (collection != null) {
        val sum = collection.seasons.filterNot { it.upcoming }.sumOf { season ->
            if (season.series.id == seriesId) safeSingle
            else season.episodeCount.coerceAtLeast(0)
        }
        return maxOf(safeSingle, sum)
    }
    return maxOf(safeSingle, existingTrackedTotal)
}

/**
 * Reading plan's related-work cell, verified with public season metadata. Only short-drama / comic
 * video types are actionable; novels/audio are intentionally excluded.
 */
object RelatedWorks {
    private val seasonSuffix = Regex("(?:[（(]?第?([0-9零〇一二两三四五六七八九十百]+)[季部][）)]?|[（(](?<!\\d)([0-9]{1,2})[）)]|(?<!\\d)([0-9]{1,2}))$")
    private val seasonWithEdition = Regex("第([0-9零〇一二两三四五六七八九十百]+)[季部]\\s*(?:完结篇|完結篇|[（(][^）)]{1,8}[）)])?$")
    private val seasonTag = Regex("^第\\s*([0-9零〇一二两三四五六七八九十百]+)\\s*[季部]$")

    internal fun seasonNumber(value: String): Int? {
        value.toIntOrNull()?.let { return it.takeIf { n -> n > 0 } }
        val digits = "零一二三四五六七八九"
        var total = 0
        var digit = 0
        for (c in value) when (c) {
            '十', '百' -> {
                total += maxOf(1, digit) * if (c == '十') 10 else 100
                digit = 0
            }
            '两' -> digit = 2
            '〇' -> digit = 0
            else -> {
                digit = digits.indexOf(c)
                if (digit < 0) return null
            }
        }
        return (total + digit).takeIf { it > 0 }
    }

    /** The season marker in [title]: the title before it and its number (null if unreadable). */
    internal fun marker(title: String): Pair<String, Int?>? {
        val trimmed = title.trim()
        val edition = seasonWithEdition.find(trimmed)
        if (edition != null) {
            return trimmed.substring(0, edition.range.first) to seasonNumber(edition.groupValues[1])
        }
        val match = seasonSuffix.find(trimmed) ?: return null
        val explicitSeason = match.groupValues[1]
        val bareNumber = match.groupValues[2].ifEmpty { match.groupValues[3] }
        val rawNum = explicitSeason.ifEmpty { bareNumber }
        val prefix = trimmed.substring(0, match.range.first)
        // Guard against stripping a bare number from very short titles like "749" or years/large numbers.
        val parsed = seasonNumber(rawNum)
        if (explicitSeason.isEmpty()) {
            if (prefix.trim().length < 2) return null
            if (parsed == null || parsed > 30) return null
        }
        return prefix to parsed
    }

    /** The season Hongguo itself tagged on [work]; null for 「同IP」, a missing tag or a synthesised one. */
    private fun taggedSeason(work: RelatedWork): Int? =
        seasonTag.find(work.rawTag.trim())?.let { seasonNumber(it.groupValues[1]) }

    fun stem(title: String): String =
        (marker(title)?.first ?: title.trim())
            .replace(Regex("[\\p{P}\\p{Z}\\s]"), "")

    fun displayStem(title: String): String =
        (marker(title)?.first ?: title.trim()).trimEnd(' ', '：', ':', '-', '—', '·', '（', '(').ifBlank { title.trim() }

    private fun inferredSeasonNumber(series: Series, explicitIndex: Int = 0, rawTag: String = ""): Int {
        seasonTag.find(rawTag.trim())?.let { seasonNumber(it.groupValues[1]) }?.let { return it }
        if (explicitIndex > 0) return explicitIndex
        return marker(series.title)?.second ?: 1
    }

    fun ordered(current: Series, rows: List<RelatedWork>): List<RelatedWork> = rows.sortedWith(
        compareBy<RelatedWork> { if (stem(it.series.title) == stem(current.title)) 0 else 1 }
            .thenBy { stem(it.series.title) }
            .thenBy { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }
    )

    /**
     * Groups [current] together with all related seasons belonging to the same series (by matching
     * title stem OR official season tag/index), sorted from Season 1 to Season N.
     * Returns null when there are no other seasons to form a multi-season collection.
     */
    fun seasonCollection(current: Series, rows: List<RelatedWork>, currentEpisodeCount: Int = 0): SeasonCollection? {
        val currentStem = stem(current.title)
        val sameSeries = rows.filter { row ->
            row.series.id != current.id &&
                row.rawTag != "同IP" &&
                (taggedSeason(row) != null ||
                    (row.rawTag.isBlank() && currentStem.isNotBlank() && stem(row.series.title) == currentStem))
        }
        if (sameSeries.isEmpty()) return null
        val taken = sameSeries.map { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }.toSet()
        val fromTag = seasonTag.find(current.tags.trim())?.let { seasonNumber(it.groupValues[1]) }
        val fromTitle = marker(current.title)?.second
        val direct = fromTag ?: fromTitle
        val currentNum = when {
            direct != null && direct !in taken -> direct
            taken.isNotEmpty() -> {
                val maxTaken = taken.max()
                val gaps = (1..maxTaken).filter { it !in taken }
                when {
                    gaps.size == 1 -> gaps.first()
                    direct != null -> direct
                    1 !in taken -> 1
                    else -> maxTaken + 1
                }
            }
            else -> direct ?: 1
        }
        val currentWork = RelatedWork(
            series = current,
            season = "第${currentNum}季",
            upcoming = false,
            seasonIndex = currentNum,
            rawTag = "",
            episodeCount = currentEpisodeCount,
        )
        val all = (listOf(currentWork) + sameSeries)
            .distinctBy { it.series.id }
            .sortedWith(
                compareBy<RelatedWork> { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }
                    .thenBy { if (it.upcoming) 1 else 0 }
                    .thenBy { it.series.id }
            )
        if (all.size < 2) return null
        return SeasonCollection(
            stem = currentStem.ifBlank { current.id },
            title = displayStem(current.title),
            seasons = all,
        )
    }

    /** Conservative: identical title stem, consecutive season, unique playable candidate. */
    fun nextSeason(current: Series, rows: List<RelatedWork>): RelatedWork? {
        val title = current.title.trim()
        val own = marker(title)
        val number = if (own == null) 1 else own.second ?: return null
        val currentStem = stem(title)
        if (currentStem.isBlank()) return null
        return rows.filter { row ->
            val candidateTitle = row.series.title.trim()
            val fromTitle = marker(candidateTitle)?.second
            val index = row.seasonIndex.takeIf { it > 0 } ?: taggedSeason(row) ?: fromTitle
            !row.upcoming && row.series.id != current.id && index == number + 1 &&
                (fromTitle == null || fromTitle == index) &&
                stem(candidateTitle) == currentStem
        }.singleOrNull()
            ?: rows.filter { row ->
                !row.upcoming && row.series.id != current.id &&
                    (row.seasonIndex == number + 1 || taggedSeason(row) == number + 1)
            }.singleOrNull()
    }

    fun parse(raw: String, currentId: String): List<RelatedWork> {
        val root = JSONObject(raw)
        if (root.optInt("code", -1) != 0) throw IOException("相关作品接口暂不可用")
        val cells = root.optJSONArray("data") ?: throw IOException("相关作品数据格式已变化")
        return cells
            .objects()
            .filter { it.optInt("show_type") == 547 || it.str("cell_name") == "相关作品" }
            .flatMap { cell -> cell.optJSONArray("video_data")?.objects().orEmpty() }
            .mapNotNull { row ->
                val id = row.str("series_id")
                val title = row.str("title")
                val type = row.optInt("content_type")
                if (
                    id == currentId ||
                        !id.matches(Regex("[0-9]{1,30}")) ||
                        title.isBlank() ||
                        type !in listOf(1004, 1007)
                )
                    return@mapNotNull null
                val upcoming = type == 1007
                val episodeCnt = row.optInt("episode_cnt").coerceAtLeast(0)
                if (!upcoming && (row.optBoolean("disable_play") || episodeCnt <= 0))
                    return@mapNotNull null
                val rawTag = row.optJSONObject("tag_info")?.str("text").orEmpty().trim()
                val explicitIndex = row.optInt("season_index").coerceAtLeast(0)
                val season =
                    rawTag.ifBlank {
                        explicitIndex.takeIf { it > 0 }?.let { "第${it}季" }
                            ?: marker(title)?.second?.let { "第${it}季" }.orEmpty()
                    }
                RelatedWork(
                    series = Series(
                        id = id,
                        title = title,
                        cover = cleanUrl(row.str("cover")),
                        badge = if (upcoming) "待上线" else "全${episodeCnt}集",
                        tags = season,
                        description = row.str("video_desc"),
                    ),
                    season = season,
                    upcoming = upcoming,
                    seasonIndex = explicitIndex,
                    rawTag = rawTag,
                    episodeCount = episodeCnt,
                )
            }
            .distinctBy { it.series.id }
            .sortedWith(compareBy<RelatedWork> { it.seasonIndex.takeIf { n -> n > 0 } ?: Int.MAX_VALUE })
    }

    fun encodeCollection(collection: SeasonCollection): String =
        JSONObject()
            .put("stem", collection.stem)
            .put("title", collection.title)
            .put("seasons", JSONArray().apply {
                collection.seasons.forEach { w ->
                    put(
                        JSONObject()
                            .put("series", w.series.toJson())
                            .put("season", w.season)
                            .put("upcoming", w.upcoming)
                            .put("seasonIndex", w.seasonIndex)
                            .put("rawTag", w.rawTag)
                            .put("episodeCount", w.episodeCount)
                    )
                }
            })
            .toString()

    fun decodeCollection(raw: String): SeasonCollection? = runCatching {
        val o = JSONObject(raw)
        val arr = o.optJSONArray("seasons") ?: return null
        val seasons = arr.objects().mapNotNull { row ->
            val s = row.optJSONObject("series") ?: return@mapNotNull null
            val id = s.str("id")
            val title = s.str("title")
            if (id.isBlank() || title.isBlank()) return@mapNotNull null
            RelatedWork(
                series = Series.fromJson(s),
                season = row.str("season"),
                upcoming = row.optBoolean("upcoming", false),
                seasonIndex = row.optInt("seasonIndex", 0),
                rawTag = row.str("rawTag"),
                episodeCount = row.optInt("episodeCount", 0),
            )
        }
        if (seasons.size < 2) null
        else SeasonCollection(o.str("stem"), o.str("title"), seasons)
    }.getOrNull()
}
