// Kotlin adaptation of drpys 22261ad; GPL-3.0-only.
package com.hongguotv.core

import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object MediaCrypto {
    private const val CHUNK_SIZE = 16 * 1024
    private val ZERO_16 = ByteArray(16)
    private val EMPTY_LONGS = LongArray(0)
    private class WorkBuffers {
        val ivBuf = ByteArray(16)
        val chunkBuf = ByteArray(CHUNK_SIZE)
        var lastKeyBytes: ByteArray? = null
        var lastKeySpec: SecretKeySpec? = null

        fun keySpec(key: ByteArray): SecretKeySpec {
            val cached = lastKeySpec
            val prev = lastKeyBytes
            if (cached != null && prev != null && (prev === key || prev.contentEquals(key))) {
                return cached
            }
            val copy = key.copyOf()
            return SecretKeySpec(copy, "AES").also {
                lastKeyBytes = copy
                lastKeySpec = it
            }
        }
    }
    private val ctrCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/CTR/NoPadding") }
    private val workBuffers = ThreadLocal.withInitial { WorkBuffers() }

    private fun writeBe64(out: ByteArray, offset: Int, value: Long) {
        out[offset] = (value ushr 56).toByte()
        out[offset + 1] = (value ushr 48).toByte()
        out[offset + 2] = (value ushr 40).toByte()
        out[offset + 3] = (value ushr 32).toByte()
        out[offset + 4] = (value ushr 24).toByte()
        out[offset + 5] = (value ushr 16).toByte()
        out[offset + 6] = (value ushr 8).toByte()
        out[offset + 7] = value.toByte()
    }

    private fun ivToHigh64(iv: ByteArray): Long = when {
        iv.size >= 16 -> iv.i64(iv.size - 16)
        iv.size > 8 -> {
            val tmp = ByteArray(16)
            iv.copyInto(tmp, 16 - iv.size)
            tmp.i64(0)
        }
        else -> 0L
    }

    private fun ivToLow64(iv: ByteArray): Long = when {
        iv.size >= 8 -> iv.i64(iv.size - 8)
        iv.isEmpty() -> 0L
        else -> {
            val tmp = ByteArray(8)
            iv.copyInto(tmp, 8 - iv.size)
            tmp.i64(0)
        }
    }

    internal fun addCounter128(ivHi: Long, ivLo: Long, addend: Long, outIv: ByteArray) {
        val newLo = ivLo + addend
        val carry = if (java.lang.Long.compareUnsigned(newLo, ivLo) < 0) 1L else 0L
        val newHi = ivHi + carry
        writeBe64(outIv, 0, newHi)
        writeBe64(outIv, 8, newLo)
    }

    internal fun addCounter128(baseIv: ByteArray, addend: Long, outIv: ByteArray) {
        addCounter128(ivToHigh64(baseIv), ivToLow64(baseIv), addend, outIv)
    }

    private fun sortIndicesByStarts(starts: LongArray, count: Int): IntArray {
        val indices = IntArray(count) { it }
        val scratch = IntArray(count)
        var width = 1
        while (width < count) {
            var left = 0
            while (left < count) {
                val mid = minOf(left + width, count)
                val right = minOf(left + width * 2, count)
                var i = left
                var j = mid
                var k = left
                while (i < mid && j < right) {
                    if (starts[indices[i]] <= starts[indices[j]]) {
                        scratch[k++] = indices[i++]
                    } else {
                        scratch[k++] = indices[j++]
                    }
                }
                while (i < mid) scratch[k++] = indices[i++]
                while (j < right) scratch[k++] = indices[j++]
                scratch.copyInto(indices, left, left, right)
                left += width * 2
            }
            width = width shl 1
        }
        return indices
    }

    data class Sample(val start: Long, val end: Long, val iv: ByteArray, val encryptedOffset: Long = 0)

    class Prepared internal constructor(
        val header: ByteArray,
        internal val starts: LongArray,
        internal val ends: LongArray,
        internal val ivHigh: LongArray,
        internal val ivLow: LongArray,
        internal val encryptedOffsets: LongArray,
    ) {
        internal val sampleCount: Int get() = starts.size

        constructor(header: ByteArray, samples: List<Sample>) : this(
            header = header,
            starts = LongArray(samples.size) { samples[it].start },
            ends = LongArray(samples.size) { samples[it].end },
            ivHigh = LongArray(samples.size) { ivToHigh64(samples[it].iv) },
            ivLow = LongArray(samples.size) { ivToLow64(samples[it].iv) },
            encryptedOffsets = LongArray(samples.size) { samples[it].encryptedOffset },
        )

        val samples: List<Sample> by lazy(LazyThreadSafetyMode.PUBLICATION) {
            List(starts.size) { i ->
                val iv = ByteArray(16)
                writeBe64(iv, 0, ivHigh[i])
                writeBe64(iv, 8, ivLow[i])
                Sample(starts[i], ends[i], iv, encryptedOffsets[i])
            }
        }

        internal fun maxSampleEnd(): Long {
            var max = 0L
            for (i in ends.indices) {
                if (ends[i] > max) max = ends[i]
            }
            return max
        }
    }
    fun deriveKey(value: String): ByteArray {
        val raw=decode64(value); require(raw.size>=3) { "内容密钥格式异常" }
        val length=minOf(raw.size-(raw[0].u() xor raw[1].u() xor raw[2].u())+47,raw.size-1)
        require(length>=33)
        val work=raw.copyOfRange(1,1+length); var a=85; var b=246
        for(i in work.indices) { val old=work[i].u(); val previous=if(i and 1 != 0) a else b; if(i and 1 != 0) a=old else b=old; work[i]=(-21-Integer.bitCount(i)+(previous xor old)).toByte() }
        return hex(String(work.copyOfRange(1,33),Charsets.US_ASCII)).also { require(it.size==16) }
    }
    fun decryptUrl(value: String, seed: ByteArray): String {
        val raw=decode64(value); require(raw.size>=20 && raw[0].u()==0xa8 && raw[2].u()==1 && raw[3].u()==0)
        val constants=hex("4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58")
        val h=digest("SHA-512",digest("SHA-512",seed)+constants)
        val bytes=aes("CBC",h.copyOfRange(0,16),h.copyOfRange(16,32),raw.copyOfRange(4,4+(raw.size-4)/16*16))
        var end=bytes.size; val padding=bytes.last().u(); if(padding in 1..16 && padding<=end) end-=padding
        while(end>0 && bytes[end-1].u()==0) end--
        return String(bytes,0,end,Charsets.UTF_8)
    }
    private const val BOX_FTYP = 0x66747970
    private const val BOX_MOOV = 0x6d6f6f76
    private const val BOX_TRAK = 0x7472616b
    private const val BOX_MDIA = 0x6d646961
    private const val BOX_MINF = 0x6d696e66
    private const val BOX_STBL = 0x7374626c
    private const val BOX_STSD = 0x73747364
    private const val BOX_SAIZ = 0x7361697a
    private const val BOX_SAIO = 0x7361696f
    private const val BOX_STSZ = 0x7374737a
    private const val BOX_STSC = 0x73747363
    private const val BOX_STCO = 0x7374636f
    private const val BOX_CO64 = 0x636f3634
    private const val BOX_SINF = 0x73696e66
    private const val BOX_FRMA = 0x66726d61
    private const val BOX_ENCV = 0x656e6376
    private const val BOX_ENCA = 0x656e6361
    private val FREE_TAG = byteArrayOf('f'.code.toByte(), 'r'.code.toByte(), 'e'.code.toByte(), 'e'.code.toByte())

    private data class Box(val start: Int, val end: Int, val body: Int, val type: Int)
    private fun box(data: ByteArray, at: Int, limit: Int = data.size): Box? {
        if(at<0 || at+8>limit) return null
        var size=data.u32(at); var header=8
        if(size==1L) { if(at+16>limit) return null; size=data.i64(at+8); header=16 }
        if(size==0L) size=(limit-at).toLong()
        if(size<header || size>limit-at) return null
        return Box(at,at+size.toInt(),at+header,data.i32(at+4))
    }
    /** O(children) ISO BMFF container child lookup instead of byte-by-byte scanning. */
    private fun findChild(data: ByteArray, type: Int, start: Int, limit: Int): Box? {
        var cursor=start
        while(cursor+8<=limit) {
            val b=box(data,cursor,limit) ?: return null
            if(b.type==type) return b
            cursor=b.end
        }
        return null
    }
    /** Bounded fallback scan used only inside small sample entries (e.g. encv/enca) to locate sinf. */
    private fun scanBox(data: ByteArray, type: Int, start: Int, limit: Int): Box? {
        val b0=((type ushr 24) and 0xFF).toByte()
        val b1=((type ushr 16) and 0xFF).toByte()
        val b2=((type ushr 8) and 0xFF).toByte()
        val b3=(type and 0xFF).toByte()
        for(at in start..limit-8) {
            if(data[at+4]==b0 && data[at+5]==b1 && data[at+6]==b2 && data[at+7]==b3) {
                val b=box(data,at,limit)
                if(b!=null && b.type==type) return b
            }
        }
        return null
    }
    fun headerEnd(first: ByteArray,total: Long): Int {
        if(first.size<16 || first.i32(4)!=BOX_FTYP) throw IOException("不支持的视频容器")
        val ftyp=first.u32(0)
        if(ftyp<8 || ftyp+8>first.size || first.i32(ftyp.toInt()+4)!=BOX_MOOV) throw IOException("视频索引不在文件开头")
        val size=first.u32(ftyp.toInt()); val end=ftyp+size
        if(size<8 || end>total || end>8*1024*1024) throw IOException("视频索引大小异常")
        return end.toInt()
    }
    fun prepare(data: ByteArray,key: ByteArray?): Prepared {
        if(key==null) return Prepared(data.copyOf(),EMPTY_LONGS,EMPTY_LONGS,EMPTY_LONGS,EMPTY_LONGS,EMPTY_LONGS)
        val moov=box(data,data.u32(0).toInt()) ?: throw IOException("视频索引不完整")
        require(moov.type==BOX_MOOV)
        var count = 0
        var sStarts = EMPTY_LONGS
        var sEnds = EMPTY_LONGS
        var sIvHigh = EMPTY_LONGS
        var sIvLow = EMPTY_LONGS
        var sEncOff = EMPTY_LONGS
        var sorted = true
        fun ensureCap(needed: Int) {
            if (needed <= sStarts.size) return
            val next = maxOf(needed, maxOf(256, sStarts.size + (sStarts.size ushr 1)))
            sStarts = sStarts.copyOf(next)
            sEnds = sEnds.copyOf(next)
            sIvHigh = sIvHigh.copyOf(next)
            sIvLow = sIvLow.copyOf(next)
            sEncOff = sEncOff.copyOf(next)
        }
        fun addSample(start: Long, end: Long, ivHi: Long, encOff: Long) {
            if (count == sStarts.size) ensureCap(count + 1)
            if (count > 0 && start < sStarts[count - 1]) sorted = false
            sStarts[count] = start
            sEnds[count] = end
            sIvHigh[count] = ivHi
            sIvLow[count] = 0L
            sEncOff[count] = encOff
            count++
        }
        val header=data.copyOf()
        var cursor=moov.body
        while(cursor<moov.end) {
            val track=box(data,cursor,moov.end) ?: throw IOException("视频轨道格式异常"); cursor=track.end
            if(track.type!=BOX_TRAK) continue
            val mdia=findChild(data,BOX_MDIA,track.body,track.end) ?: continue
            val minf=findChild(data,BOX_MINF,mdia.body,mdia.end) ?: continue
            val stbl=findChild(data,BOX_STBL,minf.body,minf.end) ?: continue
            var saiz: Box?=null; var saio: Box?=null; var stsz: Box?=null
            var stsc: Box?=null; var chunks: Box?=null; var stsd: Box?=null
            var stblCursor=stbl.body
            while(stblCursor+8<=stbl.end) {
                val child=box(data,stblCursor,stbl.end) ?: break
                stblCursor=child.end
                when(child.type) {
                    BOX_SAIZ -> if(saiz==null) saiz=child
                    BOX_SAIO -> if(saio==null) saio=child
                    BOX_STSZ -> if(stsz==null) stsz=child
                    BOX_STSC -> if(stsc==null) stsc=child
                    BOX_STCO, BOX_CO64 -> if(chunks==null) chunks=child
                    BOX_STSD -> if(stsd==null) stsd=child
                }
            }
            if(saiz==null) continue
            if(saio==null) throw IOException("视频加密索引缺失")
            if(stsz==null) throw IOException("样本索引缺失")
            if(stsc==null) throw IOException("块索引缺失")
            if(chunks==null) throw IOException("块偏移缺失")
            fun readCount(at: Int,limit: Int): Int { if(at+4>limit) throw IOException("索引越界"); return data.u32(at).also { if(it>200000) throw IOException("索引数量过大") }.toInt() }
            val n=readCount(stsz.body+8,stsz.end); val defaultSize=data.u32(stsz.body+4)
            if(defaultSize==0L && stsz.body+12+n.toLong()*4>stsz.end) throw IOException("样本索引截断")
            val sizes=LongArray(n) { if(defaultSize>0) defaultSize else data.u32(stsz.body+12+it*4) }
            val chunkCount=readCount(chunks.body+4,chunks.end); val width=if(chunks.type==BOX_CO64) 8 else 4
            if(chunks.body+8+chunkCount.toLong()*width>chunks.end) throw IOException("块偏移截断")
            val offsets=LongArray(chunkCount) { if(width==8) data.i64(chunks.body+8+it*width) else data.u32(chunks.body+8+it*width) }
            val entryCount=readCount(stsc.body+4,stsc.end)
            if(stsc.body+8+entryCount.toLong()*12>stsc.end || entryCount==0) throw IOException("块索引截断")
            val entryFirstChunk=LongArray(entryCount) { data.u32(stsc.body+8+it*12) }
            val entrySamplesPerChunk=LongArray(entryCount) { data.u32(stsc.body+12+it*12) }
            // ISO BMFF auxiliary-info flags may insert an eight-byte type/parameter pair.
            if(saiz.body+4>saiz.end) throw IOException("辅助索引截断")
            val sizeBase=saiz.body+4+(if(data.i32(saiz.body) and 1 != 0) 8 else 0)
            if(sizeBase+5>saiz.end) throw IOException("辅助索引截断")
            val auxDefault=data[sizeBase].u(); val auxCount=readCount(sizeBase+1,saiz.end)
            if(auxCount!=n || (auxDefault==0 && sizeBase+5+n>saiz.end)) throw IOException("辅助索引数量不一致")
            val auxSizes=IntArray(n) { if(auxDefault>0) auxDefault else data[sizeBase+5+it].u() }
            if(saio.body+4>saio.end) throw IOException("不支持的辅助索引布局")
            val offsetBase=saio.body+4+(if(data.i32(saio.body) and 1 != 0) 8 else 0)
            val offsetWidth=if(data[saio.body].u()==1) 8 else 4
            if(readCount(offsetBase,saio.end)!=1 || offsetBase+4+offsetWidth>saio.end) throw IOException("不支持的辅助索引布局")
            var aux=if(offsetWidth==8) data.i64(offsetBase+4) else data.u32(offsetBase+4)
            var auxTotal=0L; for(v in auxSizes) auxTotal+=v.toLong()
            if(aux<0 || aux>data.size || auxTotal>data.size-aux) throw IOException("辅助数据超出索引范围")
            ensureCap(count + n)
            var sampleIndex=0; var entry=0
            for(chunk in offsets.indices) {
                while(entry+1<entryCount && entryFirstChunk[entry+1]<=chunk+1) entry++
                val chunkSamples=entrySamplesPerChunk[entry]
                if(chunkSamples>n-sampleIndex || entryFirstChunk[entry]>chunk+1) throw IOException("样本与块数量不一致")
                var position=offsets[chunk]
                repeat(chunkSamples.toInt()) {
                    val length=sizes[sampleIndex]; val auxSize=auxSizes[sampleIndex]
                    if(position<0 || length<=0 || position>Long.MAX_VALUE-length || auxSize<8) throw IOException("样本索引异常")
                    val auxInt=aux.toInt()
                    val ivHi=data.i64(auxInt)
                    if(auxSize==8) addSample(position,position+length,ivHi,0L)
                    else {
                        if(auxSize<10) throw IOException("不支持的加密样本格式")
                        val subs=(data[auxInt+8].u() shl 8) or data[auxInt+9].u()
                        if(auxSize!=10+subs*6) throw IOException("加密子样本索引异常")
                        var offset=position; var encrypted=0L; val limitEnd=position+length
                        for(sub in 0 until subs) {
                            val at=auxInt+10+sub*6; val clear=(data[at].u() shl 8) or data[at+1].u(); val size=data.u32(at+2)
                            if(clear>limitEnd-offset) throw IOException("加密子样本越界")
                            offset+=clear
                            if(size>limitEnd-offset) throw IOException("加密子样本越界")
                            if(size>0) addSample(offset,offset+size,ivHi,encrypted)
                            encrypted+=size; offset+=size
                        }
                        if(offset!=limitEnd) throw IOException("加密子样本长度异常")
                    }
                    position+=length; aux+=auxSize; sampleIndex++
                }
            }
            if(sampleIndex!=n) throw IOException("视频样本不完整")
            // Preserve the original codec from frma (AVC and HEVC), walking stsd entries directly.
            if(stsd!=null && stsd.body+8<=stsd.end) {
                var entryCursor=stsd.body+8
                while(entryCursor+8<=stsd.end) {
                    val sampleEntry=box(data,entryCursor,stsd.end) ?: break
                    entryCursor=sampleEntry.end
                    if(sampleEntry.type!=BOX_ENCV && sampleEntry.type!=BOX_ENCA) continue
                    val fixedHeader=if(sampleEntry.type==BOX_ENCV) 78 else 28
                    val sinf=(if(sampleEntry.body+fixedHeader<sampleEntry.end) findChild(data,BOX_SINF,sampleEntry.body+fixedHeader,sampleEntry.end) else null)
                        ?: scanBox(data,BOX_SINF,sampleEntry.body,sampleEntry.end) ?: continue
                    val frma=findChild(data,BOX_FRMA,sinf.body,sinf.end) ?: scanBox(data,BOX_FRMA,sinf.body,sinf.end) ?: throw IOException("原始编码格式缺失")
                    if(frma.body+4>frma.end) throw IOException("原始编码格式无效")
                    data.copyInto(header,sampleEntry.start+4,frma.body,frma.body+4)
                    FREE_TAG.copyInto(header,sinf.start+4); header.fill(0,sinf.body,sinf.end)
                }
            }
        }
        if(count==0) throw IOException("视频加密索引不可用")
        val finalStarts: LongArray
        val finalEnds: LongArray
        val finalIvHigh: LongArray
        val finalIvLow: LongArray
        val finalEncOff: LongArray
        if (sorted) {
            finalStarts = if (sStarts.size == count) sStarts else sStarts.copyOf(count)
            finalEnds = if (sEnds.size == count) sEnds else sEnds.copyOf(count)
            finalIvHigh = if (sIvHigh.size == count) sIvHigh else sIvHigh.copyOf(count)
            finalIvLow = if (sIvLow.size == count) sIvLow else sIvLow.copyOf(count)
            finalEncOff = if (sEncOff.size == count) sEncOff else sEncOff.copyOf(count)
        } else {
            val order = sortIndicesByStarts(sStarts, count)
            finalStarts = LongArray(count) { sStarts[order[it]] }
            finalEnds = LongArray(count) { sEnds[order[it]] }
            finalIvHigh = LongArray(count) { sIvHigh[order[it]] }
            finalIvLow = LongArray(count) { sIvLow[order[it]] }
            finalEncOff = LongArray(count) { sEncOff[order[it]] }
        }
        for(i in 1 until count) {
            if(finalEnds[i-1]>finalStarts[i]) throw IOException("视频样本重叠")
        }
        return Prepared(header,finalStarts,finalEnds,finalIvHigh,finalIvLow,finalEncOff)
    }
    fun decryptInto(
        buffer: ByteArray,
        bufferOffset: Int,
        length: Int,
        start: Long,
        key: ByteArray?,
        prepared: Prepared,
    ) {
        require(start >= 0 && bufferOffset >= 0 && length >= 0 && bufferOffset <= buffer.size - length)
        if (length == 0) return
        val end = start + length
        if (start < prepared.header.size) {
            prepared.header.copyInto(
                buffer,
                bufferOffset,
                start.toInt(),
                minOf(end, prepared.header.size.toLong()).toInt(),
            )
        }
        if (key == null) return
        val sampleCount = prepared.sampleCount
        val starts = prepared.starts
        val ends = prepared.ends
        var low = 0
        var high = sampleCount
        while (low < high) {
            val middle = (low + high) ushr 1
            if (ends[middle] <= start) low = middle + 1 else high = middle
        }
        if (low >= sampleCount || starts[low] >= end) return

        val cipher = ctrCipher.get()
        val buffers = workBuffers.get()
        val secretKey = buffers.keySpec(key)
        val ivBuf = buffers.ivBuf
        val chunkBuf = buffers.chunkBuf
        val ivHigh = prepared.ivHigh
        val ivLow = prepared.ivLow
        val encOffsets = prepared.encryptedOffsets
        for (i in low until sampleCount) {
            val sampleStart = starts[i]
            if (sampleStart >= end) break
            val begin = maxOf(start, sampleStart)
            val stop = minOf(end, ends[i])
            if (begin >= stop) continue
            val relative = begin - sampleStart + encOffsets[i]
            val skip = (relative % 16).toInt()
            addCounter128(ivHigh[i], ivLow[i], relative / 16, ivBuf)
            val offset = bufferOffset + (begin - start).toInt()
            val len = (stop - begin).toInt()
            cipher.init(Cipher.DECRYPT_MODE, secretKey, IvParameterSpec(ivBuf))
            if (skip > 0) cipher.update(ZERO_16, 0, skip, chunkBuf, 0)
            val endOffset = offset + len
            var pos = offset
            while (pos < endOffset) {
                val n = minOf(CHUNK_SIZE, endOffset - pos)
                if (pos + n < endOffset) cipher.update(buffer, pos, n, chunkBuf, 0)
                else cipher.doFinal(buffer, pos, n, chunkBuf, 0)
                chunkBuf.copyInto(buffer, pos, 0, n)
                pos += n
            }
        }
    }

    fun decrypt(data: ByteArray, start: Long, key: ByteArray?, prepared: Prepared, inPlace: Boolean = false): ByteArray {
        require(start >= 0)
        val result = if (inPlace) data else data.copyOf()
        decryptInto(result, 0, result.size, start, key, prepared)
        return result
    }
}
