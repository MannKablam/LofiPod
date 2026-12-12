package com.lofipod.app.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** Circuit breaker, last-failure side channel and auto-download back-off. */
class YouTubeHealthTest {

    private val clock = AtomicLong(5_000_000_000L)
    private val events = mutableListOf<Pair<String, String>>()
    private val health = YouTubeHealth(clock = { clock.get() }, sink = { i, d -> events += i to d })

    private fun broken(id: String) = health.recordFailure(id, YtError.ExtractionBroken("no audio", "visionos"), 10)

    private fun ok(id: String) = health.recordSuccess(
        ResolvedAudio(id, "https://x.googlevideo.com/v", 140, "audio/mp4", 1, 1, 1, Long.MAX_VALUE, "UA", "visionos", clock.get()),
        elapsedMs = 42,
    )

    @Test fun threeDistinctBrokenVideosWithinAnHourTrip() {
        broken("SynthVid001")
        broken("SynthVid002")
        assertFalse(health.degraded.value)
        broken("SynthVid003")
        assertTrue(health.degraded.value)
        assertEquals(1, events.count { it.first == "yt_degraded_on" })
        // Already open: no second "on" entry.
        broken("SynthVid004")
        assertEquals(1, events.count { it.first == "yt_degraded_on" })
    }

    @Test fun sameVideoRepeatedDoesNotTrip() {
        repeat(5) { broken("SynthVid001") }
        assertFalse(health.degraded.value)
    }

    @Test fun failuresOutsideTheWindowAgeOut() {
        broken("SynthVid001")
        broken("SynthVid002")
        clock.addAndGet(YouTubeHealth.BREAKER_WINDOW_MS + 1)
        broken("SynthVid003")
        assertFalse(health.degraded.value)
    }

    @Test fun otherKindsDoNotCountTowardTheBreaker() {
        health.recordFailure("SynthVid001", YtError.Unavailable("x"), 1)
        health.recordFailure("SynthVid002", YtError.AgeRestricted("x"), 1)
        health.recordFailure("SynthVid003", YtError.Network("x"), 1)
        assertFalse(health.degraded.value)
    }

    @Test fun successClosesTheBreaker() {
        broken("SynthVid001"); broken("SynthVid002"); broken("SynthVid003")
        assertTrue(health.degraded.value)
        ok("SynthVid009")
        assertFalse(health.degraded.value)
        assertEquals(1, events.count { it.first == "yt_degraded_off" })
        // Counting starts over after a success.
        broken("SynthVid001"); broken("SynthVid002")
        assertFalse(health.degraded.value)
    }

    @Test fun diagnosticsNeverCarryTheUrl() {
        ok("SynthVid001")
        val okLine = events.single { it.first == "yt_resolve_ok" }.second
        assertTrue(okLine.contains("id=SynthVid001"))
        assertTrue(okLine.contains("itag=140"))
        assertFalse(okLine.contains("googlevideo"))
        health.recordFailure(
            "SynthVid002",
            YtError.Network("failed on https://rr1---sn-x.googlevideo.com/v?ip=203.0.113.7"),
            1,
        )
        val failLine = events.single { it.first == "yt_resolve_fail" }.second
        assertFalse(failLine.contains("203.0.113.7"))
        assertTrue(failLine.contains("kind=NETWORK"))
    }

    @Test fun lastFailureIsFreshOnlyAndClearedBySuccess() {
        health.recordFailure("SynthVid001", YtError.Unavailable("removed"), 1)
        val f = health.lastFailure("SynthVid001", maxAgeMs = 60_000)
        assertEquals(YtFailureKind.UNAVAILABLE, f?.kind)
        assertEquals(YtError.Unavailable("x").userMessage, f?.userMessage)
        clock.addAndGet(60_001)
        assertNull(health.lastFailure("SynthVid001", maxAgeMs = 60_000))
        health.recordFailure("SynthVid001", YtError.Unavailable("removed"), 1)
        ok("SynthVid001")
        assertNull(health.lastFailure("SynthVid001", maxAgeMs = Long.MAX_VALUE))
    }

    @Test fun autoDownloadBackOff() {
        assertNull(health.autoDownloadBlockReason("SynthVid001"))
        // Refused: the whole network cools down, any video.
        health.recordFailure("SynthVid001", YtError.Refused("bot"), 1)
        assertEquals("refused_cooldown", health.autoDownloadBlockReason("SynthVid002"))
        // A network change ends the refusal.
        health.onNetworkChanged()
        assertNull(health.autoDownloadBlockReason("SynthVid002"))
        // Terminal per-video kinds.
        health.recordFailure("SynthVid003", YtError.Unavailable("removed"), 1)
        assertEquals("recent_unavailable", health.autoDownloadBlockReason("SynthVid003"))
        clock.addAndGet(YouTubeHealth.TERMINAL_COOLDOWN_MS)
        assertNull(health.autoDownloadBlockReason("SynthVid003"))
        health.recordFailure("SynthVid004", YtError.NotReady("live"), 1)
        assertEquals("recent_not_ready", health.autoDownloadBlockReason("SynthVid004"))
        // Breaker open: everything waits.
        broken("SynthVid005"); broken("SynthVid006"); broken("SynthVid007")
        assertEquals("degraded", health.autoDownloadBlockReason("SynthVid008"))
    }

    @Test fun skipIsLoggedOncePerVideoAndReason() {
        repeat(3) { health.noteAutoDownloadSkipped("SynthVid001", "degraded") }
        health.noteAutoDownloadSkipped("SynthVid002", "degraded")
        assertEquals(2, events.count { it.first == "yt_auto_download_skip" })
    }

    @Test fun streamRefusedCountsAsBroken() {
        health.recordStreamRefused("SynthVid001", "play", 403)
        health.recordStreamRefused("SynthVid002", "download", 403)
        health.recordStreamRefused("SynthVid003", "play", 410)
        assertTrue(health.degraded.value)
        assertEquals(
            YtFailureKind.EXTRACTION_BROKEN,
            health.lastFailure("SynthVid003", Long.MAX_VALUE)?.kind,
        )
    }
    // --- stream-level refusals (googlevideo), kept apart from resolves ---

    private fun refused(id: String) = health.recordStreamRefused(id, "download", 403)

    @Test fun interleavedResolveSuccessesDoNotHideStreamRefusals() {
        // What the app actually does in the googlevideo-only refusal mode:
        // every POST succeeds, every stream is refused.
        ok("SynthVid001"); refused("SynthVid001")
        ok("SynthVid002"); refused("SynthVid002")
        assertFalse(health.degraded.value)
        ok("SynthVid003"); refused("SynthVid003")
        assertTrue(health.degraded.value)
        assertEquals(1, events.count { it.first == "yt_degraded_on" })
        // A successful resolve can't disprove a stream refusal.
        ok("SynthVid004")
        assertTrue(health.degraded.value)
        assertEquals("degraded", health.autoDownloadBlockReason("SynthVid004"))
        assertEquals(0, events.count { it.first == "yt_degraded_off" })
        // googlevideo delivering bytes does.
        health.recordBytesDelivered("SynthVid004")
        assertFalse(health.degraded.value)
        assertEquals(1, events.count { it.first == "yt_degraded_off" })
        assertNull(health.autoDownloadBlockReason("SynthVid001"))
    }

    @Test fun streamRefusalHoldsThatVideosAutoDownloadThroughASuccess() {
        refused("SynthVid001")
        ok("SynthVid001")
        assertEquals("recent_stream_refused", health.autoDownloadBlockReason("SynthVid001"))
        assertNull(health.autoDownloadBlockReason("SynthVid002"))
        // Ages out with the window...
        clock.addAndGet(YouTubeHealth.BREAKER_WINDOW_MS + 1)
        assertNull(health.autoDownloadBlockReason("SynthVid001"))
        // ...or is cleared by delivered bytes.
        refused("SynthVid001")
        health.recordBytesDelivered("SynthVid009")
        assertNull(health.autoDownloadBlockReason("SynthVid001"))
    }

    @Test fun breakerOpenedByBothKindsNeedsBothSignalsToClose() {
        broken("SynthVid001"); broken("SynthVid002"); broken("SynthVid003")
        refused("SynthVid004"); refused("SynthVid005"); refused("SynthVid006")
        assertTrue(health.degraded.value)
        ok("SynthVid007")
        assertTrue(health.degraded.value)
        health.recordBytesDelivered("SynthVid007")
        assertFalse(health.degraded.value)
        assertEquals(1, events.count { it.first == "yt_degraded_off" })
    }

    @Test fun googlevideoRateLimitCooldownSurvivesResolveSuccess() {
        health.recordStreamRateLimited("SynthVid001", "download")
        assertEquals("stream_refused_cooldown", health.autoDownloadBlockReason("SynthVid002"))
        assertEquals(YtFailureKind.REFUSED, health.lastFailure("SynthVid001", Long.MAX_VALUE)?.kind)
        ok("SynthVid002")
        assertEquals("stream_refused_cooldown", health.autoDownloadBlockReason("SynthVid002"))
        // Logged once, however many retries hit it.
        health.recordStreamRateLimited("SynthVid001", "play")
        assertEquals(1, events.count { it.first == "yt_stream_refused" })
        health.recordBytesDelivered("SynthVid002")
        assertNull(health.autoDownloadBlockReason("SynthVid002"))
        // A network change also ends it (the limit was on the old IP).
        health.recordStreamRateLimited("SynthVid001", "download")
        health.onNetworkChanged()
        assertNull(health.autoDownloadBlockReason("SynthVid002"))
        clock.addAndGet(1)
        health.recordStreamRateLimited("SynthVid001", "download")
        clock.addAndGet(YouTubeHealth.REFUSED_COOLDOWN_MS)
        assertNull(health.autoDownloadBlockReason("SynthVid002"))
    }

    /** One "403 after some time" cycle: the URL delivered, then got a 403
     *  and a (successful) re-resolve, as the player and downloader do. */
    private fun workedThenRefused(id: String) {
        health.recordBytesDelivered(id)
        clock.addAndGet(60_000)
        health.recordReresolve(id, "play", 403, attempt = 2)
        ok(id)
    }

    @Test fun reresolveChurnAfterWorkingUrlsCountsAsStreamRefusal() {
        for (id in listOf("SynthVid001", "SynthVid002", "SynthVid003")) {
            // The first re-resolve only starts the record.
            health.recordReresolve(id, "play", 403, attempt = 1)
            ok(id)
            repeat(YouTubeHealth.RERESOLVE_CHURN_LIMIT - 1) { workedThenRefused(id) }
            assertNull(health.autoDownloadBlockReason(id))
            workedThenRefused(id)
            if (id != "SynthVid003") {
                assertFalse(health.degraded.value)
                assertEquals("recent_stream_refused", health.autoDownloadBlockReason(id))
            }
        }
        assertTrue(health.degraded.value)
        assertEquals("degraded", health.autoDownloadBlockReason("SynthVid009"))
        assertEquals(3, events.count { it.first == "yt_stream_refused" })
        // Bytes keep flowing in this mode, so they can't close it...
        health.recordBytesDelivered("SynthVid009")
        assertTrue(health.degraded.value)
        // ...but once the churn has aged out of the window, they do.
        clock.addAndGet(YouTubeHealth.BREAKER_WINDOW_MS + 1)
        health.recordBytesDelivered("SynthVid009")
        assertFalse(health.degraded.value)
    }

    @Test fun reresolvesWithoutDeliveredBytesAreNotChurn() {
        // The hard-refusal run (403, re-resolve, 403, ...) is
        // recordStreamRefused's to count, not the churn rule's.
        repeat(10) { i ->
            health.recordReresolve("SynthVid001", "download", 403, attempt = i + 1)
            ok("SynthVid001")
        }
        assertNull(health.autoDownloadBlockReason("SynthVid001"))
        assertEquals(0, events.count { it.first == "yt_stream_refused" })
    }

    @Test fun churnNeedsTheReresolvesWithinTheWindow() {
        health.recordReresolve("SynthVid001", "play", 403, attempt = 1)
        repeat(YouTubeHealth.RERESOLVE_CHURN_LIMIT * 2) {
            health.recordBytesDelivered("SynthVid001")
            clock.addAndGet(YouTubeHealth.RERESOLVE_CHURN_WINDOW_MS / (YouTubeHealth.RERESOLVE_CHURN_LIMIT - 1) + 1)
            health.recordReresolve("SynthVid001", "play", 403, attempt = 2)
        }
        assertEquals(0, events.count { it.first == "yt_stream_refused" })
    }

    @Test fun deliveredBytesRetireThatVideosStreamFailure() {
        health.recordStreamRateLimited("SynthVid001", "play")
        refused("SynthVid002")
        health.recordBytesDelivered("SynthVid001")
        assertNull(health.lastFailure("SynthVid001", Long.MAX_VALUE))
        // Another video's failure is not this delivery's to retire.
        assertEquals(YtFailureKind.EXTRACTION_BROKEN, health.lastFailure("SynthVid002", Long.MAX_VALUE)?.kind)
    }

    @Test fun deliveredBytesWithNothingPendingAreANoOp() {
        repeat(1_000) { health.recordBytesDelivered("SynthVid001") }
        assertTrue(events.isEmpty())
        assertFalse(health.degraded.value)
    }
}
