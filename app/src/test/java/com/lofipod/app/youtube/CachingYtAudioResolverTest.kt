package com.lofipod.app.youtube

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** Cache TTL math, single flight, negative cache, generation and
 *  interrupt behaviour of [CachingYtAudioResolver]. */
class CachingYtAudioResolverTest {

    private val clock = AtomicLong(1_000_000_000L)
    private val pool = Executors.newCachedThreadPool()
    private val health = YouTubeHealth(clock = { clock.get() })

    @After fun tearDown() {
        pool.shutdownNow()
    }

    private fun audio(
        id: String = "SynthVid001",
        url: String = "https://rr1---sn-x.googlevideo.com/v?id=$id&n2=${clock.get()}",
        expiresAt: Long = clock.get() + 6 * HOUR,
    ) = ResolvedAudio(
        videoId = id, url = url, itag = 140, mimeType = "audio/mp4", contentLength = 1000L,
        approxDurationMs = 1L, lengthSeconds = 1L, expiresAtMs = expiresAt,
        userAgent = "UA", client = "visionos", resolvedAtMs = clock.get(),
    )

    private fun resolver(fetch: (String) -> ResolvedAudio) =
        CachingYtAudioResolver(fetcher = fetch, health = health, clock = { clock.get() }, executor = pool)

    @Test fun validUntilIsMinOfExpiryMarginAndFiveHours() {
        val t = clock.get()
        assertEquals(t + 5 * HOUR, CachingYtAudioResolver.validUntil(audio(expiresAt = t + 6 * HOUR)))
        assertEquals(t + HOUR - 15 * MINUTE, CachingYtAudioResolver.validUntil(audio(expiresAt = t + HOUR)))
    }

    @Test fun cachesUntilFiveHoursThenRefetches() {
        val calls = AtomicInteger()
        val r = resolver { calls.incrementAndGet(); audio() }
        r.resolveBlocking("SynthVid001")
        clock.addAndGet(5 * HOUR - 1)
        r.resolveBlocking("SynthVid001")
        assertEquals(1, calls.get())
        clock.addAndGet(1)
        r.resolveBlocking("SynthVid001")
        assertEquals(2, calls.get())
    }

    @Test fun shortExpiryUsesFifteenMinuteMargin() {
        val calls = AtomicInteger()
        val r = resolver { calls.incrementAndGet(); audio(expiresAt = clock.get() + HOUR) }
        r.resolveBlocking("SynthVid001")
        clock.addAndGet(45 * MINUTE - 1)
        r.resolveBlocking("SynthVid001")
        assertEquals(1, calls.get())
        clock.addAndGet(1)
        r.resolveBlocking("SynthVid001")
        assertEquals(2, calls.get())
    }

    @Test fun concurrentCallersShareOneFetch() {
        val calls = AtomicInteger()
        val release = CountDownLatch(1)
        val r = resolver {
            calls.incrementAndGet()
            release.await(5, TimeUnit.SECONDS)
            audio()
        }
        val n = 8
        val started = CountDownLatch(n)
        val results = arrayOfNulls<ResolvedAudio>(n)
        val threads = (0 until n).map { i ->
            Thread {
                started.countDown()
                results[i] = r.resolveBlocking("SynthVid001")
            }.apply { start() }
        }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        Thread.sleep(100)  // let every caller park on the shared future
        release.countDown()
        threads.forEach { it.join(5_000) }
        assertEquals(1, calls.get())
        results.forEach { assertSame(results[0], it) }
    }

    @Test fun terminalFailuresAreNegativeCachedNetworkIsNot() {
        val calls = AtomicInteger()
        val r = resolver { calls.incrementAndGet(); throw YtError.Unavailable("removed") }
        repeat(3) {
            try {
                r.resolveBlocking("SynthVid001"); fail()
            } catch (e: YtError.Unavailable) {
                // expected
            }
        }
        assertEquals(1, calls.get())
        clock.addAndGet(CachingYtAudioResolver.NEGATIVE_TTL_MS)
        runCatching { r.resolveBlocking("SynthVid001") }
        assertEquals(2, calls.get())

        val netCalls = AtomicInteger()
        val r2 = resolver { netCalls.incrementAndGet(); throw YtError.Network("offline") }
        repeat(3) { runCatching { r2.resolveBlocking("SynthVid002") } }
        assertEquals(3, netCalls.get())
    }

    @Test fun serverErrorIsNotNegativeCached() {
        val calls = AtomicInteger()
        val r = resolver { calls.incrementAndGet(); throw YtError.ServerError("player HTTP 503 on 3 tries", "visionos", 503) }
        repeat(3) { runCatching { r.resolveBlocking("SynthVid001") } }
        assertEquals(3, calls.get())
    }

    @Test fun successfulResolveKeepsStreamRefusalButDeliveredBytesClearIt() {
        val r = resolver { audio(id = it) }
        health.recordStreamRefused("SynthVid001", "play", 403)
        r.resolveBlocking("SynthVid001")
        assertEquals("recent_stream_refused", health.autoDownloadBlockReason("SynthVid001"))
        r.reportDelivered("SynthVid001")
        assertEquals(null, health.autoDownloadBlockReason("SynthVid001"))
    }

    @Test fun nonYtErrorsAreClassified() {
        val r = resolver { throw java.net.SocketTimeoutException("timeout") }
        try {
            r.resolveBlocking("SynthVid001"); fail()
        } catch (e: YtError.Network) {
            // expected
        }
        val r2 = resolver { throw IllegalStateException("shape") }
        try {
            r2.resolveBlocking("SynthVid002"); fail()
        } catch (e: YtError.ExtractionBroken) {
            // expected
        }
    }

    @Test fun invalidateDropsTheFailedUrlButKeepsAFreshOne() {
        val calls = AtomicInteger()
        val r = resolver { calls.incrementAndGet(); audio(url = "https://rr1---sn-x.googlevideo.com/v?k=${calls.get()}") }
        val first = r.resolveBlocking("SynthVid001")
        r.invalidate("SynthVid001", failedUrl = first.url)
        val second = r.resolveBlocking("SynthVid001")
        assertEquals(2, calls.get())
        // A second loader reporting the OLD url right after the refresh
        // must not throw the fresh one away.
        r.invalidate("SynthVid001", failedUrl = first.url)
        assertSame(second, r.resolveBlocking("SynthVid001"))
        assertEquals(2, calls.get())
        // ...but an old entry goes regardless of the URL it is compared to.
        clock.addAndGet(CachingYtAudioResolver.FRESH_GUARD_MS)
        r.invalidate("SynthVid001", failedUrl = "https://elsewhere.googlevideo.com/x")
        r.resolveBlocking("SynthVid001")
        assertEquals(3, calls.get())
        r.invalidate("SynthVid001")
        r.resolveBlocking("SynthVid001")
        assertEquals(4, calls.get())
    }

    @Test fun clearDuringFetchDoesNotCacheTheOldNetworksUrl() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val r = resolver {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            audio()
        }
        val t = Thread { r.resolveBlocking("SynthVid001") }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        r.clear()
        release.countDown()
        t.join(5_000)
        r.resolveBlocking("SynthVid001")
        assertEquals(2, calls.get())
        assertEquals(1, r.cachedUrlCount())
    }

    @Test fun interruptedWaiterGetsInterruptedIoButFetchStillCaches() {
        val calls = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val r = resolver {
            calls.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            audio()
        }
        val thrown = AtomicReference<Throwable?>()
        val waiter = Thread {
            try {
                r.resolveBlocking("SynthVid001")
            } catch (t: Throwable) {
                thrown.set(t)
            }
        }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        waiter.interrupt()
        waiter.join(5_000)
        assertTrue(thrown.get() is InterruptedIOException)
        release.countDown()
        // The shared fetch completes and fills the cache for the next open.
        val deadline = System.currentTimeMillis() + 5_000
        while (r.cachedUrlCount() == 0 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        r.resolveBlocking("SynthVid001")
        assertEquals(1, calls.get())
    }

    @Test fun successAndFailureReachHealth() {
        val r = resolver { id -> if (id == "SynthVid001") audio() else throw YtError.GeoBlocked("geo") }
        r.resolveBlocking("SynthVid001")
        runCatching { r.resolveBlocking("SynthVid002") }
        val f = health.lastFailure("SynthVid002", maxAgeMs = 1_000)
        assertEquals(YtFailureKind.GEO_BLOCKED, f?.kind)
        assertEquals(null, health.lastFailure("SynthVid001", maxAgeMs = 1_000))
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
