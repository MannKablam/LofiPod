package com.lofipod.app.data

import com.lofipod.app.parser.CatalogItem
import com.lofipod.app.parser.ChannelMeta
import com.lofipod.app.parser.FeedFetcher
import com.lofipod.app.parser.SourceEntry
import com.lofipod.app.parser.SourceGroup
import com.lofipod.app.parser.YouTubeSupplement

/**
 * The canon. The runtime library reads from this list — there is no in-app way
 * to add or remove podcasts. To change the canon, edit this file, commit, build,
 * sideload. That deliberate friction is the feature.
 *
 * Feed URLs were resolved via Podcast Index (api.podcastindex.org/api/podcasts/byfeedid).
 * The IDs below are recorded so a host migration can be re-resolved by re-querying.
 *
 *   Bethany Bible Church                — podcastindex 6442090
 *   CCM — Topical Studies               — podcastindex 638072
 *   CCM — Thru the Bible                — podcastindex 1173954
 *   CCM — Sunday Morning Service        — podcastindex 6316408
 *   CCM — Sunday Evening Service        — podcastindex 6316409
 *   BibleThinker (Mike Winger)          — podcastindex 5128808
 *   Compelled (Paul Hastings)           — iTunes 1412479643
 *   Now That We're A Family             — podcastindex 4469282
 *   Simple Farmhouse Life               — podcastindex 691589
 *   Ask Pastor John                     — iTunes 618132843
 *   Solid Joys (audio)                  — iTunes 1315817340
 *   Light + Truth                       — iTunes 955100693
 *   Just Thinking Podcast               — podcastindex 227760
 *   Alpha and Omega Ministries          — podcastindex 990
 *   Homeschool Made Simple              — podcastindex 277416
 *   The Briefing with Albert Mohler     — podcastindex 511163
 *   The Pour Over                       — podcastindex 4148603
 *   Agape Baptist Church (Mebane NC)    — no podcast feed exists; see below
 *
 * Agape Baptist Church (added v0.11.6). No directory (Apple, Podcast Index,
 * SermonAudio, Subsplash, …) lists a feed for this church, so the source is
 * the church website's own sermon archive: a Squarespace blog collection at
 * agapebc.org/sermons, read on-device through its `?format=json` pages by
 * [com.lofipod.app.parser.SquarespaceBlogFetcher]. Provenance and limits,
 * as surveyed 2026-12-11:
 *   - 395 posts, 2019-11-17 (Mike Morrison's first posted sermon — the
 *     archive starts there; he became Teaching Elder in Feb 2020) through
 *     2024-11-03. 393 posts carry audio, 394 MP3s in all (the 2024-04-07
 *     ordination post has two). Two 2021-04-11 posts have no audio.
 *   - Guest preachers (Jake Rivers, Sean Haney, John Cornette and others,
 *     ~35 sermons) are INCLUDED and labeled: each episode row shows a
 *     "speaker · passage" byline.
 *   - The website archive ends Nov 2024 (collection last updated Jan 2025).
 *     If the site resumes posting, the fetcher picks new posts up
 *     automatically.
 *   - Later sermons are posted only to the church's YouTube channel
 *     (@AgapeBCMebane, UClfWJdQJpx_GqwkyuVgqH6g; v0.11.8). They join this
 *     same feed as audio-only `lofipod-yt://` episodes through the
 *     [YouTubeSupplement]: a bundled backlog (assets/youtube/agape-youtube.json,
 *     from tools/build-agape-youtube.py — 40 sermons: 1 Peter 1-12, The
 *     Life of David 1-26, "Judges: Gideon" and "Visitors of the Newborn
 *     King", none of which the archive has) plus the channel's Atom feed
 *     for anything uploaded after it. YouTube names no preacher, so those
 *     episodes carry no speaker; preaching dates aren't on YouTube either
 *     (they show the upload date — the backlog was uploaded as one batch
 *     in March 2026). An archive MP3 of the same sermon always wins.
 *   - The feedUrl is the collection's real RSS address, kept stable so
 *     guid/feedUrl-keyed state survives a future switch to plain RSS; the
 *     episode guids equal that RSS feed's `<guid>`s for the same reason.
 *   - Artwork: the square YouTube channel avatar (the church logo on white);
 *     the site's own logo is 480x389, not square.
 */
object Sources {

    /**
     * Agape's square cover: the church's YouTube channel avatar (logo on
     * white), at 900 px. HEAD-checked 2026-12-12 (200, image/jpeg). A `ytc/`
     * URL changes if the channel ever swaps its avatar — if the art goes
     * blank, re-copy the current avatar URL from the channel page.
     */
    private const val AGAPE_ARTWORK =
        "https://yt3.googleusercontent.com/ytc/AIdro_lFpPVzsfaiBlTEpDtyWIo1RRcsbNJ5EJdIiy4R0XKYDw=s900-c-k-c0x00ffffff-no-rj"

    /**
     * Bundled Kabod Packs. Each entry uses the synthetic `kabod://<packId>`
     * scheme — [PodcastRepository.fetchOne] sees the scheme and routes to
     * [KabodAssetLoader] (asset file read + parse) instead of HTTP. The same
     * packId must match the bundled file at `assets/kabod/<packId>.kabod`.
     */
    val KABOD_PACKS: List<SourceEntry> = listOf(
        // Canonical order (user direction, v0.11.10): the Kabod packs list
        // reads Genesis to Revelation. KabodArtTest checks this against each
        // pack file's <kabod:bookOfBible>, so a new pack must be slotted in
        // by book, not appended.
        //
        // Old Testament. One pack per book: the 2026-07 curation kept only
        // Mark Chanski's Leviticus series and retired the William Still,
        // Cities Church (Parnell) and Andy Davis Leviticus packs — see
        // [com.lofipod.app.data.KabodAssetLoader.RETIRED_PACK_IDS] for the
        // DB cleanup that removes them from existing installs.
        SourceEntry(
            feedUrl = "kabod://sermonaudio-chanski-leviticus",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "kabod://sermonaudio-allen-ezekiel",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "kabod://monergism-still-hosea",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "kabod://desiringgod-piper-romans",
            displayName = null  // pack file's own title wins
        ),
    )

    /**
     * "Sermons by book" (v0.11.11, user direction): multi-preacher packs, one
     * per book of the Bible, passage by passage. Same `kabod://` asset format
     * and loader as [KABOD_PACKS], but a different kind of resource: a Kabod
     * pack is one preacher's numbered series ("Part N"), while these gather
     * many contributors, so they never show part numbers (the stored
     * partNumber still orders them for autoplay) and get their own dark tile,
     * list screen and covers. Canonical order, like the Kabod packs
     * (KabodArtTest checks it).
     *
     * Built by tools/build-gospel-pack.py from tools/<book>-catalog.json
     * (Twiss, Kyle, Lloyd-Jones, Piper, Durbin, White, Morrison, Washer,
     * Baucham; see tools/preachers.json for every preacher's sources).
     * Preacher chips hide whole voices. Some items are YouTube-only
     * (lofipod-yt:// enclosures, resolved at play time); Agape, Bethany and
     * Calvary Chapel Modesto items reuse those feeds' guids so progress is
     * shared, and no guid is in two packs (episode_kabod is keyed by guid
     * alone).
     */
    val SERMONS_BY_BOOK: List<SourceEntry> = listOf(
        SourceEntry(feedUrl = "kabod://gospel-of-matthew", displayName = null),
        SourceEntry(feedUrl = "kabod://gospel-of-john", displayName = null),
    )

    /** True for a [SERMONS_BY_BOOK] pack's feed URL. */
    fun isSermonsByBook(feedUrl: String?): Boolean =
        feedUrl != null && SERMONS_BY_BOOK.any { it.feedUrl == feedUrl }

    /** True for a [SERMONS_BY_BOOK] pack id (`kabod://<packId>`). */
    fun isSermonsByBookPack(packId: String?): Boolean =
        packId != null && isSermonsByBook("kabod://$packId")

    /** Whether a pack's "Part N" numbering is shown: Kabod packs (one
     *  preacher's series) yes, Sermons by book (many contributors) no. */
    fun showsPartNumbers(packId: String?): Boolean = !isSermonsByBookPack(packId)

    /**
     * The canon, hierarchical. [SourceEntry]s render as a single card; a
     * [SourceGroup] renders as one expandable card-stack whose children show on
     * tap. Order here is the order shown on the catalog screen.
     */
    val PODCASTS: List<CatalogItem> = listOf(
        SourceEntry(
            feedUrl = "https://www.bethanyto.org/feeds/media-libraries/b9b11184-9a80-11ec-b043-0614187498c1",
            displayName = null,
            // Pinned to the church's own CDN copy — same image the feed exposes
            // via <itunes:image>, but hardcoded here so the card always renders
            // even if the feed parse skips the tag for any reason.
            customArtworkUrl = "https://d2114hmso7dut1.cloudfront.net/customers/b644a1dc-9a80-11ec-9c45-0614187498c1/sites/b65149dc-9a80-11ec-b904-0614187498c1/files/3ca82950-fb5c-11ed-b463-69be73fccae6/original/file.jpg",
        ),
        SourceGroup(
            groupId = "ccmodesto",
            groupName = "Calvary Chapel Modesto",
            // Banner for the collapsed CCM cluster. Uses the Topical Studies
            // 1400×1400 podcast cover — it's high-res, CCM-branded, and
            // available on CCM's own DigitalOcean Spaces bucket. Better than
            // letting GroupRow fall back to whichever child happens to load
            // first.
            groupArtworkUrl = "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg",
            children = listOf(
                // Children get short labels so the expanded stack reads cleanly —
                // every CCM feed's own <title> begins with "Calvary Chapel
                // Modesto", which would be redundant under a group header that
                // already says so.
                SourceEntry(
                    feedUrl = "https://ccmodesto.com/?feed=seriesengine&enmse_pid=5",
                    displayName = "Topical Studies"
                ),
                SourceEntry(
                    feedUrl = "https://ccmodesto.com/?feed=seriesengine&enmse_pid=4",
                    displayName = "Thru the Bible"
                ),
                SourceEntry(
                    feedUrl = "https://www.ccmodesto.com/podcast/podcastam.xml",
                    displayName = "Sunday Morning Service",
                    // The feed's <itunes:image> points at
                    // ccmodesto.com/podcast/podcast-cc.jpg, which is currently
                    // uploaded as a zero-byte file. Override with the working
                    // Topical cover so the expanded child still has CCM-branded
                    // art instead of a placeholder. customArtworkUrl is the
                    // catalog card's; channel puts the same cover on the
                    // podcast itself, so the Player and the media
                    // notification show it too instead of a black square.
                    customArtworkUrl = "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg",
                    channel = ChannelMeta(artworkUrl = "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg"),
                ),
                SourceEntry(
                    feedUrl = "https://www.ccmodesto.com/podcast/podcast.xml",
                    displayName = "Sunday Evening Service",
                    // Same broken `podcast-cc.jpg` upstream; same overrides.
                    customArtworkUrl = "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg",
                    channel = ChannelMeta(artworkUrl = "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg"),
                ),
            )
        ),
        // Agape Baptist Church, Mebane NC — the church website's sermon
        // archive (Squarespace blog), not an RSS podcast; see the header
        // comment for provenance and coverage limits. feedUrl is the
        // collection's real RSS URL on purpose (stable identity); the
        // fetcher kind, not the URL, selects the JSON reader.
        SourceEntry(
            feedUrl = "https://www.agapebc.org/sermons?format=rss",
            displayName = "Agape Baptist Church",
            customArtworkUrl = AGAPE_ARTWORK,
            fetcher = FeedFetcher.SQUARESPACE_BLOG,
            channel = ChannelMeta(
                author = "Mike Morrison",
                description = "Sermons from Agape Baptist Church in Mebane, North Carolina, " +
                    "since November 2019: Pastor Mike Morrison and guest speakers. " +
                    "The church website's sermon archive ends in November 2024; " +
                    "later sermons come from the church's YouTube channel and play as audio. " +
                    "YouTube doesn't name the preacher or the date preached, so those " +
                    "show the upload date and no speaker.",
                artworkUrl = AGAPE_ARTWORK,
            ),
            youtube = YouTubeSupplement(
                channelId = "UClfWJdQJpx_GqwkyuVgqH6g",
                // The channel's long-form uploads playlist (UU… with LF):
                // uploads minus Shorts. Not yet seen live; the channel feed
                // is the automatic fallback.
                feedPlaylistId = "UULFlfWJdQJpx_GqwkyuVgqH6g",
                backlogAsset = "youtube/agape-youtube.json",
            ),
        ),
        SourceEntry(
            feedUrl = "https://feeds.castos.com/41z28",
            displayName = null
        ),
        // Compelled (Paul Hastings) — long-form conversion testimonies, one
        // guest per episode. This is the Megaphone feed behind
        // compelledpodcast.com; the feed's own title carries the full
        // "Christian Stories & Testimonies" subtitle.
        SourceEntry(
            feedUrl = "https://feeds.megaphone.fm/compelled",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://app.kajabi.com/podcasts/2147488434/feed",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://feeds.megaphone.fm/TNM1365824398",
            displayName = null
        ),
        SourceGroup(
            groupId = "john-piper",
            groupName = "John Piper",
            children = listOf(
                SourceEntry(
                    feedUrl = "https://feed.desiringgod.org/ask-pastor-john.rss",
                    displayName = null
                ),
                SourceEntry(
                    feedUrl = "https://feed.desiringgod.org/solid-joys-audio.rss",
                    displayName = null
                ),
                SourceEntry(
                    feedUrl = "https://feed.desiringgod.org/light-and-truth.rss",
                    displayName = null
                ),
            )
        ),
        SourceEntry(
            feedUrl = "https://feeds.podcastmirror.com/just-thinking-podcast",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://www.sermonaudio.com/rss_source.rss?sourceid=aominorg&filter=mp3&sortby=date",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://feeds.captivate.fm/homeschool-made-simple/",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://albertmohler.com/category/the-briefing/feed/",
            displayName = null
        ),
        SourceEntry(
            feedUrl = "https://feeds.megaphone.fm/TPOR8396956007",
            displayName = null
        ),
    )

    /**
     * Flattened list of every feed under [PODCASTS] — groups are expanded into
     * their children. The fetch path (CatalogViewModel, PodcastRepository)
     * works at the per-feed level and ignores the grouping; only the catalog
     * screen needs the hierarchical [PODCASTS].
     */
    val PODCAST_FEEDS: List<SourceEntry> = PODCASTS.flatMap { item ->
        when (item) {
            is SourceEntry -> listOf(item)
            is SourceGroup -> item.children
        }
    }

    /** All sources that should be fetched on launch — kabod packs, sermons
     *  by book and RSS feeds. */
    val ALL: List<SourceEntry> = KABOD_PACKS + SERMONS_BY_BOOK + PODCAST_FEEDS

    /**
     * Look up a feed's display name. Children of a [SourceGroup] are returned
     * with the group name prefixed (e.g. "Calvary Chapel Modesto — Topical
     * Studies") so screens outside the catalog (history, metrics) get
     * unambiguous labels. The catalog screen itself reads child names directly
     * off the [SourceEntry] and renders them under the group header without
     * the prefix.
     *
     * Returns null when the entry has no [SourceEntry.displayName] — callers
     * fall back to the feed's own <title>.
     */
    fun displayNameOf(feedUrl: String): String? {
        for (item in PODCASTS) {
            when (item) {
                is SourceEntry -> if (item.feedUrl == feedUrl) return item.displayName
                is SourceGroup -> {
                    val child = item.children.firstOrNull { it.feedUrl == feedUrl }
                    if (child != null) {
                        val childName = child.displayName ?: return null
                        return "${item.groupName} — $childName"
                    }
                }
            }
        }
        return (KABOD_PACKS + SERMONS_BY_BOOK).firstOrNull { it.feedUrl == feedUrl }?.displayName
    }
}
