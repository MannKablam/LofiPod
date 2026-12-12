package com.lofipod.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Canon Browse's sermon resolution order: episode_state's feed, then the
 * kabod pack, then the feed-cache scan. The first entry owns the row for
 * the source filter.
 */
class CanonSermonSourcesTest {

    private val agape = "https://www.agapebaptist.example/sermons"

    @Test fun untouchedPackItemResolvesThroughItsPack() {
        assertEquals(
            listOf("kabod://gospel-of-john"),
            CanonSermonSources.candidateFeeds(null, "gospel-of-john", null),
        )
    }

    @Test fun stateRowFeedComesFirstWithThePackAsFallback() {
        // Cross-listed Morrison sermon first played from the church feed.
        assertEquals(
            listOf(agape, "kabod://gospel-of-john"),
            CanonSermonSources.candidateFeeds(agape, "gospel-of-john", null),
        )
        // Played from the pack: no duplicate entry.
        assertEquals(
            listOf("kabod://gospel-of-john"),
            CanonSermonSources.candidateFeeds("kabod://gospel-of-john", "gospel-of-john", null),
        )
    }

    @Test fun untouchedRssEpisodeResolvesThroughTheCacheScan() {
        assertEquals(listOf(agape), CanonSermonSources.candidateFeeds(null, null, agape))
        assertEquals(listOf(agape), CanonSermonSources.candidateFeeds(agape, null, agape))
    }

    @Test fun nothingKnownMeansNoCandidates() {
        assertEquals(emptyList<String>(), CanonSermonSources.candidateFeeds(null, null, null))
        assertEquals(emptyList<String>(), CanonSermonSources.candidateFeeds("", " ", ""))
    }
}
