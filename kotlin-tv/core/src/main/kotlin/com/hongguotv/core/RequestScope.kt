// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.Call
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.Executor

/** Cancels only the work owned by one navigation/playback intent, including body reads. */
class RequestScope {
    @Volatile private var cancelled = false
    private val calls = mutableSetOf<Call>()

    fun cancel() {
        val active = synchronized(this) {
            cancelled = true
            calls.toList().also { calls.clear() }
        }
        active.forEach { it.cancel() }
    }

    fun cancelAsync(executor: Executor) {
        val active = synchronized(this) {
            cancelled = true
            calls.toList().also { calls.clear() }
        }
        if (active.isEmpty()) return
        try {
            executor.execute { active.forEach { runCatching { it.cancel() } } }
        } catch (_: Exception) {
            active.forEach { runCatching { it.cancel() } }
        }
    }

    private fun attach(call: Call) {
        val shouldCancel = synchronized(this) {
            if (cancelled || Thread.currentThread().isInterrupted) {
                true
            } else {
                calls += call
                false
            }
        }
        if (shouldCancel) {
            call.cancel()
            throw IOException("请求已取消")
        }
    }

    @Synchronized private fun detach(call: Call) { calls -= call }

    fun <T> run(action: () -> T): T {
        val previous = current.get()
        current.set(this)
        try {
            if (cancelled) throw IOException("请求已取消")
            return action()
        } finally {
            if (previous == null) current.remove() else current.set(previous)
        }
    }

    companion object {
        private val current = ThreadLocal<RequestScope>()
        fun current(): RequestScope? = current.get()
        fun ensureActive() {
            val owner = current.get()
            if (Thread.currentThread().isInterrupted || (owner != null && owner.cancelled)) throw IOException("请求已取消")
        }
        fun <T> execute(call: Call, consume: (Response) -> T): T {
            val owner = current.get()
            if (owner != null) {
                owner.attach(call)
            } else if (Thread.currentThread().isInterrupted) {
                call.cancel()
                throw IOException("请求已取消")
            }
            try { return call.execute().use(consume) }
            finally { owner?.detach(call) }
        }
    }
}
