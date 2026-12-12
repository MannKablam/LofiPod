package com.lofipod.app.bible

import com.lofipod.app.data.db.EpisodeKabodDao
import com.lofipod.app.data.db.EpisodeScriptureDao
import com.lofipod.app.data.db.EpisodeScriptureEntity
import com.lofipod.app.data.model.Podcast

/**
 * Owns the read+write side of `episode_scripture`. Two population paths:
 *
 *   - **Kabod-pack backfill** ([backfillFromKabod]) — copies the
 *     authoritative structured refs out of `episode_kabod` into
 *     `episode_scripture` on every app start. Idempotent (REPLACE
 *     conflict policy). Source = `'kabod'`, confidence = 100.
 *
 *   - **RSS auto-tagging** ([tagPodcast]) — runs [ScriptureTagger] over
 *     each episode's title + description, upserts the result. Source =
 *     `'rss-title'` or `'rss-desc'` depending on which field hit. Skips
 *     guids that already have a Kabod-sourced row (we don't overwrite
 *     authoritative data with a regex guess).
 *
 * Re-tagging: [retagAllRss] drops the rss-* rows and the caller can
 * re-invoke [tagPodcast] for every cached podcast. Useful when the
 * regex rules change — the launch sweep does exactly that when
 * [TAGGER_RULES_VERSION] moves.
 */
class ScriptureIndexer(
    private val scriptureDao: EpisodeScriptureDao,
    private val kabodDao: EpisodeKabodDao,
) {

    /**
     * Copy every `episode_kabod` row that has a structured book+chapter
     * into `episode_scripture`. Skips rows missing `scriptureBook`
     * (those are kabod entries without explicit refs — won't have a
     * canonical book name to key off of). Runs on first launch and
     * after each Kabod pack import.
     */
    suspend fun backfillFromKabod() {
        val rows = kabodDao.getAll()
        for (kab in rows) {
            val book = kab.scriptureBook?.takeIf { it.isNotBlank() } ?: continue
            // Only commit canonical book names — the canon-browse UI keys
            // off of [BibleCanon.BOOKS] entries. If a pack uses a name we
            // don't know about (typo or extracanonical), drop it and let
            // the pack author fix the metadata.
            if (book !in BibleCanon.BY_NAME) continue
            scriptureDao.upsert(
                EpisodeScriptureEntity(
                    guid = kab.guid,
                    book = book,
                    startCh = kab.scriptureStartCh,
                    startV = kab.scriptureStartV,
                    endCh = kab.scriptureEndCh,
                    endV = kab.scriptureEndV,
                    source = SOURCE_KABOD,
                    confidence = 100,
                )
            )
        }
    }

    /**
     * Run [ScriptureTagger] over each episode of [podcast]. For matches,
     * upsert the result into `episode_scripture` — but only if there's
     * not already a Kabod-sourced row (we never overwrite authoritative
     * structured data with a regex guess). The repository calls this with
     * just the episodes a fetch added or changed.
     *
     * Batched (v0.11.6): detection runs first (pure CPU, on the caller's
     * dispatcher), then ONE chunked lookup of existing rows for the hits
     * and ONE multi-row upsert — a single transaction per call. It used to
     * be a Room `get` per episode plus a single-row REPLACE transaction
     * per hit, ~8k gets and ~2.7k transactions per full refresh, queued on
     * Room's one write thread ahead of every other app write.
     */
    suspend fun tagPodcast(podcast: Podcast) {
        val hits = ArrayList<Pair<String, ScriptureTagger.Reference>>()
        for (ep in podcast.episodes) {
            // No detection: leave any stale rss-* row from a prior tagger
            // pass alone (could be a deliberate user edit in the future;
            // currently no UI for that, but harmless).
            val ref = ScriptureTagger.detect(ep.title, ep.description) ?: continue
            // Skip if the detected book isn't canonical (shouldn't happen
            // because the regex is built from BibleCanon, but defensive).
            if (ref.book !in BibleCanon.BY_NAME) continue
            hits += ep.guid to ref
        }
        if (hits.isEmpty()) return
        // Authoritative kabod rows — leave alone. Chunked under SQLite's
        // 999 bound-variable limit.
        val kabodGuids = HashSet<String>()
        for (chunk in hits.map { it.first }.distinct().chunked(GUID_QUERY_CHUNK)) {
            for (row in scriptureDao.getByGuids(chunk)) {
                if (row.source == SOURCE_KABOD) kabodGuids += row.guid
            }
        }
        val rows = hits.mapNotNull { (guid, ref) ->
            if (guid in kabodGuids) return@mapNotNull null
            EpisodeScriptureEntity(
                guid = guid,
                book = ref.book,
                startCh = ref.startCh,
                startV = ref.startV,
                endCh = ref.endCh,
                endV = ref.endV,
                source = if (ref.source == ScriptureTagger.Source.TITLE) SOURCE_RSS_TITLE
                else SOURCE_RSS_DESC,
                confidence = ref.confidence,
            )
        }
        if (rows.isNotEmpty()) scriptureDao.upsertAll(rows)
    }

    /**
     * Drop every RSS-tagged row so a re-run of [tagPodcast] over every
     * cached podcast re-populates with current rules. Kabod-sourced rows
     * are preserved.
     */
    suspend fun retagAllRss() {
        scriptureDao.deleteAllRssTagged()
    }

    companion object {
        const val SOURCE_KABOD = "kabod"
        const val SOURCE_RSS_TITLE = "rss-title"
        const val SOURCE_RSS_DESC = "rss-desc"

        /**
         * Version of [ScriptureTagger]'s detection rules. BUMP THIS whenever
         * the tagger's regex, aliases or confidence rules change: the
         * launch-time sweep ([com.lofipod.app.data.PodcastRepository.runStartupTagSweep])
         * re-tags every cached episode only when this differs from the last
         * version it swept — refreshes otherwise tag only new/changed
         * episodes, so already-tagged history would keep old-rule tags.
         */
        const val TAGGER_RULES_VERSION = 1

        /** Max guids per `IN (...)` query (SQLite's default variable cap is 999). */
        private const val GUID_QUERY_CHUNK = 900
    }
}
