package com.lofipod.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    private val pack = "kabod://gospel-of-john"
    private val bethany = "https://bethanyto.org/feed/podcast"

    @Test fun includedOwnerListsUnderItsCandidatesMinusExcludedFallbacks() {
        assertEquals(
            CanonSermonSources.Listing(agape, listOf(agape, pack)),
            CanonSermonSources.listing(listOf(agape, pack), emptySet(), emptyList()),
        )
        assertEquals(
            CanonSermonSources.Listing(agape, listOf(agape)),
            CanonSermonSources.listing(listOf(agape, pack), setOf(pack), listOf(bethany)),
        )
    }

    @Test fun excludedPackOwnerMovesToAnIncludedChurchFeedCarryingTheGuid() {
        // Untouched cross-listed Twiss sermon, pack unchecked, Bethany checked.
        val excluded = setOf(pack)
        assertEquals(true, CanonSermonSources.ownerIsExcludedPack(listOf(pack), excluded))
        assertEquals(
            CanonSermonSources.Listing(bethany, listOf(bethany)),
            CanonSermonSources.listing(listOf(pack), excluded, listOf(bethany)),
        )
        // First INCLUDED carrier wins; excluded carriers and packs never.
        assertEquals(
            CanonSermonSources.Listing(bethany, listOf(bethany)),
            CanonSermonSources.listing(
                listOf(pack), setOf(pack, agape), listOf(agape, "kabod://other", bethany),
            ),
        )
        // No church feed carries it: hidden, as before.
        assertNull(CanonSermonSources.listing(listOf(pack), excluded, emptyList()))
        assertNull(CanonSermonSources.listing(listOf(pack), setOf(pack, bethany), listOf(bethany)))
    }

    @Test fun excludedChurchOwnerStaysHidden() {
        assertEquals(false, CanonSermonSources.ownerIsExcludedPack(listOf(agape, pack), setOf(agape)))
        assertNull(CanonSermonSources.listing(listOf(agape, pack), setOf(agape), listOf(bethany)))
        assertNull(CanonSermonSources.listing(emptyList(), emptySet(), listOf(bethany)))
        assertEquals(false, CanonSermonSources.ownerIsExcludedPack(emptyList(), setOf(pack)))
    }

    @Test fun hiddenPreacherDropsOnlyPackContextRows() {
        val hidden = mapOf("gospel-of-john" to setOf("Martyn Lloyd-Jones"))
        val forPack: (String) -> Set<String> = { hidden[it].orEmpty() }
        // Untouched (or played-from-pack) row: pack context, hidden.
        assertEquals(
            false,
            CanonSermonSources.passesPreacherFilter("m1", pack, "gospel-of-john", "Martyn Lloyd-Jones", forPack),
        )
        // Another preacher in the pack: listed.
        assertEquals(
            true,
            CanonSermonSources.passesPreacherFilter("p1", pack, "gospel-of-john", "John Piper", forPack),
        )
        // Same speaker but the row is owned by a church feed: plays there.
        assertEquals(
            true,
            CanonSermonSources.passesPreacherFilter("x1", agape, "gospel-of-john", "Martyn Lloyd-Jones", forPack),
        )
        // Plain feed episode: no pack, never filtered.
        assertEquals(true, CanonSermonSources.passesPreacherFilter("r1", agape, null, "Anyone", forPack))
    }

    @Test fun isPackFeedAndAnyHidden() {
        assertEquals(true, CanonSermonSources.isPackFeed(pack))
        assertEquals(false, CanonSermonSources.isPackFeed(agape))
        assertEquals(false, CanonSermonSources.anyHidden(emptyMap()))
        assertEquals(false, CanonSermonSources.anyHidden(mapOf(pack to emptySet())))
        assertEquals(true, CanonSermonSources.anyHidden(mapOf(pack to setOf("A"))))
    }
}
