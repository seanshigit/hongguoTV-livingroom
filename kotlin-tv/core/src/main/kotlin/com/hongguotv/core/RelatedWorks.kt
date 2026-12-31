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
 * A multi-season collection grouping all seasons of the exact same production (e.g. 第1季…第10季)
 * ordered chronologically, strictly excluding other adaptations/versions of the same IP (`同IP`).
 *
 * [stem] is a canonical production-scoped identifier (`series:<firstSeasonSeriesId>`) so two
 * different adaptations sharing the same title stem never overwrite each other in local storage.
 */
data class SeasonCollection(
    val stem: String,
    val title: String,
    val seasons: List<RelatedWork>,
) {
    val playableCount: Int get() = seasons.count { !it.upcoming }
    val totalPlayableEpisodes: Int get() = seasons.filterNot { it.upcoming }.sumOf { it.episodeCount.coerceAtLeast(0) }
    val latestPlayable: RelatedWork? get() = seasons.lastOrNull { !it.upcoming }

    fun containsSeries(seriesId: String): Boolean = seasons.any { it.series.id == seriesId }

    /**
     * Returns the strictly consecutive playable next season in this exact production, or null if
     * [seriesId] is the final released season or the next season is still upcoming (`待上线`).
     * Never skips over an unreleased season and never crosses into another `同IP` adaptation.
     */
    fun nextPlayableAfter(seriesId: String): RelatedWork? {
        val idx = seasons.indexOfFirst { it.series.id == seriesId }
        if (idx < 0) return null
        val currentEntry = seasons[idx]
        val immediateNext = seasons.getOrNull(idx + 1) ?: return null
        if (immediateNext.upcoming || immediateNext.rawTag == "同IP" || immediateNext.series.id == seriesId) {
            return null
        }
        if (currentEntry.seasonIndex > 0 &&
            immediateNext.seasonIndex > 0 &&
            immediateNext.seasonIndex != currentEntry.seasonIndex + 1
        ) {
            return null
        }
        return immediateNext
    }
}

/**
 * Computes multi-season episode totals for [seriesId].
 * - Ignores any [collection] that does not actually contain [seriesId].
 * - Preserves [existingTrackedTotal] across transient network failures, while allowing
 *   [authoritativeStandalone] (`true` when Hongguo's `系列剧` table confirms single-season)
 *   to self-heal any legacy stem-collided episode totals back to [singleSeasonCount].
 */
fun trackedCollectionEpisodes(
    seriesId: String,
    singleSeasonCount: Int,
    collection: SeasonCollection?,
    existingTrackedTotal: Int = 0,
    authoritativeStandalone: Boolean = false,
): Int {
    val safeSingle = singleSeasonCount.coerceAtLeast(1)
    if (collection != null && collection.containsSeries(seriesId)) {
        val sum = collection.seasons.filterNot { it.upcoming }.sumOf { season ->
            if (season.series.id == seriesId) safeSingle
            else season.episodeCount.coerceAtLeast(0)
        }
        return maxOf(safeSingle, sum)
    }
    return if (authoritativeStandalone) safeSingle else maxOf(safeSingle, existingTrackedTotal)
}

/**
 * Hongguo multi-season & related-work resolver.
 * Primary source is `single_col_same_ip_series` (`系列剧`, exact production season table);
 * fallback `detail_page_more_related` (`相关作品`) strictly whitelists season tags and rejects `同IP`.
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

    private fun explicitSeasonNumber(series: Series, explicitIndex: Int = 0, rawTag: String = ""): Int? {
        seasonTag.find(rawTag.trim())?.let { seasonNumber(it.groupValues[1]) }?.let { return it }
        if (explicitIndex > 0) return explicitIndex
        return marker(series.title)?.second
    }

    private fun inferredSeasonNumber(series: Series, explicitIndex: Int = 0, rawTag: String = ""): Int =
        explicitSeasonNumber(series, explicitIndex, rawTag) ?: 1

    private fun canonicalCollectionKey(seasons: List<RelatedWork>, fallbackId: String): String {
        val anchorId = seasons.firstOrNull()?.series?.id?.takeIf { it.isNotBlank() } ?: fallbackId
        return "series:$anchorId"
    }

    fun ordered(current: Series, rows: List<RelatedWork>): List<RelatedWork> = rows.sortedWith(
        compareBy<RelatedWork> { if (stem(it.series.title) == stem(current.title)) 0 else 1 }
            .thenBy { stem(it.series.title) }
            .thenBy { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }
    )

    /**
     * Builds an authoritative [SeasonCollection] from Hongguo's `single_col_same_ip_series` (`系列剧`)
     * rows (which include [current] itself alongside all official seasons of the same production).
     */
    fun fromOfficialSeasons(
        current: Series,
        officialRows: List<RelatedWork>,
        currentEpisodeCount: Int = 0,
    ): SeasonCollection? {
        val clean = officialRows
            .filter { it.rawTag != "同IP" && it.series.id.isNotBlank() }
            .distinctBy { it.series.id }
        if (clean.size < 2 || clean.none { it.series.id == current.id }) return null

        val normalized = clean.map { row ->
            val resolvedIdx = explicitSeasonNumber(row.series, row.seasonIndex, row.rawTag)
                ?: inferredSeasonNumber(row.series, row.seasonIndex, row.rawTag)
            val resolvedLabel = row.season.ifBlank { "第${resolvedIdx}季" }
            if (row.series.id == current.id) {
                val mergedSeries = if (current.title.isNotBlank() && row.series.title.isBlank()) current else row.series
                row.copy(
                    series = mergedSeries,
                    season = resolvedLabel,
                    seasonIndex = resolvedIdx,
                    episodeCount = if (currentEpisodeCount > 0) currentEpisodeCount else row.episodeCount,
                )
            } else {
                row.copy(season = resolvedLabel, seasonIndex = resolvedIdx)
            }
        }.sortedWith(
            compareBy<RelatedWork> { it.seasonIndex.takeIf { n -> n > 0 } ?: Int.MAX_VALUE }
                .thenBy { if (it.upcoming) 1 else 0 }
                .thenBy { it.series.id }
        )
        if (normalized.size < 2) return null
        val displayTitle = displayStem(normalized.first().series.title).ifBlank { displayStem(current.title) }
        return SeasonCollection(
            stem = canonicalCollectionKey(normalized, current.id),
            title = displayTitle,
            seasons = normalized,
        )
    }

    /**
     * Groups [current] together with all related seasons belonging to the exact same production,
     * sorted from Season 1 to Season N. Returns null for standalone dramas or conflicting remakes.
     */
    fun seasonCollection(current: Series, rows: List<RelatedWork>, currentEpisodeCount: Int = 0): SeasonCollection? {
        if (rows.any { it.series.id == current.id }) {
            return fromOfficialSeasons(current, rows, currentEpisodeCount)
        }
        val currentStem = stem(current.title)
        val candidates = rows.filter { row ->
            if (row.series.id == current.id || row.rawTag == "同IP") return@filter false
            val officialTagNum = taggedSeason(row)
            if (officialTagNum != null) return@filter true
            // When rawTag is empty, NEVER merge unnumbered same-name remakes; require identical stem AND an explicit season number.
            row.rawTag.isBlank() &&
                currentStem.isNotBlank() &&
                stem(row.series.title) == currentStem &&
                explicitSeasonNumber(row.series, row.seasonIndex, row.rawTag) != null
        }
        if (candidates.isEmpty()) return null

        // Deduplicate by season number: if multiple entries claim the same season number, keep only a unique stem match.
        val sameSeries = ArrayList<RelatedWork>(candidates.size)
        val groupedByNum = candidates.groupBy { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }
        for ((_, group) in groupedByNum) {
            val chosen = if (group.size == 1) {
                group.first()
            } else {
                group.filter { currentStem.isNotBlank() && stem(it.series.title) == currentStem }.singleOrNull()
            }
            if (chosen != null) sameSeries += chosen
        }
        if (sameSeries.isEmpty()) return null

        val taken = sameSeries.map { inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }.toSet()
        val fromTag = seasonTag.find(current.tags.trim())?.let { seasonNumber(it.groupValues[1]) }
        val fromTitle = marker(current.title)?.second
        val direct = fromTag ?: fromTitle
        // If current explicitly states a season number (e.g. 第一季) that is already occupied by another series_id,
        // current is a different adaptation/version rather than a missing season of that collection.
        if (direct != null && direct in taken) return null

        val currentNum = when {
            direct != null -> direct
            taken.isNotEmpty() -> {
                val maxTaken = taken.max()
                val gaps = (1..maxTaken).filter { it !in taken }
                when {
                    gaps.size == 1 -> gaps.first()
                    1 !in taken -> 1
                    // Only append at maxTaken + 1 when existing seasons already form a real multi-season sequence (>= 2)
                    // or explicitly tagged >= Season 2; never fabricate Season 2 from a single Season 1 remake.
                    sameSeries.any { taggedSeason(it) != null } && (maxTaken >= 2 || sameSeries.size >= 2) -> maxTaken + 1
                    else -> return null
                }
            }
            else -> return null
        }

        val normalizedPeers = sameSeries.map { row ->
            val idx = inferredSeasonNumber(row.series, row.seasonIndex, row.rawTag)
            row.copy(season = row.season.ifBlank { "第${idx}季" }, seasonIndex = idx)
        }
        val currentWork = RelatedWork(
            series = current,
            season = "第${currentNum}季",
            upcoming = false,
            seasonIndex = currentNum,
            rawTag = "",
            episodeCount = currentEpisodeCount,
        )
        val all = (listOf(currentWork) + normalizedPeers)
            .distinctBy { it.series.id }
            .sortedWith(
                compareBy<RelatedWork> { it.seasonIndex.takeIf { n -> n > 0 } ?: inferredSeasonNumber(it.series, it.seasonIndex, it.rawTag) }
                    .thenBy { if (it.upcoming) 1 else 0 }
                    .thenBy { it.series.id }
            )
        if (all.size < 2) return null
        val displayTitle = displayStem(all.first().series.title).ifBlank { displayStem(current.title) }
        return SeasonCollection(
            stem = canonicalCollectionKey(all, current.id),
            title = displayTitle,
            seasons = all,
        )
    }

    /**
     * Strictly resolves the consecutive playable next season within the verified [seasonCollection].
     * Never crosses into `同IP` remakes, never misidentifies unnumbered late seasons as Season 1,
     * and never skips over an `upcoming` (`待上线`) season.
     */
    fun nextSeason(current: Series, rows: List<RelatedWork>): RelatedWork? =
        seasonCollection(current, rows)?.nextPlayableAfter(current.id)

    /** Parses Hongguo's authoritative `single_col_same_ip_series` (`系列剧`) response, retaining all seasons including current. */
    fun parseSeriesSeasons(raw: String): List<RelatedWork> {
        val root = JSONObject(raw)
        val code = root.optInt("code", -1)
        if (code == 101116 || (code == 0 && root.isNull("data"))) {
            return emptyList()
        }
        return parseInternal(
            raw = raw,
            excludeSeriesId = null,
            acceptBlock = { it.optInt("show_type") == 547 || it.str("cell_name") == "系列剧" },
            errorLabel = "系列剧",
            parsedRoot = root,
        ).filter { it.rawTag != "同IP" }
    }

    fun parse(raw: String, currentId: String): List<RelatedWork> =
        parseInternal(
            raw = raw,
            excludeSeriesId = currentId,
            acceptBlock = { it.optInt("show_type") == 547 || it.str("cell_name") == "相关作品" },
            errorLabel = "相关作品",
        )

    private fun parseInternal(
        raw: String,
        excludeSeriesId: String?,
        acceptBlock: (JSONObject) -> Boolean,
        errorLabel: String,
        parsedRoot: JSONObject? = null,
    ): List<RelatedWork> {
        val root = parsedRoot ?: JSONObject(raw)
        if (root.optInt("code", -1) != 0) throw IOException("${errorLabel}接口暂不可用")
        val cells = root.optJSONArray("data") ?: throw IOException("${errorLabel}数据格式已变化")
        return cells
            .objects()
            .filter(acceptBlock)
            .flatMap { cell -> cell.optJSONArray("video_data")?.objects().orEmpty() }
            .mapNotNull { row ->
                val id = row.str("series_id_str").ifBlank { row.str("series_id") }
                val title = row.str("title")
                val type = row.optInt("content_type")
                if (
                    (excludeSeriesId != null && id == excludeSeriesId) ||
                        !isNumericId(id) ||
                        title.isBlank() ||
                        type !in listOf(1004, 1007)
                )
                    return@mapNotNull null
                val upcoming = type == 1007
                val episodeCnt = row.optInt("episode_cnt").takeIf { it > 0 } ?: row.optInt("episode_total_cnt").coerceAtLeast(0)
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
            if (row.str("rawTag") == "同IP") return@mapNotNull null
            RelatedWork(
                series = Series.fromJson(s),
                season = row.str("season"),
                upcoming = row.optBoolean("upcoming", false),
                seasonIndex = row.optInt("seasonIndex", 0),
                rawTag = row.str("rawTag"),
                episodeCount = row.optInt("episodeCount", 0),
            )
        }.distinctBy { it.series.id }
        if (seasons.size < 2) null
        else {
            val canonicalKey = canonicalCollectionKey(seasons, seasons.first().series.id)
            SeasonCollection(canonicalKey, o.str("title"), seasons)
        }
    }.getOrNull()
}
