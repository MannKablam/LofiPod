package com.lofipod.app.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/**
 * Pure mapping rules of [SquarespaceBlogFetcher] on synthetic posts shaped
 * like the Agape archive's (house paragraph pattern + `sqs-audio-embed`
 * blocks). The JSON page layer (org.json) isn't exercised here — on the
 * local JVM org.json is AGP's throwing stub; it was verified separately
 * against the full saved 20-page archive (394 episodes, guids identical to
 * the collection's RSS `<guid>`s).
 */
class SquarespaceBlogFetcherTest {

    private val feedUrl = "https://www.agapebc.org/sermons?format=rss"
    private val zone = ZoneId.of("America/New_York")

    private fun local(ms: Long?): String =
        Instant.ofEpochMilli(ms!!).atZone(zone).toLocalDateTime().toString()

    private fun p(text: String) = """<p class="" style="white-space:pre-wrap;">$text</p>"""

    private fun audio(url: String, author: String, title: String, lengthMs: Long) = """
        <div class="sqs-audio-embed"
          data-design-style="minimal" data-show-download="true" data-url=""
          data-asset-url="$url" data-title="$title" data-author="$author"
          data-length-in-milli-seconds="$lengthMs">
          <div class="sqs-widget"><div class="title">$title</div><div class="artistName">$author</div></div>
        </div>
    """.trimIndent()

    private fun item(id: String, title: String, body: String, fullUrl: String? = null, publishOn: Long? = null) =
        SquarespaceBlogFetcher.Item(
            id = id,
            websiteId = "W",
            collectionId = "C",
            title = title,
            fullUrl = fullUrl,
            publishOn = publishOn,
            updatedOn = 1L,
            bodyHtml = body,
        )

    @Test
    fun singleBlockSermon() {
        val body = p("Mike Morrison") + p("November 3, 2024") + p("Nehemiah 4:7-23") +
            p("8th in the series on Nehemiah") +
            audio("https://static1.squarespace.com/static/x/t/y/1/20241103pm.mp3", "Mike Morrison", "Nehemiah", 2_316_400)
        val eps = SquarespaceBlogFetcher.episodesFor(feedUrl, item("abc", "Nehemiah:  Opposition", body))
        assertEquals(1, eps.size)
        val e = eps[0]
        assertEquals("W:C:abc", e.guid)
        assertEquals("Nehemiah: Opposition", e.title)          // whitespace collapsed
        assertEquals("Mike Morrison", e.speaker)
        assertEquals("Mike Morrison · Nehemiah 4:7-23", e.byline)
        assertEquals("Mike Morrison\nNehemiah 4:7-23\n8th in the series on Nehemiah", e.description)
        assertEquals("2024-11-03T16:00", local(e.pubDateMillis))  // pm = evening service
        assertEquals(2316L, e.durationSeconds)                    // rounded
        assertEquals(feedUrl, e.feedUrl)
        assertEquals("audio/mpeg", e.audioMimeType)
    }

    @Test
    fun twoBlocksGetOwnSpeakersGuidsAndOrder() {
        val body = p("Mike Morrison") + p("Tim Rivers") + p("April 7, 2024") +
            audio("https://cdn/20240407-1am.mp3", "Tim Rivers", "The Charge to the Elder", 1_637_000) +
            audio("https://cdn/20240407-2am.mp3", "Mike Morrison", "The Charge to the Church", 1_215_000)
        val eps = SquarespaceBlogFetcher.episodesFor(feedUrl, item("ord", "Ordination", body))
        assertEquals(listOf("W:C:ord", "W:C:ord#2"), eps.map { it.guid })
        assertEquals(listOf("Tim Rivers", "Mike Morrison"), eps.map { it.speaker })
        assertEquals("Ordination: The Charge to the Elder", eps[0].title)
        assertEquals("2024-04-07T10:30", local(eps[0].pubDateMillis))
        assertEquals("2024-04-07T10:31", local(eps[1].pubDateMillis))  // parts stay in preached order
    }

    @Test
    fun speakerTypoAndEmptyAuthorFallbacks() {
        val typo = p("Mike Morrion") + p("October 18, 2020") + p("Ecclesiastes 7:15-18") +
            audio("https://cdn/20201018am.mp3", "Mike Morrison", "t", 2_567_000)
        assertEquals("Mike Morrison", SquarespaceBlogFetcher.episodesFor(feedUrl, item("a", "t", typo))[0].speaker)

        val noAuthor = p("Mike Morrison") + p("September 22, 2024") + p("Mark 9:42-50") +
            audio("https://cdn/20240922am.mp3", "", "t", 3_243_000)
        val e = SquarespaceBlogFetcher.episodesFor(feedUrl, item("b", "t", noAuthor, fullUrl = "/sermons/2024/10/9/x"))[0]
        assertEquals("Mike Morrison", e.speaker)
        // The file name's date beats the post URL's (posting) date.
        assertEquals("2024-09-22T10:30", local(e.pubDateMillis))

        val guest = p("Jake Rivers") + p("August 9, 2020") + p("Genesis 4:1-16") +
            audio("https://cdn/20200809am.mp3", "Jake Rivers", "t", 1_000_000)
        assertEquals("Jake Rivers · Genesis 4:1-16",
            SquarespaceBlogFetcher.episodesFor(feedUrl, item("c", "t", guest))[0].byline)
    }

    @Test
    fun textOnlyPostHasNoEpisodes() {
        val body = p("Mike Morrison") + p("April 11, 2021") + p("Jude 8-10")
        assertTrue(SquarespaceBlogFetcher.episodesFor(feedUrl, item("x", "t", body)).isEmpty())
    }

    @Test
    fun paragraphLayout() {
        val occasion = SquarespaceBlogFetcher.analyzeParagraphs(
            listOf("Mike Morrison", "April 9, 2023", "Resurrection Sunday 2023", "Various Scriptures")
        )
        assertEquals("Various Scriptures", occasion.scripture)
        assertEquals(listOf("Resurrection Sunday 2023"), occasion.otherLines)

        val intro = SquarespaceBlogFetcher.analyzeParagraphs(
            listOf("Mike Morrison", "August 25, 2024", "Nehemiah", "1st in the series on Nehemiah")
        )
        assertEquals("Nehemiah", intro.scripture)
        assertEquals("1st in the series on Nehemiah", intro.series)

        val doubleComma = SquarespaceBlogFetcher.analyzeParagraphs(
            listOf("Mike Morrison", "July 19,, 2020", "Ecclesiastes 4:13-16")
        )
        assertEquals(listOf("Mike Morrison"), doubleComma.speakers)
        assertEquals("Ecclesiastes 4:13-16", doubleComma.scripture)

        val seriesOnly = SquarespaceBlogFetcher.analyzeParagraphs(
            listOf("Mike Morrison", "July 31, 2022", "57th in the series on The Life of Christ")
        )
        assertNull(seriesOnly.scripture)
    }

    @Test
    fun serviceDateFallbacks() {
        // No am/pm suffix: morning service.
        assertEquals("2021-12-26T10:30",
            local(SquarespaceBlogFetcher.serviceDateMillis("https://cdn/20211226.mp3", null, null)))
        // Odd suffixes still carry the date and service.
        assertEquals("2020-12-13T16:00",
            local(SquarespaceBlogFetcher.serviceDateMillis("https://cdn/20201213pm-fromVideo.mp3", null, null)))
        // No date in the file name: the post URL's path.
        assertEquals("2019-12-01T10:30",
            local(SquarespaceBlogFetcher.serviceDateMillis("https://cdn/sermon.mp3", "/sermons/2019/12/1/x", null)))
        // Neither: publishOn as-is.
        assertEquals(1234L, SquarespaceBlogFetcher.serviceDateMillis("https://cdn/sermon.mp3", "/sermons/x", 1234L))
    }
}
