// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Immutable cached state of a continuous infinite-waterfall feed (Home, Category, or Ranking).
 * Owned by `:core` so instant channel/tab/library switching never re-fetches or drops accumulated pages.
 */
data class FeedSnapshot(
    val key: String,
    val items: List<Series>,
    val loadedPages: Int,
    val totalPages: Int?,
    val hasMore: Boolean,
    val ranking: ComicRanking? = null,
    val notice: String = "",
    val updatedAt: Long = 0L,
)

/** Canonical feed key constructors shared across `:core` and `:app`. */
object FeedKeys {
    fun home(type: ContentType): String = "home:${type.storedValue}"

    fun category(library: CategoryLibrary, slug: String? = null): String {
        val cleanSlug = slug?.trim()?.takeIf { it.isNotEmpty() } ?: ""
        return "cat:${library.slug}:$cleanSlug"
    }

    fun ranking(board: RankBoard): String = "rank:${board.slug}"

    internal fun parse(key: String): ParsedFeedKey {
        if (key.startsWith("home:")) {
            val raw = key.removePrefix("home:")
            val type = ContentType.entries.firstOrNull { it.storedValue == raw }
                ?: throw IllegalArgumentException("未知首页片库：$key")
            return ParsedFeedKey.Home(type)
        }
        if (key.startsWith("cat:")) {
            val rest = key.removePrefix("cat:")
            val sep = rest.indexOf(':')
            val libSlug = if (sep < 0) rest else rest.substring(0, sep)
            val rawSlug = if (sep < 0) "" else rest.substring(sep + 1)
            val library = CategoryLibrary.entries.firstOrNull { it.slug == libSlug }
                ?: throw IllegalArgumentException("未知分类片库：$key")
            return ParsedFeedKey.Category(library, rawSlug.trim().ifEmpty { null })
        }
        if (key.startsWith("rank:")) {
            val slug = key.removePrefix("rank:")
            val board = CatalogTaxonomy.rankBoards.firstOrNull { it.slug == slug }
                ?: throw IllegalArgumentException("未知排行榜：$key")
            return ParsedFeedKey.Ranking(board)
        }
        throw IllegalArgumentException("未知片库标识：$key")
    }
}

internal sealed class ParsedFeedKey {
    data class Home(val type: ContentType) : ParsedFeedKey()
    data class Category(val library: CategoryLibrary, val slug: String?) : ParsedFeedKey()
    data class Ranking(val board: RankBoard) : ParsedFeedKey()
}

/** Thread-safe bounded access-order LRU + TTL in-memory cache for [FeedSnapshot]s. */
internal class FeedCache(
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = DEFAULT_CAPACITY,
    private val ttlMs: Long = DEFAULT_TTL_MS,
) {
    init {
        require(capacity > 0) { "FeedCache capacity must be positive" }
        require(ttlMs >= 0L) { "FeedCache ttlMs must be non-negative" }
    }

    private class CachedEntry(
        val snapshot: FeedSnapshot,
        var seenIds: HashSet<String>? = null,
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, CachedEntry>(capacity + 1, 0.75f, true)
    private val generations = HashMap<String, Long>()

    fun generationOf(key: String): Long = synchronized(lock) { generations[key] ?: 0L }

    fun bumpGeneration(key: String): Long = synchronized(lock) {
        val next = (generations[key] ?: 0L) + 1L
        generations[key] = next
        entries.remove(key)
        next
    }

    fun get(key: String): FeedSnapshot? = synchronized(lock) {
        getLiveEntryLocked(key)?.snapshot
    }

    fun getWithGeneration(key: String): Pair<Long, FeedSnapshot?> = synchronized(lock) {
        val gen = generations[key] ?: 0L
        gen to getLiveEntryLocked(key)?.snapshot
    }

    fun put(snapshot: FeedSnapshot, seenIds: HashSet<String>? = null) = synchronized(lock) {
        entries.remove(snapshot.key)
        entries[snapshot.key] = CachedEntry(snapshot, seenIds)
        trimLocked()
    }

    fun putIfGeneration(expectedGen: Long, snapshot: FeedSnapshot, seenIds: HashSet<String>? = null): Boolean =
        synchronized(lock) {
            if ((generations[snapshot.key] ?: 0L) != expectedGen) return false
            entries.remove(snapshot.key)
            entries[snapshot.key] = CachedEntry(snapshot, seenIds)
            trimLocked()
            true
        }

    fun updateIfGeneration(
        key: String,
        expectedGen: Long,
        transform: (FeedSnapshot?, HashSet<String>?) -> Pair<FeedSnapshot, HashSet<String>?>?,
    ): FeedSnapshot? = synchronized(lock) {
        if ((generations[key] ?: 0L) != expectedGen) return null
        val existing = getLiveEntryLocked(key)
        val result = transform(existing?.snapshot, existing?.seenIds) ?: return null
        val (updated, updatedSeen) = result
        entries.remove(updated.key)
        entries[updated.key] = CachedEntry(updated, updatedSeen)
        trimLocked()
        updated
    }

    private fun getLiveEntryLocked(key: String): CachedEntry? {
        val entry = entries[key] ?: return null
        val age = clock() - entry.snapshot.updatedAt
        if (age !in 0L..ttlMs) {
            entries.remove(key)
            return null
        }
        return entry
    }

    fun remove(key: String) = synchronized(lock) {
        entries.remove(key)
        Unit
    }

    fun clear() = synchronized(lock) {
        entries.clear()
    }

    fun trimToSize(maxEntries: Int) = synchronized(lock) {
        val keep = maxEntries.coerceAtLeast(0)
        while (entries.size > keep) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }

    private fun trimLocked() {
        while (entries.size > capacity) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 64
        const val DEFAULT_TTL_MS = 300_000L
    }
}

/** Thread-safe bounded LRU + TTL cache for prefetched raw [CatalogPage] slices (`"$key#g$gen#p$page"`). */
internal class TimedSliceCache(
    private val clock: () -> Long = System::currentTimeMillis,
    private val capacity: Int = FeedCache.DEFAULT_CAPACITY,
    private val ttlMs: Long = FeedCache.DEFAULT_TTL_MS,
) {
    private data class Entry(val savedAt: Long, val page: CatalogPage)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry>(capacity + 1, 0.75f, true)

    fun get(key: String): CatalogPage? = synchronized(lock) {
        val entry = entries[key] ?: return null
        val age = clock() - entry.savedAt
        if (age !in 0L..ttlMs) {
            entries.remove(key)
            return null
        }
        entry.page
    }

    fun put(key: String, page: CatalogPage) = synchronized(lock) {
        entries.remove(key)
        entries[key] = Entry(clock(), page)
        while (entries.size > capacity) {
            val eldest = entries.entries.iterator().next().key
            entries.remove(eldest)
        }
    }

    fun remove(key: String) = synchronized(lock) {
        entries.remove(key)
        Unit
    }

    fun removeByPrefix(prefix: String) = synchronized(lock) {
        val it = entries.keys.iterator()
        while (it.hasNext()) {
            if (it.next().startsWith(prefix)) it.remove()
        }
    }

    fun clear() = synchronized(lock) { entries.clear() }

    fun size(): Int = synchronized(lock) { entries.size }
}

/**
 * In-flight request coalescer with ref-counted cancellation safety.
 *
 * Each active flight owns a dedicated [RequestScope] run on [executor] so cancelling a background
 * prewarm never aborts a joined foreground waiter. The flight removes itself from [inFlight] before
 * completing its [CompletableFuture]. Waiters poll [CompletableFuture.get] every 50 ms checking
 * [RequestScope.ensureActive] / thread interruption; the underlying [RequestScope] is cancelled via
 * [RequestScope.cancelAsync] ONLY when the last waiter exits while the flight is still running.
 */
internal class SingleFlight(
    private val executor: ExecutorService,
    private val cancelExecutor: Executor,
) {
    interface Handle<T> : Closeable {
        fun await(): T
    }

    private class Flight<T>(
        val key: String,
        val scope: RequestScope,
        val future: CompletableFuture<T>,
    ) {
        var waiters: Int = 0
        var cancelled: Boolean = false
    }

    private val lock = Any()
    private val inFlight = HashMap<String, Flight<*>>()

    fun <T> execute(key: String, loader: () -> T): T =
        acquire(key, loader).use { it.await() }

    @Suppress("UNCHECKED_CAST")
    fun <T> acquire(key: String, loader: () -> T): Handle<T> {
        RequestScope.ensureActive()
        var startedNew = false
        val flight: Flight<T> = synchronized(lock) {
            val existing = inFlight[key] as? Flight<T>
            if (existing != null && !existing.cancelled && !existing.future.isDone) {
                existing.waiters++
                existing
            } else {
                val created = Flight<T>(key, RequestScope(), CompletableFuture())
                created.waiters = 1
                inFlight[key] = created
                startedNew = true
                created
            }
        }
        if (startedNew) {
            val alreadyCancelled = synchronized(lock) { flight.cancelled }
            if (alreadyCancelled) {
                flight.future.completeExceptionally(IOException("请求已取消"))
            } else {
                try {
                    executor.execute {
                        var result: T? = null
                        var failure: Throwable? = null
                        try {
                            result = flight.scope.run(loader)
                        } catch (t: Throwable) {
                            failure = t
                        } finally {
                            synchronized(lock) {
                                if (inFlight[key] === flight) {
                                    inFlight.remove(key)
                                }
                            }
                            if (failure != null) {
                                flight.future.completeExceptionally(failure)
                            } else {
                                @Suppress("UNCHECKED_CAST")
                                flight.future.complete(result as T)
                            }
                        }
                    }
                } catch (rejected: Throwable) {
                    synchronized(lock) {
                        if (inFlight[key] === flight) {
                            inFlight.remove(key)
                        }
                    }
                    flight.future.completeExceptionally(rejected)
                }
            }
        }
        return object : Handle<T> {
            private var released = false

            override fun await(): T {
                while (true) {
                    RequestScope.ensureActive()
                    try {
                        return flight.future.get(POLL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                    } catch (_: TimeoutException) {
                        // Re-check caller scope cancellation / interrupt cleanly.
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("请求已取消", e)
                    } catch (e: ExecutionException) {
                        throw unwrapExecutionException(e)
                    }
                }
            }

            override fun close() {
                val scopeToCancel: RequestScope? = synchronized(lock) {
                    if (released) return
                    released = true
                    flight.waiters--
                    if (flight.waiters <= 0 && !flight.future.isDone) {
                        flight.cancelled = true
                        if (inFlight[key] === flight) {
                            inFlight.remove(key)
                        }
                        flight.scope
                    } else {
                        null
                    }
                }
                scopeToCancel?.cancelAsync(cancelExecutor)
            }
        }
    }

    fun cancelAll() {
        val activeFlights = synchronized(lock) {
            val flights = ArrayList<Flight<*>>(inFlight.size)
            for (flight in inFlight.values) {
                flight.cancelled = true
                flights += flight
            }
            inFlight.clear()
            flights
        }
        val cancelledError = IOException("请求已取消")
        activeFlights.forEach { flight ->
            flight.future.completeExceptionally(cancelledError)
            flight.scope.cancelAsync(cancelExecutor)
        }
    }

    internal fun activeCount(): Int = synchronized(lock) { inFlight.size }

    companion object {
        private const val POLL_TIMEOUT_MS = 50L

        fun <T> completedHandle(value: T): Handle<T> = object : Handle<T> {
            override fun await(): T {
                RequestScope.ensureActive()
                return value
            }

            override fun close() = Unit
        }

        private fun unwrapExecutionException(error: ExecutionException): Throwable =
            when (val cause = error.cause) {
                is IOException -> cause
                is CancellationException -> IOException("请求已取消", cause)
                is RuntimeException -> cause
                is Error -> cause
                null -> IOException("内容加载失败", error)
                else -> IOException(cause.message ?: "内容加载失败", cause)
            }
    }
}
