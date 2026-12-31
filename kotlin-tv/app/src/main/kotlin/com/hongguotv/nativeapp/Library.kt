// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.hongguotv.core.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

// The backup and native library use the same immutable progress shape.
typealias WatchProgress = BackupProgress

interface AccountHistoryEvents {
    fun checkpoint(progress: WatchProgress)
    fun remove(id: String)
    fun clear()
    fun setWatched(id: String, value: Boolean)
}

interface AccountFavoriteEvents {
    fun setFavorite(series: Series, add: Boolean)
}

/** Memory-only UI access; disk reads, JSON serialization and commits run on workers. */
class Library(context: Context) {
    private companion object {
        // A replacement Activity must not load before its predecessor's final checkpoint commits.
        val retiredWrites = mutableListOf<LatestWriteQueue<String, () -> Any?>>()
    }
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor(TvStyle.bgThreadFactory("hongguotv-library-load"))
    private val prefs by lazy { app.getSharedPreferences("native-library-v1", Context.MODE_PRIVATE) }
    private val homePrefs by lazy { app.getSharedPreferences("native-home-cache-v1", Context.MODE_PRIVATE) }
    private val legacyCollectionPrefs by lazy { app.getSharedPreferences("native-season-collections-v1", Context.MODE_PRIVATE) }
    private val collectionPrefs by lazy { app.getSharedPreferences("native-season-collections-v2", Context.MODE_PRIVATE) }
    private val devicePlaybackPrefs by lazy { app.getSharedPreferences("native-device-playback-v1", Context.MODE_PRIVATE) }
    private val collectionCache = mutableMapOf<String, SeasonCollection>()
    private val seriesToCollectionStem = mutableMapOf<String, String>()
    private val writes = LatestWriteQueue<String, () -> Any?>("hongguotv-library-write", write = { batch -> commit(prefs, batch) },
        failed = { Log.w("HongguoTV", "Local library commit failed; pending changes retained for retry") })
    private val homeWrites = LatestWriteQueue<String, () -> Any?>("hongguotv-home-write", write = { batch -> commit(homePrefs, batch) },
        failed = { Log.w("HongguoTV", "Home cache commit failed") })
    private var index: LibraryIndex? = null
    private var localDecoderMode: DecoderMode = DecoderMode.AUTO
    private var localVideoEnhanceMode: VideoEnhanceMode = VideoEnhanceMode.OFF
    private var accountHistory: LibraryIndex? = null
    private var accountEvents: AccountHistoryEvents? = null
    private var accountFavorites: MutableList<Series>? = null
    private var accountFavoriteIds: HashSet<String>? = null
    private var accountFavoriteEvents: AccountFavoriteEvents? = null
    private val accountFavoriteUpdates = mutableMapOf<String, FavoriteUpdate>()
    private val homes = mutableMapOf<ContentType, CatalogPage>()
    private val homeSavedAt = mutableMapOf<ContentType, Long>()
    private var loading = false
    private var closed = false
    private val readyCallbacks = mutableListOf<() -> Unit>()
    private val errorCallbacks = mutableListOf<(Throwable) -> Unit>()
    val isLoaded get() = index != null

    /** Call before showing the first page. Successful/error callbacks run on the main thread. */
    fun loadAsync(onFailure: (Throwable) -> Unit = { Log.e("HongguoTV", "Local library failed to load", it) }, onReady: () -> Unit) {
        check(!closed)
        if (isLoaded) { onReady(); return }
        readyCallbacks += onReady
        errorCallbacks += onFailure
        if (loading) return
        loading = true
        loader.execute {
            val result = runCatching {
                val retired = synchronized(retiredWrites) { retiredWrites.toList() }
                retired.forEach { check(it.awaitClosed(30, TimeUnit.SECONDS)) { "上次观看记录仍在保存，请稍后重试" } }
                synchronized(retiredWrites) { retiredWrites.removeAll(retired.toSet()) }
                val values = prefs.all
                val loaded = LibraryDisk.decode(values)
                val now = System.currentTimeMillis()
                val cached = mutableMapOf<ContentType, CatalogPage>()
                val stamps = mutableMapOf<ContentType, Long>()
                val migration = homePrefs.edit()
                val oldKeys = mutableListOf<String>()
                ContentType.entries.forEach { type ->
                    val key = "home-${type.storedValue}"
                    val legacy = values[key] as? String
                    val raw = homePrefs.getString(key, null) ?: legacy.orEmpty()
                    CatalogSnapshot.decodeWithSavedAt(raw, now)?.let { (savedAt, page) ->
                        cached[type] = page
                        stamps[type] = savedAt
                        if (!homePrefs.contains(key)) migration.putString(key, raw)
                    }
                    if (legacy != null) oldKeys += key
                }
                // Only remove legacy cache after the separate cache has been committed.
                if (oldKeys.isNotEmpty() && migration.commit()) {
                    prefs.edit().also { edit -> oldKeys.forEach(edit::remove) }.commit()
                }
                // Purge v1 title-stem-keyed collection cache which could collide across different 同IP versions.
                if (legacyCollectionPrefs.all.isNotEmpty()) {
                    legacyCollectionPrefs.edit().clear().commit()
                }
                val collections = mutableMapOf<String, SeasonCollection>()
                collectionPrefs.all.values.forEach { raw ->
                    val encoded = raw as? String ?: return@forEach
                    val col = RelatedWorks.decodeCollection(encoded) ?: return@forEach
                    collections[col.stem] = col
                }
                val decMode = DecoderMode.fromStored(devicePlaybackPrefs.getString("decoderMode", null))
                val enhMode = VideoEnhanceMode.fromStored(devicePlaybackPrefs.getString("videoEnhanceMode", null))
                Triple(loaded, cached, Triple(stamps, collections, decMode to enhMode))
            }
            main.post {
                loading = false
                if (closed) { readyCallbacks.clear(); errorCallbacks.clear(); return@post }
                val ready = readyCallbacks.toList(); readyCallbacks.clear()
                val errors = errorCallbacks.toList(); errorCallbacks.clear()
                result.onSuccess { (loaded, cached, meta) ->
                    val (stamps, collections, deviceModes) = meta
                    index = loaded; homes.putAll(cached); homeSavedAt.putAll(stamps)
                    localDecoderMode = deviceModes.first
                    localVideoEnhanceMode = deviceModes.second
                    collections.values.forEach { col ->
                        collectionCache[col.stem] = col
                        col.seasons.forEach { w -> seriesToCollectionStem[w.series.id] = col.stem }
                    }
                    ready.forEach { it() }
                }.onFailure { failure -> errors.forEach { it(failure) } }
            }
        }
    }
    private fun state(): LibraryIndex = checkNotNull(index) { "Load the local library before accessing it" }
    private fun historyState(): LibraryIndex = accountHistory ?: state()
    fun useAccountHistory(history: List<WatchProgress>, watched: Set<String>, events: AccountHistoryEvents) {
        accountHistory = LibraryIndex(BackupData(emptyList(), history, watched, emptyList(), state().settings), historyLimit = Int.MAX_VALUE)
        accountEvents = events
    }
    fun useGuestHistory() { accountHistory = null; accountEvents = null }
    fun useAccountFavorites(favorites: List<Series>, events: AccountFavoriteEvents) {
        val list = favorites.distinctBy { it.id }.toMutableList()
        val ids = HashSet<String>(list.size * 2).apply { list.forEach { add(it.id) } }
        accountFavorites = list
        accountFavoriteIds = ids
        accountFavoriteEvents = events
        accountFavoriteUpdates.keys.retainAll(ids)
    }
    fun useGuestFavorites() {
        accountFavorites = null
        accountFavoriteIds = null
        accountFavoriteEvents = null
        accountFavoriteUpdates.clear()
    }
    private fun put(key: String, value: Any?) {
        if (closed) return
        writes.submit(mapOf(key to { value }))
    }
    private fun persist(vararg keys: String) {
        if (closed) return
        val state = state()
        val batch = linkedMapOf<String, () -> Any?>()
        keys.forEach { key ->
            // Each lambda captures an immutable snapshot; JSON is built by the serial writer.
            batch[key] = when (key) {
                "favorites" -> state.favorites().let { rows -> { LibraryDisk.series(rows) } }
                "later" -> state.later().let { rows -> { LibraryDisk.series(rows) } }
                "progress" -> state.history().let { rows -> { LibraryDisk.history(rows) } }
                "favoriteUpdates" -> state.updates().let { rows -> { LibraryDisk.updates(rows) } }
                "searches" -> state.searches().let { rows -> { SearchHistory.encode(rows) } }
                "watched" -> state.watched().let { ids -> { ids } }
                "hidden" -> state.hidden().let { ids -> { ids } }
                else -> error("Unknown library partition")
            }
        }
        writes.submit(batch)
    }
    fun isUsingAccountFavorites(): Boolean = accountFavorites != null
    fun favorites() = accountFavorites?.toList() ?: state().favorites()
    fun guestFavorites() = state().favorites()
    fun favorite(id: String) = accountFavoriteIds?.contains(id) ?: state().favorite(id)
    fun later() = state().later()
    fun queued(id: String) = state().queued(id)
    fun history(): List<WatchProgress> = historyState().history()
    fun progress(id: String): WatchProgress? = historyState().progress(id)
    fun searches() = state().searches()
    fun watched(id: String) = historyState().watched(id)
    fun hidden() = state().hidden()
    fun favoriteUpdate(id: String) = if (accountFavorites != null) accountFavoriteUpdates[id] else state().favoriteUpdate(id)
    fun updatedFavorites() = if (accountFavorites != null) accountFavoriteUpdates.values.count { it.added > 0 } else state().updatedFavorites()
    fun seasonCollection(seriesId: String): SeasonCollection? {
        val stem = seriesToCollectionStem[seriesId] ?: return null
        return collectionCache[stem]?.takeIf { it.containsSeries(seriesId) }
    }
    fun saveSeasonCollection(collection: SeasonCollection) {
        if (closed) return
        collectionCache[collection.stem]?.seasons?.forEach { oldMember ->
            if (seriesToCollectionStem[oldMember.series.id] == collection.stem) {
                seriesToCollectionStem.remove(oldMember.series.id)
            }
        }
        collectionCache[collection.stem] = collection
        collection.seasons.forEach { w -> seriesToCollectionStem[w.series.id] = collection.stem }
        val encoded = RelatedWorks.encodeCollection(collection)
        collectionPrefs.edit().putString("col:${collection.stem}", encoded).apply()
    }
    fun removeSeasonCollectionFor(seriesId: String) {
        if (closed) return
        val stem = seriesToCollectionStem.remove(seriesId) ?: return
        val existing = collectionCache[stem] ?: return
        if (existing.seasons.count { it.series.id != seriesId } < 2) {
            collectionCache.remove(stem)
            existing.seasons.forEach { w ->
                if (seriesToCollectionStem[w.series.id] == stem) seriesToCollectionStem.remove(w.series.id)
            }
            collectionPrefs.edit().remove("col:$stem").apply()
        }
    }
    fun favoriteLabel(id: String): String {
        val col = seasonCollection(id)
        val prefix = if (col != null && col.seasons.size >= 2) "合集 ${col.playableCount} 季 · " else ""
        return favoriteUpdate(id)?.let {
            if (it.added > 0) "${prefix}新增 ${it.added} 集 · 更新至 ${it.total} 集" else "${prefix}更新至 ${it.total} 集"
        } ?: if (prefix.isNotEmpty()) {
            val totalEps = col?.totalPlayableEpisodes ?: 0
            if (totalEps > 0) "${prefix}共 $totalEps 集" else "${prefix}自动追更中"
        } else "尚未检查更新"
    }
    fun toggle(series: Series): Boolean {
        val remote = accountFavorites
        if (remote != null) {
            val existing = remote.indexOfFirst { it.id == series.id }
            val added = existing < 0
            if (added) {
                remote.add(0, series)
                accountFavoriteIds?.add(series.id)
            } else {
                remote.removeAt(existing)
                accountFavoriteIds?.remove(series.id)
                accountFavoriteUpdates.remove(series.id)
            }
            accountFavoriteEvents?.setFavorite(series, added)
            return added
        }
        return state().toggle(series).also { persist("favorites", "favoriteUpdates") }
    }
    fun toggleLater(series: Series) = state().toggleLater(series).also { persist("later") }
    fun save(progress: WatchProgress) {
        if (historyState().save(progress)) accountEvents?.checkpoint(progress) ?: persist("progress")
    }
    fun setWatched(id: String, value: Boolean) {
        if (historyState().setWatched(id, value)) accountEvents?.setWatched(id, value) ?: persist("watched")
    }
    fun hide(id: String) { state().hide(id); persist("hidden") }
    fun unhideAll() { state().unhideAll(); persist("hidden") }
    fun rememberSearch(query: String, type: ContentType) { state().rememberSearch(query, type); persist("searches") }
    fun clearSearches() { state().clearSearches(); persist("searches") }
    fun removeHistory(id: String) { historyState().removeHistory(id); accountEvents?.remove(id) ?: persist("progress", "watched") }
    fun clearHistory() { historyState().clearHistory(); accountEvents?.clear() ?: persist("progress", "watched") }
    fun observeFavorite(id: String, count: Int, now: Long, acknowledge: Boolean = false) {
        if (closed) return
        if (accountFavorites != null) {
            if (!favorite(id)) return
            val previous = accountFavoriteUpdates[id]
            val next = previous?.observe(count, now, acknowledge) ?: FavoriteUpdate.first(count, now)
            if (previous != next) accountFavoriteUpdates[id] = next
            return
        }
        if (state().observeFavorite(id, count, now, acknowledge)) persist("favoriteUpdates")
    }
    fun cachedHome(type: ContentType): CatalogPage? {
        state()
        val age = System.currentTimeMillis() - (homeSavedAt[type] ?: return null)
        return homes[type].takeIf { age in 0..7 * 24 * 60 * 60 * 1000L }
    }
    fun cacheHome(type: ContentType, items: List<Series>, hasMore: Boolean, loadedPages: Int=1) {
        if (closed) return
        state()
        if (items.isEmpty()) return
        val now = System.currentTimeMillis()
        val retained = items.take(90).map { it.copy(description = it.description.take(1500)) }
        homes[type] = CatalogPage(retained, hasMore,loadedPages=loadedPages)
        homeSavedAt[type] = now
        homeWrites.submit(mapOf("home-${type.storedValue}" to { CatalogSnapshot.encode(retained, hasMore, now,loadedPages) }))
    }
    var maxQuality: Int
        get() = state().settings.quality
        set(value) { val next = PlaybackQuality.normalize(value); if (next != maxQuality) { state().settings = state().settings.copy(quality = next); put("quality", next) } }
    var autoNext: Boolean
        get() = state().settings.autoNext
        set(value) { if (value != autoNext) { state().settings = state().settings.copy(autoNext = value); put("autoNext", value) } }
    var contentType: ContentType
        get() = state().settings.type
        set(value) { if (value != contentType) { state().settings = state().settings.copy(type = value); put("contentType", value.storedValue) } }
    var playbackSpeed: Float
        get() = state().settings.speed
        set(value) { val next = PlaybackSpeed.normalize(value); if (next != playbackSpeed) { state().settings = state().settings.copy(speed = next); put("playbackSpeed", next) } }
    var frameMode: VideoFrameMode
        get() = state().settings.frame
        set(value) { if (value != frameMode) { state().settings = state().settings.copy(frame = value); put("frameMode", value.name) } }
    var playbackCacheMb: Long
        get() = state().settings.playbackCacheMb
        set(value) {
            val next = PlaybackCacheSize.normalize(value)
            if (next != playbackCacheMb) {
                state().settings = state().settings.copy(playbackCacheMb = next)
                put("playbackCacheMb", next)
            }
        }
    var decoderMode: DecoderMode
        get() = localDecoderMode
        set(value) {
            if (value != localDecoderMode) {
                localDecoderMode = value
                if (!closed) devicePlaybackPrefs.edit().putString("decoderMode", value.storedValue).apply()
            }
        }
    var videoEnhanceMode: VideoEnhanceMode
        get() = localVideoEnhanceMode
        set(value) {
            if (value != localVideoEnhanceMode) {
                localVideoEnhanceMode = value
                if (!closed) devicePlaybackPrefs.edit().putString("videoEnhanceMode", value.storedValue).apply()
            }
        }
    fun snapshot() = state().snapshot()
    fun restore(incoming: BackupData, restoreSettings: Boolean) {
        if (closed) return
        val merged = LibraryBackup.merge(snapshot(), incoming, restoreSettings)
        index = LibraryIndex(merged, state().updates())
        persist("favorites", "later", "progress", "watched", "hidden", "searches", "favoriteUpdates")
        writes.submit(mapOf("quality" to { merged.settings.quality }, "playbackSpeed" to { merged.settings.speed },
            "autoNext" to { merged.settings.autoNext }, "contentType" to { merged.settings.type.storedValue },
            "frameMode" to { merged.settings.frame.name }, "playbackCacheMb" to { merged.settings.playbackCacheMb }))
        flush()
    }
    /** Requests prompt background commit, without lifecycle-thread disk waits. */
    fun flush() { writes.flush(); homeWrites.flush() }
    /** Drain pending commits after Activity destruction; abrupt process death is still a boundary. */
    fun close() {
        if (closed) return
        closed = true
        readyCallbacks.clear(); errorCallbacks.clear()
        loader.shutdown()
        synchronized(retiredWrites) {
            writes.close(); homeWrites.close()
            retiredWrites += writes; retiredWrites += homeWrites
        }
    }
    private fun commit(target: SharedPreferences, values: Map<String, () -> Any?>): Boolean {
        val edit = target.edit()
        values.forEach { (key, encode) ->
            when (val value = encode()) {
                null -> edit.remove(key)
                is String -> edit.putString(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Set<*> -> edit.putStringSet(key, value.filterIsInstance<String>().toSet())
                else -> error("Unsupported library value")
            }
        }
        return edit.commit()
    }
}
