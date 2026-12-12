package com.lofipod.app.youtube

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * One Innertube client identity. Every constant here is a protocol fact
 * taken from yt-dlp (Unlicense) tag 2026.12.06,
 * `yt_dlp/extractor/youtube/_base.py` `INNERTUBE_CLIENTS` — never from
 * NewPipe/NewPipeExtractor (GPL). When YouTube retires a client (it forced
 * about four such changes in 2026) these are the lines to update, from the
 * then-current yt-dlp release.
 *
 * Both clients below carry `REQUIRE_JS_PLAYER: False` in yt-dlp: their
 * format URLs need no signature decipher and no `n` transform, which is
 * what lets LofiPod stay without a JS engine.
 */
data class InnertubeClientSpec(
    /** yt-dlp's client key, used in diagnostics ("visionos"). */
    val key: String,
    val clientName: String,
    /** `INNERTUBE_CONTEXT_CLIENT_NAME`, sent as X-YouTube-Client-Name. */
    val clientNameId: Int,
    val clientVersion: String,
    val deviceMake: String,
    val deviceModel: String,
    /** Context `userAgent`; also the HTTP User-Agent yt-dlp sends to the
     *  API, and the one LofiPod sends to googlevideo for this client's URLs. */
    val userAgent: String,
    val osName: String,
    val osVersion: String,
    /** yt-dlp's `INNERTUBE_HOST` default for clients that don't override it. */
    val host: String = "www.youtube.com",
)

object InnertubeClients {
    /** yt-dlp's default (and only JS-less default) player client.
     *  "Made for kids" videos aren't served to it. */
    val VISIONOS = InnertubeClientSpec(
        key = "visionos",
        clientName = "VISIONOS",
        clientNameId = 101,
        clientVersion = "1.02",
        deviceMake = "Apple",
        deviceModel = "RealityDevice17,1",
        userAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 " +
            "(KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        osName = "visionOS",
        osVersion = "26.5.23O471",
    )

    /** yt-dlp's fallback for videos visionos refuses. Serves only H.264
     *  video and AAC audio, so itag 140 exists and 251 doesn't. */
    val IOS_PRODUCER = InnertubeClientSpec(
        key = "ios_producer",
        clientName = "IOS_PRODUCER",
        clientNameId = 92,
        clientVersion = "0.147.945",
        deviceMake = "Apple",
        deviceModel = "iPhone16,2",
        userAgent = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
        osName = "iPhone",
        osVersion = "18.3.2.22D82",
    )
}

/**
 * A resolved, directly fetchable audio stream for one video. Lives in
 * memory only (see [YtAudioResolver]): [url] is a googlevideo URL that
 * expires, is signed over the requesting IP, and must never be logged or
 * written to any table — persisted state keeps `lofipod-yt://video/<id>`.
 */
data class ResolvedAudio(
    val videoId: String,
    val url: String,
    val itag: Int,
    /** Base MIME type of the chosen format ("audio/mp4", "audio/webm"). */
    val mimeType: String?,
    /** Exact byte size (`clen` / `contentLength`), -1 when YouTube didn't say. */
    val contentLength: Long,
    val approxDurationMs: Long,
    val lengthSeconds: Long,
    /** Wall-clock ms after which [url] stops working (`expire=`). */
    val expiresAtMs: Long,
    /** User-Agent to send on googlevideo requests for this URL. */
    val userAgent: String,
    /** yt-dlp key of the client that served it ("visionos"). */
    val client: String,
    val resolvedAtMs: Long,
)

/**
 * The pure half of the Innertube mini-client: request shape, response
 * classification, format choice. No I/O and no Android types (org.json and
 * OkHttp's HttpUrl only), so it is covered by JVM fixture tests.
 */
object InnertubeProtocol {

    /** Result of one player request against one client. */
    sealed class PlayerOutcome {
        data class Ok(val audio: ResolvedAudio) : PlayerOutcome()

        /** [fallbackEligible]: the other client may still serve this video
         *  (an UNPLAYABLE / non-bot LOGIN_REQUIRED / ERROR answer, or this
         *  client's contract looking broken). */
        data class Fail(val error: YtError, val fallbackEligible: Boolean) : PlayerOutcome()
    }

    const val ITAG_AAC_128 = 140
    const val ITAG_OPUS_160 = 251

    /** Used when neither `expire=` nor `expiresInSeconds` is present. */
    private const val DEFAULT_URL_LIFETIME_MS = 6L * 60 * 60 * 1000

    fun playerUrl(client: InnertubeClientSpec): String =
        "https://${client.host}/youtubei/v1/player?prettyPrint=false"

    /**
     * Headers exactly as yt-dlp's `generate_api_headers` + `_call_api`
     * build them for a logged-out client: client name id + version, Origin
     * of the API host, the client's User-Agent, JSON content type, and the
     * visitor id only when one is known. LofiPod mirrors yt-dlp's
     * `player_skip=webpage` path, so it has no visitor data and omits it.
     */
    fun playerHeaders(client: InnertubeClientSpec, visitorData: String? = null): Map<String, String> =
        buildMap {
            put("X-YouTube-Client-Name", client.clientNameId.toString())
            put("X-YouTube-Client-Version", client.clientVersion)
            put("Origin", "https://${client.host}")
            put("User-Agent", client.userAgent)
            put("Content-Type", "application/json")
            if (!visitorData.isNullOrBlank()) put("X-Goog-Visitor-Id", visitorData)
        }

    /**
     * Player request body as yt-dlp's `_extract_player_response` sends it:
     * the client context (with `_extract_context`'s enforced hl/timeZone),
     * the video id, `playbackContext.contentPlaybackContext.html5Preference`
     * and the content/racy check-ok flags. No signatureTimestamp: these
     * clients have no player JS.
     */
    fun playerRequestBody(client: InnertubeClientSpec, videoId: String): String {
        val clientCtx = JSONObject()
            .put("clientName", client.clientName)
            .put("clientVersion", client.clientVersion)
            .put("deviceMake", client.deviceMake)
            .put("deviceModel", client.deviceModel)
            .put("userAgent", client.userAgent)
            .put("osName", client.osName)
            .put("osVersion", client.osVersion)
            .put("hl", "en")
            .put("timeZone", "UTC")
            .put("utcOffsetMinutes", 0)
        return JSONObject()
            .put("context", JSONObject().put("client", clientCtx))
            .put("videoId", videoId)
            .put(
                "playbackContext",
                JSONObject().put("contentPlaybackContext", JSONObject().put("html5Preference", "HTML5_PREF_WANTS")),
            )
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .toString()
    }

    /**
     * Classify a 200 player response and, when playable, pick the audio
     * format. Never throws: every failure comes back as [PlayerOutcome.Fail].
     *
     * Classification order follows the error taxonomy: Refused (bot wall,
     * captcha, rate limit, wrong video) before AgeRestricted, GeoBlocked,
     * the specific Unavailable signals (private / members-only), NotReady,
     * then the generic unplayable/unexpected buckets.
     */
    fun parsePlayerResponse(
        body: String,
        videoId: String,
        client: InnertubeClientSpec,
        nowMs: Long,
    ): PlayerOutcome {
        val root = try {
            JSONObject(body)
        } catch (e: JSONException) {
            return fail(YtError.ExtractionBroken("player response is not JSON", client.key, cause = e), fallback = true)
        }
        val ps = root.optJSONObject("playabilityStatus")
            ?: return fail(YtError.ExtractionBroken("player response has no playabilityStatus", client.key), true)
        val status = str(ps, "status").orEmpty()
        val videoDetails = root.optJSONObject("videoDetails")

        // yt-dlp's _invalid_player_response: YouTube answering with a
        // different video is its tell for a blocked IP.
        val returnedId = videoDetails?.let { str(it, "videoId") }
        if (returnedId != null && returnedId != videoId) {
            return fail(YtError.Refused("player answered for a different video", client.key), false)
        }

        val reason = reasonText(ps)
        val subreason = subreasonText(ps)
        val text = normalize(listOfNotNull(reason, subreason).joinToString(" "))
        val detail = "status=$status" + (reason?.let { " reason=\"${it.take(120)}\"" } ?: "")

        // --- Refused: this network, not this video ---
        if ("not a bot" in text || hasPath(ps, "errorScreen", "playerCaptchaViewModel")) {
            // Fallback-eligible: YouTube applies its bot wall per client
            // (seen on-device 2026-12-12: VISIONOS walled from a home
            // network), and yt-dlp likewise tries every client before
            // giving up. If the fallback is walled too, its verdict wins.
            return fail(YtError.Refused("bot check ($detail)", client.key), true)
        }
        if ("content isn't available, try again later" in text) {
            return fail(YtError.Refused("rate limited ($detail)", client.key), false)
        }

        when (status) {
            "OK" -> Unit
            "LIVE_STREAM_OFFLINE" -> return fail(YtError.NotReady("live stream offline ($detail)", client.key), false)
            "AGE_CHECK_REQUIRED", "AGE_VERIFICATION_REQUIRED" ->
                return fail(YtError.AgeRestricted("age gate ($detail)", client.key), false)
            "LOGIN_REQUIRED", "UNPLAYABLE", "ERROR", "CONTENT_CHECK_REQUIRED" ->
                return classifyNotOk(status, ps, text, detail, client)
            else -> return fail(YtError.ExtractionBroken("unexpected playability ($detail)", client.key), true)
        }

        // --- status OK ---
        if (videoDetails != null && (
                videoDetails.optBoolean("isLive") ||
                    videoDetails.optBoolean("isUpcoming") ||
                    videoDetails.optBoolean("isPostLiveDvr")
                )
        ) {
            // isLiveContent alone is NOT here: a finished livestream VOD
            // keeps isLiveContent=true and plays like any upload.
            return fail(YtError.NotReady("live, upcoming or post-live processing", client.key), false)
        }
        val streaming = root.optJSONObject("streamingData")
            ?: return fail(YtError.ExtractionBroken("OK response without streamingData", client.key), true)
        val formats = streaming.optJSONArray("adaptiveFormats")
            ?: return fail(YtError.ExtractionBroken("streamingData without adaptiveFormats", client.key), true)

        val choice = chooseAudioFormat(formats)
        val chosen = choice.chosen ?: return fail(
            YtError.ExtractionBroken(
                if (choice.skippedForJs > 0) {
                    "client contract changed: ${choice.skippedForJs} audio format(s) need cipher/n (no JS engine)"
                } else {
                    "no usable audio format (${choice.audioSeen} audio formats seen)"
                },
                client.key,
            ),
            true,
        )

        val url = chosen.url
        val parsed = url.toHttpUrlOrNull()
        val clen = parsed?.queryParameter("clen")?.toLongOrNull()
            ?: long(chosen.json, "contentLength")
            ?: -1L
        val expireSec = parsed?.queryParameter("expire")?.toLongOrNull()
        val expiresIn = long(streaming, "expiresInSeconds")
        val expiresAt = when {
            expireSec != null && expireSec > 0 -> expireSec * 1000
            expiresIn != null && expiresIn > 0 -> nowMs + expiresIn * 1000
            else -> nowMs + DEFAULT_URL_LIFETIME_MS
        }
        return PlayerOutcome.Ok(
            ResolvedAudio(
                videoId = videoId,
                url = url,
                itag = chosen.itag,
                mimeType = str(chosen.json, "mimeType")?.substringBefore(';')?.trim(),
                contentLength = clen,
                approxDurationMs = long(chosen.json, "approxDurationMs") ?: -1L,
                lengthSeconds = videoDetails?.let { long(it, "lengthSeconds") } ?: -1L,
                expiresAtMs = expiresAt,
                userAgent = client.userAgent,
                client = client.key,
                resolvedAtMs = nowMs,
            ),
        )
    }

    private fun classifyNotOk(
        status: String,
        ps: JSONObject,
        text: String,
        detail: String,
        client: InnertubeClientSpec,
    ): PlayerOutcome {
        val ageGate = status != "ERROR" && (
            hasPath(ps, "desktopLegacyAgeGateReason") ||
                AGE_GATE_MARKERS.any { it in text }
            )
        if (ageGate) return fail(YtError.AgeRestricted("age gate ($detail)", client.key), false)

        if ("available in your country" in text) {
            return fail(YtError.GeoBlocked("geo restricted ($detail)", client.key), false)
        }
        if ("private" in text) return fail(YtError.Unavailable("private ($detail)", client.key), false)
        if (MEMBERS_MARKERS.any { it in text }) {
            return fail(YtError.Unavailable("members-only or paid ($detail)", client.key), false)
        }
        if (NOT_READY_MARKERS.any { it in text }) {
            return fail(YtError.NotReady("not yet available ($detail)", client.key), false)
        }
        return when (status) {
            // A sign-in wall that isn't the bot check ("Please sign in" on
            // some non-agegated videos): the other client may not get it.
            "LOGIN_REQUIRED" -> fail(YtError.Unavailable("sign-in required ($detail)", client.key), true)
            // UNPLAYABLE/ERROR include "made for kids" refusals on visionos,
            // which yt-dlp retries with ios_producer.
            "UNPLAYABLE", "ERROR" -> fail(YtError.Unavailable("unplayable ($detail)", client.key), true)
            else -> fail(YtError.ExtractionBroken("unexpected playability ($detail)", client.key), true)
        }
    }

    /** Outcome of [chooseAudioFormat]; [chosen] null when nothing usable. */
    data class FormatChoice(
        val chosen: Candidate?,
        /** Audio formats seen at all (before filtering). */
        val audioSeen: Int,
        /** Otherwise-eligible formats dropped for signatureCipher or `n`. */
        val skippedForJs: Int,
    )

    data class Candidate(
        val itag: Int,
        val url: String,
        val bitrate: Long,
        /** 2 = the track says "original", 1 = default track or no track. */
        val trackRank: Int,
        val json: JSONObject,
    )

    /**
     * Format choice: audio-only, not DRC (LofiPod has its own Leveler), no
     * DRM, not a live/OTF segment stream, and only the original/default
     * audio track (auto-dubbed tracks would hand the user a machine voice
     * in another language). Among those: itag 140 (AAC, the one format
     * every fallback client also has), then 251 (Opus), else the highest
     * bitrate. A track labelled "original" beats a merely default one, as
     * in yt-dlp's language preference.
     *
     * A plain `url` is required. A format that only has `signatureCipher`,
     * or whose URL carries an `n` challenge, is skipped — yt-dlp skips it
     * too when it can't run the player JS — and when that leaves nothing
     * the caller reports "client contract changed".
     */
    fun chooseAudioFormat(formats: JSONArray): FormatChoice {
        var audioSeen = 0
        var skippedForJs = 0
        val candidates = mutableListOf<Candidate>()
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val mime = str(f, "mimeType") ?: continue
            if (!mime.startsWith("audio/")) continue
            audioSeen++
            if (f.optBoolean("isDrc")) continue
            if ((f.optJSONArray("drmFamilies")?.length() ?: 0) > 0) continue
            if (f.has("targetDurationSec")) continue
            if (str(f, "type") == "FORMAT_STREAM_TYPE_OTF") continue
            val itag = long(f, "itag")?.toInt() ?: continue

            val track = f.optJSONObject("audioTrack")
            val trackRank = if (track == null) {
                1
            } else {
                val name = str(track, "displayName").orEmpty().lowercase()
                when {
                    "descriptive" in name -> 0
                    "original" in name -> 2
                    track.optBoolean("audioIsDefault") -> 1
                    else -> 0
                }
            }
            if (trackRank == 0) continue

            val url = str(f, "url")
            if (url == null) {
                if (f.has("signatureCipher") || f.has("cipher")) skippedForJs++
                continue
            }
            val parsed = url.toHttpUrlOrNull() ?: continue
            if (!parsed.queryParameter("n").isNullOrEmpty()) {
                skippedForJs++
                continue
            }
            val bitrate = long(f, "averageBitrate") ?: long(f, "bitrate") ?: 0L
            candidates += Candidate(itag, url, bitrate, trackRank, f)
        }
        // If any track is labelled original, dubbed-but-default tracks lose.
        val bestRank = candidates.maxOfOrNull { it.trackRank } ?: 0
        val pool = candidates.filter { it.trackRank == bestRank }
        val chosen = pool.firstOrNull { it.itag == ITAG_AAC_128 }
            ?: pool.firstOrNull { it.itag == ITAG_OPUS_160 }
            ?: pool.maxByOrNull { it.bitrate }
        return FormatChoice(chosen, audioSeen, skippedForJs)
    }

    // --- JSON helpers (tolerant of Android's and the reference org.json's
    // differing null/number coercions) ---

    private fun str(o: JSONObject, key: String): String? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is String -> v
            is Number, is Boolean -> v.toString()
            else -> null
        }?.takeIf { it.isNotEmpty() }
    }

    private fun long(o: JSONObject, key: String): Long? {
        if (!o.has(key) || o.isNull(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    private fun hasPath(o: JSONObject, vararg keys: String): Boolean {
        var cur: JSONObject = o
        for ((i, k) in keys.withIndex()) {
            if (!cur.has(k) || cur.isNull(k)) return false
            if (i == keys.lastIndex) return true
            cur = cur.optJSONObject(k) ?: return false
        }
        return true
    }

    /** yt-dlp's `_get_text`: `simpleText`, else the concatenated `runs`. */
    private fun text(o: JSONObject?): String? {
        if (o == null) return null
        str(o, "simpleText")?.let { return it }
        val runs = o.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) runs.optJSONObject(i)?.let { r -> str(r, "text")?.let(sb::append) }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    private fun reasonText(ps: JSONObject): String? {
        val err = ps.optJSONObject("errorScreen")
        return text(err?.optJSONObject("playerErrorMessageRenderer")?.optJSONObject("reason"))
            ?: str(ps, "reason")
            ?: err?.optJSONObject("playerInterstitialRenderer")?.optJSONObject("content")
                ?.optJSONObject("interstitialViewModel")?.optJSONObject("title")?.let { str(it, "content") }
    }

    private fun subreasonText(ps: JSONObject): String? {
        val err = ps.optJSONObject("errorScreen")
        return text(err?.optJSONObject("playerErrorMessageRenderer")?.optJSONObject("subreason"))
            ?: err?.optJSONObject("playerInterstitialRenderer")?.optJSONObject("content")
                ?.optJSONObject("interstitialViewModel")?.optJSONObject("description")?.let { str(it, "content") }
    }

    /** Lowercase, curly apostrophes folded, so phrase matching is stable. */
    private fun normalize(s: String): String =
        s.replace('’', '\'').replace('‘', '\'').lowercase()

    private fun fail(error: YtError, fallback: Boolean) = PlayerOutcome.Fail(error, fallback)

    /** yt-dlp `_is_agegated` reason/status markers. */
    private val AGE_GATE_MARKERS = listOf(
        "confirm your age", "age-restricted", "inappropriate",
        "age_verification_required", "age_check_required",
    )
    private val MEMBERS_MARKERS = listOf("members", "join this channel", "paid", "purchase", "premium")
    private val NOT_READY_MARKERS = listOf(
        "premiere", "live event will begin", "scheduled", "will begin in", "processing", "being processed",
    )
}
