package com.lofipod.app.data.model

data class Podcast(
    val feedUrl: String,
    val title: String,
    val author: String?,
    val description: String?,
    val artworkUrl: String?,
    val episodes: List<Episode>
)

data class Episode(
    val guid: String,           // unique within the feed
    val feedUrl: String,        // back-reference to its podcast
    val title: String,
    val description: String?,
    val pubDateMillis: Long?,   // epoch ms, null if unparsable
    val audioUrl: String,       // the enclosure URL — this is what we share
    val audioMimeType: String?,
    val durationSeconds: Long?, // null if not in feed
    val episodeArtworkUrl: String?, // many feeds set per-episode art
    /** Audio file size in bytes, from the RSS `enclosure length=` attribute.
     *  Null if the feed doesn't publish one. Rendered as "s=Nmb; d=Nmb"
     *  on each episode row so the user can budget disk + bandwidth before
     *  tapping play or download. Streaming and downloading consume
     *  approximately the same bytes — both pull the full file — so s and d
     *  end up the same number. */
    val audioByteSize: Long? = null,
    /**
     * When this app FIRST saw the episode (epoch ms), stamped by
     * [com.lofipod.app.data.PodcastRepository]'s history merge for guids a
     * refresh brings in that the cached history didn't have. Drives the
     * catalog's "N new" badge instead of [pubDateMillis] because church and
     * sermon feeds back-date pubDate to the preach date, days before the
     * item actually appears in the feed — a pubDate-based badge loses
     * every such episode to the first visit or play in that gap.
     *
     * Null means "no better information than pubDate": the first-ever
     * fetch of a feed, backfilled history, and every episode cached before
     * this field existed. Readers use `firstSeenMillis ?: pubDateMillis`.
     */
    val firstSeenMillis: Long? = null,
    /**
     * Optional one-line credit shown under the date on the Episodes row,
     * e.g. "Jake Rivers · Genesis 4:1-16". Set by fetchers whose source
     * carries a per-episode speaker (the Squarespace sermon blog); null for
     * plain RSS, where the channel author is the only speaker we know.
     * Guest preachers are labeled by exactly this line.
     */
    val byline: String? = null,
    /**
     * Per-episode speaker when the source states one (Squarespace sermon
     * blog), else null. Separate from [byline] so code that needs the
     * person — the study sheet's "Speaker:" field — doesn't have to parse a
     * display string; falls back to the podcast author elsewhere.
     */
    val speaker: String? = null,
)
