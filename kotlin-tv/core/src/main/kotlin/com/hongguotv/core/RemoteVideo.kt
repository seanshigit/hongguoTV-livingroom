// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.IOException
import java.security.MessageDigest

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
    }
    data class Range(val bytes: ByteArray,val total: Long)
    @Volatile var total: Long=0; private set
    @Volatile private var prefix=byteArrayOf()
    private fun currentCandidate() = candidates[candidateIndex]
    private fun resetPrepared() { preparedState=null; resolvedCacheKey=null; total=0; prefix=byteArrayOf() }
    /** Prefix identity for one MP4 resource, not a checksum of the whole file. */
    private fun fingerprint(prepared: MediaCrypto.Prepared): String {
        val hash=MessageDigest.getInstance("SHA-256")
        hash.update(le64(total))
        hash.update(prepared.header)
        hash.update(MediaCrypto.decrypt(prefix,0,currentCandidate().key,prepared))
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
            val len = minOf(512 * 1024L, end - offset).toInt()
            val raw = executeRange(warmHttp, snap.candidate.url, offset, offset + len - 1, snap.total).bytes
            val decrypted = MediaCrypto.decrypt(raw, offset, snap.candidate.key, snap.prepared, inPlace = true)
            targetCache.write(snap.resolvedKey, offset, decrypted)
            offset += len
            if (paceMs > 0L && offset < end && !closed) {
                Thread.sleep(paceMs)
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
    private fun range(start: Long,end: Long): Range {
        if(closed) throw IOException("播放请求已取消")
        require(start>=0 && end>=start && end-start<8*1024*1024)
        val url=currentCandidate().url
        val request=rangeRequest(url,start,end)
        return NetworkRetry.execute(request) { executeRange(http,url,start,end,total,request) }
    }
    @Synchronized fun prepare(): RemoteVideo {
        preparedState?.let { return this }
        var failure: IOException?=null
        while(candidateIndex<candidates.size) {
            try {
                resetPrepared()
                val first=range(0,256*1024-1); total=first.total; prefix=first.bytes
                val end=MediaCrypto.headerEnd(first.bytes,total)
                val header=if(end>first.bytes.size) first.bytes+range(first.bytes.size.toLong(),end-1L).bytes else first.bytes.copyOf(end)
                val next=MediaCrypto.prepare(header,currentCandidate().key)
                if(next.samples.any { it.end>total }) throw IOException("视频样本超出资源大小")
                val nextFingerprint=fingerprint(next)
                // The extractor already holds byte offsets from the original MP4.
                // A different encoding needs a fresh player source and a time seek.
                if(resourceFingerprint!=null && resourceFingerprint!=nextFingerprint) throw IOException("视频资源已变化，请重新获取播放地址")
                resourceFingerprint=nextFingerprint
                preparedState=next
                resolvedCacheKey=cacheKey.takeIf { it.isNotBlank() }?.let { "$it:mp4-v1:$nextFingerprint" }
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
    /** Bounded warm-up aligned with VideoDataSource's 256 KB moov + 1 MB sequential chunk boundaries. */
    @Synchronized fun warm(): RemoteVideo {
        prepare()
        val size=minOf(total,1280*1024L).toInt()
        if(prefix.size<size) prefix=prefix+range(prefix.size.toLong(),size-1L).bytes
        return this
    }
    private fun readCurrent(start: Long,length: Int): ByteArray {
        if(start>=total) return byteArrayOf()
        val key=resolvedCacheKey
        if(key!=null) cache?.read(key,start,length)?.let { return it }
        val cached=prefix; val end=minOf(total,start+length)
        val available=(minOf(end,cached.size.toLong())-start).coerceAtLeast(0).toInt()
        val raw=if(available==0) {
            range(start,end-1).bytes
        } else {
            val first=cached.copyOfRange(start.toInt(),start.toInt()+available)
            if(start+available<end) first+range(start+available,end-1).bytes else first
        }
        return MediaCrypto.decrypt(raw,start,currentCandidate().key,preparedState ?: throw IOException("视频尚未准备完成"),inPlace=true).also {
            if(key!=null) cache?.writeAsync(key,start,it)
        }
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
        refreshedOn403=true
        val fresh=try { refreshStream.invoke() } catch(_: Exception) { RequestScope.ensureActive(); return false }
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
            calls.toList().also { calls.clear() }
        }
        active.forEach { it.cancel() }
    }
}
