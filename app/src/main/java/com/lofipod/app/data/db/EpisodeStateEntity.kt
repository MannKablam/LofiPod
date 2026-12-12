package com.lofipod.app.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Per-episode user state. Keyed by episode GUID (which we treat as stable).
 *
 * The favorite system is a single 3-state tier (replacing the old 1-5 star
 * rating + boolean isFavorite). A heart-tap cycles 0 → 1 (Excellent) → 2
 * (Most-excellent) → 0. Two tiers in the UI hit the sweet spot of "I liked
 * this" vs "this one was a standout" without the visual weight of a 5-star row.
 */
@Entity(tableName = "episode_state")
data class EpisodeStateEntity(
    @PrimaryKey val guid: String,
    val feedUrl: String,
    val title: String,
    val audioUrl: String,
    val artworkUrl: String?,
    /** 0 = none, 1 = Excellent, 2 = Most-excellent. */
    val favoriteTier: Int = 0,
    /**
     * Where the playhead IS — the resume point. Deliberately volatile:
     * every save tick, pause, replay and seek rewrites it, so it says
     * nothing about how much of the episode the listener has heard. That
     * question belongs to [furthestMs] and [completedAt], which no
     * playhead write ever touches.
     */
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val lastPlayedMillis: Long = 0L,
    val cumulativeListenMs: Long = 0L,
    /**
     * **Deprecated as of v0.6.11.** EQ override moved to the podcast level
     * (`podcast_state.eqDisabled`). Column kept on the schema so old backups
     * round-trip cleanly and so the v16 → v17 migration's source data isn't
     * destroyed; no code reads it. Safe to ignore on new code paths.
     */
    val eqDisabled: Boolean = false,
    /**
     * Epoch ms when the episode was archived. 0 = not archived. Archived
     * episodes are filtered out of the per-podcast Episodes list by default
     * but still surface in the My-Lists Excellent / Most-excellent tabs so
     * favorited content never disappears on the user. The auto-archive sweep
     * sets this for played episodes whose lastPlayedMillis is older than the
     * configured grace period.
     */
    val archivedAt: Long = 0L,
    /**
     * Per-episode EQ override (CSV of band gains in dB). Null = inherit
     * from the podcast (`podcast_state.eqBandsCsvOverride`); non-null = a
     * one-off branch for this single episode. Set by the "Use a one-off
     * EQ for this episode" toggle in the EQ screen — useful for guest-
     * heavy episodes whose tonal balance doesn't match the podcast's
     * usual host-tuned EQ.
     *
     * (Briefly deprecated in v0.6.11 when EQ moved to podcast-level; the
     * v0.6.12 reshape brings it back as the override layer.)
     */
    val eqBandsCsvOverride: String? = null,
    /**
     * Furthest point (media ms) the listener has genuinely REACHED — a
     * high-water mark that only ever rises, except through an explicit
     * "Mark as unplayed" (or an Undo restoring a captured value). Raised
     * during playback by PlaybackService's
     * [com.lofipod.app.player.FurthestTracker], which credits continuous
     * listening only: backward seeks never lower it, and an accidental
     * forward jump only counts once the listener keeps listening at the
     * landing point for 30 s. Every completion lifts it to the duration;
     * a backup restore MAX-merges it. Capped at [durationMs] when known.
     * Written only through targeted MAX / latch UPDATEs, never a REPLACE.
     *
     * Exists because "how far did I get" used to be read off [positionMs],
     * which a replay, a cold-start restore, a car reconnect or one stray
     * scrubber tap silently overwrote (v22 -> v23 migration; backfilled
     * from the old position, the playback checkpoints and, once, the
     * replay heatmap).
     */
    val furthestMs: Long = 0L,
    /**
     * Epoch ms when the episode was first completed; 0 = never. THE
     * durable "played" flag — every surface (episode list styling, the
     * hide-played filter, auto-archive, auto-download expiry, autoplay
     * skip lists, Metrics, resume-from-zero) reads `completedAt > 0`.
     * Set by a natural STATE_ENDED, the end-wedge forced end, and the
     * mark-played actions; cleared only by "Mark as unplayed". Replaying
     * a finished episode moves [positionMs] but never un-finishes it.
     */
    val completedAt: Long = 0L,
)

object FavoriteTier {
    const val NONE = 0
    const val EXCELLENT = 1
    const val MOST_EXCELLENT = 2
}
