package com.lofipod.app.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/**
 * [YouTubeSermonMapper]: title prefix stripping, scripture from the
 * description, identity fields, and the bundled Agape backlog asset as a
 * whole. Feed entries are synthetic; the asset test reads the real
 * generated file (pure JSON, real org.json on the test classpath).
 */
class YouTubeSermonMapperTest {

    private val feedUrl = "https://www.agapebc.org/sermons?format=rss"

    private fun entry(
        id: String = "Abc_DEF-123",
        title: String,
        description: String? = null,
        published: Long? = 1_800_000_000_000L,
    ) = YouTubeAtomParser.Entry(id, title, published, description, "https://i3.ytimg.com/vi/$id/hqdefault.jpg")

    @Test
    fun feedEntryMapsToYouTubeEpisode() {
        val desc = "\"The Book of Ruth:  The Kinsman\" is based on Ruth 3.1-18.\n\n" +
            "4th in the series on The Book of Ruth\n\nA church footer line."
        val e = YouTubeSermonMapper.fromFeedEntry(feedUrl, entry(title = "The Book of Ruth:  The Kinsman", description = desc))
        assertEquals("yt:Abc_DEF-123", e.guid)
        assertEquals("lofipod-yt://video/Abc_DEF-123", e.audioUrl)
        assertEquals("audio/mp4", e.audioMimeType)
        assertEquals("https://i.ytimg.com/vi/Abc_DEF-123/hqdefault.jpg", e.episodeArtworkUrl)
        assertEquals(feedUrl, e.feedUrl)
        assertEquals("The Kinsman", e.title)
        assertEquals("Ruth 3:1-18", e.byline)
        assertNull(e.speaker)                         // YouTube never names the preacher
        assertNull(e.durationSeconds)                 // the feed has no length
        assertNull(e.audioByteSize)
        assertNull(e.firstSeenMillis)
        assertEquals(1_800_000_000_000L, e.pubDateMillis)
        assertEquals(
            "Ruth 3:1-18\n4th in the series on The Book of Ruth\n${YouTubeSermonMapper.SOURCE_LINE}",
            e.description,
        )
    }

    @Test
    fun titlePrefixRules() {
        // House convention: colon + two spaces; a later colon stays.
        assertEquals("The Believer: A Living Paradox" to "1 Peter",
            YouTubeSermonMapper.splitTitle("1 Peter:  The Believer: A Living Paradox", null))
        assertEquals("David Saves Saul... Again" to "The Life of David",
            YouTubeSermonMapper.splitTitle("The Life of David:  David Saves Saul... Again", null))
        // Single space: stripped only for the known series.
        assertEquals("Gideon" to "Judges", YouTubeSermonMapper.splitTitle("Judges: Gideon", "Judges"))
        assertEquals("Romans 8: No Condemnation" to null,
            YouTubeSermonMapper.splitTitle("Romans 8: No Condemnation", null))
        // A person's label is not a series.
        assertEquals("Guest Speaker: Sean Haney" to null,
            YouTubeSermonMapper.splitTitle("Guest Speaker:  Sean Haney", null))
        // No prefix; whitespace tidied.
        assertEquals("Visitors of the Newborn King" to null,
            YouTubeSermonMapper.splitTitle("  Visitors  of the Newborn King ", null))
        // Nothing after the prefix: keep the whole title.
        assertEquals("Judges:" to null, YouTubeSermonMapper.splitTitle("Judges:", "Judges"))
    }

    @Test
    fun scriptureFromDescription() {
        fun s(d: String) = YouTubeSermonMapper.scriptureFromDescription(d)
        assertEquals("1 Samuel 18:17-30", s("\"The Life of David:  Saul Seeks\" is based on 1 Samuel 18.17-30.\n\nfooter"))
        assertEquals("1 Samuel 26", s("\"X\" is based on 1 Samuel 26."))            // chapter only
        assertEquals("1 Peter 1:7", s("\"X\" is based on 1 Peter 1.7."))
        assertEquals("Judges", s("\"Judges: Gideon\" is based on Judges."))         // whole book
        assertNull(s("\"Visitors\" is based on the Gospels."))
        assertNull(s("Ministry update from our missionaries"))
        // The quoted title may contain the phrase itself.
        assertEquals("Mark 4:1-9", s("\"What it is based on\" is based on Mark 4.1-9."))
        // Already-normalized text is left alone.
        assertEquals("1 Samuel 25:14-38", YouTubeSermonMapper.normalizeScripture("1 Samuel 25:14-38"))
        assertNull(YouTubeSermonMapper.normalizeScripture("  "))
    }

    @Test
    fun seriesLineAndOrdinals() {
        assertEquals("The Life of David" to 26,
            YouTubeSermonMapper.seriesFromDescription("x\n\n26th in the series on The Life of David\n\nfooter"))
        assertNull(YouTubeSermonMapper.seriesFromDescription("no series here"))
        assertEquals(listOf("1st", "2nd", "3rd", "4th", "11th", "12th", "13th", "21st", "22nd", "101st", "111th"),
            listOf(1, 2, 3, 4, 11, 12, 13, 21, 22, 101, 111).map(YouTubeSermonMapper::ordinal))
    }

    @Test
    fun descriptionWithoutScriptureOrSeries() {
        val e = YouTubeSermonMapper.fromFeedEntry(feedUrl, entry(title = "A Thanksgiving Message", description = null))
        assertEquals("A Thanksgiving Message", e.title)
        assertNull(e.byline)
        assertEquals(YouTubeSermonMapper.SOURCE_LINE, e.description)
    }

    @Test
    fun backlogItemMapping() {
        val json = """{"items":[
            {"id":"Abc_DEF-123","title":"The Life of David:  Saul Seeks to Trap David",
             "publishDate":"2026-03-09T15:33:14Z","lengthSeconds":2463,
             "scripture":"1 Samuel 18:17-30","series":"The Life of David","seriesIndex":10},
            {"id":"Ghi_JKL-456","title":"Judges: Gideon","publishDate":"2024-02-28T03:16:15Z",
             "lengthSeconds":2135,"scripture":"Judges","series":"Judges","seriesIndex":null},
            {"id":"bad","title":"skipped"},
            {"id":"Mno_PQR-789","title":"Visitors of the Newborn King","publishDate":null,
             "lengthSeconds":0,"scripture":null,"series":null,"seriesIndex":null}
        ]}"""
        val items = YouTubeSermonMapper.parseBacklog(json)
        assertEquals(listOf("Abc_DEF-123", "Ghi_JKL-456", "Mno_PQR-789"), items.map { it.videoId })
        val (david, gideon, visitors) = items.map { YouTubeSermonMapper.fromBacklog(feedUrl, it) }

        assertEquals("Saul Seeks to Trap David", david.title)
        assertEquals(2463L, david.durationSeconds)
        assertEquals(Instant.parse("2026-03-09T15:33:14Z").toEpochMilli(), david.pubDateMillis)
        assertEquals("1 Samuel 18:17-30", david.byline)
        assertEquals("1 Samuel 18:17-30\n10th in the series on The Life of David\n${YouTubeSermonMapper.SOURCE_LINE}",
            david.description)

        assertEquals("Gideon", gideon.title)
        // Series == passage: no redundant series line.
        assertEquals("Judges\n${YouTubeSermonMapper.SOURCE_LINE}", gideon.description)

        assertEquals("Visitors of the Newborn King", visitors.title)
        assertNull(visitors.durationSeconds)       // 0 = unknown
        assertNull(visitors.pubDateMillis)
        assertNull(visitors.byline)
        listOf(david, gideon, visitors).forEach { assertNull(it.speaker) }
    }

    /** The generated asset the app ships (tools/build-agape-youtube.py). */
    @Test
    fun bundledAgapeBacklog() {
        val file = File("src/main/assets/youtube/agape-youtube.json")
        assertTrue("run from the app module: ${file.absolutePath}", file.isFile)
        val items = YouTubeSermonMapper.parseBacklog(file.readText())
        assertEquals(41, items.size)
        assertEquals(41, items.map { it.videoId }.toSet().size)
        val eps = items.map { YouTubeSermonMapper.fromBacklog(feedUrl, it) }
        // The one sermon whose archive post names the preacher (its post has
        // no audio; the Gospel of John pack shares the same guid).
        val temple = eps.single { it.guid == "yt:2mmt7aMXqOg" }
        assertEquals("Mike Morrison", temple.speaker)
        assertEquals("Mike Morrison · John 2:13-25", temple.byline)
        assertEquals(Instant.parse("2021-04-11T20:00:00Z").toEpochMilli(), temple.pubDateMillis)
        assertTrue(temple.description!!.startsWith("Mike Morrison\nJohn 2:13-25\n13th in the series on The Life of Christ"))
        eps.filter { it !== temple }.forEach { e ->
            assertNull(e.speaker)
        }
        // Each numbered series walks in sermon order by date (the March 2026
        // batch's upload times are handed out in seriesIndex order).
        items.filter { it.series != null && it.seriesIndex != null }.groupBy { it.series }.forEach { (series, group) ->
            val byIndex = group.sortedBy { it.seriesIndex }.map { it.publishedMillis!! }
            assertEquals("$series out of order", byIndex.sorted(), byIndex)
        }
        eps.forEach { e ->
            assertNotNull(e.pubDateMillis)
            assertNotNull(e.durationSeconds)
            assertFalse("prefix left in ${e.title}", e.title.contains(":  "))
            assertTrue(e.guid.startsWith("yt:"))
        }
        // Both near-duplicate pairs kept (they may be two parts).
        assertEquals(2, eps.count { it.title == "Abigail Saves the Fool" })
        assertTrue(eps.any { it.title == "The Cost of David's Lie" })
        assertTrue(eps.any { it.title == "The Cost of David's Lies" })
        // Gideon once, as the dated upload; the non-sermons never.
        assertEquals(listOf("yt:NBe8AHlNxYo"), eps.filter { it.title == "Gideon" }.map { it.guid })
        val ids = items.map { it.videoId }.toSet()
        assertFalse("uJaxJWtYixE" in ids)
        assertFalse("6cBcEl8maNg" in ids)
        assertFalse("9M-Spwz_TJo" in ids)
        // Every 1 Peter / Life of David sermon carries its passage (for the canon browser).
        eps.filter { it.title != "Visitors of the Newborn King" }.forEach { assertNotNull(it.title, it.byline) }
        assertEquals("1 Peter 1:22-25", eps.first { it.guid == "yt:CgXZF6NiNDY" }.byline)
    }
}
