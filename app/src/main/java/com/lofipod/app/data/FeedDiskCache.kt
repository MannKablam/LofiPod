package com.lofipod.app.data

import android.content.Context
import android.util.Log
import com.lofipod.app.data.model.Episode
import com.lofipod.app.data.model.Podcast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Simple disk cache for parsed [Podcast] objects. One JSON file per feed
 * under `<filesDir>/feeds/`. Files are named by SHA-256(feedUrl) so URLs
 * with weird characters don't trip filesystem rules.
 *
 * Why disk cache: cold starts on slower devices were spending tens of
 * seconds re-fetching + re-parsing every RSS feed before the Catalog
 * could render. With a disk cache the in-memory cache hydrates from
 * disk in milliseconds, the Catalog renders immediately with stale-but-
 * valid data, and the network refresh happens in the background.
 *
 * Format: a Podcast is encoded as a flat JSONObject. Episodes go in a
 * "episodes" JSONArray. Hand-rolled because the existing project uses
 * org.json (Backup.kt) and adding kotlinx.serialization would mean a
 * gradle plugin + dep. The encoder is intentionally lossy — it only
 * persists fields that the runtime reads back from cache; transient
 * fields can be skipped.
 *
 * Revalidation state (v0.11.6): the same file also carries the feed's
 * [Validators] — the HTTP `ETag` / `Last-Modified` and a SHA-256 of the
 * last body we parsed — so a refresh can send a conditional GET and skip
 * parse/merge/rewrite/tagging when nothing changed. They live in the
 * podcast's own file (not a sidecar) so the two can never disagree: a
 * validator only exists for content that is actually on disk.
 *
 * Versioning: a top-level "version" int gates schema reads. If the on-
 * disk version doesn't match [CURRENT_VERSION], the file is ignored
 * (and overwritten on next fetch). No explicit migration — feeds will
 * just re-fetch once. Every field added since v1 (validators,
 * firstSeenMillis, byline, speaker) is an OPTIONAL key read with a
 * default, deliberately without a version bump: a bump would discard the
 * merged history of feeds that cap their RSS window (CCM keeps ~200),
 * which a re-fetch cannot bring back.
 */
class FeedDiskCache(context: Context) {

    private val dir: File = File(context.filesDir, "feeds").apply { mkdirs() }

    /**
     * Per-feed revalidation state, persisted next to the podcast. All
     * fields optional — older cache files have none of them, which simply
     * means "no conditional headers on the next fetch".
     */
    data class Validators(
        /** Raw `ETag` response header, echoed as `If-None-Match`. */
        val etag: String? = null,
        /** Raw `Last-Modified` response header, echoed as `If-Modified-Since`. */
        val lastModified: String? = null,
        /** SHA-256 (hex) of the last body we parsed — or, for paged
         *  fetchers, of a stable fingerprint of the first page. Catches
         *  servers that send no validators (or ignore them) but return
         *  byte-identical content. */
        val bodySha256: String? = null,
        /** Opaque per-fetcher resume state (e.g. the Squarespace walk's
         *  backfill progress), owned and encoded by the fetcher. */
        val fetcherState: String? = null,
        /** [com.lofipod.app.parser.RssParser.REVISION] of the reader that
         *  parsed the cached copy (v0.11.11). An RSS feed whose copy an
         *  older reader made is fetched and parsed in full once. Null in
         *  files written before then and for the other fetchers. */
        val parserRev: Int? = null,
    )

    /** One decoded cache file. */
    class Entry(val podcast: Podcast, val validators: Validators)

    /**
     * Every cache file currently on disk. Also sweeps `*.tmp` leftovers of
     * a write interrupted between create and rename (process death) —
     * they're never valid and would otherwise accumulate.
     */
    fun cacheFiles(): List<File> {
        val all = dir.listFiles() ?: return emptyList()
        val out = ArrayList<File>(all.size)
        for (f in all) {
            if (!f.isFile) continue
            when {
                f.name.endsWith(".json") -> out.add(f)
                f.name.endsWith(TMP_SUFFIX) -> runCatching { f.delete() }
            }
        }
        return out
    }

    /** Decode one cache file; a corrupt or wrong-version file is deleted
     *  and reported as null (it'll be rewritten on the next fetch). Blocking. */
    fun readFile(f: File): Entry? = try {
        decodeEntry(f.readText())
    } catch (e: Exception) {
        Log.w(TAG, "Bad cache file ${f.name}; deleting", e)
        runCatching { f.delete() }
        null
    }

    /** All cached podcasts, keyed by feedUrl. Reads every JSON file in the
     *  cache directory; expects O(N) files where N is the source count.
     *  Safe to call from any thread; uses blocking File I/O. */
    fun readAll(): Map<String, Entry> {
        val files = cacheFiles()
        val map = HashMap<String, Entry>(files.size)
        for (f in files) readFile(f)?.let { map[it.podcast.feedUrl] = it }
        return map
    }

    /**
     * Persist a single podcast + its validators, replacing any existing
     * file ATOMICALLY: encode into `<name>.tmp`, fsync, then rename over
     * the real file. A plain writeText truncates first, so a process death
     * mid-write (feeds run to several MB) left a half file that the next
     * hydration rejected as corrupt and deleted — taking the feed's whole
     * merged history with it. Rename is atomic on the app's filesystem, so
     * a reader sees either the old file or the new one, never a torn one.
     */
    fun write(podcast: Podcast, validators: Validators) {
        val target = File(dir, fileName(podcast.feedUrl))
        val tmp = File(dir, target.name + TMP_SUFFIX)
        try {
            val bytes = encode(podcast, validators).toByteArray(Charsets.UTF_8)
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            Files.move(
                tmp.toPath(), target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist feed cache for ${podcast.feedUrl}", e)
            runCatching { tmp.delete() }
        }
    }

    /** Read the cached entry for [feedUrl], or null if not present. */
    fun read(feedUrl: String): Entry? {
        val file = File(dir, fileName(feedUrl))
        if (!file.isFile) return null
        return readFile(file)
    }

    /** Drop the cache file for [feedUrl]. Used when a feed is removed. */
    fun delete(feedUrl: String) {
        runCatching { File(dir, fileName(feedUrl)).delete() }
    }

    private fun fileName(feedUrl: String): String =
        "${sha256(feedUrl)}.json"

    private fun sha256(s: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "LofiPodFeedCache"
        private const val CURRENT_VERSION = 1
        private const val TMP_SUFFIX = ".tmp"

        fun encode(p: Podcast, v: Validators = Validators()): String {
            val obj = JSONObject().apply {
                put("version", CURRENT_VERSION)
                put("feedUrl", p.feedUrl)
                put("title", p.title)
                if (p.author != null) put("author", p.author)
                if (p.description != null) put("description", p.description)
                if (p.artworkUrl != null) put("artworkUrl", p.artworkUrl)
                if (v.etag != null) put("etag", v.etag)
                if (v.lastModified != null) put("lastModified", v.lastModified)
                if (v.bodySha256 != null) put("bodySha256", v.bodySha256)
                if (v.fetcherState != null) put("fetcherState", v.fetcherState)
                if (v.parserRev != null) put("parserRev", v.parserRev)
                put("episodes", JSONArray().apply {
                    for (e in p.episodes) put(encodeEpisode(e))
                })
            }
            return obj.toString()
        }

        fun decode(json: String): Podcast = decodeEntry(json).podcast

        fun decodeEntry(json: String): Entry {
            val obj = JSONObject(json)
            val ver = obj.optInt("version", 0)
            if (ver != CURRENT_VERSION) {
                throw IllegalStateException("cache version mismatch: $ver != $CURRENT_VERSION")
            }
            val episodes = obj.optJSONArray("episodes")?.let { arr ->
                List(arr.length()) { i -> decodeEpisode(arr.getJSONObject(i)) }
            } ?: emptyList()
            val podcast = Podcast(
                feedUrl = obj.getString("feedUrl"),
                title = obj.getString("title"),
                author = obj.optStringOrNull("author"),
                description = obj.optStringOrNull("description"),
                artworkUrl = obj.optStringOrNull("artworkUrl"),
                episodes = episodes,
            )
            val validators = Validators(
                etag = obj.optStringOrNull("etag"),
                lastModified = obj.optStringOrNull("lastModified"),
                bodySha256 = obj.optStringOrNull("bodySha256"),
                fetcherState = obj.optStringOrNull("fetcherState"),
                parserRev = if (obj.has("parserRev")) obj.optInt("parserRev") else null,
            )
            return Entry(podcast, validators)
        }

        private fun encodeEpisode(e: Episode): JSONObject = JSONObject().apply {
            put("guid", e.guid)
            put("feedUrl", e.feedUrl)
            put("title", e.title)
            if (e.description != null) put("description", e.description)
            if (e.pubDateMillis != null) put("pubDateMillis", e.pubDateMillis)
            put("audioUrl", e.audioUrl)
            if (e.audioMimeType != null) put("audioMimeType", e.audioMimeType)
            if (e.durationSeconds != null) put("durationSeconds", e.durationSeconds)
            if (e.episodeArtworkUrl != null) put("episodeArtworkUrl", e.episodeArtworkUrl)
            if (e.audioByteSize != null) put("audioByteSize", e.audioByteSize)
            if (e.firstSeenMillis != null) put("firstSeenMillis", e.firstSeenMillis)
            if (e.byline != null) put("byline", e.byline)
            if (e.speaker != null) put("speaker", e.speaker)
        }

        private fun decodeEpisode(o: JSONObject): Episode = Episode(
            guid = o.getString("guid"),
            feedUrl = o.getString("feedUrl"),
            title = o.getString("title"),
            description = o.optStringOrNull("description"),
            pubDateMillis = if (o.has("pubDateMillis")) o.getLong("pubDateMillis") else null,
            // A copy parsed before a rewrite rule existed: these feeds
            // revalidate as unchanged, so the cache is never re-parsed.
            audioUrl = AudioUrlFixups.fix(o.getString("audioUrl")),
            audioMimeType = o.optStringOrNull("audioMimeType"),
            durationSeconds = if (o.has("durationSeconds")) o.getLong("durationSeconds") else null,
            episodeArtworkUrl = o.optStringOrNull("episodeArtworkUrl"),
            // 0 here means "host emitted length=\"0\" in RSS, which we
            // pre-filter to null at parse time as of v0.10.7 — but older
            // cached feeds might still contain 0 from before that fix.
            // takeIf { > 0 } makes the cache reader self-healing so users
            // don't have to force-refresh every podcast post-upgrade.
            audioByteSize = if (o.has("audioByteSize")) {
                o.getLong("audioByteSize").takeIf { it > 0L }
            } else null,
            // Absent in every file written before v0.11.6 — null means
            // "fall back to pubDate" (see Episode.firstSeenMillis).
            firstSeenMillis = if (o.has("firstSeenMillis")) o.getLong("firstSeenMillis") else null,
            byline = o.optStringOrNull("byline"),
            speaker = o.optStringOrNull("speaker"),
        )

        /** org.json's optString returns "" for missing keys; for our
         *  null-aware data classes we want a real null instead. */
        private fun JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key, "").takeIf { it.isNotEmpty() } else null
    }
}
