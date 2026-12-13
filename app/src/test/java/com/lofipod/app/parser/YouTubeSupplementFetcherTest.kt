package com.lofipod.app.parser

import com.lofipod.app.data.model.Episode
import com.lofipod.app.youtube.YtUri
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.util.Collections

/**
 * [YouTubeSupplementFetcher]: the composite fetcherState (including the
 * pre-supplement Squarespace string), dedupe against the archive, the
 * live merge plan, and the feed fallback / conditional GET — the HTTP
 * layer is driven by an in-process interceptor, never the network.
 */
class YouTubeSupplementFetcherTest {

    private val day = 24L * 60 * 60 * 1000
    private val t0 = 1_800_000_000_000L

    // ---- fetcherState ------------------------------------------------------

    @Test
    fun legacySquarespaceStateDecodes() {
        val legacy = """{"backfillComplete":true,"resumeOffset":1730000000000}"""
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(legacy))
        val walk = SquarespaceBlogFetcher.WalkState.decode(legacy)
        assertEquals(SquarespaceBlogFetcher.WalkState(backfillComplete = true, resumeOffset = 1_730_000_000_000L), walk)
        // Re-encoding with no YouTube state yet is byte-identical to the walk alone.
        assertEquals(walk.encode(), YouTubeSupplementFetcher.encodeState(walk, YouTubeSupplementFetcher.FeedState()))
    }

    @Test
    fun compositeStateRoundTrips() {
        val walk = SquarespaceBlogFetcher.WalkState(backfillComplete = false, resumeOffset = 42L)
        val yt = YouTubeSupplementFetcher.FeedState(
            mapOf(
                "https://www.youtube.com/feeds/videos.xml?playlist_id=UULVx" to
                    YouTubeSupplementFetcher.Remembered(entriesHash = "h2"),
                "https://www.youtube.com/feeds/videos.xml?playlist_id=UULFx" to
                    YouTubeSupplementFetcher.Remembered(
                        etag = "\"abc-123\"",
                        lastModified = "Sat, 12 Dec 2026 10:00:00 GMT",
                        entriesHash = "h1",
                    ),
            ),
        )
        val s = YouTubeSupplementFetcher.encodeState(walk, yt)
        // Both halves come back, each through its own decoder.
        assertEquals(walk, SquarespaceBlogFetcher.WalkState.decode(s))
        assertEquals(yt, YouTubeSupplementFetcher.decodeState(s))
        // The same state always encodes to the same string, whatever the map
        // order: an unchanged refresh must compare equal and write nothing.
        val reordered = YouTubeSupplementFetcher.FeedState(yt.feeds.entries.reversed().associate { it.toPair() })
        assertEquals(s, YouTubeSupplementFetcher.encodeState(walk, reordered))
        assertEquals(s, YouTubeSupplementFetcher.encodeState(walk, YouTubeSupplementFetcher.decodeState(s)))
    }

    @Test
    fun firstDevBuildSingleFeedStateIsNotTrusted() {
        // v0.11.8-dev before the review fixes: one feed, top-level keys,
        // saved even for an empty listing. The walk half decodes as before;
        // the YouTube half reads as nothing, so the next refresh asks every
        // feed with a plain GET.
        val old = """{"backfillComplete":true,"resumeOffset":7,""" +
            """"ytFeed":"https://www.youtube.com/feeds/videos.xml?channel_id=UCx","ytEtag":"\"e1\""}"""
        assertEquals(SquarespaceBlogFetcher.WalkState(backfillComplete = true, resumeOffset = 7L),
            SquarespaceBlogFetcher.WalkState.decode(old))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(old))
        // Re-encoding drops the old keys.
        val walk = SquarespaceBlogFetcher.WalkState.decode(old)
        assertEquals(walk.encode(), YouTubeSupplementFetcher.encodeState(walk, YouTubeSupplementFetcher.decodeState(old)))
    }

    @Test
    fun brokenOrAbsentStateIsEmpty() {
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(null))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(""))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState("not json"))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState("""{"ytFeeds":"x"}"""))
        // Entries without a URL are skipped, the rest kept.
        assertEquals(
            YouTubeSupplementFetcher.FeedState(mapOf("u" to YouTubeSupplementFetcher.Remembered(entriesHash = "h"))),
            YouTubeSupplementFetcher.decodeState("""{"ytFeeds":[{"etag":"e"},{"url":"u","hash":"h"},3]}"""),
        )
    }

    // ---- Dedupe and plan -------------------------------------------------

    private fun archive(guid: String, title: String, date: Long?, seconds: Long? = null) = Episode(
        guid = guid, feedUrl = "f", title = title, description = null, pubDateMillis = date,
        audioUrl = "https://static1.squarespace.com/$guid.mp3", audioMimeType = "audio/mpeg",
        durationSeconds = seconds, episodeArtworkUrl = null, speaker = "Mike Morrison",
    )

    private fun yt(id: String, title: String, date: Long?, seconds: Long? = null) = Episode(
        guid = YtUri.guid(id), feedUrl = "f", title = title, description = null, pubDateMillis = date,
        audioUrl = YtUri.audioUrl(id), audioMimeType = "audio/mp4", durationSeconds = seconds,
        episodeArtworkUrl = null,
    )

    private fun dups(c: List<Episode>, a: List<Episode>) = YouTubeSupplementFetcher.duplicatesOfArchive(c, a)

    @Test
    fun sameTitleWithinThreeWeeksIsADuplicate() {
        val a = listOf(archive("A1", "1 Peter: Love One Another", t0))
        assertEquals(setOf("yt:aaaaaaaaaaa"), dups(listOf(yt("aaaaaaaaaaa", "Love One Another", t0 + 10 * day)), a))
        // Apostrophes and case don't matter.
        val b = listOf(archive("B1", "The Cost of DAVID'S Lie", t0))
        assertEquals(setOf("yt:bbbbbbbbbbb"), dups(listOf(yt("bbbbbbbbbbb", "The Cost of David’s Lie", t0)), b))
    }

    @Test
    fun titleAloneIsNotEnough() {
        val a = listOf(archive("A1", "Love One Another", t0))
        // Same title, 22 days apart: a different sermon.
        assertTrue(dups(listOf(yt("aaaaaaaaaaa", "Love One Another", t0 + 22 * day)), a).isEmpty())
        // Either date unknown: never a match.
        assertTrue(dups(listOf(yt("aaaaaaaaaaa", "Love One Another", null)), a).isEmpty())
        assertTrue(dups(listOf(yt("aaaaaaaaaaa", "Love One Another", t0)),
            listOf(archive("A2", "Love One Another", null))).isEmpty())
    }

    @Test
    fun shortTitlesNeedEquality() {
        // "Introduction" is inside "Introduction to Nehemiah", but one word proves nothing.
        val a = listOf(archive("A1", "Introduction to Nehemiah", t0))
        assertTrue(dups(listOf(yt("aaaaaaaaaaa", "Introduction", t0)), a).isEmpty())
        // Three words or more: whole-word containment counts.
        val b = listOf(archive("B1", "Mark: The Selection of the Twelve Apostles", t0))
        assertEquals(setOf("yt:bbbbbbbbbbb"), dups(listOf(yt("bbbbbbbbbbb", "Selection of the Twelve", t0)), b))
        // Containment is by words, not characters ("Lie" is not "Lies").
        val c = listOf(archive("C1", "The Cost of David's Lies Revealed", t0))
        assertTrue(dups(listOf(yt("ccccccccccc", "The Cost of David's Lie", t0)), c).isEmpty())
    }

    @Test
    fun partNumbersAndLengthsMustAgree() {
        val a = listOf(archive("A1", "Deliverance and Betrayal", t0, seconds = 2600))
        assertTrue(dups(listOf(yt("aaaaaaaaaaa", "Deliverance and Betrayal, Part 2", t0)), a).isEmpty())
        assertEquals(setOf("yt:bbbbbbbbbbb"),
            dups(listOf(yt("bbbbbbbbbbb", "Deliverance and Betrayal, Part 1", t0, seconds = 2700)), a))
        // Both lengths known and > 3 minutes apart: different recordings.
        assertTrue(dups(listOf(yt("ccccccccccc", "Deliverance and Betrayal", t0, seconds = 3400)), a).isEmpty())
    }

    @Test
    fun planAddsLiveOnlyAndSkipsBacklogAndPremieres() {
        val backlogItem = yt("bbbbbbbbbbb", "Backlog Sermon", t0)
        val current = listOf(archive("A1", "Old Sermon", t0 - 400 * day), backlogItem)
        val live = listOf(
            yt("bbbbbbbbbbb", "Backlog Sermon (edited title)", t0),   // owned by the backlog
            yt("nnnnnnnnnnn", "Brand New Sermon", t0 + day),
            yt("ppppppppppp", "Premiere Tomorrow", t0 + 3 * day),     // after "now"
            yt("nnnnnnnnnnn", "Brand New Sermon", t0 + day),          // listed twice
        )
        val plan = YouTubeSupplementFetcher.planLive(current, live, backlogIds = setOf("bbbbbbbbbbb"), nowMs = t0 + 2 * day)
        assertEquals(listOf("yt:nnnnnnnnnnn"), plan.add.map { it.guid })
        assertTrue(plan.drop.isEmpty())
    }

    @Test
    fun planPrunesKeptLiveItemsTheArchiveGained() {
        // A live item from an earlier refresh (no longer in the 15-item feed)
        // and the archive now posting the same sermon as an MP3.
        val current = listOf(
            archive("A9", "1 Peter: Love One Another", t0 + 2 * day),
            yt("lllllllllll", "Love One Another", t0),
            // Backlog items are never pruned here, even on a title match.
            yt("bbbbbbbbbbb", "Love One Another", t0),
        )
        val plan = YouTubeSupplementFetcher.planLive(current, live = emptyList(),
            backlogIds = setOf("bbbbbbbbbbb"), nowMs = t0 + 5 * day)
        assertEquals(setOf("yt:lllllllllll"), plan.drop)
        assertTrue(plan.add.isEmpty())
        // A fresh live entry that duplicates the archive is never added.
        val plan2 = YouTubeSupplementFetcher.planLive(current.take(1),
            live = listOf(yt("mmmmmmmmmmm", "Love One Another", t0 + day)),
            backlogIds = emptySet(), nowMs = t0 + 5 * day)
        assertTrue(plan2.add.isEmpty())
        assertEquals(setOf("yt:mmmmmmmmmmm"), plan2.drop)
    }

    @Test
    fun planSkipsUploadsTheBacklogWasCuratedFrom() {
        // The live playlist lists old service streams: the backlog left them
        // out (a recital) or the archive has them under a slightly different
        // title. Only uploads after the backlog's newest item are live.
        val newestBacklog = t0
        val live = listOf(
            yt("rrrrrrrrrrr", "2020 Piano Recital", t0 - 1000 * day),
            yt("iiiiiiiiiii", "The Preacher Ponders Independence and Interdependence", t0 - 1500 * day),
            yt("sssssssssss", "Same Second As The Backlog", t0),
            yt("uuuuuuuuuuu", "Undated", null),
            yt("nnnnnnnnnnn", "Brand New Sermon", t0 + day),
        )
        val plan = YouTubeSupplementFetcher.planLive(emptyList(), live, backlogIds = emptySet(),
            nowMs = t0 + 2 * day, curatedUntilMs = newestBacklog)
        assertEquals(listOf("yt:nnnnnnnnnnn"), plan.add.map { it.guid })
        // No backlog, no cutoff: as before (undated kept, nothing skipped by age).
        val plain = YouTubeSupplementFetcher.planLive(emptyList(), live, backlogIds = emptySet(), nowMs = t0 + 2 * day)
        assertEquals(5, plain.add.size)
    }

    // ---- YouTube vs YouTube (re-review R1.0) --------------------------------

    private fun plan(
        current: List<Episode>,
        live: List<Episode>,
        nowMs: Long,
        longFormIds: Set<String> = emptySet(),
        backlogIds: Set<String> = emptySet(),
    ) = YouTubeSupplementFetcher.planLive(current, live, backlogIds, nowMs, longFormIds = longFormIds)

    @Test
    fun streamGivesWayToItsLongFormUpload() {
        // Sunday's stream went in; on Tuesday the edited sermon is on UULF,
        // whose listing reaches back a month.
        val stream = yt("sssssssssss", "Love One Another", t0)
        val upload = yt("rrrrrrrrrrr", "1 John: Love One Another", t0 + 2 * day)
        val older = yt("ooooooooooo", "Walking in the Light", t0 - 30 * day)
        val uulf = setOf("rrrrrrrrrrr", "ooooooooooo")
        val tuesday = plan(listOf(stream), listOf(upload, older, stream), t0 + 3 * day, uulf)
        assertEquals(setOf("yt:sssssssssss"), tuesday.drop)
        assertEquals(setOf("yt:rrrrrrrrrrr", "yt:ooooooooooo"), tuesday.add.map { it.guid }.toSet())
        // Both first seen in one refresh: the stream is never added, and
        // there's nothing to prune.
        val together = plan(emptyList(), listOf(upload, older, stream), t0 + 3 * day, uulf)
        assertEquals(setOf("yt:rrrrrrrrrrr", "yt:ooooooooooo"), together.add.map { it.guid }.toSet())
        assertTrue(together.drop.isEmpty())
        // A copy only gives way to one at least as new: a pre-recorded upload
        // older than the stream leaves both listed - and stays that way on
        // a 304 refresh that lists the stream again, so nothing flips.
        val early = yt("eeeeeeeeeee", "Love One Another", t0 - day)
        val preRecorded = plan(listOf(stream), listOf(early, older), t0 + 3 * day, setOf("eeeeeeeeeee", "ooooooooooo"))
        assertTrue(preRecorded.drop.isEmpty())
        assertEquals(setOf("yt:eeeeeeeeeee", "yt:ooooooooooo"), preRecorded.add.map { it.guid }.toSet())
        val after = plan(listOf(stream, early, older), listOf(stream), t0 + 4 * day)
        assertEquals(listOf("yt:sssssssssss"), after.add.map { it.guid })
        assertTrue(after.drop.isEmpty())
    }

    @Test
    fun droppedStreamStaysOutWhileTheLongFormPlaylistAnswers304() {
        // After the drop UULF answers 304 (nothing known about it) and UULV
        // lists the stream again: not re-added, and no prune to write.
        val upload = yt("rrrrrrrrrrr", "Love One Another", t0 + 2 * day)
        val stream = yt("sssssssssss", "Love One Another", t0)
        val again = plan(listOf(upload), listOf(stream), t0 + 5 * day)
        assertTrue(again.add.isEmpty())
        assertTrue(again.drop.isEmpty())
        // A newer stream under the same title (next week's "Sunday Service")
        // is another sermon: it comes in.
        val nextWeek = yt("wwwwwwwwwww", "Love One Another", t0 + 9 * day)
        assertEquals(listOf("yt:wwwwwwwwwww"), plan(listOf(upload), listOf(nextWeek), t0 + 10 * day).add.map { it.guid })
    }

    @Test
    fun youTubeCopiesAreOnlyMergedOnEvidence() {
        val a = yt("aaaaaaaaaaa", "Communion Meditation", t0)
        val b = yt("bbbbbbbbbbb", "Communion Meditation", t0 + 14 * day)
        // Both on UULF: two uploads are two sermons.
        assertEquals(2, plan(emptyList(), listOf(b, a), t0 + 15 * day, setOf("aaaaaaaaaaa", "bbbbbbbbbbb")).add.size)
        // One already in the feed and older than UULF's listing reaches
        // (scrolled off its window, not missing): kept.
        val scrolled = plan(listOf(a), listOf(b), t0 + 15 * day, setOf("bbbbbbbbbbb"))
        assertEquals(listOf("yt:bbbbbbbbbbb"), scrolled.add.map { it.guid })
        assertTrue(scrolled.drop.isEmpty())
        // Two copies already in the feed, nothing known this refresh (304s): left alone.
        val quiet = plan(listOf(a, b), emptyList(), t0 + 15 * day)
        assertTrue(quiet.add.isEmpty() && quiet.drop.isEmpty())
        // Two newcomers, neither on UULF (a restarted stream): both listed.
        assertEquals(2, plan(emptyList(), listOf(b, a), t0 + 15 * day).add.size)
        // Different parts, or lengths far apart, are different sermons.
        val p2 = yt("ppppppppppp", "Communion Meditation, Part 2", t0 + day)
        assertTrue(plan(listOf(p2), listOf(a, b), t0 + 15 * day, setOf("aaaaaaaaaaa", "bbbbbbbbbbb")).drop.isEmpty())
        val long = yt("lllllllllll", "Communion Meditation", t0 + day, seconds = 5400)
        val short = yt("ttttttttttt", "Communion Meditation", t0 + 2 * day, seconds = 2400)
        val older = yt("ooooooooooo", "Walking in the Light", t0 - 30 * day)
        assertTrue(plan(listOf(long), listOf(short, older), t0 + 15 * day, setOf("ttttttttttt", "ooooooooooo")).drop.isEmpty())
    }

    @Test
    fun liveDedupeNeverTouchesBacklogIds() {
        // A backlog item not on UULF, matching a live long-form upload: never dropped.
        val backlogItem = yt("bbbbbbbbbbb", "Love One Another", t0)
        val upload = yt("rrrrrrrrrrr", "Love One Another", t0 + day)
        val older = yt("ooooooooooo", "Walking in the Light", t0 - 30 * day)
        val p = plan(listOf(backlogItem), listOf(upload, older), t0 + 2 * day,
            longFormIds = setOf("rrrrrrrrrrr", "ooooooooooo"), backlogIds = setOf("bbbbbbbbbbb"))
        assertTrue(p.drop.isEmpty())
        assertEquals(setOf("yt:rrrrrrrrrrr", "yt:ooooooooooo"), p.add.map { it.guid }.toSet())
        // ... nor does a backlog copy keep a live one out.
        val stream = yt("sssssssssss", "Love One Another", t0 - day)
        assertEquals(listOf("yt:sssssssssss"),
            plan(listOf(backlogItem), listOf(stream), t0 + 2 * day, backlogIds = setOf("bbbbbbbbbbb")).add.map { it.guid })
    }

    @Test
    fun fetchedStreamAndUploadEndToEnd() {
        // UULF lists the edited sermon (house title convention) and an older
        // one; UULV still lists the stream that was merged on Sunday.
        val http = client(seenList()) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(200, atomOf(
                    Triple("Rr1Rr1Rr1Rr", "1 John:  Love One Another", "2027-01-05T15:00:00+00:00"),
                    Triple("Oo1Oo1Oo1Oo", "1 John:  Walking in the Light", "2026-12-06T15:00:00+00:00"),
                ))
                liveFeed -> Reply(200, atomOf(Triple("Ss1Ss1Ss1Ss", "Love One Another", "2027-01-03T15:00:00+00:00")))
                else -> Reply(404)
            }
        }
        val r = fetch(http)
        val mapped = r.entries.map { YouTubeSermonMapper.fromFeedEntry("f", it) }
        val stream = mapped.single { it.guid == YtUri.guid("Ss1Ss1Ss1Ss") }
        val now = Instant.parse("2027-01-06T00:00:00Z").toEpochMilli()
        val p = YouTubeSupplementFetcher.planLive(listOf(stream), mapped, emptySet(), now,
            longFormIds = YouTubeSupplementFetcher.longFormIds(supplement, r))
        assertEquals(setOf(YtUri.guid("Ss1Ss1Ss1Ss")), p.drop)
        assertEquals(setOf(YtUri.guid("Rr1Rr1Rr1Rr"), YtUri.guid("Oo1Oo1Oo1Oo")), p.add.map { it.guid }.toSet())
    }

    // ---- Live feed fetch (in-process HTTP) --------------------------------

    private val supplement = YouTubeSupplement(
        channelId = "UCaaaaaaaaaaaaaaaaaaaaaa",
        feedPlaylistId = "UULFaaaaaaaaaaaaaaaaaaaaaa",
    )
    private val playlistFeed = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULFaaaaaaaaaaaaaaaaaaaaaa"
    private val liveFeed = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULVaaaaaaaaaaaaaaaaaaaaaa"
    private val channelFeed = "https://www.youtube.com/feeds/videos.xml?channel_id=UCaaaaaaaaaaaaaaaaaaaaaa"
    private val candidates get() = YouTubeSupplementFetcher.feedUrls(supplement)

    private fun atom(vararg ids: String, published: String = "2027-01-01T00:00:00+00:00", title: String = "T") =
        atomOf(*ids.map { Triple(it, "$title $it", published) }.toTypedArray())

    /** An Atom feed of (video id, title, published) entries. */
    private fun atomOf(vararg entries: Triple<String, String, String>) = buildString {
        append("<?xml version=\"1.0\"?><feed xmlns:yt=\"http://www.youtube.com/xml/schemas/2015\" ")
        append("xmlns:media=\"http://search.yahoo.com/mrss/\" xmlns=\"http://www.w3.org/2005/Atom\">")
        for ((id, title, published) in entries) {
            append("<entry><yt:videoId>$id</yt:videoId><title>$title</title>")
            append("<published>$published</published></entry>")
        }
        append("</feed>")
    }

    private data class Reply(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

    /** A client whose every call is answered by [respond]; [seen] records the
     *  requests (the playlist feeds are read in parallel, so it's synchronized). */
    private fun client(seen: MutableList<Request>, respond: (Request) -> Reply) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seen += req
            val r = respond(req)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(r.code).message("x")
                .apply { r.headers.forEach { (k, v) -> header(k, v) } }
                .body(r.body.toResponseBody()).build()
        }.build()

    private fun seenList(): MutableList<Request> = Collections.synchronizedList(ArrayList())
    private fun MutableList<Request>.urls() = synchronized(this) { map { it.url.toString() } }
    private fun MutableList<Request>.forUrl(url: String) = synchronized(this) { single { it.url.toString() == url } }

    private fun fetch(http: OkHttpClient, state: YouTubeSupplementFetcher.FeedState = YouTubeSupplementFetcher.FeedState(),
                      conditional: Boolean = true) =
        runBlocking { YouTubeSupplementFetcher.fetchLive(http, supplement, state, conditional) }

    @Test
    fun feedUrlsArePlaylistsThenChannel() {
        assertEquals(listOf(playlistFeed, liveFeed, channelFeed), YouTubeSupplementFetcher.feedUrls(supplement))
        assertEquals(listOf(playlistFeed, liveFeed), YouTubeSupplementFetcher.playlistFeedUrls(supplement))
        assertEquals(channelFeed, YouTubeSupplementFetcher.channelFeedUrl(supplement))
        // No playlist configured: the channel feed only.
        assertEquals(listOf(channelFeed), YouTubeSupplementFetcher.feedUrls(supplement.copy(feedPlaylistId = null)))
        // A hand-picked playlist gets no derived live sibling.
        assertEquals(
            listOf("https://www.youtube.com/feeds/videos.xml?playlist_id=PLxyz", channelFeed),
            YouTubeSupplementFetcher.feedUrls(supplement.copy(feedPlaylistId = "PLxyz")),
        )
        // Agape's real ids.
        assertEquals("UULVlfWJdQJpx_GqwkyuVgqH6g", YouTubeSupplementFetcher.livePlaylistId(
            YouTubeSupplement(channelId = "UClfWJdQJpx_GqwkyuVgqH6g", feedPlaylistId = "UULFlfWJdQJpx_GqwkyuVgqH6g")))
    }

    @Test
    fun longFormAndLivePlaylistsMergeByVideoId() {
        val seen = seenList()
        val http = client(seen) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(200, atom("Aa1Aa1Aa1Aa", "Bb2Bb2Bb2Bb"), mapOf("ETag" to "\"lf\""))
                liveFeed -> Reply(200, atom("Bb2Bb2Bb2Bb", "Cc3Cc3Cc3Cc"))
                else -> Reply(200, atom("Zz9Zz9Zz9Zz"))
            }
        }
        val r = fetch(http)
        assertEquals(listOf("Aa1Aa1Aa1Aa", "Bb2Bb2Bb2Bb", "Cc3Cc3Cc3Cc"), r.entries.map { it.videoId })
        // Both playlists alive: the channel feed is never asked.
        assertEquals(setOf(playlistFeed, liveFeed), seen.urls().toSet())
        assertEquals(2, seen.size)
    }

    @Test
    fun missingOrEmptyPlaylistsFallBackToChannel() {
        for (answer in listOf(Reply(404), Reply(200, atom()), Reply(410))) {
            val seen = seenList()
            val http = client(seen) { req ->
                if (req.url.toString() == channelFeed) Reply(200, atom("Qq1Qq1Qq1Qq"), mapOf("ETag" to "\"e1\""))
                else answer
            }
            val r = fetch(http)
            assertEquals(listOf("Qq1Qq1Qq1Qq"), r.entries.map { it.videoId })
            val urls = seen.urls()
            assertEquals(setOf(playlistFeed, liveFeed), urls.take(2).toSet())
            assertEquals(channelFeed, urls.last())
            assertEquals(3, urls.size)
        }
    }

    @Test
    fun missingOrEmptyPrimaryReadsTheChannelWhateverTheLivePlaylistSays() {
        // Re-review R1.1: Agape's UULV lists its 2020 service streams for
        // good, so "some playlist is alive" would keep the fallback off
        // forever. The primary (UULF) alone decides; every answer is merged
        // by video id, the preferred copy winning.
        for (primary in listOf(Reply(404), Reply(200, atom()), Reply(400), Reply(410))) {
            val seen = seenList()
            val http = client(seen) { req ->
                when (req.url.toString()) {
                    playlistFeed -> primary
                    liveFeed -> Reply(200, atom("Ll1Ll1Ll1Ll", title = "Live"))
                    else -> Reply(200, atom("Qq1Qq1Qq1Qq", "Ll1Ll1Ll1Ll", title = "Channel"))
                }
            }
            val r = fetch(http)
            assertEquals(listOf("Ll1Ll1Ll1Ll", "Qq1Qq1Qq1Qq"), r.entries.map { it.videoId })
            assertEquals("Live Ll1Ll1Ll1Ll", r.entries.first().title)   // UULV's copy, not the channel's
            assertEquals(setOf(playlistFeed, liveFeed), seen.urls().take(2).toSet())
            assertEquals(channelFeed, seen.urls().last())
            assertEquals(3, seen.size)
            assertTrue(r.failures.isEmpty())
        }
        // The channel missing too: the live listing alone, not an error.
        val r = fetch(client(seenList()) { req ->
            if (req.url.toString() == liveFeed) Reply(200, atom("Ll1Ll1Ll1Ll")) else Reply(404)
        })
        assertEquals(listOf("Ll1Ll1Ll1Ll"), r.entries.map { it.videoId })
    }

    @Test
    fun failingPrimaryNeverBringsInTheChannel() {
        // A 5xx on UULF is transient and logged as a failure: the live
        // playlist's answer is used and the channel isn't asked.
        val seen = seenList()
        val http = client(seen) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(503)
                liveFeed -> Reply(200, atom("Ll1Ll1Ll1Ll"))
                else -> Reply(200, atom("Qq1Qq1Qq1Qq"))
            }
        }
        val r = fetch(http)
        assertEquals(listOf("Ll1Ll1Ll1Ll"), r.entries.map { it.videoId })
        assertEquals(listOf(playlistFeed), r.failures.map { it.url })
        assertTrue(channelFeed !in seen.urls())
    }

    @Test
    fun channelFallbackReportsOtherFailuresWithoutFailing() {
        // UULF missing, UULV failing: the channel still stands in.
        val r = fetch(client(seenList()) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(404)
                liveFeed -> Reply(502)
                else -> Reply(200, atom("Qq1Qq1Qq1Qq"))
            }
        })
        assertEquals(listOf("Qq1Qq1Qq1Qq"), r.entries.map { it.videoId })
        assertEquals(listOf(liveFeed), r.failures.map { it.url })
        // The channel failing while UULV lists: a failure, not fatal.
        val r2 = fetch(client(seenList()) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(200, atom())
                liveFeed -> Reply(200, atom("Ll1Ll1Ll1Ll"))
                else -> Reply(503)
            }
        })
        assertEquals(listOf("Ll1Ll1Ll1Ll"), r2.entries.map { it.videoId })
        assertEquals(listOf(channelFeed), r2.failures.map { it.url })
        // No playlist alive: the channel's error propagates.
        try {
            fetch(client(seenList()) { req -> if (req.url.toString() == channelFeed) Reply(503) else Reply(404) })
            fail("expected the 503 to propagate")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("503"))
        }
    }

    @Test
    fun fallbackSteadyStateWritesNothing() {
        // UULF gone for good: UULV and the channel are saved once, then 304s
        // (and UULF's 404s) change nothing and write nothing.
        val http = client(seenList()) { req ->
            when {
                req.url.toString() == playlistFeed -> Reply(404)
                req.header("If-None-Match") != null -> Reply(304)
                req.url.toString() == liveFeed -> Reply(200, atom("Ll1Ll1Ll1Ll"), mapOf("ETag" to "\"lv\""))
                else -> Reply(200, atom("Qq1Qq1Qq1Qq"), mapOf("ETag" to "\"ch\""))
            }
        }
        val now = Instant.parse("2027-02-01T00:00:00Z").toEpochMilli()
        val first = YouTubeSupplementFetcher.nextState(YouTubeSupplementFetcher.FeedState(), fetch(http), candidates, now)
        assertEquals(setOf(liveFeed, channelFeed), first.state.feeds.keys)
        assertTrue(first.persist)
        val second = fetch(http, first.state)
        assertTrue(second.entries.isEmpty())
        val update = YouTubeSupplementFetcher.nextState(first.state, second, candidates, now)
        assertEquals(first.state, update.state)
        assertFalse(update.persist)
    }

    @Test
    fun primaryGapIsLoggedOncePerLapse() {
        fun check(a: YouTubeSupplementFetcher.Answer) = YouTubeSupplementFetcher.primaryCheck(
            supplement, result(playlistFeed to a, liveFeed to listing(entry("Ll1Ll1Ll1Ll"))))
        val missing = check(YouTubeSupplementFetcher.Answer.Missing(404))!!
        assertEquals(playlistFeed, missing.url)
        assertEquals("HTTP 404", missing.gap)
        val empty = check(listing())!!
        assertEquals("an empty listing", empty.gap)   // an empty 200 counts too
        val listed = check(listing(entry("Aa1Aa1Aa1Aa")))!!
        assertNull(listed.gap)
        assertNull(check(YouTubeSupplementFetcher.Answer.NotModified)!!.gap)
        // A failure (logged on its own) or no read: nothing learned.
        assertNull(check(YouTubeSupplementFetcher.Answer.Failed(IllegalStateException("HTTP 503"))))
        assertNull(YouTubeSupplementFetcher.primaryCheck(supplement, result(liveFeed to listing())))
        assertNull(YouTubeSupplementFetcher.primaryCheck(
            supplement.copy(feedPlaylistId = null), result(channelFeed to listing(entry("Qq1Qq1Qq1Qq")))))

        val gate = YouTubeSupplementFetcher.PrimaryLapses()
        assertTrue(gate.opens(missing))
        assertFalse(gate.opens(missing))   // every later refresh of the lapse: quiet
        assertFalse(gate.opens(empty))     // missing, then empty: the same lapse
        assertFalse(gate.opens(listed))    // listed again: the lapse closes
        assertTrue(gate.opens(empty))      // a new lapse is noted again
    }

    @Test
    fun longFormIdsComeOnlyFromThePrimaryListing() {
        assertEquals(
            setOf("Aa1Aa1Aa1Aa", "Bb2Bb2Bb2Bb"),
            YouTubeSupplementFetcher.longFormIds(supplement, result(
                playlistFeed to listing(entry("Aa1Aa1Aa1Aa"), entry("Bb2Bb2Bb2Bb")),
                liveFeed to listing(entry("Ll1Ll1Ll1Ll")),
            )),
        )
        // 304, missing: unknown; the live and channel listings never count.
        assertTrue(YouTubeSupplementFetcher.longFormIds(supplement, result(
            playlistFeed to YouTubeSupplementFetcher.Answer.NotModified,
            liveFeed to listing(entry("Ll1Ll1Ll1Ll")),
        )).isEmpty())
        assertTrue(YouTubeSupplementFetcher.longFormIds(supplement, result(
            playlistFeed to YouTubeSupplementFetcher.Answer.Missing(404),
            liveFeed to listing(entry("Ll1Ll1Ll1Ll")),
            channelFeed to listing(entry("Qq1Qq1Qq1Qq")),
        )).isEmpty())
    }

    @Test
    fun rememberedChannelFeedNoLongerSticks() {
        // The state the old fallback left behind after one transient miss on
        // the playlist: the channel feed remembered, with validators. The
        // playlists are still asked first; the channel's validators wait for
        // a refresh that actually needs the channel.
        val seen = seenList()
        val http = client(seen) { req ->
            when {
                req.header("If-None-Match") != null -> Reply(304)
                req.url.toString() == channelFeed -> Reply(200, atom("Ss1Ss1Ss1Ss"))
                else -> Reply(200, atom("Pp1Pp1Pp1Pp"))
            }
        }
        val state = YouTubeSupplementFetcher.FeedState(mapOf(
            channelFeed to YouTubeSupplementFetcher.Remembered(etag = "\"e1\"", entriesHash = "h"),
        ))
        val r = fetch(http, state)
        assertEquals(listOf("Pp1Pp1Pp1Pp"), r.entries.map { it.videoId })
        assertTrue(channelFeed !in seen.urls())
        seen.urls().forEach { u -> assertNull(seen.forUrl(u).header("If-None-Match")) }
    }

    @Test
    fun validatorsGoOnlyToTheUrlThatIssuedThem() {
        val seen = seenList()
        val http = client(seen) { req ->
            if (req.header("If-None-Match") == "\"lf\"") Reply(304) else Reply(200, atom("Qq1Qq1Qq1Qq"))
        }
        val state = YouTubeSupplementFetcher.FeedState(mapOf(
            playlistFeed to YouTubeSupplementFetcher.Remembered(
                etag = "\"lf\"", lastModified = "Sat, 12 Dec 2026 10:00:00 GMT", entriesHash = "h"),
        ))
        val r = fetch(http, state)
        assertEquals("\"lf\"", seen.forUrl(playlistFeed).header("If-None-Match"))
        assertEquals("Sat, 12 Dec 2026 10:00:00 GMT", seen.forUrl(playlistFeed).header("If-Modified-Since"))
        assertNull(seen.forUrl(liveFeed).header("If-None-Match"))
        assertTrue(r.reads.first { it.url == playlistFeed }.answer is YouTubeSupplementFetcher.Answer.NotModified)
        assertEquals(listOf("Qq1Qq1Qq1Qq"), r.entries.map { it.videoId })

        // Without the content the validators describe: plain GETs.
        val seen2 = seenList()
        fetch(client(seen2) { Reply(200, atom("Qq1Qq1Qq1Qq")) }, state, conditional = false)
        assertNull(seen2.forUrl(playlistFeed).header("If-None-Match"))
    }

    @Test
    fun bothPlaylistsUnchangedIsAllNotModified() {
        val seen = seenList()
        val http = client(seen) { req -> if (req.header("If-None-Match") != null) Reply(304) else Reply(500) }
        val state = YouTubeSupplementFetcher.FeedState(mapOf(
            playlistFeed to YouTubeSupplementFetcher.Remembered(etag = "\"a\"", entriesHash = "h1"),
            liveFeed to YouTubeSupplementFetcher.Remembered(etag = "\"b\"", entriesHash = "h2"),
        ))
        val r = fetch(http, state)
        assertTrue(r.entries.isEmpty())
        assertTrue(r.failures.isEmpty())
        assertEquals(2, seen.size)
        val update = YouTubeSupplementFetcher.nextState(state, r, candidates, nowMs = t0)
        assertEquals(state, update.state)
        assertFalse(update.persist)
    }

    @Test
    fun serverErrorsPropagate() {
        try {
            fetch(client(seenList()) { Reply(503) }, conditional = false)
            fail("expected the 503 to propagate")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("503"))
        }
        // One playlist failing, the other missing: not proof the playlists
        // are gone, so no channel fallback — the error propagates.
        val seen = seenList()
        try {
            fetch(client(seen) { req -> if (req.url.toString() == playlistFeed) Reply(503) else Reply(404) })
            fail("expected the 503 to propagate")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("503"))
        }
        assertTrue(channelFeed !in seen.urls())
        // Every candidate missing: reported, not an empty success.
        try {
            fetch(client(seenList()) { Reply(404) }, conditional = false)
            fail("expected FeedMissing")
        } catch (e: YouTubeSupplementFetcher.FeedMissing) {
            assertTrue(e.message!!.contains("404"))
        }
    }

    @Test
    fun onePlaylistFailingWhileTheOtherAnswersIsReportedNotFatal() {
        val http = client(seenList()) { req ->
            if (req.url.toString() == liveFeed) Reply(502) else Reply(200, atom("Aa1Aa1Aa1Aa"))
        }
        val r = fetch(http)
        assertEquals(listOf("Aa1Aa1Aa1Aa"), r.entries.map { it.videoId })
        assertEquals(listOf(liveFeed), r.failures.map { it.url })
    }

    // ---- State after a refresh --------------------------------------------

    private fun entry(id: String, title: String = "T $id", published: Long? = t0, description: String? = null) =
        YouTubeAtomParser.Entry(id, title, published, description, thumbnailUrl = "https://i1.ytimg.com/vi/$id/hqdefault.jpg")

    private fun listing(vararg e: YouTubeAtomParser.Entry, etag: String? = null, lastModified: String? = null) =
        YouTubeSupplementFetcher.Answer.Listing(e.toList(), etag, lastModified)

    private fun result(vararg reads: Pair<String, YouTubeSupplementFetcher.Answer>) =
        YouTubeSupplementFetcher.LiveResult(reads.map { YouTubeSupplementFetcher.FeedRead(it.first, it.second) })

    @Test
    fun aListingSavesItsValidatorsAndHash() {
        val e = entry("Aa1Aa1Aa1Aa")
        val update = YouTubeSupplementFetcher.nextState(
            YouTubeSupplementFetcher.FeedState(),
            result(playlistFeed to listing(e, etag = "\"e1\"", lastModified = "lm"), liveFeed to YouTubeSupplementFetcher.Answer.Missing(404)),
            candidates, nowMs = t0,
        )
        assertEquals(
            mapOf(playlistFeed to YouTubeSupplementFetcher.Remembered("\"e1\"", "lm", YouTubeSupplementFetcher.entriesHash(listOf(e)))),
            update.state.feeds,
        )
        assertTrue(update.persist)
    }

    @Test
    fun emptyMissingAndHeldBackListingsSaveNothing() {
        val prev = YouTubeSupplementFetcher.FeedState(mapOf(
            playlistFeed to YouTubeSupplementFetcher.Remembered(etag = "\"old\"", entriesHash = "h1"),
            liveFeed to YouTubeSupplementFetcher.Remembered(etag = "\"old2\"", entriesHash = "h2"),
            channelFeed to YouTubeSupplementFetcher.Remembered(etag = "\"old3\"", entriesHash = "h3"),
        ))
        val update = YouTubeSupplementFetcher.nextState(
            prev,
            result(
                // A premiere half an hour away: held back by planLive, so the
                // next refresh must get the whole feed again, not a 304.
                playlistFeed to listing(entry("Aa1Aa1Aa1Aa"), entry("Pp1Pp1Pp1Pp", published = t0 + 1_800_000),
                    etag = "\"new\""),
                liveFeed to listing(etag = "\"empty\""),
                channelFeed to YouTubeSupplementFetcher.Answer.Missing(404),
            ),
            candidates, nowMs = t0,
        )
        assertTrue(update.state.isEmpty)
        assertTrue(update.persist)
    }

    @Test
    fun notModifiedFailedAndUnaskedFeedsKeepTheirState() {
        val kept = YouTubeSupplementFetcher.Remembered(etag = "\"a\"", entriesHash = "h1")
        val channel = YouTubeSupplementFetcher.Remembered(etag = "\"c\"", entriesHash = "h3")
        val prev = YouTubeSupplementFetcher.FeedState(mapOf(
            playlistFeed to kept,
            liveFeed to kept,
            channelFeed to channel,
            // A feed URL from an older configuration: dropped.
            "https://www.youtube.com/feeds/videos.xml?playlist_id=UUold" to kept,
        ))
        val update = YouTubeSupplementFetcher.nextState(
            prev,
            result(
                playlistFeed to YouTubeSupplementFetcher.Answer.NotModified,
                liveFeed to YouTubeSupplementFetcher.Answer.Failed(IllegalStateException("HTTP 502")),
            ),
            candidates, nowMs = t0,
        )
        assertEquals(mapOf(playlistFeed to kept, liveFeed to kept, channelFeed to channel), update.state.feeds)
        assertTrue(update.persist)   // the stale URL left
    }

    @Test
    fun sameListingWithNewValidatorsStaysInMemory() {
        val e = listOf(entry("Aa1Aa1Aa1Aa", description = "d"), entry("Bb2Bb2Bb2Bb"))
        val hash = YouTubeSupplementFetcher.entriesHash(e)
        val prev = YouTubeSupplementFetcher.FeedState(mapOf(
            playlistFeed to YouTubeSupplementFetcher.Remembered(etag = "\"v1\"", entriesHash = hash),
        ))
        // YouTube re-stamped the feed (view counts moved); entries are the same.
        val restamped = YouTubeSupplementFetcher.nextState(
            prev, result(playlistFeed to listing(*e.reversed().toTypedArray(), etag = "\"v2\"")), candidates, nowMs = t0)
        assertEquals("\"v2\"", restamped.state.feeds[playlistFeed]?.etag)
        assertFalse(restamped.persist)
        // No validators at all, same entries: nothing changes, nothing to write.
        val bare = YouTubeSupplementFetcher.FeedState(mapOf(playlistFeed to YouTubeSupplementFetcher.Remembered(entriesHash = hash)))
        val again = YouTubeSupplementFetcher.nextState(bare, result(playlistFeed to listing(*e.toTypedArray())), candidates, nowMs = t0)
        assertEquals(bare, again.state)
        assertFalse(again.persist)
        // A changed entry is a real change.
        val changed = YouTubeSupplementFetcher.nextState(
            prev, result(playlistFeed to listing(entry("Aa1Aa1Aa1Aa", description = "d2"), e[1], etag = "\"v2\"")),
            candidates, nowMs = t0)
        assertTrue(changed.persist)
        // A feed that had no hash yet (first refresh) is written.
        val first = YouTubeSupplementFetcher.nextState(
            YouTubeSupplementFetcher.FeedState(mapOf(playlistFeed to YouTubeSupplementFetcher.Remembered(etag = "\"v1\""))),
            result(playlistFeed to listing(*e.toTypedArray(), etag = "\"v2\"")), candidates, nowMs = t0)
        assertTrue(first.persist)
    }

    @Test
    fun entriesHashCoversWhatTheMapperReads() {
        val a = entry("Aa1Aa1Aa1Aa", title = "Love One Another", description = "is based on 1 Peter 1")
        val base = YouTubeSupplementFetcher.entriesHash(listOf(a))
        // Thumbnail host rotation is not a change.
        assertEquals(base, YouTubeSupplementFetcher.entriesHash(listOf(a.copy(thumbnailUrl = "https://i4.ytimg.com/x.jpg"))))
        assertTrue(base != YouTubeSupplementFetcher.entriesHash(listOf(a.copy(title = "Love One Another!"))))
        assertTrue(base != YouTubeSupplementFetcher.entriesHash(listOf(a.copy(description = "is based on 1 Peter 2"))))
        assertTrue(base != YouTubeSupplementFetcher.entriesHash(listOf(a.copy(publishedMillis = t0 + 1))))
        assertTrue(base != YouTubeSupplementFetcher.entriesHash(listOf(a, entry("Bb2Bb2Bb2Bb"))))
        // Field boundaries are kept: moving text between fields changes it.
        assertTrue(
            YouTubeSupplementFetcher.entriesHash(listOf(entry("Aa1Aa1Aa1Aa", title = "ab", description = "c"))) !=
                YouTubeSupplementFetcher.entriesHash(listOf(entry("Aa1Aa1Aa1Aa", title = "a", description = "bc"))),
        )
    }

    @Test
    fun fetchedListingFeedsStraightIntoNextState() {
        // End to end: a first refresh saves both playlists; the same bytes
        // with a new ETag the next time stay in memory.
        val etag = java.util.concurrent.atomic.AtomicInteger(1)
        val http = client(seenList()) { req ->
            when (req.url.toString()) {
                playlistFeed -> Reply(200, atom("Aa1Aa1Aa1Aa"), mapOf("ETag" to "\"v${etag.get()}\""))
                liveFeed -> Reply(200, atom("Ll1Ll1Ll1Ll"))
                else -> Reply(404)
            }
        }
        val now = Instant.parse("2027-02-01T00:00:00Z").toEpochMilli()
        val first = YouTubeSupplementFetcher.nextState(YouTubeSupplementFetcher.FeedState(), fetch(http), candidates, now)
        assertEquals(setOf(playlistFeed, liveFeed), first.state.feeds.keys)
        assertTrue(first.persist)
        etag.set(2)
        val second = YouTubeSupplementFetcher.nextState(first.state, fetch(http, first.state), candidates, now)
        assertEquals("\"v2\"", second.state.feeds[playlistFeed]?.etag)
        assertFalse(second.persist)
        // Published in the feed's future relative to a clock running behind:
        // nothing saved for either feed.
        val behind = Instant.parse("2026-12-01T00:00:00Z").toEpochMilli()
        val third = YouTubeSupplementFetcher.nextState(second.state, fetch(http, second.state), candidates, behind)
        assertTrue(third.state.isEmpty)
    }
}
