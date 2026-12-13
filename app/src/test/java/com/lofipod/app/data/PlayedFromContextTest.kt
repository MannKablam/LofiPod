package com.lofipod.app.data

import com.lofipod.app.data.PreacherFilter.CanonCandidate
import com.lofipod.app.data.PreacherFilter.PlayedFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The played-from context rules (spec amendment A1: a sermon cross-listed
 * in a church feed and a kabod pack shares one guid), the YouTube speaker
 * credit rule, and the canon scan's skip-the-unplayable pick. Synthetic
 * guids shaped like the Agape Squarespace / YouTube ones.
 */
class PlayedFromContextTest {

    private val pack = "kabod://gospel-of-john"
    private val agape = "https://www.agapebc.org/sermons?format=rss"
    private val shared = "55148f12:604e7eae:abc123"

    @Test fun playedFromRecordRoundTripsAnyCharacters() {
        for (p in listOf(
            PlayedFrom(shared, pack),
            PlayedFrom("yt:2mmt7aMXqOg", agape),
            PlayedFrom("a|b:c\nd 12:x", "https://example.org/feed?x=1:2|3"),
            PlayedFrom("g", "device://files"),
        )) {
            assertEquals(p, PreacherFilter.decodePlayedFrom(PreacherFilter.encodePlayedFrom(p)))
        }
    }

    @Test fun malformedPlayedFromRecordsDecodeToNull() {
        for (raw in listOf(null, "", ":", "abc", "0:", "3:abc", "9:short", "-1:xfeed", "x:yfeed", ":guidfeed")) {
            assertNull("raw=$raw", PreacherFilter.decodePlayedFrom(raw))
        }
    }

    @Test fun liveItemExtraWinsForTheLoadedGuid() {
        assertEquals(
            pack,
            PreacherFilter.playedFromFeedUrl(
                guid = shared, liveGuid = shared, liveFeedUrl = pack,
                lastPlay = PlayedFrom(shared, agape), stateFeedUrl = agape,
            ),
        )
    }

    @Test fun lastPlayRecordAnswersWhenItNamesTheGuid() {
        // Cold-start restore: nothing loaded, the row was created from
        // Agape, but the last play of this guid was in the pack.
        assertEquals(
            pack,
            PreacherFilter.playedFromFeedUrl(
                guid = shared, liveGuid = null, liveFeedUrl = null,
                lastPlay = PlayedFrom(shared, pack), stateFeedUrl = agape,
            ),
        )
        // ...and the reverse direction.
        assertEquals(
            agape,
            PreacherFilter.playedFromFeedUrl(
                guid = shared, liveGuid = null, liveFeedUrl = null,
                lastPlay = PlayedFrom(shared, agape), stateFeedUrl = pack,
            ),
        )
        // A legacy live item without the extra falls through to the record.
        assertEquals(
            pack,
            PreacherFilter.playedFromFeedUrl(
                guid = shared, liveGuid = shared, liveFeedUrl = null,
                lastPlay = PlayedFrom(shared, pack), stateFeedUrl = agape,
            ),
        )
    }

    @Test fun stateRowAnswersOtherwise() {
        // Another item is loaded and the record is about a third guid.
        assertEquals(
            agape,
            PreacherFilter.playedFromFeedUrl(
                guid = shared, liveGuid = "other", liveFeedUrl = pack,
                lastPlay = PlayedFrom("third", pack), stateFeedUrl = agape,
            ),
        )
        assertEquals(
            "https://example.org/rss",
            PreacherFilter.playedFromFeedUrl(
                guid = "rss-1", liveGuid = null, liveFeedUrl = null,
                lastPlay = null, stateFeedUrl = "https://example.org/rss",
            ),
        )
        assertNull(
            PreacherFilter.playedFromFeedUrl(
                guid = "rss-1", liveGuid = null, liveFeedUrl = null,
                lastPlay = null, stateFeedUrl = null,
            ),
        )
    }

    @Test fun youTubeUploadsAreNeverCreditedToTheChannelAuthor() {
        // Agape YouTube backlog item: no kabod row, no per-episode speaker.
        assertNull(
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = null, packSpeaker = null, episodeSpeaker = null,
                channelAuthor = "Mike Morrison", isYouTube = true,
            ),
        )
        // A named speaker still wins for a YouTube item: the pack's, or
        // the episode's own (the A2 "Christ Cleanses the Temple" item).
        assertEquals(
            "Mike Morrison",
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = "Mike Morrison", packSpeaker = "Various preachers",
                episodeSpeaker = null, channelAuthor = "Agape", isYouTube = true,
            ),
        )
        assertEquals(
            "Mike Morrison",
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = null, packSpeaker = null, episodeSpeaker = "Mike Morrison",
                channelAuthor = "Agape", isYouTube = true,
            ),
        )
    }

    @Test fun ordinaryEpisodesKeepTheChannelAuthorFallback() {
        assertEquals(
            "Some Pastor",
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = null, packSpeaker = null, episodeSpeaker = null,
                channelAuthor = "Some Pastor", isYouTube = false,
            ),
        )
        assertEquals(
            "Guest",
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = " ", packSpeaker = "", episodeSpeaker = "Guest",
                channelAuthor = "Some Pastor", isYouTube = false,
            ),
        )
        assertEquals(
            "Pack Speaker",
            PreacherFilter.creditedSpeaker(
                kabodSpeaker = null, packSpeaker = "Pack Speaker", episodeSpeaker = "Ep",
                channelAuthor = "Chan", isYouTube = false,
            ),
        )
    }

    @Test fun canonPickPassesOverUnplayableCandidates() {
        val cands = listOf(
            CanonCandidate("dead-rss", null, null, null),
            CanonCandidate("dead-pack", "gospel-of-john", "John Piper", null),
            CanonCandidate("ok", "gospel-of-john", "John Piper", null),
            CanonCandidate("later", null, null, "https://example.org/rss"),
        )
        val skipped = ArrayList<String>()
        val resolved = ArrayList<String>()
        val pick = PreacherFilter.firstPlayableCanonCandidate(
            cands,
            hiddenForPack = { emptySet() },
            onUnplayable = { skipped.add(it.guid) },
        ) { c ->
            resolved.add(c.guid)
            if (c.guid.startsWith("dead")) null else "episode:${c.guid}"
        }
        assertEquals("ok", pick?.first?.guid)
        assertEquals("episode:ok", pick?.second)
        assertEquals(listOf("dead-rss", "dead-pack"), skipped)
        assertEquals(listOf("dead-rss", "dead-pack", "ok"), resolved)
    }

    @Test fun canonPickSkipsHiddenWithoutResolvingThem() {
        val hidden = mapOf("gospel-of-john" to setOf("James White"))
        val cands = listOf(
            // Stateless pack item: plays in pack context, so the pack's
            // hidden set applies.
            CanonCandidate("w1", "gospel-of-john", "James White", null),
            // Cross-listed sermon whose state row belongs to Agape: the
            // church feed's episode, never hidden by the pack's set.
            CanonCandidate("x1", "gospel-of-john", "James White", agape),
        )
        val resolved = ArrayList<String>()
        val pick = PreacherFilter.firstPlayableCanonCandidate(
            cands,
            hiddenForPack = { hidden[it].orEmpty() },
            onUnplayable = {},
        ) { c -> resolved.add(c.guid); c.guid }
        assertEquals("x1", pick?.first?.guid)
        assertEquals(listOf("x1"), resolved)
    }

    @Test fun canonPickIsNullWhenNothingQualifies() {
        val skipped = ArrayList<String>()
        val pick = PreacherFilter.firstPlayableCanonCandidate(
            listOf(
                CanonCandidate("w1", "gospel-of-john", "James White", pack),
                CanonCandidate("dead", null, null, null),
            ),
            hiddenForPack = { setOf("James White") },
            onUnplayable = { skipped.add(it.guid) },
        ) { _ -> null as String? }
        assertNull(pick)
        assertEquals(listOf("dead"), skipped)
    }

    @Test fun studySheetContextFollowsTheLiveItem() {
        // Morrison sermon whose row was created from Agape, now playing
        // from the pack: pack context, so the sheet keeps "Part N".
        assertEquals(
            PreacherFilter.EpisodeContext(pack, inPack = true),
            PreacherFilter.episodeContext(
                guid = shared, liveGuid = shared, liveFeedUrl = pack,
                lastPlay = null, stateFeedUrl = agape, kabodPackId = "gospel-of-john",
            ),
        )
        // Same sermon playing from Agape (row created from the pack): no part.
        assertEquals(
            PreacherFilter.EpisodeContext(agape, inPack = false),
            PreacherFilter.episodeContext(
                guid = shared, liveGuid = shared, liveFeedUrl = agape,
                lastPlay = PlayedFrom(shared, pack), stateFeedUrl = pack, kabodPackId = "gospel-of-john",
            ),
        )
    }

    @Test fun studySheetContextFallsBackToLastPlayThenTheRow() {
        val bethany = "https://bethanyto.org/feed/podcast"
        val twiss = "https://www.bethanybiblechurch.org/file/10a1f3f0"
        // Nothing loaded, last play of this guid was from Bethany.
        assertEquals(
            PreacherFilter.EpisodeContext(bethany, inPack = false),
            PreacherFilter.episodeContext(
                guid = twiss, liveGuid = "other", liveFeedUrl = pack,
                lastPlay = PlayedFrom(twiss, bethany), stateFeedUrl = pack, kabodPackId = "gospel-of-john",
            ),
        )
        // Last play names another guid: the state row's feed answers.
        assertEquals(
            PreacherFilter.EpisodeContext(bethany, inPack = false),
            PreacherFilter.episodeContext(
                guid = twiss, liveGuid = null, liveFeedUrl = null,
                lastPlay = PlayedFrom("other", pack), stateFeedUrl = bethany, kabodPackId = "gospel-of-john",
            ),
        )
        // Untouched-from-anywhere-else pack row: pack context.
        assertEquals(
            PreacherFilter.EpisodeContext(pack, inPack = true),
            PreacherFilter.episodeContext(
                guid = twiss, liveGuid = null, liveFeedUrl = " ",
                lastPlay = null, stateFeedUrl = pack, kabodPackId = "gospel-of-john",
            ),
        )
    }

    @Test fun studySheetContextWithoutAKabodRowIsNeverPack() {
        assertEquals(
            PreacherFilter.EpisodeContext(agape, inPack = false),
            PreacherFilter.episodeContext(
                guid = "g", liveGuid = "g", liveFeedUrl = agape,
                lastPlay = null, stateFeedUrl = agape, kabodPackId = null,
            ),
        )
    }

    @Test fun liveItemAnswersOnlyForTheLoadedGuidWithAFeed() {
        assertEquals(true, PreacherFilter.liveItemAnswers(shared, shared, pack))
        assertEquals(false, PreacherFilter.liveItemAnswers(shared, "other", pack))
        assertEquals(false, PreacherFilter.liveItemAnswers(shared, shared, null))
        assertEquals(false, PreacherFilter.liveItemAnswers(shared, shared, ""))
    }
}
