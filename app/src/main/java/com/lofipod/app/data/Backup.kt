package com.lofipod.app.data

import androidx.room.withTransaction
import com.lofipod.app.data.db.AppDatabase
import com.lofipod.app.data.db.EpisodeKabodEntity
import com.lofipod.app.data.db.EpisodeNoteEntryEntity
import com.lofipod.app.data.db.EpisodeStateEntity
import com.lofipod.app.data.db.KabodPackEntity
import com.lofipod.app.data.db.PlaybackCheckpointEntity
import com.lofipod.app.data.db.PodcastStateEntity
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single-file JSON backup of all user-generated state. Includes episode states
 * (favorites, positions, cumulative listening), timestamped note entries,
 * playback checkpoints, and per-podcast preferences.
 *
 * Forward-compatible: older backups missing newer fields default cleanly; the
 * schemaVersion gate refuses backups from a strictly newer schema.
 */
object Backup {

    /**
     * Bumped any time the export shape changes incompatibly.
     * - v6 swapped per-episode rating + isFavorite for favoriteTier.
     * - v7 adds podcastState[] (per-podcast prefs, currently default speed).
     *   v7 backups are still readable on v6 builds — the array is ignored.
     * - v8 adds kabodPacks[] + episodeKabod[] for Kabod Pack metadata.
     *   v8 backups are still readable on v7 builds — the arrays are ignored.
     *   Cached transcripts are NOT exported — they re-fetch on demand.
     * - v9 adds episodeState furthestMs + completedAt (durable progress, DB
     *   v23) and the per-episode eqBandsCsvOverride (the one-off EQ branch,
     *   which earlier schemas silently dropped). v9 backups are still
     *   readable on v8 builds — the extra keys are ignored.
     */
    const val CURRENT_SCHEMA = 9

    /**
     * Pre-v9 backups carry no completion flag; "played" was then derived
     * as "playhead within this of a known duration". Used ONLY to decode
     * those old files (the same rule the v22 -> v23 migration applies) —
     * nothing in the live app derives completion from the playhead.
     */
    private const val LEGACY_PLAYED_TOLERANCE_MS = 5_000L

    fun export(
        episodes: List<EpisodeStateEntity>,
        noteEntries: List<EpisodeNoteEntryEntity>,
        checkpoints: List<PlaybackCheckpointEntity>,
        podcastStates: List<PodcastStateEntity>,
        kabodPacks: List<KabodPackEntity>,
        episodeKabod: List<EpisodeKabodEntity>,
        appVersion: String
    ): String {
        val obj = JSONObject().apply {
            put("schemaVersion", CURRENT_SCHEMA)
            put("appVersion", appVersion)
            put("exportedAt", System.currentTimeMillis())
            put("episodeState", JSONArray().apply {
                episodes.forEach { e ->
                    put(JSONObject().apply {
                        put("guid", e.guid)
                        put("feedUrl", e.feedUrl)
                        put("title", e.title)
                        put("audioUrl", e.audioUrl)
                        if (e.artworkUrl != null) put("artworkUrl", e.artworkUrl)
                        put("favoriteTier", e.favoriteTier)
                        put("positionMs", e.positionMs)
                        put("durationMs", e.durationMs)
                        put("lastPlayedMillis", e.lastPlayedMillis)
                        put("cumulativeListenMs", e.cumulativeListenMs)
                        if (e.eqDisabled) put("eqDisabled", true)
                        if (e.archivedAt > 0) put("archivedAt", e.archivedAt)
                        if (e.eqBandsCsvOverride != null) put("eqBandsCsvOverride", e.eqBandsCsvOverride)
                        put("furthestMs", e.furthestMs)
                        put("completedAt", e.completedAt)
                    })
                }
            })
            put("noteEntries", JSONArray().apply {
                noteEntries.forEach { n ->
                    put(JSONObject().apply {
                        put("guid", n.guid)
                        put("createdAt", n.createdAt)
                        put("playbackPosMs", n.playbackPosMs)
                        put("text", n.text)
                    })
                }
            })
            put("playbackCheckpoints", JSONArray().apply {
                checkpoints.forEach { c ->
                    put(JSONObject().apply {
                        // id intentionally omitted — restored as a fresh autoincrement row
                        put("guid", c.guid)
                        put("positionMs", c.positionMs)
                        put("recordedAt", c.recordedAt)
                        put("reason", c.reason)
                    })
                }
            })
            put("podcastState", JSONArray().apply {
                podcastStates.forEach { p ->
                    put(JSONObject().apply {
                        put("feedUrl", p.feedUrl)
                        if (p.defaultSpeed != null) put("defaultSpeed", p.defaultSpeed.toDouble())
                        // v0.6.11+ — per-podcast EQ override moved here from
                        // episode_state. Only emit non-default values to keep
                        // backup files compact for the common case.
                        if (p.eqDisabled) put("eqDisabled", true)
                        if (p.eqBandsCsvOverride != null) put("eqBandsCsvOverride", p.eqBandsCsvOverride)
                    })
                }
            })
            put("kabodPacks", JSONArray().apply {
                kabodPacks.forEach { k ->
                    put(JSONObject().apply {
                        put("packId", k.packId)
                        put("feedUrl", k.feedUrl)
                        put("title", k.title)
                        if (k.speaker != null) put("speaker", k.speaker)
                        if (k.bookOfBible != null) put("bookOfBible", k.bookOfBible)
                        if (k.sourceSite != null) put("sourceSite", k.sourceSite)
                        put("archived", k.archived)
                        put("installedAt", k.installedAt)
                    })
                }
            })
            put("episodeKabod", JSONArray().apply {
                episodeKabod.forEach { e ->
                    put(JSONObject().apply {
                        put("guid", e.guid)
                        put("packId", e.packId)
                        if (e.partNumber != null) put("partNumber", e.partNumber)
                        if (e.scripture != null) put("scripture", e.scripture)
                        if (e.scriptureBook != null) put("scriptureBook", e.scriptureBook)
                        if (e.scriptureStartCh != null) put("scriptureStartCh", e.scriptureStartCh)
                        if (e.scriptureStartV != null) put("scriptureStartV", e.scriptureStartV)
                        if (e.scriptureEndCh != null) put("scriptureEndCh", e.scriptureEndCh)
                        if (e.scriptureEndV != null) put("scriptureEndV", e.scriptureEndV)
                        if (e.transcriptUrl != null) put("transcriptUrl", e.transcriptUrl)
                        if (e.transcriptSelector != null) put("transcriptSelector", e.transcriptSelector)
                        if (e.speaker != null) put("speaker", e.speaker)
                    })
                }
            })
        }
        return obj.toString(2)
    }

    suspend fun importInto(json: String, db: AppDatabase): ImportResult {
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw IllegalArgumentException("Not valid JSON: ${e.message}")
        }
        val schema = obj.optInt("schemaVersion", 0)
        if (schema == 0) throw IllegalArgumentException("Not a LofiPod backup file")
        if (schema > CURRENT_SCHEMA) {
            throw IllegalArgumentException(
                "Backup is from a newer app version (schema v$schema, this app supports v$CURRENT_SCHEMA). Update the app and try again."
            )
        }

        val stateDao = db.episodeStateDao()
        val noteDao = db.episodeNoteEntryDao()
        val checkpointDao = db.playbackCheckpointDao()
        val podcastStateDao = db.podcastStateDao()
        val kabodPackDao = db.kabodPackDao()
        val episodeKabodDao = db.episodeKabodDao()

        var epRestored = 0
        // One transaction for the whole read-merge-write pass: Room's write
        // transaction serializes against the playback service's IO writes
        // (position ticks, furthest credits), so a merge can't interleave
        // with — and REPLACE over — a write that landed after its read.
        obj.optJSONArray("episodeState")?.let { arr -> db.withTransaction {
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                // Tier comes from the new field if present; otherwise convert
                // v5 rating + isFavorite using the same rule as the SQL migration:
                // rating==5 → 2, rating>=4 OR isFavorite → 1, else 0.
                val tier = if (e.has("favoriteTier")) {
                    e.optInt("favoriteTier", 0)
                } else {
                    val r = e.optInt("rating", 0)
                    val isFav = e.optBoolean("isFavorite", false)
                    when {
                        r >= 5 -> 2
                        r >= 4 || isFav -> 1
                        else -> 0
                    }
                }
                val guid = e.getString("guid")
                val pos = e.optLong("positionMs", 0L)
                val dur = e.optLong("durationMs", 0L)
                val lastPlayed = e.optLong("lastPlayedMillis", 0L)
                // Durable progress. v9+ carries it; older files derive it
                // exactly like the v23 migration did (completion from the
                // old playhead rule, furthest = the saved playhead).
                val backupCompletedAt = if (e.has("completedAt")) {
                    e.optLong("completedAt", 0L)
                } else if (dur > 0 && pos >= dur - LEGACY_PLAYED_TOLERANCE_MS) {
                    maxOf(lastPlayed, 1L)
                } else 0L
                val backupFurthest = when {
                    e.has("furthestMs") -> e.optLong("furthestMs", 0L)
                    backupCompletedAt > 0 && dur > 0 -> dur
                    else -> pos
                }
                val existing = stateDao.get(guid)
                // Merge, never regress. A restore can only ADD progress:
                // the furthest mark is MAX-merged and an existing
                // completion is kept (an old backup must not un-finish an
                // episode finished since). The playhead / duration /
                // recency come from whichever side was played more
                // recently, so restoring yesterday's file doesn't rewind
                // today's listening. Listening time is MAX-merged too.
                // User flags (tier, archive, EQ) are the backup's — that's
                // what restoring a backup means — except a one-off EQ a
                // pre-v9 file can't carry, which is kept.
                val backupIsNewer = existing == null || lastPlayed >= existing.lastPlayedMillis
                val mergedDur = if (backupIsNewer && dur > 0) dur else existing?.durationMs ?: dur
                val mergedFurthest = maxOf(backupFurthest, existing?.furthestMs ?: 0L).let {
                    if (mergedDur > 0) it.coerceAtMost(mergedDur) else it
                }
                val mergedCompletedAt = existing?.completedAt?.takeIf { it > 0 } ?: backupCompletedAt
                stateDao.upsert(
                    EpisodeStateEntity(
                        guid = guid,
                        feedUrl = e.getString("feedUrl"),
                        title = e.getString("title"),
                        audioUrl = e.getString("audioUrl"),
                        artworkUrl = e.optStringOrNull("artworkUrl") ?: existing?.artworkUrl,
                        favoriteTier = tier,
                        positionMs = if (backupIsNewer) pos else existing!!.positionMs,
                        durationMs = mergedDur,
                        lastPlayedMillis = maxOf(lastPlayed, existing?.lastPlayedMillis ?: 0L),
                        cumulativeListenMs = maxOf(
                            e.optLong("cumulativeListenMs", 0L),
                            existing?.cumulativeListenMs ?: 0L,
                        ),
                        eqDisabled = e.optBoolean("eqDisabled", false),
                        archivedAt = e.optLong("archivedAt", 0L),
                        // v9+ export OMITS the key when the episode had no
                        // one-off EQ, so in a v9+ file an absent key means
                        // "none" — the restore must clear an override added
                        // since the backup. Only a pre-v9 file (which never
                        // carried the field) leaves the device's value alone.
                        eqBandsCsvOverride = if (schema >= 9 || e.has("eqBandsCsvOverride")) {
                            e.optStringOrNull("eqBandsCsvOverride")
                        } else existing?.eqBandsCsvOverride,
                        furthestMs = mergedFurthest,
                        completedAt = mergedCompletedAt,
                    )
                )
                epRestored++
            }
        } }

        var notesRestored = 0
        // Schema 4+ shape — multi-entry notes.
        obj.optJSONArray("noteEntries")?.let { arr ->
            for (i in 0 until arr.length()) {
                val n = arr.getJSONObject(i)
                noteDao.upsert(
                    EpisodeNoteEntryEntity(
                        guid = n.getString("guid"),
                        createdAt = n.getLong("createdAt"),
                        playbackPosMs = n.optLong("playbackPosMs", 0L),
                        text = n.getString("text")
                    )
                )
                notesRestored++
            }
        }
        // Schema 3 legacy "notes" array (single-text-per-guid). UI never shipped against
        // it, so in practice this is empty; we still translate any rows present so users
        // who manually authored backups don't lose data.
        if (schema <= 3) {
            obj.optJSONArray("notes")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val n = arr.getJSONObject(i)
                    noteDao.upsert(
                        EpisodeNoteEntryEntity(
                            guid = n.getString("guid"),
                            createdAt = n.optLong("updatedAt", System.currentTimeMillis()),
                            playbackPosMs = 0L,
                            text = n.getString("text")
                        )
                    )
                    notesRestored++
                }
            }
        }
        var checkpointsRestored = 0
        obj.optJSONArray("playbackCheckpoints")?.let { arr ->
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                checkpointDao.insert(
                    PlaybackCheckpointEntity(
                        guid = c.getString("guid"),
                        positionMs = c.getLong("positionMs"),
                        recordedAt = c.getLong("recordedAt"),
                        reason = c.getString("reason")
                    )
                )
                checkpointsRestored++
            }
            // Honor the global cap after a bulk import.
            checkpointDao.pruneToCount(200)
        }

        var podcastStatesRestored = 0
        obj.optJSONArray("podcastState")?.let { arr ->
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                val speed = if (p.has("defaultSpeed") && !p.isNull("defaultSpeed")) {
                    p.getDouble("defaultSpeed").toFloat()
                } else null
                podcastStateDao.upsert(
                    PodcastStateEntity(
                        feedUrl = p.getString("feedUrl"),
                        defaultSpeed = speed,
                        eqDisabled = p.optBoolean("eqDisabled", false),
                        eqBandsCsvOverride = p.optStringOrNull("eqBandsCsvOverride"),
                    )
                )
                podcastStatesRestored++
            }
        }

        var kabodPacksRestored = 0
        obj.optJSONArray("kabodPacks")?.let { arr ->
            for (i in 0 until arr.length()) {
                val k = arr.getJSONObject(i)
                // Old backups can carry packs the app has since retired —
                // restoring them would resurrect dead rows until the next
                // launch's cleanup (and re-feed the scripture-index
                // backfill in the meantime). Skip them at the door.
                if (k.getString("packId") in KabodAssetLoader.RETIRED_PACK_IDS) continue
                kabodPackDao.upsert(
                    KabodPackEntity(
                        packId = k.getString("packId"),
                        feedUrl = k.getString("feedUrl"),
                        title = k.getString("title"),
                        speaker = k.optStringOrNull("speaker"),
                        bookOfBible = k.optStringOrNull("bookOfBible"),
                        sourceSite = k.optStringOrNull("sourceSite"),
                        archived = k.optBoolean("archived", true),
                        installedAt = k.optLong("installedAt", System.currentTimeMillis()),
                    )
                )
                kabodPacksRestored++
            }
        }

        var episodeKabodRestored = 0
        obj.optJSONArray("episodeKabod")?.let { arr ->
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                // Same retired-pack guard as kabodPacks above.
                if (e.getString("packId") in KabodAssetLoader.RETIRED_PACK_IDS) continue
                episodeKabodDao.upsert(
                    EpisodeKabodEntity(
                        guid = e.getString("guid"),
                        packId = e.getString("packId"),
                        partNumber = if (e.has("partNumber")) e.optInt("partNumber") else null,
                        scripture = e.optStringOrNull("scripture"),
                        scriptureBook = e.optStringOrNull("scriptureBook"),
                        scriptureStartCh = if (e.has("scriptureStartCh")) e.optInt("scriptureStartCh") else null,
                        scriptureStartV = if (e.has("scriptureStartV")) e.optInt("scriptureStartV") else null,
                        scriptureEndCh = if (e.has("scriptureEndCh")) e.optInt("scriptureEndCh") else null,
                        scriptureEndV = if (e.has("scriptureEndV")) e.optInt("scriptureEndV") else null,
                        transcriptUrl = e.optStringOrNull("transcriptUrl"),
                        transcriptSelector = e.optStringOrNull("transcriptSelector"),
                        speaker = e.optStringOrNull("speaker"),
                    )
                )
                episodeKabodRestored++
            }
        }

        return ImportResult(
            episodeCount = epRestored,
            noteCount = notesRestored,
            checkpointCount = checkpointsRestored,
            podcastStateCount = podcastStatesRestored,
            kabodPackCount = kabodPacksRestored,
            episodeKabodCount = episodeKabodRestored,
        )
    }

    data class ImportResult(
        val episodeCount: Int,
        val noteCount: Int,
        val checkpointCount: Int = 0,
        val podcastStateCount: Int = 0,
        val kabodPackCount: Int = 0,
        val episodeKabodCount: Int = 0,
    )
}

private fun JSONObject.optStringOrNull(key: String): String? {
    if (!has(key) || isNull(key)) return null
    val v = optString(key, "")
    return v.takeIf { it.isNotEmpty() }
}
