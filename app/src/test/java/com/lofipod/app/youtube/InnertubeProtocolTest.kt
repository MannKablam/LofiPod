package com.lofipod.app.youtube

import com.lofipod.app.youtube.InnertubeProtocol.PlayerOutcome
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Player-response parsing, format choice and playability classification on
 * synthetic fixtures shaped like Innertube answers (src/test/resources/
 * youtube/, plus small inline ones). No network.
 */
class InnertubeProtocolTest {

    private val id = "SynthVid001"
    private val now = 1_765_500_000_000L
    private val visionos = InnertubeClients.VISIONOS

    private fun fixture(name: String): String =
        requireNotNull(javaClass.getResourceAsStream("/youtube/$name")) { "missing fixture $name" }
            .bufferedReader().use { it.readText() }

    private fun parse(body: String) = InnertubeProtocol.parsePlayerResponse(body, id, visionos, now)

    private fun ok(body: String): ResolvedAudio = when (val o = parse(body)) {
        is PlayerOutcome.Ok -> o.audio
        is PlayerOutcome.Fail -> throw AssertionError("expected OK, got ${o.error}")
    }

    private fun failed(body: String): PlayerOutcome.Fail = when (val o = parse(body)) {
        is PlayerOutcome.Fail -> o
        is PlayerOutcome.Ok -> throw AssertionError("expected failure, got itag ${o.audio.itag}")
    }

    private fun status(status: String, reason: String? = null, extra: String = ""): String {
        val r = reason?.let { ", \"reason\": ${JSONObject.quote(it)}" } ?: ""
        return """{"playabilityStatus": {"status": "$status"$r$extra}, "videoDetails": {"videoId": "$id"}}"""
    }

    // --- request shape ---------------------------------------------------

    @Test fun requestBodyMirrorsYtDlpContext() {
        val body = JSONObject(InnertubeProtocol.playerRequestBody(visionos, id))
        val client = body.getJSONObject("context").getJSONObject("client")
        assertEquals("VISIONOS", client.getString("clientName"))
        assertEquals("1.02", client.getString("clientVersion"))
        assertEquals("RealityDevice17,1", client.getString("deviceModel"))
        assertEquals("visionOS", client.getString("osName"))
        assertEquals("en", client.getString("hl"))
        assertEquals("UTC", client.getString("timeZone"))
        assertEquals(id, body.getString("videoId"))
        assertTrue(body.getBoolean("contentCheckOk"))
        assertTrue(body.getBoolean("racyCheckOk"))
        assertEquals(
            "HTML5_PREF_WANTS",
            body.getJSONObject("playbackContext").getJSONObject("contentPlaybackContext").getString("html5Preference"),
        )
    }

    @Test fun headersCarryNumericClientNameAndNoVisitorWhenUnknown() {
        val h = InnertubeProtocol.playerHeaders(InnertubeClients.IOS_PRODUCER)
        assertEquals("92", h["X-YouTube-Client-Name"])
        assertEquals("0.147.945", h["X-YouTube-Client-Version"])
        assertEquals("https://www.youtube.com", h["Origin"])
        assertTrue(h.getValue("User-Agent").startsWith("com.google.ios.youtubeproducer/"))
        assertFalse(h.containsKey("X-Goog-Visitor-Id"))
        assertEquals("V", InnertubeProtocol.playerHeaders(visionos, "V")["X-Goog-Visitor-Id"])
        assertEquals(
            "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            InnertubeProtocol.playerUrl(visionos),
        )
    }

    // --- OK responses / format choice ------------------------------------

    @Test fun picksOriginalNonDrcAac140() {
        val a = ok(fixture("player_ok_visionos.json"))
        assertEquals(140, a.itag)
        // The dubbed (43000001) and DRC (43000002) 140s were both skipped.
        assertEquals(43_000_000L, a.contentLength)
        assertEquals("audio/mp4", a.mimeType)
        assertEquals(1_765_600_000_000L, a.expiresAtMs)
        assertEquals(2700L, a.lengthSeconds)
        assertEquals(2_700_000L, a.approxDurationMs)
        assertEquals("visionos", a.client)
        assertEquals(visionos.userAgent, a.userAgent)
        assertEquals(now, a.resolvedAtMs)
        assertTrue("finished livestream VODs play", a.url.contains("itag=140"))
    }

    private fun format(
        itag: Int,
        mime: String = if (itag == 251 || itag == 250 || itag == 249) "audio/webm; codecs=\"opus\"" else "audio/mp4",
        bitrate: Int = 100_000,
        url: String? = "https://rr1---sn-x.googlevideo.com/videoplayback?itag=$itag&expire=1765600000",
        track: JSONObject? = null,
        drc: Boolean = false,
    ): JSONObject = JSONObject().apply {
        put("itag", itag)
        put("mimeType", mime)
        put("averageBitrate", bitrate)
        if (url != null) put("url", url)
        if (track != null) put("audioTrack", track)
        if (drc) put("isDrc", true)
    }

    private fun track(name: String, default: Boolean) =
        JSONObject().put("displayName", name).put("audioIsDefault", default).put("id", "x.1")

    private fun choose(vararg f: JSONObject) = InnertubeProtocol.chooseAudioFormat(JSONArray(f.toList()))

    @Test fun prefers140Then251ThenBitrate() {
        assertEquals(140, choose(format(251, bitrate = 160_000), format(140)).chosen?.itag)
        assertEquals(251, choose(format(250, bitrate = 200_000), format(251)).chosen?.itag)
        assertEquals(250, choose(format(249, bitrate = 50_000), format(250, bitrate = 70_000)).chosen?.itag)
    }

    @Test fun excludesDrcDubbedAndVideo() {
        val c = choose(
            format(140, drc = true),
            format(140, track = track("German", default = false)),
            format(137, mime = "video/mp4"),
            format(251, track = track("English original", default = true)),
        )
        assertEquals(251, c.chosen?.itag)
        assertEquals(3, c.audioSeen)
    }

    @Test fun originalTrackBeatsMerelyDefaultDub() {
        val c = choose(
            format(140, track = track("English", default = true), url = "https://rr1---sn-x.googlevideo.com/v?itag=140&d=dub"),
            format(140, track = track("Spanish original", default = false), url = "https://rr1---sn-x.googlevideo.com/v?itag=140&d=orig"),
        )
        assertTrue(c.chosen!!.url.endsWith("d=orig"))
    }

    @Test fun noTrackFormatsAreFine() {
        assertEquals(140, choose(format(140)).chosen?.itag)
    }

    @Test fun onlyDrcMeansNothingUsable() {
        val c = choose(format(140, drc = true))
        assertNull(c.chosen)
        assertEquals(0, c.skippedForJs)
    }

    @Test fun cipherOnlyIsClientContractChanged() {
        val f = failed(fixture("player_cipher_only.json"))
        assertTrue(f.error is YtError.ExtractionBroken)
        assertTrue(f.error.message!!, f.error.message!!.contains("client contract changed"))
        assertTrue(f.fallbackEligible)
    }

    @Test fun nChallengeIsClientContractChanged() {
        val f = failed(fixture("player_n_challenge.json"))
        assertTrue(f.error is YtError.ExtractionBroken)
        assertTrue(f.error.message!!.contains("client contract changed"))
    }

    @Test fun expiryFallsBackToExpiresInSeconds() {
        val body = """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$id"},
            "streamingData":{"expiresInSeconds":"3600","adaptiveFormats":[
            {"itag":140,"mimeType":"audio/mp4","contentLength":"777","url":"https://rr1---sn-x.googlevideo.com/v?itag=140"}]}}"""
        val a = ok(body)
        assertEquals(now + 3_600_000L, a.expiresAtMs)
        assertEquals(777L, a.contentLength)
    }

    // --- playability classification -------------------------------------

    @Test fun botWallIsRefusedAndTriesTheOtherClient() {
        val f = failed(fixture("player_login_bot.json"))
        assertTrue(f.error is YtError.Refused)
        assertTrue(f.fallbackEligible)
        assertTrue(f.error.isTerminal)
    }

    @Test fun captchaAndRateLimitAreRefused() {
        val captcha = status("LOGIN_REQUIRED", "Please verify", ", \"errorScreen\": {\"playerCaptchaViewModel\": {}}")
        assertTrue(failed(captcha).error is YtError.Refused)
        val rate = status("UNPLAYABLE", "This content isn’t available, try again later.")
        assertTrue(failed(rate).error is YtError.Refused)
    }

    @Test fun wrongVideoIsRefused() {
        val body = """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"OtherVid002"}}"""
        assertTrue(failed(body).error is YtError.Refused)
    }

    @Test fun ageGate() {
        assertTrue(failed(status("LOGIN_REQUIRED", "Sign in to confirm your age")).error is YtError.AgeRestricted)
        assertTrue(failed(status("AGE_VERIFICATION_REQUIRED")).error is YtError.AgeRestricted)
        val legacy = status("UNPLAYABLE", "x", ", \"desktopLegacyAgeGateReason\": 1")
        assertTrue(failed(legacy).error is YtError.AgeRestricted)
    }

    @Test fun geoBlocked() {
        val f = failed(fixture("player_geo.json"))
        assertTrue(f.error is YtError.GeoBlocked)
        assertFalse(f.fallbackEligible)
    }

    @Test fun unavailableKinds() {
        val private = failed(status("LOGIN_REQUIRED", "This video is private"))
        assertTrue(private.error is YtError.Unavailable)
        assertFalse(private.fallbackEligible)
        val members = failed(status("UNPLAYABLE", "Join this channel to get access to members-only content"))
        assertTrue(members.error is YtError.Unavailable)
        assertFalse(members.fallbackEligible)
        val removed = failed(status("ERROR", "This video has been removed by the uploader"))
        assertTrue(removed.error is YtError.Unavailable)
        // ERROR/UNPLAYABLE may be visionos's "made for kids" refusal.
        assertTrue(removed.fallbackEligible)
        val signIn = failed(status("LOGIN_REQUIRED", "Please sign in"))
        assertTrue(signIn.error is YtError.Unavailable)
        assertTrue(signIn.fallbackEligible)
    }

    @Test fun notReadyKinds() {
        assertTrue(failed(status("LIVE_STREAM_OFFLINE", "This live event will begin in 2 hours")).error is YtError.NotReady)
        assertTrue(failed(status("UNPLAYABLE", "Premieres in 3 hours")).error is YtError.NotReady)
        val live = """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$id","isLive":true}}"""
        assertTrue(failed(live).error is YtError.NotReady)
        val postLive = """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$id","isPostLiveDvr":true}}"""
        assertTrue(failed(postLive).error is YtError.NotReady)
    }

    @Test fun unexpectedShapesAreExtractionBroken() {
        assertTrue(failed("<html>not json</html>").error is YtError.ExtractionBroken)
        assertTrue(failed("{}").error is YtError.ExtractionBroken)
        assertTrue(failed(status("SOMETHING_NEW")).error is YtError.ExtractionBroken)
        val noStreaming = """{"playabilityStatus":{"status":"OK"},"videoDetails":{"videoId":"$id"}}"""
        val f = failed(noStreaming)
        assertTrue(f.error is YtError.ExtractionBroken)
        assertTrue(f.fallbackEligible)
    }

    @Test fun onlyNetworkIsRetryable() {
        assertFalse(YtError.Network("x").isTerminal)
        assertTrue(YtError.ExtractionBroken("x").isTerminal)
        assertTrue(YtError.NotReady("x").isTerminal)
        // Must stay an IOException so Media3 hands it to the load-error
        // policy instead of the UnexpectedLoaderException path.
        val asIo: java.io.IOException = YtError.Unavailable("x")
        assertEquals(YtFailureKind.UNAVAILABLE, (asIo as YtError).kind)
    }

    @Test fun sanitizeStripsUrls() {
        val msg = "unexpected end of stream on https://rr1---sn-x.googlevideo.com/videoplayback?ip=203.0.113.7&sig=A"
        val s = YtError.sanitize(msg)
        assertFalse(s.contains("203.0.113.7"))
        assertTrue(s.contains("<url>"))
        assertEquals("(no message)", YtError.sanitize(null))
    }
}
