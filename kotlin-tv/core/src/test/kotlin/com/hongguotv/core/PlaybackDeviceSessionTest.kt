package com.hongguotv.core

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class PlaybackDeviceSessionTest {
    private val model =
        """{"data":{"123":{"video_model":{"video_list":[{"main_url":"https://example.test/video","video_meta":{"definition":"720p","codec_type":"h264","vwidth":720,"vheight":1280},"encrypt_info":{"encrypt":false}}]}}}}"""

    @Test
    fun registrationBusinessRejectionCannotBeAcceptedWithDeviceIds() {
        assertNull(DeviceRegister.parse("""{"code":1,"device_id":"333","install_id":"444"}"""))
        assertNotNull(DeviceRegister.parse("""{"code":0,"device_id":"333","install_id":"444"}"""))
    }

    @Test
    fun registersBeforeEachPlaybackWithoutSendingCookiesToPlayer() {
        var registrations = 0
        var models = 0
        val requests = mutableListOf<okhttp3.Request>()
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val request = chain.request()
                    val registration = request.url.encodedPath == "/service/2/device_register/"
                    val body =
                        if (registration) {
                            registrations++
                            assertNull(request.header("Cookie"))
                            assertNull(request.header("x-gorgon"))
                            """{"device_id":"333","install_id":"444"}"""
                        } else {
                            requests += request
                            assertEquals("333", request.url.queryParameter("device_id"))
                            assertEquals("444", request.url.queryParameter("iid"))
                            assertNull(request.header("Cookie"))
                            if (++models == 1) "" else model
                        }
                    Response.Builder()
                        .request(request)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("fixture")
                        .apply {
                            if (registration) addHeader("Set-Cookie", "ttreq=test-only; Path=/")
                        }
                        .body(body.toResponseBody())
                        .build()
                }
                .build()
        val session = PlaybackDeviceSession()
        ContentRepository(http, playbackSession = session).stream("123")
        ContentRepository(http, playbackSession = session).stream("123")
        assertEquals(3, registrations)
        assertEquals(3, models)
        assertEquals(1, requests.map { it.url.queryParameter("cdid") }.distinct().size)
    }

    @Test
    fun concurrentCallersRegisterOnlyOnceAndKeepOneProfile() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val session = PlaybackDeviceSession {
            calls.incrementAndGet()
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            DeviceRegister.Registered("333", "444")
        }
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first =
                pool.submit<PlaybackDeviceSession.Profile> { session.profile(OkHttpClient()) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second =
                pool.submit<PlaybackDeviceSession.Profile> { session.profile(OkHttpClient()) }
            release.countDown()
            assertSame(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))
            assertEquals(1, calls.get())
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun rejectedRegistrationNeverRequestsPlaybackWithRandomIds() {
        var models = 0
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    models++
                    error("Playback must not be requested")
                }
                .build()
        for (registered in
            listOf(
                null,
                DeviceRegister.Registered("0", "444"),
                DeviceRegister.Registered("333", "bad"),
            )) {
            val repo =
                ContentRepository(http, playbackSession = PlaybackDeviceSession { registered })
            assertThrows(PlaybackDeviceRegistrationException::class.java) {
                repo.stream("123")
            }
        }
        assertEquals(0, models)
    }

    @Test
    fun registrationFailureCanBeRetriedButSuccessfulIdentityNeverRotates() {
        var calls = 0
        val session = PlaybackDeviceSession {
            if (++calls == 1) throw IOException("test-only")
            DeviceRegister.Registered(
                "333",
                "444",
                cookies = mapOf("ttreq" to "test-only", "sessionid" to "excluded"),
            )
        }
        val http = OkHttpClient()
        assertThrows(PlaybackDeviceRegistrationException::class.java) { session.profile(http) }
        val profile = session.profile(http)
        assertEquals("ttreq=test-only", profile.cookie)
        assertSame(profile, session.profile(http))
        assertEquals(2, calls)
    }

    @Test
    fun failedRenewalKeepsThePreviouslyRegisteredIdentity() {
        var calls = 0
        val session = PlaybackDeviceSession {
            if (++calls == 1) DeviceRegister.Registered("333", "444") else throw IOException("registration failed")
        }
        val http = OkHttpClient()
        val original = session.profile(http)
        assertSame(original, session.refresh(http, original))
        assertSame(original, session.profile(http))
        assertEquals(2, calls)
    }

    @Test
    fun cancelledRenewalKeepsThePreviousIdentityAndStopsTheRequest() {
        var calls = 0
        val scope = RequestScope()
        val session = PlaybackDeviceSession {
            if (++calls == 1) DeviceRegister.Registered("333", "444")
            else { scope.cancel(); throw IOException("registration cancelled") }
        }
        val http = OkHttpClient()
        val original = session.profile(http)
        assertThrows(IOException::class.java) { scope.run { session.refresh(http, original) } }
        assertSame(original, session.profile(http))
    }

    @Test
    fun renewalsCanRecoverWithinAMinuteButRemainBounded() {
        var time = 0L
        var calls = 0
        val session = PlaybackDeviceSession(clockNanos = { time }) {
            calls++
            DeviceRegister.Registered((100 + calls).toString(), (200 + calls).toString())
        }
        val http = OkHttpClient()
        val first = session.refresh(http, session.profile(http))
        time = TimeUnit.SECONDS.toNanos(4)
        assertSame(first, session.refresh(http, first))
        time = TimeUnit.SECONDS.toNanos(5)
        val second = session.refresh(http, first)
        assertNotSame(first, second)
        time = TimeUnit.SECONDS.toNanos(10)
        val third = session.refresh(http, second)
        assertNotSame(second, third)
        time = TimeUnit.SECONDS.toNanos(15)
        val fourth = session.refresh(http, third)
        assertNotSame(third, fourth)
        time = TimeUnit.SECONDS.toNanos(20)
        val fifth = session.refresh(http, fourth)
        assertNotSame(fourth, fifth)
        time = TimeUnit.SECONDS.toNanos(25)
        val sixth = session.refresh(http, fifth)
        assertNotSame(fifth, sixth)
        time = TimeUnit.SECONDS.toNanos(30)
        assertSame(sixth, session.refresh(http, sixth))
        assertEquals(7, calls)
        time = TimeUnit.SECONDS.toNanos(60)
        assertNotSame(sixth, session.refresh(http, sixth))
        assertEquals(8, calls)
    }

    @Test
    fun cancelledScopeDoesNotSendOrCacheRegistration() {
        var registrations = 0
        val http =
            OkHttpClient.Builder()
                .addInterceptor { chain ->
                    registrations++
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("fixture")
                        .body("""{"device_id":"333","install_id":"444"}""".toResponseBody())
                        .build()
                }
                .build()
        val session = PlaybackDeviceSession()
        val scope = RequestScope()
        scope.cancel()
        assertThrows(IOException::class.java) { scope.run { session.profile(http) } }
        assertEquals(0, registrations)
        session.profile(http)
        assertEquals(1, registrations)
    }

    @Test
    fun prewarmedFreshProfileIsConsumedOnceWithoutBlockingNextPlayback() {
        var calls = 0
        val session = PlaybackDeviceSession {
            calls++
            DeviceRegister.Registered((200 + calls).toString(), (300 + calls).toString())
        }
        val http = OkHttpClient()
        // Prewarm tops up the 2-slot anonymous identity queue.
        session.prewarmFreshProfile(http)
        assertEquals(2, calls)
        // Two back-to-back freshProfile() calls consume the 2 distinct prewarmed identities with 0 extra registrations.
        val first = session.freshProfile(http)
        val second = session.freshProfile(http)
        assertEquals("201", first.values["device_id"])
        assertEquals("202", second.values["device_id"])
        assertEquals(2, calls)
        // A third consumption registers a brand-new anonymous identity.
        val third = session.freshProfile(http)
        assertEquals("203", third.values["device_id"])
        assertEquals(3, calls)
    }

    @Test
    fun twoSlotPrewarmTopsUpPrunesExpiredAndNeverBlocksFreshProfile() {
        val clock = AtomicLong(0L)
        val calls = AtomicInteger()
        val prewarmSlowEntered = CountDownLatch(1)
        val releasePrewarm = CountDownLatch(1)
        var blockOnCall = -1
        val session = PlaybackDeviceSession(clockNanos = { clock.get() }) {
            val n = calls.incrementAndGet()
            if (n == blockOnCall) {
                prewarmSlowEntered.countDown()
                check(releasePrewarm.await(5, TimeUnit.SECONDS))
            }
            DeviceRegister.Registered((400 + n).toString(), (500 + n).toString())
        }
        val http = OkHttpClient()

        // Initial prewarm fills 2 slots; repeated prewarm while fresh performs 0 extra registrations.
        session.prewarmFreshProfile(http)
        assertEquals(2, calls.get())
        clock.addAndGet(TimeUnit.SECONDS.toNanos(10))
        session.prewarmFreshProfile(http)
        assertEquals(2, calls.get())

        // Consuming 1 slot then prewarming registers exactly 1 to top back up to 2.
        assertEquals("401", session.freshProfile(http).values["device_id"])
        session.prewarmFreshProfile(http)
        assertEquals(3, calls.get())

        // Advance past 90s TTL for slot "402" (created at t=0) while keeping "403" (created at t=10s) valid.
        clock.set(TimeUnit.SECONDS.toNanos(95))
        assertEquals("403", session.freshProfile(http).values["device_id"])
        assertEquals(3, calls.get())

        // While prewarmFreshProfile() is blocked in-flight, freshProfile() must NOT wait on prewarmLock.
        blockOnCall = 4
        val pool = Executors.newFixedThreadPool(2)
        try {
            val prewarmFuture = pool.submit { session.prewarmFreshProfile(http) }
            assertTrue(prewarmSlowEntered.await(5, TimeUnit.SECONDS))
            val immediate = pool.submit<PlaybackDeviceSession.Profile> { session.freshProfile(http) }.get(2, TimeUnit.SECONDS)
            assertEquals("405", immediate.values["device_id"])
            releasePrewarm.countDown()
            prewarmFuture.get(2, TimeUnit.SECONDS)
        } finally {
            releasePrewarm.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun freshProfileDoesNotBlockBehindConcurrentFreshProfileOrProfileLock() {
        val calls = AtomicInteger()
        val slowEntered = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)
        val session = PlaybackDeviceSession {
            val n = calls.incrementAndGet()
            if (n == 1) {
                slowEntered.countDown()
                check(releaseSlow.await(5, TimeUnit.SECONDS))
            }
            DeviceRegister.Registered((500 + n).toString(), (600 + n).toString())
        }
        val http = OkHttpClient()
        val pool = Executors.newFixedThreadPool(3)
        try {
            val slowFresh = pool.submit<PlaybackDeviceSession.Profile> { session.freshProfile(http) }
            assertTrue(slowEntered.await(5, TimeUnit.SECONDS))

            // While slow freshProfile() is in-flight, profile() and a second freshProfile() must not block.
            val sharedProfile = pool.submit<PlaybackDeviceSession.Profile> { session.profile(http) }.get(2, TimeUnit.SECONDS)
            val concurrentFresh = pool.submit<PlaybackDeviceSession.Profile> { session.freshProfile(http) }.get(2, TimeUnit.SECONDS)
            assertNotEquals(sharedProfile.values["device_id"], concurrentFresh.values["device_id"])
            assertSame(sharedProfile, session.profile(http))

            releaseSlow.countDown()
            val firstFresh = slowFresh.get(2, TimeUnit.SECONDS)
            assertEquals(3, setOf(firstFresh.values["device_id"], sharedProfile.values["device_id"], concurrentFresh.values["device_id"]).size)
        } finally {
            releaseSlow.countDown()
            pool.shutdownNow()
        }

        // prewarmFreshProfile() reads clock inside prewarmLock so concurrent clock advances never wipe fresh slots.
        val clock = AtomicLong(0L)
        val prewarmCalls = AtomicInteger()
        val prewarmSession = PlaybackDeviceSession(clockNanos = { clock.get() }) {
            val n = prewarmCalls.incrementAndGet()
            clock.addAndGet(TimeUnit.SECONDS.toNanos(10))
            DeviceRegister.Registered((700 + n).toString(), (800 + n).toString())
        }
        prewarmSession.prewarmFreshProfile(http)
        assertEquals(2, prewarmCalls.get())
        // Subsequent prewarm while slots are fresh (within 90s) must keep existing slots without re-registering.
        clock.addAndGet(TimeUnit.SECONDS.toNanos(5))
        prewarmSession.prewarmFreshProfile(http)
        assertEquals(2, prewarmCalls.get())
        assertEquals("701", prewarmSession.freshProfile(http).values["device_id"])
        assertEquals("702", prewarmSession.freshProfile(http).values["device_id"])
        assertEquals(2, prewarmCalls.get())
        val next = prewarmSession.freshProfile(http)
        assertEquals("703", next.values["device_id"])
        assertEquals(3, prewarmCalls.get())
    }

    @Test
    fun failedRenewalsDoNotConsumeMinuteRefreshBudgetOrCooldown() {
        var calls = 0
        val session = PlaybackDeviceSession(clockNanos = { 0L }) {
            calls++
            when (calls) {
                1 -> DeviceRegister.Registered("101", "201")
                in 2..7 -> throw IOException("transient failure #$calls")
                else -> DeviceRegister.Registered("109", "209")
            }
        }
        val http = OkHttpClient()
        val initial = session.profile(http)
        assertEquals("101", initial.values["device_id"])

        // 6 consecutive failed renewals at t=0s must keep original profile without burning the 6/min budget or 5s cooldown.
        repeat(6) {
            assertSame(initial, session.refresh(http, initial))
        }
        // 7th attempt (still at t=0s) must succeed immediately!
        val renewed = session.refresh(http, initial)
        assertEquals("109", renewed.values["device_id"])
        assertEquals(8, calls)
    }

    @Test
    fun hasPrewarmedPrunesExpiredAndPrewarmFreshProfileHonorsMaxPrewarmOne() {
        val clock = AtomicLong(0L)
        val calls = AtomicInteger()
        val session = PlaybackDeviceSession(clockNanos = { clock.get() }) {
            val n = calls.incrementAndGet()
            DeviceRegister.Registered((800 + n).toString(), (900 + n).toString())
        }
        val http = OkHttpClient()

        assertFalse(session.hasPrewarmed())

        // maxPrewarm = 1 registers exactly 1 slot and reports hasPrewarmed() == true.
        session.prewarmFreshProfile(http, maxPrewarm = 1)
        assertEquals(1, calls.get())
        assertTrue(session.hasPrewarmed())

        // Second call with maxPrewarm = 1 is a no-op while 1 fresh slot exists.
        session.prewarmFreshProfile(http, maxPrewarm = 1)
        assertEquals(1, calls.get())

        // Default maxPrewarm = 2 tops up by exactly 1 slot.
        session.prewarmFreshProfile(http)
        assertEquals(2, calls.get())
        assertTrue(session.hasPrewarmed())

        // Consuming both slots empties prewarmed cleanly.
        assertEquals("801", session.freshProfile(http).values["device_id"])
        assertTrue(session.hasPrewarmed())
        assertEquals("802", session.freshProfile(http).values["device_id"])
        assertFalse(session.hasPrewarmed())

        // Expired slot is pruned by hasPrewarmed().
        session.prewarmFreshProfile(http, maxPrewarm = 1)
        assertEquals(3, calls.get())
        assertTrue(session.hasPrewarmed())
        clock.addAndGet(TimeUnit.SECONDS.toNanos(91))
        assertFalse(session.hasPrewarmed())
    }
}
