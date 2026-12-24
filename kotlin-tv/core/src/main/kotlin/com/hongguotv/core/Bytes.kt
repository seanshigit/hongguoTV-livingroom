// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.digests.SM3Digest

private val HEX_DIGITS = charArrayOf('0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f')
internal fun Byte.u() = toInt() and 255
internal fun isNumericId(value: String, minLen: Int = 1, maxLen: Int = 30): Boolean {
    val n = value.length
    if (n !in minLen..maxLen) return false
    for (i in 0 until n) {
        val c = value[i]
        if (c < '0' || c > '9') return false
    }
    return true
}
internal fun isPositiveNumericId(value: String, maxLen: Int = 30): Boolean {
    val n = value.length
    if (n !in 1..maxLen) return false
    val first = value[0]
    if (first < '1' || first > '9') return false
    for (i in 1 until n) {
        val c = value[i]
        if (c < '0' || c > '9') return false
    }
    return true
}
internal class DirectByteArrayOutputStream(initialCapacity: Int) : ByteArrayOutputStream(initialCapacity) {
    fun toUtf8String(): String = String(buf, 0, count, Charsets.UTF_8)
    fun toExactByteArray(): ByteArray = if (count == buf.size) buf else buf.copyOf(count)
}
internal fun readBoundedBytes(input: InputStream, contentLength: Long, maxBytes: Int): ByteArray {
    if (contentLength in 1..maxBytes.toLong()) {
        val expected = contentLength.toInt()
        val exact = ByteArray(expected)
        var total = 0
        while (total < expected) {
            val n = input.read(exact, total, expected - total)
            if (n < 0) return exact.copyOf(total)
            total += n
        }
        val extra = input.read()
        if (extra < 0) return exact
        val out = DirectByteArrayOutputStream(minOf(maxBytes + 1, expected + 8192))
        out.write(exact, 0, total)
        out.write(extra)
        val buffer = ByteArray(8192)
        while (out.size() <= maxBytes) {
            val n = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toExactByteArray()
    }
    val out = DirectByteArrayOutputStream(minOf(maxBytes, 32768).coerceAtLeast(1024))
    val buffer = ByteArray(8192)
    while (out.size() <= maxBytes) {
        val n = input.read(buffer, 0, minOf(buffer.size, maxBytes + 1 - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toExactByteArray()
}
internal fun hex(value: String): ByteArray {
    require(value.length % 2 == 0)
    return ByteArray(value.length / 2) { value.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
internal fun ByteArray.hex(): String {
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = HEX_DIGITS[v ushr 4]
        out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return String(out)
}
internal fun decode64(s: String): ByteArray = Base64.getDecoder().decode(s.replace('-', '+').replace('_', '/'))
internal fun ByteArray.base64(): String = Base64.getEncoder().encodeToString(this)
internal fun le32(n: Int): ByteArray = byteArrayOf(
    (n and 0xFF).toByte(),
    ((n ushr 8) and 0xFF).toByte(),
    ((n ushr 16) and 0xFF).toByte(),
    ((n ushr 24) and 0xFF).toByte(),
)
internal fun be32(n: Int): ByteArray = byteArrayOf(
    ((n ushr 24) and 0xFF).toByte(),
    ((n ushr 16) and 0xFF).toByte(),
    ((n ushr 8) and 0xFF).toByte(),
    (n and 0xFF).toByte(),
)
internal fun le64(n: Long): ByteArray = byteArrayOf(
    (n and 0xFFL).toByte(),
    ((n ushr 8) and 0xFFL).toByte(),
    ((n ushr 16) and 0xFFL).toByte(),
    ((n ushr 24) and 0xFFL).toByte(),
    ((n ushr 32) and 0xFFL).toByte(),
    ((n ushr 40) and 0xFFL).toByte(),
    ((n ushr 48) and 0xFFL).toByte(),
    ((n ushr 56) and 0xFFL).toByte(),
)
internal fun ByteArray.i32(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int
internal fun ByteArray.u32(at: Int) = i32(at).toLong() and 0xffffffffL
internal fun ByteArray.i64(at: Int, little: Boolean = false) = ByteBuffer.wrap(this, at, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long
internal fun digest(algorithm: String, value: ByteArray): ByteArray = MessageDigest.getInstance(algorithm).digest(value)
internal fun sm3(value: ByteArray): ByteArray = SM3Digest().let { d -> d.update(value, 0, value.size); ByteArray(32).also { d.doFinal(it, 0) } }
internal fun aes(mode: String, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/$mode/NoPadding").run {
    init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv)); doFinal(data)
}
internal fun xor(a: ByteArray, b: ByteArray) = ByteArray(a.size) { (a[it].u() xor b[it % b.size].u()).toByte() }
internal fun rol(v: Int, n: Int) = Integer.rotateLeft(v, n)
internal fun ror(v: Int, n: Int) = Integer.rotateRight(v, n)
