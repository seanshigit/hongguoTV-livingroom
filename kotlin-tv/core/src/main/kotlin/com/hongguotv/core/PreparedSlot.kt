// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.Closeable

/** One cancellable speculative result. Claim transfers ownership; stale completions close themselves. */
class PreparedSlot<T: Closeable>(
    private val clock: ()->Long,
    private val ttl: Long=120_000,
    private val closer: (T)->Unit = { it.close() },
) {
    private var revision=0L
    private var key=""
    private var readyAt=0L
    private var value: T?=null

    private fun detachLocked(): T? {
        revision++
        val old=value
        value=null
        key=""
        return old
    }

    fun begin(next: String): Long {
        val toClose: T?
        val ticket: Long
        synchronized(this) {
            toClose=detachLocked()
            key=next
            ticket=revision
        }
        toClose?.let(closer)
        return ticket
    }

    fun complete(ticket: Long,next: String,result: T): Boolean {
        val accepted=synchronized(this) {
            if(ticket!=revision || key!=next || value!=null) {
                false
            } else {
                value=result
                readyAt=clock()
                true
            }
        }
        if(!accepted) closer(result)
        return accepted
    }

    fun take(next: String): T? {
        val result: T?
        val toClose: T?
        synchronized(this) {
            result=value?.takeIf { key==next && clock()-readyAt in 0..ttl }
            if(result!=null) value=null
            toClose=detachLocked()
        }
        toClose?.let(closer)
        return result
    }

    @Synchronized fun isFresh(next: String): Boolean = value!=null && key==next && clock()-readyAt in 0..ttl
    @Synchronized fun isFresh(ticket: Long,next: String): Boolean = ticket==revision && isFresh(next)

    /** A late failure may release only the preparation it belongs to, never a claimed/new result. */
    fun invalidate(ticket: Long,next: String): Boolean {
        val toClose: T?
        val matched=synchronized(this) {
            if(ticket!=revision || key!=next) {
                toClose=null
                false
            } else {
                toClose=detachLocked()
                true
            }
        }
        toClose?.let(closer)
        return matched
    }

    fun clear() {
        val toClose=synchronized(this) { detachLocked() }
        toClose?.let(closer)
    }
}
