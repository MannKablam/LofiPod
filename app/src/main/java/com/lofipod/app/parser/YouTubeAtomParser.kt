package com.lofipod.app.parser

import com.lofipod.app.youtube.YtUri
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.time.OffsetDateTime

/**
 * Parser for YouTube's public Atom feeds
 * (`https://www.youtube.com/feeds/videos.xml?playlist_id=…` or
 * `?channel_id=…`): the 15 newest uploads of a playlist or channel, with
 * title, upload time, description and thumbnail. That is the only YouTube
 * listing the app reads — no innertube browse, no HTML scraping — and it
 * is used only for built-in sources ([YouTubeSupplement]).
 *
 * jsoup's XML parser rather than XmlPullParser: it is pure Java, so the
 * parse is exercised by JVM tests, and it is already a dependency (Kabod
 * transcripts). Lookups go by tag name, case-insensitively, instead of
 * CSS namespace selectors (`yt|videoId`), so a feed that changes prefix
 * case or declares namespaces differently still parses.
 *
 * Shape (verified on the Agape channel and playlist feeds, 2026-12-12):
 * ```
 * <feed xmlns:yt=… xmlns:media=… xmlns="http://www.w3.org/2005/Atom">
 *   <entry>
 *     <id>yt:video:ID</id> <yt:videoId>ID</yt:videoId>
 *     <title>…</title> <published>2026-03-24T20:35:06+00:00</published>
 *     <media:group>
 *       <media:title>…</media:title>
 *       <media:thumbnail url="https://i1.ytimg.com/vi/ID/hqdefault.jpg" …/>
 *       <media:description>…multi-line…</media:description>
 * ```
 */
object YouTubeAtomParser {

    /** One feed entry. Only entries with a valid video id are returned. */
    data class Entry(
        val videoId: String,
        /** As published (the channel's double spaces kept; the mapper tidies). */
        val title: String,
        /** Upload / publish time, epoch ms; null if absent or unparsable. */
        val publishedMillis: Long?,
        /** Full description with its line breaks — the mapper reads it line by line. */
        val description: String?,
        val thumbnailUrl: String?,
    )

    /** Parse a whole feed document. Never throws on odd content: a page
     *  that isn't an Atom feed (a consent or error page) yields no entries.
     *  Shorts are left out ([isShort]). */
    fun parse(xml: String): List<Entry> {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        return doc.getElementsByTag("entry").mapNotNull(::entryOf)
    }

    /**
     * True for a Short: its alternate link is `youtube.com/shorts/<id>`
     * instead of `watch?v=<id>`. The playlist feeds already leave Shorts
     * out, but the whole-channel feed (the fallback) lists them, and a
     * one-minute clip is never a sermon.
     */
    private fun isShort(e: Element): Boolean = e.children().any {
        it.tagName().equals("link", ignoreCase = true) &&
            it.attr("rel").let { rel -> rel.isEmpty() || rel.equals("alternate", ignoreCase = true) } &&
            it.attr("href").contains("/shorts/", ignoreCase = true)
    }

    private fun entryOf(e: Element): Entry? {
        if (isShort(e)) return null
        val id = e.child("yt:videoId")?.text()?.trim()
            ?: e.child("id")?.text()?.trim()?.removePrefix("yt:video:")
        if (!YtUri.isValidId(id)) return null
        val group = e.child("media:group")
        // wholeText, not text(): text() folds runs of whitespace, and the
        // double space after "<Series>:" is how the mapper tells a series
        // prefix from an ordinary colon.
        val title = e.child("title")?.wholeText()?.takeIf { it.isNotBlank() }
            ?: group?.child("media:title")?.wholeText()?.takeIf { it.isNotBlank() }
            ?: return null
        return Entry(
            videoId = id!!,
            title = title.trim(),
            publishedMillis = e.child("published")?.text()?.let(::parseInstant),
            // Likewise the line breaks the "is based on" / "Nth in the
            // series on" lines depend on.
            description = group?.child("media:description")?.wholeText()?.trim()?.ifEmpty { null },
            thumbnailUrl = group?.child("media:thumbnail")?.attr("url")?.trim()?.ifEmpty { null },
        )
    }

    /** ISO-8601 with offset ("2026-03-24T20:35:06+00:00", "…Z"), else null. */
    internal fun parseInstant(s: String): Long? = try {
        OffsetDateTime.parse(s.trim()).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }

    private fun Element.child(name: String): Element? =
        children().firstOrNull { it.tagName().equals(name, ignoreCase = true) }
}
