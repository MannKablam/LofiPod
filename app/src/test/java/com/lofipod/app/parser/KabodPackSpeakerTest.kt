package com.lofipod.app.parser

import com.lofipod.app.data.model.Episode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [KabodPackParser.applyChannelSpeaker] — the post-pass that gives every
 * pack episode a speaker (item `kabod:speaker`, else the channel's). The
 * XML layer itself uses android.util.Xml, an AGP throwing stub on the
 * local JVM, so only the pure post-pass is exercised here.
 */
class KabodPackSpeakerTest {

    private fun ep(guid: String, speaker: String?) = Episode(
        guid = guid,
        feedUrl = "kabod://gospel-of-john",
        title = guid,
        description = null,
        pubDateMillis = null,
        audioUrl = "https://example.org/$guid.mp3",
        audioMimeType = "audio/mpeg",
        durationSeconds = null,
        episodeArtworkUrl = null,
        speaker = speaker,
    )

    @Test fun itemSpeakerWinsChannelFillsTheRest() {
        val got = KabodPackParser.applyChannelSpeaker(
            listOf(ep("a", "James White"), ep("b", null), ep("c", "  ")),
            channelSpeaker = "Various preachers",
        )
        assertEquals(listOf("James White", "Various preachers", "Various preachers"), got.map { it.speaker })
        // byline is never synthesized from the speaker.
        assertNull(got[1].byline)
    }

    @Test fun noChannelSpeakerLeavesEpisodesAlone() {
        val eps = listOf(ep("a", "John Piper"), ep("b", null))
        assertSame(eps, KabodPackParser.applyChannelSpeaker(eps, null))
        assertSame(eps, KabodPackParser.applyChannelSpeaker(eps, " "))
        assertNull(KabodPackParser.applyChannelSpeaker(eps, null)[1].speaker)
    }

    @Test fun channelSpeakerIsTrimmed() {
        val got = KabodPackParser.applyChannelSpeaker(listOf(ep("a", null)), " John Piper ")
        assertEquals("John Piper", got.single().speaker)
    }
}
