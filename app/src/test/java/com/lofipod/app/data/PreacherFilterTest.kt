package com.lofipod.app.data

import com.lofipod.app.data.PreacherFilter.CanonCandidate
import com.lofipod.app.data.PreacherFilter.PartCandidate
import com.lofipod.app.data.PreacherFilter.Preacher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The per-preacher visibility rules shared by the Episodes chips, the
 * Settings store and the player's part-order / canon autoplay. Synthetic
 * names and guids shaped like the multi-preacher Gospel of John pack.
 */
class PreacherFilterTest {

    private val pack = "kabod://gospel-of-john"

    @Test fun preachersInFirstAppearanceOrderWithCounts() {
        val got = PreacherFilter.preachersOf(
            listOf("John Piper", "James White", " John Piper ", null, "", "Jeff Durbin", "James White")
        )
        assertEquals(
            listOf(Preacher("John Piper", 2), Preacher("James White", 2), Preacher("Jeff Durbin", 1)),
            got,
        )
        assertTrue(PreacherFilter.isMultiPreacher(got))
        assertFalse(PreacherFilter.isMultiPreacher(PreacherFilter.preachersOf(listOf("A", "A", null))))
        assertTrue(PreacherFilter.preachersOf(listOf(null, " ")).isEmpty())
    }

    @Test fun pinnedPastorLeadsThenFirstAppearanceOrder() {
        val got = PreacherFilter.preachersOf(
            listOf("Martyn Lloyd-Jones", "John Piper", "Paul Twiss", "Martyn Lloyd-Jones", "Paul Twiss", "Jeff Durbin")
        )
        assertEquals(
            listOf(
                Preacher("Paul Twiss", 2),
                Preacher("Martyn Lloyd-Jones", 2),
                Preacher("John Piper", 1),
                Preacher("Jeff Durbin", 1),
            ),
            got,
        )
        // A pack without him keeps plain first-appearance order.
        assertEquals(
            listOf(Preacher("John Piper", 1), Preacher("Jeff Durbin", 1)),
            PreacherFilter.preachersOf(listOf("John Piper", "Jeff Durbin")),
        )
    }

    @Test fun longPressShowsOnlyThatPreacherThenEveryoneAgain() {
        val names = listOf("Paul Twiss", "John Piper", "Jeff Durbin")
        val other = mapOf("kabod://other" to setOf("X"))
        val only = PreacherFilter.withOnly(other, pack, "John Piper", names)
        assertEquals(setOf("Paul Twiss", "Jeff Durbin"), only[pack])
        assertEquals(setOf("X"), only["kabod://other"])
        // Same chip again: everyone is back and the feed's key is gone.
        val back = PreacherFilter.withOnly(only, pack, "John Piper", names)
        assertFalse(pack in back)
        assertEquals(setOf("X"), back["kabod://other"])
        // A different chip while isolated switches the isolation.
        assertEquals(
            setOf("John Piper", "Jeff Durbin"),
            PreacherFilter.withOnly(only, pack, "Paul Twiss", names)[pack],
        )
        // Orphaned names in the stored set don't block the "again" case.
        val withOrphan = mapOf(pack to setOf("Paul Twiss", "Jeff Durbin", "Gone"))
        assertFalse(pack in PreacherFilter.withOnly(withOrphan, pack, "John Piper", names))
        // Single-preacher pack or unknown name: unchanged.
        assertEquals(other, PreacherFilter.withOnly(other, pack, "John Piper", listOf("John Piper")))
        assertEquals(other, PreacherFilter.withOnly(other, pack, "Nobody", names))
    }

    @Test fun effectiveHiddenIgnoresSinglePreacherPacksAndOrphans() {
        val multi = listOf(Preacher("A", 3), Preacher("B", 1))
        assertEquals(setOf("B"), PreacherFilter.effectiveHidden(multi, setOf("B", "Renamed")))
        assertTrue(PreacherFilter.effectiveHidden(multi, null).isEmpty())
        // A pack that became single-preacher has no chips to undo a hide
        // with, so the leftover name must not filter anything.
        assertTrue(PreacherFilter.effectiveHidden(listOf(Preacher("A", 4)), setOf("A")).isEmpty())
    }

    @Test fun visibilityAndAllHidden() {
        val hidden = setOf("B")
        assertTrue(PreacherFilter.isVisible("A", hidden))
        assertFalse(PreacherFilter.isVisible("B", hidden))
        assertFalse(PreacherFilter.isVisible(" B ", hidden))
        // No stated speaker: never hidden.
        assertTrue(PreacherFilter.isVisible(null, hidden))
        assertTrue(PreacherFilter.isVisible("B", emptySet()))

        val ps = listOf(Preacher("A", 1), Preacher("B", 1))
        assertFalse(PreacherFilter.allHidden(ps, setOf("A")))
        assertTrue(PreacherFilter.allHidden(ps, setOf("A", "B")))
        assertFalse(PreacherFilter.allHidden(listOf(Preacher("A", 1)), setOf("A")))
    }

    @Test fun storedMapKeepsOnlyHiddenNamesAndDropsEmptyFeeds() {
        val other = "kabod://other"
        var m: Map<String, Set<String>> = mapOf(other to setOf("X"))
        m = PreacherFilter.withSpeakerHidden(m, pack, "James White", hide = true)
        m = PreacherFilter.withSpeakerHidden(m, pack, "Jeff Durbin", hide = true)
        assertEquals(setOf("James White", "Jeff Durbin"), m[pack])
        m = PreacherFilter.withSpeakerHidden(m, pack, "James White", hide = false)
        assertEquals(setOf("Jeff Durbin"), m[pack])
        // Removing the last hidden name removes the feed's key.
        m = PreacherFilter.withSpeakerHidden(m, pack, "Jeff Durbin", hide = false)
        assertFalse(pack in m)
        assertEquals(mapOf(other to setOf("X")), m)
        // Showing a name that was never hidden doesn't invent a key.
        assertFalse(pack in PreacherFilter.withSpeakerHidden(m, pack, "John Piper", hide = false))
        // Blank names are not a preacher.
        assertSame(m, PreacherFilter.withSpeakerHidden(m, pack, "  ", hide = true))
    }

    @Test fun toggleWithKeepOnlyPrunesRenamedPreachers() {
        val m = mapOf(pack to setOf("Old Name", "Jeff Durbin"))
        val got = PreacherFilter.withSpeakerHidden(
            m, pack, "James White", hide = true,
            keepOnly = listOf("John Piper", "James White", "Jeff Durbin"),
        )
        assertEquals(setOf("Jeff Durbin", "James White"), got[pack])
    }

    @Test fun showAllClearsOnlyThatFeed() {
        val m = mapOf(pack to setOf("A"), "kabod://other" to setOf("B"))
        assertEquals(mapOf("kabod://other" to setOf("B")), PreacherFilter.withAllShown(m, pack))
        val none = mapOf("kabod://other" to setOf("B"))
        assertSame(none, PreacherFilter.withAllShown(none, pack))
    }

    @Test fun packContextFollowsTheFeedItIsPlayedFrom() {
        assertTrue(PreacherFilter.isPackContext("kabod://gospel-of-john", "gospel-of-john"))
        // Unknown origin keeps the pre-A1 behaviour (treat as the pack).
        assertTrue(PreacherFilter.isPackContext(null, "gospel-of-john"))
        // A cross-listed sermon played from its church feed is that feed's.
        assertFalse(PreacherFilter.isPackContext("https://www.agapebc.org/sermons?format=rss", "gospel-of-john"))
    }

    // --- part-order autoplay -------------------------------------------

    private val parts = listOf(
        PartCandidate("p1", 1, "John Piper"),
        PartCandidate("p2", 2, "James White"),
        PartCandidate("p3", 3, "John Piper"),
        PartCandidate("p4", 4, "James White"),
        PartCandidate("p5", 5, "Jeff Durbin"),
    )
    private val all = parts.mapTo(HashSet()) { it.guid }

    private fun next(
        finished: String,
        part: Int,
        hidden: Set<String> = emptySet(),
        done: Set<String> = emptySet(),
        available: Set<String> = all,
        rows: List<PartCandidate> = parts,
    ) = PreacherFilter.nextPartGuid(rows, finished, part, done, available, hidden)

    @Test fun nextPartIsTheNextNumberWhenNothingHidden() {
        assertEquals("p2", next("p1", 1))
        assertEquals("p5", next("p4", 4))
        assertNull(next("p5", 5))
    }

    @Test fun nextPartSkipsHiddenPreachers() {
        assertEquals("p3", next("p1", 1, hidden = setOf("James White")))
        assertEquals("p5", next("p3", 3, hidden = setOf("James White")))
        // Every later part is by a hidden preacher: end of the visible series.
        assertNull(next("p3", 3, hidden = setOf("James White", "Jeff Durbin")))
    }

    @Test fun nextPartSkipsFinishedMissingAndUnnumberedParts() {
        assertEquals("p4", next("p1", 1, done = setOf("p2", "p3")))
        assertEquals("p3", next("p1", 1, available = all - "p2"))
        // An unnumbered row (SQLite sorts NULL first) never jumps the queue.
        val withLoose = listOf(PartCandidate("loose", null, "John Piper")) + parts
        assertEquals("p2", next("p1", 1, rows = withLoose, available = all + "loose"))
        // Out-of-order rows are still walked by part number.
        assertEquals("p2", next("p1", 1, rows = parts.reversed()))
    }

    @Test fun finishingAHiddenPreachersPartStillAdvances() {
        // The listener played a hidden preacher's part explicitly (queue,
        // tap); the walk continues with the next VISIBLE part.
        assertEquals("p3", next("p2", 2, hidden = setOf("James White")))
    }

    // --- canon autoplay --------------------------------------------------

    @Test fun canonSkipsHiddenPackItemsButNotFeedEpisodes() {
        val hidden = mapOf("gospel-of-john" to setOf("James White"))
        val cands = listOf(
            // Hidden preacher, playing as the pack's item: skipped.
            CanonCandidate("w1", "gospel-of-john", "James White", pack),
            // Same verse, a sibling by a visible preacher: chosen.
            CanonCandidate("p1", "gospel-of-john", "John Piper", pack),
        )
        assertEquals("p1", PreacherFilter.firstVisibleCanonCandidate(cands) { hidden[it].orEmpty() }?.guid)

        // Plain feed episode (no kabod row) is never filtered.
        val feed = listOf(CanonCandidate("rss1", null, null, "https://example.org/feed"))
        assertEquals("rss1", PreacherFilter.firstVisibleCanonCandidate(feed) { hidden[it].orEmpty() }?.guid)

        // A cross-listed sermon whose state row belongs to the church feed
        // plays as that feed's episode: the pack's hidden set doesn't apply.
        val cross = listOf(
            CanonCandidate("x1", "gospel-of-john", "James White", "https://www.agapebc.org/sermons?format=rss"),
        )
        assertEquals("x1", PreacherFilter.firstVisibleCanonCandidate(cross) { hidden[it].orEmpty() }?.guid)

        // No state row yet (null play feed) counts as the pack.
        val noState = listOf(CanonCandidate("w2", "gospel-of-john", "James White", null))
        assertNull(PreacherFilter.firstVisibleCanonCandidate(noState) { hidden[it].orEmpty() })
    }
}
