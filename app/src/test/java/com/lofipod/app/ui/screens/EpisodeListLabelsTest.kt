package com.lofipod.app.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The Episodes list's kabod row line, fast-scroll passage label and
 * selection pruning. References shaped like the Gospel of John pack.
 */
class EpisodeListLabelsTest {

    @Test fun singlePreacherLineIsUnchanged() {
        assertEquals("Part 3 · Leviticus 11–12", EpisodeListLabels.kabodLine(3, "Leviticus 11–12", null))
        assertEquals("Part 3", EpisodeListLabels.kabodLine(3, null, null))
        assertEquals("Part 3", EpisodeListLabels.kabodLine(3, "  ", null))
        assertEquals("Romans 8:28", EpisodeListLabels.kabodLine(null, "Romans 8:28", null))
        assertNull(EpisodeListLabels.kabodLine(null, null, null))
        assertNull(EpisodeListLabels.kabodLine(null, "", " "))
    }

    @Test fun speakerGoesBeforeTheScriptureSoTheReferenceIsWhatGetsCut() {
        assertEquals(
            "Part 98 · James White · John 8:24, 58; 13:19; 18:5–6",
            EpisodeListLabels.kabodLine(98, "John 8:24, 58; 13:19; 18:5–6", "James White"),
        )
        assertEquals(
            "Part 139 · Paul Washer · John 15:1–10",
            EpisodeListLabels.kabodLine(139, "John 15:1–10", "  Paul Washer "),
        )
        // Blank speaker = no speaker stated: the single-preacher shape.
        assertEquals("Part 4 · John 1:4", EpisodeListLabels.kabodLine(4, "John 1:4", " "))
        assertEquals("Part 4 · Mike Morrison", EpisodeListLabels.kabodLine(4, null, "Mike Morrison"))
    }

    @Test fun passageLabelIsBookAndStartChapter() {
        assertEquals("John 10", EpisodeListLabels.passageLabel("John", 10))
        assertEquals("1 John 2", EpisodeListLabels.passageLabel(" 1 John ", 2))
        assertEquals("Hosea", EpisodeListLabels.passageLabel("Hosea", null))
        assertEquals("Hosea", EpisodeListLabels.passageLabel("Hosea", 0))
        assertNull(EpisodeListLabels.passageLabel(null, 10))
        assertNull(EpisodeListLabels.passageLabel("  ", 10))
    }

    @Test fun selectionDropsRowsThatLeftTheList() {
        val selection = linkedSetOf("a", "piper-1", "b", "piper-2")
        val visible = listOf("a", "b", "c")
        assertEquals(setOf("a", "b"), EpisodeListLabels.pruneSelection(selection, visible))
        assertEquals(emptySet<String>(), EpisodeListLabels.pruneSelection(setOf("x"), emptyList()))
    }

    @Test fun selectionUntouchedWhenEverythingIsStillVisible() {
        val selection = setOf("a", "b")
        assertSame(selection, EpisodeListLabels.pruneSelection(selection, listOf("c", "b", "a")))
        val empty = emptySet<String>()
        assertSame(empty, EpisodeListLabels.pruneSelection(empty, listOf("a")))
    }

    @Test fun hiddenSelectedRowsAreKeptButNeverTargeted() {
        // Six Piper picks, then a search for "Durbn" (a typo) matches
        // nothing: the selection survives, nothing is a target.
        val selection = linkedSetOf("p1", "p2", "p3", "p4", "p5", "p6")
        val typo = EpisodeListLabels.selectionView(selection, emptyList())
        assertEquals(emptySet<String>(), typo.targets)
        assertEquals(6, typo.hiddenCount)
        // Fixing the query (or clearing it) brings them all back.
        val back = EpisodeListLabels.selectionView(selection, listOf("p1", "p2", "p3", "p4", "p5", "p6", "d1"))
        assertSame(selection, back.targets)
        assertEquals(0, back.hiddenCount)
    }

    @Test fun selectionViewTargetsOnlyVisibleRowsInSelectionOrder() {
        // A hidden preacher chip hides w1 and w2 of five selected rows.
        val selection = linkedSetOf("a", "w1", "b", "w2", "c")
        val view = EpisodeListLabels.selectionView(selection, setOf("c", "b", "a", "z"))
        assertEquals(listOf("a", "b", "c"), view.targets.toList())
        assertEquals(2, view.hiddenCount)
    }

    @Test fun bulkActionDropsOnlyWhatItActedOn() {
        val selection = linkedSetOf("a", "w1", "b", "w2")
        val after = EpisodeListLabels.afterBulkAction(selection, listOf("a", "b"))
        assertEquals(listOf("w1", "w2"), after.toList())
        // Nothing hidden: the selection empties, so selection mode ends
        // after the action exactly as before.
        assertEquals(emptySet<String>(), EpisodeListLabels.afterBulkAction(setOf("a", "b"), setOf("b", "a")))
        assertSame(selection, EpisodeListLabels.afterBulkAction(selection, emptyList()))
    }
}
