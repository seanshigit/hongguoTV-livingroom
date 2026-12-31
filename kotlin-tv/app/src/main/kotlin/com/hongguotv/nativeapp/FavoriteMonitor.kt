// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.os.Handler
import android.os.Looper
import com.hongguotv.core.ContentRepository
import com.hongguotv.core.RequestScope
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Bounded-concurrency foreground update checks; cancellation owns only calls made by this monitor. */
class FavoriteMonitor(private val library: Library, source: ContentRepository, private val changed: () -> Unit) {
    companion object {
        private const val CONCURRENCY = 3
    }

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newFixedThreadPool(CONCURRENCY) { r ->
        Thread(r, "hongguotv-fav-check").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }
    @Volatile private var epoch = 0
    private val activeJobs = mutableSetOf<Future<*>>()
    private var scope: RequestScope? = null
    private var destroyed = false
    private val http = source.http.newBuilder().callTimeout(12, TimeUnit.SECONDS)
        .build()
    private val repository = ContentRepository(http, playbackSession = com.hongguotv.core.PlaybackDeviceSession.shared)
    var running = false; private set
    var status = "进入收藏可手动检查更新"; private set
    var lastChangedId: String? = null; private set

    fun check(force: Boolean = false) {
        if (destroyed || !library.isLoaded) return
        if (running) {
            if (force) stop() else return
        }
        val now = System.currentTimeMillis()
        val favorites = library.favorites()
        val items = favorites.filter { force || library.favoriteUpdate(it.id)?.let { now - it.checkedAt !in 0 until 3_600_000L } != false }
        lastChangedId = null
        if (items.isEmpty()) {
            status = if (favorites.isEmpty()) "收藏后可检查新集" else "最近一小时已检查，可手动刷新"
            changed(); return
        }
        val ticket = ++epoch
        val startedWithAccount = library.isUsingAccountFavorites()
        val owned = RequestScope()
        scope = owned
        running = true
        var dispatched = 0
        var completed = 0
        var inFlight = 0
        var failures = 0
        var consecutiveFailures = 0
        var aborted = false

        fun finishIfDone() {
            if (ticket != epoch) return
            if (inFlight == 0 && (completed == items.size || aborted)) {
                running = false
                status = "已检查 $completed/${items.size} 部" + (if (failures > 0) " · $failures 部失败，稍后可重试" else " · 检查完成")
                changed()
            }
        }

        fun pump(notify: Boolean = false) {
            if (ticket != epoch) return
            var startedAny = false
            while (!aborted && inFlight < CONCURRENCY && dispatched < items.size) {
                val item = items[dispatched++]
                val started = System.currentTimeMillis()
                inFlight++
                startedAny = true
                var futureRef: Future<*>? = null
                val submitted = worker.submit {
                    if (ticket != epoch) return@submit
                    val result = runCatching {
                        owned.run {
                            val currentCount = repository.detail(item, force = true).episodes.size
                            val resolved = runCatching { repository.resolveSeasonCollection(item, currentCount, force = true) }.getOrNull()
                            Pair(currentCount, resolved)
                        }
                    }
                    main.post {
                        if (ticket != epoch) return@post
                        futureRef?.let { activeJobs.remove(it) }
                        inFlight--
                        if (library.isUsingAccountFavorites() != startedWithAccount) {
                            stop()
                            return@post
                        }
                        if (aborted) {
                            finishIfDone()
                            return@post
                        }
                        result.onSuccess { (currentCount, resolved) ->
                            consecutiveFailures = 0
                            if (!library.favorite(item.id)) return@onSuccess
                            val freshCollection = resolved?.collection
                            val authoritativeStandalone = resolved?.authoritative == true && freshCollection == null
                            val previousCollection = library.seasonCollection(item.id)
                            if (authoritativeStandalone) {
                                library.removeSeasonCollectionFor(item.id)
                            }
                            val effectiveCollection = if (authoritativeStandalone) null else (freshCollection ?: previousCollection)
                            val existingTotal = library.favoriteUpdate(item.id)?.total ?: 0
                            val totalTracked = com.hongguotv.core.trackedCollectionEpisodes(
                                seriesId = item.id,
                                singleSeasonCount = currentCount,
                                collection = effectiveCollection,
                                existingTrackedTotal = existingTotal,
                                authoritativeStandalone = authoritativeStandalone,
                            )
                            // First-time discovery of an existing multi-season collection upgrades a cold
                            // single-season favorite baseline without firing a bogus "新增 N 集" badge.
                            val upgradingSingleBaseline =
                                freshCollection != null &&
                                    freshCollection.seasons.size >= 2 &&
                                    previousCollection == null &&
                                    existingTotal in 1 until totalTracked
                            freshCollection?.let { library.saveSeasonCollection(it) }
                            library.observeFavorite(item.id, totalTracked, started, acknowledge = upgradingSingleBaseline || authoritativeStandalone)
                            lastChangedId = item.id
                        }.onFailure {
                            failures++
                            consecutiveFailures++
                            if (consecutiveFailures >= 3) {
                                aborted = true
                                owned.cancel()
                            }
                        }
                        completed++
                        pump(notify = true)
                    }
                }
                futureRef = submitted
                activeJobs += submitted
            }
            if ((notify || startedAny) && !aborted && completed < items.size) {
                status = "检查更新 ${minOf(completed + 1, items.size)}/${items.size}…"
                changed()
            }
            finishIfDone()
        }
        pump()
    }

    fun stop() {
        epoch++
        val wasRunning = running
        if (wasRunning) status = "更新检查已暂停，返回目录后继续"
        running = false
        scope?.cancel(); scope = null
        activeJobs.toList().forEach { it.cancel(true) }
        activeJobs.clear()
        if (wasRunning && !destroyed) changed()
    }

    fun destroy() { destroyed = true; stop(); worker.shutdownNow() }
}
