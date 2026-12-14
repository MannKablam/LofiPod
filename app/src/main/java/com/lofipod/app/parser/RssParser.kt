package com.lofipod.app.parser

import android.util.Xml
import com.lofipod.app.data.AudioUrlFixups
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * Lightweight RSS 2.0 / iTunes-namespace parser.
 * Uses Android's built-in XmlPullParser to avoid pulling in a heavy dependency.
 *
 * Handles:
 *  - <channel> level metadata: title, description, author, image (channel/itunes)
 *  - <item> level: title, guid, pubDate, description, enclosure, itunes:duration, itunes:image
 *
 * Tolerates missing fields and unknown elements by skipping them.
 */
object RssParser {

    private const val NS_ITUNES = "http://www.itunes.com/dtds/podcast-1.0.dtd"

    /**
     * Revision of what this reader takes from a feed. A feed whose cached
     * copy an older revision produced is fetched and parsed in full once
     * (no conditional headers, no same-hash shortcut), so a reader fix
     * reaches feeds that never change — a 304 or an identical body would
     * otherwise keep the old copy forever. Bump it with any such fix.
     *  - 1 (stored as no revision): through v0.11.10.
     *  - 2: v0.11.11, the channel's `<itunes:image>` is read.
     */
    const val REVISION = 2

    fun parse(feedUrl: String, input: InputStream): Podcast =
        parse(feedUrl, input.use { it.readBytes() })

    /**
     * Parse a feed body that's already in memory as raw bytes (the
     * repository reads it once, so it can also hash it for revalidation).
     *
     * The strict pass parses the BYTES directly — the pull parser honours
     * the document's own `<?xml encoding=?>` declaration — so the common
     * case holds the feed in memory once. Earlier versions decoded the
     * whole body into a String (2 bytes/char) and re-encoded it to bytes
     * for the parser: ~3 copies of a multi-MB feed per refresh, times 8
     * feeds in flight, in the same heap as the audio pipeline. The String
     * copy is now built only on the rescue path below.
     */
    fun parse(feedUrl: String, bytes: ByteArray): Podcast = parse(feedUrl, bytes, Xml::newPullParser)

    /** [parse] with the pull parser supplied: JVM tests, which have no
     *  android.util.Xml, pass kxml2's KXmlParser — the parser the platform's is. */
    internal fun parse(feedUrl: String, bytes: ByteArray, newParser: () -> XmlPullParser): Podcast {
        return try {
            parseStream(feedUrl, newParser) { it.setInput(ByteArrayInputStream(bytes), null) }
        } catch (e: org.xmlpull.v1.XmlPullParserException) {
            // Retry once with a tolerant pass that escapes bare ampersands
            // (the most common cause: feeds that emit `Q&A` or `Tom & Jerry`
            // in titles without `&amp;`). Negative lookahead keeps already-
            // escaped entities (`&amp;`, `&#39;`, `&#x27;`) untouched, so
            // we don't double-encode. Doesn't fix unclosed tags / bad
            // quoting; those will re-throw as the upstream feed-failure log
            // entry. Surface in [com.lofipod.app.diagnostics.AppDiagnostics]
            // so the user can see which feeds needed the rescue. Decoded as
            // UTF-8, exactly like the pre-v0.11.6 single path did; the
            // XML declaration is irrelevant to a Reader input.
            try {
                val sanitized = rescueText(bytes)
                parseStream(feedUrl, newParser) { it.setInput(StringReader(sanitized)) }.also {
                    com.lofipod.app.diagnostics.AppDiagnostics.recordFeedRescue(
                        feedUrl, "bare ampersand"
                    )
                }
            } catch (_: Exception) {
                throw e
            }
        }
    }

    private val AMPERSAND_FIXUP =
        Regex("&(?!(?:[a-zA-Z]+|#\\d+|#x[\\da-fA-F]+);)")

    /**
     * The rescue pass's text: the body decoded as UTF-8, a leading byte-order
     * mark dropped, bare ampersands escaped.
     *
     * The BOM matters because the rescue hands the parser a Reader. KXmlParser
     * skips a BOM only on its InputStream path; through a Reader the U+FEFF
     * is a text token before the root and the parse dies with "Unexpected
     * token", so the rescue re-threw the strict error for every BOM-prefixed
     * feed. Calvary Chapel Modesto's two Sunday feeds start with a BOM and
     * carry a bare `&` in `<itunes:new-feed-url>`: v0.11.6 (Reader rescue)
     * through v0.11.8 failed both on every refresh. Before v0.11.6 the rescue
     * re-encoded to bytes, which is why it used to work.
     */
    internal fun rescueText(bytes: ByteArray): String =
        AMPERSAND_FIXUP.replace(String(bytes, Charsets.UTF_8).removePrefix("﻿"), "&amp;")

    private fun parseStream(
        feedUrl: String,
        newParser: () -> XmlPullParser,
        setInput: (XmlPullParser) -> Unit,
    ): Podcast {
        val parser: XmlPullParser = newParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        setInput(parser)

        var channelTitle = ""
        var channelDesc: String? = null
        var channelAuthor: String? = null
        // The channel's two cover tags, kept apart so the choice below doesn't
        // depend on their order in the feed.
        var rssArt: String? = null
        var itunesArt: String? = null
        val episodes = mutableListOf<Episode>()

        // Walk to <channel>
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name == "channel") {
                parser.next()
                while (!(parser.eventType == XmlPullParser.END_TAG && parser.name == "channel")) {
                    parser.requireNotEnded("channel")
                    if (parser.eventType != XmlPullParser.START_TAG) {
                        parser.next(); continue
                    }
                    val ns = parser.namespace
                    when (parser.name) {
                        "title" -> if (ns.isEmpty()) channelTitle = readText(parser) else skip(parser)
                        "description" -> if (ns.isEmpty()) readTextOrNull(parser)?.let { channelDesc = it }
                            else skip(parser)
                        "author" -> readTextOrNull(parser)?.let { channelAuthor = it }
                        // Both cover tags are named "image", so both land here.
                        // Until v0.11.11 the iTunes one fell to skip() and its
                        // branch below never ran: feeds whose only cover is
                        // <itunes:image> (CCM's Topical Studies and Thru the
                        // Bible among them) had none.
                        "image" -> when (ns) {
                            "" -> readChannelImage(parser)?.let { rssArt = it }
                            NS_ITUNES -> readItunesImage(parser)?.let { itunesArt = it }
                            else -> skip(parser)
                        }
                        "item" -> readItem(parser, feedUrl)?.let(episodes::add)
                        else -> {
                            // iTunes namespace
                            if (ns == NS_ITUNES) {
                                when (parser.name) {
                                    "author" -> readTextOrNull(parser)?.let { channelAuthor = it }
                                    "summary" -> if (channelDesc == null) channelDesc = readTextOrNull(parser) else skip(parser)
                                    else -> skip(parser)
                                }
                            } else skip(parser)
                        }
                    }
                }
            }
            event = parser.next()
        }

        return Podcast(
            feedUrl = feedUrl,
            title = channelTitle.ifBlank { feedUrl },
            author = channelAuthor,
            description = channelDesc,
            // The RSS <image> first: it is the only one read before v0.11.11,
            // so no cover that already showed changes. (Every built-in feed
            // with both tags points them at the same file.) Then the iTunes
            // cover. Last, as a defensive fallback, the first episode's own
            // artwork, for feeds with neither.
            artworkUrl = rssArt
                ?: itunesArt
                ?: episodes.firstOrNull { !it.episodeArtworkUrl.isNullOrBlank() }
                    ?.episodeArtworkUrl,
            episodes = episodes
        )
    }

    private fun readItem(parser: XmlPullParser, feedUrl: String): Episode? {
        var title = ""
        var guid: String? = null
        var pubDate: String? = null
        var desc: String? = null
        var audioUrl: String? = null
        var audioType: String? = null
        var audioBytes: Long? = null
        var duration: String? = null
        var epArt: String? = null

        parser.require(XmlPullParser.START_TAG, null, "item")
        parser.next()
        while (!(parser.eventType == XmlPullParser.END_TAG && parser.name == "item")) {
            parser.requireNotEnded("item")
            if (parser.eventType != XmlPullParser.START_TAG) {
                parser.next(); continue
            }
            val ns = parser.namespace
            when (parser.name) {
                "title" -> if (ns.isEmpty()) title = readText(parser) else skip(parser)
                "guid" -> guid = readText(parser)
                "pubDate" -> pubDate = readText(parser)
                "description" -> if (ns.isEmpty() && desc == null) desc = readTextOrNull(parser) else skip(parser)
                "enclosure" -> {
                    audioUrl = parser.getAttributeValue(null, "url")
                    audioType = parser.getAttributeValue(null, "type")
                    // RSS 2.0 enclosure `length` attribute is OPTIONAL and
                    // some podcast platforms (Megaphone is the canonical
                    // offender, but Castos / others do it for specific
                    // shows too) emit `length="0"` as a placeholder when
                    // they don't have the file size — possibly because they
                    // can't pre-compute it ahead of CDN redirects, possibly
                    // because the host's RSS generator just doesn't bother.
                    // Treat `0` as "missing" (return null) so EpisodeRow
                    // hides the size badge entirely rather than reading
                    // "<1mb" for every episode in those podcasts. Negative
                    // and unparseable values also become null.
                    audioBytes = parser.getAttributeValue(null, "length")
                        ?.toLongOrNull()
                        ?.takeIf { it > 0L }
                    skip(parser)
                }
                else -> {
                    if (ns == NS_ITUNES) {
                        when (parser.name) {
                            "duration" -> duration = readText(parser)
                            "image" -> readItunesImage(parser)?.let { epArt = it }
                            "summary" -> if (desc == null) desc = readTextOrNull(parser) else skip(parser)
                            else -> skip(parser)
                        }
                    } else skip(parser)
                }
            }
        }
        if (audioUrl.isNullOrBlank()) return null
        // Ingestion rule (v0.11.8): a third-party feed's enclosure must be a
        // plain http(s) URL. Anything else is either app-private
        // (lofipod-yt:// episodes come only from bundled packs and built-in
        // sources) or a local scheme (file:, content:) a feed has no
        // business pointing the player at — drop the item.
        // (Checked on the trimmed value: OkHttp tolerates surrounding
        // whitespace, so such feeds always played and must keep doing so.)
        val enclosure = (audioUrl ?: return null).trim()
        if (!enclosure.startsWith("http://", ignoreCase = true) &&
            !enclosure.startsWith("https://", ignoreCase = true)
        ) return null

        return Episode(
            guid = guid ?: audioUrl!!,        // fallback: enclosure URL is unique enough
            feedUrl = feedUrl,
            title = title.ifBlank { "(untitled)" },
            description = desc,
            pubDateMillis = parsePubDate(pubDate),
            // Dead-host rewrites (Calvary Chapel Modesto's old web server).
            // The guid fallback above keeps the URL as published, so an
            // item's identity never depends on the rewrite.
            audioUrl = AudioUrlFixups.fix(audioUrl!!),
            // Empty is stored as null, as the disk cache reads it back.
            audioMimeType = audioType?.takeIf { it.isNotEmpty() },
            durationSeconds = parseDuration(duration),
            episodeArtworkUrl = epArt,
            audioByteSize = audioBytes,
        )
    }

    private fun readChannelImage(parser: XmlPullParser): String? {
        var url: String? = null
        parser.require(XmlPullParser.START_TAG, null, "image")
        parser.next()
        while (!(parser.eventType == XmlPullParser.END_TAG && parser.name == "image")) {
            parser.requireNotEnded("image")
            if (parser.eventType == XmlPullParser.START_TAG && parser.name == "url") {
                url = readText(parser)
            } else if (parser.eventType == XmlPullParser.START_TAG) {
                skip(parser)
            } else {
                parser.next()
            }
        }
        return url?.ifBlank { null }
    }

    /**
     * `<itunes:image href="…"/>`, channel or item. Some feeds put the URL
     * in the text instead of `href`. Null when there is neither.
     *
     * Always consumes the whole element, children included (it ends on the
     * element's END_TAG, like [skip]): a malformed one that nests the RSS
     * layout (`<url>`, `<title>`) must not hand those children to the
     * caller's loop, where a `<title>` would rename the show.
     */
    private fun readItunesImage(parser: XmlPullParser): String? {
        val href = parser.getAttributeValue(null, "href")?.trim()
        if (!href.isNullOrEmpty()) {
            skip(parser)
            return href
        }
        val depth = parser.depth
        val text = StringBuilder()
        while (true) {
            when (parser.next()) {
                XmlPullParser.END_TAG -> if (parser.depth == depth) break
                XmlPullParser.TEXT -> if (parser.depth == depth) text.append(parser.text)
                XmlPullParser.END_DOCUMENT -> parser.requireNotEnded("itunes:image")
            }
        }
        return text.toString().trim().ifEmpty { null }
    }

    /** [readText], with an empty element read as null — the way the disk
     *  cache reads an empty string back, so a re-parse of an unchanged feed
     *  matches its cached copy (and an empty `<description/>` no longer
     *  shadows the `<itunes:summary>` after it). */
    private fun readTextOrNull(parser: XmlPullParser): String? =
        readText(parser).takeIf { it.isNotEmpty() }

    private fun readText(parser: XmlPullParser): String {
        var result = ""
        if (parser.next() == XmlPullParser.TEXT) {
            result = parser.text ?: ""
            parser.nextTag()
        }
        return result.trim()
    }

    private fun skip(parser: XmlPullParser) {
        if (parser.eventType != XmlPullParser.START_TAG) {
            parser.next(); return
        }
        var depth = 1
        while (depth != 0) {
            when (parser.next()) {
                XmlPullParser.END_TAG -> depth--
                XmlPullParser.START_TAG -> depth++
                XmlPullParser.END_DOCUMENT -> parser.requireNotEnded("skipped element")
            }
        }
    }

    /**
     * Fail the parse when the document ends with [inside] still open. A body
     * cut off mid-document (a feed script that hit its time limit still
     * answers 200) comes back from strict KXmlParser as END_DOCUMENT, not an
     * exception, and every loop in this reader would spin on it forever:
     * parse never suspends, so the refresh timeout can't stop it, and the
     * feed's lock is held. Thrown as XmlPullParserException, so it takes the
     * usual path: one rescue attempt, then a failed refresh that keeps the
     * cached copy.
     */
    private fun XmlPullParser.requireNotEnded(inside: String) {
        if (eventType == XmlPullParser.END_DOCUMENT) {
            throw XmlPullParserException("Feed ends inside <$inside>")
        }
    }

    // pubDate format menagerie. Different feeds emit different shapes:
    //   - RFC 822 / RFC 1123: "Sun, 26 Apr 1998 00:00:00 GMT" (most podcasts)
    //   - ISO 8601 with offset: "1998-04-26T00:00:00+00:00"
    //   - ISO 8601 with Z: "1998-04-26T00:00:00Z" (Megaphone, Castos)
    //   - ISO 8601 with milliseconds + Z: "1998-04-26T00:00:00.000Z"
    //   - Date only: "1998-04-26" (some kabod-pack-style sources)
    // SimpleDateFormat doesn't accept 'Z' as a literal, so for the Z variants
    // we strip/replace it before parsing rather than adding more format
    // strings. Order matters: we try the most-common first to avoid
    // unnecessary exception throws.
    private val pubDateFormats = listOf(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEE, dd MMM yyyy HH:mm:ss Z",
        "dd MMM yyyy HH:mm:ss zzz",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd'T'HH:mm:ss.SSS",
        "yyyy-MM-dd",
    )

    /**
     * One set of compiled formatters per thread. Constructing a
     * SimpleDateFormat compiles its pattern and allocates a Calendar, and
     * the old code did that per format attempt per episode (~8k episodes
     * a refresh). The instances aren't thread-safe and feeds parse in
     * parallel on IO threads, hence ThreadLocal rather than one shared list.
     */
    private val threadFormats = object : ThreadLocal<List<SimpleDateFormat>>() {
        override fun initialValue(): List<SimpleDateFormat> =
            pubDateFormats.map { SimpleDateFormat(it, Locale.ENGLISH) }
    }
    private val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    private fun parsePubDate(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        // Normalize ISO 'Z' (UTC) to '+00:00' so the XXX format specifier
        // parses cleanly. Keeps the format list short.
        val normalized = s.trim().let { raw ->
            if (raw.endsWith("Z") && raw.length >= 11 && raw[10] == 'T') {
                raw.dropLast(1) + "+00:00"
            } else raw
        }
        for (sdf in threadFormats.get()!!) {
            try {
                // Reset per attempt: parsing text that carries a zone
                // ("GMT", "+0000") overwrites the formatter's TimeZone,
                // which would then leak into the next zone-less parse on
                // this thread. Re-setting keeps the fresh-instance semantics.
                sdf.timeZone = UTC
                return sdf.parse(normalized)?.time
            } catch (_: Exception) { /* try next */ }
        }
        return null
    }

    // itunes:duration may be "HH:MM:SS", "MM:SS", or just seconds
    private fun parseDuration(s: String?): Long? {
        if (s.isNullOrBlank()) return null
        return try {
            val parts = s.split(":")
            when (parts.size) {
                1 -> parts[0].toLong()
                2 -> parts[0].toLong() * 60 + parts[1].toLong()
                3 -> parts[0].toLong() * 3600 + parts[1].toLong() * 60 + parts[2].toLong()
                else -> null
            }
        } catch (_: Exception) { null }
    }
}
