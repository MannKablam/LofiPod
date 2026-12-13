package com.lofipod.app.data

/**
 * The rules behind per-preacher visibility in multi-preacher kabod packs
 * (v0.11.8: the Gospel of John pack runs several preachers through one
 * canonical-order series, and a listener may only want some of them).
 *
 * Lives in one Android-free object so the Episodes screen chips, the
 * Settings store and the player's autoplay all apply the SAME rule, and
 * so the JVM tests reach every branch. Speakers come from
 * `Episode.speaker` / `episode_kabod.speaker` (item `kabod:speaker`, else
 * the channel's — see KabodPackParser.applyChannelSpeaker).
 *
 * Hidden preachers are stored by NAME per pack feedUrl (Settings key
 * `hidden_speakers_json`). Two consequences are handled here rather than
 * at every call site:
 *  - A name that no longer appears in the pack (renamed in a content
 *    update) is simply ignored — [effectiveHidden] only returns names the
 *    pack still has, and [withSpeakerHidden] prunes such orphans on the
 *    next toggle.
 *  - A pack that is (or became) single-preacher never filters anything:
 *    there are no chips to undo a hide with, so a leftover hidden name
 *    would silently empty the list and stall autoplay.
 */
object PreacherFilter {

    /** One preacher chip: display name + how many pack items are theirs. */
    data class Preacher(val name: String, val count: Int)

    /** Trimmed speaker name, or null for "no speaker stated". */
    fun normalize(speaker: String?): String? = speaker?.trim()?.takeIf { it.isNotEmpty() }

    /** Synthetic feed URL of a kabod pack — same scheme KabodAssetLoader uses. */
    fun packFeedUrl(packId: String): String = "kabod://$packId"

    /**
     * Preachers whose chip always leads, in this order, in every pack they
     * appear in. Paul Twiss is the listener's own pastor (user direction,
     * v0.11.10).
     */
    val PINNED_FIRST: List<String> = listOf("Paul Twiss")

    /**
     * Distinct preachers, each with its item count: [PINNED_FIRST] names the
     * pack contains lead, then everyone else in order of FIRST appearance
     * (the pack's own order — canonical passage order for the gospel packs,
     * so the chips read like a table of contents). Items with no speaker are
     * not a preacher: they get no chip and are never hidden.
     */
    fun preachersOf(speakers: Iterable<String?>): List<Preacher> {
        val counts = LinkedHashMap<String, Int>()
        for (s in speakers) {
            val name = normalize(s) ?: continue
            counts[name] = (counts[name] ?: 0) + 1
        }
        val pinned = PINNED_FIRST.mapNotNull { name -> counts[name]?.let { Preacher(name, it) } }
        val rest = counts.filterKeys { it !in PINNED_FIRST }.map { (name, n) -> Preacher(name, n) }
        return pinned + rest
    }

    /** Chips (and every hidden-preacher rule) apply only past one preacher. */
    fun isMultiPreacher(preachers: List<Preacher>): Boolean = preachers.size > 1

    /**
     * The hidden names that actually apply to a pack: empty for a
     * single-preacher pack, and only names the pack still contains.
     * Insertion order follows [preachers].
     */
    fun effectiveHidden(preachers: List<Preacher>, stored: Set<String>?): Set<String> {
        if (stored.isNullOrEmpty() || !isMultiPreacher(preachers)) return emptySet()
        return preachers.mapNotNullTo(LinkedHashSet()) { p -> p.name.takeIf { it in stored } }
    }

    /** Visible = no speaker stated, or a speaker not in [hidden]. */
    fun isVisible(speaker: String?, hidden: Set<String>): Boolean {
        if (hidden.isEmpty()) return true
        val name = normalize(speaker) ?: return true
        return name !in hidden
    }

    /** Every preacher of a multi-preacher pack is hidden (the empty-state case). */
    fun allHidden(preachers: List<Preacher>, hidden: Set<String>): Boolean =
        isMultiPreacher(preachers) && preachers.all { it.name in hidden }

    /**
     * The stored map after hiding / showing [speaker] in [feedUrl]. Only
     * HIDDEN names are stored; removing a feed's last hidden name removes
     * the feed's key, so an absent key always means "all visible".
     * [keepOnly], when given (the pack's current preacher names), first
     * drops orphaned names left by a rename. Other feeds are untouched.
     */
    fun withSpeakerHidden(
        stored: Map<String, Set<String>>,
        feedUrl: String,
        speaker: String,
        hide: Boolean,
        keepOnly: Collection<String>? = null,
    ): Map<String, Set<String>> {
        val name = normalize(speaker) ?: return stored
        val current = LinkedHashSet(stored[feedUrl].orEmpty())
        if (keepOnly != null) current.retainAll(keepOnly.toSet())
        if (hide) current.add(name) else current.remove(name)
        val out = LinkedHashMap(stored)
        if (current.isEmpty()) out.remove(feedUrl) else out[feedUrl] = current
        return out
    }

    /**
     * Long-press on a chip (v0.11.10): show only [speaker] in [feedUrl] by
     * hiding every other name in [preacherNames] (the pack's current
     * preachers). If that is already the state, long-pressing the same chip
     * again shows everyone. A no-op for a single-preacher pack or a name the
     * pack doesn't have.
     */
    fun withOnly(
        stored: Map<String, Set<String>>,
        feedUrl: String,
        speaker: String,
        preacherNames: Collection<String>,
    ): Map<String, Set<String>> {
        val name = normalize(speaker) ?: return stored
        val names = preacherNames.mapNotNullTo(LinkedHashSet()) { normalize(it) }
        if (names.size < 2 || name !in names) return stored
        val others = names - name
        val current = stored[feedUrl].orEmpty().filterTo(LinkedHashSet()) { it in names }
        val out = LinkedHashMap(stored)
        if (current == others) out.remove(feedUrl) else out[feedUrl] = LinkedHashSet(others)
        return out
    }

    /** The stored map with [feedUrl]'s hidden set cleared ("Show all"). */
    fun withAllShown(stored: Map<String, Set<String>>, feedUrl: String): Map<String, Set<String>> =
        if (feedUrl !in stored) stored else LinkedHashMap(stored).apply { remove(feedUrl) }

    /**
     * True when an episode carrying a kabod row of [packId] is being played
     * (or listed) AS a part of that pack. A sermon cross-listed in a feed
     * and a pack shares one guid (spec amendment A1), so the kabod-only
     * behaviours — part-order autoplay, canon yielding to it, hidden-
     * preacher skips — must not leak into the feed's own context. Unknown
     * origin (legacy MediaItem without the feed extra and no state row)
     * keeps the pre-A1 behaviour: treat it as the pack.
     */
    fun isPackContext(playedFromFeedUrl: String?, packId: String): Boolean =
        playedFromFeedUrl == null || playedFromFeedUrl == packFeedUrl(packId)

    /**
     * The feed the most recently STARTED play ran under (Settings key
     * `last_play_feed`, written by every PlayerController.playEpisode). A
     * cross-listed sermon's episode_state.feedUrl keeps whichever feed
     * created the row (A1) and is deliberately never rewritten — feed
     * lists, auto-archive and Metrics group on it — so this one record is
     * what lets a cold-start restore come back in the context the listener
     * was actually in.
     */
    data class PlayedFrom(val guid: String, val feedUrl: String)

    /**
     * `<guid length>:<guid><feedUrl>` — length-prefixed so no character a
     * guid or URL may contain can break the split.
     */
    fun encodePlayedFrom(p: PlayedFrom): String = "${p.guid.length}:${p.guid}${p.feedUrl}"

    /** Inverse of [encodePlayedFrom]; null for absent or malformed values. */
    fun decodePlayedFrom(raw: String?): PlayedFrom? {
        if (raw.isNullOrEmpty()) return null
        val colon = raw.indexOf(':')
        if (colon <= 0) return null
        val len = raw.substring(0, colon).toIntOrNull() ?: return null
        val start = colon + 1
        // A non-empty guid AND a non-empty feed after it.
        if (len <= 0 || start + len >= raw.length) return null
        return PlayedFrom(raw.substring(start, start + len), raw.substring(start + len))
    }

    /**
     * Which feed [guid] is being played under, for the play paths that
     * rebuild an episode from its state row (retry chip, note / history
     * jumps, "Return to", cold-start restore). In order: the live
     * MediaItem's feed extra when [guid] is the loaded item ([liveGuid] /
     * [liveFeedUrl]) — what the listener actually tapped; then the
     * last-started play's record when it names [guid]; then the state
     * row's feedUrl ([stateFeedUrl], may be null).
     */
    fun playedFromFeedUrl(
        guid: String,
        liveGuid: String?,
        liveFeedUrl: String?,
        lastPlay: PlayedFrom?,
        stateFeedUrl: String?,
    ): String? {
        if (liveGuid == guid && !liveFeedUrl.isNullOrBlank()) return liveFeedUrl
        if (lastPlay != null && lastPlay.guid == guid && lastPlay.feedUrl.isNotBlank()) {
            return lastPlay.feedUrl
        }
        return stateFeedUrl
    }

    /**
     * True when the loaded item answers [playedFromFeedUrl] for [guid] by
     * itself, so a caller can skip reading the last-play record.
     */
    fun liveItemAnswers(guid: String, liveGuid: String?, liveFeedUrl: String?): Boolean =
        liveGuid == guid && !liveFeedUrl.isNullOrBlank()

    /**
     * The context a single-episode surface outside the player (the study
     * sheet) shows [guid] in: [feedUrl] from [playedFromFeedUrl] (live
     * item, then the last-play record, then the state row's feed), and
     * [inPack] when it has a kabod row ([kabodPackId]) AND that feed is the
     * pack's — the only context the kabod-only labels (Part N, the pack's
     * title and speaker as fallbacks) belong to (spec A1, the Details tab's
     * rule).
     */
    data class EpisodeContext(val feedUrl: String, val inPack: Boolean)

    fun episodeContext(
        guid: String,
        liveGuid: String?,
        liveFeedUrl: String?,
        lastPlay: PlayedFrom?,
        stateFeedUrl: String,
        kabodPackId: String?,
    ): EpisodeContext {
        val feed = playedFromFeedUrl(guid, liveGuid, liveFeedUrl, lastPlay, stateFeedUrl)
            ?.takeIf { it.isNotBlank() } ?: stateFeedUrl
        return EpisodeContext(
            feedUrl = feed,
            inPack = kabodPackId != null && isPackContext(feed, kabodPackId),
        )
    }

    /**
     * Speaker credit for the study sheet and the player's Details tab:
     * the pack item's speaker, then the pack's, then the episode's own,
     * then the channel author — except for a YouTube episode
     * ([isYouTube]) with no named speaker: a church channel's uploads
     * don't say who preached, so crediting the channel author would be a
     * guess (spec W3: "speaker = null, do not guess"). Blank values never
     * count as a credit.
     */
    fun creditedSpeaker(
        kabodSpeaker: String?,
        packSpeaker: String?,
        episodeSpeaker: String?,
        channelAuthor: String?,
        isYouTube: Boolean,
    ): String? =
        kabodSpeaker?.takeIf { it.isNotBlank() }
            ?: packSpeaker?.takeIf { it.isNotBlank() }
            ?: episodeSpeaker?.takeIf { it.isNotBlank() }
            ?: channelAuthor?.takeIf { it.isNotBlank() && !isYouTube }

    /** A pack part as the part-order walk sees it (episode_kabod row). */
    data class PartCandidate(val guid: String, val partNumber: Int?, val speaker: String?)

    /**
     * Guid of the part to play after [finishedGuid] (part [finishedPart]):
     * the lowest-numbered later part that isn't finished, exists in the
     * loaded pack ([availableGuids] — DB rows can drift from the asset
     * after a content update) and isn't by a [hidden] preacher. Null at
     * the end of the (visible) series. Unnumbered parts never qualify —
     * "next" in a numbered series only means a higher number.
     */
    fun nextPartGuid(
        parts: List<PartCandidate>,
        finishedGuid: String,
        finishedPart: Int,
        doneGuids: Set<String>,
        availableGuids: Set<String>,
        hidden: Set<String>,
    ): String? = parts
        .asSequence()
        .filter { it.partNumber != null && it.partNumber > finishedPart }
        .sortedBy { it.partNumber }
        .filter { it.guid != finishedGuid && it.guid !in doneGuids }
        .filter { it.guid in availableGuids }
        .filter { isVisible(it.speaker, hidden) }
        .firstOrNull()
        ?.guid

    /**
     * One canon-order autoplay candidate. [packId]/[speaker] come from its
     * episode_kabod row (null for plain feed episodes); [playFeedUrl] is
     * the feed it would play under (episode_state.feedUrl, null when the
     * episode has no state row yet — a pack item is then built from its
     * pack and plays as the pack's part, so the pack's rules apply).
     */
    data class CanonCandidate(
        val guid: String,
        val packId: String?,
        val speaker: String?,
        val playFeedUrl: String?,
    )

    /**
     * First candidate (already in canon order) that isn't a hidden-
     * preacher item of a pack. A candidate that would play under some
     * OTHER feed (a cross-listed sermon whose state row belongs to its
     * church feed) is that feed's episode, not the pack's, so the pack's
     * hidden set doesn't apply to it.
     */
    fun firstVisibleCanonCandidate(
        candidates: List<CanonCandidate>,
        hiddenForPack: (packId: String) -> Set<String>,
    ): CanonCandidate? = candidates.firstOrNull { isVisibleCanonCandidate(it, hiddenForPack) }

    /** [firstVisibleCanonCandidate]'s rule for one candidate. */
    fun isVisibleCanonCandidate(
        c: CanonCandidate,
        hiddenForPack: (packId: String) -> Set<String>,
    ): Boolean {
        val packId = c.packId ?: return true
        if (!isPackContext(c.playFeedUrl, packId)) return true
        return isVisible(c.speaker, hiddenForPack(packId))
    }

    /**
     * First candidate (already in canon order) that is visible AND
     * playable, with what [resolve] built for it. [resolve] returns null
     * when nothing can be played for a candidate (no state row, not in its
     * pack or any loaded feed); such a candidate is handed to
     * [onUnplayable] and passed over for the next one instead of ending
     * the advance. Hidden-preacher candidates are skipped without being
     * resolved. Null when no candidate qualifies.
     */
    inline fun <T : Any> firstPlayableCanonCandidate(
        candidates: List<CanonCandidate>,
        noinline hiddenForPack: (packId: String) -> Set<String>,
        onUnplayable: (CanonCandidate) -> Unit,
        resolve: (CanonCandidate) -> T?,
    ): Pair<CanonCandidate, T>? {
        for (c in candidates) {
            if (!isVisibleCanonCandidate(c, hiddenForPack)) continue
            val playable = resolve(c)
            if (playable != null) return c to playable
            onUnplayable(c)
        }
        return null
    }
}
