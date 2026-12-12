@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lofipod.app.ui.screens

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.player.PlayerController
import com.lofipod.app.util.stripHtmlToPlainText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Live search across all cached episode titles. Results show podcast title +
 * episode title; tap to play. Searches in-memory only — never hits the
 * network or DB on the search path, so typing is instantaneous even with
 * dozens of feeds loaded.
 *
 * "Cached" here means "fetched in the current Catalog load." Feeds the user
 * hasn't loaded since opening the app aren't searchable yet — the empty-
 * state nudges them to open Catalog to populate the cache.
 *
 * Search → queue (v0.11.6): every result carries a queue toggle
 * (playlist_add / playlist_add_check, the Episodes-row glyphs), and a
 * long-press opens a menu with "Play next" (front of the queue —
 * [PlayerController.enqueueNext]'s first UI caller) and "Add to queue" /
 * "Remove from queue". Adds confirm with an Undo snackbar. Transcript
 * matches get the same controls whenever the guid resolves to something
 * playable (a cached feed's Episode, or the episode_state snapshot of an
 * episode that has since left its feed).
 */
@Composable
fun EpisodeSearchScreen(
    controller: PlayerController,
    onBack: () -> Unit,
    onOpenPlayer: () -> Unit,
    onOpenTranscript: (String) -> Unit = {},
) {
    val app = LocalContext.current.applicationContext as LofiPodApp
    var query by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    // Live queue membership, for the per-result toggle. The Flow is
    // remembered: Room hands out a NEW Flow per observeAll() call, and
    // collectAsState restarts its collection (a fresh query) whenever the
    // flow instance changes — i.e. on every recomposition otherwise.
    val queueFlow = remember { app.db.queueEntryDao().observeAll() }
    val queue by queueFlow.collectAsState(initial = emptyList())
    val queueSet = remember(queue) { queue.mapTo(HashSet(queue.size)) { it.guid } }

    // Optimistic membership: guid -> the queued-state a tap just asked
    // for, until the Room echo agrees (or a timeout gives up on it). Two
    // jobs. (1) The icon flips on the tap's frame instead of a DB round
    // trip later. (2) While an entry is pending, further taps on that guid
    // are ignored. That is the real guard: the controller launches
    // enqueue and removeFromQueue as separate coroutines that are NOT
    // ordered against each other, so a fast add→remove double tap could
    // otherwise land remove-then-add and leave the episode queued behind
    // a "not queued" icon. It also keeps a double tap from enqueueing an
    // already-queued guid — the queue upsert is REPLACE at maxPos+STEP,
    // which would silently move the episode to the end.
    val pendingQueued = remember { mutableStateMapOf<String, Boolean>() }
    LaunchedEffect(queueSet) {
        pendingQueued.keys.toList().forEach { g ->
            if ((g in queueSet) == pendingQueued[g]) pendingQueued.remove(g)
        }
    }
    fun isQueued(guid: String): Boolean = pendingQueued[guid] ?: (guid in queueSet)
    fun markPending(guid: String, queued: Boolean) {
        // Already true in the DB: nothing to wait for (and an entry that no
        // Room emission would ever clear would lock the toggle until the
        // timeout).
        if ((guid in queueSet) == queued) {
            pendingQueued.remove(guid)
            return
        }
        pendingQueued[guid] = queued
        scope.launch {
            delay(PENDING_QUEUE_ECHO_TIMEOUT_MS)
            if (pendingQueued[guid] == queued) pendingQueued.remove(guid)
        }
    }
    fun showUndo(message: String, onUndo: () -> Unit) {
        scope.launch {
            // One snackbar at a time: SnackbarHostState queues calls, so a
            // run of quick adds would otherwise play their snackbars back
            // to back for many seconds after the user stopped tapping. A
            // replaced snackbar resolves as Dismissed, so its Undo is
            // simply forfeited (the add it offered to undo stays).
            snackbarHostState.currentSnackbarData?.dismiss()
            val result = snackbarHostState.showSnackbar(
                message,
                actionLabel = "Undo",
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) onUndo()
        }
    }
    fun toggleQueue(target: QueueTarget) {
        val guid = target.episode.guid
        if (guid in pendingQueued) return
        if (isQueued(guid)) {
            // No snackbar on remove — same as the Episodes-row toggle; the
            // icon flipping back is the confirmation.
            markPending(guid, false)
            controller.removeFromQueue(guid)
        } else {
            markPending(guid, true)
            controller.enqueue(target.episode, target.podcastTitle, target.podcastArt)
            showUndo("Queued") {
                markPending(guid, false)
                controller.removeFromQueue(guid)
            }
        }
    }
    fun playNext(target: QueueTarget) {
        val guid = target.episode.guid
        if (guid in pendingQueued) return
        // Moving an already-queued episode to the front is the point of
        // "Play next", so unlike the toggle this may hit a queued guid.
        // Undo must then restore where it WAS, not drop it from the queue:
        // replay the queue order from just before the move.
        val wasQueued = isQueued(guid)
        val previousOrder = queue.map { it.guid }
        markPending(guid, true)
        controller.enqueueNext(target.episode, target.podcastTitle, target.podcastArt)
        showUndo("Next in queue") {
            if (wasQueued) {
                controller.reorderQueue(previousOrder)
            } else {
                markPending(guid, false)
                controller.removeFromQueue(guid)
            }
        }
    }

    // Snapshot the cache once on entry. Re-snapping on every search keystroke
    // would be wasteful — the cache only changes when Catalog refreshes,
    // which the user has to navigate to anyway.
    val allPods = remember { app.repo.allCached() }
    val totalEpisodeCount = remember(allPods) { allPods.sumOf { it.episodes.size } }

    // Description index (v0.11): guid -> stripped, lowercased description.
    // Built once per cache snapshot off the main thread — running the
    // strip-HTML chain over thousands of descriptions per keystroke would
    // jank typing. Until it lands (well under a second), search is
    // title-only, gracefully.
    var descIndex by remember(allPods) { mutableStateOf<Map<String, String>?>(null) }
    LaunchedEffect(allPods) {
        descIndex = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            buildMap {
                for (pod in allPods) for (ep in pod.episodes) {
                    ep.description
                        ?.stripHtmlToPlainText()
                        ?.lowercase()
                        ?.takeIf { it.isNotBlank() }
                        ?.let { put(ep.guid, it) }
                }
            }
        }
    }

    val results: List<Match> = remember(query, allPods, descIndex) {
        if (query.isBlank()) emptyList()
        else {
            val needle = query.trim().lowercase()
            buildList {
                // Pass 1: title matches — never crowded out of the cap.
                for (pod in allPods) {
                    for (ep in pod.episodes) {
                        if (ep.title.lowercase().contains(needle)) {
                            add(Match(pod, ep))
                            // Cap so a wildcard-ish search doesn't render
                            // hundreds of rows. 200 is plenty for a-needle-
                            // in-the-feed-canon use case.
                            if (size >= 200) return@buildList
                        }
                    }
                }
                // Pass 2: description matches for episodes whose title
                // didn't already hit. Same combined cap.
                val index = descIndex ?: return@buildList
                for (pod in allPods) {
                    for (ep in pod.episodes) {
                        if (ep.title.lowercase().contains(needle)) continue
                        if (index[ep.guid]?.contains(needle) == true) {
                            add(Match(pod, ep, inDescription = true))
                            if (size >= 200) return@buildList
                        }
                    }
                }
            }
        }
    }

    // Transcript full-text search (v0.11). Hits the DB (unlike the title
    // search) so it's debounced and gated to 3+ chars. Searches every
    // transcript ever fetched — "where did he say <word>" across the whole
    // listening history, entirely on-device.
    val epByGuid = remember(allPods) {
        buildMap {
            for (pod in allPods) for (ep in pod.episodes) put(ep.guid, Match(pod, ep))
        }
    }
    val podsByFeed = remember(allPods) { allPods.associateBy { it.feedUrl } }
    var transcriptHits by remember { mutableStateOf<List<TranscriptHit>>(emptyList()) }
    LaunchedEffect(query) {
        val needle = query.trim()
        if (needle.length < 3) {
            transcriptHits = emptyList()
            return@LaunchedEffect
        }
        kotlinx.coroutines.delay(250)  // debounce keystrokes before hitting Room
        transcriptHits = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            app.db.episodeTranscriptDao().search(needle, limit = 40).mapNotNull { row ->
                val snippet = transcriptSnippet(row.paragraphsJson, needle) ?: return@mapNotNull null
                val match = epByGuid[row.guid]
                val stateRow = if (match == null) app.db.episodeStateDao().get(row.guid) else null
                val title = match?.episode?.title
                    ?: stateRow?.title
                    ?: return@mapNotNull null
                // Queue target, when the hit resolves to something playable.
                // A cached feed's Episode is the full record. Otherwise the
                // episode_state row (written at first play) carries exactly
                // the fields a queue row snapshots — guid, feed, title,
                // enclosure, art — the same reconstruction MainActivity's
                // playEntity uses for history rows. No enclosure, no target.
                val target = when {
                    match != null -> match.target
                    stateRow != null && stateRow.audioUrl.isNotBlank() -> {
                        val pod = podsByFeed[stateRow.feedUrl]
                        QueueTarget(
                            episode = Episode(
                                guid = stateRow.guid,
                                feedUrl = stateRow.feedUrl,
                                title = stateRow.title,
                                description = null,
                                pubDateMillis = null,
                                audioUrl = stateRow.audioUrl,
                                audioMimeType = null,
                                durationSeconds = null,
                                episodeArtworkUrl = stateRow.artworkUrl,
                            ),
                            podcastTitle = pod?.title ?: "",
                            podcastArt = pod?.artworkUrl ?: stateRow.artworkUrl,
                        )
                    }
                    else -> null
                }
                TranscriptHit(
                    guid = row.guid,
                    episodeTitle = title,
                    podcastTitle = match?.podcast?.title,
                    snippet = snippet,
                    target = target,
                )
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("Search episodes") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            painterResource(R.drawable.arrow_back_24),
                            contentDescription = "Back",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(modifier = Modifier.padding(padding).fillMaxSize()) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                placeholder = {
                    Text("Search $totalEpisodeCount episode${if (totalEpisodeCount == 1) "" else "s"}…")
                },
                leadingIcon = { Icon(painterResource(R.drawable.search_24), contentDescription = null) },
                trailingIcon = if (query.isNotEmpty()) {
                    {
                        IconButton(onClick = { query = "" }) {
                            Icon(painterResource(R.drawable.close_24), contentDescription = "Clear")
                        }
                    }
                } else null,
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search)
            )

            when {
                allPods.isEmpty() -> EmptyState(
                    "No feeds in the cache yet. Open Catalog and let it load, then come back."
                )

                query.isBlank() -> EmptyState(
                    "Type to search across $totalEpisodeCount cached episode${if (totalEpisodeCount == 1) "" else "s"}."
                )

                results.isEmpty() && transcriptHits.isEmpty() -> EmptyState("No matches.")

                else -> {
                    Text(
                        "${results.size} title match${if (results.size == 1) "" else "es"}" +
                            (if (results.size >= 200) " (capped)" else "") +
                            (if (transcriptHits.isNotEmpty())
                                "  ·  ${transcriptHits.size} in transcripts" else ""),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                    val highlightBg = MaterialTheme.colorScheme.primary
                    val highlightFg = MaterialTheme.colorScheme.onPrimary
                    LazyColumn(
                        contentPadding = PaddingValues(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(results, key = { it.episode.guid }) { match ->
                            ResultCard(
                                match = match,
                                highlighted = highlightedTitle(
                                    match.episode.title, query, highlightBg, highlightFg
                                ),
                                isQueued = isQueued(match.episode.guid),
                                onPlay = {
                                    controller.playEpisode(
                                        match.episode,
                                        match.podcast.title,
                                        match.podcast.artworkUrl
                                    )
                                    onOpenPlayer()
                                },
                                onToggleQueue = { toggleQueue(match.target) },
                                onPlayNext = { playNext(match.target) },
                            )
                        }
                        if (transcriptHits.isNotEmpty()) {
                            item(key = "transcript-header") {
                                Text(
                                    "In transcripts",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
                                )
                            }
                            items(transcriptHits, key = { "t:" + it.guid }) { hit ->
                                val target = hit.target
                                TranscriptHitCard(
                                    hit = hit,
                                    // Trimmed needle — the DB search trims, so a
                                    // trailing space in the box must not defeat
                                    // the highlight.
                                    highlighted = highlightedTitle(
                                        hit.snippet, query.trim(), highlightBg, highlightFg
                                    ),
                                    isQueued = isQueued(hit.guid),
                                    onOpen = { onOpenTranscript(hit.guid) },
                                    // Null = unresolvable: the card renders
                                    // without queue controls rather than
                                    // offering one that can't work.
                                    onToggleQueue = target?.let { t -> { toggleQueue(t) } },
                                    onPlayNext = target?.let { t -> { playNext(t) } },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * One title/description match. Tap = play now (unchanged since v0.10).
 * Long-press = the queue menu (same gesture + haptic as the Catalog cards'
 * context menu). The trailing queue toggle is its own touch target, so it
 * never doubles as a play tap.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ResultCard(
    match: Match,
    highlighted: AnnotatedString,
    isQueued: Boolean,
    onPlay: () -> Unit,
    onToggleQueue: () -> Unit,
    onPlayNext: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    // The Box is the menu's anchor (a DropdownMenu positions against its
    // parent's bounds).
    Box(Modifier.fillMaxWidth()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onPlay,
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    },
                ),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(
                // Tighter end padding: the IconButton's 48dp touch target
                // already carries its own inset around the glyph.
                modifier = Modifier.padding(start = 12.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        match.podcast.title,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                    Text(highlighted, style = MaterialTheme.typography.titleSmall, maxLines = 3)
                    if (match.inDescription) {
                        Text(
                            "in description",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.width(4.dp))
                QueueToggleButton(isQueued = isQueued, onClick = onToggleQueue)
                // Decorative: the whole card is the play target.
                Icon(
                    painterResource(R.drawable.play_circle_24),
                    contentDescription = "Play",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
        QueueMenu(
            expanded = menuOpen,
            isQueued = isQueued,
            onDismiss = { menuOpen = false },
            onPlayNext = onPlayNext,
            onToggleQueue = onToggleQueue,
        )
    }
}

/**
 * The Episodes row's queue glyphs (playlist_add / playlist_add_check,
 * primary-tinted when queued), so the control reads the same on both
 * surfaces.
 */
@Composable
private fun QueueToggleButton(isQueued: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick) {
        Icon(
            if (isQueued) painterResource(R.drawable.playlist_add_check_24)
            else painterResource(R.drawable.playlist_add_24),
            contentDescription = if (isQueued) "Remove from queue" else "Add to queue",
            tint = if (isQueued) MaterialTheme.colorScheme.primary else LocalContentColor.current
        )
    }
}

/** Long-press menu shared by title and transcript results. */
@Composable
private fun QueueMenu(
    expanded: Boolean,
    isQueued: Boolean,
    onDismiss: () -> Unit,
    onPlayNext: () -> Unit,
    onToggleQueue: () -> Unit,
) {
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        DropdownMenuItem(
            text = { Text("Play next") },
            // "To the top of the queue" — no dedicated play-next glyph is
            // vendored, and the up-arrow already means "move up" elsewhere.
            leadingIcon = { Icon(painterResource(R.drawable.arrow_upward_24), null) },
            onClick = { onDismiss(); onPlayNext() },
        )
        DropdownMenuItem(
            text = { Text(if (isQueued) "Remove from queue" else "Add to queue") },
            leadingIcon = {
                Icon(
                    if (isQueued) painterResource(R.drawable.playlist_add_check_24)
                    else painterResource(R.drawable.playlist_add_24),
                    null,
                )
            },
            onClick = { onDismiss(); onToggleQueue() },
        )
    }
}

@Composable
private fun EmptyState(message: String) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(
            message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(24.dp)
        )
    }
}

/**
 * Build an AnnotatedString that paints every case-insensitive occurrence of
 * [needle] in [source] with [highlightBg] background + [highlightFg]
 * foreground. Mirrors the helper in NotesBrowserScreen so the visual reads
 * the same across both search surfaces.
 */
private fun highlightedTitle(
    source: String,
    needle: String,
    highlightBg: androidx.compose.ui.graphics.Color,
    highlightFg: androidx.compose.ui.graphics.Color
): AnnotatedString {
    if (needle.isBlank()) return AnnotatedString(source)
    return buildAnnotatedString {
        var cursor = 0
        val lower = source.lowercase()
        val target = needle.lowercase()
        while (cursor < source.length) {
            val hit = lower.indexOf(target, cursor)
            if (hit < 0) {
                append(source.substring(cursor))
                break
            }
            if (hit > cursor) append(source.substring(cursor, hit))
            withStyle(SpanStyle(background = highlightBg, color = highlightFg)) {
                append(source.substring(hit, hit + needle.length))
            }
            cursor = hit + needle.length
        }
    }
}

/**
 * How long a tap's optimistic queue state waits for Room to echo it
 * before giving up and falling back to the DB's word. The echo normally
 * lands within a frame or two; this only bounds the pathological case
 * (a write that never landed), so the toggle can't stay locked.
 */
private const val PENDING_QUEUE_ECHO_TIMEOUT_MS = 3_000L

/**
 * Everything [PlayerController.enqueue] / [PlayerController.enqueueNext]
 * need, resolved once per result: the episode plus the podcast title and
 * art its queue row and later playback use.
 */
private data class QueueTarget(
    val episode: Episode,
    val podcastTitle: String,
    val podcastArt: String?,
)

private data class Match(
    val podcast: Podcast,
    val episode: Episode,
    val inDescription: Boolean = false,
) {
    /** A cached feed's match is always queueable — exactly what EpisodesScreen passes. */
    val target: QueueTarget get() = QueueTarget(episode, podcast.title, podcast.artworkUrl)
}

private data class TranscriptHit(
    val guid: String,
    val episodeTitle: String,
    val podcastTitle: String?,
    val snippet: String,
    /** Null when the guid resolves to nothing playable (no queue controls then). */
    val target: QueueTarget? = null,
)

/**
 * A transcript match. Tap opens the transcript at the hit (unchanged).
 * When the hit is queueable ([onToggleQueue] non-null) it also gets the
 * queue toggle and the long-press queue menu, same as a title result.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TranscriptHitCard(
    hit: TranscriptHit,
    highlighted: AnnotatedString,
    isQueued: Boolean,
    onOpen: () -> Unit,
    onToggleQueue: (() -> Unit)?,
    onPlayNext: (() -> Unit)?,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val queueable = onToggleQueue != null && onPlayNext != null
    Box(Modifier.fillMaxWidth()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onOpen,
                    onLongClick = if (queueable) {
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            menuOpen = true
                        }
                    } else null,
                ),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Row(
                modifier = Modifier.padding(
                    start = 12.dp, top = 12.dp, bottom = 12.dp,
                    end = if (queueable) 4.dp else 12.dp,
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        hit.podcastTitle?.let { "$it  ·  ${hit.episodeTitle}" } ?: hit.episodeTitle,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(highlighted, style = MaterialTheme.typography.bodyMedium, maxLines = 4)
                }
                if (onToggleQueue != null) {
                    Spacer(Modifier.width(4.dp))
                    QueueToggleButton(isQueued = isQueued, onClick = onToggleQueue)
                }
            }
        }
        if (onToggleQueue != null && onPlayNext != null) {
            QueueMenu(
                expanded = menuOpen,
                isQueued = isQueued,
                onDismiss = { menuOpen = false },
                onPlayNext = onPlayNext,
                onToggleQueue = onToggleQueue,
            )
        }
    }
}

/**
 * Pull a readable window around the first occurrence of [needle] in the
 * stored transcript. Decodes the paragraphs JSON, finds the first matching
 * paragraph, and trims to ~±70 chars around the hit on word boundaries.
 * Returns null when the match only existed inside JSON escaping (rare) or
 * decoding fails.
 */
private fun transcriptSnippet(paragraphsJson: String, needle: String): String? {
    val paragraphs = try {
        val arr = org.json.JSONArray(paragraphsJson)
        (0 until arr.length()).map { arr.getString(it) }
    } catch (_: Exception) {
        return null
    }
    val target = needle.lowercase()
    for (p in paragraphs) {
        val idx = p.lowercase().indexOf(target)
        if (idx < 0) continue
        val start = (idx - 70).coerceAtLeast(0)
        val end = (idx + needle.length + 70).coerceAtMost(p.length)
        var snippet = p.substring(start, end)
        // Trim to word boundaries so the ellipses don't split words.
        if (start > 0) {
            snippet = snippet.substringAfter(' ', snippet)
            snippet = "…$snippet"
        }
        if (end < p.length) {
            snippet = snippet.substringBeforeLast(' ', snippet)
            snippet = "$snippet…"
        }
        return snippet
    }
    return null
}
