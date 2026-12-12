package com.lofipod.app.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * [YouTubeAtomParser] on a synthetic feed shaped like YouTube's
 * `feeds/videos.xml` (namespaces, entity-escaped quotes, multi-line
 * descriptions). Content is invented.
 */
class YouTubeAtomParserTest {

    private fun entry(
        id: String?,
        title: String,
        published: String? = "2027-01-10T15:00:00+00:00",
        description: String? = null,
        idTag: String? = null,
        link: String = "https://www.youtube.com/watch?v=$id",
    ) = buildString {
        append(" <entry>\n")
        append("  <id>${idTag ?: "yt:video:$id"}</id>\n")
        if (id != null) append("  <yt:videoId>$id</yt:videoId>\n")
        append("  <yt:channelId>UCaaaaaaaaaaaaaaaaaaaaaa</yt:channelId>\n")
        append("  <title>$title</title>\n")
        append("  <link rel=\"alternate\" href=\"$link\"/>\n")
        if (published != null) append("  <published>$published</published>\n")
        append("  <updated>2027-02-01T00:00:00+00:00</updated>\n")
        append("  <media:group>\n")
        append("   <media:title>$title</media:title>\n")
        append("   <media:thumbnail url=\"https://i2.ytimg.com/vi/$id/hqdefault.jpg\" width=\"480\" height=\"360\"/>\n")
        if (description != null) append("   <media:description>$description</media:description>\n")
        append("  </media:group>\n")
        append(" </entry>\n")
    }

    private fun feed(vararg entries: String) = """<?xml version="1.0" encoding="UTF-8"?>
<feed xmlns:yt="http://www.youtube.com/xml/schemas/2015" xmlns:media="http://search.yahoo.com/mrss/" xmlns="http://www.w3.org/2005/Atom">
 <link rel="self" href="http://www.youtube.com/feeds/videos.xml?playlist_id=UULFaaaaaaaaaaaaaaaaaaaaaa"/>
 <id>yt:playlist:UULFaaaaaaaaaaaaaaaaaaaaaa</id>
 <title>Uploads from Test Church</title>
 <author><name>Test Church</name></author>
 <published>2016-01-02T04:15:06+00:00</published>
${entries.joinToString("")}</feed>"""

    @Test
    fun parsesEntryFields() {
        val desc = "&quot;The Book of Ruth:  The Kinsman&quot; is based on Ruth 3.1-18.\n\n" +
            "4th in the series on The Book of Ruth\n\nA church footer line.\nhttps://example.org/"
        val list = YouTubeAtomParser.parse(feed(entry("Abc_DEF-123", "The Book of Ruth:  The Kinsman", description = desc)))
        assertEquals(1, list.size)
        val e = list[0]
        assertEquals("Abc_DEF-123", e.videoId)
        assertEquals("The Book of Ruth:  The Kinsman", e.title)   // double space kept for the mapper
        assertEquals(Instant.parse("2027-01-10T15:00:00Z").toEpochMilli(), e.publishedMillis)
        assertEquals("https://i2.ytimg.com/vi/Abc_DEF-123/hqdefault.jpg", e.thumbnailUrl)
        // Entities decoded, line breaks kept.
        val lines = e.description!!.lines()
        assertEquals("\"The Book of Ruth:  The Kinsman\" is based on Ruth 3.1-18.", lines[0])
        assertEquals("4th in the series on The Book of Ruth", lines[2])
        // End to end through the mapper: the double space survives parsing,
        // so the series prefix is recognized.
        val ep = YouTubeSermonMapper.fromFeedEntry("f", e)
        assertEquals("The Kinsman", ep.title)
        assertEquals("Ruth 3:1-18", ep.byline)
    }

    @Test
    fun skipsEntriesWithoutValidIdAndFallsBackToAtomId() {
        val xml = feed(
            entry("short", "Bad id"),
            entry(null, "Id only in atom:id", idTag = "yt:video:Zz9_zz9_Zz9"),
            entry("Qq1Qq1Qq1Qq", "Good", published = "not a date"),
        )
        val list = YouTubeAtomParser.parse(xml)
        assertEquals(listOf("Zz9_zz9_Zz9", "Qq1Qq1Qq1Qq"), list.map { it.videoId })
        assertNull(list[1].publishedMillis)                // unparsable date -> null, entry kept
        assertNull(list[1].description)
    }

    @Test
    fun shortsAreDropped() {
        // The channel feed (the fallback) lists Shorts with a /shorts/ link.
        val xml = feed(
            entry("Aa1Aa1Aa1Aa", "Sunday Sermon"),
            entry("Ss1Ss1Ss1Ss", "Clip", link = "https://www.youtube.com/shorts/Ss1Ss1Ss1Ss"),
            entry("Bb2Bb2Bb2Bb", "Midweek Study"),
        )
        assertEquals(listOf("Aa1Aa1Aa1Aa", "Bb2Bb2Bb2Bb"), YouTubeAtomParser.parse(xml).map { it.videoId })
    }

    @Test
    fun offsetDatesAreInstants() {
        val pacific = YouTubeAtomParser.parseInstant("2026-03-03T08:30:45-08:00")
        assertEquals(Instant.parse("2026-03-03T16:30:45Z").toEpochMilli(), pacific)
        assertEquals(Instant.parse("2026-03-03T16:30:45Z").toEpochMilli(),
            YouTubeAtomParser.parseInstant("2026-03-03T16:30:45Z"))
    }

    @Test
    fun nonFeedContentYieldsNothing() {
        assertTrue(YouTubeAtomParser.parse("<html><body>Before you continue</body></html>").isEmpty())
        assertTrue(YouTubeAtomParser.parse("").isEmpty())
        assertTrue(YouTubeAtomParser.parse(feed()).isEmpty())
    }
}
