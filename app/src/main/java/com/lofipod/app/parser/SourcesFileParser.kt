package com.lofipod.app.parser

/**
 * One displayable item in the catalog. Either a single feed (most podcasts) or
 * a named group of feeds (e.g. Calvary Chapel Modesto's four sub-feeds, John
 * Piper's three Desiring God shows). Groups are rendered as expandable "card
 * stacks" on the catalog screen; the file-override path in [SourcesFileParser]
 * only ever produces flat [SourceEntry] items.
 */
sealed interface CatalogItem {
    /** Stable identity for list keys & expansion state. */
    val id: String
    /** Display label, or null for a flat entry that wants to fall back to the
     *  feed's own <title> tag. */
    val displayName: String?
}

data class SourceEntry(
    val feedUrl: String,
    override val displayName: String?,   // null => fall back to feed's own <title>
    /**
     * Optional override for this feed's catalog artwork. When non-null, the
     * catalog renders this URL instead of whatever the parsed feed exposes
     * via `<itunes:image>`. Useful when the feed-attached art is broken
     * (e.g. CCM's `podcast-cc.jpg` is uploaded as 0 bytes), bland, or
     * resolves slowly enough that a placeholder is what the user sees.
     */
    val customArtworkUrl: String? = null,
    /**
     * How [com.lofipod.app.data.PodcastRepository.fetchOne] gets this
     * source's episodes. An explicit field rather than URL-scheme dispatch
     * so [feedUrl] can stay the source's real, stable RSS address even when
     * we read a richer upstream format: every per-episode table and
     * feed-keyed setting (podcast_state, feed_visit, auto_download, the
     * disk-cache file name) is keyed by feedUrl/guid, so switching fetcher
     * later must not have to change the URL. (`kabod://` packs predate
     * this and still route by scheme.)
     */
    val fetcher: FeedFetcher = FeedFetcher.RSS,
    /**
     * Channel-level metadata for fetchers whose upstream has no podcast
     * channel to read it from (a church blog has no author or square
     * cover art). Applied over whatever the fetcher produced; null fields
     * leave the fetched value alone. Unlike [customArtworkUrl] — which only
     * the catalog card reads — [ChannelMeta.artworkUrl] lands on
     * [com.lofipod.app.data.model.Podcast.artworkUrl], so the Player and
     * the media notification get it too.
     */
    val channel: ChannelMeta? = null,
    /**
     * Built-in YouTube supplement: sermons the source posts only on its
     * YouTube channel, merged into this feed after its own fetch (see
     * [YouTubeSupplement]). Only code sets this — there is no user path
     * for adding YouTube content, by design. Read by the
     * [FeedFetcher.SQUARESPACE_BLOG] path only (its one user, Agape);
     * an RSS source would ignore it.
     */
    val youtube: YouTubeSupplement? = null,
) : CatalogItem {
    override val id: String get() = feedUrl
}

/**
 * A church whose website archive stops short while its YouTube channel
 * keeps going (Agape: archive ends 2024-11, YouTube runs on). The feed's
 * own fetcher stays the source of truth; YouTube items are layered on top
 * as `lofipod-yt://` episodes, and an archive MP3 always wins over a
 * YouTube copy of the same sermon
 * ([com.lofipod.app.parser.YouTubeSupplementFetcher]).
 *
 * Two inputs, because they fail differently:
 *  - [backlogAsset]: a bundled, curated JSON list of the YouTube-only
 *    sermons known at build time (tools/build-agape-youtube.py). Works
 *    offline and has no length cap. Its items are history, never "new".
 *  - The channel's public Atom feed, read on each refresh for uploads
 *    after the backlog was cut. It only lists the 15 newest uploads, and
 *    its failure never fails the feed's refresh.
 */
data class YouTubeSupplement(
    /** `UC…` channel id; its `channel_id=` Atom feed is the fallback. */
    val channelId: String,
    /**
     * Playlist whose Atom feed is read first — the channel's long-form
     * uploads playlist (`UULF…`), which leaves Shorts out. Null = the
     * channel feed only.
     */
    val feedPlaylistId: String? = null,
    /** Asset path of the bundled backlog, e.g. `youtube/agape-youtube.json`. */
    val backlogAsset: String? = null,
)

/**
 * Which on-device fetcher reads a [SourceEntry]. Each kind carries its own
 * per-fetch time budget because the shapes differ wildly: one RSS document
 * vs. a paged blog walk.
 */
enum class FeedFetcher(
    /** Hard wall-clock cap for one fetch of a source of this kind, inside
     *  [com.lofipod.app.data.PodcastRepository.fetchFeeds]. */
    val timeoutMs: Long,
) {
    /** One RSS 2.0 / iTunes document over HTTP (conditional GET). */
    RSS(timeoutMs = 60_000L),

    /**
     * A Squarespace blog collection read through its `?format=json`
     * pages ([com.lofipod.app.parser.SquarespaceBlogFetcher]). The very
     * first fetch walks the whole archive (20 pages for Agape — ~20
     * sequential requests), so the budget is four RSS budgets; each page
     * is committed as it lands, so even a timeout keeps the pages already
     * read and the next refresh resumes where this one stopped.
     */
    SQUARESPACE_BLOG(timeoutMs = 240_000L),
}

/** See [SourceEntry.channel]. */
data class ChannelMeta(
    val author: String? = null,
    val description: String? = null,
    val artworkUrl: String? = null,
)

data class SourceGroup(
    val groupId: String,
    val groupName: String,
    val children: List<SourceEntry>,
    /**
     * Optional banner artwork for the cluster's collapsed card. When null,
     * [com.lofipod.app.ui.screens.CatalogScreen] falls back to the first
     * loaded child's artwork — which is fine for most groups but can be
     * misleading when one feed's brand dominates a multi-show cluster.
     */
    val groupArtworkUrl: String? = null,
) : CatalogItem {
    override val id: String get() = groupId
    override val displayName: String get() = groupName
}

/**
 * Parses the user-supplied sources file (.md or .txt).
 *
 * Format per non-comment line:
 *   <feed URL> [ | display name ]
 *
 * Comments start with '#'. Blank lines are ignored. The file-override path
 * always produces flat [SourceEntry] items — group structure is in-code only.
 */
object SourcesFileParser {

    fun parse(text: String): List<SourceEntry> {
        val out = mutableListOf<SourceEntry>()
        text.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach

            // Allow either "url | name" or just "url"
            val parts = line.split("|", limit = 2).map { it.trim() }
            val url = parts[0]
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@forEach

            val name = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
            out += SourceEntry(feedUrl = url, displayName = name)
        }
        return out
    }
}
