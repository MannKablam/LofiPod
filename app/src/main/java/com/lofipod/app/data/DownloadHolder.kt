package com.lofipod.app.data

import android.content.Context
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.lofipod.app.diagnostics.StartupTimings
import com.lofipod.app.util.AppVersion
import com.lofipod.app.youtube.ChunkingHttpDataSource
import com.lofipod.app.youtube.YtAudioResolver
import com.lofipod.app.youtube.YtResolvingDataSourceFactory
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Networking + DataSource plumbing for ExoPlayer playback.
 *
 * v0.6.9 reset: Media3's `DownloadManager`, `SimpleCache`, and
 * `StandaloneDatabaseProvider` are gone. Downloads are now app-owned (see
 * [LofiPodDownloader]); local files live as plain `.bin` files under
 * `filesDir/episode_audio/`. ExoPlayer reads them directly via
 * [DefaultDataSource]'s built-in `FileDataSource` for `file://` URIs, and
 * via [OkHttpDataSource] for `http://` / `https://` URIs.
 *
 * No more streaming-cache: a scrub-back during streaming will re-fetch the
 * relevant byte range from the network. Acceptable for podcasts (rare) and
 * a worthy trade for the simplicity of not coordinating two caching layers
 * with the downloader.
 */
class DownloadHolder(
    context: Context,
    /** Provider, not instance: the resolver's Innertube client is built on
     *  [httpClient], so it can only be created once this holder exists. */
    private val ytResolver: () -> YtAudioResolver,
) {

    /**
     * Shared OkHttp client used for both player streaming and the new
     * downloader. One client = one connection pool, fewer sockets, fewer
     * resolver lookups for podcasts whose audio + manifest live on the
     * same CDN.
     */
    val httpClient: OkHttpClient = StartupTimings.phase("download_http_init") {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * DataSource.Factory used by the ExoPlayer media source. Auto-routes
     * by URI scheme: `file://` → [androidx.media3.datasource.FileDataSource],
     * `http(s)://` → [OkHttpDataSource]. The player ends up holding a
     * [androidx.media3.datasource.FileDataSource] when we point a MediaItem
     * at a downloaded local file, which avoids HTTP entirely for offline
     * playback.
     *
     * YouTube episodes (`lofipod-yt://video/<id>`, v0.11.8) are resolved to
     * a fresh googlevideo URL by the outermost layer
     * ([YtResolvingDataSourceFactory]) before [DefaultDataSource] routes
     * them as https; googlevideo hosts are then read in bounded Range
     * chunks ([ChunkingHttpDataSource]); every other host is untouched.
     *
     * **User-Agent as a default request property, not `setUserAgent`.**
     * OkHttpDataSource applies default properties, then DataSpec headers
     * (`header()`, replacing), and only then `addHeader(User-Agent)` for a
     * factory UA — so `setUserAgent` would send a SECOND User-Agent next
     * to the client-matched one a YouTube DataSpec carries. As a default
     * property under the exact key "User-Agent", a per-DataSpec UA
     * replaces it and podcast hosts still get `LofiPod/<version>`.
     */
    val dataSourceFactory: DataSource.Factory by lazy {
        val httpFactory = OkHttpDataSource.Factory(httpClient)
            .setDefaultRequestProperties(mapOf("User-Agent" to AppVersion.userAgent(context)))
        val routed = DefaultDataSource.Factory(context, ChunkingHttpDataSource.Factory(httpFactory))
        YtResolvingDataSourceFactory(routed, ytResolver)
    }
}
