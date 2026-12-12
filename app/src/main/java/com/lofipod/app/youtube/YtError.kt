package com.lofipod.app.youtube

import java.io.IOException

/** Failure class of a YouTube resolve, for health bookkeeping and policy. */
enum class YtFailureKind {
    NETWORK,
    REFUSED,
    AGE_RESTRICTED,
    GEO_BLOCKED,
    UNAVAILABLE,
    NOT_READY,
    EXTRACTION_BROKEN,
    SERVER_ERROR,
}

/**
 * Why a YouTube video could not be turned into a playable audio URL.
 *
 * **An [IOException] on purpose.** The player's resolver throws these from
 * `ResolvingDataSource.Resolver.resolveDataSpec`, inside the Loader. A
 * non-IOException there takes Media3's "unexpected exception loading
 * stream" path (UnexpectedLoaderException): never retried, and logged as a
 * crash-looking stack trace. As an IOException it reaches the
 * LoadErrorHandlingPolicy, which decides per kind: only the transient kinds
 * ([Network], [ServerError]) are worth the default retry ladder; every
 * other kind is terminal for this attempt ([isTerminal]) — retrying an age
 * gate or a removed video just spends more Innertube POSTs on the same
 * answer.
 *
 * [message] (the IOException message) is a technical one-liner for the
 * diagnostics log; [userMessage] is the short sentence a snackbar shows.
 * Neither ever contains a googlevideo URL (it embeds the device IP).
 */
sealed class YtError(
    detail: String,
    /** yt-dlp key of the client that produced this answer, when known. */
    val client: String?,
    /** HTTP status of the failing Innertube request, when there was one. */
    val httpCode: Int?,
    cause: Throwable? = null,
) : IOException(detail, cause) {

    abstract val kind: YtFailureKind
    abstract val userMessage: String

    /** False only for the transient kinds ([Network], [ServerError]): a
     *  retry soon may well succeed. A non-terminal error is never
     *  negative-cached and never counts toward the circuit breaker. */
    open val isTerminal: Boolean get() = true

    /** Same error, with [extra] appended to the diagnostics detail. */
    abstract fun withDetail(extra: String): YtError

    /** Connection failure or timeout talking to YouTube. */
    class Network(detail: String, client: String? = null, cause: Throwable? = null) :
        YtError(detail, client, null, cause) {
        override val kind get() = YtFailureKind.NETWORK
        override val userMessage get() = "Couldn't reach YouTube. Check the connection and try again."
        override val isTerminal get() = false
        override fun withDetail(extra: String) = Network("$message; $extra", client, cause)
    }

    /** HTTP 429, a "confirm you're not a bot" sign-in wall, a captcha, or
     *  YouTube answering for a different video — this network/IP is being
     *  refused, not this video. */
    class Refused(detail: String, client: String? = null, httpCode: Int? = null) :
        YtError(detail, client, httpCode) {
        override val kind get() = YtFailureKind.REFUSED
        override val userMessage get() =
            "YouTube is refusing this network right now. Try switching between Wi-Fi and mobile data."
        override fun withDetail(extra: String) = Refused("$message; $extra", client, httpCode)
    }

    class AgeRestricted(detail: String, client: String? = null) : YtError(detail, client, null) {
        override val kind get() = YtFailureKind.AGE_RESTRICTED
        override val userMessage get() = "This video is age-restricted on YouTube and can't play without a sign-in."
        override fun withDetail(extra: String) = AgeRestricted("$message; $extra", client)
    }

    class GeoBlocked(detail: String, client: String? = null) : YtError(detail, client, null) {
        override val kind get() = YtFailureKind.GEO_BLOCKED
        override val userMessage get() = "This video isn't available in your country."
        override fun withDetail(extra: String) = GeoBlocked("$message; $extra", client)
    }

    /** Private, removed, members-only, terminated account, or otherwise
     *  refused for this video specifically. */
    class Unavailable(detail: String, client: String? = null) : YtError(detail, client, null) {
        override val kind get() = YtFailureKind.UNAVAILABLE
        override val userMessage get() = "This video is unavailable on YouTube."
        override fun withDetail(extra: String) = Unavailable("$message; $extra", client)
    }

    /** Live right now, upcoming/premiere pending, or a finished stream
     *  YouTube is still processing into a VOD. */
    class NotReady(detail: String, client: String? = null) : YtError(detail, client, null) {
        override val kind get() = YtFailureKind.NOT_READY
        override val userMessage get() = "YouTube hasn't finished preparing this sermon yet. Try again later."
        override fun withDetail(extra: String) = NotReady("$message; $extra", client)
    }

    /** Anything unexpected: the player endpoint answering 4xx/5xx (not
     *  429), a JSON shape change, no usable audio format, cipher-only or
     *  `n`-challenged URLs (which would need a JS engine), or googlevideo
     *  refusing even freshly resolved URLs. Counts toward the circuit
     *  breaker in [YouTubeHealth]. */
    class ExtractionBroken(detail: String, client: String? = null, httpCode: Int? = null, cause: Throwable? = null) :
        YtError(detail, client, httpCode, cause) {
        override val kind get() = YtFailureKind.EXTRACTION_BROKEN
        override val userMessage get() = "YouTube isn't serving this sermon right now. A LofiPod update may be needed."
        override fun withDetail(extra: String) = ExtractionBroken("$message; $extra", client, httpCode, cause)
    }

    /** The player endpoint (or googlevideo) kept answering 5xx through the
     *  in-request retries: a YouTube-side incident, not a verdict about
     *  this video or this client. Transient like [Network] — Media3 retries
     *  it, the resolver doesn't negative-cache it, and it doesn't count
     *  toward the breaker. */
    class ServerError(detail: String, client: String? = null, httpCode: Int? = null) :
        YtError(detail, client, httpCode) {
        override val kind get() = YtFailureKind.SERVER_ERROR
        override val userMessage get() = "YouTube is having trouble right now. Try again in a few minutes."
        override val isTerminal get() = false
        override fun withDetail(extra: String) = ServerError("$message; $extra", client, httpCode)
    }

    companion object {
        private val URL_RE = Regex("""(?i)\b(?:https?|lofipod-yt)://\S+""")

        /**
         * Strip anything URL-shaped from a free-form exception message before
         * it is logged or persisted. OkHttp messages mostly carry only the
         * host, but a googlevideo URL (signed over the device IP) must never
         * reach the diagnostics file or the downloads table, so YouTube paths
         * pass every foreign message through here.
         */
        fun sanitize(message: String?): String =
            (message ?: "(no message)").replace(URL_RE, "<url>").take(300)
    }
}
