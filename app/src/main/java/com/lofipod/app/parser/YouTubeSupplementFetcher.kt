package com.lofipod.app.parser

import com.lofipod.app.data.model.Episode
import com.lofipod.app.youtube.YtUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * The live half of a [YouTubeSupplement]: the conditional Atom GETs, the
 * composite fetcher state they persist in, and the rules for merging live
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
 *    ([duplicatesOfArchive]) — the archive copy always wins — or when it
 *    is a stream whose edited long-form upload is listed
 *    ([duplicatesAmongLive]) — the long-form copy wins.
 */
object YouTubeSupplementFetcher {

    // ---- Composite fetcher state ------------------------------------------

    /**
     * What one candidate feed's last usable answer left behind: its
     * validators (only ever sent back to the URL that issued them) and
     * [entriesHash] of its listing. Saved only for a 200 that listed
     * something and held nothing back as future-dated ([nextState]), so a
     * 304 always means "the same non-empty listing we already merged".
     */
    data class Remembered(
        val etag: String? = null,
        val lastModified: String? = null,
        val entriesHash: String? = null,
    ) {
        val hasValidators: Boolean get() = etag != null || lastModified != null
    }

    /** Conditional-GET state of the live feeds, keyed by feed URL. */
    data class FeedState(val feeds: Map<String, Remembered> = emptyMap()) {
        val isEmpty: Boolean get() = feeds.isEmpty()
    }

    private const val KEY_FEEDS = "ytFeeds"

    /**
     * One `fetcherState` string for a Squarespace source with a YouTube
     * supplement: the walk's own JSON object with a top-level `ytFeeds`
     * array added (one object per feed URL, sorted by URL, so the same
     * state always encodes to the same string and an unchanged refresh
     * compares equal). Backward compatible both ways —
     * [SquarespaceBlogFetcher.WalkState.decode] reads only its own keys
     * (`optBoolean` / `has`), so a legacy string decodes as "no YouTube
     * state yet" and this string still decodes as the same walk state in
     * a build that predates the supplement. An empty [yt] encodes exactly
     * as the walk alone.
     */
    fun encodeState(walk: SquarespaceBlogFetcher.WalkState, yt: FeedState): String {
        val base = walk.encode()
        if (yt.isEmpty) return base
        val feeds = JSONArray()
        for ((url, r) in yt.feeds.toSortedMap()) {
            feeds.put(JSONObject().apply {
                put("url", url)
                r.etag?.let { put("etag", it) }
                r.lastModified?.let { put("lastModified", it) }
                r.entriesHash?.let { put("hash", it) }
            })
        }
        return JSONObject(base).apply { put(KEY_FEEDS, feeds) }.toString()
    }

    /**
     * The YouTube half of a composite (or legacy, or absent) state string.
     *
     * The first v0.11.8-dev builds stored one feed as top-level `ytFeed` /
     * `ytEtag` / `ytLastModified`. Those keys are deliberately not read:
     * that code saved validators without the checks [nextState] makes (it
     * kept them for empty listings and for listings with a held-back
     * premiere), so they can't be trusted to mean "nothing new". Such a
     * string decodes as no YouTube state — one plain GET per feed, once —
     * and the walk half is untouched; the next YouTube commit drops the
     * old keys.
     */
    fun decodeState(s: String?): FeedState {
        if (s.isNullOrBlank()) return FeedState()
        return try {
            val arr = JSONObject(s).optJSONArray(KEY_FEEDS) ?: return FeedState()
            val feeds = LinkedHashMap<String, Remembered>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.str("url") ?: continue
                feeds[url] = Remembered(
                    etag = o.str("etag"),
                    lastModified = o.str("lastModified"),
                    entriesHash = o.str("hash"),
                )
            }
            FeedState(feeds)
        } catch (_: Exception) {
            FeedState()
        }
    }

    // ---- Live feed --------------------------------------------------------

    /**
     * The playlist feeds read on every refresh, preferred first, merged by
     * video id ([LiveResult.entries]):
     *  - [YouTubeSupplement.feedPlaylistId] — for Agape the long-form
     *    uploads playlist (`UULF…`, the Videos tab): no Shorts, but no
     *    livestream VODs either. This is the "primary" playlist: whether
     *    the channel feed is read depends on its answer alone;
     *  - when that is a `UULF…` playlist, its live sibling `UULV…` (the
     *    Live tab: livestreams), derived from the channel id. A church
     *    that streams its services posts its sermons there, and 21 of
     *    Agape's uploads are streams.
     * Two small conditional GETs (in parallel) per refresh, nothing else
     * while the primary one lists something (or answers 304, or fails).
     *
     * Accepted on purpose (re-review R1.0): `UULV` lists a stream from the
     * moment it goes live, so a stream that is live now or still being
     * processed — and a scheduled one, if YouTube dates its entry in the
     * past rather than at its start (unverified; [planLive] holds back only
     * a future `<published>`) — is merged like any upload. Playing it
     * resolves to [com.lofipod.app.youtube.YtError.NotReady] ("YouTube
     * hasn't finished preparing this sermon yet") until YouTube has the
     * VOD, which keeps the stream's video id, so the same item becomes
     * playable with no further action. A grace window would delay every
     * streamed sermon by its length, and would need the [nextState]
     * hold-back rule to survive 304s, for a phase NotReady already
     * handles. What the window would also have prevented — a stream and
     * the edited sermon cut from it both listed — [duplicatesAmongLive]
     * handles: the long-form copy wins.
     */
    fun playlistFeedUrls(s: YouTubeSupplement): List<String> {
        val primary = s.feedPlaylistId ?: return emptyList()
        val live = livePlaylistId(s)
        return listOfNotNull(primary, live).distinct().map { "$ATOM_BASE?playlist_id=$it" }
    }

    /** `UULV<channel id without UC>` when the configured playlist is the
     *  channel's `UULF…` one; null otherwise (a hand-picked playlist). */
    internal fun livePlaylistId(s: YouTubeSupplement): String? {
        if (s.feedPlaylistId?.startsWith(LONG_FORM_PREFIX) != true) return null
        if (!s.channelId.startsWith("UC") || s.channelId.length <= 2) return null
        return LIVE_PREFIX + s.channelId.substring(2)
    }

    /**
     * The whole-channel feed: the fallback, read only when the primary
     * playlist ([playlistFeedUrls]' first) is missing (404/400/410) or
     * empty, whatever the live playlist says — for Agape `UULV` lists its
     * 2020 service streams indefinitely, so "any playlist lists something"
     * would never let the fallback run. A primary that fails with a
     * network or server error doesn't trigger it (transient, and logged
     * as a failure). On the next refresh the playlists are asked first
     * again, so one transient miss never sticks. It lists Shorts, which
     * [YouTubeAtomParser] drops.
     */
    fun channelFeedUrl(s: YouTubeSupplement): String = "$ATOM_BASE?channel_id=${s.channelId}"

    /** Every candidate feed, preferred first. */
    fun feedUrls(s: YouTubeSupplement): List<String> =
        (playlistFeedUrls(s) + channelFeedUrl(s)).distinct()

    private const val ATOM_BASE = "https://www.youtube.com/feeds/videos.xml"
    private const val LONG_FORM_PREFIX = "UULF"
    private const val LIVE_PREFIX = "UULV"

    /** One candidate feed's answer this refresh. */
    sealed class Answer {
        /** 304 to the validators this URL issued: same listing as last time. */
        object NotModified : Answer()
        /** 200: the listing (Shorts already dropped) — possibly empty. */
        class Listing(
            val entries: List<YouTubeAtomParser.Entry>,
            val etag: String?,
            val lastModified: String?,
        ) : Answer()
        /** 404/400/410: YouTube doesn't serve this feed. */
        class Missing(val code: Int) : Answer()
        /** Network or server error: nothing learned about this feed. */
        class Failed(val error: Exception) : Answer()
    }

    class FeedRead(val url: String, val answer: Answer) {
        /** The feed exists and lists something (a 304 implies it: validators
         *  are only kept for non-empty listings). */
        val isAlive: Boolean
            get() = answer is Answer.NotModified ||
                (answer is Answer.Listing && answer.entries.isNotEmpty())

        /** YouTube answered, and there is nothing here: missing, or an empty
         *  listing. Not a failure — that says nothing about the feed. */
        val isGap: Boolean
            get() = answer is Answer.Missing ||
                (answer is Answer.Listing && answer.entries.isEmpty())
    }

    /** Every feed read this refresh, in preference order. */
    class LiveResult(val reads: List<FeedRead>) {
        /** All listed entries, merged by video id (the preferred feed's copy wins).
         *  Empty when every feed answered 304. */
        val entries: List<YouTubeAtomParser.Entry> =
            reads.flatMap { (it.answer as? Answer.Listing)?.entries.orEmpty() }.distinctBy { it.videoId }

        /** Feeds that failed while another answered — worth a log line, not fatal. */
        val failures: List<FeedRead> get() = reads.filter { it.answer is Answer.Failed }
    }

    /** Thrown by [fetchLive] when YouTube serves none of the candidates (404/400/410). */
    class FeedMissing(url: String, code: Int) : Exception("HTTP $code for $url")

    /**
     * Read the live feeds: the playlist feeds ([playlistFeedUrls]) in
     * parallel, then — when the primary one (the configured playlist) is
     * missing or empty, whatever the others say — the channel feed, every
     * answer merged by video id ([LiveResult.entries]). The order is
     * fixed: [state] only decides which saved validators go to which URL,
     * never which feed is asked.
     *
     * A feed that fails with a network or server error while another one
     * is alive is reported in [LiveResult.failures]. A failing primary
     * never brings in the channel (a transient error proves nothing about
     * the playlist): with no other playlist alive, its error propagates
     * (the caller logs it and carries on without live items). So does the
     * channel's error when no playlist is alive, and [FeedMissing] when
     * YouTube serves none of the candidates. [conditional] = the caller
     * still holds the content [state]'s validators describe.
     */
    suspend fun fetchLive(
        http: OkHttpClient,
        supplement: YouTubeSupplement,
        state: FeedState,
        conditional: Boolean,
    ): LiveResult = coroutineScope {
        suspend fun read(url: String): FeedRead {
            val v = state.feeds[url]?.takeIf { conditional && it.hasValidators }
            val answer = try {
                runInterruptible(Dispatchers.IO) { fetchFeed(http, url, v) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Answer.Failed(e)
            }
            return FeedRead(url, answer)
        }
        val playlists = playlistFeedUrls(supplement).map { async { read(it) } }.awaitAll()
        ensureActive()
        val primary = playlists.firstOrNull()
        if (primary != null && !primary.isGap) {
            // Listed something, 304, or failed: no fallback either way.
            if (playlists.any { it.isAlive }) return@coroutineScope LiveResult(playlists)
            throw (primary.answer as Answer.Failed).error
        }
        val channel = read(channelFeedUrl(supplement))
        when (val a = channel.answer) {
            is Answer.Failed -> if (playlists.none { it.isAlive }) throw a.error
            is Answer.Missing -> if (playlists.all { it.answer is Answer.Missing }) {
                throw FeedMissing(channel.url, a.code)
            }
            else -> Unit
        }
        LiveResult(playlists + channel)
    }

    /**
     * Video ids the primary playlist ([playlistFeedUrls]' first) listed
     * this refresh — for Agape the long-form uploads — or empty when it
     * answered 304, failed, was missing or empty: nothing is known then,
     * and [duplicatesAmongLive] decides nothing from it.
     */
    fun longFormIds(s: YouTubeSupplement, result: LiveResult): Set<String> {
        val url = playlistFeedUrls(s).firstOrNull() ?: return emptySet()
        val a = result.reads.firstOrNull { it.url == url }?.answer as? Answer.Listing ?: return emptySet()
        return a.entries.mapTo(LinkedHashSet()) { it.videoId }
    }

    /**
     * The primary playlist's answer this refresh, reduced to what the
     * diagnostics log needs. [gap] says why it gave nothing ("HTTP 404",
     * "an empty listing") — the channel feed stood in — and is null when
     * it listed something or answered 304.
     */
    class PrimaryCheck(val url: String, val gap: String?)

    /** Null when there is no primary playlist, or it failed (logged as a
     *  failure already) or wasn't read: nothing learned about it. */
    fun primaryCheck(s: YouTubeSupplement, result: LiveResult): PrimaryCheck? {
        val url = playlistFeedUrls(s).firstOrNull() ?: return null
        val read = result.reads.firstOrNull { it.url == url } ?: return null
        return when (val a = read.answer) {
            is Answer.Missing -> PrimaryCheck(url, "HTTP ${a.code}")
            is Answer.Listing -> PrimaryCheck(url, if (a.entries.isEmpty()) "an empty listing" else null)
            is Answer.NotModified -> PrimaryCheck(url, null)
            is Answer.Failed -> null
        }
    }

    /**
     * Once-per-lapse gate for the "primary playlist gave nothing" log entry.
     * [nextState] keeps nothing for a missing or empty feed, so the saved
     * state can't tell "was missing last time" from "never read"; this
     * in-memory gate makes one entry when a primary goes missing or empty
     * and another only after it has listed something in between — a
     * lasting loss shows once per process (per cold launch), never once
     * per refresh. Thread-safe.
     */
    class PrimaryLapses {
        private val open: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** True when [check] opens a lapse: the caller logs it. */
        fun opens(check: PrimaryCheck): Boolean =
            if (check.gap == null) {
                open.remove(check.url)
                false
            } else {
                open.add(check.url)
            }
    }

    /** Blocking conditional GET + parse of one Atom feed. Missing feeds are
     *  an [Answer]; network and server errors throw. */
    fun fetchFeed(http: OkHttpClient, url: String, validators: Remembered?): Answer {
        val sendsValidators = validators?.hasValidators == true
        val rb = Request.Builder().url(url)   // UA set by the client's interceptor
        if (sendsValidators) {
            validators?.etag?.let { rb.header("If-None-Match", it) }
            validators?.lastModified?.let { rb.header("If-Modified-Since", it) }
        }
        http.newCall(rb.build()).execute().use { resp ->
            if (resp.code == 304 && sendsValidators) return Answer.NotModified
            if (resp.code == 404 || resp.code == 400 || resp.code == 410) return Answer.Missing(resp.code)
            if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
            val body = resp.body?.string() ?: error("Empty body for $url")
            return Answer.Listing(
                entries = YouTubeAtomParser.parse(body),
                etag = resp.header("ETag"),
                lastModified = resp.header("Last-Modified"),
            )
        }
    }

    /**
     * The feed state after [result], and whether it needs a disk write.
     * Per feed that was read:
     *  - 304, or a failure: unchanged;
     *  - a listing with an entry published after [nowMs] (a premiere, or a
     *    device clock running behind — [planLive] holds it back): nothing
     *    saved, so the next refresh fetches the whole feed and sees it
     *    again instead of getting a 304;
     *  - an empty listing, or missing: nothing saved;
     *  - any other listing: its validators and [entriesHash].
     * Feeds not read this time keep their state; URLs that are no longer
     * [candidates] are dropped.
     *
     * [StateUpdate.persist] is false when the only change is new validators
     * for a listing whose hash is unchanged (YouTube re-stamping a feed
     * whose view counts moved): like the same-hash path of an RSS fetch,
     * the caller keeps those in memory and skips rewriting the cache file.
     */
    fun nextState(prev: FeedState, result: LiveResult, candidates: List<String>, nowMs: Long): StateUpdate {
        val next = LinkedHashMap<String, Remembered>()
        for ((url, r) in prev.feeds) if (url in candidates) next[url] = r
        for (read in result.reads) {
            when (val a = read.answer) {
                is Answer.NotModified, is Answer.Failed -> Unit
                is Answer.Missing -> next.remove(read.url)
                is Answer.Listing ->
                    if (a.entries.isEmpty() || a.entries.any { isFuture(it, nowMs) }) next.remove(read.url)
                    else next[read.url] = Remembered(a.etag, a.lastModified, entriesHash(a.entries))
            }
        }
        val persist = (prev.feeds.keys + next.keys).any { url ->
            val old = prev.feeds[url]
            val new = next[url]
            old != new && !(old != null && new != null &&
                new.entriesHash != null && new.entriesHash == old.entriesHash)
        }
        return StateUpdate(FeedState(next), persist)
    }

    data class StateUpdate(
        val state: FeedState,
        /** False = keep [state] in memory only (see [nextState]). */
        val persist: Boolean,
    )

    private fun isFuture(e: YouTubeAtomParser.Entry, nowMs: Long): Boolean =
        (e.publishedMillis ?: Long.MIN_VALUE) > nowMs

    /**
     * SHA-256 over what the mapper reads from each entry — video id,
     * title, publish time, description — in video-id order. Not the
     * thumbnail (its host rotates between i1…i4.ytimg.com) and not the
     * view counts or `<updated>` stamps, which change all the time and
     * aren't parsed.
     */
    fun entriesHash(entries: List<YouTubeAtomParser.Entry>): String {
        val md = MessageDigest.getInstance("SHA-256")
        for (e in entries.sortedBy { it.videoId }) {
            md.update(e.videoId.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update(e.title.toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update((e.publishedMillis?.toString() ?: "").toByteArray(Charsets.UTF_8))
            md.update(0)
            md.update((e.description ?: "").toByteArray(Charsets.UTF_8))
            md.update(1)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    // ---- Merge plan -------------------------------------------------------

    /** What one refresh does to a feed's live YouTube items. */
    data class LivePlan(
        /** Live episodes to merge in (new or updated), duplicates removed. */
        val add: List<Episode>,
        /** Guids to remove from the feed's history: live YouTube items the
         *  archive now carries as MP3s, and streams whose long-form upload
         *  is listed ([duplicatesAmongLive]; only those already in the
         *  history — a newcomer that loses there is just not added). */
        val drop: Set<String>,
    )

    /**
     * Plan the live merge.
     *
     * Live and post-live stream entries (see [playlistFeedUrls]) are
     * planned like any upload: added, and playable once YouTube has
     * processed them (until then playback says NotReady). Two YouTube
     * copies of one sermon — a stream and its edited re-upload — are not
     * both listed: [duplicatesAmongLive], the long-form copy winning.
     * Backlog ids take part in neither rule.
     *
     * @param current the feed as published right now (archive + backlog +
     *   live items kept from earlier refreshes).
     * @param live this refresh's mapped feed entries (empty after a 304 or
     *   a failed fetch — pruning still runs, the archive may have changed).
     * @param backlogIds video ids the bundled backlog owns.
     * @param nowMs entries published after this are premieres / scheduled
     *   streams that can't be played yet; skipped until they're out.
     * @param curatedUntilMs publish time of the backlog's newest item, null
     *   without a backlog. Entries published at or before it (or undated)
     *   are skipped: the backlog was curated from every upload up to then,
     *   so an older entry it doesn't own was left out on purpose (Agape's
     *   piano recital and missionary update) or is a sermon the archive
     *   has as an MP3. The live playlist feed lists exactly such uploads —
     *   Agape's 2020 service streams — and a title that differs a little
     *   from the archive's ("and" for "vs") would slip past
     *   [duplicatesOfArchive]. A new upload is always newer than that.
     * @param longFormIds video ids the primary (long-form) playlist listed
     *   this refresh ([longFormIds]); empty = unknown (304, failure,
     *   fallback), and then the long-form rule of [duplicatesAmongLive]
     *   decides nothing.
     */
    fun planLive(
        current: List<Episode>,
        live: List<Episode>,
        backlogIds: Set<String>,
        nowMs: Long,
        curatedUntilMs: Long? = null,
        longFormIds: Set<String> = emptySet(),
    ): LivePlan {
        fun isLive(ep: Episode): Boolean {
            val id = YtUri.videoIdOf(ep.audioUrl) ?: return false
            return id !in backlogIds
        }
        fun isUncurated(ep: Episode): Boolean =
            curatedUntilMs == null || (ep.pubDateMillis ?: Long.MIN_VALUE) > curatedUntilMs
        val fresh = live.filter { isLive(it) && isUncurated(it) && (it.pubDateMillis ?: Long.MIN_VALUE) <= nowMs }
            .distinctBy { it.guid }
        val archive = current.filter { !YtUri.isYouTube(it.audioUrl) }
        val kept = current.filter { isLive(it) }
        val archiveDups = duplicatesOfArchive(kept + fresh, archive)
        // Fresh copies first: this refresh's title and date are the current ones.
        val survivors = (fresh + kept).distinctBy { it.guid }.filter { it.guid !in archiveDups }
        val inHistory = kept.mapTo(HashSet()) { it.guid }
        val longFormReachMs = live
            .filter { (YtUri.videoIdOf(it.audioUrl) ?: "") in longFormIds }
            .mapNotNull { it.pubDateMillis }
            .minOrNull()
        val liveDups = duplicatesAmongLive(survivors, inHistory, longFormIds, longFormReachMs)
        return LivePlan(
            add = fresh.filter { it.guid !in archiveDups && it.guid !in liveDups },
            drop = archiveDups + liveDups.filter { it in inHistory },
        )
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
        val dated = archive.mapNotNull(::dated)
        val out = HashSet<String>()
        for (c in candidates) {
            val d = dated(c) ?: continue
            if (dated.any { sameSermon(d, it) }) out += c.guid
        }
        return out
    }

    /**
     * Guids of [candidates] — live YouTube episodes (never backlog ones),
     * archive duplicates already removed, one per guid — that repeat
     * another candidate: a service stream and the edited sermon cut from
     * it, matched by the [duplicatesOfArchive] rule (title key, part,
     * dates within three weeks, lengths). A copy only ever gives way to
     * one at least as new (the edited sermon goes up after the stream it
     * was cut from), and only on evidence this refresh has:
     *  - the long-form copy wins: a copy the primary playlist lists
     *    ([longFormIds]) beats a matching one it doesn't list although its
     *    listing reaches back to that one's date ([longFormReachMs], the
     *    oldest listed) — the stream, or an upload since deleted. Two
     *    copies it lists are both kept (two uploads are two sermons), and
     *    so is a copy older than its reach (scrolled off, not missing);
     *  - a newcomer (not in [inHistory]) the primary doesn't list is not
     *    added when a matching copy that stays in the feed is at least as
     *    new. That keeps a stream dropped by the first rule out when the
     *    live playlist lists it again while the long-form one answers 304;
     *    a newer one (next week's stream under the same title) comes in.
     * Anything else is kept, both copies listed — a pre-recorded upload
     * older than its stream, two newcomers neither of them long-form —
     * because dropping a sermon is worse than showing one twice. A copy
     * dropped by the first rule can't come back past the second, so a feed
     * never flips between copies.
     */
    internal fun duplicatesAmongLive(
        candidates: List<Episode>,
        inHistory: Set<String>,
        longFormIds: Set<String>,
        longFormReachMs: Long?,
    ): Set<String> {
        if (candidates.size < 2) return emptySet()
        class Copy(val d: Dated, val longForm: Boolean, val listed: Boolean) {
            val guid: String get() = d.ep.guid
            fun yieldsTo(y: Copy): Boolean = y.d.dateMs >= d.dateMs && sameSermon(d, y.d)
        }
        val copies = candidates.mapNotNull { ep ->
            dated(ep)?.let { d ->
                Copy(d, (YtUri.videoIdOf(ep.audioUrl) ?: "") in longFormIds, ep.guid in inHistory)
            }
        }
        val out = HashSet<String>()
        if (longFormReachMs != null) {
            for (x in copies) {
                if (x.longForm || x.d.dateMs < longFormReachMs) continue
                if (copies.any { y -> y.longForm && x.yieldsTo(y) }) out += x.guid
            }
        }
        for (x in copies) {
            if (x.longForm || x.listed || x.guid in out) continue
            if (copies.any { y -> y.listed && y.guid !in out && x.yieldsTo(y) }) out += x.guid
        }
        return out
    }

    /** An episode with what the same-sermon rule compares. */
    private class Dated(val ep: Episode, val key: TitleKey, val dateMs: Long)

    private fun dated(ep: Episode): Dated? = ep.pubDateMillis?.let { Dated(ep, TitleKey.of(ep.title), it) }

    /** The [duplicatesOfArchive] rule for one pair (symmetric). */
    private fun sameSermon(a: Dated, b: Dated): Boolean =
        abs(a.dateMs - b.dateMs) <= SAME_SERMON_WINDOW_MS &&
            lengthsAgree(a.ep.durationSeconds, b.ep.durationSeconds) &&
            a.key.part == b.key.part &&
            a.key.matches(b.key)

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
