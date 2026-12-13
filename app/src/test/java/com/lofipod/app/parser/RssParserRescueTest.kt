package com.lofipod.app.parser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rescue pass's text ([RssParser.rescueText]). The XML parse itself needs
 * android.util.Xml (not available to JVM tests); what broke was the text the
 * rescue hands it, so that is what is pinned here.
 */
class RssParserRescueTest {

    private val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())

    @Test
    fun aLeadingByteOrderMarkIsDropped() {
        // Calvary Chapel Modesto's Sunday feeds, as served: BOM, declaration,
        // and a bare `&` in <itunes:new-feed-url>.
        val body = bom + ("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<rss><channel>" +
            "<itunes:new-feed-url>https://www.ccmodesto.com/?feed=seriesengine&enmse_pid=5" +
            "</itunes:new-feed-url></channel></rss>").toByteArray(Charsets.UTF_8)
        val text = RssParser.rescueText(body)
        assertTrue(text.startsWith("<?xml "))
        assertFalse(text.contains('﻿'))
        assertTrue(text.contains("?feed=seriesengine&amp;enmse_pid=5"))
    }

    @Test
    fun aBodyWithoutByteOrderMarkIsOnlyAmpersandFixed() {
        val body = "<?xml version=\"1.0\"?><t>Q&A</t>".toByteArray(Charsets.UTF_8)
        assertEquals("<?xml version=\"1.0\"?><t>Q&amp;A</t>", RssParser.rescueText(body))
    }

    @Test
    fun escapedEntitiesAreLeftAlone() {
        val body = "<t>It&apos;s &amp; &#39; &#x27; &quot;</t>".toByteArray(Charsets.UTF_8)
        assertEquals("<t>It&apos;s &amp; &#39; &#x27; &quot;</t>", RssParser.rescueText(body))
    }

    @Test
    fun onlyALeadingMarkIsDropped() {
        val body = bom + "<t>a﻿b</t>".toByteArray(Charsets.UTF_8)
        assertEquals("<t>a﻿b</t>", RssParser.rescueText(body))
    }
}
