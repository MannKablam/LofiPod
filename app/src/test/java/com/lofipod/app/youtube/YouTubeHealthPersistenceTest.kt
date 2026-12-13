package com.lofipod.app.youtube

import com.lofipod.app.youtube.YouTubeHealth.StreamSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * Stream-level health survives a process restart: the codec, the pruning
 * applied on the way in, and a new [YouTubeHealth] seeded from what the
 * previous one persisted starting out in the same state.
 */
class YouTubeHealthPersistenceTest {

    private val clock = AtomicLong(5_000_000_000L)
    private val events = mutableListOf<Pair<String, String>>()
    private val written = mutableListOf<StreamSnapshot>()

    private fun health(seed: StreamSnapshot? = null) = YouTubeHealth(
        clock = { clock.get() },
        sink = { i, d -> events += i to d },
        seed = seed,
        persist = { written += it },
    )

    /** What a cold start reads back: the last write, through the codec. */
    private fun coldStart(): YouTubeHealth = health(StreamSnapshot.decode(written.last().encode()))

    private fun ok(h: YouTubeHealth, id: String) = h.recordSuccess(
        ResolvedAudio(id, "https://x.googlevideo.com/v", 140, "audio/mp4", 1, 1, 1, Long.MAX_VALUE, "UA", "visionos", clock.get()),
        elapsedMs = 42,
    )

    // --- codec ----------------------------------------------------------

    @Test fun codecRoundTrips() {
        val s = StreamSnapshot(
            refusedAt = mapOf("SynthVid001" to 10L, "Synth-Vid_2" to 20L),
            churnAt = mapOf("SynthVid003" to 30L),
            breakerOpenedAtMs = 40L,
            cooldownUntilMs = 50L,
        )
        assertEquals(s, StreamSnapshot.decode(s.encode()))
        assertEquals(StreamSnapshot(), StreamSnapshot.decode(StreamSnapshot().encode()))
        assertTrue(StreamSnapshot().isEmpty)
        assertFalse(s.isEmpty)
    }

    @Test fun decodeRejectsForeignTextAndSkipsBadLines() {
        assertNull(StreamSnapshot.decode(null))
        assertNull(StreamSnapshot.decode(""))
        assertNull(StreamSnapshot.decode("{\"breaker\":1}"))
        val text = listOf(
            "yth1",
            "b notanumber",
            "u 99",
            "r SynthVid001 123",
            "r short 5",                                  // not a video id
            "r https://x.googlevideo.com/v?ip=1 7",       // never a URL
            "c SynthVid002",                              // missing time
            "z SynthVid003 1",                            // unknown tag
            "",
        ).joinToString("\n")
        val s = StreamSnapshot.decode(text)!!
        assertEquals(mapOf("SynthVid001" to 123L), s.refusedAt)
        assertTrue(s.churnAt.isEmpty())
        assertEquals(0L, s.breakerOpenedAtMs)
        assertEquals(99L, s.cooldownUntilMs)
    }

    @Test fun encodedFormHoldsIdsAndTimesOnly() {
        val h = health()
        h.recordStreamRefused("SynthVid001", "download", 403)
        val text = written.last().encode()
        assertTrue(text.contains("SynthVid001"))
        assertFalse(text.contains("googlevideo"))
        assertFalse(text.contains("http"))
    }

    @Test fun prunedDropsAgedFutureAndExpired() {
        val now = clock.get()
        val window = YouTubeHealth.BREAKER_WINDOW_MS
        val s = StreamSnapshot(
            refusedAt = mapOf(
                "SynthVid001" to now - 1_000,                               // in force
                "SynthVid002" to now - window - 1,                          // aged out
                "SynthVid003" to now + YouTubeHealth.CLOCK_SLACK_MS + 1,    // clock went back
            ),
            churnAt = mapOf("SynthVid004" to now - window + 1),
            breakerOpenedAtMs = now - 10 * window,                          // breaker never ages
            cooldownUntilMs = now - 1,                                      // over
        ).pruned(now)
        assertEquals(setOf("SynthVid001"), s.refusedAt.keys)
        assertEquals(setOf("SynthVid004"), s.churnAt.keys)
        assertEquals(now - 10 * window, s.breakerOpenedAtMs)
        assertEquals(0L, s.cooldownUntilMs)
        // A cooldown further out than one cooldown period is a clock jump.
        val far = StreamSnapshot(cooldownUntilMs = now + 3 * YouTubeHealth.REFUSED_COOLDOWN_MS).pruned(now)
        assertEquals(0L, far.cooldownUntilMs)
    }

    @Test fun prunedKeepsTheNewestWhenOverTheCap() {
        val now = clock.get()
        val many = (0 until YouTubeHealth.MAX_PERSISTED_VIDEOS + 10).associate { i ->
            "SynthV%04d".format(i).padEnd(11, 'x') to now - i
        }
        val s = StreamSnapshot(refusedAt = many).pruned(now)
        assertEquals(YouTubeHealth.MAX_PERSISTED_VIDEOS, s.refusedAt.size)
        assertTrue(s.refusedAt.containsKey("SynthV0000".padEnd(11, 'x')))
    }

    // --- persisting and seeding -----------------------------------------

    @Test fun coldStartKeepsTheStreamBreakerAndPerVideoHolds() {
        val h = health()
        ok(h, "SynthVid001"); h.recordStreamRefused("SynthVid001", "download", 403)
        ok(h, "SynthVid002"); h.recordStreamRefused("SynthVid002", "download", 403)
        ok(h, "SynthVid003"); h.recordStreamRefused("SynthVid003", "download", 403)
        assertTrue(h.degraded.value)

        // The process dies; the next one is seeded from what was written.
        val next = coldStart()
        assertTrue(next.degraded.value)
        assertEquals("degraded", next.autoDownloadBlockReason("SynthVid009"))
        assertTrue(events.any { it.first == "yt_health_restored" && it.second.contains("breaker=open") })
        // A successful resolve still can't close a stream breaker...
        ok(next, "SynthVid009")
        assertTrue(next.degraded.value)
        // ...googlevideo delivering bytes does, and that is persisted too.
        next.recordBytesDelivered("SynthVid009")
        assertFalse(next.degraded.value)
        assertTrue(written.last().isEmpty)
        assertFalse(coldStart().degraded.value)
    }

    @Test fun perVideoHoldSurvivesAndAgesOutAcrossARestart() {
        val h = health()
        h.recordStreamRefused("SynthVid001", "download", 403)
        clock.addAndGet(10 * 60 * 1000L)
        val next = coldStart()
        assertEquals("recent_stream_refused", next.autoDownloadBlockReason("SynthVid001"))
        assertNull(next.autoDownloadBlockReason("SynthVid002"))
        // A launch after the window starts clean.
        clock.addAndGet(YouTubeHealth.BREAKER_WINDOW_MS)
        val later = coldStart()
        assertNull(later.autoDownloadBlockReason("SynthVid001"))
    }

    @Test fun breakerStaysOpenAcrossRestartsEvenAfterItsEvidenceAges() {
        val h = health()
        listOf("SynthVid001", "SynthVid002", "SynthVid003").forEach { h.recordStreamRefused(it, "download", 403) }
        clock.addAndGet(3 * YouTubeHealth.BREAKER_WINDOW_MS)
        // As in one long-lived process: only delivered bytes close it.
        val next = coldStart()
        assertTrue(next.degraded.value)
        next.recordBytesDelivered("SynthVid004")
        assertFalse(next.degraded.value)
    }

    @Test fun rateLimitCooldownSurvivesARestartAndANetworkChangeEndsIt() {
        val h = health()
        h.recordStreamRateLimited("SynthVid001", "download")
        val next = coldStart()
        assertEquals("stream_refused_cooldown", next.autoDownloadBlockReason("SynthVid002"))
        next.onNetworkChanged()
        assertNull(next.autoDownloadBlockReason("SynthVid002"))
        assertEquals(0L, written.last().cooldownUntilMs)
        assertNull(coldStart().autoDownloadBlockReason("SynthVid002"))
    }

    @Test fun writesOnlyOnChange() {
        val h = health()
        // Resolve-level evidence is not persisted.
        h.recordFailure("SynthVid001", YtError.ExtractionBroken("no audio", "visionos"), 1)
        h.recordFailure("SynthVid002", YtError.Refused("bot"), 1)
        ok(h, "SynthVid003")
        h.onNetworkChanged()
        assertTrue(written.isEmpty())
        // Healthy steady state: delivered bytes write nothing.
        h.recordBytesDelivered("SynthVid003")
        assertTrue(written.isEmpty())

        h.recordStreamRefused("SynthVid004", "download", 403)
        assertEquals(1, written.size)
        // A re-resolve without churn, and delivery that only marks a
        // re-resolved video as delivering, change nothing persisted...
        h.recordReresolve("SynthVid005", "download", 403, 1)
        assertEquals(1, written.size)
        // ...a delivery that clears the refusal does.
        h.recordBytesDelivered("SynthVid005")
        assertEquals(2, written.size)
        assertTrue(written.last().isEmpty)
        h.recordBytesDelivered("SynthVid005")
        assertEquals(2, written.size)
        // Repeated 429s write the start of the cooldown, not every retry.
        h.recordStreamRateLimited("SynthVid006", "play")
        h.recordStreamRateLimited("SynthVid006", "play")
        h.recordStreamRateLimited("SynthVid006", "play")
        assertEquals(3, written.size)
    }

    @Test fun churnEvidenceIsPersisted() {
        val h = health()
        repeat(YouTubeHealth.RERESOLVE_CHURN_LIMIT + 1) {
            h.recordReresolve("SynthVid001", "play", 403, 1)
            h.recordBytesDelivered("SynthVid001")
            clock.addAndGet(60_000)
        }
        assertTrue(written.last().churnAt.containsKey("SynthVid001"))
        assertEquals("recent_stream_refused", coldStart().autoDownloadBlockReason("SynthVid001"))
    }

    @Test fun anEmptyOrMissingSeedChangesNothing() {
        val h = health(seed = null)
        assertFalse(h.degraded.value)
        assertNull(h.autoDownloadBlockReason("SynthVid001"))
        val h2 = health(seed = StreamSnapshot())
        assertFalse(h2.degraded.value)
        assertTrue(events.none { it.first == "yt_health_restored" })
    }
}
