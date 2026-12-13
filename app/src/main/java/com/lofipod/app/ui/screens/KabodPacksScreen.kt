package com.lofipod.app.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lofipod.app.LofiPodApp
import com.lofipod.app.R
import com.lofipod.app.data.Sources
import com.lofipod.app.data.model.Podcast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * A pack list: the Kabod packs (gold tile, [KabodPackRow] cards) or, with
 * [sermonsByBook], the Sermons by book packs (charcoal tile,
 * [SermonBookRow] cards) — v0.11.11 split the multi-preacher gospel packs
 * into their own kind. Packs show in their [Sources] list's (canonical)
 * order, each resolved from the in-memory repo cache with an asset-loader
 * fallback (same cold-start-safe pattern as EpisodesScreen: deep links /
 * process-death restore can land here before the catalog hydrated the
 * cache).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun KabodPacksScreen(
    onBack: () -> Unit,
    onPackClick: (Podcast) -> Unit,
    sermonsByBook: Boolean = false,
) {
    val app = LocalContext.current.applicationContext as LofiPodApp

    var packs by remember(sermonsByBook) { mutableStateOf<List<Podcast>>(emptyList()) }
    LaunchedEffect(sermonsByBook) {
        val entries = if (sermonsByBook) Sources.SERMONS_BY_BOOK else Sources.KABOD_PACKS
        packs = withContext(Dispatchers.IO) {
            entries.mapNotNull { entry ->
                app.repo.cached(entry.feedUrl)
                    ?: app.kabodLoader.loadIntoCache(entry.feedUrl)
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    if (sermonsByBook) {
                        Text("Sermons by book")
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "כבוד",
                                fontSize = 24.sp,
                                fontFamily = stamHebrewFamily,
                            )
                            Spacer(Modifier.width(10.dp))
                            Text("Kabod packs")
                        }
                    }
                },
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
        if (packs.isEmpty()) {
            Box(
                Modifier.fillMaxSize().padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    if (sermonsByBook) "Loading books…" else "Loading packs…",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.padding(padding),
                contentPadding = PaddingValues(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(packs, key = { it.feedUrl }) { pod ->
                    if (sermonsByBook) {
                        SermonBookRow(pod = pod, onClick = { onPackClick(pod) })
                    } else {
                        KabodPackRow(
                            pod = pod,
                            artworkUrl = pod.artworkUrl,
                            // New-episode badges are a live-feed affordance;
                            // the packs are archived bodies of work, so the
                            // badge is always 0 here (the catalog's tile
                            // aggregates any "new" state instead).
                            newEpisodeCount = 0,
                            onClick = { onPackClick(pod) }
                        )
                    }
                }
            }
        }
    }
}
