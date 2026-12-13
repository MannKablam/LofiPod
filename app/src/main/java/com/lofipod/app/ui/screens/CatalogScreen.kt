@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
)

package com.lofipod.app.ui.screens

import android.content.Intent
import android.provider.OpenableColumns
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.room.withTransaction
import com.lofipod.app.data.db.EpisodeStateEntity
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.data.PodcastRepository.FeedStatus
import com.lofipod.app.data.Sources
import com.lofipod.app.data.db.FeedVisitEntity
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.parser.SourceEntry
import com.lofipod.app.parser.SourceGroup
import com.lofipod.app.player.PlayerController
import com.lofipod.app.ui.FeedLoadStatus
import com.lofipod.app.ui.CatalogViewModel
import com.lofipod.app.ui.theme.ThemedArtwork
import com.lofipod.app.ui.theme.lofiTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun CatalogScreen(
    controller: PlayerController,
    onPodcastClick: (Podcast) -> Unit,
    onOpenMyLists: () -> Unit,
    onOpenEq: () -> Unit,
    onOpenMetrics: () -> Unit,
    onOpenNotes: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onOpenHistory: () -> Unit,
    onOpenSearch: () -> Unit,
    onOpenCanonBrowse: () -> Unit,
    onOpenKabodPacks: () -> Unit,
    onOpenSermonsByBook: () -> Unit,
    onOpenDeviceFiles: () -> Unit,
) {
    val vm: CatalogViewModel = viewModel()
    val state by vm.state.collectAsState()
    val playerState by controller.state.collectAsState()
    var menuExpanded by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val ctx = LocalContext.current

    // SAF picker for "Import pack…" — accepts any file (SAF can't filter by
    // .kabod extension), validates after open by attempting to parse. On
    // success, the pack lands in the catalog automatically via vm.refresh().
    val packPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val app = ctx.applicationContext as LofiPodApp
            val result = try {
                ctx.contentResolver.openInputStream(uri)?.use { input ->
                    app.kabodLoader.importStream(input)
                }
            } catch (e: Exception) {
                snackbarHostState.showSnackbar("Import failed: ${e.message}")
                null
            }
            if (result != null) {
                snackbarHostState.showSnackbar(
                    "Imported \"${result.podcast.title}\" — ${result.podcast.episodes.size} items"
                )
                vm.refresh()
            } else {
                snackbarHostState.showSnackbar("That file isn't a valid Kabod Pack.")
            }
        }
    }

    // Per-feed last-visited timestamps. Drives the "new episodes" badge.
    val app = LocalContext.current.applicationContext as LofiPodApp
    val feedVisits by app.db.feedVisitDao().observeAll()
        .collectAsState(initial = emptyList<FeedVisitEntity>())
    val visitsByFeed = remember(feedVisits) {
        feedVisits.associate { it.feedUrl to it.lastVisitedAt }
    }

    // Device-files card state: the user's device name (their own setting
    // when present, hardware model otherwise) + how many files they've
    // added so the card subtitle reads at a glance.
    val deviceName = remember {
        android.provider.Settings.Global.getString(ctx.contentResolver, "device_name")
            ?.takeIf { it.isNotBlank() } ?: android.os.Build.MODEL
    }
    val appSettings = remember { com.lofipod.app.data.Settings(app) }
    val deviceFiles by appSettings.deviceFiles.collectAsState(initial = emptyList())
    val deviceFileCount = deviceFiles.size

    // SAF picker for the Device card's long-press "Add audio files…" —
    // the same contract + persistable-grant dance as DeviceFilesScreen's
    // own picker, so files added from here appear there identically.
    val deviceFilePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val entries = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    try {
                        ctx.contentResolver.takePersistableUriPermission(
                            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                        val name = ctx.contentResolver.query(
                            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
                        )?.use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        } ?: uri.lastPathSegment ?: "Audio file"
                        com.lofipod.app.data.DeviceFileEntry(uri = uri.toString(), name = name)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
            appSettings.addDeviceFiles(entries)
            snackbarHostState.showSnackbar(
                if (entries.isEmpty()) "Couldn't add those files"
                else "Added ${entries.size} file${if (entries.size == 1) "" else "s"}"
            )
        }
    }

    // ---- Card long-press actions (v0.11) --------------------------------
    // Every podcast card carries a context menu on touch-and-hold; these
    // are the shared handlers both call sites (top-level rows and group
    // children) wire in. All feedback lands on the screen's snackbar.
    val clipboard = LocalClipboardManager.current

    // Pending "Mark all played" target. The action rewrites every episode
    // row of one or more feeds — hundreds for a deep archive, thousands
    // for a group — so it confirms first; the dialog renders near the
    // bottom of this composable. Single cards pass themselves as a
    // one-pod target; group headers pass all their loaded children.
    var confirmMarkAll by remember { mutableStateOf<MarkAllTarget?>(null) }

    val playNewest: (Podcast) -> Unit = { pod ->
        // Newest by pubDate, not list position — feed order isn't
        // guaranteed date-ordered. Ties/undated fall back to the feed's
        // first row (maxByOrNull returns the first max).
        val newest = pod.episodes.maxByOrNull { it.pubDateMillis ?: Long.MIN_VALUE }
        if (newest != null) {
            controller.playEpisode(newest, pod.title, pod.artworkUrl)
            onOpenNowPlaying()
        } else {
            scope.launch { snackbarHostState.showSnackbar("No episodes to play") }
        }
    }
    val refreshFeed: (SourceEntry) -> Unit = { src ->
        vm.refreshOne(src) { fresh ->
            scope.launch {
                snackbarHostState.showSnackbar(
                    if (fresh != null) "Refreshed — ${fresh.episodes.size} episodes"
                    else "Refresh failed — feed unreachable"
                )
            }
        }
    }
    val copyFeedUrl: (String) -> Unit = { url ->
        clipboard.setText(AnnotatedString(url))
        scope.launch { snackbarHostState.showSnackbar("Feed URL copied") }
    }
    // Refresh several sources (a group's children, or the kabod packs) and
    // report once at the end. refreshOne's callbacks all land on the main
    // dispatcher, so the plain captured counters can't race.
    val refreshMany: (List<SourceEntry>) -> Unit = { sources ->
        if (sources.isEmpty()) {
            scope.launch { snackbarHostState.showSnackbar("Nothing to refresh") }
        } else {
            var done = 0
            var ok = 0
            for (src in sources) {
                vm.refreshOne(src) { fresh ->
                    done++
                    if (fresh != null) ok++
                    if (done == sources.size) {
                        scope.launch {
                            snackbarHostState.showSnackbar(
                                if (ok == sources.size) "Refreshed $ok feeds"
                                else "Refreshed $ok of ${sources.size} feeds"
                            )
                        }
                    }
                }
            }
        }
    }

    // First-visit seeding: a podcast we've never seen a visit for gets a row
    // stamped to NOW so we don't lump every previously-released episode into
    // the "new" count. Subsequent loads find the row and use it for the diff.
    LaunchedEffect(state.podcasts.map { it.feedUrl }, visitsByFeed.keys) {
        if (state.podcasts.isEmpty()) return@LaunchedEffect
        val now = System.currentTimeMillis()
        val toSeed = state.podcasts
            .map { it.feedUrl }
            .filter { it !in visitsByFeed }
        if (toSeed.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                val dao = app.db.feedVisitDao()
                for (url in toSeed) dao.seedIfMissing(url, now)
            }
        }
    }

    // Confirmation for the long-press "Mark all played" — the one card
    // action heavy enough to warrant a second tap (it stamps every episode
    // of the feed(s), and auto-archive will then treat them all as
    // finished).
    confirmMarkAll?.let { target ->
        val total = target.pods.sumOf { it.episodes.size }
        AlertDialog(
            onDismissRequest = { confirmMarkAll = null },
            title = { Text("Mark all played?") },
            text = {
                Text(
                    "All $total episodes of \"${target.label}\" will be " +
                        "marked played. Auto-archive will treat them as finished."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val pods = target.pods
                    confirmMarkAll = null
                    scope.launch {
                        val undos = pods.map { markAllPlayed(app, it) }
                        val n = undos.sumOf { it.count }
                        val result = snackbarHostState.showSnackbar(
                            "Marked $n played",
                            actionLabel = "Undo",
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) {
                            for (u in undos) undoMarkAllPlayed(app, u)
                            snackbarHostState.showSnackbar("Restored")
                        }
                    }
                }) { Text("Mark all") }
            },
            dismissButton = {
                TextButton(onClick = { confirmMarkAll = null }) { Text("Cancel") }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        "LofiPod",
                        fontFamily = lofiTheme.displayFont,
                        fontWeight = FontWeight.Normal,
                        fontSize = 14.sp
                    )
                },
                actions = {
                    if (playerState.currentEpisodeGuid != null) {
                        IconButton(onClick = onOpenNowPlaying) {
                            // GraphicEq (pulsing-bar live-audio glyph) for the
                            // Now Playing top-bar action — matches the same
                            // glyph used on PlayerScreen's top-bar title and
                            // EpisodesScreen's per-row "currently playing"
                            // marker. Replaced MusicNote here as part of the
                            // Audio Fine-tuning ↔ Now Playing icon split.
                            Icon(
                                painterResource(R.drawable.graphic_eq_24),
                                contentDescription = "Now playing",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                    }
                    // Search sits in the visible row, not the overflow —
                    // finding an episode is a first-class entry point, and
                    // hiding it behind More was a discoverability miss.
                    IconButton(onClick = onOpenSearch) {
                        Icon(
                            painterResource(R.drawable.search_24),
                            contentDescription = "Search episodes",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onOpenNotes) {
                        Icon(
                            painterResource(R.drawable.edit_note_24),
                            contentDescription = "Notes",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onOpenMyLists) {
                        Icon(
                            painterResource(R.drawable.format_list_bulleted_24),
                            contentDescription = "My lists",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            painterResource(R.drawable.settings_24),
                            contentDescription = "Settings",
                            modifier = Modifier.size(28.dp)
                        )
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            // Tinted with onSurfaceVariant so it doesn't render
                            // as harsh near-black on light themes (Daylight in
                            // particular). Still readable on dark themes —
                            // onSurfaceVariant is the standard "secondary
                            // foreground" slot in every Material color scheme.
                            Icon(
                                painterResource(R.drawable.more_vert_24),
                                contentDescription = "More",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("Bible index") },
                                onClick = { menuExpanded = false; onOpenCanonBrowse() },
                                leadingIcon = { Icon(painterResource(R.drawable.menu_book_24), null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Playback history") },
                                onClick = { menuExpanded = false; onOpenHistory() },
                                leadingIcon = { Icon(painterResource(R.drawable.history_24), null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Metrics") },
                                onClick = { menuExpanded = false; onOpenMetrics() },
                                leadingIcon = { Icon(painterResource(R.drawable.bar_chart_24), null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Audio Fine-tuning") },
                                onClick = { menuExpanded = false; onOpenEq() },
                                leadingIcon = { Icon(painterResource(R.drawable.tune_24), null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Refresh feeds") },
                                onClick = { menuExpanded = false; vm.refresh() },
                                leadingIcon = { Icon(painterResource(R.drawable.refresh_24), null) }
                            )
                            DropdownMenuItem(
                                text = { Text("Import pack…") },
                                onClick = {
                                    menuExpanded = false
                                    // SAF can't filter on .kabod; allow any
                                    // file and validate on parse.
                                    packPicker.launch(arrayOf("*/*"))
                                },
                                leadingIcon = { Icon(painterResource(R.drawable.folder_open_24), null) }
                            )
                        }
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Box(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            // v0.10.9+: stale-while-revalidate UX. The Catalog ALWAYS
            // renders any cached podcasts immediately if we have them,
            // even while a refresh is in flight. Loading state collapses
            // to a thin progress banner at the top instead of a
            // full-screen takeover that hides the cached list. Only the
            // cold-start case (no cache, no podcasts loaded yet) shows
            // the full FeedProgressList.
            when {
                // Cold start with no cached data: full-screen loading.
                state.loading && state.podcasts.isEmpty() -> {
                    if (state.feedProgress.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    } else {
                        FeedProgressList(state.feedProgress)
                    }
                }
                state.error != null && state.podcasts.isEmpty() -> {
                    ErrorState(state.error!!) { vm.refresh() }
                }
                state.podcasts.isEmpty() -> {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("No podcasts in the canon.")
                    }
                }
                else -> {
                    // Loaded pods are flat — keyed by feed URL — but we render
                    // hierarchically off [Sources.PODCASTS] so groups can fold
                    // their children into one expandable card. Lookups by URL
                    // are O(1) via this map.
                    val podsByUrl = remember(state.podcasts) {
                        state.podcasts.associateBy { it.feedUrl }
                    }
                    val expandedGroups = remember { mutableStateMapOf<String, Boolean>() }
                    // Column-stack: optional refresh-banner above the
                    // catalog list. Column avoids Box draw-order issues
                    // (Box paints later children on top — scroll-up items
                    // would cover an overlaid banner). With Column, the
                    // banner is its own row above the LazyColumn; both
                    // get their natural bounds with no overlap.
                    //
                    // Pull-to-refresh wraps the whole loaded state: the
                    // gesture is the standard "get me fresh feeds" reflex,
                    // and it drives the exact same stale-while-revalidate
                    // refresh as the overflow item. isRefreshing rides
                    // state.refreshing (v0.11.6) — true for as long as ANY
                    // full refresh is in flight, including the launch,
                    // app-foreground and worker ones. It used to ride
                    // `loading` ("some source not cached yet"), which went
                    // false once everything was cached: a manual pull then
                    // snapped back instantly with no banner, inviting the
                    // stacked re-pulls the repository now deduplicates.
                    PullToRefreshBox(
                        isRefreshing = state.refreshing,
                        onRefresh = { vm.refresh() },
                        modifier = Modifier.fillMaxSize(),
                    ) {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (state.refreshing) {
                            val doneCount = state.feedProgress.count {
                                it.status != FeedStatus.LOADING
                            }
                            val totalCount = state.feedProgress.size
                            LinearProgressIndicator(
                                modifier = Modifier.fillMaxWidth(),
                                progress = {
                                    if (totalCount == 0) 0f
                                    else doneCount.toFloat() / totalCount
                                },
                            )
                            if (totalCount > 0) {
                                Text(
                                    "Refreshing feeds $doneCount / $totalCount …",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 2.dp)
                                )
                            }
                        }
                        LazyColumn(
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                        // No "continue listening" card here, deliberately
                        // (v0.11.0 added one; v0.11.1 removed it): the
                        // cold-start restore loads the last episode into the
                        // player within a second of launch, so the bottom
                        // mini-player is effectively always present on this
                        // screen and already IS the resume affordance — a
                        // second one at the top just restated it. Restore
                        // from git history if the restore behavior ever
                        // changes.
                        //
                        // Device card — the user's own phone as a source.
                        // Unique cool-slate chrome so it reads as hardware, not
                        // another feed.
                        item(key = "device://files") {
                            DeviceCard(
                                deviceName = deviceName,
                                fileCount = deviceFileCount,
                                onClick = onOpenDeviceFiles,
                                onAddFiles = { deviceFilePicker.launch(arrayOf("audio/*")) },
                            )
                        }
                        // Kabod packs and Sermons by book share one row
                        // (v0.11.11, user direction): Kabod on the left in
                        // gold (one preacher's numbered series), Sermons by
                        // book on the right in charcoal with white type
                        // (many preachers, one book). Each tile opens its
                        // own list; touch-and-hold offers quick actions.
                        item(key = "kabod://packs") {
                            val kabodPods = Sources.KABOD_PACKS.mapNotNull { podsByUrl[it.feedUrl] }
                            val bookPods = Sources.SERMONS_BY_BOOK.mapNotNull { podsByUrl[it.feedUrl] }
                            val newIn: (List<SourceEntry>) -> Int = { entries ->
                                entries.sumOf { entry ->
                                    podsByUrl[entry.feedUrl]?.let { pod ->
                                        newEpisodesSince(pod, visitsByFeed[entry.feedUrl])
                                    } ?: 0
                                }
                            }
                            val preacherCount = remember(bookPods) {
                                com.lofipod.app.data.PreacherFilter
                                    .preachersOf(bookPods.flatMap { p -> p.episodes.map { it.speaker } }).size
                            }
                            PackTilesRow(
                                kabodPackCount = kabodPods.size,
                                kabodSermonCount = kabodPods.sumOf { it.episodes.size },
                                kabodNew = newIn(Sources.KABOD_PACKS),
                                bookPreacherCount = preacherCount,
                                bookSermonCount = bookPods.sumOf { it.episodes.size },
                                booksNew = newIn(Sources.SERMONS_BY_BOOK),
                                onOpenKabod = onOpenKabodPacks,
                                onOpenBooks = onOpenSermonsByBook,
                                onImportPack = { packPicker.launch(arrayOf("*/*")) },
                                onRefreshKabod = { refreshMany(Sources.KABOD_PACKS) },
                                onRefreshBooks = { refreshMany(Sources.SERMONS_BY_BOOK) },
                            )
                        }
                        Sources.PODCASTS.forEach { catalogItem ->
                            when (catalogItem) {
                                is SourceEntry -> {
                                    val pod = podsByUrl[catalogItem.feedUrl]
                                    if (pod != null) {
                                        item(key = catalogItem.feedUrl) {
                                            val newCount = newEpisodesSince(
                                                pod, visitsByFeed[catalogItem.feedUrl]
                                            )
                                            PodcastRow(
                                                pod = pod,
                                                artworkUrl = catalogItem.customArtworkUrl ?: pod.artworkUrl,
                                                newEpisodeCount = newCount,
                                                refreshError = state.feedErrors[catalogItem.feedUrl],
                                                onClick = { onPodcastClick(pod) },
                                                onPlayNewest = { playNewest(pod) },
                                                onRefreshFeed = { refreshFeed(catalogItem) },
                                                onMarkAllPlayed = {
                                                    confirmMarkAll = MarkAllTarget(pod.title, listOf(pod))
                                                },
                                                onCopyFeedUrl = { copyFeedUrl(pod.feedUrl) },
                                            )
                                        }
                                    }
                                }
                                is SourceGroup -> {
                                    val loadedChildren = catalogItem.children.mapNotNull { entry ->
                                        podsByUrl[entry.feedUrl]?.let { pod -> entry to pod }
                                    }
                                    if (loadedChildren.isNotEmpty()) {
                                        val expanded = expandedGroups[catalogItem.groupId] == true
                                        val totalEps = loadedChildren.sumOf { it.second.episodes.size }
                                        val newSum = loadedChildren.sumOf { (entry, pod) ->
                                            newEpisodesSince(pod, visitsByFeed[entry.feedUrl])
                                        }
                                        // Group banner: explicit override wins, then
                                        // first child's custom artwork, then first
                                        // child's feed artwork. Three-step fall-through
                                        // covers groups where the cluster has its own
                                        // brand image AND groups where it doesn't.
                                        val groupArt = catalogItem.groupArtworkUrl
                                            ?: loadedChildren.first().let { (entry, pod) ->
                                                entry.customArtworkUrl ?: pod.artworkUrl
                                            }
                                        val failedChildren = loadedChildren.count { (entry, _) ->
                                            state.feedErrors.containsKey(entry.feedUrl)
                                        }
                                        item(key = catalogItem.groupId) {
                                            GroupRow(
                                                group = catalogItem,
                                                leadArtworkUrl = groupArt,
                                                feedCount = loadedChildren.size,
                                                totalEpisodes = totalEps,
                                                newEpisodeCount = newSum,
                                                failedCount = failedChildren,
                                                expanded = expanded,
                                                onToggle = {
                                                    expandedGroups[catalogItem.groupId] = !expanded
                                                },
                                                onRefreshGroup = {
                                                    refreshMany(loadedChildren.map { it.first })
                                                },
                                                onMarkGroupPlayed = {
                                                    confirmMarkAll = MarkAllTarget(
                                                        catalogItem.groupName,
                                                        loadedChildren.map { it.second },
                                                    )
                                                },
                                            )
                                        }
                                        if (expanded) {
                                            items(
                                                items = loadedChildren,
                                                key = { (entry, _) ->
                                                    "${catalogItem.groupId}:${entry.feedUrl}"
                                                }
                                            ) { (entry, pod) ->
                                                val newCount = newEpisodesSince(
                                                    pod, visitsByFeed[entry.feedUrl]
                                                )
                                                PodcastRow(
                                                    pod = pod,
                                                    artworkUrl = entry.customArtworkUrl ?: pod.artworkUrl,
                                                    newEpisodeCount = newCount,
                                                    refreshError = state.feedErrors[entry.feedUrl],
                                                    onClick = { onPodcastClick(pod) },
                                                    onPlayNewest = { playNewest(pod) },
                                                    onRefreshFeed = { refreshFeed(entry) },
                                                    onMarkAllPlayed = {
                                                        confirmMarkAll = MarkAllTarget(
                                                            entry.displayName ?: pod.title,
                                                            listOf(pod),
                                                        )
                                                    },
                                                    onCopyFeedUrl = { copyFeedUrl(pod.feedUrl) },
                                                    titleOverride = entry.displayName,
                                                    indent = true
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    }
                    }
                }
            }
        }
    }
}

@Composable
private fun FeedProgressList(entries: List<FeedLoadStatus>) {
    val done = entries.count { it.status != FeedStatus.LOADING }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            "Loading feeds  ($done / ${entries.size})",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(
            progress = { if (entries.isEmpty()) 0f else done.toFloat() / entries.size },
            modifier = Modifier.fillMaxWidth()
        )
        Spacer(Modifier.height(12.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items(entries) { fs ->
                FeedProgressRow(fs)
            }
        }
    }
}

@Composable
private fun FeedProgressRow(fs: FeedLoadStatus) {
    val label = fs.source.displayName ?: fs.source.feedUrl.shortLabel()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Box(modifier = Modifier.size(20.dp), contentAlignment = Alignment.Center) {
            when (fs.status) {
                FeedStatus.LOADING -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp
                )
                FeedStatus.OK -> Icon(
                    painterResource(R.drawable.check_circle_24),
                    contentDescription = "Loaded",
                    tint = MaterialTheme.colorScheme.primary
                )
                FeedStatus.FAILED -> Icon(
                    painterResource(R.drawable.error_outline_24),
                    contentDescription = "Failed",
                    tint = MaterialTheme.colorScheme.error
                )
                FeedStatus.TIMEOUT -> Icon(
                    painterResource(R.drawable.hourglass_empty_24),
                    contentDescription = "Timed out",
                    tint = MaterialTheme.colorScheme.error
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
            if (fs.status == FeedStatus.FAILED || fs.status == FeedStatus.TIMEOUT) {
                fs.errorMessage?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * "N new" pill in the row, styled in primary so it pops against the surface
 * card. Uses a [Surface] rather than Material's [Badge] so the count reads as
 * normal text alongside the episode count rather than a notification dot.
 */
@Composable
private fun NewEpisodesBadge(count: Int) {
    Surface(
        color = MaterialTheme.colorScheme.primary,
        contentColor = MaterialTheme.colorScheme.onPrimary,
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            "$count new",
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
        )
    }
}

/**
 * Undo snapshot for [markAllPlayed]: every row as it stood before the
 * sweep (for rows that already existed) plus the duration written for
 * rows the sweep created — enough to put back each row's exact progress
 * (position, duration, lastPlayed, furthest, completedAt), or to return a
 * created row to never-played.
 */
private class MarkAllPlayedUndo(
    val prior: Map<String, EpisodeStateEntity>,
    val written: Map<String, Long>,
) {
    val count: Int get() = written.size
}

/**
 * Mark every episode of [pod] played: ensure each has an episode_state
 * row (INSERT OR IGNORE — never a REPLACE over a row playback may be
 * writing), then latch the durable completion (completedAt; furthest =
 * the best-known duration) — the same mechanics as the Episodes screen's
 * bulk mark-played, feed-wide. Playheads and recency are left alone. One
 * transaction: a deep archive is a thousand-plus rows, and row-at-a-time
 * commits would turn a tap into seconds of jank. Returns the undo
 * snapshot; [undoMarkAllPlayed] reverses the whole sweep.
 */
private suspend fun markAllPlayed(app: LofiPodApp, pod: Podcast): MarkAllPlayedUndo =
    withContext(Dispatchers.IO) {
        val dao = app.db.episodeStateDao()
        val now = System.currentTimeMillis()
        val prior = mutableMapOf<String, EpisodeStateEntity>()
        val written = mutableMapOf<String, Long>()
        app.db.withTransaction {
            for (ep in pod.episodes) {
                val existing = dao.get(ep.guid)
                if (existing == null) {
                    dao.insertIfAbsent(
                        EpisodeStateEntity(
                            guid = ep.guid,
                            feedUrl = ep.feedUrl,
                            title = ep.title,
                            audioUrl = ep.audioUrl,
                            artworkUrl = ep.episodeArtworkUrl ?: pod.artworkUrl,
                        )
                    )
                } else {
                    prior[ep.guid] = existing
                }
                // 0 = unknown: markCompleted keeps the stored duration.
                val dur = existing?.durationMs?.takeIf { it > 0 }
                    ?: ep.durationSeconds?.let { it * 1000L }
                    ?: 0L
                dao.markCompleted(ep.guid, now, dur)
                written[ep.guid] = dur
            }
        }
        MarkAllPlayedUndo(prior, written)
    }

/** Reverse one [markAllPlayed] sweep: previously-existing rows get their
 *  captured progress back; rows the sweep created return to never-played
 *  (keeping the learned duration is harmless). */
private suspend fun undoMarkAllPlayed(app: LofiPodApp, undo: MarkAllPlayedUndo) =
    withContext(Dispatchers.IO) {
        val dao = app.db.episodeStateDao()
        app.db.withTransaction {
            for ((guid, dur) in undo.written) {
                val p = undo.prior[guid]
                if (p != null) {
                    dao.restoreProgress(
                        guid, p.positionMs, p.durationMs, p.lastPlayedMillis,
                        p.furthestMs, p.completedAt,
                    )
                } else {
                    dao.restoreProgress(guid, 0L, dur, 0L, 0L, 0L)
                }
            }
        }
    }

/**
 * Count of episodes the app FIRST SAW after the last-visited timestamp
 * ([com.lofipod.app.data.model.Episode.firstSeenMillis], falling back to
 * pubDate for episodes cached before first-seen stamping existed).
 * Returns 0 when [lastVisitedAt] is null (no visit row yet — the LaunchedEffect
 * in [CatalogScreen] seeds one to NOW so this is a transient state on first
 * Catalog load and never a "show all episodes as new" surprise).
 *
 * Why first-seen, not pubDate (v0.11.6): sermon feeds back-date pubDate to
 * the preach date, and a visit or play stamps NOW — so a sermon posted on
 * Tuesday with Sunday's pubDate was older than Monday's visit and never
 * badged. The app's own arrival time can't be back-dated.
 */
private fun newEpisodesSince(pod: Podcast, lastVisitedAt: Long?): Int {
    val cutoff = lastVisitedAt ?: return 0
    return pod.episodes.count { ep -> (ep.firstSeenMillis ?: ep.pubDateMillis ?: 0L) > cutoff }
}

/**
 * Small inline "didn't refresh" chip for a card whose latest refresh
 * failed or timed out. The card itself keeps showing the cached copy —
 * this only says it may be stale. Plain text + the outlined error glyph,
 * in the error color at label size so it reads as a footnote.
 */
@Composable
private fun RefreshErrorChip(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            painterResource(R.drawable.error_outline_24),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error,
            maxLines = 1,
        )
    }
}

/** "Timed out" / "HTTP 503 for …" → short chip text. Full message stays in App diagnostics. */
private fun refreshErrorLabel(message: String): String =
    if (message.startsWith("Timed out", ignoreCase = true)) "Refresh timed out — showing saved copy"
    else "Refresh failed — showing saved copy"

private fun String.shortLabel(): String = try {
    val u = java.net.URI(this)
    (u.host ?: this).removePrefix("www.").removePrefix("feed.").removePrefix("feeds.")
} catch (_: Exception) {
    this
}

@Composable
private fun ErrorState(error: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(error, color = MaterialTheme.colorScheme.error)
        Spacer(Modifier.height(16.dp))
        Button(onClick = onRetry) { Text("Retry") }
    }
}

/** Pending mark-all-played request: a human label for the confirm dialog
 *  plus the pod(s) it covers — one for a card, several for a group. */
private data class MarkAllTarget(val label: String, val pods: List<Podcast>)

// ContinueListeningCard + its resumePlayback helper were removed in
// v0.11.1 — the cold-start restore keeps the mini-player present on this
// screen, which already carries the resume affordance. Restore both from
// git history (tag v0.11.0) if a top-of-catalog resume card is ever
// wanted again.

/**
 * Top-level catalog card for a single feed. Reused for [SourceGroup] children
 * with [indent] true (start padding marks them as nested) and [titleOverride]
 * set (since group children carry short labels like "Topical Studies" that
 * differ from the feed's own <title>).
 *
 * [artworkUrl] is decoupled from [pod] so callers can route through the
 * [SourceEntry.customArtworkUrl] override when a feed's own art is broken
 * or missing. Pass `pod.artworkUrl` to keep the original behavior.
 *
 * Touch-and-hold (v0.11) opens a context menu of feed-level quick actions —
 * the things that previously required opening the feed (or didn't exist):
 * play the newest episode, refresh just this feed, mark the whole feed
 * played, copy the feed URL. Tap still navigates; the menu is additive.
 */
@Composable
private fun PodcastRow(
    pod: Podcast,
    artworkUrl: String?,
    newEpisodeCount: Int,
    /** Message of this feed's failed/timed-out latest refresh, or null. */
    refreshError: String?,
    onClick: () -> Unit,
    onPlayNewest: () -> Unit,
    onRefreshFeed: () -> Unit,
    onMarkAllPlayed: () -> Unit,
    onCopyFeedUrl: () -> Unit,
    titleOverride: String? = null,
    indent: Boolean = false,
) {
    // Indent lives on the wrapper Box (not the Card) so the context menu
    // anchors inside the indented bounds too.
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = if (indent) 24.dp else 0.dp)
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = {
                        // Same pulse as the app's other holds (pause-skip
                        // control, scrubber) so the gesture family feels
                        // consistent.
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    },
                ),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ThemedArtwork(artworkUrl = artworkUrl, size = 64.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        titleOverride ?: pod.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2
                    )
                    Text(
                        "${pod.episodes.size} episodes",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (newEpisodeCount > 0) {
                        Spacer(Modifier.height(4.dp))
                        NewEpisodesBadge(count = newEpisodeCount)
                    }
                    if (refreshError != null) {
                        Spacer(Modifier.height(4.dp))
                        RefreshErrorChip(refreshErrorLabel(refreshError))
                    }
                }
            }
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text("Play newest episode") },
                leadingIcon = { Icon(painterResource(R.drawable.play_circle_24), null) },
                onClick = { menuOpen = false; onPlayNewest() },
            )
            DropdownMenuItem(
                text = { Text("Refresh this feed") },
                leadingIcon = { Icon(painterResource(R.drawable.refresh_24), null) },
                onClick = { menuOpen = false; onRefreshFeed() },
            )
            DropdownMenuItem(
                text = { Text("Mark all played") },
                leadingIcon = { Icon(painterResource(R.drawable.check_circle_24), null) },
                onClick = { menuOpen = false; onMarkAllPlayed() },
            )
            DropdownMenuItem(
                text = { Text("Copy feed URL") },
                leadingIcon = { Icon(painterResource(R.drawable.content_copy_24), null) },
                onClick = { menuOpen = false; onCopyFeedUrl() },
            )
        }
    }
}

/**
 * Distinguished catalog row for a Kabod Pack — RSS-shaped pointers to
 * *completed* bodies of work (verse-by-verse expositions, lecture series, etc).
 *
 * Visual differentiation from the regular [PodcastRow]:
 *  - A primary-tinted border. The card sits on `surface` (not `surfaceVariant`)
 *    so the border reads cleanly across all themes — these aren't "just another
 *    podcast" cards.
 *  - A small `MenuBook` glyph badged onto the lower-right of the artwork.
 *    Reads as "open book / scripture exposition" without spelling out a
 *    denomination or imposing a logo.
 *  - The Hebrew word כָּבוֹד ("kabod" — weight, glory, presence) in a chip
 *    floating in the upper-right corner. The word names the format and
 *    carries the gravitas the pastor's labor deserves.
 *  - "{author} · {N} items" subtitle (vs RSS's "{N} episodes") since these
 *    feeds are archived and the speaker identity is a primary identifier.
 *
 * Internal (not private) since v0.11: the catalog collapses the packs
 * under the gold tile of [PackTilesRow]; the individual rows render on
 * [KabodPacksScreen].
 */
@Composable
internal fun KabodPackRow(
    pod: Podcast,
    artworkUrl: String?,
    newEpisodeCount: Int,
    onClick: () -> Unit,
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        border = BorderStroke(
            1.5.dp,
            MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        ),
    ) {
        Box {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Artwork + book-glyph badge anchored to the lower-right
                // corner. Surface gives the badge a circular plate so the icon
                // reads cleanly against any artwork.
                Box {
                    ThemedArtwork(artworkUrl = artworkUrl, size = 64.dp)
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .offset(x = 4.dp, y = 4.dp)
                            .size(24.dp),
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary,
                    ) {
                        Icon(
                            painterResource(R.drawable.menu_book_24),
                            contentDescription = null,
                            modifier = Modifier.padding(4.dp),
                        )
                    }
                }
                Spacer(Modifier.width(12.dp))
                // 56dp end-padding reserves room for the kabod chip in the
                // upper-right so a long title doesn't wrap behind it.
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 56.dp)
                ) {
                    Text(
                        pod.title,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2
                    )
                    // A multi-preacher pack's channel author is only a
                    // placeholder ("Various preachers"); the count of
                    // distinct preachers says more about what's inside.
                    val preacherCount = remember(pod) {
                        com.lofipod.app.data.PreacherFilter
                            .preachersOf(pod.episodes.map { it.speaker }).size
                    }
                    val subtitle = when {
                        preacherCount > 1 -> "$preacherCount preachers  ·  ${pod.episodes.size} items"
                        pod.author != null -> "${pod.author}  ·  ${pod.episodes.size} items"
                        else -> "${pod.episodes.size} items"
                    }
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (newEpisodeCount > 0) {
                        Spacer(Modifier.height(4.dp))
                        NewEpisodesBadge(count = newEpisodeCount)
                    }
                }
            }
            // Hebrew kabod chip (כבוד), upper-right.
            //
            // Font history on this badge:
            //   pre-v0.10.16 — Android system Noto Sans Hebrew. Clean
            //     print typography, missing tagin (תגין / kether crowns).
            //   v0.10.16 — hand-drawn Compose Canvas glyph. User judged
            //     it amateurish, fairly.
            //   v0.10.17 (current) — Culmus Stam Ashkenaz CLM, a proper
            //     Stam (סת"ם) sofer-quill Hebrew font with authentic
            //     tagin. Vendored under GPL-with-font-exception (safe
            //     for sideloaded use); see STAM_LICENSE.md in the repo
            //     root for attribution + license details.
            Surface(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 10.dp, end = 10.dp),
                color = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = MaterialTheme.shapes.small,
            ) {
                Text(
                    // Unpointed spelling. The Stam font renders these
                    // four letters (kaf, bet, vav, dalet) in the
                    // traditional calligraphic sofer style.
                    text = "כבוד",
                    fontSize = 16.sp,
                    fontFamily = stamHebrewFamily,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                )
            }
        }
    }
}

/**
 * Card-stack header for a [SourceGroup]. Uses the first child's artwork as a
 * stand-in (cheap and recognizable; a bespoke stacked-thumbnail visual is a
 * later iteration). Tapping toggles inline expansion of the children below;
 * touch-and-hold opens group-wide quick actions (refresh every child feed,
 * mark the whole cluster played).
 */
@Composable
private fun GroupRow(
    group: SourceGroup,
    leadArtworkUrl: String?,
    feedCount: Int,
    totalEpisodes: Int,
    newEpisodeCount: Int,
    /** Children whose latest refresh failed — surfaced on the collapsed header. */
    failedCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    onRefreshGroup: () -> Unit,
    onMarkGroupPlayed: () -> Unit,
) {
    val rotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        label = "group-chevron"
    )
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Box(Modifier.fillMaxWidth()) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onToggle,
                    onLongClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    },
                ),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(
                modifier = Modifier.padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ThemedArtwork(artworkUrl = leadArtworkUrl, size = 64.dp)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        group.groupName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 2
                    )
                    Text(
                        if (totalEpisodes > 0) "$feedCount feeds  ·  $totalEpisodes episodes"
                        else "$feedCount feeds",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (newEpisodeCount > 0) {
                        Spacer(Modifier.height(4.dp))
                        NewEpisodesBadge(count = newEpisodeCount)
                    }
                    if (failedCount > 0) {
                        Spacer(Modifier.height(4.dp))
                        RefreshErrorChip(
                            if (failedCount == 1) "1 feed didn't refresh"
                            else "$failedCount feeds didn't refresh"
                        )
                    }
                }
                Icon(
                    painterResource(R.drawable.expand_more_24),
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .size(28.dp)
                        .graphicsLayer { rotationZ = rotation }
                )
            }
        }
        DropdownMenu(
            expanded = menuOpen,
            onDismissRequest = { menuOpen = false },
        ) {
            DropdownMenuItem(
                text = { Text("Refresh these feeds") },
                leadingIcon = { Icon(painterResource(R.drawable.refresh_24), null) },
                onClick = { menuOpen = false; onRefreshGroup() },
            )
            DropdownMenuItem(
                text = { Text("Mark all played") },
                leadingIcon = { Icon(painterResource(R.drawable.check_circle_24), null) },
                onClick = { menuOpen = false; onMarkGroupPlayed() },
            )
        }
    }
}

/**
 * Stam Ashkenaz CLM font family — sofer-quill Hebrew script with
 * authentic tagin. Used by the kabod chip in [KabodPackRow]. Vendored
 * from Culmus Hebrew Fonts under GPL with font exception (the
 * exception explicitly permits embedding the unaltered font in any
 * document/app without GPL contamination). See [STAM_LICENSE.md] in
 * the repo root.
 *
 * Module-level so the FontFamily is constructed once (font loading is
 * cheap but not free; one allocation beats one-per-recomposition of
 * the catalog).
 */
internal val stamHebrewFamily = FontFamily(
    Font(R.font.stam_ashkenaz_clm),
)

// v0.10.16's hand-drawn KabodStamGlyph + drawKaf/drawBet/drawVav/
// drawDalet/drawTagin helpers were removed in v0.10.17. Replaced by
// the Stam Ashkenaz CLM font wired into the kabod chip's Text above
// (stamHebrewFamily). Restore from git history (commit 95d03f1) if a
// future re-design ever wants the Canvas-drawn path back.

// ---- v0.11 catalog top cards -------------------------------------------

// Bullion palette for the Kabod tile. Anchored on the app's de-facto brand
// gold (MostExcellentGold 0xFFD4A017 in MyListsScreen).
private val GoldDeep = Color(0xFF8F6A10)
private val GoldBright = Color(0xFFF3CE5E)
private val GoldInk = Color(0xFF3A2B04)
private val GoldLight = Color(0xFFFFF4CC)

// Charcoal palette for Sermons by book: the dark material with white type,
// shared by the catalog tile, the list rows and the dark covers.
internal val CharcoalCard = Color(0xFF1C1E22)
private val CharcoalEdge = Color(0xFF4A4E56)
internal val CharcoalText = Color(0xFFF7F5EF)
internal val CharcoalSubtle = Color(0xFFB9BCC3)

/**
 * The catalog's pack row (v0.11.11): two equal tiles side by side, Kabod
 * packs on the left and Sermons by book on the right, the same height.
 * Both are theme-independent materials: bullion gold, and charcoal with
 * white type. Their backgrounds are rendered by tools/make-kabod-art.py:
 * `kabod_tile_gold.webp` engraves the canon small, `sermons_tile_dark.webp`
 * only fine page rules (no book names on that tile, user direction); both
 * fade out toward the left where the type sits, so the type stands on clean
 * material instead of a pasted-on plate (the v0.11.10 card's weak spot).
 */
@Composable
internal fun PackTilesRow(
    kabodPackCount: Int,
    kabodSermonCount: Int,
    kabodNew: Int,
    bookPreacherCount: Int,
    bookSermonCount: Int,
    booksNew: Int,
    onOpenKabod: () -> Unit,
    onOpenBooks: () -> Unit,
    onImportPack: (() -> Unit)? = null,
    onRefreshKabod: (() -> Unit)? = null,
    onRefreshBooks: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val tileMod = Modifier.weight(1f).fillMaxHeight()
        EngravedTile(
            background = R.drawable.kabod_tile_gold,
            edge = GoldDeep,
            frameShade = GoldDeep.copy(alpha = 0.75f),
            frameLip = GoldLight.copy(alpha = 0.85f),
            clickLabel = "Open Kabod packs",
            onClick = onOpenKabod,
            newCount = kabodNew,
            newColors = GoldInk to GoldBright,
            menu = listOfNotNull(
                onImportPack?.let { Triple("Import pack…", R.drawable.folder_open_24, it) },
                onRefreshKabod?.let { Triple("Refresh packs", R.drawable.refresh_24, it) },
            ),
            modifier = tileMod,
            top = {
                Text(
                    text = "כבוד",
                    fontSize = 38.sp,
                    fontFamily = stamHebrewFamily,
                    color = GoldInk,
                    style = LocalTextStyle.current.copy(shadow = engravedShadow(GoldLight)),
                )
            },
        ) {
            Text(
                "Kabod packs",
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = GoldInk,
                style = LocalTextStyle.current.copy(shadow = engravedShadow(GoldLight)),
            )
            // Counts come from the in-memory feed cache, which hydrates after
            // the cold-start refresh: no "0 packs" before then. Free to wrap
            // at large font scales (the row grows to fit).
            if (kabodPackCount > 0) {
                // One count per line (user direction): packs, then sermons.
                TileCount("$kabodPackCount packs", GoldInk.copy(alpha = 0.8f))
                TileCount("$kabodSermonCount sermons", GoldInk.copy(alpha = 0.8f))
            }
        }
        EngravedTile(
            background = R.drawable.sermons_tile_dark,
            edge = CharcoalEdge,
            frameShade = Color.Black.copy(alpha = 0.6f),
            frameLip = Color.White.copy(alpha = 0.16f),
            clickLabel = "Open Sermons by book",
            onClick = onOpenBooks,
            newCount = booksNew,
            newColors = CharcoalText to CharcoalCard,
            menu = listOfNotNull(
                onRefreshBooks?.let { Triple("Refresh", R.drawable.refresh_24, it) },
            ),
            modifier = tileMod,
            top = {
                // A book glyph as the tile's anchor, as the Hebrew is the
                // Kabod tile's. No book names anywhere on the tile (user
                // direction, v0.11.11): the books are listed one tap in.
                Icon(
                    painterResource(R.drawable.menu_book_24),
                    contentDescription = null,
                    tint = CharcoalText,
                    modifier = Modifier.size(38.dp),
                )
            },
        ) {
            Text(
                "Sermons by book",
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.SemiBold,
                fontSize = 16.sp,
                color = CharcoalText,
                style = LocalTextStyle.current.copy(shadow = engravedShadow(Color.Black.copy(alpha = 0.8f))),
            )
            if (bookSermonCount > 0) {
                TileCount("$bookPreacherCount preachers", CharcoalSubtle)
                TileCount("$bookSermonCount sermons", CharcoalSubtle)
            }
        }
    }
}

/** One count line on a catalog tile ("4 packs", "316 sermons"). */
@Composable
private fun TileCount(text: String, color: Color) {
    Text(text, fontSize = 12.sp, color = color, lineHeight = 16.sp)
}

/** A hard one-direction shadow 1.5 dp below the glyphs: on gold a light
 *  lip (stamped into the metal), on charcoal a dark one (cut in). */
@Composable
private fun engravedShadow(color: Color): androidx.compose.ui.graphics.Shadow {
    val dy = with(androidx.compose.ui.platform.LocalDensity.current) { 1.5.dp.toPx() }
    return androidx.compose.ui.graphics.Shadow(
        color = color,
        offset = androidx.compose.ui.geometry.Offset(0f, dy),
        blurRadius = 0f,
    )
}

/**
 * One catalog tile: an engraved background bitmap, an inset double hairline
 * (a dark cut with a light lip, like the covers' frame), a "new" pill in the
 * upper right when there is something new, and an optional touch-and-hold
 * menu of (label, icon, action).
 */
@Composable
private fun EngravedTile(
    background: Int,
    edge: Color,
    frameShade: Color,
    frameLip: Color,
    clickLabel: String,
    onClick: () -> Unit,
    newCount: Int,
    newColors: Pair<Color, Color>,
    menu: List<Triple<String, Int, () -> Unit>>,
    modifier: Modifier = Modifier,
    /** The tile's anchor (upper left); the "N new" pill shares its row. */
    top: @Composable () -> Unit,
    /** Name and counts, pinned to the bottom. */
    content: @Composable ColumnScope.() -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Box(modifier) {
        Card(
            modifier = Modifier
                .fillMaxSize()
                .heightIn(min = 128.dp)
                .combinedClickable(
                    onClickLabel = clickLabel,
                    onClick = onClick,
                    onLongClick = if (menu.isNotEmpty()) {
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            menuOpen = true
                        }
                    } else null,
                ),
            border = BorderStroke(1.dp, edge),
        ) {
            Box(Modifier.fillMaxSize()) {
                Image(
                    painter = painterResource(background),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                )
                Box(
                    Modifier
                        .matchParentSize()
                        .padding(5.dp)
                        .drawBehind {
                            val w = 1.dp.toPx()
                            val r = androidx.compose.ui.geometry.CornerRadius(7.dp.toPx())
                            drawRoundRect(frameShade, cornerRadius = r,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(w))
                            drawRoundRect(
                                frameLip,
                                topLeft = androidx.compose.ui.geometry.Offset(w, w),
                                size = androidx.compose.ui.geometry.Size(size.width - w, size.height - w),
                                cornerRadius = r,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(w),
                            )
                        }
                )
                Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 14.dp)) {
                    // Anchor and pill side by side, so a wide anchor (or a
                    // large font scale) pushes the pill instead of hiding
                    // under it.
                    Row(verticalAlignment = Alignment.Top) {
                        Box(Modifier.weight(1f)) { top() }
                        if (newCount > 0) {
                            Spacer(Modifier.width(6.dp))
                            Surface(
                                color = newColors.first,
                                contentColor = newColors.second,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text(
                                    "$newCount new",
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                )
                            }
                        }
                    }
                    Spacer(Modifier.weight(1f).heightIn(min = 6.dp))
                    content()
                }
            }
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            menu.forEach { (label, icon, action) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    leadingIcon = { Icon(painterResource(icon), null) },
                    onClick = { menuOpen = false; action() },
                )
            }
        }
    }
}

/**
 * A Sermons by book pack in its list (v0.11.11): the dark material with
 * white type, the book's dark cover, and who is inside (preachers and
 * sermon count, then the first names) instead of the Kabod chip — these
 * packs gather many preachers, so there is no single author to credit and
 * no "Part N" numbering.
 */
@Composable
internal fun SermonBookRow(
    pod: Podcast,
    onClick: () -> Unit,
) {
    val preachers = remember(pod) {
        com.lofipod.app.data.PreacherFilter.preachersOf(pod.episodes.map { it.speaker })
    }
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = CharcoalCard, contentColor = CharcoalText),
        border = BorderStroke(1.dp, CharcoalEdge),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            ThemedArtwork(artworkUrl = pod.artworkUrl, size = 64.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    pod.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.SemiBold,
                    color = CharcoalText,
                    maxLines = 2,
                )
                Text(
                    "${preachers.size} preachers  ·  ${pod.episodes.size} sermons",
                    style = MaterialTheme.typography.bodySmall,
                    color = CharcoalSubtle,
                )
                if (preachers.isNotEmpty()) {
                    Text(
                        preachers.joinToString(", ") { it.name },
                        style = MaterialTheme.typography.bodySmall,
                        color = CharcoalSubtle.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

// Cool-slate palette for the device card — deliberately the tonal
// opposite of the gold card so the two special sources at the catalog
// top read as different materials: warm bullion vs brushed steel.
private val SlateDeep = Color(0xFF1F2733)
private val SlateMid = Color(0xFF303C4E)
private val SlateEdge = Color(0xFF54677F)
private val SlateText = Color(0xFFE8EEF6)
private val SlateAccent = Color(0xFF9FC2E8)

/**
 * The user's device as a source — pinned above everything. Shows the
 * device's own name (the user-assigned one when set, hardware model
 * otherwise) with a phone glyph; tap opens the Device files screen where
 * local audio files can be added and played.
 */
@Composable
internal fun DeviceCard(
    deviceName: String,
    fileCount: Int,
    onClick: () -> Unit,
    /** Touch-and-hold quick action (v0.11): jump straight into the SAF
     *  picker without opening the Device files screen first. Optional so
     *  the card stays drop-in for hosts without a picker. */
    onAddFiles: (() -> Unit)? = null,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    Box(Modifier.fillMaxWidth()) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = onClick,
                onLongClick = if (onAddFiles != null) {
                    {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        menuOpen = true
                    }
                } else null,
            ),
        border = BorderStroke(1.5.dp, SlateEdge),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .background(Brush.verticalGradient(listOf(SlateMid, SlateDeep)))
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = CircleShape,
                    color = SlateDeep,
                    contentColor = SlateAccent,
                    border = BorderStroke(1.dp, SlateEdge),
                    modifier = Modifier.size(44.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.smartphone_24),
                        contentDescription = null,
                        modifier = Modifier.padding(9.dp),
                    )
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        deviceName,
                        style = MaterialTheme.typography.titleMedium,
                        color = SlateText,
                        maxLines = 1,
                    )
                    Text(
                        if (fileCount > 0) "This device  ·  $fileCount files"
                        else "This device  ·  play your own audio files",
                        style = MaterialTheme.typography.bodySmall,
                        color = SlateAccent.copy(alpha = 0.85f),
                    )
                }
            }
        }
    }
    DropdownMenu(
        expanded = menuOpen,
        onDismissRequest = { menuOpen = false },
    ) {
        DropdownMenuItem(
            text = { Text("Add audio files…") },
            leadingIcon = { Icon(painterResource(R.drawable.add_24), null) },
            onClick = {
                menuOpen = false
                onAddFiles?.invoke()
            },
        )
    }
    }
}
