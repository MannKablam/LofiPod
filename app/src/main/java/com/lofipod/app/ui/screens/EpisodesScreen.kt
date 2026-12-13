package com.lofipod.app.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lofipod.app.data.LofiDownload
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.ui.theme.ThemedArtwork
import com.lofipod.app.data.db.EpisodeStateEntity
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.player.PlayerController
import com.lofipod.app.util.shareEnclosure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** UI snapshot of one episode's persisted state. */
private data class EpisodeUiState(
    val favoriteTier: Int = 0,
    val archivedAt: Long = 0L,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    /** High-water mark of genuine listening (episode_state.furthestMs). */
    val furthestMs: Long = 0L,
    /** Durable completion time; 0 = never finished. */
    val completedAt: Long = 0L,
    val lastPlayedMillis: Long = 0L,
) {
    /**
     * Played = finished at some point (durable completedAt), NOT "the
     * playhead happens to sit near the end". Replaying a finished episode
     * keeps it played; only Mark as unplayed clears it.
     */
    val isPlayed: Boolean
        get() = completedAt > 0

    /**
     * Finished, and a replay is part-way through (re-listened past the
     * completion, left away from the end). The SAME predicate the
     * controller uses to resume such a row instead of restarting it
     * ([PlayerController.isReplayInProgress]), so the row's "Resume" label
     * and "Finished · now at" line always match what a tap will do.
     */
    val isReplayInProgress: Boolean
        get() = PlayerController.isReplayInProgress(
            completedAt, lastPlayedMillis, positionMs, durationMs,
        )
}

/**
 * Pure label/selection rules of the Episodes list, kept out of the
 * composables so the JVM tests reach them (an object compiles to its own
 * class, so loading it never touches this file's Compose top-levels).
 */
internal object EpisodeListLabels {

    /**
     * The kabod row's meta line: "Part N · <scripture>", or "Part N ·
     * <speaker> · <scripture>" when [speaker] is given (multi-preacher
     * packs only — the caller passes null otherwise). The speaker goes
     * BEFORE the scripture: the row is one ellipsized line, and a long
     * reference list ("John 8:24, 58; 13:19; 18:5–6") is the part that may
     * be cut, never the surname that tells two Pauls apart.
     */
    fun kabodLine(partNumber: Int?, scripture: String?, speaker: String?): String? {
        val parts = listOfNotNull(
            partNumber?.let { "Part $it" },
            com.lofipod.app.data.PreacherFilter.normalize(speaker),
            scripture?.takeIf { it.isNotBlank() },
        )
        return if (parts.isEmpty()) null else parts.joinToString(" · ")
    }

    /** Fast-scroll label from a kabod row's structured start reference:
     *  "John 10", just the book when no chapter is known, null without a
     *  book (the caller then falls back to the date). */
    fun passageLabel(book: String?, startCh: Int?): String? {
        val b = book?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return if (startCh != null && startCh > 0) "$b $startCh" else b
    }

    /** [selection] restricted to guids in [visibleGuids], in selection
     *  order. Returns [selection] itself when nothing needs dropping. */
    fun pruneSelection(selection: Set<String>, visibleGuids: Collection<String>): Set<String> {
        if (selection.isEmpty()) return selection
        val visible = visibleGuids as? Set<String> ?: visibleGuids.toHashSet()
        return if (selection.all { it in visible }) selection
        else selection.filterTo(LinkedHashSet()) { it in visible }
    }

    /**
     * What the selection-mode top bar shows and acts on. [targets]: the
     * selected rows on screen right now (selection order) — the count and
     * every bulk action use only these. [hiddenCount]: selected rows a
     * search, preacher chip or visibility toggle currently hides. Those
     * stay selected (a typo in the search box must not wipe a selection
     * built across several queries) but are never acted on.
     */
    data class SelectionView(val targets: Set<String>, val hiddenCount: Int)

    fun selectionView(selection: Set<String>, visibleGuids: Collection<String>): SelectionView {
        val targets = pruneSelection(selection, visibleGuids)
        return SelectionView(targets, selection.size - targets.size)
    }

    /** The selection after a bulk action on [acted]: those rows leave it,
     *  the hidden ones it skipped stay selected. */
    fun afterBulkAction(selection: Set<String>, acted: Collection<String>): Set<String> {
        if (acted.isEmpty()) return selection
        val done = acted as? Set<String> ?: acted.toHashSet()
        return selection.filterTo(LinkedHashSet()) { it !in done }
    }
}

private fun EpisodeStateEntity.toUiState() = EpisodeUiState(
    favoriteTier = favoriteTier,
    archivedAt = archivedAt,
    positionMs = positionMs,
    durationMs = durationMs,
    furthestMs = furthestMs,
    completedAt = completedAt,
    lastPlayedMillis = lastPlayedMillis,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EpisodesScreen(
    feedUrl: String,
    controller: PlayerController,
    onBack: () -> Unit,
    onPlay: (Episode, Podcast) -> Unit,
    /**
     * Tapping the episode title opens the Player in preview mode — same
     * screen, all the same elements, but the episode isn't playing yet.
     * Hitting Play in the preview promotes it to live. Tapping anywhere
     * else on the row keeps the in-card description-expansion behavior.
     */
    onPreview: (Episode) -> Unit,
) {
    val app = LocalContext.current.applicationContext as LofiPodApp
    // LIVE view of the feed (v0.11.6): collected from the repository, so a
    // refresh that lands while this screen is open — a pull in the catalog,
    // the foreground/worker refresh, a long-press "Refresh this feed" —
    // shows up here immediately. It used to be a one-shot snapshot that
    // kept the pre-refresh list until the screen was re-entered.
    // ensureLoaded covers cold paths where this screen is reached before
    // anything populated the store (deep links, process-death restore):
    // it awaits disk hydration and, for kabod:// packs (never disk-cached),
    // loads the bundled asset — both publish into the same flow.
    val podState by remember(feedUrl) { app.repo.podcastFlow(feedUrl) }
        .collectAsState(initial = app.repo.cached(feedUrl))
    LaunchedEffect(feedUrl) {
        app.repo.ensureLoaded(feedUrl)
    }
    // Plain local val so the existing smart-cast-dependent code below keeps
    // compiling (delegated state properties can't be smart cast). Refreshes
    // on every recomposition, including the one triggered by the load above.
    val pod = podState
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val playerState by controller.state.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val settings = remember { com.lofipod.app.data.Settings(app) }
    val showPlayedInList by settings.showPlayedInList.collectAsState(initial = true)
    val autoArchiveDays by settings.autoArchiveDays.collectAsState(initial = 3)
    val autoplayDirectionUp by settings.autoplayDirectionUp.collectAsState(initial = true)
    val sortOrders by settings.episodeSortOrders.collectAsState(initial = emptyMap())
    val sortOrder = sortOrders[feedUrl] ?: com.lofipod.app.data.Settings.EPISODE_SORT_FEED

    val episodeStates = remember { mutableStateMapOf<String, EpisodeUiState>() }
    var showArchived by remember { mutableStateOf(false) }
    // In-feed search (v0.11) — lives in the search bar above the list.
    // Keyed on the feed so navigating to another podcast never carries a
    // stale query along.
    var episodeFilter by remember(feedUrl) { mutableStateOf("") }

    // Note texts per guid, so the search bar reaches into the user's own
    // notes. One-shot per feed (same pattern as the kabod meta lines):
    // notes are written from the Player, not while browsing this list, so
    // a live observer would only buy staleness-proofing nobody needs.
    // getAll + in-memory filter beats a per-episode query fan-out; a
    // single user's whole journal is at most a few hundred rows.
    var noteTextsByGuid by remember(feedUrl) {
        mutableStateOf<Map<String, List<String>>>(emptyMap())
    }
    LaunchedEffect(pod) {
        if (pod == null) return@LaunchedEffect
        val guids = pod.episodes.mapTo(HashSet()) { it.guid }
        noteTextsByGuid = withContext(Dispatchers.IO) {
            app.db.episodeNoteEntryDao().getAll()
                .filter { it.guid in guids }
                .groupBy({ it.guid }, { it.text })
        }
    }

    // Kabod pack metadata per guid — "Part N · <scripture>" line shown on
    // each episode row, so the sermon-series structure that previously only
    // surfaced in the Player's Details tab is visible while browsing the
    // pack. Empty for regular RSS feeds (single indexed query, kabod only).
    // Keyed on THIS screen's feedUrl, never the episode's kabod row alone:
    // a sermon cross-listed in a church feed and a pack (one shared guid,
    // spec amendment A1) reads as a plain feed episode in the church feed.
    val isPackFeed = feedUrl.startsWith("kabod://")
    var kabodRows by remember(feedUrl) {
        mutableStateOf<List<com.lofipod.app.data.db.EpisodeKabodEntity>>(emptyList())
    }
    LaunchedEffect(feedUrl) {
        if (!isPackFeed) return@LaunchedEffect
        val packId = feedUrl.removePrefix("kabod://")
        kabodRows = withContext(Dispatchers.IO) {
            app.db.episodeKabodDao().getForPack(packId)
        }
    }
    // Multi-preacher packs (v0.11.8): the pack's preachers in order of
    // first appearance, with counts — empty for single-preacher packs and
    // plain feeds, which get no chips and no speaker credit. Read from the
    // parsed pack's Episode.speaker (item kabod:speaker, else the
    // channel's), the same field the player's hidden-preacher skip uses.
    val preachers = remember(pod, isPackFeed) {
        if (!isPackFeed || pod == null) emptyList()
        else com.lofipod.app.data.PreacherFilter.preachersOf(pod.episodes.map { it.speaker })
            .takeIf { com.lofipod.app.data.PreacherFilter.isMultiPreacher(it) }
            ?: emptyList()
    }
    val hiddenSpeakersByFeed by settings.hiddenSpeakers.collectAsState(initial = emptyMap())
    val hiddenPreachers = remember(preachers, hiddenSpeakersByFeed, feedUrl) {
        com.lofipod.app.data.PreacherFilter.effectiveHidden(preachers, hiddenSpeakersByFeed[feedUrl])
    }
    val allPreachersHidden = com.lofipod.app.data.PreacherFilter.allHidden(preachers, hiddenPreachers)
    val kabodLineByGuid = remember(kabodRows, pod, preachers) {
        // The speaker joins the line only when the pack HAS several — on
        // a single-preacher pack it would repeat the same name on every row.
        val speakerByGuid = if (preachers.isEmpty()) emptyMap()
        else pod?.episodes?.associate { it.guid to it.speaker }.orEmpty()
        // Sermons by book gather many preachers, so no "Part N" (the
        // number only orders autoplay there); Kabod packs keep it.
        val showParts = com.lofipod.app.data.Sources.showsPartNumbers(feedUrl.removePrefix("kabod://"))
        kabodRows.mapNotNull { row ->
            EpisodeListLabels.kabodLine(
                row.partNumber.takeIf { showParts }, row.scripture, speakerByGuid[row.guid]
            )
                ?.let { row.guid to it }
        }.toMap()
    }
    // Fast-scroll bubble labels for a pack listed in its own (passage)
    // order: "John 10" from the kabod row's structured start reference.
    // Dates mean nothing there — the multi-preacher John pack runs
    // 2004-2026 sermons in passage order, so MM/yy jumped back and forth.
    val passageLabelByGuid = remember(kabodRows) {
        kabodRows.mapNotNull { row ->
            EpisodeListLabels.passageLabel(row.scriptureBook, row.scriptureStartCh)
                ?.let { row.guid to it }
        }.toMap()
    }

    // Bulk-selection mode (v0.10.15+). Long-press any episode row to
    // enter; selection set tracks chosen guids. Top bar transforms while
    // non-empty (count + Done + bulk actions). Tap in selection mode
    // toggles the tapped row's membership rather than opening the row.
    var selection by remember { mutableStateOf(emptySet<String>()) }
    val inSelectionMode = selection.isNotEmpty()

    // System back gesture exits selection mode rather than navigating
    // away. The user's mental model after entering selection mode is
    // "I'm in a sub-mode of this screen" — popping the screen would
    // discard their selection silently.
    BackHandler(enabled = inSelectionMode) {
        selection = emptySet()
    }

    // Auto-archive sweep. Runs every time the screen is entered (cheap —
    // single indexed query); per-episode row state comes from the live
    // observer below. [autoArchiveDays] in the key list re-runs the sweep if
    // the user changes the horizon while staying on the screen.
    LaunchedEffect(pod, autoArchiveDays) {
        if (pod == null) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val dao = app.db.episodeStateDao()
            // 0 days = "off" — skip the sweep entirely. Otherwise the cutoff
            // is now minus N days (matched to lastPlayedMillis).
            if (autoArchiveDays > 0) {
                val cutoff = System.currentTimeMillis() -
                    autoArchiveDays.toLong() * 24L * 3600L * 1000L
                val eligible = dao.guidsEligibleForAutoArchive(feedUrl, cutoff)
                if (eligible.isNotEmpty()) {
                    dao.bulkArchive(eligible, System.currentTimeMillis())
                    // Archived episodes don't need their downloads taking up disk.
                    val haveDownloads = app.downloadsApi.byId.value.keys
                    for (g in eligible) {
                        if (g in haveDownloads) app.downloadsApi.remove(g)
                    }
                }
            }
        }
    }

    // Mark the feed visited — clears its "N new" badge on the Catalog.
    // Keyed on the live podcast, so it stamps when the screen opens AND
    // again whenever this feed's list changes while it's open: episodes a
    // refresh adds mid-visit appear right here in front of the user, so
    // they've been seen. (The badge counts first-seen time, so an episode
    // that lands AFTER the user leaves is still new next time.)
    LaunchedEffect(pod) {
        if (pod == null) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            app.db.feedVisitDao().upsert(
                com.lofipod.app.data.db.FeedVisitEntity(
                    feedUrl, System.currentTimeMillis()
                )
            )
        }
    }

    // Live per-episode state. A Room Flow over this feed's rows replaces
    // the old one-shot dao.get loop, which froze every row at its
    // screen-entry snapshot: an episode finishing (or its "Reached" mark
    // advancing) while the list was open never showed until the screen
    // was re-entered. Only rows whose UI snapshot actually changed are
    // written, so a 10 s position tick on the playing episode touches one
    // map entry. The optimistic writes in the action handlers below still
    // land first; the observer then confirms them from the DB.
    //
    // The rows themselves are read BY GUID, not by feedUrl. An episode_state
    // row keeps the feedUrl it was first created under (and a backup import
    // writes the backup's), so episodes of a feed whose URL has since moved
    // in Sources.kt — or that share guids with a sibling feed — have rows
    // under another feedUrl; filtering on the current URL showed them as
    // never played, unhidden, heartless and unarchived. observeForFeed is
    // kept only as the invalidation trigger: Room re-runs it (and emits) on
    // every write to episode_state, whichever feed the row belongs to. Each
    // emission re-reads this list's guids on IO, chunked under SQLite's
    // 999-bound-variable limit for older devices.
    LaunchedEffect(pod) {
        val p = pod ?: return@LaunchedEffect
        val guids = p.episodes.map { it.guid }.distinct()
        val dao = app.db.episodeStateDao()
        dao.observeForFeed(feedUrl).collect { _ ->
            val rows = withContext(Dispatchers.IO) {
                guids.chunked(900).flatMap { dao.getByGuids(it) }
            }
            for (row in rows) {
                val ui = row.toUiState()
                if (episodeStates[row.guid] != ui) episodeStates[row.guid] = ui
            }
        }
    }
    // Finished episode parked at its end (car-PLAY guard) — such a row
    // reads as finished ("Replay" + check), not as the generic current row.
    val parkedFinishedGuid by com.lofipod.app.player.AutoplayConfirmBridge
        .parkedFinishedGuid.collectAsState()

    val downloadsByGuid by app.downloadsApi.byId.collectAsState()
    val queueGuids by app.db.queueEntryDao().observeAll()
        .collectAsState(initial = emptyList())
    val queueSet = remember(queueGuids) { queueGuids.map { it.guid }.toSet() }

    val archivedCount = episodeStates.values.count { it.archivedAt > 0 }
    val filterQuery = episodeFilter.trim()
    // Which episodes matched ONLY through a note needs to be knowable at
    // render time, so the note search runs first into its own map: guid ->
    // the first matching note's text, used both as a match source in the
    // filter below and as the snippet the row surfaces. Recomputed per
    // keystroke over the (small) notes map, never the episode list.
    val noteMatchByGuid: Map<String, String> = remember(filterQuery, noteTextsByGuid) {
        if (filterQuery.isEmpty()) emptyMap()
        else buildMap {
            for ((guid, texts) in noteTextsByGuid) {
                val hit = texts.firstOrNull { it.contains(filterQuery, ignoreCase = true) }
                if (hit != null) put(guid, hit)
            }
        }
    }
    val filteredEpisodes = (pod?.episodes ?: emptyList()).filter { ep ->
        val s = episodeStates[ep.guid]
        val archived = (s?.archivedAt ?: 0L) > 0L
        val played = s?.isPlayed == true
        val visibilityOk = when {
            showArchived -> true
            archived -> false
            !showPlayedInList && played -> false
            else -> true
        }
        // Preacher chips (multi-preacher packs only; hiddenPreachers is
        // empty everywhere else). Applies under search and showArchived
        // too — the chip row stays on screen, so the reason is visible.
        val preacherOk = com.lofipod.app.data.PreacherFilter.isVisible(ep.speaker, hiddenPreachers)
        // Titles, descriptions, speakers, and the user's notes.
        // Descriptions are matched raw (HTML and all) — stripping every
        // description on every keystroke would cost more than the
        // occasional match on markup is worth, and real queries are words,
        // not tag soup. The speaker is how a multi-preacher pack is
        // searched by preacher ("white", "durbin").
        visibilityOk && preacherOk && (
            filterQuery.isEmpty() ||
                ep.title.contains(filterQuery, ignoreCase = true) ||
                ep.description?.contains(filterQuery, ignoreCase = true) == true ||
                ep.speaker?.contains(filterQuery, ignoreCase = true) == true ||
                noteMatchByGuid.containsKey(ep.guid)
            )
    }
    // Sort AFTER filtering, per the feed's persisted preference. Feed
    // order (the default) is the RSS document's own sequence — most
    // shows publish newest-first, but series feeds and kabod packs run
    // in reading/part order, which is why this is a per-feed choice.
    // Undated episodes sink to the bottom under either explicit sort
    // (sortedBy is stable, so they keep their feed order among
    // themselves). Display-only: the autoplay feed-walk works over the
    // feed's own order + the direction setting, never this list.
    val visibleEpisodes = when (sortOrder) {
        com.lofipod.app.data.Settings.EPISODE_SORT_NEWEST ->
            filteredEpisodes.sortedByDescending { it.pubDateMillis ?: Long.MIN_VALUE }
        com.lofipod.app.data.Settings.EPISODE_SORT_OLDEST ->
            filteredEpisodes.sortedBy { it.pubDateMillis ?: Long.MAX_VALUE }
        else -> filteredEpisodes
    }
    // Passage-ordered pack = a kabod:// feed in its own feed order (the
    // `else` branch above); either explicit date sort keeps date bubbles.
    val passageBubbles = isPackFeed &&
        sortOrder != com.lofipod.app.data.Settings.EPISODE_SORT_NEWEST &&
        sortOrder != com.lofipod.app.data.Settings.EPISODE_SORT_OLDEST

    // Bulk actions only ever act on rows the user can SEE. The full
    // `selection` is kept as built — a search, a hidden preacher chip, or
    // Show played / Show archived can hide selected rows, and a typo (or a
    // query that matches nothing) must not wipe a selection built across
    // several queries — but the "N selected" count and Archive / Download
    // / Mark played / Mark unplayed / Queue use selection ∩ visible rows
    // only, so nothing off screen is ever touched. Selection mode itself
    // is gated on the full set (see inSelectionMode), so it survives a
    // no-match query. Only computed while selecting.
    val selectionView = if (!inSelectionMode) EpisodeListLabels.SelectionView(emptySet(), 0)
    else EpisodeListLabels.selectionView(selection, visibleEpisodes.mapTo(HashSet()) { it.guid })
    val selectionTargets = selectionView.targets
    // The one prune left: rows that truly LEFT the feed (a pack content
    // update dropping an item) can never come back on screen, so they'd
    // keep selection mode open with nothing to show for it. Keyed on the
    // feed's guid set, not the visible list, so search / chips / toggles
    // never prune.
    val feedGuids = remember(pod) { pod?.episodes?.mapTo(HashSet()) { it.guid } }
    LaunchedEffect(feedGuids, inSelectionMode) {
        if (!inSelectionMode) return@LaunchedEffect
        val inFeed = feedGuids ?: return@LaunchedEffect
        val pruned = EpisodeListLabels.pruneSelection(selection, inFeed)
        if (pruned.size != selection.size) selection = pruned
    }

    // Scroll-to-now-playing on entry. One-shot per screen instance: when the
    // visible list first contains the current episode (paused or playing),
    // animate to its position. Subsequent scrolls aren't auto-driven — once
    // the user has been pointed at the right row, manual scrolling owns the
    // viewport. Keys on size + currentEpisodeGuid because the filtered list's
    // identity changes every recomposition; size is a stable proxy for "list
    // contents settled."
    val listState = rememberLazyListState()
    var didInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(visibleEpisodes.size, playerState.currentEpisodeGuid) {
        if (didInitialScroll) return@LaunchedEffect
        val guid = playerState.currentEpisodeGuid ?: return@LaunchedEffect
        if (visibleEpisodes.isEmpty()) return@LaunchedEffect
        val idx = visibleEpisodes.indexOfFirst { it.guid == guid }
        if (idx >= 0) {
            listState.animateScrollToItem(idx)
            didInitialScroll = true
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            // Top bar morphs in selection mode (v0.10.15+):
            //   normal       — [back] Podcast title | [Archive-visibility-toggle]
            //   selection-on — [X close] "N selected" | [Archive] [Download] [Mark played]
            // Speed icon was removed in v0.10.15 per user direction. The
            // per-podcast default-speed override still applies if previously
            // set (lives in podcast_state); no in-app UI to edit it now.
            if (inSelectionMode) {
                TopAppBar(
                    title = {
                        Column {
                            Text("${selectionTargets.size} selected", maxLines = 1)
                            // Selected rows the current search / chips /
                            // toggles hide: kept, but out of every action.
                            if (selectionView.hiddenCount > 0) {
                                Text(
                                    "+${selectionView.hiddenCount} not shown",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { selection = emptySet() }) {
                            Icon(
                                painterResource(R.drawable.close_24),
                                contentDescription = "Clear selection",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                    },
                    actions = {
                        // Bulk archive. Always archives (no toggle); the
                        // snackbar's Undo restores the prior archivedAt of
                        // every row (an already-archived row re-archived
                        // under showArchived keeps its ORIGINAL timestamp on
                        // undo, not zero). Download cleanup is deferred until
                        // the undo window closes so an undone archive is
                        // lossless — nothing to re-download.
                        IconButton(enabled = selectionTargets.isNotEmpty(), onClick = {
                            val targets = selectionTargets.toList()
                            selection = EpisodeListLabels.afterBulkAction(selection, targets)
                            scope.launch {
                                val priorUi = targets.associateWith { episodeStates[it] }
                                val priorArchived = withContext(Dispatchers.IO) {
                                    val dao = app.db.episodeStateDao()
                                    val prior = dao.getByGuids(targets)
                                        .associate { it.guid to it.archivedAt }
                                    val now = System.currentTimeMillis()
                                    for (g in targets) {
                                        // Ensure row exists, then archive.
                                        val ep = pod?.episodes?.find { it.guid == g } ?: continue
                                        upsertState(app, ep, pod)
                                        dao.setArchivedAt(g, now)
                                    }
                                    prior
                                }
                                // Update in-memory UI state so the rows
                                // reflect archived immediately.
                                val now = System.currentTimeMillis()
                                for (g in targets) {
                                    episodeStates[g] = (episodeStates[g] ?: EpisodeUiState())
                                        .copy(archivedAt = now)
                                }
                                val result = snackbarHostState.showSnackbar(
                                    "Archived ${targets.size}",
                                    actionLabel = "Undo",
                                    duration = SnackbarDuration.Long,
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    withContext(Dispatchers.IO) {
                                        val dao = app.db.episodeStateDao()
                                        for (g in targets) {
                                            dao.setArchivedAt(g, priorArchived[g] ?: 0L)
                                        }
                                    }
                                    for (g in targets) {
                                        priorUi[g]?.let { episodeStates[g] = it }
                                            ?: episodeStates.remove(g)
                                    }
                                } else {
                                    // Committed: archived episodes don't need
                                    // their downloads taking up disk. (If the
                                    // user leaves the screen inside the undo
                                    // window this cleanup is skipped — the
                                    // auto-download TTL sweep still catches
                                    // auto rows, and disk beats data.)
                                    val haveDownloads = app.downloadsApi.byId.value.keys
                                    for (g in targets) {
                                        if (g in haveDownloads) app.downloadsApi.remove(g)
                                    }
                                }
                            }
                        }) {
                            Icon(
                                painterResource(R.drawable.archive_24),
                                contentDescription = "Archive selected",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        // Bulk download. Starts downloads for any selected
                        // episodes that don't already have one in flight /
                        // completed. Manual user-driven, so we use the
                        // inline start path (no autoplay delayed-fire).
                        IconButton(enabled = selectionTargets.isNotEmpty(), onClick = {
                            val targets = selectionTargets.toList()
                            selection = EpisodeListLabels.afterBulkAction(selection, targets)
                            scope.launch {
                                val startedGuids = mutableListOf<String>()
                                // Auto-download rows this action dropped to claim
                                // a queued job, so Undo can put them back.
                                val claimedAuto = mutableListOf<com.lofipod.app.data.db.AutoDownloadEntity>()
                                val byId = app.downloadsApi.byId.value
                                for (g in targets) {
                                    val ep = pod?.episodes?.find { it.guid == g } ?: continue
                                    val existing = byId[g]
                                    if (existing?.state == LofiDownload.State.QUEUED) {
                                        // Already queued, maybe as an automatic
                                        // YouTube start that could still stand
                                        // down when its slot comes: claim it as
                                        // the user's (start() upgrades a waiting
                                        // job to manual and returns false), and
                                        // drop the auto flag so it keeps no expiry.
                                        withContext(Dispatchers.IO) {
                                            app.db.autoDownloadDao().get(g)?.let { claimedAuto.add(it) }
                                            app.db.autoDownloadDao().delete(g)
                                        }
                                        app.downloadsApi.start(ep)
                                        continue
                                    }
                                    if (existing != null &&
                                        existing.state != LofiDownload.State.FAILED
                                    ) {
                                        // DOWNLOADING / COMPLETED — skip.
                                        continue
                                    }
                                    withContext(Dispatchers.IO) {
                                        upsertState(app, ep, pod)
                                        // Bulk-download is explicit user
                                        // intent; clear any auto-download
                                        // flag so the finished-TTL sweep
                                        // doesn't auto-remove it later.
                                        app.db.autoDownloadDao().delete(g)
                                    }
                                    app.downloadsApi.start(ep)
                                    startedGuids.add(g)
                                }
                                val started = startedGuids.size
                                val result = snackbarHostState.showSnackbar(
                                    if (started == targets.size) "Downloading ${targets.size}"
                                    else "Downloading $started of ${targets.size} (rest already in flight)",
                                    actionLabel = "Undo",
                                    duration = SnackbarDuration.Long,
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    // Undo only what THIS action started —
                                    // downloads that were already in flight
                                    // before the tap are left alone.
                                    for (g in startedGuids) app.downloadsApi.remove(g)
                                    // A claimed queued job keeps going (it was
                                    // already in flight before the tap), but gets
                                    // its auto-download flag back: not if its
                                    // download was removed meanwhile (that would
                                    // revive it), and with a fresh clock if it
                                    // finished meanwhile (the completion renewal
                                    // found no row to renew).
                                    if (claimedAuto.isNotEmpty()) {
                                        val now = app.downloadsApi.byId.value
                                        withContext(Dispatchers.IO) {
                                            for (row in claimedAuto) {
                                                val state = now[row.guid]?.state ?: continue
                                                app.db.autoDownloadDao().upsert(
                                                    if (state == LofiDownload.State.COMPLETED)
                                                        row.copy(createdAt = System.currentTimeMillis())
                                                    else row
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }) {
                            Icon(
                                painterResource(R.drawable.download_24),
                                contentDescription = "Download selected",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        // Bulk mark-played. Latches the durable completion
                        // (completedAt; furthest = duration) — the playhead
                        // and recency are left alone. Undo restores each
                        // row's full prior progress (position, duration,
                        // lastPlayed, furthest, completedAt).
                        IconButton(enabled = selectionTargets.isNotEmpty(), onClick = {
                            val targets = selectionTargets.toList()
                            selection = EpisodeListLabels.afterBulkAction(selection, targets)
                            scope.launch {
                                val priorUi = targets.associateWith { episodeStates[it] }
                                val now = System.currentTimeMillis()
                                val (priorRows, written) = withContext(Dispatchers.IO) {
                                    val dao = app.db.episodeStateDao()
                                    val prior = dao.getByGuids(targets).associateBy { it.guid }
                                    val written = mutableMapOf<String, Long>()
                                    for (g in targets) {
                                        val ep = pod?.episodes?.find { it.guid == g } ?: continue
                                        upsertState(app, ep, pod)
                                        // 0 = unknown: markCompleted keeps
                                        // the stored duration in that case.
                                        val dur = (prior[g]?.durationMs?.takeIf { it > 0 })
                                            ?: (episodeStates[g]?.durationMs?.takeIf { it > 0 })
                                            ?: ep.durationSeconds?.let { it * 1000L }
                                            ?: 0L
                                        dao.markCompleted(g, now, dur)
                                        written[g] = dur
                                    }
                                    Pair(prior, written)
                                }
                                for ((g, dur) in written) {
                                    val s = episodeStates[g] ?: EpisodeUiState()
                                    episodeStates[g] = s.copy(
                                        completedAt = s.completedAt.takeIf { it > 0 } ?: now,
                                        furthestMs = maxOf(s.furthestMs, dur),
                                        durationMs = if (dur > 0) dur else s.durationMs,
                                    )
                                }
                                val result = snackbarHostState.showSnackbar(
                                    "Marked ${written.size} played",
                                    actionLabel = "Undo",
                                    duration = SnackbarDuration.Long,
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    withContext(Dispatchers.IO) {
                                        val dao = app.db.episodeStateDao()
                                        for ((g, dur) in written) {
                                            val p = priorRows[g]
                                            if (p != null) dao.restoreProgress(
                                                g, p.positionMs, p.durationMs,
                                                p.lastPlayedMillis, p.furthestMs, p.completedAt,
                                            )
                                            // Row created by this action:
                                            // back to never-played (keeping
                                            // the learned duration is
                                            // harmless).
                                            else dao.restoreProgress(g, 0L, dur, 0L, 0L, 0L)
                                        }
                                    }
                                    for (g in written.keys) {
                                        priorUi[g]?.let { episodeStates[g] = it }
                                            ?: episodeStates.remove(g)
                                    }
                                }
                            }
                        }) {
                            Icon(
                                painterResource(R.drawable.check_circle_24),
                                contentDescription = "Mark selected played",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        // Overflow: the less-frequent bulk actions live in a
                        // labeled menu — five bare icons would crowd a 360dp
                        // top bar, and "mark unplayed" needs words to not be
                        // mistaken for a rewind. Box wrapper anchors the menu
                        // to this icon (matches the app's other overflows).
                        var bulkMenuOpen by remember { mutableStateOf(false) }
                        Box {
                        IconButton(enabled = selectionTargets.isNotEmpty(), onClick = { bulkMenuOpen = true }) {
                            Icon(
                                painterResource(R.drawable.more_vert_24),
                                contentDescription = "More bulk actions",
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = bulkMenuOpen,
                            onDismissRequest = { bulkMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("Mark as unplayed") },
                                enabled = selectionTargets.isNotEmpty(),
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.replay_24), contentDescription = null)
                                },
                                onClick = {
                                    bulkMenuOpen = false
                                    val targets = selectionTargets.toList()
                                    selection = EpisodeListLabels.afterBulkAction(selection, targets)
                                    scope.launch {
                                        val priorUi = targets.associateWith { episodeStates[it] }
                                        // The loaded episode (if selected and
                                        // paused) leaves its finished end NOW,
                                        // before the DB clear — see
                                        // PlayerController.onMarkedUnplayed.
                                        // Kept for the Undo below.
                                        val rewinds = targets.mapNotNull { controller.onMarkedUnplayed(it) }
                                        val priorRows = withContext(Dispatchers.IO) {
                                            val dao = app.db.episodeStateDao()
                                            val prior = dao.getByGuids(targets).associateBy { it.guid }
                                            for (g in targets) {
                                                val ep = pod?.episodes?.find { it.guid == g } ?: continue
                                                upsertState(app, ep, pod)
                                                // Forget completion AND the furthest
                                                // mark; playhead back to zero. The
                                                // duration and recency stay.
                                                dao.clearProgress(g)
                                            }
                                            prior
                                        }
                                        for (g in targets) {
                                            val s = episodeStates[g] ?: EpisodeUiState()
                                            episodeStates[g] = s.copy(
                                                positionMs = 0L, furthestMs = 0L, completedAt = 0L,
                                            )
                                        }
                                        val result = snackbarHostState.showSnackbar(
                                            "Marked ${targets.size} unplayed",
                                            actionLabel = "Undo",
                                            duration = SnackbarDuration.Long,
                                        )
                                        if (result == SnackbarResult.ActionPerformed) {
                                            withContext(Dispatchers.IO) {
                                                val dao = app.db.episodeStateDao()
                                                for (g in targets) {
                                                    val p = priorRows[g] ?: continue
                                                    dao.restoreProgress(
                                                        g, p.positionMs, p.durationMs,
                                                        p.lastPlayedMillis, p.furthestMs, p.completedAt,
                                                    )
                                                }
                                            }
                                            // Put the live player back too (and
                                            // re-park a finished one), unless the
                                            // listener has moved it since.
                                            for (r in rewinds) controller.undoMarkedUnplayed(r)
                                            for (g in targets) {
                                                priorUi[g]?.let { episodeStates[g] = it }
                                                    ?: episodeStates.remove(g)
                                            }
                                        }
                                    }
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Add to queue") },
                                enabled = selectionTargets.isNotEmpty(),
                                leadingIcon = {
                                    Icon(painterResource(R.drawable.playlist_add_24), contentDescription = null)
                                },
                                onClick = {
                                    bulkMenuOpen = false
                                    val targets = selectionTargets.toList()
                                    selection = EpisodeListLabels.afterBulkAction(selection, targets)
                                    scope.launch {
                                        val p = pod ?: return@launch
                                        val added = mutableListOf<String>()
                                        val queued = queueSet
                                        for (g in targets) {
                                            if (g in queued) continue
                                            val ep = p.episodes.find { it.guid == g } ?: continue
                                            controller.enqueue(
                                                ep,
                                                podcastTitle = p.title,
                                                podcastArt = p.artworkUrl,
                                            )
                                            added.add(g)
                                        }
                                        val result = snackbarHostState.showSnackbar(
                                            if (added.size == targets.size) "Queued ${added.size}"
                                            else "Queued ${added.size} of ${targets.size} (rest already queued)",
                                            actionLabel = "Undo",
                                            duration = SnackbarDuration.Long,
                                        )
                                        if (result == SnackbarResult.ActionPerformed) {
                                            // Only what THIS action queued —
                                            // rows that were already in the
                                            // queue before stay put.
                                            for (g in added) controller.removeFromQueue(g)
                                        }
                                    }
                                },
                            )
                        }
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = { Text(pod?.title ?: "Loading…", maxLines = 1) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(
                                painterResource(R.drawable.arrow_back_24),
                                contentDescription = "Back",
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    },
                    actions = {
                        // List menu: sort order plus played-visibility — every
                        // "how does this list read" knob in one place. A menu
                        // rather than blind cycle-toggles so the states are
                        // visible and labeled; the icon tints primary while
                        // ANY non-default view is active (sorted, played
                        // hidden, or a preacher chip off), matching the
                        // archive toggle's treatment.
                        Box {
                            var sortMenuOpen by remember { mutableStateOf(false) }
                            IconButton(onClick = { sortMenuOpen = true }) {
                                Icon(
                                    painterResource(R.drawable.swap_vert_24),
                                    contentDescription = "List options",
                                    tint = if (
                                        sortOrder != com.lofipod.app.data.Settings.EPISODE_SORT_FEED ||
                                        !showPlayedInList ||
                                        hiddenPreachers.isNotEmpty()
                                    ) MaterialTheme.colorScheme.primary
                                    else LocalContentColor.current,
                                    modifier = Modifier.size(26.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = sortMenuOpen,
                                onDismissRequest = { sortMenuOpen = false },
                            ) {
                                // "Feed order" label deliberately vague about
                                // direction — it IS whatever the publisher
                                // chose (part order for kabod packs).
                                val options = listOf(
                                    com.lofipod.app.data.Settings.EPISODE_SORT_FEED to "Feed order",
                                    com.lofipod.app.data.Settings.EPISODE_SORT_NEWEST to "Newest first",
                                    com.lofipod.app.data.Settings.EPISODE_SORT_OLDEST to "Oldest first",
                                )
                                for ((value, label) in options) {
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        trailingIcon = if (sortOrder == value) {
                                            {
                                                Icon(
                                                    painterResource(R.drawable.check_24),
                                                    contentDescription = "Active",
                                                    tint = MaterialTheme.colorScheme.primary,
                                                )
                                            }
                                        } else null,
                                        onClick = {
                                            sortMenuOpen = false
                                            scope.launch {
                                                settings.setEpisodeSortOrder(feedUrl, value)
                                            }
                                        },
                                    )
                                }
                                HorizontalDivider()
                                // Visibility, not order — but the same "how
                                // this list reads" menu. Moved here from
                                // Settings (v0.11, per user direction): the
                                // toggle only affects browsing this list, so
                                // its switch lives where it acts. The check
                                // marks the ON state; the list changes behind
                                // the closing menu as feedback.
                                DropdownMenuItem(
                                    text = { Text("Show played") },
                                    trailingIcon = if (showPlayedInList) {
                                        {
                                            Icon(
                                                painterResource(R.drawable.check_24),
                                                contentDescription = "On",
                                                tint = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    } else null,
                                    onClick = {
                                        sortMenuOpen = false
                                        scope.launch {
                                            settings.setShowPlayedInList(!showPlayedInList)
                                        }
                                    },
                                )
                                // Hidden preachers tint the icon above, so
                                // the menu owes a way to undo them too (the
                                // chips may be scrolled out of view on a
                                // long preacher list).
                                if (hiddenPreachers.isNotEmpty()) {
                                    DropdownMenuItem(
                                        text = {
                                            Text("Show all preachers (${hiddenPreachers.size} hidden)")
                                        },
                                        onClick = {
                                            sortMenuOpen = false
                                            scope.launch { settings.showAllSpeakers(feedUrl) }
                                        },
                                    )
                                }
                            }
                        }
                        // Archive visibility toggle. The icon flips between open and
                        // closed-archive boxes so the active state reads at a glance.
                        IconButton(onClick = { showArchived = !showArchived }) {
                            Icon(
                                if (showArchived) painterResource(R.drawable.unarchive_24) else painterResource(R.drawable.archive_24),
                                contentDescription = if (showArchived)
                                    "Hide archived ($archivedCount)"
                                else "Show archived ($archivedCount)",
                                tint = if (showArchived) MaterialTheme.colorScheme.primary
                                       else LocalContentColor.current,
                                modifier = Modifier.size(26.dp)
                            )
                        }
                    }
                )
            }
        }
    ) { padding ->
        if (pod == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text("Loading feed…")
            }
            return@Scaffold
        }
        Column(Modifier.fillMaxSize().padding(padding)) {
        // Search bar (v0.11): full-width pill under the top bar — the top
        // bar keeps the VIEW options (list menu, archived). Searches this
        // feed's titles, descriptions, AND the user's own notes; a row
        // that matched only through a note says so with a highlighted
        // snippet (see NoteMatchSnippet). The v0.11-era "Unplayed" chip
        // that shared this row is gone: played episodes auto-archive
        // within days, so a dedicated unplayed filter mostly duplicated
        // the archive machinery (played-visibility now lives in the list
        // menu above).
        OutlinedTextField(
            value = episodeFilter,
            onValueChange = { episodeFilter = it },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            shape = RoundedCornerShape(28.dp),
            placeholder = { Text("Search titles, descriptions, notes") },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyMedium,
            leadingIcon = {
                Icon(
                    painterResource(R.drawable.search_24),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
            },
            trailingIcon = if (episodeFilter.isNotEmpty()) {
                {
                    IconButton(onClick = { episodeFilter = "" }) {
                        Icon(
                            painterResource(R.drawable.close_24),
                            contentDescription = "Clear search",
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else null,
        )
        // Preacher chips — multi-preacher kabod packs only (empty list
        // otherwise). Fixed above the list rather than as its first item:
        // the list's indices are shared with the fast scroller and the
        // scroll-to-now-playing jump, and the chips should stay reachable
        // while deep in a long pack.
        if (preachers.isNotEmpty()) {
            PreacherChipRow(
                preachers = preachers,
                hidden = hiddenPreachers,
                onToggle = { name ->
                    val hide = name !in hiddenPreachers
                    scope.launch {
                        settings.setSpeakerHidden(
                            feedUrl, name, hidden = hide,
                            keepOnly = preachers.map { it.name },
                        )
                    }
                },
                onShowOnly = { name ->
                    scope.launch {
                        settings.showOnlySpeaker(feedUrl, name, preachers.map { it.name })
                    }
                },
            )
        }
        Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            items(visibleEpisodes, key = { it.guid }) { ep ->
                val s = episodeStates[ep.guid] ?: EpisodeUiState()
                val isCurrent = playerState.currentEpisodeGuid == ep.guid
                val isSelected = ep.guid in selection
                EpisodeRow(
                    ep = ep,
                    podcastArt = pod.artworkUrl,
                    kabodLine = kabodLineByGuid[ep.guid],
                    noteMatch = noteMatchByGuid[ep.guid],
                    searchQuery = filterQuery,
                    state = s,
                    isQueued = ep.guid in queueSet,
                    download = downloadsByGuid[ep.guid],
                    isCurrent = isCurrent,
                    isPlaying = isCurrent && playerState.isPlaying,
                    isParkedFinished = isCurrent && parkedFinishedGuid == ep.guid,
                    autoplayDirectionUp = autoplayDirectionUp,
                    inSelectionMode = inSelectionMode,
                    isSelected = isSelected,
                    onLongPress = {
                        // Toggle this guid in the selection set. Entering
                        // selection mode if previously empty; staying in
                        // it otherwise.
                        selection = if (ep.guid in selection) selection - ep.guid
                                    else selection + ep.guid
                    },
                    onPlay = {
                        if (inSelectionMode) {
                            selection = if (ep.guid in selection) selection - ep.guid
                                        else selection + ep.guid
                        } else if (isCurrent) controller.togglePlay()
                        else onPlay(ep, pod)
                    },
                    onPreviewTitle = {
                        // In selection mode, a title tap toggles selection
                        // rather than opening the preview — consistent
                        // with the rest of the row's tap targets so the
                        // user doesn't escape selection mode by accident.
                        if (inSelectionMode) {
                            selection = if (ep.guid in selection) selection - ep.guid
                                        else selection + ep.guid
                        } else onPreview(ep)
                    },
                    onShare = { ctx.shareEnclosure(ep.audioUrl, ep.title) },
                    onToggleAutoplayDirection = {
                        val nextUp = !autoplayDirectionUp
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                settings.setAutoplayDirectionUp(nextUp)
                            }
                            // Snackbar dismisses on its own after ~3 seconds
                            // (Material Short duration). Sticking to a single
                            // line so it doesn't crowd out the cards behind.
                            // Date-based wording (not "up/down the list"):
                            // the sort control can flip the list's visual
                            // direction, but the walk is always by date.
                            snackbarHostState.showSnackbar(
                                if (nextUp) "Autoplay: toward newer episodes"
                                else "Autoplay: toward older episodes",
                                duration = SnackbarDuration.Short
                            )
                        }
                    },
                    onCycleHeart = {
                        val next = (s.favoriteTier + 1) % 3
                        episodeStates[ep.guid] = s.copy(favoriteTier = next)
                        scope.launch {
                            upsertState(app, ep, pod, newTier = next)
                            // Promotions surface in the notes system as a
                            // canned auto-note (no-op on the clear-to-0 leg).
                            // Position: live player position if this episode
                            // is loaded, else its persisted resume position.
                            val posMs = if (playerState.currentEpisodeGuid == ep.guid)
                                controller.currentPositionMs() else s.positionMs
                            com.lofipod.app.data.recordPromotionNote(
                                app.db, ep.guid, next, posMs
                            )
                            // Promotion to tier 2 drops a checkpoint into the
                            // global history so the moment of anointment is
                            // recoverable later. Snackbar gives the user a
                            // beat of feedback that something else happened
                            // beyond just the heart filling in.
                            if (next == 2) {
                                controller.recordMostExcellentPromotion(ep.guid)
                                snackbarHostState.showSnackbar("Promoted to most-excellent")
                            }
                        }
                    },
                    onToggleDownload = {
                        val d = downloadsByGuid[ep.guid]
                        if (d == null || d.state == LofiDownload.State.FAILED) {
                            scope.launch {
                                upsertState(app, ep, pod)
                                app.downloadsApi.start(ep)
                                // Manual trigger — clear any prior auto-download
                                // flag so the 1-hour-after-finished sweep won't
                                // expire this user-requested download.
                                withContext(Dispatchers.IO) {
                                    app.db.autoDownloadDao().delete(ep.guid)
                                }
                                snackbarHostState.showSnackbar("Download started")
                            }
                        } else {
                            // remove() inside Downloads also clears the auto_download
                            // row, so no extra cleanup needed here.
                            app.downloadsApi.remove(ep.guid)
                        }
                    },
                    onToggleQueue = {
                        if (ep.guid in queueSet) controller.removeFromQueue(ep.guid)
                        else controller.enqueue(ep, pod.title, pod.artworkUrl)
                    },
                    onToggleArchive = {
                        val nowArchived = s.archivedAt > 0
                        val newAt = if (nowArchived) 0L else System.currentTimeMillis()
                        episodeStates[ep.guid] = s.copy(archivedAt = newAt)
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                // Make sure a row exists before flipping the flag —
                                // some episodes have never been touched by playback.
                                upsertState(app, ep, pod)
                                app.db.episodeStateDao().setArchivedAt(ep.guid, newAt)
                            }
                            if (!nowArchived && app.downloadsApi.byId.value.containsKey(ep.guid)) {
                                app.downloadsApi.remove(ep.guid)
                            }
                            snackbarHostState.showSnackbar(
                                if (nowArchived) "Unarchived" else "Archived"
                            )
                        }
                    },
                    onMarkPlayed = {
                        // Mark-as-played: latch the durable completion
                        // (completedAt — also the auto-archive clock —
                        // and furthest = duration). The playhead and
                        // lastPlayedMillis are left alone: nothing was
                        // listened to, and the next tap replays from 0
                        // because the episode is finished.
                        val dur = s.durationMs.takeIf { it > 0 }
                            ?: ep.durationSeconds?.let { it * 1000L }
                            ?: 0L
                        val now = System.currentTimeMillis()
                        episodeStates[ep.guid] = s.copy(
                            completedAt = s.completedAt.takeIf { it > 0 } ?: now,
                            furthestMs = maxOf(s.furthestMs, dur),
                            durationMs = if (dur > 0) dur else s.durationMs,
                        )
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                upsertState(app, ep, pod)
                                app.db.episodeStateDao().markCompleted(ep.guid, now, dur)
                            }
                            snackbarHostState.showSnackbar("Marked as played")
                        }
                    },
                    onMarkUnplayed = {
                        // Forget completion and the furthest mark; playhead
                        // back to the start. Duration and recency stay.
                        episodeStates[ep.guid] = s.copy(
                            positionMs = 0L, furthestMs = 0L, completedAt = 0L,
                        )
                        // If this is the loaded episode (paused), the live
                        // player leaves its finished end too — otherwise a
                        // swipe-away re-pinned the end and a "Resume" tap
                        // played the last seconds and re-finished it. No
                        // Undo here, so the returned rewind isn't kept.
                        controller.onMarkedUnplayed(ep.guid)
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                upsertState(app, ep, pod)
                                app.db.episodeStateDao().clearProgress(ep.guid)
                            }
                            snackbarHostState.showSnackbar("Marked as unplayed")
                        }
                    }
                )
            }
            if (visibleEpisodes.isEmpty() && allPreachersHidden) {
                // Every chip is off: say so (whatever else is filtered, this
                // is the reason nothing shows) and offer the one-tap undo.
                item {
                    Column(
                        Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            "All preachers are hidden",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        FilledTonalButton(onClick = {
                            scope.launch { settings.showAllSpeakers(feedUrl) }
                        }) {
                            Text("Show all")
                        }
                    }
                }
            } else if (visibleEpisodes.isEmpty()) {
                item {
                    Box(
                        Modifier.fillMaxWidth().padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            when {
                                filterQuery.isNotEmpty() && hiddenPreachers.isNotEmpty() ->
                                    "No matches for \"$filterQuery\" among the preachers shown."
                                filterQuery.isNotEmpty() ->
                                    "No matches for \"$filterQuery\" in titles, descriptions, or notes."
                                showArchived -> "No episodes."
                                !showPlayedInList ->
                                    "Played episodes are hidden. Turn on Show played in the list menu."
                                else -> "All episodes are archived. Tap the archive icon to show them."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
        // Quick-scroll: draggable thumb on the right edge for long archives.
        // The bubble shows the publish month (MM/yy) of the episode under
        // the thumb; kabod parts without a pubDate fall back to "n / total".
        // A pack in its own passage order shows the passage instead
        // ("John 10"), falling back to the same date / count.
        val bubbleDateFmt = remember { SimpleDateFormat("MM/yy", Locale.getDefault()) }
        FastScroller(
            listState = listState,
            itemCount = visibleEpisodes.size,
            bubbleText = { idx ->
                visibleEpisodes.getOrNull(idx)?.let { ep ->
                    passageLabelByGuid[ep.guid]?.takeIf { passageBubbles }
                        ?: ep.pubDateMillis?.let { bubbleDateFmt.format(Date(it)) }
                        ?: "${idx + 1} / ${visibleEpisodes.size}"
                }
            },
        )
        }
        }
    }

}

// DefaultSpeedDialog + speed-icon entry point removed in v0.10.15 per
// user direction. The per-podcast default-speed override still applies
// if previously set (stored in podcast_state.defaultSpeed; respected
// by PlayerController.playEpisode); there's just no in-app UI to edit
// it now. Restore from git history if a new entry point is desired.

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EpisodeRow(
    ep: Episode,
    podcastArt: String?,
    /** "Part N · <scripture>" meta line for Kabod-pack episodes ("Part N ·
     *  <speaker> · <scripture>" on multi-preacher packs); null for regular
     *  RSS episodes (and kabod rows without part/scripture tags). */
    kabodLine: String?,
    /** When the search bar's query matched one of this episode's notes,
     *  the matching note's text — the row surfaces a highlighted snippet
     *  so the user can see WHY a row with an unrelated title appeared.
     *  Null when not searching or the match came from title/description. */
    noteMatch: String?,
    /** The active search query, for highlighting inside [noteMatch]. */
    searchQuery: String,
    state: EpisodeUiState,
    isQueued: Boolean,
    download: LofiDownload?,
    isCurrent: Boolean,
    isPlaying: Boolean,
    /** The loaded episode is a finished one parked at its end (paused, the
     *  car-PLAY guard armed) — shown as finished ("Replay" + check) rather
     *  than as the generic "Resume" current row. */
    isParkedFinished: Boolean,
    autoplayDirectionUp: Boolean,
    /** v0.10.15+: true when ANY row on the screen is selected.
     *  Drives the card's interaction model (taps toggle selection rather
     *  than expand) and a subtle background tint on selected rows. */
    inSelectionMode: Boolean,
    /** v0.10.15+: true when this specific row is part of the current
     *  selection. Tints the card with primaryContainer + shows a check
     *  glyph in front of the title so the user can see at a glance
     *  which rows are queued for a bulk action. */
    isSelected: Boolean,
    /** v0.10.15+: long-press anywhere on the card toggles this row's
     *  membership in the selection set. Used both to enter selection
     *  mode (when nothing was selected) and to add/remove individual
     *  rows once selection mode is active. */
    onLongPress: () -> Unit,
    onPlay: () -> Unit,
    onPreviewTitle: () -> Unit,
    onShare: () -> Unit,
    onCycleHeart: () -> Unit,
    onToggleDownload: () -> Unit,
    onToggleQueue: () -> Unit,
    onToggleArchive: () -> Unit,
    onToggleAutoplayDirection: () -> Unit,
    onMarkPlayed: () -> Unit,
    onMarkUnplayed: () -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val isArchived = state.archivedAt > 0
    val isPlayed = state.isPlayed
    // Current + finished + not playing + parked at its end (natural end,
    // forced end, or a cold-start restore of a finished row): the row means
    // "you finished this" — the check and "Replay" (togglePlay's parked
    // at-end branch replays from 0), not the now-playing glyph and
    // "Resume". Keyed on the parked flag rather than the playhead so the
    // label always matches what the tap will do.
    val atFinishedEnd = isCurrent && !isPlaying && isPlayed && isParkedFinished
    val progressLine = episodeProgressLine(state, atFinishedEnd)

    // Played-but-not-active rows fade to a softer surface and dim the text so
    // the user's eye skips them when scanning. The "playing now" tint always
    // wins over the played gray-out so the current row stays prominent.
    // Selected rows (bulk-select mode, v0.10.15+) take a tertiaryContainer
    // tint so they're visually distinct from both the live "now playing"
    // primaryContainer and the regular surfaceVariant of unselected rows.
    val containerColor = when {
        isSelected -> MaterialTheme.colorScheme.tertiaryContainer
        isCurrent -> MaterialTheme.colorScheme.primaryContainer
        isPlayed || isArchived -> MaterialTheme.colorScheme.surface
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val textAlpha = if (!isCurrent && !isSelected && (isPlayed || isArchived)) 0.55f else 1f
    val titleDecoration = if (isPlayed && !isCurrent && !isSelected) TextDecoration.LineThrough
                          else TextDecoration.None

    Card(
        colors = CardDefaults.cardColors(containerColor = containerColor),
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {
                    // In selection mode the card tap toggles selection
                    // (delegated to onLongPress's same effect for
                    // consistency — we re-use that callback rather than
                    // routing a second one through every call site).
                    // Otherwise it expands the description as before.
                    if (inSelectionMode) onLongPress() else expanded = !expanded
                },
                onLongClick = onLongPress,
            )
    ) {
        Column(Modifier.padding(12.dp)) {
            if (isArchived) {
                ArchivedChip()
                Spacer(Modifier.height(4.dp))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                ThemedArtwork(
                    artworkUrl = ep.episodeArtworkUrl ?: podcastArt,
                    size = 56.dp
                )
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        when {
                            // Selection glyph wins over both the "now playing"
                            // and "played" indicators when the row is part of
                            // the active bulk-selection set (v0.10.15+).
                            isSelected -> {
                                Icon(
                                    painterResource(R.drawable.check_circle_24),
                                    contentDescription = "Selected",
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            isCurrent && !atFinishedEnd -> {
                                Icon(
                                    painterResource(R.drawable.graphic_eq_24),
                                    contentDescription = "Now playing",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            isPlayed -> {
                                Icon(
                                    painterResource(R.drawable.check_circle_24),
                                    contentDescription = "Played",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        .copy(alpha = 0.7f),
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                        }
                        Text(
                            ep.title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = if (expanded) Int.MAX_VALUE else 2,
                            // Title is its own click target — tap navigates
                            // to the Player in preview mode (or toggles
                            // selection if selection mode is active; the
                            // routing is in the call site's onPreviewTitle
                            // lambda, not here). The card's surrounding
                            // combinedClickable still handles expand /
                            // collapse + long-press for everything else
                            // (chevron, meta line, description).
                            modifier = Modifier
                                .weight(1f)
                                .clickable(onClick = onPreviewTitle),
                            color = MaterialTheme.colorScheme.onSurface
                                .copy(alpha = textAlpha),
                            textDecoration = titleDecoration
                        )
                    }
                    Text(
                        buildString {
                            ep.pubDateMillis?.let {
                                append(SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(it)))
                            }
                            ep.durationSeconds?.let {
                                if (isNotEmpty()) append(" • ")
                                append("${it / 60} min")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                            .copy(alpha = textAlpha)
                    )
                    kabodLine?.let {
                        // One line, ellipsized: the speaker sits before the
                        // scripture ([EpisodeListLabels.kabodLine]) so a long
                        // reference list is what gets cut, never the name.
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                                .copy(alpha = textAlpha),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    // Per-episode "speaker · passage" credit from fetchers
                    // that know it (the Agape sermon archive) — this is how
                    // guest preachers are labeled on the row.
                    ep.byline?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                                .copy(alpha = textAlpha),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                        )
                    }
                    // Durable progress: "Reached 56:29 of 1:02:50" /
                    // "Finished" / "Finished · now at 12:34" (a replay in
                    // progress), with a 2dp hairline of the furthest
                    // fraction under an unfinished row.
                    progressLine?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                .copy(alpha = textAlpha),
                            maxLines = 1,
                        )
                    }
                    if (!isPlayed && state.furthestMs > 0 && state.durationMs > 0) {
                        val fraction = (state.furthestMs.toFloat() / state.durationMs).coerceIn(0f, 1f)
                        Spacer(Modifier.height(3.dp))
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(2.dp)
                                .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.18f))
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .fillMaxHeight()
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.75f))
                            )
                        }
                    }
                }
                Icon(
                    if (expanded) painterResource(R.drawable.expand_less_24) else painterResource(R.drawable.expand_more_24),
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
            }
            noteMatch?.let { note ->
                Spacer(Modifier.height(6.dp))
                NoteMatchSnippet(noteText = note, query = searchQuery)
            }
            ep.description?.stripHtml()?.takeIf { it.isNotBlank() }?.let { desc ->
                Spacer(Modifier.height(6.dp))
                Text(
                    desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                        .copy(alpha = textAlpha),
                    maxLines = if (expanded) Int.MAX_VALUE else 3
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledTonalButton(onClick = onPlay) {
                    Icon(
                        if (isPlaying) painterResource(R.drawable.pause_24) else painterResource(R.drawable.play_arrow_24),
                        contentDescription = null
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(when {
                        isPlaying -> "Pause"
                        atFinishedEnd -> "Replay"
                        isCurrent -> "Resume"
                        // A replay under way resumes where it was left
                        // (playEpisode's isReplayInProgress rule), so the
                        // button says so instead of promising a restart.
                        isPlayed && state.isReplayInProgress -> "Resume"
                        isPlayed -> "Replay"
                        else -> "Play"
                    })
                }
                Spacer(Modifier.width(8.dp))
                DownloadButton(download = download, onClick = onToggleDownload)
                IconButton(onClick = onToggleQueue) {
                    Icon(
                        if (isQueued) painterResource(R.drawable.playlist_add_check_24) else painterResource(R.drawable.playlist_add_24),
                        contentDescription = if (isQueued) "Remove from queue" else "Add to queue",
                        tint = if (isQueued) MaterialTheme.colorScheme.primary else LocalContentColor.current
                    )
                }
                // Autoplay-direction indicator. Tap to toggle the global
                // setting. The icon flips with the direction so a glance
                // tells the user which way the chain will walk after the
                // current episode finishes — only matters when the queue
                // is empty AND the per-feed auto-advance toggle is on.
                IconButton(onClick = onToggleAutoplayDirection) {
                    Icon(
                        if (autoplayDirectionUp) painterResource(R.drawable.arrow_upward_24)
                        else painterResource(R.drawable.arrow_downward_24),
                        contentDescription = if (autoplayDirectionUp)
                            "Autoplay walks toward newer episodes (tap to flip)"
                        else "Autoplay walks toward older episodes (tap to flip)",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                // Per-row overflow. Houses the lower-frequency actions:
                // share, archive (was previously inline — moved here to
                // give the autoplay-direction toggle visible-row real
                // estate), and mark-played/unplayed. Heart stays inline
                // since it's the highest-frequency curation action.
                Box {
                    var moreOpen by remember { mutableStateOf(false) }
                    IconButton(onClick = { moreOpen = true }) {
                        Icon(
                            painterResource(R.drawable.more_vert_24),
                            contentDescription = "More",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    DropdownMenu(
                        expanded = moreOpen,
                        onDismissRequest = { moreOpen = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (isArchived) "Unarchive" else "Archive") },
                            onClick = {
                                moreOpen = false
                                onToggleArchive()
                            },
                            leadingIcon = {
                                Icon(
                                    if (isArchived) painterResource(R.drawable.unarchive_24)
                                    else painterResource(R.drawable.archive_24),
                                    null,
                                    tint = if (isArchived) MaterialTheme.colorScheme.primary
                                    else LocalContentColor.current
                                )
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Share raw link") },
                            onClick = {
                                moreOpen = false
                                onShare()
                            },
                            leadingIcon = { Icon(painterResource(R.drawable.share_24), null) }
                        )
                        if (isPlayed) {
                            DropdownMenuItem(
                                text = { Text("Mark as unplayed") },
                                onClick = {
                                    moreOpen = false
                                    onMarkUnplayed()
                                },
                                leadingIcon = { Icon(painterResource(R.drawable.replay_24), null) }
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("Mark as played") },
                                onClick = {
                                    moreOpen = false
                                    onMarkPlayed()
                                },
                                leadingIcon = { Icon(painterResource(R.drawable.check_circle_24), null) }
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                HeartTierButton(tier = state.favoriteTier, onCycle = onCycleHeart)
            }
            // Bandwidth + disk readout. Single number — streaming and
            // downloading both pull the full enclosure file, so one
            // figure covers both questions ("how much data will this
            // cost?" and "how much disk?"). Pinned to the bottom-right
            // corner of the card so it reads as a passive "vital stat"
            // rather than competing with the action buttons above.
            //
            // v0.10.8+: when the RSS feed doesn't populate `length`
            // (Megaphone-hosted shows like The Pour Over, some Castos
            // shows, etc.), kick off an HTTP HEAD/Range probe to the
            // audio URL and pick up the size once it lands. Results
            // cache to disk so future launches render instantly.
            val app = LocalContext.current.applicationContext as LofiPodApp
            val probedSizes by app.episodeSizes.sizes.collectAsState()
            val probedSize = probedSizes[ep.audioUrl]
            val resolvedSize = ep.audioByteSize ?: probedSize
            LaunchedEffect(ep.audioUrl, ep.audioByteSize) {
                if (ep.audioByteSize == null) {
                    app.episodeSizes.probe(ep.audioUrl)
                }
            }
            resolvedSize?.let { bytes ->
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    Text(
                        formatMb(bytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                            .copy(alpha = textAlpha),
                    )
                }
            }
        }
    }
}

/**
 * One FilterChip per preacher of a multi-preacher kabod pack, in order of
 * first appearance, labeled "Name (count)". Selected = that preacher's
 * sermons are shown; a tap flips it. Same chip vocabulary as the History
 * screen's reason filter (16dp leading glyph, 6dp gaps) — here the glyph is
 * a check on the shown preachers, so on/off reads without relying on the
 * container tint alone. Horizontally scrolling: a pack can carry more
 * preachers than fit across a phone.
 */
@Composable
private fun PreacherChipRow(
    preachers: List<com.lofipod.app.data.PreacherFilter.Preacher>,
    hidden: Set<String>,
    onToggle: (String) -> Unit,
    /** Long-press: show only this preacher (again: everyone). */
    onShowOnly: (String) -> Unit,
) {
    val haptics = androidx.compose.ui.platform.LocalHapticFeedback.current
    LazyRow(
        modifier = Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        items(preachers, key = { it.name }) { p ->
            PreacherChip(
                label = "${p.name} (${p.count})",
                shown = p.name !in hidden,
                onClick = { onToggle(p.name) },
                onLongClick = {
                    haptics.performHapticFeedback(
                        androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                    )
                    onShowOnly(p.name)
                },
            )
        }
    }
}

/**
 * One preacher chip. Material 3's FilterChip has no long-press, so this is
 * the same look built on combinedClickable: shown = tonal container with a
 * check, hidden = outlined. Tap toggles; long-press isolates.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun PreacherChip(
    label: String,
    shown: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (shown) colors.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent,
        contentColor = if (shown) colors.onSecondaryContainer else colors.onSurfaceVariant,
        border = if (shown) null else androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
        modifier = Modifier
            // FilterChip's 48dp touch target and row height around the 32dp look.
            .minimumInteractiveComponentSize()
            .height(32.dp)
            .clip(MaterialTheme.shapes.small)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = "Show only this preacher",
                role = androidx.compose.ui.semantics.Role.Checkbox,
            )
            .semantics { selected = shown },
    ) {
        Row(
            modifier = Modifier.padding(start = if (shown) 8.dp else 12.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (shown) {
                Icon(
                    painterResource(R.drawable.check_24),
                    contentDescription = null,
                    modifier = Modifier.size(16.dp),
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

@Composable
private fun ArchivedChip() {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = MaterialTheme.shapes.small,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painterResource(R.drawable.archive_24),
                contentDescription = null,
                modifier = Modifier.size(12.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "Archived",
                style = MaterialTheme.typography.labelSmall,
                fontStyle = FontStyle.Italic
            )
        }
    }
}

/**
 * "Your note said so" — the search matched inside one of the user's own
 * notes rather than the episode's metadata, and the row owes an
 * explanation for why it surfaced. A tinted pill quotes the note around
 * the match — the matched run bolded in primary — with the note glyph in
 * front so the provenance reads before the words do.
 */
@Composable
private fun NoteMatchSnippet(noteText: String, query: String) {
    val highlight = MaterialTheme.colorScheme.primary
    val snippet = remember(noteText, query, highlight) {
        buildNoteSnippet(noteText, query, highlight)
    }
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(10.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.edit_note_24),
                contentDescription = "Matched in your note",
                modifier = Modifier.size(16.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                snippet,
                style = MaterialTheme.typography.bodySmall,
                fontStyle = FontStyle.Italic,
                maxLines = 2,
            )
        }
    }
}

/**
 * Excerpt a note around the query's first hit: a little context before,
 * more after (notes tend to lead into their point), ellipses when the
 * window clips, and the matched run itself bolded in [highlight].
 * Newlines flatten to spaces — the pill is one or two lines, not a
 * journal page.
 */
private fun buildNoteSnippet(
    noteText: String,
    query: String,
    highlight: androidx.compose.ui.graphics.Color,
): AnnotatedString {
    val flat = noteText.replace(Regex("\\s+"), " ").trim()
    val idx = if (query.isEmpty()) -1 else flat.indexOf(query, ignoreCase = true)
    if (idx < 0) return AnnotatedString(flat.take(90))
    val start = (idx - 28).coerceAtLeast(0)
    val end = (idx + query.length + 56).coerceAtMost(flat.length)
    return buildAnnotatedString {
        if (start > 0) append("…")
        append(flat.substring(start, idx))
        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = highlight)) {
            append(flat.substring(idx, idx + query.length))
        }
        append(flat.substring(idx + query.length, end))
        if (end < flat.length) append("…")
    }
}

// DownloadButton moved to DownloadUi.kt for reuse on the Player screen.

/**
 * Single-button heart tier control. One tap cycles 0 → 1 (Excellent) →
 * 2 (Most-excellent) → 0. Tier 1 shows a single filled heart; tier 2 shows
 * two — a visual "more". Replaces the old 1-5 star row.
 */
@Composable
private fun HeartTierButton(tier: Int, onCycle: () -> Unit) {
    val tint = if (tier > 0) MaterialTheme.colorScheme.primary
               else MaterialTheme.colorScheme.onSurfaceVariant
    IconButton(onClick = onCycle, modifier = Modifier.size(40.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (tier > 0) painterResource(R.drawable.favorite_24) else painterResource(R.drawable.favorite_border_24),
                contentDescription = when (tier) {
                    2 -> "Most-excellent"
                    1 -> "Excellent"
                    else -> "Mark as Excellent"
                },
                tint = tint,
                modifier = Modifier.size(22.dp)
            )
            if (tier == 2) {
                Spacer(Modifier.width(2.dp))
                Icon(
                    painterResource(R.drawable.favorite_24),
                    contentDescription = null,
                    tint = tint,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

/** Best-effort plain-text view of an HTML-ish description. */
/** Format byte count as a compact "Nmb" string for the episode-row meta
 *  line. Sub-megabyte sizes show as "<1mb" rather than rounding to "0mb"
 *  (which would mis-imply zero bytes). Whole megabytes only — fractional
 *  precision isn't useful for a quick budget read. */
private fun formatMb(bytes: Long): String {
    val mb = bytes / 1_048_576L  // 1024 * 1024
    return if (mb == 0L) "<1mb" else "${mb}mb"
}

private fun String.stripHtml(): String =
    this.replace(Regex("<[^>]*>"), "")
        .replace(Regex("&nbsp;"), " ")
        .replace(Regex("&amp;"), "&")
        .replace(Regex("&lt;"), "<")
        .replace(Regex("&gt;"), ">")
        .replace(Regex("&quot;"), "\"")
        .replace(Regex("&#39;|&apos;"), "'")
        .replace(Regex("\\s+"), " ")
        .trim()

/**
 * Make sure [ep] has an episode_state row (INSERT OR IGNORE), then apply
 * [newTier] with a targeted UPDATE. Runs on IO.
 *
 * Used to be a read-modify-write REPLACE of the whole row: a heart or
 * archive tap that read the row just before a playback save tick, a
 * furthest credit or a completion landed would REPLACE it with the stale
 * snapshot — silently rewinding the resume point and un-finishing the
 * episode. Insert-if-missing + column-targeted UPDATEs can't lose a
 * concurrent write.
 */
private suspend fun upsertState(
    app: LofiPodApp,
    ep: Episode,
    pod: Podcast,
    newTier: Int? = null
) = withContext(Dispatchers.IO) {
    val dao = app.db.episodeStateDao()
    dao.insertIfAbsent(
        EpisodeStateEntity(
            guid = ep.guid,
            feedUrl = ep.feedUrl,
            title = ep.title,
            audioUrl = ep.audioUrl,
            artworkUrl = ep.episodeArtworkUrl ?: pod.artworkUrl
        )
    )
    if (newTier != null) dao.setFavoriteTier(ep.guid, newTier)
}

/**
 * The row's durable-progress line, or null when there's nothing to say
 * (never started). Finished rows say so — plus where a replay currently
 * is, when one is under way (the playhead moved after the completion and
 * sits away from the end). Unfinished rows show how far the listener has
 * genuinely REACHED, not where the playhead happens to be.
 */
private fun episodeProgressLine(state: EpisodeUiState, atFinishedEnd: Boolean): String? {
    val dur = state.durationMs
    return when {
        state.isPlayed -> {
            val pos = state.positionMs
            val replaying = !atFinishedEnd && state.isReplayInProgress
            if (replaying) "Finished · now at ${formatProgressTime(pos)}" else "Finished"
        }
        state.furthestMs > 0 ->
            if (dur > 0) "Reached ${formatProgressTime(state.furthestMs)} of ${formatProgressTime(dur)}"
            else "Reached ${formatProgressTime(state.furthestMs)}"
        else -> null
    }
}

/** h:mm:ss past an hour, m:ss below. */
private fun formatProgressTime(ms: Long): String {
    val total = (ms / 1000L).coerceAtLeast(0L)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}
