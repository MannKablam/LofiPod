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
     * Distinct preachers in order of FIRST appearance (the pack's own
     * order — canonical passage order for the John pack, so the chips read
     * like a table of contents), each with its item count. Items with no
     * speaker are not a preacher: they get no chip and are never hidden.
     */
    fun preachersOf(speakers: Iterable<String?>): List<Preacher> {
        val counts = LinkedHashMap<String, Int>()
        for (s in speakers) {
            val name = normalize(s) ?: continue
            counts[name] = (counts[name] ?: 0) + 1
        }
        return counts.map { (name, n) -> Preacher(name, n) }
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
     * episode has no state row yet).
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
    ): CanonCandidate? = candidates.firstOrNull { c ->
        val packId = c.packId ?: return@firstOrNull true
        if (!isPackContext(c.playFeedUrl, packId)) return@firstOrNull true
        isVisible(c.speaker, hiddenForPack(packId))
    }
}
