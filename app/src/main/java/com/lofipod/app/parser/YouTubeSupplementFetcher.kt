package com.lofipod.app.parser

import com.lofipod.app.data.model.Episode
import com.lofipod.app.youtube.YtUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlin.math.abs

/**
 * The live half of a [YouTubeSupplement]: the conditional Atom GET, the
 * composite fetcher state it persists in, and the rules for merging live
 * entries into a feed that already holds the church's archive and the
 * bundled backlog. [com.lofipod.app.data.PodcastRepository] does the
 * commits; everything here except [fetchLive] is pure and JVM-tested.
 *
 * Ownership of a YouTube guid, decided per refresh:
 *  - Backlog ids belong to the backlog commit (historical, curated —
 *    already deduplicated against the archive at build time). A live
 *    entry for a backlog id is ignored, so the two never fight over one
 *    episode's title or description (which would re-tag it every refresh).
 *  - Every other `yt:` episode is "live": added from the feed, kept in
 *    history after it scrolls off the feed's 15-item window, and dropped
 *    again the moment the archive gains the same sermon as an MP3
 *    ([duplicatesOfArchive]) — the archive copy always wins.
 */
object YouTubeSupplementFetcher {

    // ---- Composite fetcher state ------------------------------------------

    /**
     * Conditional-GET state of the live feed: which candidate URL answered
     * last ([feedUrl]) and that response's validators. Validators are only
     * ever sent back to the URL that issued them.
     */
    data class FeedState(
        val feedUrl: String? = null,
        val etag: String? = null,
        val lastModified: String? = null,
    ) {
        val isEmpty: Boolean get() = feedUrl == null && etag == null && lastModified == null
    }

    private const val KEY_FEED = "ytFeed"
    private const val KEY_ETAG = "ytEtag"
    private const val KEY_LAST_MODIFIED = "ytLastModified"

    /**
     * One `fetcherState` string for a Squarespace source with a YouTube
     * supplement: the walk's own JSON object with the YouTube keys added
     * at the top level. Backward compatible both ways —
     * [SquarespaceBlogFetcher.WalkState.decode] reads only its own keys
     * (`optBoolean` / `has`), so a legacy string decodes as "no YouTube
     * state yet" and this string still decodes as the same walk state in
     * a build that predates the supplement. An empty [yt] encodes exactly
     * as the walk alone.
     */
    fun encodeState(walk: SquarespaceBlogFetcher.WalkState, yt: FeedState): String {
        val base = walk.encode()
        if (yt.isEmpty) return base
        return JSONObject(base).apply {
            yt.feedUrl?.let { put(KEY_FEED, it) }
            yt.etag?.let { put(KEY_ETAG, it) }
            yt.lastModified?.let { put(KEY_LAST_MODIFIED, it) }
        }.toString()
    }

    /** The YouTube half of a composite (or legacy, or absent) state string. */
    fun decodeState(s: String?): FeedState {
        if (s.isNullOrBlank()) return FeedState()
        return try {
            val o = JSONObject(s)
            FeedState(
                feedUrl = o.str(KEY_FEED),
                etag = o.str(KEY_ETAG),
                lastModified = o.str(KEY_LAST_MODIFIED),
            )
        } catch (_: Exception) {
            FeedState()
        }
    }

    // ---- Live feed --------------------------------------------------------

    /**
     * Candidate Atom feeds, preferred first: the long-form uploads playlist
     * (no Shorts), then the whole channel. The playlist feed is the one
     * not yet verified live for Agape; if it answers 404 or lists nothing,
     * [fetchLive] falls through to the channel feed and remembers that.
     */
    fun feedUrls(s: YouTubeSupplement): List<String> = listOfNotNull(
        s.feedPlaylistId?.let { "$ATOM_BASE?playlist_id=$it" },
        "$ATOM_BASE?channel_id=${s.channelId}",
    ).distinct()

    private const val ATOM_BASE = "https://www.youtube.com/feeds/videos.xml"

    sealed class LiveResult {
        /** 304 from the remembered feed: nothing new since last time. */
        object NotModified : LiveResult()
        class Entries(
            val feedUrl: String,
            val entries: List<YouTubeAtomParser.Entry>,
            val etag: String?,
            val lastModified: String?,
        ) : LiveResult()
    }

    /** Thrown by [fetchFeed] for a feed URL YouTube doesn't serve (404/400/410). */
    class FeedMissing(url: String, code: Int) : Exception("HTTP $code for $url")

    /**
     * Read the live feed, trying [feedUrls] in order — the remembered one
     * ([state]`.feedUrl`) first — and moving on only when a candidate is
     * missing or empty. Network and server errors propagate (the caller
     * logs them and carries on without live items). [conditional] = the
     * caller still holds the content [state]'s validators describe.
     */
    suspend fun fetchLive(
        http: OkHttpClient,
        supplement: YouTubeSupplement,
        state: FeedState,
        conditional: Boolean,
    ): LiveResult {
        val candidates = feedUrls(supplement)
        val ordered = state.feedUrl?.takeIf { it in candidates }
            ?.let { listOf(it) + (candidates - it) } ?: candidates
        var lastEmpty: LiveResult.Entries? = null
        var lastMissing: FeedMissing? = null
        for (url in ordered) {
            val validators = state.takeIf { conditional && it.feedUrl == url }
            val r = try {
                runInterruptible(Dispatchers.IO) { fetchFeed(http, url, validators) }
            } catch (e: FeedMissing) {
                lastMissing = e
                continue
            }
            when (r) {
                is LiveResult.NotModified -> return r
                is LiveResult.Entries -> if (r.entries.isNotEmpty()) return r else lastEmpty = r
            }
        }
        return lastEmpty ?: throw (lastMissing ?: IllegalStateException("No YouTube feed candidates"))
    }

    /** Blocking conditional GET + parse of one Atom feed. */
    fun fetchFeed(http: OkHttpClient, url: String, validators: FeedState?): LiveResult {
        val rb = Request.Builder().url(url)   // UA set by the client's interceptor
        validators?.etag?.let { rb.header("If-None-Match", it) }
        validators?.lastModified?.let { rb.header("If-Modified-Since", it) }
        http.newCall(rb.build()).execute().use { resp ->
            if (resp.code == 304 && validators != null) return LiveResult.NotModified
            if (resp.code == 404 || resp.code == 400 || resp.code == 410) throw FeedMissing(url, resp.code)
            if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
            val body = resp.body?.string() ?: error("Empty body for $url")
            return LiveResult.Entries(
                feedUrl = url,
                entries = YouTubeAtomParser.parse(body),
                etag = resp.header("ETag"),
                lastModified = resp.header("Last-Modified"),
            )
        }
    }

    // ---- Merge plan -------------------------------------------------------

    /** What one refresh does to a feed's live YouTube items. */
    data class LivePlan(
        /** Live episodes to merge in (new or updated), duplicates removed. */
        val add: List<Episode>,
        /** Guids to remove from the feed's history: live YouTube items the
         *  archive now carries as MP3s. */
        val drop: Set<String>,
    )

    /**
     * Plan the live merge.
     *
     * @param current the feed as published right now (archive + backlog +
     *   live items kept from earlier refreshes).
     * @param live this refresh's mapped feed entries (empty after a 304 or
     *   a failed fetch — pruning still runs, the archive may have changed).
     * @param backlogIds video ids the bundled backlog owns.
     * @param nowMs entries published after this are premieres / scheduled
     *   streams that can't be played yet; skipped until they're out.
     */
    fun planLive(
        current: List<Episode>,
        live: List<Episode>,
        backlogIds: Set<String>,
        nowMs: Long,
    ): LivePlan {
        fun isLive(ep: Episode): Boolean {
            val id = YtUri.videoIdOf(ep.audioUrl) ?: return false
            return id !in backlogIds
        }
        val fresh = live.filter { isLive(it) && (it.pubDateMillis ?: Long.MIN_VALUE) <= nowMs }
            .distinctBy { it.guid }
        val archive = current.filter { !YtUri.isYouTube(it.audioUrl) }
        val kept = current.filter { isLive(it) }
        val drop = duplicatesOfArchive(kept + fresh, archive)
        return LivePlan(add = fresh.filter { it.guid !in drop }, drop = drop)
    }

    /** Longest gap between a YouTube upload and the archive's service
     *  date that still counts as the same sermon. */
    private const val SAME_SERMON_WINDOW_MS = 21L * 24 * 60 * 60 * 1000

    /** Larger length differences mean different recordings (a full
     *  service vs the sermon) or different sermons. */
    private const val SAME_SERMON_MAX_LENGTH_DIFF_S = 180L

    /**
     * Guids of [candidates] (YouTube episodes) that duplicate an [archive]
     * episode. Deliberately strict — dropping a sermon the archive doesn't
     * have is worse than showing one twice:
     *  - titles match after normalization (case, punctuation, a leading
     *    "Series:" on either side): equal, or one contains the other as
     *    whole words — containment only when the shorter title has at
     *    least three words, so "Introduction" never swallows anything;
     *  - the "Part N" numbers agree (missing = part 1);
     *  - both dates are known and within [SAME_SERMON_WINDOW_MS] — a title
     *    match alone is not enough, sermon titles repeat across years;
     *  - lengths, when both are known, within [SAME_SERMON_MAX_LENGTH_DIFF_S].
     */
    fun duplicatesOfArchive(candidates: List<Episode>, archive: List<Episode>): Set<String> {
        if (candidates.isEmpty() || archive.isEmpty()) return emptySet()
        class Dated(val key: TitleKey, val dateMs: Long, val durationSeconds: Long?)
        val dated = archive.mapNotNull { a ->
            a.pubDateMillis?.let { Dated(TitleKey.of(a.title), it, a.durationSeconds) }
        }
        val out = HashSet<String>()
        for (c in candidates) {
            val date = c.pubDateMillis ?: continue
            val key = TitleKey.of(c.title)
            val hit = dated.any { a ->
                abs(a.dateMs - date) <= SAME_SERMON_WINDOW_MS &&
                    lengthsAgree(c.durationSeconds, a.durationSeconds) &&
                    key.part == a.key.part &&
                    key.matches(a.key)
            }
            if (hit) out += c.guid
        }
        return out
    }

    private fun lengthsAgree(a: Long?, b: Long?): Boolean =
        a == null || b == null || abs(a - b) <= SAME_SERMON_MAX_LENGTH_DIFF_S

    /** A title reduced for matching: the whole title and, when it has a
     *  "Series:" prefix, the part after it — both normalized. */
    internal class TitleKey private constructor(val forms: List<String>, val part: Int) {
        fun matches(other: TitleKey): Boolean = forms.any { a ->
            other.forms.any { b -> a == b || containsWords(a, b) || containsWords(b, a) }
        }

        companion object {
            private val PART = Regex("\\bpart\\s+(\\d+|one|two|three|four|i{1,3}|iv)\\b")
            /** ASCII and typographic apostrophes, plus the backtick. */
            private val APOSTROPHES = Regex("['\\u2018\\u2019`]")
            private val NON_WORD = Regex("[^\\p{L}\\p{Nd}]+")

            fun of(title: String): TitleKey {
                val whole = normalize(title)
                val afterColon = title.substringAfter(':', "").let(::normalize)
                val forms = listOf(whole, afterColon).filter { it.isNotEmpty() }.distinct()
                return TitleKey(forms, partOf(whole))
            }

            private fun partOf(normalized: String): Int {
                val m = PART.find(normalized) ?: return 1
                return when (val p = m.groupValues[1]) {
                    "one", "i" -> 1
                    "two", "ii" -> 2
                    "three", "iii" -> 3
                    "four", "iv" -> 4
                    else -> p.toIntOrNull() ?: 1
                }
            }

            /** Lowercase; apostrophes vanish ("David's" = "Davids"); any
             *  other non-alphanumeric run is one space. */
            internal fun normalize(s: String): String =
                s.lowercase().replace(APOSTROPHES, "").replace(NON_WORD, " ").trim()

            /** [long] contains [short] as whole words, and [short] is
             *  specific enough (3+ words) for that to mean anything. */
            private fun containsWords(long: String, short: String): Boolean =
                short.length < long.length &&
                    short.split(' ').size >= 3 &&
                    " $long ".contains(" $short ")
        }
    }

    private fun JSONObject.str(key: String): String? =
        if (has(key) && !isNull(key)) optString(key, "").ifEmpty { null } else null
}
