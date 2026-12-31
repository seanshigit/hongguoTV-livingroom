// Kotlin adaptation of drpys 22261ad; GPL-3.0-only.
package com.hongguotv.core

import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object MediaCrypto {
    private const val CHUNK_SIZE = 16 * 1024
    private val ZERO_16 = ByteArray(16)
    private class WorkBuffers {
        val ivBuf = ByteArray(16)
        val chunkBuf = ByteArray(CHUNK_SIZE)
    }
    private val ctrCipher = ThreadLocal.withInitial { Cipher.getInstance("AES/CTR/NoPadding") }
    private val workBuffers = ThreadLocal.withInitial { WorkBuffers() }

    internal fun addCounter128(baseIv: ByteArray, addend: Long, outIv: ByteArray) {
        outIv.fill(0)
        val copyLen = minOf(16, baseIv.size)
        baseIv.copyInto(outIv, destinationOffset = 16 - copyLen, startIndex = baseIv.size - copyLen, endIndex = baseIv.size)
        var carry = addend
        var idx = 15
        while (idx >= 0 && carry != 0L) {
            val sum = (outIv[idx].toLong() and 0xFFL) + (carry and 0xFFL)
            outIv[idx] = (sum and 0xFFL).toByte()
            carry = (carry ushr 8) + (sum ushr 8)
            idx--
        }
    }
    data class Sample(val start: Long, val end: Long, val iv: ByteArray, val encryptedOffset: Long = 0)
    data class Prepared(val header: ByteArray, val samples: List<Sample>)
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
        if(key==null) return Prepared(data.copyOf(),emptyList())
        val moov=box(data,data.u32(0).toInt()) ?: throw IOException("视频索引不完整")
        require(moov.type==BOX_MOOV)
        val samples=ArrayList<Sample>(256); val header=data.copyOf()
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
            fun count(at: Int,limit: Int): Int { if(at+4>limit) throw IOException("索引越界"); return data.u32(at).also { if(it>200000) throw IOException("索引数量过大") }.toInt() }
            val n=count(stsz.body+8,stsz.end); val defaultSize=data.u32(stsz.body+4)
            if(defaultSize==0L && stsz.body+12+n.toLong()*4>stsz.end) throw IOException("样本索引截断")
            val sizes=LongArray(n) { if(defaultSize>0) defaultSize else data.u32(stsz.body+12+it*4) }
            val chunkCount=count(chunks.body+4,chunks.end); val width=if(chunks.type==BOX_CO64) 8 else 4
            if(chunks.body+8+chunkCount.toLong()*width>chunks.end) throw IOException("块偏移截断")
            val offsets=LongArray(chunkCount) { if(width==8) data.i64(chunks.body+8+it*width) else data.u32(chunks.body+8+it*width) }
            val entryCount=count(stsc.body+4,stsc.end)
            if(stsc.body+8+entryCount.toLong()*12>stsc.end || entryCount==0) throw IOException("块索引截断")
            val entryFirstChunk=LongArray(entryCount) { data.u32(stsc.body+8+it*12) }
            val entrySamplesPerChunk=LongArray(entryCount) { data.u32(stsc.body+12+it*12) }
            // ISO BMFF auxiliary-info flags may insert an eight-byte type/parameter pair.
            if(saiz.body+4>saiz.end) throw IOException("辅助索引截断")
            val sizeBase=saiz.body+4+(if(data.i32(saiz.body) and 1 != 0) 8 else 0)
            if(sizeBase+5>saiz.end) throw IOException("辅助索引截断")
            val auxDefault=data[sizeBase].u(); val auxCount=count(sizeBase+1,saiz.end)
            if(auxCount!=n || (auxDefault==0 && sizeBase+5+n>saiz.end)) throw IOException("辅助索引数量不一致")
            val auxSizes=IntArray(n) { if(auxDefault>0) auxDefault else data[sizeBase+5+it].u() }
            if(saio.body+4>saio.end) throw IOException("不支持的辅助索引布局")
            val offsetBase=saio.body+4+(if(data.i32(saio.body) and 1 != 0) 8 else 0)
            val offsetWidth=if(data[saio.body].u()==1) 8 else 4
            if(count(offsetBase,saio.end)!=1 || offsetBase+4+offsetWidth>saio.end) throw IOException("不支持的辅助索引布局")
            var aux=if(offsetWidth==8) data.i64(offsetBase+4) else data.u32(offsetBase+4)
            var auxTotal=0L; for(v in auxSizes) auxTotal+=v.toLong()
            if(aux<0 || aux>data.size || auxTotal>data.size-aux) throw IOException("辅助数据超出索引范围")
            samples.ensureCapacity(samples.size+n)
            var sampleIndex=0; var entry=0
            for(chunk in offsets.indices) {
                while(entry+1<entryCount && entryFirstChunk[entry+1]<=chunk+1) entry++
                val count=entrySamplesPerChunk[entry]
                if(count>n-sampleIndex || entryFirstChunk[entry]>chunk+1) throw IOException("样本与块数量不一致")
                var position=offsets[chunk]
                repeat(count.toInt()) {
                    val length=sizes[sampleIndex]; val auxSize=auxSizes[sampleIndex]
                    if(position<0 || length<=0 || position>Long.MAX_VALUE-length || auxSize<8) throw IOException("样本索引异常")
                    val auxInt=aux.toInt()
                    val iv=ByteArray(16).also { data.copyInto(it,0,auxInt,auxInt+8) }
                    if(auxSize==8) samples+=Sample(position,position+length,iv)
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
                            if(size>0) samples+=Sample(offset,offset+size,iv,encrypted)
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
        if(samples.isEmpty()) throw IOException("视频加密索引不可用")
        samples.sortBy { it.start }
        for(i in 1 until samples.size) {
            if(samples[i-1].end>samples[i].start) throw IOException("视频样本重叠")
        }
        return Prepared(header,samples)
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
        val samples = prepared.samples
        var low = 0
        var high = samples.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (samples[middle].end <= start) low = middle + 1 else high = middle
        }
        if (low >= samples.size || samples[low].start >= end) return

        val cipher = ctrCipher.get()
        val secretKey = SecretKeySpec(key, "AES")
        val buffers = workBuffers.get()
        val ivBuf = buffers.ivBuf
        val chunkBuf = buffers.chunkBuf
        for (i in low until samples.size) {
            val sample = samples[i]
            if (sample.start >= end) break
            val begin = maxOf(start, sample.start)
            val stop = minOf(end, sample.end)
            if (begin >= stop) continue
            val relative = begin - sample.start + sample.encryptedOffset
            val skip = (relative % 16).toInt()
            addCounter128(sample.iv, relative / 16, ivBuf)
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
