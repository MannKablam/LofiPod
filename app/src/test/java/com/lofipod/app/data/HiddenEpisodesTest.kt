package com.lofipod.app.data

import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The 79 Calvary Chapel Modesto guest sermons whose audio is gone, hidden
 * from the two Sunday feeds (user direction, 2026-12-13). Guids are the
 * feeds' own, read from podcastam.xml / podcast.xml.
 */
class HiddenEpisodesTest {

    private val am = "https://www.ccmodesto.com/podcast/podcastam.xml"
    private val pm = "https://www.ccmodesto.com/podcast/podcast.xml"

    // sp0565 David Burdick, "Worthy is the Lamb" (gone, guest).
    private val goneGuest = "49133272-4C14-41F1-93E0-3045C97CEE94"
    // sm1445 Damian Kyle, "No Condemnation" (gone, plays from its archive copy).
    private val kyleRomans = "380E9747-BA3E-4130-B510-0994A5812BFC"
    // sm1476 Damian Kyle, "Friends and Friendship" (plays from the bucket).
    private val kyleRomans16 = "36E0A461-D140-43F7-949B-26764BEF4492"

    private fun ep(feed: String, guid: String) = Episode(
        guid = guid, feedUrl = feed, title = guid, description = null,
        pubDateMillis = null, audioUrl = "https://example.com/$guid.mp3",
        audioMimeType = null, durationSeconds = null, episodeArtworkUrl = null,
    )

    private fun pod(feed: String, vararg guids: String) = Podcast(
        feedUrl = feed, title = "t", author = null, description = null,
        artworkUrl = null, episodes = guids.map { ep(feed, it) },
    )

    @Test
    fun exactlyTheSeventyNineGoneGuestSermonsAreHidden() {
        assertEquals(79, HiddenEpisodes.ALL_GUIDS.size)
        assertTrue(HiddenEpisodes.isHidden(am, goneGuest))
        assertFalse(HiddenEpisodes.isHidden(am, kyleRomans))
        assertFalse(HiddenEpisodes.isHidden(am, kyleRomans16))
        assertTrue(HiddenEpisodes.ALL_GUIDS.all { Regex("[0-9A-F]{8}(-[0-9A-F]{4}){3}-[0-9A-F]{12}").matches(it) })
    }

    @Test
    fun hidingIsPerFeed() {
        // A guid hides only in the feed that carries it.
        assertFalse(HiddenEpisodes.isHidden(pm, goneGuest))
        assertFalse(HiddenEpisodes.isHidden("https://example.com/feed.xml", goneGuest))
    }

    @Test
    fun filterDropsOnlyHiddenEpisodes() {
        val out = HiddenEpisodes.filter(pod(am, kyleRomans16, goneGuest, kyleRomans))
        assertEquals(listOf(kyleRomans16, kyleRomans), out.episodes.map { it.guid })
    }

    @Test
    fun aPodcastWithNothingHiddenIsReturnedAsIs() {
        val clean = pod(am, kyleRomans16, kyleRomans)
        assertSame(clean, HiddenEpisodes.filter(clean))
        val other = pod("https://example.com/feed.xml", goneGuest)
        assertSame(other, HiddenEpisodes.filter(other))
    }
}
