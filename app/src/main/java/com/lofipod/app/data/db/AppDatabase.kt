package com.lofipod.app.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import android.content.Context
import kotlinx.coroutines.flow.Flow

@Dao
interface EpisodeStateDao {

    @Query("SELECT * FROM episode_state WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): EpisodeStateEntity?

    /** Drop the rows of [guids] that hold no listening (episodes the app
     *  hides, see [com.lofipod.app.data.HiddenEpisodes]: a heart, a queue
     *  snapshot's sibling or a failed tap on a dead link). A row with any
     *  listening time is kept. Keep [guids] under 999. */
    @Query("DELETE FROM episode_state WHERE guid IN (:guids) AND cumulativeListenMs = 0")
    suspend fun deleteUnlistenedFor(guids: List<String>)

    @Query("SELECT * FROM episode_state WHERE guid = :guid LIMIT 1")
    fun observe(guid: String): Flow<EpisodeStateEntity?>

    /**
     * Most recently played episode (by `lastPlayedMillis`). Used by the
     * cold-start restore path in `PlayerController.restoreLastEpisodeIfNeeded`
     * so reopening the app surfaces the last episode the user was on,
     * paused at its saved position. Excludes rows that have never been
     * played (lastPlayedMillis == 0).
     */
    @Query("SELECT * FROM episode_state WHERE lastPlayedMillis > 0 ORDER BY lastPlayedMillis DESC LIMIT 1")
    suspend fun mostRecentlyPlayed(): EpisodeStateEntity?

    /** All episodes at exactly this favorite tier (1 = Excellent, 2 = Most-excellent). */
    @Query("SELECT * FROM episode_state WHERE favoriteTier = :tier ORDER BY lastPlayedMillis DESC")
    fun observeAtTier(tier: Int): Flow<List<EpisodeStateEntity>>

    /** All hearted episodes regardless of tier — descending by tier then recency. */
    @Query("SELECT * FROM episode_state WHERE favoriteTier > 0 ORDER BY favoriteTier DESC, lastPlayedMillis DESC")
    fun observeAllHearted(): Flow<List<EpisodeStateEntity>>

    @Query("SELECT * FROM episode_state")
    suspend fun getAll(): List<EpisodeStateEntity>

    @Query("SELECT * FROM episode_state WHERE guid IN (:guids)")
    suspend fun getByGuids(guids: List<String>): List<EpisodeStateEntity>

    /**
     * Live rows for one feed — the Episodes list observes this so a row
     * flips to Finished (or its "Reached" line advances) while the user is
     * looking at it, instead of only on the next screen entry. Room
     * re-runs it on any episode_state write (table-level invalidation),
     * so while something plays each 10 s save tick costs one scan of a
     * few thousand narrow rows at most — cheap, and off the main thread.
     */
    @Query("SELECT * FROM episode_state WHERE feedUrl = :feedUrl")
    fun observeForFeed(feedUrl: String): Flow<List<EpisodeStateEntity>>

    /**
     * Whole-entity REPLACE. Restricted to callers that genuinely own every
     * column at that instant (Backup import, inside its merge
     * transaction). UI flags and new-row creation must NOT use it: a
     * read-modify-write REPLACE races the service's IO-pool position /
     * furthest / completion writes and can put back stale values — use
     * [insertIfAbsent] plus a targeted UPDATE instead.
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: EpisodeStateEntity)

    /**
     * Create the row only when none exists (INSERT OR IGNORE). The
     * lost-update-proof way to "make sure a row is there" before a
     * targeted UPDATE: an existing row is never rewritten, so no writer
     * can clobber positionMs / furthestMs / completedAt with a snapshot it
     * read a moment earlier. Returns the rowid, or -1 when it existed.
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(state: EpisodeStateEntity): Long

    /**
     * Raise the furthest-reached mark to [ms] (capped at the stored
     * duration when known). MAX semantics: never lowers the mark, so a
     * stale or out-of-order write is harmless. Fed by FurthestTracker's
     * credited listening and the one-time heat backfill.
     */
    @Query(
        "UPDATE episode_state SET furthestMs = MAX(furthestMs, " +
            "CASE WHEN durationMs > 0 AND :ms > durationMs THEN durationMs ELSE :ms END) " +
            "WHERE guid = :guid"
    )
    suspend fun raiseFurthest(guid: String, ms: Long)

    /** Current furthest mark for [guid]; null when the row is absent. */
    @Query("SELECT furthestMs FROM episode_state WHERE guid = :guid LIMIT 1")
    suspend fun furthestOf(guid: String): Long?

    /**
     * Latch completion: completedAt is set only if it was 0 (the FIRST
     * completion's time is kept), furthest becomes the duration (a
     * completed episode was reached to its end — even if a VBR file's
     * live duration came in shorter than an earlier estimate), and a
     * known [dur] (> 0) refreshes durationMs. Pass dur = 0 when the
     * duration is unknown — the stored one (if any) is then used for the
     * furthest mark and left untouched. Never moves positionMs: "played"
     * no longer depends on where the playhead sits. (SQLite evaluates
     * every SET expression against the pre-update row, so the CASE on
     * durationMs reads the old value.)
     */
    @Query(
        "UPDATE episode_state SET " +
            "completedAt = CASE WHEN completedAt > 0 THEN completedAt ELSE :now END, " +
            "furthestMs = CASE WHEN :dur > 0 THEN :dur ELSE MAX(furthestMs, durationMs) END, " +
            "durationMs = CASE WHEN :dur > 0 THEN :dur ELSE durationMs END " +
            "WHERE guid = :guid"
    )
    suspend fun markCompleted(guid: String, now: Long, dur: Long)

    /**
     * "Mark as unplayed": forget completion AND the furthest mark, and put
     * the playhead back at the start. The only writer allowed to lower
     * furthestMs. lastPlayedMillis is deliberately untouched — stamping it
     * would make the row the cold-start restore target and reset its
     * auto-download idle clock for an action that involved no listening.
     */
    @Query("UPDATE episode_state SET positionMs = 0, furthestMs = 0, completedAt = 0 WHERE guid = :guid")
    suspend fun clearProgress(guid: String)

    /**
     * Undo support: put back every progress column exactly as captured
     * before a mark-played / mark-unplayed action.
     */
    @Query(
        "UPDATE episode_state SET positionMs = :pos, durationMs = :dur, " +
            "lastPlayedMillis = :lastPlayed, furthestMs = :furthest, completedAt = :completedAt " +
            "WHERE guid = :guid"
    )
    suspend fun restoreProgress(
        guid: String,
        pos: Long,
        dur: Long,
        lastPlayed: Long,
        furthest: Long,
        completedAt: Long,
    )

    /**
     * Neutralize only the recency signal (cold-start restore target)
     * while keeping the resume point, furthest mark and completion. Used
     * when a device file leaves the list.
     */
    @Query("UPDATE episode_state SET lastPlayedMillis = 0 WHERE guid = :guid")
    suspend fun clearLastPlayed(guid: String)

    @Query("UPDATE episode_state SET favoriteTier = :tier WHERE guid = :guid")
    suspend fun setFavoriteTier(guid: String, tier: Int)

    @Query("UPDATE episode_state SET eqDisabled = :disabled WHERE guid = :guid")
    suspend fun setEqDisabled(guid: String, disabled: Boolean)

    /** Set or clear the per-episode EQ band override (CSV of dB gains, or null). */
    @Query("UPDATE episode_state SET eqBandsCsvOverride = :csv WHERE guid = :guid")
    suspend fun setEqBandsCsvOverride(guid: String, csv: String?)

    @Query("UPDATE episode_state SET archivedAt = :archivedAt WHERE guid = :guid")
    suspend fun setArchivedAt(guid: String, archivedAt: Long)

    /**
     * Auto-archive sweep. Selects rows for [feedUrl] that:
     *  - are completed (the durable completedAt flag — a later replay
     *    that moved the playhead does not un-finish them),
     *  - have not been finished OR touched since [olderThan] (scalar
     *    max(completedAt, lastPlayedMillis): a mark-played row that was
     *    never listened to still ages out from its completion time, and a
     *    re-listen pushes the archive back like it always did),
     *  - and are not already archived.
     *
     * Returns the GUIDs so callers can archive, clean up downloads or
     * refresh UI without re-querying.
     */
    @Query(
        "SELECT guid FROM episode_state WHERE feedUrl = :feedUrl " +
            "AND archivedAt = 0 " +
            "AND completedAt > 0 " +
            "AND max(completedAt, lastPlayedMillis) < :olderThan"
    )
    suspend fun guidsEligibleForAutoArchive(feedUrl: String, olderThan: Long): List<String>

    @Query(
        "UPDATE episode_state SET archivedAt = :now WHERE guid IN (:guids) AND archivedAt = 0"
    )
    suspend fun bulkArchive(guids: List<String>, now: Long)

    /**
     * Playhead write: "where the listener IS". Overwrites positionMs (and
     * durationMs / lastPlayedMillis) unconditionally — by design, since a
     * rewind or replay legitimately moves the resume point backward. It
     * never touches furthestMs or completedAt: how much of the episode has
     * been heard is not a function of where the playhead happens to sit.
     */
    @Query(
        "UPDATE episode_state SET positionMs = :pos, durationMs = :dur, " +
            "lastPlayedMillis = :now, cumulativeListenMs = cumulativeListenMs + :listenDelta " +
            "WHERE guid = :guid"
    )
    suspend fun updatePosition(guid: String, pos: Long, dur: Long, now: Long, listenDelta: Long)
}

@Dao
interface PodcastSourceDao {

    @Query("SELECT * FROM podcast_source ORDER BY addedAtMillis ASC")
    fun observeAll(): Flow<List<PodcastSourceEntity>>

    @Query("SELECT * FROM podcast_source ORDER BY addedAtMillis ASC")
    suspend fun getAll(): List<PodcastSourceEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(entries: List<PodcastSourceEntity>)

    @Query("DELETE FROM podcast_source WHERE feedUrl = :feedUrl")
    suspend fun remove(feedUrl: String)

    @Query("DELETE FROM podcast_source")
    suspend fun clear()
}

@Dao
interface PlaybackCheckpointDao {

    @Insert
    suspend fun insert(checkpoint: PlaybackCheckpointEntity): Long

    @Query("SELECT * FROM playback_checkpoint ORDER BY recordedAt DESC")
    suspend fun getAll(): List<PlaybackCheckpointEntity>

    @Query("SELECT * FROM playback_checkpoint WHERE guid = :guid ORDER BY recordedAt DESC LIMIT :limit")
    suspend fun recentForEpisode(guid: String, limit: Int = 50): List<PlaybackCheckpointEntity>

    @Query("DELETE FROM playback_checkpoint WHERE id = :id")
    suspend fun delete(id: Long)

    /** Keep only the most-recent [keepCount] rows globally. Called after each insert. */
    @Query(
        "DELETE FROM playback_checkpoint WHERE id NOT IN (" +
            "SELECT id FROM playback_checkpoint ORDER BY recordedAt DESC LIMIT :keepCount" +
            ")"
    )
    suspend fun pruneToCount(keepCount: Int)

    @Query("DELETE FROM playback_checkpoint")
    suspend fun clear()

    @Query("SELECT COUNT(*) FROM playback_checkpoint")
    suspend fun count(): Int
}

@Dao
interface EpisodeNoteEntryDao {

    // Newest-first so the most recent note surfaces at the top of the
    // Player's Notes tab and the per-episode Notes screen, matching the
    // global notes browser.
    @Query("SELECT * FROM episode_note_entry WHERE guid = :guid ORDER BY createdAt DESC")
    fun observeForEpisode(guid: String): Flow<List<EpisodeNoteEntryEntity>>

    @Query("SELECT * FROM episode_note_entry WHERE guid = :guid ORDER BY createdAt ASC")
    suspend fun getForEpisode(guid: String): List<EpisodeNoteEntryEntity>

    @Query("SELECT * FROM episode_note_entry ORDER BY createdAt DESC")
    suspend fun getAll(): List<EpisodeNoteEntryEntity>

    // `guid DESC` is a tie-break, not decoration: the primary key is
    // (guid, createdAt), so two notes on different episodes CAN share a
    // createdAt. The global notes browser pages with [getOlderThan] off
    // the last row of this list, and keyset paging is only gap- and
    // repeat-free when every page walks the same TOTAL order.
    @Query("SELECT * FROM episode_note_entry ORDER BY createdAt DESC, guid DESC LIMIT :limit OFFSET :offset")
    suspend fun getMostRecent(limit: Int, offset: Int = 0): List<EpisodeNoteEntryEntity>

    /**
     * Keyset page for the global notes browser (v0.11.6): the [limit]
     * newest notes strictly AFTER the cursor note ([beforeCreatedAt],
     * [beforeGuid]) in the browser's (createdAt DESC, guid DESC) order.
     *
     * Replaces OFFSET paging there. An offset counts rows, so any note
     * written or deleted while the browser is open (Player auto-snapshot,
     * promotion auto-notes, this screen's own bulk delete) shifted every
     * later page by one: a repeated row (= a duplicate LazyColumn key,
     * which crashes) or a silently skipped one. The cursor names a row
     * instead, so inserts above it and deletes anywhere can't move what
     * the next page returns.
     */
    @Query(
        "SELECT * FROM episode_note_entry " +
            "WHERE createdAt < :beforeCreatedAt " +
            "OR (createdAt = :beforeCreatedAt AND guid < :beforeGuid) " +
            "ORDER BY createdAt DESC, guid DESC LIMIT :limit"
    )
    suspend fun getOlderThan(
        beforeCreatedAt: Long,
        beforeGuid: String,
        limit: Int,
    ): List<EpisodeNoteEntryEntity>

    @Query("SELECT COUNT(*) FROM episode_note_entry WHERE createdAt >= :since")
    suspend fun countSince(since: Long): Int

    @Query(
        "SELECT * FROM episode_note_entry WHERE text LIKE '%' || :query || '%' " +
            "ORDER BY createdAt DESC LIMIT :limit"
    )
    suspend fun search(query: String, limit: Int = 200): List<EpisodeNoteEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: EpisodeNoteEntryEntity)

    @Query("DELETE FROM episode_note_entry WHERE guid = :guid AND createdAt = :createdAt")
    suspend fun delete(guid: String, createdAt: Long)
}

@Dao
interface QueueEntryDao {

    @Query("SELECT * FROM queue_entry ORDER BY position ASC")
    fun observeAll(): Flow<List<QueueEntryEntity>>

    @Query("SELECT * FROM queue_entry ORDER BY position ASC")
    suspend fun getAll(): List<QueueEntryEntity>

    @Query("SELECT * FROM queue_entry WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): QueueEntryEntity?

    /**
     * Lowest-position entry whose [QueueEntryEntity.guid] is not in [excludingGuids].
     * Used to find "what to auto-play next" — pass the just-finished guid so we don't
     * pick it again.
     */
    @Query("SELECT * FROM queue_entry WHERE guid NOT IN (:excludingGuids) ORDER BY position ASC LIMIT 1")
    suspend fun nextAfter(excludingGuids: List<String>): QueueEntryEntity?

    @Query("SELECT MAX(position) FROM queue_entry")
    suspend fun maxPosition(): Long?

    @Query("SELECT COUNT(*) FROM queue_entry")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: QueueEntryEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<QueueEntryEntity>)

    @Query("DELETE FROM queue_entry WHERE guid = :guid")
    suspend fun remove(guid: String)

    /** Remove every entry for [guids] (hidden episodes); keep it under 999. */
    @Query("DELETE FROM queue_entry WHERE guid IN (:guids)")
    suspend fun removeAll(guids: List<String>)

    @Query("DELETE FROM queue_entry")
    suspend fun clear()

    @Query("UPDATE queue_entry SET position = :position WHERE guid = :guid")
    suspend fun setPosition(guid: String, position: Long)
}

@Dao
interface FeedVisitDao {

    @Query("SELECT * FROM feed_visit")
    fun observeAll(): Flow<List<FeedVisitEntity>>

    @Query("SELECT lastVisitedAt FROM feed_visit WHERE feedUrl = :feedUrl LIMIT 1")
    suspend fun lastVisitedAt(feedUrl: String): Long?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: FeedVisitEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(entries: List<FeedVisitEntity>)

    @Query("INSERT OR IGNORE INTO feed_visit(feedUrl, lastVisitedAt) VALUES(:feedUrl, :ts)")
    suspend fun seedIfMissing(feedUrl: String, ts: Long)
}

@Dao
interface PodcastStateDao {

    @Query("SELECT * FROM podcast_state WHERE feedUrl = :feedUrl LIMIT 1")
    suspend fun get(feedUrl: String): PodcastStateEntity?

    @Query("SELECT * FROM podcast_state WHERE feedUrl = :feedUrl LIMIT 1")
    fun observe(feedUrl: String): Flow<PodcastStateEntity?>

    @Query("SELECT * FROM podcast_state")
    suspend fun getAll(): List<PodcastStateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(state: PodcastStateEntity)

    /**
     * Set [defaultSpeed] for [feedUrl], creating the row if it doesn't exist
     * yet. Two-step (upsert + update) so the per-podcast default-speed UI
     * doesn't need to know whether a row exists first.
     */
    @Query("UPDATE podcast_state SET defaultSpeed = :speed WHERE feedUrl = :feedUrl")
    suspend fun setDefaultSpeed(feedUrl: String, speed: Float?)

    /**
     * Insert a row with default values for [feedUrl] if one doesn't already
     * exist. Used by the per-podcast setters below to guarantee the row is
     * present before issuing the targeted UPDATE.
     */
    @Query(
        "INSERT OR IGNORE INTO podcast_state(feedUrl, defaultSpeed, eqDisabled, eqBandsCsvOverride) " +
            "VALUES(:feedUrl, NULL, 0, NULL)"
    )
    suspend fun ensureRow(feedUrl: String)

    /** Set the per-podcast "disable EQ" flag. Caller should [ensureRow] first. */
    @Query("UPDATE podcast_state SET eqDisabled = :disabled WHERE feedUrl = :feedUrl")
    suspend fun setEqDisabled(feedUrl: String, disabled: Boolean)

    /** Set the per-podcast EQ band override (CSV of dB gains, or null to clear). */
    @Query("UPDATE podcast_state SET eqBandsCsvOverride = :csv WHERE feedUrl = :feedUrl")
    suspend fun setEqBandsCsvOverride(feedUrl: String, csv: String?)
}

@Dao
interface EpisodeScriptureDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: EpisodeScriptureEntity)

    /** Batch upsert in one transaction — the scripture tagger writes a
     *  whole fetch's hits at once instead of one transaction per row. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<EpisodeScriptureEntity>)

    @Query("SELECT * FROM episode_scripture WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): EpisodeScriptureEntity?

    /** Rows for many guids at once. Callers chunk [guids] below SQLite's
     *  999 bound-variable limit. */
    @Query("SELECT * FROM episode_scripture WHERE guid IN (:guids)")
    suspend fun getByGuids(guids: List<String>): List<EpisodeScriptureEntity>

    @Query("SELECT * FROM episode_scripture WHERE guid = :guid LIMIT 1")
    fun observe(guid: String): Flow<EpisodeScriptureEntity?>

    @Query("DELETE FROM episode_scripture WHERE guid = :guid")
    suspend fun delete(guid: String)

    /** Drop the regex-tagged rows of [guids] (episodes the app hides, see
     *  [com.lofipod.app.data.HiddenEpisodes]); kabod rows stay. One
     *  statement; keep [guids] under SQLite's 999 bound-variable limit. */
    @Query("DELETE FROM episode_scripture WHERE source LIKE 'rss-%' AND guid IN (:guids)")
    suspend fun deleteRssTaggedFor(guids: List<String>)

    /** Drop every RSS-tagged row so a re-tag run can re-populate them
     *  with updated rules. Kabod-sourced rows are preserved (they're
     *  authoritative — pulled from the pack's structured metadata). */
    @Query("DELETE FROM episode_scripture WHERE source LIKE 'rss-%'")
    suspend fun deleteAllRssTagged()

    @Query("SELECT * FROM episode_scripture")
    suspend fun getAll(): List<EpisodeScriptureEntity>

    /** Set of distinct canonical book names that have at least one tagged
     *  episode. Drives the gray-out behaviour of the book grid in the
     *  canon-browse screen. */
    @Query("SELECT DISTINCT book FROM episode_scripture")
    fun observeBooksWithCoverage(): Flow<List<String>>

    @Query("SELECT DISTINCT book FROM episode_scripture")
    suspend fun booksWithCoverage(): List<String>

    /** Episodes covering the given book, optionally filtered to a chapter
     *  range. Joined with episode_state for pubDate sorting; the caller
     *  decides whether to display archived ones. */
    @Query(
        "SELECT * FROM episode_scripture " +
            "WHERE book = :book " +
            "ORDER BY COALESCE(startCh, 999), COALESCE(startV, 999)"
    )
    suspend fun forBook(book: String): List<EpisodeScriptureEntity>

    /** Distinct chapters with at least one tagged episode in the given
     *  book. Drives the chapter grid's gray-out behaviour. */
    @Query(
        "SELECT DISTINCT startCh FROM episode_scripture " +
            "WHERE book = :book AND startCh IS NOT NULL"
    )
    suspend fun coveredChaptersIn(book: String): List<Int>

    /** Distinct verses (start verses) with at least one tagged episode
     *  in the given book/chapter. Drives the verse grid's gray-out. */
    @Query(
        "SELECT DISTINCT startV FROM episode_scripture " +
            "WHERE book = :book AND startCh = :ch AND startV IS NOT NULL"
    )
    suspend fun coveredVersesIn(book: String, ch: Int): List<Int>

    /** Episodes covering a specific verse (or range that includes it).
     *  Used by the verse-detail screen and the smart-queue resolver. */
    @Query(
        "SELECT * FROM episode_scripture " +
            "WHERE book = :book AND startCh <= :ch " +
            "AND (endCh IS NULL OR endCh >= :ch) " +
            "AND (startV IS NULL OR startV <= :v) " +
            "AND (endV IS NULL OR endV >= :v) " +
            "ORDER BY startCh, COALESCE(startV, 0)"
    )
    suspend fun coveringVerse(book: String, ch: Int, v: Int): List<EpisodeScriptureEntity>

    /**
     * Smart-queue resolver: given a current passage, find the next
     * episode in canonical order whose start passage is strictly after
     * (currentCh, currentV). Excludes the current episode by guid.
     *
     * Excluded feeds (the user's per-feed canon-browse filter) are
     * applied at the caller level — DAO returns everything, caller
     * filters.
     *
     * Already-completed episodes (durable episode_state.completedAt) are
     * skipped, the same rule feed-next and kabod part order apply: canon
     * autoplay must never restart a sermon the listener has finished.
     * LEFT JOIN so a never-played passage (no episode_state row yet)
     * still qualifies.
     */
    @Query(
        "SELECT s.* FROM episode_scripture s " +
            "LEFT JOIN episode_state e ON e.guid = s.guid " +
            "WHERE s.book = :book " +
            "AND s.guid != :excludeGuid " +
            "AND (s.startCh > :ch OR (s.startCh = :ch AND COALESCE(s.startV, 0) > :v)) " +
            "AND COALESCE(e.completedAt, 0) = 0 " +
            "ORDER BY s.startCh, COALESCE(s.startV, 0) " +
            "LIMIT 1"
    )
    suspend fun nextInCanon(
        book: String,
        ch: Int,
        v: Int,
        excludeGuid: String,
    ): EpisodeScriptureEntity?

    /**
     * [nextInCanon] as a PAGE of candidates, for canon autoplay that must
     * skip hidden-preacher pack items (v0.11.8). A single LIMIT 1 result
     * can't be re-queried past a skipped candidate: in a multi-preacher
     * pack several sermons start on the same verse, so "strictly after
     * the skipped one's position" would also skip its visible siblings.
     *
     * Same WHERE / ORDER as [nextInCanon] plus `guid` as a total-order
     * tiebreak, and a keyset cursor: the first page passes
     * [afterGuid] = null (`guid > NULL` is never true, so the position
     * test alone applies — strictly after (ch, v)); later pages pass the
     * previous page's last row as (startCh, COALESCE(startV, 0), guid),
     * which resumes exactly behind it, same-position siblings included.
     */
    @Query(
        "SELECT s.* FROM episode_scripture s " +
            "LEFT JOIN episode_state e ON e.guid = s.guid " +
            "WHERE s.book = :book " +
            "AND s.guid != :excludeGuid " +
            "AND (s.startCh > :ch " +
            "OR (s.startCh = :ch AND COALESCE(s.startV, 0) > :v) " +
            "OR (s.startCh = :ch AND COALESCE(s.startV, 0) = :v AND s.guid > :afterGuid)) " +
            "AND COALESCE(e.completedAt, 0) = 0 " +
            "ORDER BY s.startCh, COALESCE(s.startV, 0), s.guid " +
            "LIMIT :limit"
    )
    suspend fun nextInCanonPage(
        book: String,
        ch: Int,
        v: Int,
        afterGuid: String?,
        excludeGuid: String,
        limit: Int,
    ): List<EpisodeScriptureEntity>
}

@Dao
interface AutoDownloadDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: AutoDownloadEntity)

    @Query("SELECT * FROM auto_download WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): AutoDownloadEntity?

    @Query("DELETE FROM auto_download WHERE guid = :guid")
    suspend fun delete(guid: String)

    /**
     * GUIDs of auto-download rows whose corresponding episode has finished
     * playing (durable completedAt) AND hasn't been finished or engaged
     * with for [cutoffMs] milliseconds — the clock is the later of the
     * completion and the last playback tick, so a re-listen keeps the
     * file around for another TTL. Drives the 1-hour-after-finished
     * expiration sweep. Inner-join on episode_state so a leaked
     * auto_download row without a matching episode_state never blocks the
     * result (we'd never expire what we can't see). Exactly complementary
     * to [expiringUnfinishedGuids] (completedAt > 0 vs = 0), which the
     * orphan sweep relies on.
     */
    @Query(
        "SELECT a.guid FROM auto_download a " +
            "INNER JOIN episode_state e ON a.guid = e.guid " +
            "WHERE e.completedAt > 0 " +
            "AND max(e.completedAt, e.lastPlayedMillis) < :cutoffMs"
    )
    suspend fun expiringFinishedGuids(cutoffMs: Long): List<String>

    /**
     * GUIDs of auto-download rows whose corresponding episode has NOT
     * finished playing AND has been idle for [cutoffMs] milliseconds.
     * "Idle" = max(auto_download.createdAt, episode_state.lastPlayedMillis)
     * is older than the cutoff — so the clock starts ticking from
     * whichever was most recent (the auto-download fire, or the user's
     * last playback tick). Catches both "never started" auto-downloads
     * (lastPlayedMillis = 0, clock = createdAt) and "started but
     * abandoned" ones (clock = last play tick).
     *
     * SQLite's `max(x, y)` is scalar (largest of the arguments per row),
     * not the aggregate `MAX(x)`. Confusing naming but unambiguous in
     * context.
     */
    @Query(
        "SELECT a.guid FROM auto_download a " +
            "INNER JOIN episode_state e ON a.guid = e.guid " +
            "WHERE e.completedAt = 0 " +
            "AND max(a.createdAt, e.lastPlayedMillis) < :cutoffMs"
    )
    suspend fun expiringUnfinishedGuids(cutoffMs: Long): List<String>
}

@Dao
interface LofiDownloadDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: LofiDownloadEntity)

    @Query("SELECT * FROM lofi_download WHERE guid = :guid LIMIT 1")
    suspend fun get(guid: String): LofiDownloadEntity?

    @Query("SELECT * FROM lofi_download")
    suspend fun getAll(): List<LofiDownloadEntity>

    @Query("DELETE FROM lofi_download WHERE guid = :guid")
    suspend fun delete(guid: String)

    @Query(
        "UPDATE lofi_download SET bytesDownloaded = :bytes, contentLength = :total, " +
            "state = :state, errorMessage = :error, updatedAt = :now WHERE guid = :guid"
    )
    suspend fun updateProgress(
        guid: String,
        bytes: Long,
        total: Long,
        state: Int,
        error: String?,
        now: Long,
    )
}

@Database(
    entities = [
        EpisodeStateEntity::class,
        PodcastSourceEntity::class,
        EpisodeNoteEntryEntity::class,
        PlaybackCheckpointEntity::class,
        QueueEntryEntity::class,
        FeedVisitEntity::class,
        PodcastStateEntity::class,
        KabodPackEntity::class,
        EpisodeKabodEntity::class,
        EpisodeTranscriptEntity::class,
        AutoDownloadEntity::class,
        EpisodeScriptureEntity::class,
        LofiDownloadEntity::class,
        EpisodeHeatEntity::class,
        EpisodeAnalysisEntity::class
    ],
    version = 23,
    exportSchema = false
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun episodeStateDao(): EpisodeStateDao
    abstract fun podcastSourceDao(): PodcastSourceDao
    abstract fun episodeNoteEntryDao(): EpisodeNoteEntryDao
    abstract fun playbackCheckpointDao(): PlaybackCheckpointDao
    abstract fun queueEntryDao(): QueueEntryDao
    abstract fun feedVisitDao(): FeedVisitDao
    abstract fun podcastStateDao(): PodcastStateDao
    abstract fun kabodPackDao(): KabodPackDao
    abstract fun episodeKabodDao(): EpisodeKabodDao
    abstract fun episodeTranscriptDao(): EpisodeTranscriptDao
    abstract fun autoDownloadDao(): AutoDownloadDao
    abstract fun episodeScriptureDao(): EpisodeScriptureDao
    abstract fun lofiDownloadDao(): LofiDownloadDao
    abstract fun episodeHeatDao(): EpisodeHeatDao
    abstract fun episodeAnalysisDao(): EpisodeAnalysisDao

    companion object {
        @Volatile private var instance: AppDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS podcast_source (
                        feedUrl TEXT NOT NULL PRIMARY KEY,
                        displayName TEXT,
                        addedAtMillis INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN cumulativeListenMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_note (
                        guid TEXT NOT NULL PRIMARY KEY,
                        text TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v3 → v4: replace single-text episode_note (UI never shipped, so no real
         * data to migrate) with multi-entry episode_note_entry.
         */
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS episode_note")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_note_entry (
                        guid TEXT NOT NULL,
                        createdAt INTEGER NOT NULL,
                        playbackPosMs INTEGER NOT NULL,
                        text TEXT NOT NULL,
                        PRIMARY KEY (guid, createdAt)
                    )
                    """.trimIndent()
                )
            }
        }

        /** v4 → v5: add playback_checkpoint table for jump-back / session history. */
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS playback_checkpoint (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        guid TEXT NOT NULL,
                        positionMs INTEGER NOT NULL,
                        recordedAt INTEGER NOT NULL,
                        reason TEXT NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /** v7 → v8: per-episode "disable EQ" override. Default 0 (use global). */
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN eqDisabled INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /**
         * v8 → v9: archive support. archivedAt = 0 means "not archived"; any other
         * value is the epoch-ms timestamp when the episode was archived. Default 0
         * so existing rows show up in the per-podcast list as they did before.
         */
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN archivedAt INTEGER NOT NULL DEFAULT 0"
                )
            }
        }

        /** v9 → v10: feed_visit table for the new-episodes badge on Catalog. */
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS feed_visit (
                        feedUrl TEXT NOT NULL PRIMARY KEY,
                        lastVisitedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v10 → v11: podcast_state table for per-podcast user prefs.
         * defaultSpeed nullable — null means "no override, use 1.0x";
         * an explicit 1.0 is the user's choice and remains their choice
         * even if the global default is ever changed.
         */
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS podcast_state (
                        feedUrl TEXT NOT NULL PRIMARY KEY,
                        defaultSpeed REAL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v11 → v12: Kabod Pack support. Three new tables — none touch existing
         * tables. `kabod_pack` holds channel-level metadata for installed packs,
         * `episode_kabod` holds per-episode metadata (scripture, transcript URL,
         * part number), `episode_transcript` caches fetched transcript text so
         * re-opening doesn't hit the network.
         */
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS kabod_pack (
                        packId TEXT NOT NULL PRIMARY KEY,
                        feedUrl TEXT NOT NULL,
                        title TEXT NOT NULL,
                        speaker TEXT,
                        bookOfBible TEXT,
                        sourceSite TEXT,
                        archived INTEGER NOT NULL,
                        installedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_kabod (
                        guid TEXT NOT NULL PRIMARY KEY,
                        packId TEXT NOT NULL,
                        partNumber INTEGER,
                        scripture TEXT,
                        scriptureBook TEXT,
                        scriptureStartCh INTEGER,
                        scriptureStartV INTEGER,
                        scriptureEndCh INTEGER,
                        scriptureEndV INTEGER,
                        transcriptUrl TEXT,
                        transcriptSelector TEXT,
                        speaker TEXT
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_transcript (
                        guid TEXT NOT NULL PRIMARY KEY,
                        sourceUrl TEXT NOT NULL,
                        paragraphsJson TEXT NOT NULL,
                        fetchedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v6 → v7: replace 1-5 star [rating] + [isFavorite] boolean with a single
         * [favoriteTier] int (0 none / 1 Excellent / 2 Most-excellent). SQLite can't
         * drop columns directly, so we recreate the table. Backfill rule:
         *   - rating == 5             → tier 2 (top of the old scale)
         *   - rating >= 4 OR isFavorite → tier 1
         *   - else                    → tier 0
         */
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_state_new (
                        guid TEXT NOT NULL PRIMARY KEY,
                        feedUrl TEXT NOT NULL,
                        title TEXT NOT NULL,
                        audioUrl TEXT NOT NULL,
                        artworkUrl TEXT,
                        favoriteTier INTEGER NOT NULL DEFAULT 0,
                        positionMs INTEGER NOT NULL DEFAULT 0,
                        durationMs INTEGER NOT NULL DEFAULT 0,
                        lastPlayedMillis INTEGER NOT NULL DEFAULT 0,
                        cumulativeListenMs INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    """
                    INSERT INTO episode_state_new
                        (guid, feedUrl, title, audioUrl, artworkUrl, favoriteTier,
                         positionMs, durationMs, lastPlayedMillis, cumulativeListenMs)
                    SELECT
                        guid, feedUrl, title, audioUrl, artworkUrl,
                        CASE
                            WHEN rating >= 5 THEN 2
                            WHEN rating >= 4 OR isFavorite = 1 THEN 1
                            ELSE 0
                        END,
                        positionMs, durationMs, lastPlayedMillis, cumulativeListenMs
                    FROM episode_state
                    """.trimIndent()
                )
                db.execSQL("DROP TABLE episode_state")
                db.execSQL("ALTER TABLE episode_state_new RENAME TO episode_state")
            }
        }

        /** v5 → v6: add queue_entry table for the playback queue. */
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS queue_entry (
                        guid TEXT NOT NULL PRIMARY KEY,
                        feedUrl TEXT NOT NULL,
                        title TEXT NOT NULL,
                        audioUrl TEXT NOT NULL,
                        artworkUrl TEXT,
                        position INTEGER NOT NULL,
                        addedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v12 → v13: per-episode EQ override. Adds `eqBandsCsvOverride`
         * (nullable comma-separated list of band gains in dB). When non-null,
         * the [com.lofipod.app.player.PlayerController] applies these bands to
         * the live EQ for that episode instead of the global Settings preset.
         * Default null = no override (global EQ applies). Distinct from the
         * existing `eqDisabled` flag — disabled-for-episode and override-bands
         * are independent, so a user can disable EQ per-episode AND have a
         * standby override that re-enables only when they flip eqDisabled off.
         */
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN eqBandsCsvOverride TEXT"
                )
            }
        }

        /**
         * v13 → v14: add auto_download table. Tracks which downloads were
         * fired automatically by playEpisode (vs manually via the download
         * button) so the periodic sweep can expire auto-downloads 1 hour
         * after the episode finishes playing without touching user-triggered
         * downloads. Empty on first migration (no historical auto-flag data
         * to backfill — every existing download is treated as manual).
         */
        private val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS auto_download (
                        guid TEXT NOT NULL PRIMARY KEY,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v16 → v17: lift per-episode EQ override (eqDisabled,
         * eqBandsCsvOverride on episode_state) up to the podcast level
         * (podcast_state). The user's expectation was always "tweak EQ
         * for this podcast" — per-episode granularity wasn't useful in
         * practice. Backfill: for each feedUrl that has at least one
         * episode with an override, copy the most-recently-played
         * episode's override to a podcast_state row. The episode_state
         * columns stay (SQLite ALTER TABLE can't drop columns without
         * recreating the table) but are no longer read.
         */
        private val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE podcast_state ADD COLUMN eqDisabled INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE podcast_state ADD COLUMN eqBandsCsvOverride TEXT"
                )
                // Ensure a podcast_state row exists for every feedUrl that
                // had an episode-level override. INSERT OR IGNORE skips
                // any feedUrl that already has a row.
                db.execSQL(
                    """
                    INSERT OR IGNORE INTO podcast_state(feedUrl, defaultSpeed, eqDisabled, eqBandsCsvOverride)
                    SELECT DISTINCT feedUrl, NULL, 0, NULL
                    FROM episode_state
                    WHERE eqBandsCsvOverride IS NOT NULL OR eqDisabled = 1
                    """.trimIndent()
                )
                // Backfill eqDisabled: if any episode of a feed had it
                // set, the podcast inherits it. (One-way OR — we never
                // demote a feed by aggregating across episodes.)
                db.execSQL(
                    """
                    UPDATE podcast_state
                    SET eqDisabled = 1
                    WHERE feedUrl IN (
                        SELECT DISTINCT feedUrl FROM episode_state WHERE eqDisabled = 1
                    )
                    """.trimIndent()
                )
                // Backfill eqBandsCsvOverride: take the most-recently-
                // played episode's override per feed. Episodes that
                // haven't been played (lastPlayedMillis = 0) sort last.
                db.execSQL(
                    """
                    UPDATE podcast_state
                    SET eqBandsCsvOverride = (
                        SELECT eqBandsCsvOverride FROM episode_state e
                        WHERE e.feedUrl = podcast_state.feedUrl
                        AND e.eqBandsCsvOverride IS NOT NULL
                        ORDER BY e.lastPlayedMillis DESC
                        LIMIT 1
                    )
                    WHERE feedUrl IN (
                        SELECT DISTINCT feedUrl FROM episode_state
                        WHERE eqBandsCsvOverride IS NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v17 → v18: episode_heat table — per-episode listen-intensity
         * buckets (200 CSV ints) powering the structured scrubber's
         * replay heatmap. Populated by PlaybackService's 10s save ticker;
         * empty on migration (no historical per-position data exists to
         * backfill). Derived analytics — excluded from Backup.kt's
         * curated export set on purpose.
         */
        private val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_heat (
                        guid TEXT NOT NULL PRIMARY KEY,
                        bucketsCsv TEXT NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v18 → v19: episode_analysis table — read-ahead scan results
         * (full-file audible-pause spans + a 2000-bucket waveform
         * envelope) produced offline by EpisodeAudioAnalyzer for the
         * structured scrubber to draw. Rows appear lazily as episodes
         * are displayed and only for scans that ran to completion, so
         * the table starts empty. The envelope is a BLOB (one unsigned
         * byte per bucket) rather than house-style CSV — at 2000 buckets
         * CSV would triple the row for a payload nobody reads in a
         * sqlite shell; pause spans stay CSV. Derived analytics —
         * excluded from Backup.kt's curated export set, like
         * episode_heat.
         */
        private val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_analysis (
                        guid TEXT NOT NULL PRIMARY KEY,
                        durationMs INTEGER NOT NULL,
                        sensitivity INTEGER NOT NULL,
                        pausesCsv TEXT NOT NULL,
                        envelope BLOB NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v19 → v20: wipe replay-heat rows (data only — schema is
         * unchanged). v0.11.2 changed EpisodeHeatRecorder from point
         * sampling (one +1 per 10s tick into the bucket under the
         * playhead) to range accrual (+1 to every bucket crossed since
         * the previous tick), and the renderer's statistics assume the
         * new invariant of one count per bucket per pass. Old
         * point-sampled rows mixed with range rows would read as
         * phantom replays wherever the sparse old ticks overlap the new
         * uniform ones. The table is derived decoration that rebuilds
         * as episodes are listened to; dropping the data keeps history
         * honest at the cost of forgetting pre-v0.11.2 replays.
         */
        private val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DELETE FROM episode_heat")
            }
        }

        /**
         * v20 → v21: episode_analysis grows lsterPerSec — the per-second
         * speech/music texture curve behind the >| section-skip button
         * (one byte per media second; see EpisodeAnalysisEntity). Rows
         * are wiped rather than kept with an empty curve: analyses are
         * derived decoration that rebuilds lazily on the next player
         * visit, and a rescan repopulates pauses, envelope, and the new
         * curve together (same precedent as the v19→v20 heat wipe).
         */
        private val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_analysis " +
                        "ADD COLUMN lsterPerSec BLOB NOT NULL DEFAULT x''"
                )
                db.execSQL("DELETE FROM episode_analysis")
            }
        }

        /**
         * v21 → v22: episode_analysis grows the cross-episode ad-matcher
         * pair — fpTokens (AudioFingerprint stream, 1 byte / 100 ms) and
         * adSpansCsv (spans shared verbatim with sibling episodes,
         * written asynchronously by AdSpanMatcher). Same wipe-and-lazily-
         * rescan treatment as v21: a rescan repopulates everything
         * including the new tokens, and rows are derived decoration.
         * (v21 never shipped in a tag either, but the emulator and any
         * dev sideload have run it — additive-with-wipe keeps every
         * upgrade path working without data loss beyond the rescan.)
         */
        private val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_analysis " +
                        "ADD COLUMN fpTokens BLOB NOT NULL DEFAULT x''"
                )
                db.execSQL(
                    "ALTER TABLE episode_analysis " +
                        "ADD COLUMN adSpansCsv TEXT NOT NULL DEFAULT ''"
                )
                db.execSQL("DELETE FROM episode_analysis")
            }
        }

        /**
         * v22 → v23: durable progress. episode_state grows furthestMs (the
         * furthest point genuinely reached — a high-water mark) and
         * completedAt (epoch ms of first completion; 0 = never). Until now
         * "played" was DERIVED from the playhead (positionMs within 5 s of
         * durationMs), and the playhead is rewritten by every replay,
         * cold-start restore, car reconnect and stray seek — so finished
         * episodes kept un-finishing themselves. Both columns are written
         * only by targeted MAX / latch UPDATEs from here on.
         *
         * Backfill, in SQL so the migration stays one fast pass:
         *  1. completedAt from the OLD derived predicate — the last time
         *     the row qualified is the best completion time we have
         *     (MAX(..., 1) keeps a never-stamped row non-zero). The 5000
         *     literal is that legacy predicate, quoted here for the last
         *     time; nothing reads it after this migration.
         *  2. Completed rows reached the end: furthest = duration.
         *  3. Everyone else: the best of the saved playhead and every
         *     playback checkpoint ever recorded for the guid (session ends
         *     and jump-from points are real listening positions), capped
         *     at a known duration.
         * The replay-heatmap backfill (highest listened bucket) runs once
         * in Kotlin at app start (ProgressBackfill) — bucket decoding is
         * not expressible in SQL, and heat may only RAISE furthest, never
         * set completedAt.
         */
        private val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN furthestMs INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE episode_state ADD COLUMN completedAt INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "UPDATE episode_state SET completedAt = MAX(lastPlayedMillis, 1) " +
                        "WHERE durationMs > 0 AND positionMs >= durationMs - 5000"
                )
                // Completions the old model already erased. A session_end /
                // jump_from checkpoint inside the old 5 s window means the
                // old app itself counted the episode played when the
                // listener left it; the playhead write that followed (a
                // cold-start restore at 0:00, a replay, a stray seek) is
                // what un-finished it: the "it never seems like it
                // finishes" report. Restore the completion, dated by the
                // FIRST checkpoint at the end. A later playhead stays put,
                // so such a row reads as a replay in progress ("Finished ·
                // now at 3:15") and resumes there.
                db.execSQL(
                    """
                    UPDATE episode_state SET completedAt = MAX(1, (
                        SELECT MIN(c.recordedAt) FROM playback_checkpoint c
                        WHERE c.guid = episode_state.guid
                          AND c.positionMs >= episode_state.durationMs - 5000
                    ))
                    WHERE completedAt = 0 AND durationMs > 0 AND EXISTS (
                        SELECT 1 FROM playback_checkpoint c
                        WHERE c.guid = episode_state.guid
                          AND c.positionMs >= episode_state.durationMs - 5000
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "UPDATE episode_state SET furthestMs = durationMs WHERE completedAt > 0"
                )
                db.execSQL(
                    """
                    UPDATE episode_state SET furthestMs = MAX(
                        positionMs,
                        COALESCE(
                            (SELECT MAX(c.positionMs) FROM playback_checkpoint c
                             WHERE c.guid = episode_state.guid),
                            0
                        )
                    )
                    WHERE completedAt = 0
                    """.trimIndent()
                )
                db.execSQL(
                    "UPDATE episode_state SET furthestMs = durationMs " +
                        "WHERE completedAt = 0 AND durationMs > 0 AND furthestMs > durationMs"
                )
            }
        }

        /**
         * v15 → v16: add lofi_download table. The OkHttp-based downloader's
         * persistent state — replaces Media3's StandaloneDatabaseProvider +
         * DownloadIndex which we ditched in v0.6.9 after four versions of
         * trying to coax reliability out of the DownloadManager+SimpleCache
         * stack. One row per episode-download with the file path, byte
         * progress, content length, and a state int matching
         * `LofiDownload.State` ordinals (0 QUEUED / 1 DOWNLOADING /
         * 2 COMPLETED / 3 FAILED).
         */
        private val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS lofi_download (
                        guid TEXT NOT NULL PRIMARY KEY,
                        audioUrl TEXT NOT NULL,
                        mimeType TEXT,
                        filePath TEXT NOT NULL,
                        state INTEGER NOT NULL,
                        contentLength INTEGER NOT NULL,
                        bytesDownloaded INTEGER NOT NULL,
                        errorMessage TEXT,
                        createdAt INTEGER NOT NULL,
                        updatedAt INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
            }
        }

        /**
         * v14 → v15: add episode_scripture table. Holds detected (RSS)
         * and imported (Kabod) Bible passage references — the unified
         * structured shape that powers the canon-browse UI and
         * smart-queue. Backfill of Kabod-pack rows from episode_kabod
         * happens at app start (one-shot job) rather than as part of
         * the migration so the migration stays fast and idempotent.
         */
        private val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS episode_scripture (
                        guid TEXT NOT NULL PRIMARY KEY,
                        book TEXT NOT NULL,
                        startCh INTEGER,
                        startV INTEGER,
                        endCh INTEGER,
                        endV INTEGER,
                        source TEXT NOT NULL,
                        confidence INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS idx_episode_scripture_book_ch " +
                        "ON episode_scripture(book, startCh, startV)"
                )
            }
        }

        /**
         * Wrap a [Migration] so its `migrate(...)` execution time is
         * recorded into [com.lofipod.app.diagnostics.StartupTimings].
         * The wrapper preserves [startVersion] and [endVersion] so Room
         * still picks the right hop when chaining migrations across
         * multiple version jumps.
         *
         * Migrations only run on the first DB query after a version
         * bump, so on a steady-state install the wrappers are inert.
         * On a first-install-after-upgrade or fresh install with seeded
         * data, this surfaces which hop is the slow one in the
         * Startup section of the diagnostics screen.
         */
        private fun timed(m: Migration): Migration = object : Migration(m.startVersion, m.endVersion) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val t0 = System.nanoTime()
                try {
                    m.migrate(db)
                } finally {
                    com.lofipod.app.diagnostics.StartupTimings.record(
                        "migration_${startVersion}_to_${endVersion}",
                        t0
                    )
                }
            }
        }

        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "lofipod.db"
                )
                    .addMigrations(
                        timed(MIGRATION_1_2), timed(MIGRATION_2_3),
                        timed(MIGRATION_3_4), timed(MIGRATION_4_5),
                        timed(MIGRATION_5_6), timed(MIGRATION_6_7),
                        timed(MIGRATION_7_8), timed(MIGRATION_8_9),
                        timed(MIGRATION_9_10), timed(MIGRATION_10_11),
                        timed(MIGRATION_11_12), timed(MIGRATION_12_13),
                        timed(MIGRATION_13_14), timed(MIGRATION_14_15),
                        timed(MIGRATION_15_16), timed(MIGRATION_16_17),
                        timed(MIGRATION_17_18), timed(MIGRATION_18_19),
                        timed(MIGRATION_19_20), timed(MIGRATION_20_21),
                        timed(MIGRATION_21_22), timed(MIGRATION_22_23)
                    )
                    .build().also { instance = it }
            }
    }
}
