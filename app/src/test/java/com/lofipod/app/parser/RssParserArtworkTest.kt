package com.lofipod.app.parser

import com.lofipod.app.data.FeedDiskCache
import com.lofipod.app.data.model.Podcast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.kxml2.io.KXmlParser
import org.xmlpull.v1.XmlPullParserException

/**
 * Channel covers (v0.11.11). Until then the channel's `<itunes:image>` was
 * caught by the plain "image" branch and skipped, so feeds whose only
 * cover is the iTunes one (CCM's Topical Studies and Thru the Bible,
 * Bethany, Just Thinking) had none. Parsed with kxml2's KXmlParser, the
 * parser android.util.Xml hands out on the device.
 */
class RssParserArtworkTest {

    private val feedUrl = "https://example.org/feed.xml"

    private fun parse(channelHead: String, items: String = ITEM): Podcast {
        val xml = """<?xml version="1.0" encoding="UTF-8"?>
            <rss version="2.0" xmlns:itunes="http://www.itunes.com/dtds/podcast-1.0.dtd"
                 xmlns:googleplay="http://www.google.com/schemas/play-podcasts/1.0">
            <channel><title>Show</title>$channelHead$items</channel></rss>"""
        return RssParser.parse(feedUrl, xml.toByteArray(Charsets.UTF_8)) { KXmlParser() }
    }

    @Test
    fun aChannelWithOnlyTheItunesCoverGetsIt() {
        // Topical Studies' channel head, as served.
        val pod = parse(
            "<itunes:image href=\"https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/" +
                "2026-Topical-podcast-itunes-1400.jpg\" />"
        )
        assertEquals(
            "https://ccmodesto.sfo2.digitaloceanspaces.com/2026/05/04101315/2026-Topical-podcast-itunes-1400.jpg",
            pod.artworkUrl,
        )
        assertEquals("Show", pod.title)
        assertEquals(1, pod.episodes.size)
    }

    @Test
    fun theRssCoverWinsInEitherOrder() {
        val rss = "<image><url>https://example.org/rss.jpg</url><title>Show</title></image>"
        val itunes = "<itunes:image href=\"https://example.org/itunes.jpg\"/>"
        assertEquals("https://example.org/rss.jpg", parse(rss + itunes).artworkUrl)
        assertEquals("https://example.org/rss.jpg", parse(itunes + rss).artworkUrl)
    }

    @Test
    fun anRssCoverWithoutAUrlFallsToTheItunesOne() {
        val pod = parse("<image><url>  </url></image><itunes:image href=\"https://example.org/i.jpg\"/>")
        assertEquals("https://example.org/i.jpg", pod.artworkUrl)
        val noUrl = parse("<image><title>Show</title></image><itunes:image href=\"https://example.org/i.jpg\"/>")
        assertEquals("https://example.org/i.jpg", noUrl.artworkUrl)
    }

    @Test
    fun anItunesCoverGivenAsTextIsRead() {
        val pod = parse("<itunes:image> https://example.org/text.jpg </itunes:image>")
        assertEquals("https://example.org/text.jpg", pod.artworkUrl)
    }

    @Test
    fun otherNamespacesCoversAreNotTheChannelCover() {
        val pod = parse("<googleplay:image href=\"https://example.org/gp.jpg\"/>")
        assertNull(pod.artworkUrl)
    }

    @Test
    fun theChannelCoverBeatsTheFirstEpisodesAndEpisodeCoversStillRead() {
        val items = "<item><title>One</title><guid>g1</guid>" +
            "<enclosure url=\"https://example.org/1.mp3\" type=\"audio/mpeg\" length=\"10\"/>" +
            "<itunes:image href=\"https://example.org/ep1.jpg\"/></item>"
        val withChannel = parse("<itunes:image href=\"https://example.org/show.jpg\"/>", items)
        assertEquals("https://example.org/show.jpg", withChannel.artworkUrl)
        assertEquals("https://example.org/ep1.jpg", withChannel.episodes.single().episodeArtworkUrl)
        // A channel with no cover at all still borrows the first episode's.
        assertEquals("https://example.org/ep1.jpg", parse("", items).artworkUrl)
    }

    @Test
    fun aMalformedItunesCoverDoesNotLeakItsChildren() {
        // The RSS <image> layout copied into the iTunes tag: its <title> must
        // not rename the show (before v0.11.11 the element was skipped whole).
        val pod = parse(
            "<itunes:image>\n <url>https://example.org/c.jpg</url>\n <title>Logo</title>\n" +
                " <description>Not the show</description>\n</itunes:image><description>Real</description>"
        )
        assertEquals("Show", pod.title)
        assertEquals("Real", pod.description)
        assertNull(pod.artworkUrl)
        assertEquals(1, pod.episodes.size)
    }

    @Test
    fun emptyFieldsReadAsAbsentSoAReparseMatchesTheCachedCopy() {
        val items = "<item><title>One</title><guid>g1</guid><description></description>" +
            "<itunes:summary>Romans 8:28</itunes:summary>" +
            "<enclosure url=\"https://example.org/1.mp3\" type=\"\" length=\"10\"/></item>" +
            "<item><title>Two</title><guid>g2</guid><description/>" +
            "<enclosure url=\"https://example.org/2.mp3\" type=\"audio/mpeg\" length=\"10\"/></item>"
        val pod = parse("<description></description><itunes:author></itunes:author>", items)
        assertNull(pod.description)
        assertNull(pod.author)
        // An empty <description> no longer shadows the summary after it.
        assertEquals("Romans 8:28", pod.episodes[0].description)
        assertNull(pod.episodes[0].audioMimeType)
        assertNull(pod.episodes[1].description)
        // The disk cache reads "" back as null; the parse now agrees, so the
        // history merge sees no change in an unchanged feed.
        assertEquals(pod, FeedDiskCache.decode(FeedDiskCache.encode(pod)))
    }

    /** A body cut off mid-document (a PHP feed hitting its time limit still
     *  answers 200). KXmlParser, strict, reports END_DOCUMENT with elements
     *  open rather than throwing; every loop must fail the parse instead of
     *  spinning on it. */
    private fun assertTruncatedFails(body: String) {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<rss version=\"2.0\" xmlns:itunes=\"http://www.itunes.com/dtds/podcast-1.0.dtd\">" +
            "<channel><title>Show</title>" + body
        val e = assertThrows(XmlPullParserException::class.java) {
            RssParser.parse(feedUrl, xml.toByteArray(Charsets.UTF_8)) { KXmlParser() }
        }
        assertTrue(e.message.orEmpty(), e.message.orEmpty().startsWith("Feed ends inside"))
    }

    @Test(timeout = 10_000)
    fun aFeedCutOffInsideAnItunesCoverFails() =
        assertTruncatedFails("$ITEM<item><title>X</title><itunes:image>https://x/a.jpg")

    @Test(timeout = 10_000)
    fun aFeedCutOffInsideAnItemFails() =
        assertTruncatedFails("$ITEM<item><title>X</title><enclosure url=\"https://x/a.mp3\"/>")

    @Test(timeout = 10_000)
    fun aFeedCutOffInsideTheChannelFails() =
        assertTruncatedFails(ITEM)

    @Test(timeout = 10_000)
    fun aFeedCutOffInsideSkippedMarkupFails() =
        assertTruncatedFails("<itunes:category text=\"Religion\"><itunes:category text=\"Christianity\">")

    @Test(timeout = 10_000)
    fun aFeedCutOffInsideTheRssCoverFails() =
        assertTruncatedFails("<image><url>https://x/c.jpg</url>")

    @Test
    fun theReaderRevisionSurvivesTheDiskCache() {
        val pod = parse("")
        val withRev = FeedDiskCache.Validators(etag = "\"e\"", parserRev = RssParser.REVISION)
        val back = FeedDiskCache.decodeEntry(FeedDiskCache.encode(pod, withRev))
        assertEquals(withRev, back.validators)
        // Files written before v0.11.11 carry no revision: the feed is read in full once.
        val old = FeedDiskCache.decodeEntry(FeedDiskCache.encode(pod, FeedDiskCache.Validators(etag = "\"e\"")))
        assertNull(old.validators.parserRev)
    }

    private companion object {
        const val ITEM = "<item><title>Ep</title><guid>g0</guid>" +
            "<enclosure url=\"https://example.org/0.mp3\" type=\"audio/mpeg\" length=\"10\"/></item>"
    }
}
