@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.lofipod.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.bible.BibleCanon
import com.lofipod.app.data.Settings
import com.lofipod.app.data.Sources
import com.lofipod.app.data.db.EpisodeScriptureEntity
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.player.PlayerController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Canon-order Bible-index browse. Logos-style. Tier hierarchy:
 *
 *   Books (color-coded grid by canonical group, grayed when no coverage)
 *     -> Chapters (numeric grid, grayed when no coverage)
 *       -> Sermons covering that chapter, with a "Play through from here"
 *          affordance that flips the canon-order autoplay flag and
 *          starts the chosen episode.
 *
 * v0.6.4 dropped the verse-grid layer that originally sat between
 * chapter and sermons — verse-level coverage was too sparse to be
 * useful given the description-only chapter detection most RSS feeds
 * provide. Chapter-level granularity matches what the auto-tagger can
 * reliably extract and what users want to navigate by.
 *
 * Excluded feeds (per [Settings.canonBrowseExcludedFeeds]) are filtered
 * out of the coverage data so the user can hide noisy or off-topic
 * sources from this view without removing them from the catalog.
 */
@Composable
fun CanonBrowseScreen(
    controller: PlayerController,
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as LofiPodApp
    val settings = remember { Settings(app) }
    val scope = rememberCoroutineScope()

    val excluded by settings.canonBrowseExcludedFeeds.collectAsState(initial = emptySet())

    // Coverage is loaded once per (excluded, refreshTick) and grouped by book.
    // Tick bumps when the user comes back from playing something or toggles
    // a source filter so the grid reflects fresh data.
    var refreshTick by remember { mutableIntStateOf(0) }
    var coverage by remember { mutableStateOf<Coverage?>(null) }
    LaunchedEffect(excluded, refreshTick) {
        coverage = withContext(Dispatchers.IO) { loadCoverage(app, excluded) }
    }

    // BrowsePath holds a BibleCanon.Book reference (data class with
    // IntArray fields), which doesn't survive Bundle marshalling cleanly,
    // so we use plain `remember`. Rotation will reset to the book grid;
    // acceptable for v1.
    var path by remember { mutableStateOf(BrowsePath.empty()) }
    var sourceFilterOpen by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            path.book == null -> "Bible index"
                            path.chapter == null -> path.book!!.canonicalName
                            else -> "${path.book!!.canonicalName} ${path.chapter}"
                        }
                    )
                },
                navigationIcon = {
                    IconButton(onClick = {
                        if (path.isEmpty()) onBack() else path = path.pop()
                    }) {
                        Icon(
                            painterResource(R.drawable.arrow_back_24),
                            contentDescription = "Back",
                            modifier = Modifier.size(28.dp),
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { sourceFilterOpen = true }) {
                        Icon(
                            painterResource(R.drawable.tune_24),
                            contentDescription = "Source filter",
                            modifier = Modifier.size(24.dp),
                        )
                    }
                },
            )
        },
    ) { padding ->
        val cov = coverage
        if (cov == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                CircularProgressIndicator()
            }
            return@Scaffold
        }
        Column(Modifier.padding(padding).fillMaxSize()) {
            when {
                path.book == null -> BookGrid(
                    cov = cov,
                    onBookTap = { book ->
                        if (cov.bookCounts[book.canonicalName].let { it != null && it > 0 }) {
                            path = path.copy(book = book)
                        }
                    },
                )
                path.chapter == null -> ChapterGrid(
                    book = path.book!!,
                    cov = cov,
                    onChapterTap = { ch -> path = path.copy(chapter = ch) },
                )
                else -> SermonsForChapter(
                    book = path.book!!,
                    chapter = path.chapter!!,
                    excluded = excluded,
                    onPlayCanonOrder = { episode ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                settings.setCanonAutoplayEnabled(true)
                            }
                            controller.playEpisode(
                                ep = episode,
                                podcastTitle = "",
                                podcastArt = episode.episodeArtworkUrl,
                            )
                        }
                    },
                    onPlayOnce = { episode ->
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                // Manual play of one episode: ensure canon-autoplay
                                // doesn't carry over from a prior selection.
                                settings.setCanonAutoplayEnabled(false)
                            }
                            controller.playEpisode(
                                ep = episode,
                                podcastTitle = "",
                                podcastArt = episode.episodeArtworkUrl,
                            )
                        }
                    },
                )
            }
        }
    }

    if (sourceFilterOpen) {
        SourceFilterDialog(
            current = excluded,
            onClose = { sourceFilterOpen = false },
            onSave = { newSet ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        settings.setCanonBrowseExcludedFeeds(newSet)
                    }
                    refreshTick++
                }
                sourceFilterOpen = false
            },
        )
    }
}

/** Path through the browse hierarchy. Plain remember (not rememberSaveable)
 *  because BibleCanon.Book has IntArray fields that don't bundle cleanly. */
private data class BrowsePath(
    val book: BibleCanon.Book? = null,
    val chapter: Int? = null,
) {
    fun isEmpty(): Boolean = book == null
    fun pop(): BrowsePath = when {
        chapter != null -> copy(chapter = null)
        else -> empty()
    }
    companion object { fun empty() = BrowsePath() }
}

/**
 * Per-feed-excluded coverage snapshot. Built once per filter change, then
 * the grids consult the maps directly without re-querying the DB. v0.6.4
 * dropped the verse-grid layer per user feedback (verse-level was too
 * sparse to be useful given description-only chapter detection).
 */
private data class Coverage(
    /** book canonical name → number of chapter-resolved episodes for that book. */
    val bookCounts: Map<String, Int>,
    /** book → set of chapter numbers with at least one covered episode. */
    val chaptersByBook: Map<String, Set<Int>>,
)

private suspend fun loadCoverage(app: LofiPodApp, excluded: Set<String>): Coverage {
    val all = app.db.episodeScriptureDao().getAll()
    // Read once per load. The grid reloads on every entry to this screen,
    // and the preacher chips live on the Episodes screen, so they can't
    // change while this snapshot is on screen.
    val stored = Settings(app).hiddenSpeakers.first()
    val droppedGuids: Set<String> =
        if (excluded.isEmpty() && !CanonSermonSources.anyHidden(stored)) emptySet() else {
        // Resolve guid → owning feed (the same rule the sermon list uses,
        // [CanonSermonSources.candidateFeeds] + [CanonSermonSources.listing])
        // to drop the rows the list would not show: rows whose feed is
        // excluded (episode_state's feedUrl, else — for rows nobody has
        // touched yet — the kabod pack, else the feed cache; a row owned by
        // an excluded pack moves to an included church feed carrying the
        // same guid), and pack-context rows by a preacher hidden with the
        // pack's chips. One pass per table; lookup maps kept local.
        val stateFeed = app.db.episodeStateDao().getAll().associate { it.guid to it.feedUrl }
        val kabod = app.db.episodeKabodDao().getAll().associateBy { it.guid }
        // Orphans only matter to the source filter: a guid with no kabod
        // row is never in pack context, so the preacher filter skips it.
        val orphans = if (excluded.isEmpty()) emptySet<String>() else all.mapNotNullTo(HashSet()) { row ->
            row.guid.takeIf { it !in stateFeed && it !in kabod }
        }
        val cachedFeed = feedsInCache(app, orphans)
        val carriers = if (excluded.isEmpty()) emptyMap() else ordinaryFeedsCarrying(
            app,
            all.mapNotNullTo(HashSet()) { row ->
                row.guid.takeIf { g ->
                    CanonSermonSources.ownerIsExcludedPack(
                        CanonSermonSources.candidateFeeds(stateFeed[g], kabod[g]?.packId, null),
                        excluded,
                    )
                }
            },
        )
        val pods = PodcastMemo(app)
        val hiddenByPack = hiddenPreachersByPack(stored, kabod.values.mapTo(HashSet()) { it.packId }, pods)
        // The pack's own Episode.speaker — what the Episodes chips and the
        // part-order walk test — for the packs that hide anyone.
        val packSpeaker = HashMap<String, Map<String, String?>>()
        for (packId in hiddenByPack.keys) {
            packSpeaker[packId] = pods.get(com.lofipod.app.data.PreacherFilter.packFeedUrl(packId))
                ?.episodes?.associate { it.guid to it.speaker }.orEmpty()
        }
        all.mapNotNullTo(HashSet()) { row ->
            val g = row.guid
            val k = kabod[g]
            val candidates = CanonSermonSources.candidateFeeds(stateFeed[g], k?.packId, cachedFeed[g])
            // Nothing knows this guid: not filterable (as before).
            if (candidates.isEmpty()) return@mapNotNullTo null
            val listing = CanonSermonSources.listing(candidates, excluded, carriers[g].orEmpty())
                ?: return@mapNotNullTo g
            // The pack's Episode.speaker, as the list tests it; the kabod
            // row's only for a guid the loaded pack no longer has.
            val speaker = k?.let { kr ->
                val inPack = packSpeaker[kr.packId]
                if (inPack != null && g in inPack) inPack[g] else kr.speaker
            }
            g.takeUnless {
                CanonSermonSources.passesPreacherFilter(g, listing.owner, k?.packId, speaker) { packId ->
                    hiddenByPack[packId].orEmpty()
                }
            }
        }
    }
    val filtered = if (droppedGuids.isEmpty()) all else all.filter { it.guid !in droppedGuids }
    val bookCounts = HashMap<String, Int>()
    val chapters = HashMap<String, MutableSet<Int>>()
    for (row in filtered) {
        // A book only "counts" (= renders highlighted in the book grid)
        // when it has a chapter-resolved row. Without this guard, a row
        // that detected a book name but no chapter (e.g., a Kabod pack
        // where scriptureStartCh was null, or a sloppy regex hit) would
        // mark the book as covered but every chapter cell stays gray —
        // user reports tapping a "highlighted" book and seeing nothing.
        val sCh = row.startCh ?: continue
        val eCh = row.endCh ?: sCh
        bookCounts[row.book] = (bookCounts[row.book] ?: 0) + 1
        for (ch in sCh..eCh) {
            chapters.getOrPut(row.book) { mutableSetOf() }.add(ch)
        }
    }
    return Coverage(bookCounts, chapters)
}

@Composable
private fun BookGrid(
    cov: Coverage,
    onBookTap: (BibleCanon.Book) -> Unit,
) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(4),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(BibleCanon.BOOKS, key = { it.canonicalName }) { book ->
            val count = cov.bookCounts[book.canonicalName] ?: 0
            BookCell(book = book, count = count, onClick = { onBookTap(book) })
        }
    }
}

@Composable
private fun BookCell(book: BibleCanon.Book, count: Int, onClick: () -> Unit) {
    val active = count > 0
    val baseColor = groupColor(book.group)
    val bg = if (active) baseColor else baseColor.copy(alpha = 0.18f)
    val ink = if (active) Color.White.copy(alpha = 0.95f)
              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
    Box(
        modifier = Modifier
            .height(64.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .let { if (active) it.clickable(onClick = onClick) else it }
            .padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                book.canonicalName,
                color = ink,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                textAlign = TextAlign.Center,
            )
            if (active) {
                Text("$count", color = ink, fontSize = 9.sp)
            }
        }
    }
}

@Composable
private fun ChapterGrid(
    book: BibleCanon.Book,
    cov: Coverage,
    onChapterTap: (Int) -> Unit,
) {
    val coveredChapters = cov.chaptersByBook[book.canonicalName] ?: emptySet()
    val baseColor = groupColor(book.group)
    LazyVerticalGrid(
        columns = GridCells.Fixed(6),
        contentPadding = PaddingValues(12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items((1..book.chapterCount).toList(), key = { it }) { ch ->
            val active = ch in coveredChapters
            NumericCell(
                label = "$ch",
                active = active,
                accent = baseColor,
                onClick = { if (active) onChapterTap(ch) },
            )
        }
    }
}


@Composable
private fun NumericCell(
    label: String,
    active: Boolean,
    accent: Color,
    onClick: () -> Unit,
) {
    val bg = if (active) accent else accent.copy(alpha = 0.10f)
    val ink = if (active) Color.White
              else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.30f)
    Box(
        modifier = Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(6.dp))
            .background(bg)
            .let { if (active) it.clickable(onClick = onClick) else it },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = ink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
    }
}

/**
 * Every sermon indexed for [chapter] of [book], resolved to its Episode and
 * sorted by start chapter+verse — the natural canonical order, the same
 * order the smart-queue resolver walks at end-of-stream.
 *
 * Resolution follows [CanonSermonSources.candidateFeeds]. It used to need
 * an episode_state row (`?: continue`), so a sermon nobody had played or
 * acted on never listed — which is nearly every item of the 156-item John
 * pack — while the book/chapter grids (built from episode_scripture alone)
 * still highlighted its chapters. Untouched pack items now resolve through
 * their kabod row and the pack itself; untouched auto-tagged RSS episodes
 * through the hydrated feed cache. All on IO with batched reads; each
 * feed/pack is loaded at most once per call ([PodcastRepository.ensureLoaded]
 * parses a bundled pack once per process and is a map lookup after that).
 *
 * The list shows exactly what canon autoplay would walk through: a row in
 * PACK context (owned by kabod://<packId>) by a preacher hidden with that
 * pack's chips is left out, the rule of
 * [com.lofipod.app.data.PreacherFilter.isVisibleCanonCandidate]; a row owned
 * by a church feed lists regardless, as it plays there. A row owned by an
 * EXCLUDED pack lists under an included church feed that carries the same
 * guid (and plays there), so unchecking the pack never hides a church
 * feed's own sermon.
 */
private suspend fun loadSermonsForChapter(
    app: LofiPodApp,
    book: BibleCanon.Book,
    chapter: Int,
    excluded: Set<String>,
): List<EnrichedSermon> {
    // Pull every row tagged for this book; keep those whose
    // [startCh, endCh] range overlaps the requested chapter.
    val inChapter = app.db.episodeScriptureDao().forBook(book.canonicalName).filter { row ->
        val sCh = row.startCh ?: return@filter false
        val eCh = row.endCh ?: sCh
        chapter in sCh..eCh
    }
    if (inChapter.isEmpty()) return emptyList()
    val guids = inChapter.map { it.guid }
    val stateFeed = guids.chunked(SQL_CHUNK)
        .flatMap { app.db.episodeStateDao().getByGuids(it) }
        .associate { it.guid to it.feedUrl }
    val packId = guids.chunked(SQL_CHUNK)
        .flatMap { app.db.episodeKabodDao().getByGuids(it) }
        .associate { it.guid to it.packId }
    val orphans = guids.filterTo(HashSet()) { it !in stateFeed && it !in packId }
    val cachedFeed = feedsInCache(app, orphans)
    val carriers = ordinaryFeedsCarrying(app, guids.filterTo(HashSet()) { g ->
        CanonSermonSources.ownerIsExcludedPack(
            CanonSermonSources.candidateFeeds(stateFeed[g], packId[g], null), excluded,
        )
    })

    val pods = PodcastMemo(app)
    // Once per call, like the coverage grid (same snapshot rule).
    val stored = Settings(app).hiddenSpeakers.first()
    val hiddenByPack = hiddenPreachersByPack(stored, packId.values.toHashSet(), pods)

    val out = ArrayList<EnrichedSermon>(inChapter.size)
    for (m in inChapter) {
        val candidates = CanonSermonSources.candidateFeeds(
            stateFeed[m.guid], packId[m.guid], cachedFeed[m.guid],
        )
        // The owning feed decides the source filter, exactly as the
        // coverage grid does, so a chapter the grid grays out for an
        // excluded source never lists that source's sermons either.
        val listing = CanonSermonSources.listing(candidates, excluded, carriers[m.guid].orEmpty())
            ?: continue
        for (feedUrl in listing.feeds) {
            val podcast = pods.get(feedUrl) ?: continue
            val ep = podcast.episodes.firstOrNull { it.guid == m.guid } ?: continue
            // Pack context: the pack's own Episode.speaker against the
            // pack's hidden set, as canon autoplay and the chips do. A
            // hidden row is dropped, not looked up in a later feed.
            if (!CanonSermonSources.passesPreacherFilter(
                    m.guid, listing.owner, packId[m.guid], ep.speaker,
                ) { id -> hiddenByPack[id].orEmpty() }
            ) break
            // Credit the preacher when the row's own speaker isn't
            // just the feed's author: multi-preacher kabod packs
            // ("Various preachers") and guest preachers in a church
            // feed. Single-voice packs/feeds stay "ref · podcast".
            val speaker = com.lofipod.app.data.PreacherFilter.normalize(ep.speaker)
                ?.takeIf { !it.equals(podcast.author?.trim(), ignoreCase = true) }
            out.add(EnrichedSermon(ep, podcast.title, m, speaker))
            break
        }
    }
    return out.sortedWith(compareBy(
        { it.scripture.startCh ?: Int.MAX_VALUE },
        { it.scripture.startV ?: Int.MAX_VALUE },
    ))
}

/**
 * Which feed each of [guids] is in, from one scan of the hydrated feed
 * cache — for episode_scripture rows with neither an episode_state nor a
 * kabod row (RSS episodes the auto-tagger indexed that nobody touched;
 * episode_scripture carries no feedUrl). Ordinary feeds win over packs
 * for a guid both carry (pack items resolve through their kabod row
 * first anyway). Empty input does no work.
 */
private suspend fun feedsInCache(app: LofiPodApp, guids: Set<String>): Map<String, String> {
    if (guids.isEmpty()) return emptyMap()
    app.repo.hydrateFromDisk()
    val out = HashMap<String, String>()
    val pods = app.repo.allCached().sortedBy { it.feedUrl.startsWith("kabod://") }
    for (p in pods) {
        for (e in p.episodes) {
            if (e.guid in guids) out.putIfAbsent(e.guid, p.feedUrl)
        }
        if (out.size == guids.size) break
    }
    return out
}

/**
 * The ORDINARY (non-kabod) hydrated feeds that carry each of [guids], in
 * cache order — the church feeds a cross-listed sermon (spec A1) can list
 * under when the pack owning its row is excluded from the index. Packs are
 * never scanned: the owning pack is already known, and another pack is not
 * a church feed. Empty input does no work.
 */
private suspend fun ordinaryFeedsCarrying(
    app: LofiPodApp,
    guids: Set<String>,
): Map<String, List<String>> {
    if (guids.isEmpty()) return emptyMap()
    app.repo.hydrateFromDisk()
    val out = HashMap<String, MutableList<String>>()
    for (p in app.repo.allCached()) {
        if (CanonSermonSources.isPackFeed(p.feedUrl)) continue
        for (e in p.episodes) {
            if (e.guid !in guids) continue
            val feeds = out.getOrPut(e.guid) { ArrayList(1) }
            if (p.feedUrl !in feeds) feeds.add(p.feedUrl)
        }
    }
    return out
}

/** Per-load feed memo, nulls included (a feed that isn't loadable stays so). */
private class PodcastMemo(private val app: LofiPodApp) {
    private val pods = HashMap<String, Podcast?>()
    suspend fun get(feedUrl: String): Podcast? =
        if (pods.containsKey(feedUrl)) pods[feedUrl]
        else app.repo.ensureLoaded(feedUrl).also { pods[feedUrl] = it }
}

/**
 * The hidden preachers that apply to each of [packIds] — the stored names
 * through [com.lofipod.app.data.PreacherFilter.effectiveHidden] against the
 * pack's current preachers, the same computation as the player's canon
 * skip. A pack is only loaded when the store names someone in it; packs
 * hiding nobody are absent from the result.
 */
private suspend fun hiddenPreachersByPack(
    stored: Map<String, Set<String>>,
    packIds: Collection<String>,
    pods: PodcastMemo,
): Map<String, Set<String>> {
    if (!CanonSermonSources.anyHidden(stored)) return emptyMap()
    val out = HashMap<String, Set<String>>()
    for (packId in packIds) {
        val feedUrl = com.lofipod.app.data.PreacherFilter.packFeedUrl(packId)
        val storedHere = stored[feedUrl]
        if (storedHere.isNullOrEmpty()) continue
        val pack = pods.get(feedUrl) ?: continue
        val hidden = com.lofipod.app.data.PreacherFilter.effectiveHidden(
            com.lofipod.app.data.PreacherFilter.preachersOf(pack.episodes.map { it.speaker }),
            storedHere,
        )
        if (hidden.isNotEmpty()) out[packId] = hidden
    }
    return out
}

/** Under SQLite's 999-bound-variable limit on older devices. */
private const val SQL_CHUNK = 900

/**
 * The resolution order of a Canon Browse sermon, pure so the JVM tests
 * reach it. A cross-listed guid (spec A1: one Morrison sermon in both the
 * Agape feed and the John pack) lists under the feed its episode_state row
 * names when it has one, and in pack context when it is untouched — the
 * same context the player gives it.
 */
internal object CanonSermonSources {

    /**
     * Feeds to look a sermon up in, best first, without duplicates:
     * the feed its episode_state row was created under, then its kabod
     * pack's feed, then the feed the cache scan found it in. The first
     * entry is the OWNING feed (the source filter's key); later ones are
     * fallbacks for a feed that doesn't carry the guid (any more).
     */
    fun candidateFeeds(
        stateFeedUrl: String?,
        kabodPackId: String?,
        cachedFeedUrl: String?,
    ): List<String> = listOfNotNull(
        stateFeedUrl?.takeIf { it.isNotBlank() },
        kabodPackId?.takeIf { it.isNotBlank() }
            ?.let { com.lofipod.app.data.PreacherFilter.packFeedUrl(it) },
        cachedFeedUrl?.takeIf { it.isNotBlank() },
    ).distinct()

    /** A kabod pack's synthetic feed (`kabod://<packId>`). */
    fun isPackFeed(feedUrl: String): Boolean =
        feedUrl.startsWith(com.lofipod.app.data.PreacherFilter.packFeedUrl(""))

    /**
     * Where a row lists after the source filter: [owner] decides the
     * filter (and the preacher rule, see [passesPreacherFilter]); [feeds]
     * are the feeds to build the row from, best first.
     */
    data class Listing(val owner: String, val feeds: List<String>)

    /**
     * True when the row's owner ([candidates]' first entry) is a kabod pack
     * the user excluded — the only case that needs [listing]'s church-feed
     * lookup, so the only guids worth scanning the feed cache for.
     */
    fun ownerIsExcludedPack(candidates: List<String>, excluded: Set<String>): Boolean {
        val owner = candidates.firstOrNull() ?: return false
        return owner in excluded && isPackFeed(owner)
    }

    /**
     * The row's [Listing], or null when the source filter hides it (or no
     * feed knows the guid). An included owner lists under its candidates
     * minus excluded fallbacks, as before. An owner that is an EXCLUDED
     * pack hands the row to the first included ordinary feed among
     * [ordinaryCarriers] (the church feeds carrying the same guid, spec
     * A1), built from that feed alone so it plays in the church feed's
     * context. An excluded ordinary owner hides the row.
     */
    fun listing(
        candidates: List<String>,
        excluded: Set<String>,
        ordinaryCarriers: List<String>,
    ): Listing? {
        val owner = candidates.firstOrNull() ?: return null
        if (owner !in excluded) return Listing(owner, candidates.filter { it !in excluded })
        if (!isPackFeed(owner)) return null
        val alt = ordinaryCarriers.firstOrNull { it !in excluded && !isPackFeed(it) } ?: return null
        return Listing(alt, listOf(alt))
    }

    /**
     * The preacher-chip rule for one row, shared with canon autoplay
     * ([com.lofipod.app.data.PreacherFilter.isVisibleCanonCandidate]): a
     * row whose [owner] is its own pack (kabod://[packId]) is pack context,
     * and is left out when [speaker] is hidden in that pack; a row owned
     * by any other feed plays there, where the pack's chips don't apply.
     */
    fun passesPreacherFilter(
        guid: String,
        owner: String,
        packId: String?,
        speaker: String?,
        hiddenForPack: (packId: String) -> Set<String>,
    ): Boolean = com.lofipod.app.data.PreacherFilter.isVisibleCanonCandidate(
        com.lofipod.app.data.PreacherFilter.CanonCandidate(
            guid = guid, packId = packId, speaker = speaker, playFeedUrl = owner,
        ),
        hiddenForPack,
    )

    /** Any pack hides anyone (else the preacher rule can't drop a row). */
    fun anyHidden(stored: Map<String, Set<String>>): Boolean = stored.values.any { it.isNotEmpty() }
}

@Composable
private fun SermonsForChapter(
    book: BibleCanon.Book,
    chapter: Int,
    excluded: Set<String>,
    onPlayCanonOrder: (Episode) -> Unit,
    onPlayOnce: (Episode) -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as LofiPodApp
    // Null while loading (spinner, like the coverage load above) so a
    // chapter whose pack is still being parsed doesn't flash "No sermons".
    var rows by remember(book, chapter) { mutableStateOf<List<EnrichedSermon>?>(null) }
    LaunchedEffect(book, chapter, excluded) {
        rows = withContext(Dispatchers.IO) { loadSermonsForChapter(app, book, chapter, excluded) }
    }
    val loaded = rows
    if (loaded == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    if (loaded.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "No sermons covering this chapter yet.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(loaded, key = { it.episode.guid }) { row ->
            SermonRow(
                row = row,
                onPlayCanonOrder = { onPlayCanonOrder(row.episode) },
                onPlayOnce = { onPlayOnce(row.episode) },
            )
        }
    }
}

private data class EnrichedSermon(
    val episode: Episode,
    val podcastTitle: String,
    val scripture: EpisodeScriptureEntity,
    /** The episode's own speaker when it differs from the podcast author;
     *  null when the feed/pack has one voice (nothing to add). */
    val speakerCredit: String? = null,
)

@Composable
private fun SermonRow(
    row: EnrichedSermon,
    onPlayCanonOrder: () -> Unit,
    onPlayOnce: () -> Unit,
) {
    val sc = row.scripture
    val ref = buildString {
        append(sc.book)
        if (sc.startCh != null) {
            append(' '); append(sc.startCh)
            if (sc.startV != null) {
                append(':'); append(sc.startV)
                if (sc.endV != null && (sc.endV != sc.startV || (sc.endCh != null && sc.endCh != sc.startCh))) {
                    append('-')
                    if (sc.endCh != null && sc.endCh != sc.startCh) {
                        append(sc.endCh); append(':')
                    }
                    append(sc.endV)
                }
            }
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(row.episode.title, style = MaterialTheme.typography.titleSmall, maxLines = 2)
            Spacer(Modifier.height(2.dp))
            Text(
                listOfNotNull(ref, row.podcastTitle, row.speakerCredit).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                // The speaker credit makes this line long enough to run off
                // a narrow card ("John 3:16-21 · The Gospel of John · ...").
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(onClick = onPlayCanonOrder, modifier = Modifier.weight(1f)) {
                    Text("Play through from here", fontSize = 12.sp, maxLines = 1)
                }
                OutlinedButton(onClick = onPlayOnce) {
                    Text("Just this", fontSize = 12.sp, maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SourceFilterDialog(
    current: Set<String>,
    onClose: () -> Unit,
    onSave: (Set<String>) -> Unit,
) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as LofiPodApp
    var selected by remember { mutableStateOf(current) }
    val sources = remember { Sources.ALL }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Sources for canon browse") },
        text = {
            Column(modifier = Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text(
                    "Uncheck a source to hide its sermons from the Bible index. " +
                        "The catalog and direct playback are unaffected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                for (src in sources) {
                    val isIncluded = src.feedUrl !in selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selected = if (isIncluded) selected + src.feedUrl
                                           else selected - src.feedUrl
                            }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = isIncluded, onCheckedChange = null)
                        Spacer(Modifier.width(8.dp))
                        val title = app.repo.cached(src.feedUrl)?.title
                            ?: src.displayName
                            ?: src.feedUrl.take(40)
                        Text(title, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selected) }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onClose) { Text("Cancel") }
        },
    )
}

/**
 * Maps a canonical group to a tonal accent. Picked once here rather than
 * in the theme so the Bible index has a stable identity even when the
 * user switches visual directions (Lowlight, Cassette, etc.). The values
 * are inspired by traditional Christian publishing color associations
 * (royal blue for prophets, scarlet for the Gospels, etc.) without
 * cloning Logos directly.
 */
private fun groupColor(group: BibleCanon.Group): Color = when (group) {
    BibleCanon.Group.PENTATEUCH -> Color(0xFF8B6F47)        // earth / sand
    BibleCanon.Group.HISTORICAL -> Color(0xFF4A6741)        // forest olive
    BibleCanon.Group.WISDOM -> Color(0xFFB48638)            // amber gold
    BibleCanon.Group.MAJOR_PROPHETS -> Color(0xFF2D4F7C)    // royal blue
    BibleCanon.Group.MINOR_PROPHETS -> Color(0xFF3F7B8E)    // teal
    BibleCanon.Group.GOSPELS -> Color(0xFFA52A2A)           // scarlet
    BibleCanon.Group.ACTS -> Color(0xFFD4A017)              // pentecost yellow
    BibleCanon.Group.PAULINE -> Color(0xFF6A4C93)           // violet
    BibleCanon.Group.GENERAL_EPISTLES -> Color(0xFF4F7349)  // sage green
    BibleCanon.Group.REVELATION -> Color(0xFF3D2B56)        // deep purple
}
