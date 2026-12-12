package com.lofipod.app.parser

import com.lofipod.app.data.model.Episode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.security.MessageDigest
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * On-device reader for a Squarespace BLOG collection used as a sermon
 * archive (first and only user: Agape Baptist Church, agapebc.org/sermons).
 *
 * Why not the collection's own `?format=rss`: Squarespace's RSS caps every
 * response at 20 items, carries no `itunes:duration`, and puts the speaker
 * only inside `content:encoded` — the plain RSS path would show 20 sermons
 * with no lengths and credit every guest to the church account. The
 * `?format=json` pages carry the whole post body, whose audio block
 * (`div.sqs-audio-embed`) states the speaker and the exact length, and
 * they paginate the full archive.
 *
 * Wire format (verified against a full 20-page walk saved 2026-12-11):
 *  - `GET <collection>?format=json` → `items[]` (20 per page, newest first)
 *    plus `pagination.nextPage` / `pagination.nextPageOffset`; the next
 *    page is `<collection>?offset=<nextPageOffset>&format=json` (the
 *    offset is the last item's publishOn, epoch ms). The last page has
 *    no `nextPage`.
 *  - Each item's `body` HTML holds zero or more audio blocks:
 *    `data-asset-url` (direct MP3 on static1.squarespace.com — stable,
 *    rangeable), `data-author`, `data-title`, `data-length-in-milli-seconds`.
 *  - Body paragraphs follow a house pattern: speaker line(s), the long
 *    date ("November 3, 2024"), the scripture, optionally "Nth in the
 *    series on X". `item.author` is always the site account — useless
 *    as a speaker.
 *
 * Identity rules (load-bearing — every per-episode table is keyed by guid
 * alone, and feed-keyed state by feedUrl):
 *  - guid = `<websiteId>:<collectionId>:<itemId>`, byte-identical to the
 *    `<guid>` Squarespace's own RSS emits for the same post, so a later
 *    switch to plain RSS (or the deep-link RSS fallback) lines up with
 *    every note, position, download and queue row. A post's second audio
 *    block gets `<guid>#2`, third `#3`, and so on. Never slug- or
 *    URL-derived: slugs get edited and CDN URLs churn.
 *  - The source's feedUrl stays the collection's RSS URL (see
 *    [com.lofipod.app.data.Sources]); this fetcher derives the JSON URL
 *    from it.
 *
 * Dates: the MP3 file name (`YYYYMMDD[-n](am|pm).mp3`) is the most
 * reliable service date — body date lines are sometimes wrong and
 * publishOn is the upload time, occasionally days late. AM maps to the
 * 10:30 morning service and PM to the 4:00 pm evening service, in the
 * site's own America/New_York zone, so a Sunday's two sermons sort in
 * the order they were preached. Fallbacks: the post URL's
 * `/YYYY/M/D/` path, then publishOn.
 *
 * Pure parsing ([parsePage], [episodesFor]) is separate from HTTP
 * ([fetchPage]) and from the walk policy ([walk]) so the mapping can be
 * exercised on saved pages off-device.
 */
object SquarespaceBlogFetcher {

    /** One parsed collection page. */
    class Page(
        /** website.siteTitle, e.g. "Agape Baptist Church". */
        val siteTitle: String?,
        /** Protocol-normalized site logo; a last-resort channel artwork. */
        val siteLogoUrl: String?,
        /** Playable episodes on this page, newest first. Posts without an
         *  audio block contribute none; a post with two blocks, two. */
        val episodes: List<Episode>,
        /** Offset of the next (older) page, or null on the last page. */
        val nextOffset: Long?,
        /**
         * SHA-256 over the page's item ids + updatedOn stamps + the next
         * offset. A cheap "did anything on the newest page change" test
         * that ignores the response envelope (session crumbs, site
         * settings), which can vary without any sermon changing.
         */
        val fingerprint: String,
        /** Raw item count (including posts without audio). */
        val itemCount: Int,
    )

    /** One blog post as read from the JSON — the input of [episodesFor]. */
    data class Item(
        val id: String,
        val websiteId: String,
        val collectionId: String,
        val title: String,
        val fullUrl: String?,
        val publishOn: Long?,
        val updatedOn: Long?,
        val bodyHtml: String,
    )

    /**
     * Resume state for the archive walk, persisted (encoded) in the feed's
     * disk-cache validators so a walk interrupted by a timeout or process
     * death picks up where it stopped instead of starting over.
     */
    data class WalkState(
        /** True once some walk has reached the archive's last page; from
         *  then on refreshes only read the head until known posts appear. */
        val backfillComplete: Boolean = false,
        /** While the backfill is incomplete: the oldest next-page offset
         *  already reached — where the next walk continues the backfill. */
        val resumeOffset: Long? = null,
    ) {
        fun encode(): String = JSONObject().apply {
            put("backfillComplete", backfillComplete)
            if (resumeOffset != null) put("resumeOffset", resumeOffset)
        }.toString()

        companion object {
            fun decode(s: String?): WalkState {
                if (s.isNullOrBlank()) return WalkState()
                return try {
                    val o = JSONObject(s)
                    WalkState(
                        backfillComplete = o.optBoolean("backfillComplete", false),
                        resumeOffset = if (o.has("resumeOffset")) o.getLong("resumeOffset") else null,
                    )
                } catch (_: Exception) {
                    WalkState()
                }
            }
        }
    }

    /**
     * Callback for each page the walk reads, in walk order. [state] is the
     * resume state AFTER this page (persist it with the page's episodes);
     * [historical] is true when the page's new posts are archive backfill
     * rather than fresh publications — the caller must not badge those
     * as "new". [headFingerprint] is non-null only for the newest page.
     * Called on the walk's coroutine; expected to be quick (merge + one
     * file write) and must not suspend, so a page's commit is never torn
     * by cancellation.
     */
    fun interface PageSink {
        fun commit(page: Page, state: WalkState, historical: Boolean, headFingerprint: String?)
    }

    enum class WalkOutcome {
        /** The newest page's fingerprint matched; nothing was committed. */
        UNCHANGED,
        /** At least one page was committed. */
        UPDATED,
    }

    /** Hard stop for a runaway walk (a server that never ends paging).
     *  Agape's archive is 20 pages; 200 is 4,000 posts. */
    private const val MAX_PAGES = 200

    /**
     * Walk the collection newest-first, committing each page as it lands.
     *
     *  - First fetch ever ([hasHistory] false): every page to the end.
     *  - Backfill complete: page 0; if its [fingerprint][Page.fingerprint]
     *    equals [previousHeadFingerprint], stop at once (UNCHANGED, no
     *    parse work downstream). Otherwise keep reading older pages only
     *    while a page still contains a guid [isKnown] rejects — the
     *    moment a page is entirely known we've caught up.
     *  - Backfill incomplete (an earlier walk was cut short): read the
     *    head the same way, then jump to [WalkState.resumeOffset] and
     *    continue the backfill to the end.
     *
     * Blocking HTTP runs via [runInterruptible] on IO so a timeout
     * cancellation aborts the in-flight OkHttp call.
     */
    suspend fun walk(
        http: OkHttpClient,
        feedUrl: String,
        initialState: WalkState,
        hasHistory: Boolean,
        previousHeadFingerprint: String?,
        isKnown: (String) -> Boolean,
        sink: PageSink,
    ): WalkOutcome = walkPages(initialState, hasHistory, previousHeadFingerprint, isKnown, sink) { offset ->
        runInterruptible(Dispatchers.IO) { fetchPage(http, feedUrl, offset) }
    }

    /**
     * [walk]'s policy over an arbitrary page source ([fetch] gets the
     * requested offset, null for the head). Split out so the resume /
     * "historical" rules can be unit-tested on synthetic [Page]s — the real
     * page parser needs org.json, which is a throwing stub on the local JVM.
     */
    internal suspend fun walkPages(
        initialState: WalkState,
        hasHistory: Boolean,
        previousHeadFingerprint: String?,
        isKnown: (String) -> Boolean,
        sink: PageSink,
        fetch: suspend (offset: Long?) -> Page,
    ): WalkOutcome {
        var state = initialState
        var offset: Long? = null
        var jumped = false
        var pages = 0
        while (true) {
            val reqOffset = offset
            val page = fetch(reqOffset)
            pages++
            val isHead = reqOffset == null
            if (isHead && hasHistory && state.backfillComplete &&
                previousHeadFingerprint != null && page.fingerprint == previousHeadFingerprint
            ) {
                return WalkOutcome.UNCHANGED
            }
            // Evaluated BEFORE the commit, against what the caller held
            // when this page arrived.
            val unseen = page.episodes.any { !isKnown(it.guid) }
            // Historical = archive backfill, never badged "new". Tied to
            // the backfill frontier, not to whether the walk jumped: a walk
            // resumed right after page 0 (resume offset == the head's next
            // offset) or past a head with fresh posts on it never jumps,
            // yet every older page it reads is still the never-read
            // archive — keyed on `jumped` alone those ~370 sermons were
            // all stamped firstSeen = now and the card read "374 new".
            // While the backfill is incomplete, a non-head page is either
            // already-known posts (no stamp either way) or archive. The
            // cost: only when more than a page's worth of posts were
            // published at once would the overflow go unbadged.
            val historical = !hasHistory || jumped || (!initialState.backfillComplete && !isHead)
            val next = page.nextOffset
            state = when {
                next == null -> WalkState(backfillComplete = true, resumeOffset = null)
                state.backfillComplete -> state
                else -> state.copy(resumeOffset = minOf(state.resumeOffset ?: Long.MAX_VALUE, next))
            }
            sink.commit(page, state, historical, if (isHead) page.fingerprint else null)

            if (next == null) break
            // Offsets are publishOn stamps of ever-older posts; a page that
            // doesn't move backwards would loop forever.
            if (reqOffset != null && next >= reqOffset) break
            if (pages >= MAX_PAGES) break
            if (state.backfillComplete) {
                // Caught up once a page holds nothing new. A page with no
                // playable posts at all proves nothing — keep going.
                if (!unseen && page.episodes.isNotEmpty()) break
                offset = next
            } else {
                // `<=`: a resume point equal to the head's next offset (the
                // walk was cut off right after page 0) IS the jump — the
                // same page either way, but now recorded as one.
                val resume = state.resumeOffset
                offset = if (!unseen && !jumped && resume != null && resume <= next) {
                    jumped = true
                    resume
                } else next
            }
        }
        return WalkOutcome.UPDATED
    }

    /** JSON URL of one page: the collection path from [feedUrl] (whatever
     *  its query, e.g. `?format=rss`) with `offset` + `format=json`. */
    fun pageUrl(feedUrl: String, offset: Long?): HttpUrl {
        val b = feedUrl.toHttpUrl().newBuilder().query(null)
        if (offset != null) b.addQueryParameter("offset", offset.toString())
        b.addQueryParameter("format", "json")
        return b.build()
    }

    /** Blocking GET + parse of one page. Throws on HTTP or JSON errors. */
    fun fetchPage(http: OkHttpClient, feedUrl: String, offset: Long?): Page {
        val url = pageUrl(feedUrl, offset)
        val req = Request.Builder().url(url).build()   // UA set by the client's interceptor
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code} for $url")
            val body = resp.body?.string() ?: error("Empty body for $url")
            return parsePage(feedUrl, body)
        }
    }

    /** Parse one `?format=json` page. Pure; [feedUrl] is stamped on episodes. */
    fun parsePage(feedUrl: String, json: String): Page {
        val root = JSONObject(json)
        val website = root.optJSONObject("website")
        val collection = root.optJSONObject("collection")
        val websiteId = collection?.optStr("websiteId") ?: website?.optStr("id")
        val defaultCollectionId = collection?.optStr("id")
        val arr = root.optJSONArray("items") ?: JSONArray()
        val items = ArrayList<Item>(arr.length())
        val fp = StringBuilder()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optStr("id") ?: continue
            val updatedOn = o.optLongOrNull("updatedOn")
            fp.append(id).append(':').append(updatedOn ?: 0L).append(';')
            // No stable guid without both ids — skip rather than invent one.
            val collectionId = o.optStr("collectionId") ?: defaultCollectionId ?: continue
            if (websiteId == null) continue
            items += Item(
                id = id,
                websiteId = websiteId,
                collectionId = collectionId,
                title = o.optStr("title") ?: "(untitled)",
                fullUrl = o.optStr("fullUrl"),
                publishOn = o.optLongOrNull("publishOn"),
                updatedOn = updatedOn,
                bodyHtml = o.optStr("body") ?: "",
            )
        }
        val pagination = root.optJSONObject("pagination")
        val nextOffset = if (pagination != null && pagination.optBoolean("nextPage", false)) {
            pagination.optLongOrNull("nextPageOffset")
        } else null
        fp.append("next=").append(nextOffset ?: -1L)

        val episodes = items.flatMap { episodesFor(feedUrl, it) }
            .sortedByDescending { it.pubDateMillis ?: Long.MIN_VALUE }
        return Page(
            siteTitle = website?.optStr("siteTitle"),
            siteLogoUrl = website?.optStr("logoImageUrl")?.let {
                if (it.startsWith("//")) "https:$it" else it
            },
            episodes = episodes,
            nextOffset = nextOffset,
            fingerprint = sha256Hex(fp.toString()),
            itemCount = arr.length(),
        )
    }

    /**
     * Map one post to its playable episodes — one per audio block, none
     * for a text-only post.
     *
     * Speaker: for a single-block post, the body's first paragraph (the
     * house pattern; it also catches the one post whose block has an
     * empty data-author), falling back to the block's data-author. For a
     * multi-block post (the 2024-04-07 ordination: Tim Rivers' charge,
     * then Mike Morrison's), each block's own data-author — the body's
     * first line names only one of the speakers.
     */
    fun episodesFor(feedUrl: String, item: Item): List<Episode> {
        val doc = Jsoup.parseBodyFragment(item.bodyHtml)
        val blocks = doc.select("div.sqs-audio-embed").mapNotNull { el ->
            val url = el.attr("data-asset-url").trim().ifEmpty { el.attr("data-url").trim() }
            if (!url.startsWith("http://") && !url.startsWith("https://")) return@mapNotNull null
            AudioBlock(
                url = url,
                author = el.attr("data-author").trim(),
                title = el.attr("data-title").trim(),
                lengthMs = el.attr("data-length-in-milli-seconds").trim().toLongOrNull(),
            )
        }
        if (blocks.isEmpty()) return emptyList()
        val paras = doc.select("p").map { it.text().trim() }.filter { it.isNotEmpty() }
        val layout = analyzeParagraphs(paras)
        val baseGuid = "${item.websiteId}:${item.collectionId}:${item.id}"
        val postTitle = item.title.collapseSpaces()

        return blocks.mapIndexed { i, b ->
            val rawSpeaker = if (blocks.size > 1) {
                b.author.ifEmpty { null } ?: layout.speakers.getOrNull(i) ?: layout.speakers.firstOrNull()
            } else {
                layout.speakers.firstOrNull() ?: b.author.ifEmpty { null }
            }
            val speaker = rawSpeaker?.let(::normalizeSpeaker)
            val scripture = layout.scripture
            val title = if (blocks.size == 1) postTitle else {
                val blockTitle = b.title.collapseSpaces()
                if (blockTitle.isNotEmpty() && !blockTitle.equals(postTitle, ignoreCase = true)) {
                    "$postTitle: $blockTitle"
                } else "$postTitle (part ${i + 1})"
            }
            // Description leads with speaker + passage so the scripture
            // tagger (title, then the description's first 50 words) finds
            // the passage, then the series line and any other body lines.
            val description = buildList {
                speaker?.let { add(it) }
                scripture?.let { add(it) }
                layout.series?.let { add(it) }
                addAll(layout.otherLines)
            }.joinToString("\n").ifEmpty { null }
            Episode(
                guid = if (i == 0) baseGuid else "$baseGuid#${i + 1}",
                feedUrl = feedUrl,
                title = title,
                description = description,
                // Blocks of one service share a date; a minute apart keeps
                // the parts in preached order under newest-first sorting
                // and the autoplay feed walk.
                pubDateMillis = serviceDateMillis(b.url, item.fullUrl, item.publishOn)
                    ?.plus(i * 60_000L),
                audioUrl = b.url,
                audioMimeType = "audio/mpeg",
                durationSeconds = b.lengthMs?.takeIf { it > 0 }?.let { (it + 500) / 1000 },
                episodeArtworkUrl = null,
                audioByteSize = null,
                byline = listOfNotNull(speaker, scripture).joinToString(" · ").ifEmpty { null },
                speaker = speaker,
            )
        }
    }

    private class AudioBlock(val url: String, val author: String, val title: String, val lengthMs: Long?)

    /** The house paragraph pattern, decomposed. */
    internal class ParagraphLayout(
        val speakers: List<String>,
        val scripture: String?,
        val series: String?,
        val otherLines: List<String>,
    )

    private val MONTHS =
        "January|February|March|April|May|June|July|August|September|October|November|December"
    /** "November 3, 2024" — tolerant of the archive's "July 19,, 2020". */
    private val LONG_DATE = Regex("^(?:$MONTHS)\\s+\\d{1,2}\\s*,*\\s*\\d{4}$", RegexOption.IGNORE_CASE)
    private val SERIES_LINE = Regex("^\\d+(?:st|nd|rd|th)\\s+in\\s+the\\s+series\\s+on\\b", RegexOption.IGNORE_CASE)
    /** A passage-looking line: a word followed by a chapter number of at
     *  most three digits ("Judges 3", "Mark 9:42-50", "1 Corinthians
     *  15:3-8") — four-digit years ("Resurrection Sunday 2023") don't
     *  count — or the archive's "Selected/Various Scriptures". */
    private val SCRIPTURE_ISH = Regex("[A-Za-z]\\.?\\s+\\d{1,3}(?::\\d|\\b)|\\bScriptures?\\b")

    internal fun analyzeParagraphs(paras: List<String>): ParagraphLayout {
        val dateIdx = paras.indexOfFirst { LONG_DATE.matches(it) }
        val speakers = when {
            dateIdx > 0 -> paras.subList(0, dateIdx).filter(::looksLikeName)
            dateIdx < 0 -> paras.take(1).filter(::looksLikeName)
            else -> emptyList()
        }
        val after = if (dateIdx >= 0) paras.drop(dateIdx + 1) else paras.drop(speakers.size)
        val series = after.firstOrNull { SERIES_LINE.containsMatchIn(it) }
        val rest = after.filter { it != series && !it.equals("Audio available", ignoreCase = true) }
        val passages = rest.filter { SCRIPTURE_ISH.containsMatchIn(it) }
        val scriptureLines = when {
            passages.isNotEmpty() -> passages
            // A lone non-passage line in the passage slot is the book
            // itself ("Nehemiah" on a series introduction).
            rest.size == 1 -> rest
            else -> emptyList()
        }
        return ParagraphLayout(
            speakers = speakers,
            scripture = scriptureLines.joinToString("; ").ifEmpty { null },
            series = series,
            otherLines = rest - scriptureLines.toSet(),
        )
    }

    private fun looksLikeName(s: String): Boolean =
        s.length in 2..60 && s.none { it.isDigit() }

    /** Known misspellings in the archive's speaker lines. */
    private val SPEAKER_FIXES = mapOf(
        "Mike Morrion" to "Mike Morrison",
    )

    internal fun normalizeSpeaker(raw: String): String {
        val s = raw.collapseSpaces()
        return SPEAKER_FIXES[s] ?: s
    }

    private val FILE_DATE = Regex("^(\\d{4})(\\d{2})(\\d{2})(?:-\\d+)?(am|pm)?", RegexOption.IGNORE_CASE)
    private val PATH_DATE = Regex("/(\\d{4})/(\\d{1,2})/(\\d{1,2})/")
    private val SITE_ZONE: ZoneId = ZoneId.of("America/New_York")
    private val MORNING_SERVICE: LocalTime = LocalTime.of(10, 30)
    private val EVENING_SERVICE: LocalTime = LocalTime.of(16, 0)

    /** Service date-time (epoch ms) for an audio file; see the class KDoc. */
    internal fun serviceDateMillis(audioUrl: String, fullUrl: String?, publishOn: Long?): Long? {
        val fileName = audioUrl.substringBefore('?').substringAfterLast('/')
        FILE_DATE.find(fileName)?.let { m ->
            val date = dateOrNull(m.groupValues[1], m.groupValues[2], m.groupValues[3])
            if (date != null) {
                val evening = m.groupValues[4].equals("pm", ignoreCase = true)
                return atService(date, if (evening) EVENING_SERVICE else MORNING_SERVICE)
            }
        }
        fullUrl?.let { PATH_DATE.find(it) }?.let { m ->
            val date = dateOrNull(m.groupValues[1], m.groupValues[2], m.groupValues[3])
            if (date != null) return atService(date, MORNING_SERVICE)
        }
        return publishOn
    }

    private fun dateOrNull(y: String, m: String, d: String): LocalDate? = try {
        LocalDate.of(y.toInt(), m.toInt(), d.toInt())
    } catch (_: Exception) {
        null
    }

    private fun atService(date: LocalDate, time: LocalTime): Long =
        date.atTime(time).atZone(SITE_ZONE).toInstant().toEpochMilli()

    private fun String.collapseSpaces(): String = trim().replace(Regex("\\s+"), " ")

    private fun JSONObject.optStr(key: String): String? =
        if (has(key) && !isNull(key)) optString(key, "").trim().ifEmpty { null } else null

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key, Long.MIN_VALUE).takeIf { it != Long.MIN_VALUE } else null

    private fun sha256Hex(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
