package com.lofipod.app.youtube

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

/**
 * Player-side DataSource factory for YouTube episodes: wraps [upstream] in
 * a [ResolvingDataSource] whose resolver is created PER DataSource
 * instance.
 *
 * Why not `ResolvingDataSource.Factory(upstream, resolver)`: that shares one
 * Resolver across every DataSource, and `resolveReportedUri` receives the
 * upstream's `getUri()` — for OkHttp the final googlevideo URL after
 * redirects. A shared resolver can't map that back to the episode, and a
 * URL-to-id table breaks on redirects. A per-instance resolver simply
 * remembers the `lofipod-yt://video/<id>` URI it resolved and reports that,
 * so load events, the Loader's last-opened URI and every log line carry the
 * episode identity, never the IP-signed stream URL.
 *
 * Non-YouTube DataSpecs (http(s) podcasts, file://, content://) pass
 * through untouched.
 *
 * The outermost layer ([DeliveryReportingDataSource]) tells the resolver
 * when googlevideo actually delivered bytes after a YouTube open — the
 * player's half of the signal that clears stream-level refusal evidence in
 * [YouTubeHealth].
 */
class YtResolvingDataSourceFactory(
    private val upstream: DataSource.Factory,
    private val resolver: () -> YtAudioResolver,
) : DataSource.Factory {
    override fun createDataSource(): DataSource =
        DeliveryReportingDataSource(
            ResolvingDataSource(upstream.createDataSource(), PerSourceResolver(resolver)),
            resolver,
        )
}

/**
 * Reports [YtAudioResolver.reportDelivered] once per YouTube open, on the
 * first read that returns bytes: proof that googlevideo accepted this
 * client's URL (a refused URL fails `open()` with a 403 and never gets
 * here). Once per open rather than per chunk is enough — every 403 retry
 * re-opens, so each recovery reports again.
 *
 * Cost for everything else: a scheme comparison per `open()` and a null
 * check per `read()`. Confined to the Loader thread that owns the source,
 * like any DataSource; the resolver/health side is thread-safe.
 */
private class DeliveryReportingDataSource(
    private val inner: DataSource,
    private val resolver: () -> YtAudioResolver,
) : DataSource {

    /** Video id of the current YouTube open until its first byte; else null. */
    private var pendingVideoId: String? = null

    override fun addTransferListener(transferListener: TransferListener) {
        inner.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        pendingVideoId = null
        val length = inner.open(dataSpec)
        if (YtUri.SCHEME.equals(dataSpec.uri.scheme, ignoreCase = true)) {
            pendingVideoId = YtUri.videoIdOf(dataSpec.uri.toString())
        }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = inner.read(buffer, offset, length)
        if (n > 0) {
            val id = pendingVideoId
            if (id != null) {
                pendingVideoId = null
                // Bookkeeping only: never let it fail a read.
                runCatching { resolver().reportDelivered(id) }
            }
        }
        return n
    }

    override fun getUri(): Uri? = inner.uri

    override fun getResponseHeaders(): Map<String, List<String>> = inner.responseHeaders

    override fun close() {
        pendingVideoId = null
        inner.close()
    }
}

private class PerSourceResolver(
    private val shared: () -> YtAudioResolver,
) : ResolvingDataSource.Resolver {

    /** The lofipod-yt URI of the current open, null for other schemes. */
    @Volatile private var episodeUri: Uri? = null

    override fun resolveDataSpec(dataSpec: DataSpec): DataSpec {
        if (!YtUri.SCHEME.equals(dataSpec.uri.scheme, ignoreCase = true)) {
            episodeUri = null
            return dataSpec
        }
        val videoId = YtUri.videoIdOf(dataSpec.uri.toString())
            ?: throw YtError.Unavailable("malformed YouTube episode URI")
        episodeUri = dataSpec.uri
        val audio = shared().resolveBlocking(videoId)
        return dataSpec.buildUpon()
            .setUri(Uri.parse(audio.url))
            // The chunker falls back to this when a response carries no
            // Content-Range total.
            .setCustomData(audio)
            .build()
            // Exactly "User-Agent": OkHttpDataSource merges default, source
            // and DataSpec headers in a case-sensitive map, so this key
            // replaces the app-wide default instead of riding beside it.
            .withAdditionalHeaders(mapOf(USER_AGENT to audio.userAgent))
    }

    override fun resolveReportedUri(uri: Uri): Uri = episodeUri ?: uri

    companion object {
        const val USER_AGENT = "User-Agent"
    }
}

/**
 * Splits one logical read from a googlevideo host into consecutive Range
 * requests of at most [chunkSize] bytes (see [ChunkMath] for why). Every
 * other host is passed straight through: some podcast hosts ignore Range,
 * and chunking them would turn one download into a broken one.
 *
 * Contract kept for the caller (ProgressiveMediaPeriod):
 *   - honours the DataSpec's position and length;
 *   - `open()` returns the TOTAL remaining length (from the first
 *     response's Content-Range, else the resolved `clen`), not the first
 *     chunk's — otherwise playback would "end" after 4 MiB;
 *   - interrupt-safe: chunk opens go through OkHttpDataSource's
 *     interruptible call, and nothing here swallows InterruptedIOException;
 *   - transfer listeners are forwarded, so the bandwidth meter sees each
 *     chunk as an ordinary transfer.
 */
class ChunkingHttpDataSource(
    private val upstream: DataSource,
    private val chunkSize: Long = ChunkMath.PLAYBACK_CHUNK_BYTES,
) : DataSource {

    class Factory(
        private val upstream: DataSource.Factory,
        private val chunkSize: Long = ChunkMath.PLAYBACK_CHUNK_BYTES,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkingHttpDataSource(upstream.createDataSource(), chunkSize)
    }

    private var chunked = false
    private var spec: DataSpec? = null
    /** Absolute offset of the next byte to hand out. */
    private var position = 0L
    /** Absolute end (exclusive), [ChunkMath.UNKNOWN] when not known. */
    private var endExclusive = ChunkMath.UNKNOWN
    private var chunkRequested = 0L
    private var chunkRead = 0L
    private var upstreamOpen = false
    /** URI of the open chunked read. Reported while the upstream sits
     *  closed between chunks (or after a zero-length open at end of file):
     *  StatsDataSource asserts a non-null URI right after every open. */
    private var openUri: Uri? = null

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        if (!ChunkMath.isGooglevideoHost(dataSpec.uri.host)) {
            chunked = false
            upstreamOpen = true
            return upstream.open(dataSpec)
        }
        chunked = true
        spec = dataSpec
        openUri = dataSpec.uri
        position = dataSpec.position
        val bounded = dataSpec.length != C.LENGTH_UNSET.toLong()
        endExclusive = if (bounded) dataSpec.position + dataSpec.length else ChunkMath.UNKNOWN
        val opened = openChunk()
        if (opened == 0L) {
            // Asked to start exactly at end of file (OkHttpDataSource maps
            // that 416 to a zero-length open), or a zero-length request.
            endExclusive = position
            return if (bounded) dataSpec.length else 0L
        }
        // The file's real size, from the first response, else the resolved
        // clen. Caps a bounded request that overshoots the file, so the
        // chunk loop never asks for a range past the end.
        val total = totalFromHeaders()
            ?: (dataSpec.customData as? ResolvedAudio)?.contentLength?.takeIf { it > 0 }
        if (total != null) {
            endExclusive = if (endExclusive == ChunkMath.UNKNOWN) total else minOf(endExclusive, total)
        }
        return when {
            // DataSource contract: a bounded open reports the request's length.
            bounded -> dataSpec.length
            endExclusive != ChunkMath.UNKNOWN -> (endExclusive - dataSpec.position).coerceAtLeast(0L)
            else -> C.LENGTH_UNSET.toLong()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!chunked) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        while (true) {
            if (endExclusive != ChunkMath.UNKNOWN && position >= endExclusive) return C.RESULT_END_OF_INPUT
            if (!upstreamOpen) {
                if (openChunk() == 0L) return C.RESULT_END_OF_INPUT
            }
            val n = upstream.read(buffer, offset, length)
            if (n != C.RESULT_END_OF_INPUT) {
                position += n
                chunkRead += n
                return n
            }
            // This chunk is drained.
            val wasShort = chunkRead < chunkRequested
            val wasEmpty = chunkRead == 0L
            closeUpstream()
            if (endExclusive == ChunkMath.UNKNOWN && wasShort) {
                // A short final chunk is how an unknown-length file ends.
                return C.RESULT_END_OF_INPUT
            }
            if (wasEmpty) {
                throw IOException("googlevideo returned an empty range at $position")
            }
            // Known end not reached (or a full chunk of an unknown-length
            // stream): the loop opens the next chunk.
        }
    }

    /** Opens [position]..+chunk on the upstream; returns the bytes the
     *  upstream promised (0 = at end of file). */
    private fun openChunk(): Long {
        val base = spec ?: throw IOException("chunk open without a DataSpec")
        val len = ChunkMath.chunkLength(position, endExclusive, chunkSize)
        if (len <= 0L) return 0L
        val chunkSpec = base.buildUpon().setPosition(position).setLength(len).build()
        val promised = try {
            upstreamOpen = true
            upstream.open(chunkSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            closeUpstream()
            // Past the end of a file whose length we never learned.
            if (e.responseCode == 416 && endExclusive == ChunkMath.UNKNOWN) return 0L
            throw e
        }
        chunkRequested = len
        chunkRead = 0L
        if (promised == 0L) {
            closeUpstream()
            return 0L
        }
        return promised
    }

    private fun totalFromHeaders(): Long? {
        val headers = upstream.responseHeaders
        fun header(name: String): String? =
            headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
        ChunkMath.parseContentRange(header("Content-Range"))?.total?.takeIf { it > 0 }?.let { return it }
        // A 200 (Range ignored) carries the whole file's Content-Length.
        val code = (upstream as? HttpDataSource)?.responseCode ?: -1
        if (code == 200) return header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
        return null
    }

    private fun closeUpstream() {
        if (upstreamOpen) {
            upstreamOpen = false
            upstream.close()
        }
    }

    override fun getUri(): Uri? = upstream.uri ?: if (chunked) openUri else null

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        try {
            closeUpstream()
        } finally {
            chunked = false
            spec = null
            openUri = null
            endExclusive = ChunkMath.UNKNOWN
            chunkRequested = 0L
            chunkRead = 0L
        }
    }
}

/**
 * Load-error policy for the player. For YouTube items (identified from the
 * load's ORIGINAL DataSpec, which keeps `lofipod-yt://video/<id>` — never
 * from the googlevideo URL inside the HTTP exception):
 *   - googlevideo 403/410: the URL went stale (expiry, IP change, or the
 *     "403 after some time" enforcement). Drop it and retry soon, up to
 *     [MAX_REFRESH_RETRIES] times; the retry's `open()` resolves afresh.
 *   - a [YtError]: only the transient kinds ([YtError.Network],
 *     [YtError.ServerError]) get the default retry ladder; every other
 *     kind is terminal — retrying an age gate or a removed video would
 *     just repeat the same Innertube POST four times.
 *   - googlevideo 429: recorded as a stream-level rate limit (holds
 *     automatic downloads off); the retry itself is left to the default.
 * Everything else, and every non-YouTube item, defers to Media3's default.
 */
class YtLoadErrorHandlingPolicy(
    private val resolver: () -> YtAudioResolver,
    private val health: () -> YouTubeHealth,
    private val delegate: LoadErrorHandlingPolicy = DefaultLoadErrorHandlingPolicy(),
) : LoadErrorHandlingPolicy {

    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo,
    ): LoadErrorHandlingPolicy.FallbackSelection? =
        delegate.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)

    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val videoId = YtUri.videoIdOf(loadErrorInfo.loadEventInfo.dataSpec.uri.toString())
            ?: return delegate.getRetryDelayMsFor(loadErrorInfo)
        val e = loadErrorInfo.exception
        return when {
            e is YtError ->
                if (e.isTerminal) C.TIME_UNSET else delegate.getRetryDelayMsFor(loadErrorInfo)
            e is HttpDataSource.InvalidResponseCodeException && (e.responseCode == 403 || e.responseCode == 410) -> {
                // Compared against the cache entry, never logged.
                resolver().invalidate(videoId, failedUrl = e.dataSpec.uri.toString())
                health().recordReresolve(videoId, "play", e.responseCode, loadErrorInfo.errorCount)
                if (loadErrorInfo.errorCount <= MAX_REFRESH_RETRIES) {
                    REFRESH_RETRY_DELAY_MS
                } else {
                    health().recordStreamRefused(videoId, "play", e.responseCode)
                    C.TIME_UNSET
                }
            }
            e is HttpDataSource.InvalidResponseCodeException && e.responseCode == 429 -> {
                health().recordStreamRateLimited(videoId, "play")
                delegate.getRetryDelayMsFor(loadErrorInfo)
            }
            else -> delegate.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    override fun onLoadTaskConcluded(loadTaskId: Long) = delegate.onLoadTaskConcluded(loadTaskId)

    override fun getMinimumLoadableRetryCount(dataType: Int): Int =
        delegate.getMinimumLoadableRetryCount(dataType)

    companion object {
        const val MAX_REFRESH_RETRIES = 3
        const val REFRESH_RETRY_DELAY_MS = 750L
    }
}
