package com.lofipod.app.youtube

import com.lofipod.app.youtube.InnertubeProtocol.PlayerOutcome
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * LofiPod's own small YouTube client: one Innertube `player` POST per
 * resolve, VISIONOS first and IOS_PRODUCER as the single fallback, the way
 * yt-dlp 2026.12.06 runs its JS-less default. Written from yt-dlp's
 * protocol facts (Unlicense) — not NewPipeExtractor (GPL) — so the app's
 * licensing doesn't change. No WebView, no JS engine, no PO tokens: when
 * YouTube changes the contract this client reports
 * [YtError.ExtractionBroken] instead of trying to solve challenges.
 *
 * Blocking. [CachingYtAudioResolver] calls [resolve] on its own executor
 * thread — never the main thread, and never directly on a Loader thread, so
 * a seek that interrupts a waiting loader cannot tear down a request the
 * downloader is also waiting on.
 *
 * Built on the app's shared OkHttp client (`newBuilder()` keeps the
 * connection pool and dispatcher) with tighter timeouts than the 60 s
 * media-read default: a player response is a few hundred KB of JSON, and a
 * player stuck behind a dead resolve is the user staring at a spinner.
 */
class InnertubeClient(
    baseClient: OkHttpClient,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Backoff between 5xx retries. Injectable so tests don't wait;
     *  throws InterruptedException like [Thread.sleep]. */
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val http: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        // Bounds one request end to end (connect + upload + headers +
        // body). 5xx retries and the fallback multiply it, but a 5xx
        // answer is normally quick; a timeout is never retried here.
        .callTimeout(40, TimeUnit.SECONDS)
        .build()

    /** Resolve [videoId] to a playable audio stream, or throw a [YtError]. */
    fun resolve(videoId: String): ResolvedAudio {
        val primary = request(InnertubeClients.VISIONOS, videoId)
        if (primary is PlayerOutcome.Ok) return primary.audio
        primary as PlayerOutcome.Fail
        if (!primary.fallbackEligible) throw primary.error
        val fallback = request(InnertubeClients.IOS_PRODUCER, videoId)
        if (fallback is PlayerOutcome.Ok) return fallback.audio
        fallback as PlayerOutcome.Fail
        throw combine(primary.error, fallback.error)
    }

    private fun request(client: InnertubeClientSpec, videoId: String): PlayerOutcome {
        var attempt = 0
        while (true) {
            attempt++
            val response = try {
                http.newCall(buildRequest(client, videoId)).execute()
            } catch (e: IOException) {
                return PlayerOutcome.Fail(
                    YtError.Network(
                        "player request failed: ${e.javaClass.simpleName}: ${YtError.sanitize(e.message)}",
                        client.key,
                        e,
                    ),
                    fallbackEligible = false,
                )
            }
            response.use { resp ->
                val code = resp.code
                when {
                    code == 429 -> return PlayerOutcome.Fail(
                        YtError.Refused("player HTTP 429", client.key, 429),
                        fallbackEligible = false,
                    )
                    // yt-dlp's RetryManager keeps retrying 5xx from the
                    // API (extractor_retries); a couple of backed-off
                    // retries here, then Media3's own ladder takes over.
                    code in 500..599 && attempt <= RETRY_5XX_DELAYS_MS.size -> Unit
                    // Still 5xx: a YouTube-side incident. Transient, so
                    // not a verdict to negative-cache or count toward the
                    // breaker. No fallback either: both clients POST to
                    // the same host.
                    code in 500..599 -> return PlayerOutcome.Fail(
                        YtError.ServerError("player HTTP $code on $attempt tries", client.key, code),
                        fallbackEligible = false,
                    )
                    !resp.isSuccessful -> return PlayerOutcome.Fail(
                        YtError.ExtractionBroken("player HTTP $code", client.key, code),
                        // A 4xx is this client's request being rejected
                        // (e.g. a retired client version) — the other
                        // client may still be accepted.
                        fallbackEligible = code in 400..499,
                    )
                    else -> {
                        val body = try {
                            resp.body?.string()
                        } catch (e: IOException) {
                            return PlayerOutcome.Fail(
                                YtError.Network(
                                    "player body read failed: ${e.javaClass.simpleName}: ${YtError.sanitize(e.message)}",
                                    client.key,
                                    e,
                                ),
                                fallbackEligible = false,
                            )
                        } ?: return PlayerOutcome.Fail(
                            YtError.ExtractionBroken("empty player response", client.key, code),
                            fallbackEligible = true,
                        )
                        return InnertubeProtocol.parsePlayerResponse(body, videoId, client, clock())
                    }
                }
            }
            try {
                sleeper(RETRY_5XX_DELAYS_MS[attempt - 1])
            } catch (e: InterruptedException) {
                return PlayerOutcome.Fail(YtError.Network("interrupted", client.key, e), fallbackEligible = false)
            }
        }
    }

    private fun buildRequest(client: InnertubeClientSpec, videoId: String): Request {
        // ByteArray body: OkHttp's String overload would append
        // "; charset=utf-8" to the content type; yt-dlp sends the bare type.
        val builder = Request.Builder()
            .url(InnertubeProtocol.playerUrl(client))
            .post(InnertubeProtocol.playerRequestBody(client, videoId).toByteArray(Charsets.UTF_8).toRequestBody(JSON))
        for ((name, value) in InnertubeProtocol.playerHeaders(client)) builder.header(name, value)
        return builder.build()
    }

    /**
     * Both clients failed. Either way the diagnostics detail names both.
     *   - The fallback never answered (a network blip, or 5xx through its
     *     retries): the only client that might serve this video was never
     *     heard from, so the real answer is unknown. Report the fallback's
     *     transient error, which keeps it retryable — no negative cache,
     *     no 12 h "unavailable" or 1 h "refused" cooldown from a primary
     *     verdict that only meant "try the other client" (an unplayable,
     *     sign-in or contract answer, or the per-client bot wall).
     *   - The fallback answered with its own contract trouble: the
     *     primary's verdict is the more informative one.
     *   - Otherwise the fallback's verdict.
     */
    private fun combine(primary: YtError, fallback: YtError): YtError {
        if (!fallback.isTerminal) return fallback.withDetail("${primary.client}: ${primary.message}")
        val useFallback = fallback !is YtError.ExtractionBroken
        val chosen = if (useFallback) fallback else primary
        val other = if (useFallback) primary else fallback
        return chosen.withDetail("${other.client}: ${other.message}")
    }

    internal companion object {
        val JSON = "application/json".toMediaType()
        /** Backoff before each 5xx retry: two retries, three tries in all. */
        val RETRY_5XX_DELAYS_MS = longArrayOf(600L, 1_500L)
    }
}
