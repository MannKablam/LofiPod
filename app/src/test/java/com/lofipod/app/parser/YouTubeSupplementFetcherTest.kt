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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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
            feedUrl = "https://www.youtube.com/feeds/videos.xml?channel_id=UCx",
            etag = "\"abc-123\"",
            lastModified = "Sat, 12 Dec 2026 10:00:00 GMT",
        )
        val s = YouTubeSupplementFetcher.encodeState(walk, yt)
        // Both halves come back, each through its own decoder.
        assertEquals(walk, SquarespaceBlogFetcher.WalkState.decode(s))
        assertEquals(yt, YouTubeSupplementFetcher.decodeState(s))
        // Only some YouTube fields known.
        val partial = YouTubeSupplementFetcher.FeedState(feedUrl = "u")
        assertEquals(partial, YouTubeSupplementFetcher.decodeState(
            YouTubeSupplementFetcher.encodeState(SquarespaceBlogFetcher.WalkState(), partial)))
    }

    @Test
    fun brokenOrAbsentStateIsEmpty() {
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(null))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState(""))
        assertEquals(YouTubeSupplementFetcher.FeedState(), YouTubeSupplementFetcher.decodeState("not json"))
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

    // ---- Live feed fetch (in-process HTTP) --------------------------------

    private val supplement = YouTubeSupplement(
        channelId = "UCaaaaaaaaaaaaaaaaaaaaaa",
        feedPlaylistId = "UULFaaaaaaaaaaaaaaaaaaaaaa",
    )
    private val playlistFeed = "https://www.youtube.com/feeds/videos.xml?playlist_id=UULFaaaaaaaaaaaaaaaaaaaaaa"
    private val channelFeed = "https://www.youtube.com/feeds/videos.xml?channel_id=UCaaaaaaaaaaaaaaaaaaaaaa"

    private fun atom(vararg ids: String) = buildString {
        append("<?xml version=\"1.0\"?><feed xmlns:yt=\"http://www.youtube.com/xml/schemas/2015\" ")
        append("xmlns:media=\"http://search.yahoo.com/mrss/\" xmlns=\"http://www.w3.org/2005/Atom\">")
        for (id in ids) {
            append("<entry><yt:videoId>$id</yt:videoId><title>T $id</title>")
            append("<published>2027-01-01T00:00:00+00:00</published></entry>")
        }
        append("</feed>")
    }

    /** A client whose every call is answered by [respond] (url -> code, body, headers). */
    private fun client(seen: MutableList<Request>, respond: (Request) -> Triple<Int, String, Map<String, String>>) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            seen += req
            val (code, body, headers) = respond(req)
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(code).message("x")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .body(body.toResponseBody()).build()
        }.build()

    @Test
    fun feedUrlsPreferThePlaylist() {
        assertEquals(listOf(playlistFeed, channelFeed), YouTubeSupplementFetcher.feedUrls(supplement))
        assertEquals(listOf(channelFeed), YouTubeSupplementFetcher.feedUrls(supplement.copy(feedPlaylistId = null)))
    }

    @Test
    fun missingOrEmptyPlaylistFallsBackToChannel() = runBlocking {
        for (playlistAnswer in listOf(404 to "", 200 to atom())) {
            val seen = ArrayList<Request>()
            val http = client(seen) { req ->
                if (req.url.toString() == playlistFeed) Triple(playlistAnswer.first, playlistAnswer.second, emptyMap())
                else Triple(200, atom("Qq1Qq1Qq1Qq"), mapOf("ETag" to "\"e1\""))
            }
            val r = YouTubeSupplementFetcher.fetchLive(http, supplement, YouTubeSupplementFetcher.FeedState(), conditional = true)
            r as YouTubeSupplementFetcher.LiveResult.Entries
            assertEquals(channelFeed, r.feedUrl)
            assertEquals(listOf("Qq1Qq1Qq1Qq"), r.entries.map { it.videoId })
            assertEquals("\"e1\"", r.etag)
            assertEquals(listOf(playlistFeed, channelFeed), seen.map { it.url.toString() })
        }
    }

    @Test
    fun rememberedFeedIsAskedFirstAndConditionally() = runBlocking {
        val seen = ArrayList<Request>()
        val http = client(seen) { req ->
            if (req.header("If-None-Match") == "\"e1\"") Triple(304, "", emptyMap()) else Triple(200, atom("Qq1Qq1Qq1Qq"), emptyMap())
        }
        val state = YouTubeSupplementFetcher.FeedState(feedUrl = channelFeed, etag = "\"e1\"", lastModified = "Sat, 12 Dec 2026 10:00:00 GMT")
        val r = YouTubeSupplementFetcher.fetchLive(http, supplement, state, conditional = true)
        assertTrue(r is YouTubeSupplementFetcher.LiveResult.NotModified)
        assertEquals(listOf(channelFeed), seen.map { it.url.toString() })
        assertEquals("Sat, 12 Dec 2026 10:00:00 GMT", seen[0].header("If-Modified-Since"))

        // Without the content the validators describe: a plain GET.
        seen.clear()
        val r2 = YouTubeSupplementFetcher.fetchLive(http, supplement, state, conditional = false)
        assertTrue(r2 is YouTubeSupplementFetcher.LiveResult.Entries)
        assertNull(seen[0].header("If-None-Match"))
    }

    @Test
    fun validatorsGoOnlyToTheUrlThatIssuedThem() = runBlocking {
        val seen = ArrayList<Request>()
        val http = client(seen) { req ->
            if (req.url.toString() == channelFeed) Triple(404, "", emptyMap()) else Triple(200, atom("Qq1Qq1Qq1Qq"), emptyMap())
        }
        val state = YouTubeSupplementFetcher.FeedState(feedUrl = channelFeed, etag = "\"e1\"")
        YouTubeSupplementFetcher.fetchLive(http, supplement, state, conditional = true)
        assertEquals(listOf(channelFeed, playlistFeed), seen.map { it.url.toString() })
        assertEquals("\"e1\"", seen[0].header("If-None-Match"))
        assertNull(seen[1].header("If-None-Match"))
    }

    @Test
    fun serverErrorsPropagate() = runBlocking {
        val http = client(ArrayList()) { Triple(503, "", emptyMap()) }
        try {
            YouTubeSupplementFetcher.fetchLive(http, supplement, YouTubeSupplementFetcher.FeedState(), conditional = false)
            fail("expected the 503 to propagate")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("503"))
        }
        // Every candidate missing: reported, not an empty success.
        val http404 = client(ArrayList()) { Triple(404, "", emptyMap()) }
        try {
            YouTubeSupplementFetcher.fetchLive(http404, supplement, YouTubeSupplementFetcher.FeedState(), conditional = false)
            fail("expected FeedMissing")
        } catch (e: YouTubeSupplementFetcher.FeedMissing) {
            assertTrue(e.message!!.contains("404"))
        }
    }
}
