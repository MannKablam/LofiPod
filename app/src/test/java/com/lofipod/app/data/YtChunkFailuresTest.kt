package com.lofipod.app.data

import com.lofipod.app.data.YtChunkFailures.Verdict
import com.lofipod.app.youtube.YtError
import com.lofipod.app.youtube.YtFailureKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Give-up classification of the YouTube chunk loop: only a run of 403/410s
 * on freshly resolved URLs is a (sticky) stream refusal; every other mix
 * ends with its last transient error. Event sequences mirror what
 * runYouTubeDownload feeds the tracker.
 */
class YtChunkFailuresTest {

    private val failures = YtChunkFailures(limit = 3)

    private fun network() = YtError.Network("googlevideo GET failed: IOException: reset", "visionos", IOException("reset"))
    private fun server() = YtError.ServerError("googlevideo GET failed: IOException: googlevideo HTTP 503", "visionos", 503)

    @Test fun hardRefusalOfEveryFreshUrlIsPersistent() {
        // Initial resolve, then 403 -> re-resolve -> 403 -> re-resolve -> 403.
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.GIVE_UP_REFUSED, failures.onRefused())
        assertEquals(3, failures.count)
    }

    @Test fun firstRefusalAfterProgressCountsAsFresh() {
        // The URL had been delivering, then googlevideo refused it and two
        // fresh ones: still googlevideo refusing what we just resolved.
        failures.onProgress()
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.GIVE_UP_REFUSED, failures.onRefused())
    }

    @Test fun handoverGetsOneReresolveBeforeGivingUpAndEndsAsNetwork() {
        // R2.1: a chunk dies mid-body (progress, then an I/O error), the
        // retry can't connect, the next one reaches googlevideo over the new
        // network with the old IP's URL.
        failures.onProgress()
        assertEquals(Verdict.RETRY, failures.onFailed(network()))
        assertEquals(Verdict.RETRY, failures.onFailed(network()))
        // Third failure, but no 403 has had its re-resolve yet: one more try.
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        // The fresh URL is refused too: give up, but not as a stream refusal.
        assertEquals(Verdict.GIVE_UP, failures.onRefused())
        assertEquals(4, failures.count)
        val error = failures.giveUpError("visionos", refusedCode = 403)
        assertEquals(YtFailureKind.NETWORK, error.kind)
        assertFalse(error.isTerminal)
        assertTrue(error.message!!.contains("gave up after 4 consecutive failures"))
    }

    @Test fun handoverRecoversWhenTheExtraReresolveWorks() {
        failures.onFailed(network())
        failures.onFailed(network())
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        failures.onProgress()
        assertEquals(0, failures.count)
        // A new run starts clean.
        assertEquals(Verdict.RETRY, failures.onRefused())
    }

    @Test fun extraTryIsBoundedEvenWhenTheReresolveFails() {
        failures.onFailed(network())
        failures.onFailed(network())
        assertEquals(Verdict.RETRY, failures.onRefused())
        val resolveError = YtError.Network("POST timed out", "visionos")
        assertEquals(Verdict.GIVE_UP, failures.onResolveFailed(resolveError))
        assertEquals(4, failures.count)
        assertEquals(YtFailureKind.NETWORK, failures.giveUpError("visionos").kind)
    }

    @Test fun aThirdFailure403StillGetsItsOwnReresolve() {
        // 403 -> re-resolve -> I/O on the new URL -> 403 again (the network
        // flapped back): this 403 never had a re-resolve of its own.
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.RETRY, failures.onFailed(network()))
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        // Its re-resolved URL is refused too: give up, as a transient run.
        assertEquals(Verdict.GIVE_UP, failures.onRefused())
        assertEquals(4, failures.count)
        assertEquals(YtFailureKind.NETWORK, failures.giveUpError("visionos", refusedCode = 403).kind)
    }

    @Test fun reresolveNetworkFailureInTheMiddleIsNotPersistent() {
        // R0.2 shape: 403, the re-resolve fails transiently, then the fresh
        // URL draws a 403. Only one fresh URL was ever refused.
        assertEquals(Verdict.RETRY, failures.onRefused())
        assertEquals(Verdict.RETRY, failures.onResolveFailed(YtError.Network("UnknownHost", "visionos")))
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.GIVE_UP, failures.onRefused())
        assertEquals(YtFailureKind.NETWORK, failures.giveUpError("visionos", refusedCode = 403).kind)
    }

    @Test fun ioOnlyRunsEndAsNetworkOrServerError() {
        assertEquals(Verdict.RETRY, failures.onFailed(network()))
        assertEquals(Verdict.RETRY, failures.onFailed(network()))
        assertEquals(Verdict.GIVE_UP, failures.onFailed(network()))
        assertEquals(YtFailureKind.NETWORK, failures.giveUpError("visionos").kind)

        val other = YtChunkFailures(limit = 3)
        other.onFailed(network())
        other.onFailed(server())
        assertEquals(Verdict.GIVE_UP, other.onFailed(server()))
        val error = other.giveUpError("visionos")
        assertEquals(YtFailureKind.SERVER_ERROR, error.kind)
        assertEquals(503, error.httpCode)
    }

    @Test fun lastTransientErrorWinsAMixedRun() {
        failures.onFailed(server())
        failures.onFailed(network())
        failures.onRefused() // stale URL, earns its extra try
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.GIVE_UP, failures.onRefused())
        assertEquals(YtFailureKind.NETWORK, failures.giveUpError("visionos", 403).kind)
    }

    @Test fun anUnchangedUrlIsNotFresh() {
        // The resolver handed back the URL that just failed: its refusal
        // proves nothing new about fresh URLs.
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = false)
        assertEquals(Verdict.RETRY, failures.onRefused())
        failures.onResolved(newUrl = true)
        assertEquals(Verdict.GIVE_UP, failures.onRefused())
        val error = failures.giveUpError("visionos", refusedCode = 403)
        assertEquals(YtFailureKind.NETWORK, error.kind)
        assertTrue(error.message!!.contains("HTTP 403"))
    }

    @Test fun emptyRangesStillEndAsExtractionBrokenWithoutStreamEvidence() {
        val empty = YtError.ExtractionBroken("googlevideo returned empty ranges", "visionos")
        assertEquals(Verdict.RETRY, failures.onFailed(empty))
        assertEquals(Verdict.RETRY, failures.onFailed(empty))
        assertEquals(Verdict.GIVE_UP, failures.onFailed(empty))
        assertEquals(YtFailureKind.EXTRACTION_BROKEN, failures.giveUpError("visionos").kind)
    }

    @Test fun progressResetsTheRun() {
        failures.onRefused()
        failures.onResolved(newUrl = true)
        failures.onRefused()
        failures.onResolved(newUrl = true)
        failures.onProgress()
        assertEquals(0, failures.count)
        assertEquals(Verdict.RETRY, failures.onRefused())
        assertEquals(1, failures.count)
    }

    @Test fun neverMoreThanLimitPlusOneFailures() {
        // Whatever the mix, a run ends by limit + 1.
        val sequences: List<List<String>> = listOf(
            listOf("io", "io", "403", "ok", "403"),
            listOf("io", "io", "403", "ok", "io"),
            listOf("io", "io", "403", "rf"),
            listOf("403", "rf", "ok", "403"),
            listOf("403", "ok", "io", "403", "ok", "403"),
            listOf("io", "403", "ok", "io", "403", "ok", "403"),
        )
        for (seq in sequences) {
            val f = YtChunkFailures(limit = 3)
            var verdict = Verdict.RETRY
            for (event in seq) {
                if (verdict != Verdict.RETRY) break
                verdict = when (event) {
                    "io" -> f.onFailed(network())
                    "403" -> f.onRefused()
                    "rf" -> f.onResolveFailed(YtError.Network("POST failed"))
                    else -> { f.onResolved(newUrl = true); Verdict.RETRY }
                }
            }
            assertTrue("$seq: ended as $verdict", verdict != Verdict.RETRY)
            assertTrue("$seq: ${f.count} failures", f.count <= 4)
            assertTrue("$seq: never persistent", verdict != Verdict.GIVE_UP_REFUSED)
        }
    }
}
