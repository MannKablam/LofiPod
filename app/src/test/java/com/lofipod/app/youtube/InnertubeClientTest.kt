package com.lofipod.app.youtube

import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * HTTP status handling, 5xx retries and the two-client fallback of
 * [InnertubeClient], against an in-process OkHttp interceptor that answers
 * every call itself (no socket is ever opened). Bodies are the synthetic
 * fixtures under src/test/resources/youtube/ and small inline ones.
 */
class InnertubeClientTest {

    private val id = "SynthVid001"
    private val now = 1_765_500_000_000L

    /** One scripted answer: an HTTP status + body, or an I/O failure. */
    private sealed class Answer {
        data class Http(val code: Int, val body: String = "{}") : Answer()
        data class Fail(val error: IOException) : Answer()
    }

    /** Scripted answers per client key, consumed in order; the last one repeats. */
    private class Script(vararg pairs: Pair<String, List<Answer>>) : Interceptor {
        private val answers = pairs.associate { (k, v) -> k to ArrayDeque(v) }
        val calls = mutableListOf<String>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val key = when (chain.request().header("X-YouTube-Client-Name")) {
                InnertubeClients.VISIONOS.clientNameId.toString() -> InnertubeClients.VISIONOS.key
                InnertubeClients.IOS_PRODUCER.clientNameId.toString() -> InnertubeClients.IOS_PRODUCER.key
                else -> error("unexpected client")
            }
            calls += key
            val queue = answers[key] ?: error("no script for $key")
            val answer = if (queue.size > 1) queue.removeFirst() else queue.first()
            return when (answer) {
                is Answer.Fail -> throw answer.error
                is Answer.Http -> Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(answer.code)
                    .message("synthetic")
                    .body(answer.body.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
    }

    private val sleeps = mutableListOf<Long>()

    private fun client(script: Script) = InnertubeClient(
        OkHttpClient.Builder().addInterceptor(script).build(),
        clock = { now },
        sleeper = { sleeps += it },
    )

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/youtube/$name")) { "missing fixture $name" }
            .bufferedReader().use { it.readText() }

    private fun status(status: String, reason: String) =
        """{"playabilityStatus": {"status": "$status", "reason": "$reason"}, "videoDetails": {"videoId": "$id"}}"""

    private val okBody by lazy { fixture("player_ok_visionos.json") }
    private val botWall by lazy { fixture("player_login_bot.json") }
    private val unplayable = status("UNPLAYABLE", "Video unavailable")

    private fun resolveError(c: InnertubeClient): YtError = try {
        c.resolve(id)
        fail("expected a YtError")
        throw AssertionError()
    } catch (e: YtError) {
        e
    }

    private val v = InnertubeClients.VISIONOS.key
    private val ios = InnertubeClients.IOS_PRODUCER.key

    // --- 5xx --------------------------------------------------------------

    @Test fun transient5xxIsRetriedWithBackoff() {
        val script = Script(v to listOf(Answer.Http(503), Answer.Http(502), Answer.Http(200, okBody)))
        val audio = client(script).resolve(id)
        assertEquals(v, audio.client)
        assertEquals(listOf(v, v, v), script.calls)
        assertEquals(InnertubeClient.RETRY_5XX_DELAYS_MS.toList(), sleeps)
        assertTrue(sleeps[1] > sleeps[0])
    }

    @Test fun persistent5xxIsTransientNotBroken() {
        val script = Script(v to listOf(Answer.Http(503)))
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.ServerError)
        assertFalse(e.isTerminal)
        assertEquals(503, e.httpCode)
        assertEquals(YtFailureKind.SERVER_ERROR, e.kind)
        // Three tries, no fallback (both clients POST to the same host).
        assertEquals(listOf(v, v, v), script.calls)
    }

    @Test fun persistent5xxIsNeitherNegativeCachedNorCountedTowardTheBreaker() {
        val health = YouTubeHealth(clock = { now })
        val c = client(Script(v to listOf(Answer.Http(500))))
        val resolver = CachingYtAudioResolver(
            fetcher = { c.resolve(it) },
            health = health,
            clock = { now },
            executor = { it.run() },
        )
        repeat(4) { n ->
            val vid = "SynthVid00$n"
            try {
                resolver.resolveBlocking(vid); fail()
            } catch (e: YtError.ServerError) {
                // expected
            }
        }
        assertFalse(health.degraded.value)
        assertEquals(null, health.autoDownloadBlockReason("SynthVid000"))
        // Not negative-cached: the next call POSTs again.
        val before = sleeps.size
        runCatching { resolver.resolveBlocking("SynthVid000") }
        assertTrue(sleeps.size > before)
    }

    // --- other statuses ---------------------------------------------------

    @Test fun http429IsRefusedWithoutFallback() {
        val script = Script(v to listOf(Answer.Http(429)), ios to listOf(Answer.Http(200, okBody)))
        val e = resolveError(client(script))
        assertTrue(e is YtError.Refused)
        assertEquals(listOf(v), script.calls)
    }

    @Test fun http4xxFallsBackToTheOtherClient() {
        val script = Script(v to listOf(Answer.Http(400)), ios to listOf(Answer.Http(200, okBody)))
        val audio = client(script).resolve(id)
        assertEquals(ios, audio.client)
        assertEquals(listOf(v, ios), script.calls)
        assertTrue(sleeps.isEmpty())
    }

    @Test fun networkFailureOnThePrimaryIsNetworkWithoutFallback() {
        val script = Script(v to listOf(Answer.Fail(SocketTimeoutException("timeout"))))
        val e = resolveError(client(script))
        assertTrue(e is YtError.Network)
        assertEquals(listOf(v), script.calls)
    }

    // --- combine ------------------------------------------------------------

    @Test fun fallbackNetworkFailureStaysRetryableAndKeepsThePrimarysDetail() {
        val script = Script(
            v to listOf(Answer.Http(200, unplayable)),
            ios to listOf(Answer.Fail(SocketTimeoutException("timeout"))),
        )
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.Network)
        assertFalse(e.isTerminal)
        val msg = e.message.orEmpty()
        assertTrue(msg, msg.contains("visionos"))
        assertTrue(msg, msg.contains("unplayable"))
        assertEquals(listOf(v, ios), script.calls)
    }

    @Test fun botWalledPrimaryWithFallbackNetworkFailureIsNetworkNotRefused() {
        val script = Script(
            v to listOf(Answer.Http(200, botWall)),
            ios to listOf(Answer.Fail(IOException("connection reset"))),
        )
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.Network)
        assertTrue(e.message.orEmpty().contains("bot check"))
        // Health: no refused cooldown from a blip on the only client left.
        val health = YouTubeHealth(clock = { now })
        health.recordFailure(id, e, 1)
        assertEquals(null, health.autoDownloadBlockReason("SynthVid002"))
    }

    @Test fun fallbackPersistent5xxIsServerErrorWithThePrimarysDetail() {
        val script = Script(v to listOf(Answer.Http(200, unplayable)), ios to listOf(Answer.Http(503)))
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.ServerError)
        assertTrue(e.message.orEmpty().contains("unplayable"))
    }

    @Test fun fallbackVerdictWinsWhenItAnswered() {
        val script = Script(
            v to listOf(Answer.Http(200, unplayable)),
            ios to listOf(Answer.Http(200, status("ERROR", "This video is private"))),
        )
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.Unavailable)
        assertTrue(e.isTerminal)
        assertEquals(ios, e.client)
    }

    @Test fun fallbackContractTroubleKeepsThePrimarysVerdict() {
        val script = Script(
            v to listOf(Answer.Http(200, unplayable)),
            ios to listOf(Answer.Http(200, "not json")),
        )
        val e = resolveError(client(script))
        assertTrue("got $e", e is YtError.Unavailable)
        assertEquals(v, e.client)
        assertTrue(e.message.orEmpty().contains(ios))
    }

    @Test fun fallbackServesWhatThePrimaryRefused() {
        val script = Script(v to listOf(Answer.Http(200, botWall)), ios to listOf(Answer.Http(200, okBody)))
        val audio = client(script).resolve(id)
        assertEquals(ios, audio.client)
        assertEquals(InnertubeClients.IOS_PRODUCER.userAgent, audio.userAgent)
    }
}
