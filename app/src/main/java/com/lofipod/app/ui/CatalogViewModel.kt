package com.lofipod.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lofipod.app.LofiPodApp
import com.lofipod.app.data.PodcastRepository
import com.lofipod.app.data.PodcastRepository.FeedStatus
import com.lofipod.app.data.Sources
import com.lofipod.app.data.model.Podcast
import com.lofipod.app.parser.SourceEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Reads the podcast canon from [Sources.PODCASTS] (compiled in) and fetches each
 * feed. There is no in-app way to add or remove podcasts — by design.
 *
 * v0.11.6: a pure VIEW of [PodcastRepository]. The UI state is derived from
 * the repository's observable podcasts + refresh state rather than from a
 * snapshot this ViewModel took at the end of its own refresh, so:
 *  - each feed's card updates the moment THAT feed lands (one slow host no
 *    longer holds back every other feed's new episodes);
 *  - refreshes started anywhere — app foreground, the periodic worker, a
 *    long-press, a deep link — show up here, with the spinner and banner;
 *  - a feed whose refresh failed keeps its cached card (plus an error
 *    chip) instead of dropping out of the catalog until the next success.
 */
class CatalogViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = (app as LofiPodApp).repo

    /** Disk hydration finished — until then an empty catalog means "not read yet", not "nothing cached". */
    private val hydrated = MutableStateFlow(false)

    val state: StateFlow<CatalogUiState> =
        combine(repo.podcasts, repo.refreshState, hydrated) { pods, refresh, hyd ->
            buildState(pods, refresh, hyd)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, CatalogUiState(loading = true))

    init {
        viewModelScope.launch {
            repo.hydrateFromDisk()
            hydrated.value = true
        }
        // Launch refresh. Joins one already in flight (the activity's
        // foreground check usually started it a moment earlier).
        repo.refreshAll()
    }

    /**
     * User-triggered refresh (pull, overflow menu, retry, pack import).
     * Single-flight in the repository: pulling again while a refresh runs
     * joins it rather than stacking a second full refresh.
     */
    fun refresh() {
        repo.refreshAll(recordTimings = true)
    }

    /**
     * Refresh ONE feed — the catalog card's long-press action. Fetches
     * just that source (network for RSS, asset re-parse for kabod://);
     * the repository publishes the result, so the card, the Episodes list
     * and autoplay all see it. [onResult] receives the fresh podcast, or
     * null when the fetch failed, on the main dispatcher — the card's
     * snackbar feedback hangs off it.
     */
    fun refreshOne(src: SourceEntry, onResult: (Podcast?) -> Unit = {}) {
        viewModelScope.launch {
            onResult(repo.refreshOne(src))
        }
    }

    private fun buildState(
        pods: Map<String, Podcast>,
        refresh: PodcastRepository.RefreshState,
        hydrated: Boolean,
    ): CatalogUiState {
        val sources = Sources.ALL
        val podcasts = sources.mapNotNull { pods[it.feedUrl] }
        val progressSources = refresh.sources.ifEmpty { sources }
        val feedProgress = progressSources.map { src ->
            val st = refresh.statuses[src.feedUrl]
            FeedLoadStatus(
                source = src,
                status = st?.status
                    ?: if (pods.containsKey(src.feedUrl)) FeedStatus.OK else FeedStatus.LOADING,
                errorMessage = st?.errorMessage,
            )
        }
        val feedErrors = buildMap {
            for ((url, st) in refresh.statuses) {
                if (st.status == FeedStatus.FAILED || st.status == FeedStatus.TIMEOUT) {
                    put(url, st.errorMessage ?: "Refresh failed")
                }
            }
        }
        val nothingYet = podcasts.isEmpty()
        return CatalogUiState(
            // Cold start with nothing to show yet — the full-screen progress list.
            loading = nothingYet && (!hydrated || refresh.refreshing || refresh.completedRuns == 0),
            refreshing = refresh.refreshing,
            feedProgress = feedProgress,
            podcasts = podcasts,
            error = if (nothingYet && hydrated && !refresh.refreshing && refresh.completedRuns > 0) {
                "Couldn't load any feeds. Check the connection and retry."
            } else null,
            feedErrors = feedErrors,
        )
    }
}

data class CatalogUiState(
    /** Nothing cached yet and the first load is still running (full-screen progress). */
    val loading: Boolean = false,
    /** A full refresh is in flight, however much is already cached — drives
     *  pull-to-refresh and the "Refreshing feeds X / N" banner. */
    val refreshing: Boolean = false,
    val feedProgress: List<FeedLoadStatus> = emptyList(),
    val podcasts: List<Podcast> = emptyList(),
    val error: String? = null,
    /** feedUrl -> message for feeds whose latest refresh attempt failed or
     *  timed out; their cards keep the cached copy and show a small chip. */
    val feedErrors: Map<String, String> = emptyMap(),
)

data class FeedLoadStatus(
    val source: SourceEntry,
    val status: FeedStatus,
    val errorMessage: String? = null
)
