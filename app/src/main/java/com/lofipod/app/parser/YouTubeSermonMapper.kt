package com.lofipod.app.parser

import com.lofipod.app.bible.BibleCanon
import com.lofipod.app.bible.ScriptureTagger
import com.lofipod.app.data.model.Episode
import com.lofipod.app.youtube.YtUri
import org.json.JSONObject

/**
 * Maps a church's YouTube sermon uploads — bundled backlog items and live
 * Atom feed entries alike — to [Episode]s that sit next to the church's
 * archive episodes in one feed. Pure (no Android, no I/O) so every rule is
 * JVM-tested.
 *
 * Conventions read here are Agape's (surveyed over all 300 uploads,
 * 2026-12-12), and degrade gracefully on anything else:
 *  - Titles from about 2023 on are `"<Series>:␠␠<Sermon title>"` — a colon
 *    and TWO spaces. The series prefix is dropped from the title (rows
 *    would otherwise all start "The Life of David: …") and kept for the
 *    description. A single-space colon is stripped only when the prefix is
 *    the known series name, so "Romans 8: …"-style titles stay whole.
 *  - Descriptions say `"<title>" is based on <Book Ch.V-V>.` — a DOT
 *    between chapter and verse ("1 Samuel 18.17-30"), turned into the
 *    usual colon. "is based on the Gospels" and similar non-passages give
 *    no scripture. An optional `"<N>th in the series on <Series>"` line
 *    follows, then a fixed church footer (ignored).
 *  - Neither titles nor descriptions name the preacher. [Episode.speaker]
 *    stays null — the app never guesses who preached.
 *
 * The description is rebuilt the way [SquarespaceBlogFetcher] builds the
 * archive's — passage first, then the series line — so
 * [com.lofipod.app.bible.ScriptureIndexer] (title, then the first 50
 * words of the description) tags YouTube sermons exactly like archive
 * ones and they land in the canon browser.
 */
object YouTubeSermonMapper {

    /**
     * Container of the audio the resolver usually picks (itag 140, AAC in
     * MP4). Informational only — playback sniffs the container.
     */
    const val AUDIO_MIME = "audio/mp4"

    /**
     * Provenance line closing every description: the Details tab falls
     * back to the channel author when an episode has no speaker, and this
     * keeps the description honest about why there is none.
     */
    internal const val SOURCE_LINE = "From the church's YouTube channel, which does not name the preacher."

    /** Provenance line when the preacher IS known (from the church's own post). */
    internal const val SOURCE_LINE_NAMED = "From the church's YouTube channel."

    /** One item of a bundled backlog asset (see tools/build-agape-youtube.py). */
    data class BacklogItem(
        val videoId: String,
        /** As published, series prefix included. */
        val title: String,
        val publishedMillis: Long?,
        val lengthSeconds: Long?,
        /** Passage as the description states it (dot or colon form). */
        val scripture: String?,
        val series: String?,
        val seriesIndex: Int?,
        /**
         * The preacher, only when a source names one (an archive post that
         * lost its audio but kept its text). YouTube itself never does.
         */
        val speaker: String? = null,
    )

    /**
     * Parse a backlog asset: `{"items":[{"id","title","publishDate",
     * "lengthSeconds","scripture","series","seriesIndex"}, …]}`. Items
     * without a valid id or a title are skipped, never invented.
     */
    fun parseBacklog(json: String): List<BacklogItem> {
        val arr = JSONObject(json).optJSONArray("items") ?: return emptyList()
        val out = ArrayList<BacklogItem>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id")?.takeIf { YtUri.isValidId(it) } ?: continue
            val title = o.str("title") ?: continue
            out += BacklogItem(
                videoId = id,
                title = title,
                publishedMillis = o.str("publishDate")?.let(YouTubeAtomParser::parseInstant),
                lengthSeconds = if (o.has("lengthSeconds") && !o.isNull("lengthSeconds")) {
                    o.optLong("lengthSeconds", 0L).takeIf { it > 0 }
                } else null,
                scripture = o.str("scripture"),
                series = o.str("series"),
                seriesIndex = if (o.has("seriesIndex") && !o.isNull("seriesIndex")) {
                    o.optInt("seriesIndex", 0).takeIf { it > 0 }
                } else null,
                speaker = o.str("speaker"),
            )
        }
        return out
    }

    /** A backlog item as an episode of [feedUrl]. */
    fun fromBacklog(feedUrl: String, item: BacklogItem): Episode {
        val (title, titleSeries) = splitTitle(item.title, item.series)
        return episode(
            feedUrl = feedUrl,
            videoId = item.videoId,
            title = title,
            publishedMillis = item.publishedMillis,
            durationSeconds = item.lengthSeconds,
            scripture = normalizeScripture(item.scripture),
            series = item.series ?: titleSeries,
            seriesIndex = item.seriesIndex,
            speaker = item.speaker,
        )
    }

    /**
     * A live feed entry as an episode of [feedUrl]. The Atom feed states
     * no length; [durationSeconds] is for a caller that knows it
     * (otherwise null, and the player learns it on first play).
     */
    fun fromFeedEntry(
        feedUrl: String,
        entry: YouTubeAtomParser.Entry,
        durationSeconds: Long? = null,
    ): Episode {
        val descSeries = seriesFromDescription(entry.description)
        val (title, titleSeries) = splitTitle(entry.title, descSeries?.first)
        return episode(
            feedUrl = feedUrl,
            videoId = entry.videoId,
            title = title,
            publishedMillis = entry.publishedMillis,
            durationSeconds = durationSeconds,
            scripture = scriptureFromDescription(entry.description),
            series = descSeries?.first ?: titleSeries,
            seriesIndex = descSeries?.second,
        )
    }

    private fun episode(
        feedUrl: String,
        videoId: String,
        title: String,
        publishedMillis: Long?,
        durationSeconds: Long?,
        scripture: String?,
        series: String?,
        seriesIndex: Int?,
        speaker: String? = null,
    ): Episode {
        val seriesLine = when {
            series == null -> null
            seriesIndex != null -> "${ordinal(seriesIndex)} in the series on $series"
            // "Judges: Gideon" is based on Judges — the series IS the passage.
            series.equals(scripture, ignoreCase = true) -> null
            else -> "From the series on $series"
        }
        return Episode(
            guid = YtUri.guid(videoId),
            feedUrl = feedUrl,
            title = title,
            // Lead with the person when known, then the passage — the same
            // order the archive's descriptions use, so ScriptureIndexer and
            // the study sheet read both feeds alike.
            description = listOfNotNull(
                speaker, scripture, seriesLine,
                if (speaker != null) SOURCE_LINE_NAMED else SOURCE_LINE,
            ).joinToString("\n"),
            pubDateMillis = publishedMillis,
            audioUrl = YtUri.audioUrl(videoId),
            audioMimeType = AUDIO_MIME,
            durationSeconds = durationSeconds?.takeIf { it > 0 },
            episodeArtworkUrl = YtUri.thumbnailUrl(videoId),
            audioByteSize = null,
            // "speaker · passage" like the archive when a source names the
            // preacher; otherwise the passage alone (YouTube names nobody,
            // and guessing would mislabel guest sermons).
            byline = listOfNotNull(speaker, scripture).joinToString(" · ").ifEmpty { null },
            speaker = speaker,
        )
    }

    /** `"<Series>:␠␠<title>"` — the house convention's two spaces. */
    private val HOUSE_PREFIX = Regex("^\\s*([^:]{1,80}?)\\s*:\\s{2,}(\\S.*)$", RegexOption.DOT_MATCHES_ALL)

    /** Prefixes that label a person or an occasion, not a series. */
    private val NOT_A_SERIES = Regex("\\b(?:guest|speaker|update|announcement)s?\\b", RegexOption.IGNORE_CASE)

    /**
     * Split a published title into (sermon title, series from the prefix).
     * [knownSeries] (the description's or the backlog's) also strips a
     * single-space `"<series>: "` prefix, e.g. "Judges: Gideon".
     */
    internal fun splitTitle(raw: String, knownSeries: String?): Pair<String, String?> {
        HOUSE_PREFIX.find(raw)?.let { m ->
            val prefix = m.groupValues[1].collapseSpaces()
            val rest = m.groupValues[2].collapseSpaces()
            if (rest.isNotEmpty() && !NOT_A_SERIES.containsMatchIn(prefix)) return rest to prefix
        }
        val title = raw.collapseSpaces()
        val series = knownSeries?.collapseSpaces()?.ifEmpty { null }
        if (series != null) {
            val p = "$series:"
            if (title.startsWith(p, ignoreCase = true)) {
                val rest = title.substring(p.length).trim()
                if (rest.isNotEmpty()) return rest to series
            }
        }
        return title to null
    }

    private val BASED_ON = Regex("\\bis based on\\s+", RegexOption.IGNORE_CASE)

    /** The passage of an `… is based on <passage>.` line, normalized; else null. */
    internal fun scriptureFromDescription(description: String?): String? {
        val line = description?.lineSequence()?.firstOrNull { BASED_ON.containsMatchIn(it) } ?: return null
        // The LAST match: the quoted title in front could itself contain the phrase.
        val m = BASED_ON.findAll(line).last()
        return normalizeScripture(line.substring(m.range.last + 1))
    }

    private val CHAPTER_DOT_VERSE = Regex("(\\d)\\.(\\d)")

    /**
     * "1 Samuel 18.17-30." → "1 Samuel 18:17-30"; "1 Samuel 26" and a bare
     * book ("Judges") pass through; anything that isn't a passage of the
     * canon ("the Gospels") → null. Idempotent on already-normalized text.
     */
    internal fun normalizeScripture(raw: String?): String? {
        val s = raw?.collapseSpaces()?.trimEnd('.', ' ')?.trim()?.ifEmpty { null } ?: return null
        val fixed = CHAPTER_DOT_VERSE.replace(s, "$1:$2")
        return fixed.takeIf { isPassage(it) }
    }

    /** True when [s] cites the canon: a book + chapter the tagger accepts,
     *  or exactly one book's name (a series introduction's "Judges"). */
    private fun isPassage(s: String): Boolean {
        if (s.any { it.isDigit() } && ScriptureTagger.findAllRefs(s).isNotEmpty()) return true
        return BibleCanon.BOOKS.any { b ->
            b.canonicalName.equals(s, ignoreCase = true) || b.aliases.any { it.equals(s, ignoreCase = true) }
        }
    }

    private val SERIES_LINE = Regex(
        "^\\s*(\\d+)(?:st|nd|rd|th)\\s+in\\s+the\\s+series\\s+on\\s+(.+?)\\s*\\.?\\s*$",
        RegexOption.IGNORE_CASE,
    )

    /** (series, index) from an `"<N>th in the series on <Series>"` line. */
    internal fun seriesFromDescription(description: String?): Pair<String, Int>? {
        description ?: return null
        for (line in description.lineSequence()) {
            val m = SERIES_LINE.matchEntire(line) ?: continue
            val n = m.groupValues[1].toIntOrNull() ?: continue
            val series = m.groupValues[2].collapseSpaces()
            if (series.isNotEmpty()) return series to n
        }
        return null
    }

    /** 1st, 2nd, 3rd, 4th … 11th, 12th, 13th … 21st. */
    internal fun ordinal(n: Int): String {
        val suffix = if (n % 100 in 11..13) "th" else when (n % 10) {
            1 -> "st"
            2 -> "nd"
            3 -> "rd"
            else -> "th"
        }
        return "$n$suffix"
    }

    private fun String.collapseSpaces(): String = trim().replace(Regex("\\s+"), " ")

    private fun JSONObject.str(key: String): String? =
        if (has(key) && !isNull(key)) optString(key, "").trim().ifEmpty { null } else null
}
