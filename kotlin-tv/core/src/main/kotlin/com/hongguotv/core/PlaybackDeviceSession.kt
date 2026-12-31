// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class PlaybackDeviceRegistrationException(cause: Throwable? = null) :
    IOException("播放设备注册失败，请稍后重试", cause)

/** Anonymous playback identity shared across repositories, with bounded renewal on empty responses. */
class PlaybackDeviceSession(
    private val clockNanos: () -> Long = System::nanoTime,
    private val register: (OkHttpClient) -> DeviceRegister.Registered? = { http ->
        val body = DeviceRegister.payload(VendorConstants.device)
        val headers = DeviceRegister.headers(body, VendorConstants.device)
        // Registration has no account cookies. Cancellation belongs to the requesting work scope.
        val transport = http.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
        var lastFailure: IOException? = null
        var registered: DeviceRegister.Registered? = null
        for (endpoint in DeviceRegister.urls()) {
            RequestScope.ensureActive()
            val request = Request.Builder().url(endpoint)
            headers.forEach { (key, value) -> request.header(key, value) }
            request.post(body.toRequestBody("application/octet-stream".toMediaType()))
            try {
                val parsed = RequestScope.execute(transport.newCall(request.build())) { response ->
                    if (!response.isSuccessful) {
                        throw HttpStatusException(
                            response.code,
                            response.header("Retry-After"),
                            "设备注册接口失败（HTTP ${response.code}）",
                        )
                    }
                    val respBody = response.body ?: throw IOException("设备注册接口响应为空")
                    val text = respBody.string()
                    if (text.isBlank()) throw IOException("设备注册接口返回空响应")
                    DeviceRegister.parse(text, response.headers("Set-Cookie"))
                }
                if (parsed != null) {
                    registered = parsed
                    break
                }
                lastFailure = IOException("设备注册未返回有效身份")
            } catch (error: IOException) {
                RequestScope.ensureActive()
                if (error is HttpStatusException && !NetworkRetry.isTransient(error)) throw error
                if (lastFailure == null) lastFailure = error
                else if (error !== lastFailure) lastFailure.addSuppressed(error)
            }
        }
        registered ?: if (lastFailure != null) throw lastFailure else null
    }
) {
    companion object {
        val shared = PlaybackDeviceSession()
        private const val MAX_PREWARMED = 2
        private val PREWARM_TTL_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(90)
        private val VALID_ID_REGEX = Regex("[1-9][0-9]{0,29}")
    }

    internal data class Profile(val values: Map<String, String>, val cookie: String)

    private val cdid = UUID.randomUUID().toString()
    private var ready: Profile? = null
    private val refreshNanos = java.util.ArrayDeque<Long>()
    private val prewarmLock = Any()
    private val prewarmed = java.util.ArrayDeque<Pair<Long, Profile>>(MAX_PREWARMED)
    private var prewarming = false

    private fun prunePrewarmedLocked(now: Long) {
        while (prewarmed.isNotEmpty() && now - prewarmed.first.first !in 0..PREWARM_TTL_NANOS) {
            prewarmed.removeFirst()
        }
    }

    fun hasPrewarmed(): Boolean = synchronized(prewarmLock) {
        prunePrewarmedLocked(clockNanos())
        prewarmed.isNotEmpty()
    }

    /**
     * Pre-registers up to [maxPrewarm] fresh one-time anonymous identities off the playback critical path
     * so subsequent [freshProfile] calls return in 0ms without reusing any prior identity.
     */
    fun prewarmFreshProfile(http: OkHttpClient, maxPrewarm: Int = MAX_PREWARMED) {
        val target = maxPrewarm.coerceIn(1, MAX_PREWARMED)
        synchronized(prewarmLock) {
            if (prewarming) return
            prunePrewarmedLocked(clockNanos())
            if (prewarmed.size >= target) return
            prewarming = true
        }
        try {
            while (true) {
                val needed = synchronized(prewarmLock) {
                    prunePrewarmedLocked(clockNanos())
                    prewarmed.size < target
                }
                if (!needed) break
                val registered = runCatching { registerFresh(http) }.getOrNull() ?: break
                synchronized(prewarmLock) {
                    val now = clockNanos()
                    prunePrewarmedLocked(now)
                    if (prewarmed.size < MAX_PREWARMED) {
                        prewarmed.addLast(now to registered)
                    }
                }
            }
        } finally {
            synchronized(prewarmLock) { prewarming = false }
        }
    }

    @Synchronized
    internal fun refresh(http: OkHttpClient, rejected: Profile): Profile {
        val current = profile(http)
        if (current !== rejected) return current
        val now = clockNanos()
        while (refreshNanos.isNotEmpty() && now - refreshNanos.first >= java.util.concurrent.TimeUnit.MINUTES.toNanos(1)) refreshNanos.removeFirst()
        if (refreshNanos.size >= 6 || refreshNanos.peekLast()?.let { now - it < java.util.concurrent.TimeUnit.SECONDS.toNanos(5) } == true) return current
        ready = null
        return try {
            profile(http).also { refreshNanos.addLast(now) }
        } catch (error: IOException) {
            ready = current
            RequestScope.ensureActive()
            current
        }
    }

    @Synchronized
    internal fun profile(http: OkHttpClient): Profile {
        ready?.let {
            return it
        }
        return freshProfile(http).also { ready = it }
    }

    // Playback identities may be consumed by one model request; account sessions keep profile().
    internal fun freshProfile(http: OkHttpClient): Profile {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("播放请求已取消")
        val cached = synchronized(prewarmLock) {
            prunePrewarmedLocked(clockNanos())
            if (prewarmed.isNotEmpty()) prewarmed.removeFirst().second else null
        }
        if (cached != null) return cached
        return registerFresh(http)
    }

    private fun registerFresh(http: OkHttpClient): Profile {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("播放请求已取消")
        val device =
            try {
                register(http) ?: throw PlaybackDeviceRegistrationException()
            } catch (error: InterruptedIOException) {
                throw error
            } catch (error: IOException) {
                throw PlaybackDeviceRegistrationException(error)
            }
        if (!VALID_ID_REGEX.matches(device.deviceId) || !VALID_ID_REGEX.matches(device.installId))
            throw PlaybackDeviceRegistrationException()
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("播放请求已取消")
        return Profile(
                VendorConstants.device +
                    mapOf(
                        "device_id" to device.deviceId,
                        "iid" to device.installId,
                        "cdid" to cdid,
                    ),
                device.cookies
                    .filterKeys {
                        it in setOf("install_id", "ttreq", "store-region", "store-region-src")
                    }
                    .entries
                    .joinToString("; ") { (name, value) -> "$name=$value" },
            )
    }
}
