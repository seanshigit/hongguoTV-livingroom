// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executor

/** One playback stream. No listening socket or local HTTP service. */
class RemoteVideo(
    private val http: OkHttpClient,
    initialInfo: StreamInfo,
    private val cache: PlaybackCache? = null,
    private val cacheKey: String = "",
    private val refreshStream: (() -> StreamInfo)? = null,
): Closeable {
    @Volatile private var closed=false
    private val calls=mutableSetOf<Call>()
    private val refreshScope=RequestScope()
    private var candidates=initialInfo.candidates()
    private var candidateIndex=0
    private var refreshedOn403=false
    private var preparedState: MediaCrypto.Prepared?=null
    private var resourceFingerprint: String?=null
    @Volatile private var resolvedCacheKey: String?=null
    @Volatile var info: StreamInfo=initialInfo
        private set
    companion object {
        private val CONTENT_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
        private const val FINGERPRINT_PREFIX_BYTES = 256 * 1024
        private const val INITIAL_PREPARE_BYTES = 256 * 1024
        private const val WARM_INITIAL_BYTES = 1280 * 1024
        private const val WARM_MAX_BYTES = 2 * 1024 * 1024
        private const val WARM_AHEAD_CHUNK_BYTES = 1024 * 1024L
    }
    data class Range(val bytes: ByteArray,val total: Long)
    @Volatile var total: Long=0; private set
    @Volatile private var decryptedPrefix=byteArrayOf()
    private var prefixStaged=false
    private fun currentCandidate() = candidates[candidateIndex]
    private fun resetPrepared() {
        preparedState=null
        resolvedCacheKey=null
        total=0
        decryptedPrefix=byteArrayOf()
        prefixStaged=false
    }
    /** Prefix identity for one MP4 resource (always first 256 KB of decrypted prefix), not a checksum of the whole file. */
    private fun fingerprint(prepared: MediaCrypto.Prepared, plain: ByteArray): String {
        val hash=MessageDigest.getInstance("SHA-256")
        hash.update(le64(total))
        hash.update(prepared.header)
        hash.update(plain,0,minOf(plain.size,FINGERPRINT_PREFIX_BYTES))
        return hash.digest().hex()
    }
    fun cachedPrefixEnd(): Long = resolvedCacheKey?.let { cache?.contiguousEnd(it) } ?: 0L
    /**
     * Gently warms [maxBytes] ahead into [cache] using an external [warmHttp] transport while reusing
     * this stream's already-parsed MP4 sample table (zero duplicate moov download or sample-table allocation).
     */
    fun warmAhead(warmHttp: OkHttpClient, maxBytes: Long = 4L * 1024 * 1024, paceMs: Long = 40L): Boolean {
        if (closed) return false
        val targetCache = cache ?: return false
        val snap = synchronized(this) {
            val prep = preparedState ?: return false
            val rKey = resolvedCacheKey ?: return false
            val cand = currentCandidate()
            val tot = total
            if (tot <= 0L) return false
            Quad(prep, rKey, cand, tot)
        }
        val start = targetCache.contiguousEnd(snap.resolvedKey)
        if (start >= snap.total) return true
        val end = minOf(snap.total, start + maxBytes)
        var offset = start
        while (offset < end) {
            if (closed) return false
            RequestScope.ensureActive()
            val already = targetCache.contiguousEnd(snap.resolvedKey)
            if (already > offset) {
                offset = already
                if (offset >= end) break
            }
            val len = minOf(WARM_AHEAD_CHUNK_BYTES, end - offset).toInt()
            val raw = executeRange(warmHttp, snap.candidate.url, offset, offset + len - 1, snap.total).bytes
            val decrypted = MediaCrypto.decrypt(raw, offset, snap.candidate.key, snap.prepared, inPlace = true)
            targetCache.write(snap.resolvedKey, offset, decrypted)
            offset += len
            if (paceMs > 0L && offset < end && !closed) {
                try {
                    Thread.sleep(paceMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
                if (closed) return false
            }
        }
        return targetCache.contiguousEnd(snap.resolvedKey) >= snap.total
    }
    private data class Quad(
        val prepared: MediaCrypto.Prepared,
        val resolvedKey: String,
        val candidate: StreamCandidate,
        val total: Long,
    )
    private fun publishCandidate() {
        val candidate=currentCandidate()
        info=StreamInfo(candidate.url,candidate.key,candidate.quality,candidates.drop(candidateIndex+1))
    }
    private fun rangeRequest(url: String, start: Long, end: Long): Request =
        Request.Builder()
            .url(url)
            .header("User-Agent", VendorConstants.VIDEO_UA)
            .header("Referer", "https://novel.snssdk.com/")
            .header("Range", "bytes=$start-$end")
            .header("Accept-Encoding", "identity")
            .build()
    private fun executeRange(
        client: OkHttpClient,
        url: String,
        start: Long,
        end: Long,
        expectedTotal: Long,
        request: Request = rangeRequest(url, start, end),
    ): Range {
        if (closed) throw IOException("播放请求已取消")
        val call = client.newCall(request)
        synchronized(calls) {
            if (closed) throw IOException("播放请求已取消")
            calls += call
        }
        try {
            return RequestScope.execute(call) { response ->
                if (response.code != 206) throw HttpStatusException(response.code, response.header("Retry-After"), "视频服务器不支持分段读取（HTTP ${response.code}）")
                val match = CONTENT_RANGE.matchEntire(response.header("Content-Range").orEmpty()) ?: throw IOException("视频分段响应异常")
                val (beginStr, finishStr, sizeStr) = match.destructured
                val begin = beginStr.toLongOrNull() ?: throw IOException("视频分段响应异常")
                val finish = finishStr.toLongOrNull() ?: throw IOException("视频分段响应异常")
                val full = sizeStr.toLongOrNull() ?: throw IOException("视频分段响应异常")
                val last = minOf(end, full - 1)
                if (begin != start || finish != last || full <= 0) throw IOException("视频分段范围不匹配")
                if (expectedTotal != 0L && full != expectedTotal) throw IOException("视频资源已变化，请重试")
                val n = (last - start + 1).toInt()
                val body = response.body ?: throw IOException("视频分段为空")
                val bytes = body.source().readByteArray(n.toLong())
                Range(bytes, full)
            }
        } finally {
            synchronized(calls) { calls -= call }
        }
    }
    private fun rangeWith(client: OkHttpClient, start: Long, end: Long): Range {
        if (closed) throw IOException("播放请求已取消")
        require(start >= 0 && end >= start && end - start < 8 * 1024 * 1024)
        val url = currentCandidate().url
        val request = rangeRequest(url, start, end)
        return NetworkRetry.execute(request) { executeRange(client, url, start, end, total, request) }
    }
    private fun range(start: Long,end: Long): Range = rangeWith(http,start,end)
    @Synchronized fun prepare(): RemoteVideo = prepareWith(http,INITIAL_PREPARE_BYTES,stageToCache=false)
    @Synchronized private fun prepareWith(
        client: OkHttpClient,
        initialFetchBytes: Int,
        stageToCache: Boolean,
    ): RemoteVideo {
        preparedState?.let { return this }
        var failure: IOException?=null
        while(candidateIndex<candidates.size) {
            try {
                resetPrepared()
                val first=rangeWith(client,0,initialFetchBytes.toLong()-1L); total=first.total
                val headerEnd=MediaCrypto.headerEnd(first.bytes,total)
                val desiredEnd=if(stageToCache) {
                    val warmTarget=minOf(
                        total,
                        minOf(WARM_MAX_BYTES.toLong(),maxOf(WARM_INITIAL_BYTES.toLong(),headerEnd.toLong()+1024*1024L)),
                    ).toInt()
                    maxOf(headerEnd,warmTarget)
                } else {
                    maxOf(first.bytes.size,headerEnd)
                }
                val rawPrefix=if(desiredEnd>first.bytes.size) {
                    first.bytes+rangeWith(client,first.bytes.size.toLong(),desiredEnd.toLong()-1L).bytes
                } else {
                    first.bytes
                }
                val headerBytes=if(headerEnd==rawPrefix.size) rawPrefix else rawPrefix.copyOf(headerEnd)
                val next=MediaCrypto.prepare(headerBytes,currentCandidate().key)
                if(next.samples.any { it.end>total }) throw IOException("视频样本超出资源大小")
                val plain=MediaCrypto.decrypt(rawPrefix,0,currentCandidate().key,next,inPlace=true)
                val nextFingerprint=fingerprint(next,plain)
                // The extractor already holds byte offsets from the original MP4.
                // A different encoding needs a fresh player source and a time seek.
                if(resourceFingerprint!=null && resourceFingerprint!=nextFingerprint) throw IOException("视频资源已变化，请重新获取播放地址")
                resourceFingerprint=nextFingerprint
                preparedState=next
                decryptedPrefix=plain
                val rKey=cacheKey.takeIf { it.isNotBlank() }?.let { "$it:mp4-v1:$nextFingerprint" }
                resolvedCacheKey=rKey
                if(stageToCache && rKey!=null) {
                    cache?.writeAsync(rKey,0,plain)
                    prefixStaged=true
                }
                return this
            } catch(e: Exception) {
                if(closed) throw IOException("播放请求已取消",e)
                RequestScope.ensureActive()
                failure=if(e is IOException) e else IOException("视频候选地址校验失败",e)
                if(candidateIndex+1>=candidates.size) break
                candidateIndex++
                resetPrepared(); publishCandidate()
            }
        }
        throw failure ?: IOException("没有可用播放地址")
    }
    /** 1-RTT bounded warm-up aligned with VideoDataSource's 256 KB moov + 1 MB sequential chunk boundaries. */
    @Synchronized fun warm(warmHttp: OkHttpClient = http): RemoteVideo {
        if(preparedState==null) return prepareWith(warmHttp,WARM_INITIAL_BYTES,stageToCache=true)
        val prepared=preparedState ?: return this
        val warmTarget=minOf(
            total,
            minOf(WARM_MAX_BYTES.toLong(),maxOf(WARM_INITIAL_BYTES.toLong(),prepared.header.size.toLong()+1024*1024L)),
        ).toInt()
        if(decryptedPrefix.size<warmTarget) {
            val tailStart=decryptedPrefix.size.toLong()
            val tailRaw=rangeWith(warmHttp,tailStart,warmTarget.toLong()-1L).bytes
            val tailPlain=MediaCrypto.decrypt(tailRaw,tailStart,currentCandidate().key,prepared,inPlace=true)
            decryptedPrefix=decryptedPrefix+tailPlain
        }
        if(!prefixStaged) {
            resolvedCacheKey?.let { key -> cache?.writeAsync(key,0,decryptedPrefix) }
            prefixStaged=true
        }
        return this
    }
    private fun readCurrent(start: Long,length: Int): ByteArray {
        if(start>=total) return byteArrayOf()
        val end=minOf(total,start+length)
        val totalLen=(end-start).toInt()
        val key=resolvedCacheKey
        val ram=decryptedPrefix

        var cursor=start
        var ramSlice: ByteArray?=null
        if(cursor<ram.size.toLong()) {
            val take=(minOf(end,ram.size.toLong())-cursor).toInt()
            ramSlice=ram.copyOfRange(cursor.toInt(),cursor.toInt()+take)
            cursor+=take
            if(cursor==end) {
                if(key!=null && !prefixStaged) cache?.writeAsync(key,start,ramSlice)
                return ramSlice
            }
        }

        val cacheSlice=if(key!=null) cache?.readPrefix(key,cursor,(end-cursor).toInt()) else null
        if(cacheSlice!=null && cacheSlice.isNotEmpty()) {
            cursor+=cacheSlice.size
        }

        val tailSlice=if(cursor<end) {
            val prepared=preparedState ?: throw IOException("视频尚未准备完成")
            val raw=range(cursor,end-1).bytes
            MediaCrypto.decrypt(raw,cursor,currentCandidate().key,prepared,inPlace=true).also {
                if(key!=null) cache?.writeAsync(key,cursor,it)
            }
        } else null

        if(ramSlice==null && tailSlice==null) return cacheSlice ?: byteArrayOf()
        if(ramSlice==null && cacheSlice==null) return tailSlice ?: byteArrayOf()
        val out=ByteArray(totalLen)
        var off=0
        if(ramSlice!=null) {
            ramSlice.copyInto(out,off)
            off+=ramSlice.size
            if(key!=null && !prefixStaged) cache?.writeAsync(key,start,ramSlice)
        }
        if(cacheSlice!=null) {
            cacheSlice.copyInto(out,off)
            off+=cacheSlice.size
        }
        if(tailSlice!=null) {
            tailSlice.copyInto(out,off)
        }
        return out
    }
    private fun canSwitchAfter(error: IOException): Boolean {
        if(closed || Thread.currentThread().isInterrupted) return false
        if(error.message.orEmpty().contains("取消",ignoreCase=true) || error.message.orEmpty().contains("cancel",ignoreCase=true)) return false
        if(error is HttpStatusException) return error.status in setOf(403,408,429,500,502,503,504)
        return true
    }
    private fun tryRefreshExpiredStream(error: IOException): Boolean {
        if(closed || Thread.currentThread().isInterrupted) return false
        if(refreshedOn403 || refreshStream==null) return false
        if(error !is HttpStatusException || error.status!=403) return false
        RequestScope.ensureActive()
        refreshedOn403=true
        val fresh=try {
            refreshScope.run { refreshStream.invoke() }
        } catch(_: Exception) {
            if(closed) throw IOException("播放请求已取消")
            RequestScope.ensureActive()
            return false
        }
        val nextCandidates=fresh.candidates()
        if(nextCandidates.isEmpty()) return false
        candidates=nextCandidates
        candidateIndex=0
        resetPrepared(); publishCandidate()
        prepare()
        return true
    }
    @Synchronized fun read(start: Long,length: Int): ByteArray {
        require(length in 1..1024*1024 && start>=0)
        if(closed) throw IOException("播放请求已取消")
        while(true) {
            RequestScope.ensureActive()
            try {
                if(preparedState==null) prepare()
                return readCurrent(start,length).also { refreshedOn403=false }
            } catch(error: IOException) {
                RequestScope.ensureActive()
                if(canSwitchAfter(error) && candidateIndex+1<candidates.size) {
                    candidateIndex++
                    resetPrepared(); publishCandidate()
                    // Rebuild and match the resource on the replacement CDN before
                    // retrying the exact range. prepare() rejects different MP4s.
                    try {
                        prepare()
                        continue
                    } catch(switchError: IOException) {
                        RequestScope.ensureActive()
                        val cause=if(error is HttpStatusException && error.status==403) error else switchError
                        if(tryRefreshExpiredStream(cause)) continue
                        throw switchError
                    }
                }
                if(tryRefreshExpiredStream(error)) continue
                throw error
            }
        }
    }
    override fun close() {
        val active=synchronized(calls) {
            closed=true
            decryptedPrefix=byteArrayOf()
            calls.toList().also { calls.clear() }
        }
        refreshScope.cancel()
        active.forEach { it.cancel() }
    }

    fun closeAsync(executor: Executor) {
        val active=synchronized(calls) {
            closed=true
            decryptedPrefix=byteArrayOf()
            calls.toList().also { calls.clear() }
        }
        refreshScope.cancelAsync(executor)
        if(active.isEmpty()) return
        try {
            executor.execute { active.forEach { runCatching { it.cancel() } } }
        } catch(_: Exception) {
            active.forEach { runCatching { it.cancel() } }
        }
    }
}
