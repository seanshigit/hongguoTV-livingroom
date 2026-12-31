package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MediaCryptoTest {
    private val key=hex("2b7e151628aed2a6abf7158809cf4f3c")
    private val iv=hex("f0f1f2f3f4f5f6f7f8f9fafbfcfdfeff")
    private val plain=hex("6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e5130c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710")
    private val encrypted=hex("874d6191b620e3261bef6864990db6ce9806f66b7970fdff8617187bb9fffdff5ae4df3edbd5d35e5b4f09020db03eab1e031dda2fbe03d1792170a0f3009cee")
    @Test fun nistCtrVectorsAcrossEveryUnalignedRange() {
        val prefix=ByteArray(23){0x66}; val source=prefix+encrypted+ByteArray(12){0x77}
        val expected=prefix+plain+ByteArray(12){0x77}
        val prepared=MediaCrypto.Prepared(byteArrayOf(),listOf(MediaCrypto.Sample(23,87,iv)))
        for(start in source.indices) for(length in 1..minOf(29,source.size-start)) assertArrayEquals("$start+$length",expected.copyOfRange(start,start+length),MediaCrypto.decrypt(source.copyOfRange(start,start+length),start.toLong(),key,prepared))
    }
    @Test fun subsamplesPreserveClearBytesAndContinueCtrOffset() {
        val source=byteArrayOf(1,2,3)+encrypted.copyOfRange(0,21)+byteArrayOf(4,5)+encrypted.copyOfRange(21,64)
        val expected=byteArrayOf(1,2,3)+plain.copyOfRange(0,21)+byteArrayOf(4,5)+plain.copyOfRange(21,64)
        val prepared=MediaCrypto.Prepared(byteArrayOf(),listOf(MediaCrypto.Sample(3,24,iv),MediaCrypto.Sample(26,69,iv,21)))
        assertArrayEquals(expected,MediaCrypto.decrypt(source,0,key,prepared))
        assertArrayEquals(expected.copyOfRange(22,47),MediaCrypto.decrypt(source.copyOfRange(22,47),22,key,prepared))
    }
    private fun box(type: String,body: ByteArray)=be32(body.size+8)+type.toByteArray()+body
    private fun fixture(codec: String="avc1",auxSize: Int=8): ByteArray {
        val ftyp=box("ftyp","isom0000".toByteArray())
        fun moov(offset: Int): ByteArray {
            val entry=box("encv",ByteArray(78)+box("sinf",box("frma",codec.toByteArray())))
            val stsd=box("stsd",ByteArray(4)+be32(1)+entry)
            val stsz=box("stsz",ByteArray(4)+be32(16)+be32(1))
            val stsc=box("stsc",ByteArray(4)+be32(1)+be32(1)+be32(1)+be32(1))
            val stco=box("stco",ByteArray(4)+be32(1)+be32(4096))
            val saiz=box("saiz",ByteArray(4)+byteArrayOf(auxSize.toByte())+be32(1))
            val saio=box("saio",ByteArray(4)+be32(1)+be32(offset))
            return box("moov",box("trak",box("mdia",box("minf",box("stbl",stsd+stsz+stsc+stco+saiz+saio))))+box("free",iv.copyOf(8)))
        }
        val initial=ftyp+moov(0)
        return ftyp+moov(initial.size-8)
    }
    @Test fun headerRestoresOriginalAvcCodecAndSampleIndex() {
        val data=fixture(); val prepared=MediaCrypto.prepare(data,key)
        assertTrue(String(prepared.header).contains("avc1")); assertFalse(String(prepared.header).contains("encv")); assertFalse(String(prepared.header).contains("sinf"))
        assertEquals(1,prepared.samples.size); assertEquals(4096L,prepared.samples[0].start); assertEquals(4112L,prepared.samples[0].end)
        assertEquals(data.size,MediaCrypto.headerEnd(data,5000))
    }
    @Test(expected=java.io.IOException::class) fun truncatedAuxiliaryDataFailsClosed() { MediaCrypto.prepare(fixture(auxSize=16),key) }
    @Test(expected=java.io.IOException::class) fun oversizedMoovRejected() { MediaCrypto.headerEnd(box("ftyp","isom0000".toByteArray())+be32(9000000)+"moov".toByteArray(),10000000) }
    @Test fun routerParserHandlesEscapedQuotesAndNestedBraces() {
        val data=ContentRepository.extractRouter("<script>window._ROUTER_DATA = {\"loaderData\":{\"x\":\"a}\\\"b\",\"list\":[1,2]}};</script>")
        assertEquals("a}\"b",data.getJSONObject("loaderData").getString("x"))
    }
    @Test fun counter128AdditionMatchesBigIntegerAcrossCarryAndWrapBoundaries() {
        val cases = listOf(
            hex("00000000000000000000000000000000") to 0L,
            hex("0000000000000000ffffffffffffffff") to 1L,
            hex("0000000000000000ffffffffffffffff") to 513L,
            hex("ffffffffffffffffffffffffffffffff") to 1L,
            hex("fffffffffffffffffffffffffffffffe") to 5L,
            iv to 65537L,
        )
        val out = ByteArray(16)
        val mask = java.math.BigInteger.ONE.shiftLeft(128) - java.math.BigInteger.ONE
        for ((base, add) in cases) {
            MediaCrypto.addCounter128(base, add, out)
            val big = (java.math.BigInteger(1, base) + java.math.BigInteger.valueOf(add)).and(mask).toByteArray()
            val expected = ByteArray(16)
            big.copyInto(expected, maxOf(0, 16 - big.size), maxOf(0, big.size - 16), big.size)
            assertArrayEquals("${base.hex()}+$add", expected, out)
        }
    }

    private fun be64(n: Long) = ByteBuffer.allocate(8).putLong(n).array()

    @Test fun streaming16KbDecryptMatchesAcrossMultiChunkAndUnalignedBoundaries() {
        val totalSize = 55_000
        val plainLarge = ByteArray(totalSize) { ((it * 31 + 17) and 0xFF).toByte() }
        val refCipher = Cipher.getInstance("AES/CTR/NoPadding")
        refCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val cipherLarge = refCipher.doFinal(plainLarge)

        // Full >48 KB sample across multiple 16 KB chunks (both copy and inPlace).
        val singlePrepared = MediaCrypto.Prepared(byteArrayOf(), listOf(MediaCrypto.Sample(0, totalSize.toLong(), iv)))
        assertArrayEquals(plainLarge, MediaCrypto.decrypt(cipherLarge, 0, key, singlePrepared, inPlace = false))
        assertArrayEquals(plainLarge, MediaCrypto.decrypt(cipherLarge.copyOf(), 0, key, singlePrepared, inPlace = true))

        // Unaligned start (skip = 13) crossing 3 x 16 KB boundaries + unaligned tail.
        val sliceStart = 13
        val sliceLen = 49_165
        assertArrayEquals(
            plainLarge.copyOfRange(sliceStart, sliceStart + sliceLen),
            MediaCrypto.decrypt(cipherLarge.copyOfRange(sliceStart, sliceStart + sliceLen), sliceStart.toLong(), key, singlePrepared),
        )

        // Multi-subsample layout with clear prefixes and non-zero encryptedOffset across >48 KB.
        val clear1 = ByteArray(11) { 0x11 }
        val clear2 = ByteArray(7) { 0x22 }
        val encPart1Len = 20_005
        val encPart2Len = totalSize - encPart1Len
        val subSource = clear1 + cipherLarge.copyOfRange(0, encPart1Len) + clear2 + cipherLarge.copyOfRange(encPart1Len, totalSize)
        val subExpected = clear1 + plainLarge.copyOfRange(0, encPart1Len) + clear2 + plainLarge.copyOfRange(encPart1Len, totalSize)
        val s1Start = clear1.size.toLong()
        val s1End = s1Start + encPart1Len
        val s2Start = s1End + clear2.size
        val s2End = s2Start + encPart2Len
        val subPrepared = MediaCrypto.Prepared(
            byteArrayOf(),
            listOf(
                MediaCrypto.Sample(s1Start, s1End, iv, 0L),
                MediaCrypto.Sample(s2Start, s2End, iv, encPart1Len.toLong()),
            ),
        )
        assertArrayEquals(subExpected, MediaCrypto.decrypt(subSource, 0, key, subPrepared))
        val subSliceStart = 16_389
        val subSliceLen = 33_000
        assertArrayEquals(
            subExpected.copyOfRange(subSliceStart, subSliceStart + subSliceLen),
            MediaCrypto.decrypt(subSource.copyOfRange(subSliceStart, subSliceStart + subSliceLen), subSliceStart.toLong(), key, subPrepared, inPlace = true),
        )
    }

    @Test fun malformedSaizSaioAnd64BitAuxOverflowFailClosedWithIOException() {
        val ftyp = box("ftyp", "isom0000".toByteArray())
        fun buildHeader(
            stsz: ByteArray,
            chunks: ByteArray,
            saiz: ByteArray,
            saio: ByteArray,
            trailingAux: ByteArray = iv.copyOf(8),
        ): ByteArray {
            val entry = box("encv", ByteArray(78) + box("sinf", box("frma", "avc1".toByteArray())))
            val stsd = box("stsd", ByteArray(4) + be32(1) + entry)
            val stsc = box("stsc", ByteArray(4) + be32(1) + be32(1) + be32(1) + be32(1))
            val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", stsd + stsz + stsc + chunks + saiz + saio)))) + box("free", trailingAux))
            return ftyp + moov
        }

        val stsz16 = box("stsz", ByteArray(4) + be32(16) + be32(1))
        val stco = box("stco", ByteArray(4) + be32(1) + be32(4096))

        // 0-byte saiz body
        assertThrows(IOException::class.java) {
            MediaCrypto.prepare(
                buildHeader(stsz16, stco, box("saiz", byteArrayOf()), box("saio", ByteArray(4) + be32(1) + be32(0))),
                key,
            )
        }
        // 0-byte saio body
        assertThrows(IOException::class.java) {
            MediaCrypto.prepare(
                buildHeader(stsz16, stco, box("saiz", ByteArray(4) + byteArrayOf(8) + be32(1)), box("saio", byteArrayOf())),
                key,
            )
        }
        // saio v1 64-bit aux = Long.MAX_VALUE - 4 with auxTotal = 16 (64-bit addition overflow)
        val saiz16 = box("saiz", ByteArray(4) + byteArrayOf(16) + be32(1))
        val saioV1Overflow = box("saio", byteArrayOf(1, 0, 0, 0) + be32(1) + be64(Long.MAX_VALUE - 4))
        assertThrows(IOException::class.java) {
            MediaCrypto.prepare(buildHeader(stsz16, stco, saiz16, saioV1Overflow), key)
        }
        // Overflowing subsample size (position = Long.MAX_VALUE - 16, length = 16, clear = 0, size = 0xFFFFFFFF)
        val co64Max = box("co64", ByteArray(4) + be32(1) + be64(Long.MAX_VALUE - 16))
        val auxOverflowSub = iv.copyOf(8) + byteArrayOf(0, 1) + byteArrayOf(0, 0) + byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte())
        val initialOverflow = buildHeader(stsz16, co64Max, saiz16, box("saio", ByteArray(4) + be32(1) + be32(0)), auxOverflowSub)
        val withOffsetOverflow = buildHeader(stsz16, co64Max, saiz16, box("saio", ByteArray(4) + be32(1) + be32(initialOverflow.size - auxOverflowSub.size)), auxOverflowSub)
        assertThrows(IOException::class.java) {
            MediaCrypto.prepare(withOffsetOverflow, key)
        }
        // Overflowing clear subsample length (clear = 100 > sample length 16)
        val auxClearOverflow = iv.copyOf(8) + byteArrayOf(0, 1) + byteArrayOf(0, 100) + be32(0)
        val initialClear = buildHeader(stsz16, stco, saiz16, box("saio", ByteArray(4) + be32(1) + be32(0)), auxClearOverflow)
        val withOffsetClear = buildHeader(stsz16, stco, saiz16, box("saio", ByteArray(4) + be32(1) + be32(initialClear.size - auxClearOverflow.size)), auxClearOverflow)
        assertThrows(IOException::class.java) {
            MediaCrypto.prepare(withOffsetClear, key)
        }
    }

    @Test fun bitwiseByteHelpersMatchByteBufferAndEnforceStrictBounds() {
        val sampleInts = intArrayOf(0, 1, -1, Int.MIN_VALUE, Int.MAX_VALUE, 0x01234567, 0x89ABCDEF.toInt())
        for (v in sampleInts) {
            val expectedLe = ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(v).array()
            val expectedBe = ByteBuffer.allocate(4).order(java.nio.ByteOrder.BIG_ENDIAN).putInt(v).array()
            assertArrayEquals(expectedLe, le32(v))
            assertArrayEquals(expectedBe, be32(v))
            assertEquals(v, expectedLe.i32(0, little = true))
            assertEquals(v, expectedBe.i32(0, little = false))
            assertEquals(v.toLong() and 0xFFFFFFFFL, expectedBe.u32(0))
        }
        val sampleLongs = longArrayOf(0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0123456789ABCDEFL, -0x123456789ABCDEF0L)
        for (v in sampleLongs) {
            val expectedLe = ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(v).array()
            val expectedBe = ByteBuffer.allocate(8).order(java.nio.ByteOrder.BIG_ENDIAN).putLong(v).array()
            assertArrayEquals(expectedLe, le64(v))
            assertEquals(v, expectedLe.i64(0, little = true))
            assertEquals(v, expectedBe.i64(0, little = false))
        }
        val small = ByteArray(7)
        assertThrows(IndexOutOfBoundsException::class.java) { small.i32(-1) }
        assertThrows(IndexOutOfBoundsException::class.java) { small.i32(4) }
        assertThrows(IndexOutOfBoundsException::class.java) { small.i32(Int.MAX_VALUE) }
        assertThrows(IndexOutOfBoundsException::class.java) { small.u32(4) }
        assertThrows(IndexOutOfBoundsException::class.java) { small.i64(0) }
        assertThrows(IndexOutOfBoundsException::class.java) { small.i64(-1) }

        assertTrue(isNumericId("0"))
        assertTrue(isNumericId("123456789012345678901234567890"))
        assertFalse(isNumericId(""))
        assertFalse(isNumericId("12345", minLen = 6))
        assertFalse(isNumericId("12a45"))
        assertTrue(isPositiveNumericId("1"))
        assertFalse(isPositiveNumericId("0"))
        assertFalse(isPositiveNumericId("0123"))

        val data = ByteArray(100) { it.toByte() }
        assertArrayEquals(data, readBoundedBytes(data.inputStream(), 100L, 1024))
        assertArrayEquals(data, readBoundedBytes(data.inputStream(), 200L, 1024))
        assertArrayEquals(data, readBoundedBytes(data.inputStream(), -1L, 1024))
        assertEquals(65, readBoundedBytes(data.inputStream(), 64L, 64).size)
    }

    @Test fun decryptIntoDecryptsSubsliceInPlaceWithoutTouchingSurroundingBytes() {
        val header = ByteArray(20) { (0xA0 + it).toByte() }
        val source = ByteArray(20) { 0x11 } + ByteArray(3) { 0x22 } + encrypted + ByteArray(12) { 0x33 }
        val expected = header + ByteArray(3) { 0x22 } + plain + ByteArray(12) { 0x33 }
        val prepared = MediaCrypto.Prepared(header, listOf(MediaCrypto.Sample(23, 87, iv)))

        val padBefore = 17
        val padAfter = 19
        for (start in listOf(0, 7, 19, 23, 30, 60)) {
            val len = minOf(45, source.size - start)
            val buf = ByteArray(padBefore + len + padAfter) { 0x5A }
            source.copyInto(buf, padBefore, start, start + len)
            MediaCrypto.decryptInto(buf, padBefore, len, start.toLong(), key, prepared)
            assertArrayEquals(
                "decryptInto mismatch at start=$start len=$len",
                expected.copyOfRange(start, start + len),
                buf.copyOfRange(padBefore, padBefore + len),
            )
            assertTrue("Bytes before bufferOffset must remain untouched", (0 until padBefore).all { buf[it] == 0x5A.toByte() })
            assertTrue("Bytes after bufferOffset+length must remain untouched", (padBefore + len until buf.size).all { buf[it] == 0x5A.toByte() })
        }
    }

    @Test fun flatPrimitivePreparedMatches12000SamplesFor8ByteCencAnd16ByteIv() {
        // 1. 12,000 samples across 2 interleaved tracks (out-of-order track offsets -> exercises primitive index sort!).
        val perTrack = 6_000
        val sampleLen = 32
        val ftyp = box("ftyp", "isom0000".toByteArray())
        fun buildTrack(startOffset: Int, stride: Int, ivSeed: Byte, auxOffset: Int): Pair<ByteArray, ByteArray> {
            val auxData = ByteArray(perTrack * 8) { idx ->
                val sampleIdx = idx / 8
                val byteIdx = idx % 8
                ((ivSeed.toInt() + sampleIdx * 7 + byteIdx * 13) and 0xFF).toByte()
            }
            val entry = box("encv", ByteArray(78) + box("sinf", box("frma", "hvc1".toByteArray())))
            val stsd = box("stsd", ByteArray(4) + be32(1) + entry)
            val stsz = box("stsz", ByteArray(4) + be32(sampleLen) + be32(perTrack))
            val stsc = box("stsc", ByteArray(4) + be32(1) + be32(1) + be32(1) + be32(1))
            val stcoBody = ByteBuffer.allocate(8 + perTrack * 4).apply {
                putInt(0)
                putInt(perTrack)
                for (i in 0 until perTrack) putInt(startOffset + i * stride)
            }.array()
            val stco = box("stco", stcoBody)
            val saiz = box("saiz", ByteArray(4) + byteArrayOf(8) + be32(perTrack))
            val saio = box("saio", ByteArray(4) + be32(1) + be32(auxOffset))
            val trak = box("trak", box("mdia", box("minf", box("stbl", stsd + stsz + stsc + stco + saiz + saio))))
            return trak to auxData
        }
        val dataBase = 1_000_000
        val (probeT1, aux1) = buildTrack(dataBase + sampleLen, sampleLen * 2, 0x11, 0)
        val (probeT2, aux2) = buildTrack(dataBase, sampleLen * 2, 0x77, 0)
        val probeHeader = ftyp + box("moov", probeT1 + probeT2 + box("free", aux1) + box("free", aux2))
        val aux2Off = probeHeader.size - aux2.size
        val aux1Off = aux2Off - 8 - aux1.size
        val (t1, _) = buildTrack(dataBase + sampleLen, sampleLen * 2, 0x11, aux1Off)
        val (t2, _) = buildTrack(dataBase, sampleLen * 2, 0x77, aux2Off)
        val header = ftyp + box("moov", t1 + t2 + box("free", aux1) + box("free", aux2))

        val prepared = MediaCrypto.prepare(header, key)
        assertEquals(12_000, prepared.sampleCount)
        assertEquals((dataBase + 12_000 * sampleLen).toLong(), prepared.maxSampleEnd())
        assertEquals(12_000, prepared.samples.size)
        // Verify sorted non-overlapping sample starts and exact AES-CTR decryption on spot samples across both tracks.
        val refCipher = Cipher.getInstance("AES/CTR/NoPadding")
        val secretKey = SecretKeySpec(key, "AES")
        for (idx in listOf(0, 1, 5999, 6000, 11998, 11999)) {
            val s = prepared.samples[idx]
            assertEquals((dataBase + idx * sampleLen).toLong(), s.start)
            val plainBytes = ByteArray(sampleLen) { ((idx + it * 5) and 0xFF).toByte() }
            refCipher.init(Cipher.ENCRYPT_MODE, secretKey, IvParameterSpec(s.iv))
            val encBytes = refCipher.doFinal(plainBytes)
            val dec = MediaCrypto.decrypt(encBytes, s.start, key, prepared)
            assertArrayEquals("Sample $idx mismatch", plainBytes, dec)
        }

        // 2. 16-byte non-zero low-64-bit IV with carry across 64-bit boundary via secondary constructor.
        val carryIv = hex("0102030405060708fffffffffffffffe")
        val payloadLen = 80
        val plainCarry = ByteArray(payloadLen) { ((it * 29 + 3) and 0xFF).toByte() }
        refCipher.init(Cipher.ENCRYPT_MODE, secretKey, IvParameterSpec(carryIv))
        val encCarry = refCipher.doFinal(plainCarry)
        val prep16 = MediaCrypto.Prepared(byteArrayOf(), listOf(MediaCrypto.Sample(100L, 100L + payloadLen, carryIv)))
        assertArrayEquals(carryIv, prep16.samples.single().iv)
        assertArrayEquals(plainCarry, MediaCrypto.decrypt(encCarry, 100L, key, prep16))
        // Unaligned slice crossing the 64-bit counter wrap (block +2 wraps low 64 bits -> increments high 64 bits!).
        assertArrayEquals(
            plainCarry.copyOfRange(29, 73),
            MediaCrypto.decrypt(encCarry.copyOfRange(29, 73), 129L, key, prep16),
        )
    }
}
