package com.lofipod.app.youtube

/**
 * Identity of a YouTube-backed episode, shared by every layer that stores,
 * plays, downloads or shares one.
 *
 * A YouTube episode never stores a playable media URL: googlevideo stream
 * URLs expire after hours, are signed over the requesting IP and die on a
 * network change. Instead [Episode.audioUrl][com.lofipod.app.data.model.Episode.audioUrl]
 * holds the stable, app-private URI `lofipod-yt://video/<videoId>`, and the
 * player's data source (and the downloader) resolve it to a fresh stream
 * URL at fetch time. Every persisted copy of `audioUrl` (episode_state,
 * queue, downloads, feed cache, backups) therefore stays valid forever.
 *
 * The video id goes in the PATH, never the host: ids are case-sensitive and
 * some URI layers lowercase hosts.
 *
 * The guid of a YouTube episode is `yt:<videoId>` everywhere (feeds and
 * kabod packs alike), so one video is one episode app-wide.
 */
object YtUri {
    /** App-private scheme; distinct from the `lofipod` deep-link scheme. */
    const val SCHEME = "lofipod-yt"
    private const val PREFIX = "$SCHEME://video/"
    private const val GUID_PREFIX = "yt:"
    private val ID_RE = Regex("^[A-Za-z0-9_-]{11}$")

    fun isValidId(videoId: String?): Boolean = videoId != null && ID_RE.matches(videoId)

    /** `lofipod-yt://video/<id>` — what goes in `Episode.audioUrl` / a kabod enclosure. */
    fun audioUrl(videoId: String): String {
        require(isValidId(videoId)) { "not a YouTube video id: $videoId" }
        return PREFIX + videoId
    }

    /** `yt:<id>` — the episode guid. */
    fun guid(videoId: String): String {
        require(isValidId(videoId)) { "not a YouTube video id: $videoId" }
        return GUID_PREFIX + videoId
    }

    /** True when [audioUrl] is a YouTube episode URI. */
    fun isYouTube(audioUrl: String?): Boolean = videoIdOf(audioUrl) != null

    /** The video id inside a `lofipod-yt://video/<id>` URI, else null. */
    fun videoIdOf(audioUrl: String?): String? {
        if (audioUrl == null || !audioUrl.startsWith(PREFIX)) return null
        val id = audioUrl.substring(PREFIX.length).substringBefore('?').substringBefore('#').trimEnd('/')
        return id.takeIf { isValidId(it) }
    }

    /** The video id of a `yt:<id>` guid, else null. */
    fun videoIdOfGuid(guid: String?): String? {
        if (guid == null || !guid.startsWith(GUID_PREFIX)) return null
        return guid.substring(GUID_PREFIX.length).takeIf { isValidId(it) }
    }

    /** Public watch page, for sharing. Never fetched by the app. */
    fun watchUrl(videoId: String): String = "https://www.youtube.com/watch?v=$videoId"

    /** Public thumbnail (480x360), usable as episode artwork. */
    fun thumbnailUrl(videoId: String): String = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
}

/**
 * True for media URI schemes the player fetches over the network: plain
 * http(s) and YouTube episodes (resolved to googlevideo at open time).
 * Stream/file handoff, the network-starvation watchdog gate and the
 * stream-error fallbacks key on this instead of comparing against
 * "http"/"https" directly.
 */
fun isRemoteStreamScheme(scheme: String?): Boolean {
    val s = scheme?.lowercase() ?: return false
    return s == "http" || s == "https" || s == YtUri.SCHEME
}

/** [isRemoteStreamScheme] for a whole URL string (e.g. `Episode.audioUrl`). */
fun isRemoteStreamUrl(url: String?): Boolean =
    isRemoteStreamScheme(url?.substringBefore(':', missingDelimiterValue = ""))
