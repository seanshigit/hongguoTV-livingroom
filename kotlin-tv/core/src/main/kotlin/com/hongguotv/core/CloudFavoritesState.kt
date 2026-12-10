// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.json.JSONArray
import org.json.JSONObject

data class CloudFavorite(
    val series: Series,
    val collectedAt: Long = 0L,
    val folderId: String = "",
    val folderName: String = "",
)

data class CloudFavoriteOp(
    val sequence: Long,
    val series: Series,
    val add: Boolean,
    val updatedAt: Long,
)

/** One account's synced cloud favorites, folder tags, and pending favorite mutations. */
class CloudFavoritesState(private val owner: String) {
    private val items = linkedMapOf<String, CloudFavorite>()
    private val queued = linkedMapOf<String, CloudFavoriteOp>()
    private var revision = 0L

    init { require(ID.matches(owner)) }

    fun toggle(series: Series, now: Long = System.currentTimeMillis()): Boolean {
        validateSeries(series)
        val add = series.id !in items
        revision++
        if (add) {
            items[series.id] = CloudFavorite(series, collectedAt = now)
        } else {
            items.remove(series.id)
        }
        queued[series.id] = CloudFavoriteOp(revision, series, add, now)
        return add
    }

    fun setFavorite(series: Series, add: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        validateSeries(series)
        if ((series.id in items) == add && queued[series.id]?.add == add) return false
        revision++
        if (add) {
            val existing = items[series.id]
            items[series.id] = CloudFavorite(
                series,
                collectedAt = existing?.collectedAt ?: now,
                folderId = existing?.folderId.orEmpty(),
                folderName = existing?.folderName.orEmpty(),
            )
        } else {
            items.remove(series.id)
        }
        queued[series.id] = CloudFavoriteOp(revision, series, add, now)
        return true
    }

    fun importLocal(localFavorites: List<Series>, now: Long = System.currentTimeMillis()): Int {
        localFavorites.forEach(::validateSeries)
        var count = 0
        localFavorites.forEach { series ->
            if (series.id !in items) {
                if (setFavorite(series, true, now)) count++
            }
        }
        return count
    }

    fun replaceRemote(remote: List<CloudFavorite>) {
        remote.forEach { validateSeries(it.series) }
        val pendingSnapshot = queued.values.toList()
        items.clear()
        remote.forEach { fav ->
            items[fav.series.id] = fav
        }
        // Keep any not-yet-uploaded local toggle visible until its write finishes.
        pendingSnapshot.forEach { op ->
            if (op.add) {
                val existing = items[op.series.id]
                items[op.series.id] = existing ?: CloudFavorite(op.series, collectedAt = op.updatedAt)
            } else {
                items.remove(op.series.id)
            }
        }
    }

    fun acknowledge(sequence: Long) {
        queued.entries.removeAll { it.value.sequence == sequence }
    }

    fun pending(): List<CloudFavoriteOp> = queued.values.sortedBy { it.sequence }

    fun favorites(): List<CloudFavorite> = items.values.sortedByDescending { it.collectedAt }

    fun series(): List<Series> = favorites().map { it.series }

    fun folders(): List<String> = items.values.mapNotNull { it.folderName.takeIf(String::isNotBlank) }.distinct()

    fun hasUnfiled(): Boolean = items.values.any { it.folderName.isBlank() }

    fun folderOf(seriesId: String): String = items[seriesId]?.folderName.orEmpty()

    fun seriesForFolder(folder: String?): List<Series> {
        val sorted = favorites()
        return when {
            folder.isNullOrBlank() -> sorted.map { it.series }
            folder == UNFILED_FOLDER -> sorted.filter { it.folderName.isBlank() }.map { it.series }
            else -> sorted.filter { it.folderName == folder }.map { it.series }
        }
    }

    fun encode(): String = JSONObject()
        .put("version", 1)
        .put("owner", owner)
        .put("revision", revision)
        .put("favorites", JSONArray(favorites().map { fav ->
            JSONObject()
                .put("series", LibraryBackup.seriesJson(fav.series))
                .put("collectedAt", fav.collectedAt)
                .put("folderId", fav.folderId)
                .put("folderName", fav.folderName)
        }))
        .put("pending", JSONArray(pending().map { op ->
            JSONObject()
                .put("sequence", op.sequence)
                .put("series", LibraryBackup.seriesJson(op.series))
                .put("add", op.add)
                .put("updatedAt", op.updatedAt)
        }))
        .toString()

    companion object {
        const val UNFILED_FOLDER = "__unfiled__"
        private val ID = Regex("[1-9][0-9]{0,29}")

        private fun validateSeries(series: Series) {
            require(ID.matches(series.id))
            require(series.title.isNotBlank() && series.title.length <= 200 && series.title.none(Char::isISOControl))
        }

        fun decode(owner: String, json: String): CloudFavoritesState {
            require(json.toByteArray(Charsets.UTF_8).size <= 32 * 1024 * 1024)
            val value = JSONObject(json)
            require(value.getInt("version") == 1 && value.getString("owner") == owner)
            val state = CloudFavoritesState(owner)
            state.revision = value.getLong("revision").also { require(it >= 0) }
            val rows = value.getJSONArray("favorites")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val series = Series.fromJson(row.getJSONObject("series"))
                validateSeries(series)
                val fav = CloudFavorite(
                    series = series,
                    collectedAt = row.optLong("collectedAt", 0L).coerceAtLeast(0L),
                    folderId = row.str("folderId"),
                    folderName = row.str("folderName"),
                )
                require(state.items.put(series.id, fav) == null)
            }
            val pending = value.getJSONArray("pending")
            val sequences = mutableSetOf<Long>()
            for (i in 0 until pending.length()) {
                val row = pending.getJSONObject(i)
                val seq = row.getLong("sequence")
                val series = Series.fromJson(row.getJSONObject("series"))
                validateSeries(series)
                val add = row.getBoolean("add")
                val updatedAt = row.getLong("updatedAt").coerceAtLeast(0L)
                require(seq in 1..state.revision && sequences.add(seq))
                require(state.queued.put(series.id, CloudFavoriteOp(seq, series, add, updatedAt)) == null)
            }
            return state
        }
    }
}
