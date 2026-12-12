package com.lofipod.app.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Per-feed "I've seen this" timestamp. Drives the new-episodes badge on the
 * Catalog screen: any episode the app first saw after [lastVisitedAt]
 * (Episode.firstSeenMillis, else its pubDate) is "new" relative to the
 * user's last engagement with that feed. Updated when the user opens the
 * feed's EpisodesScreen (and while it stays open, as refreshes land) and
 * when the user starts an episode from the feed — not on autoplay/queue
 * advances, which say nothing about whether the user saw the list.
 */
@Entity(tableName = "feed_visit")
data class FeedVisitEntity(
    @PrimaryKey val feedUrl: String,
    val lastVisitedAt: Long
)
