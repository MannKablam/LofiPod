package com.lofipod.app.youtube

/**
 * Byte-range arithmetic shared by the chunked player data source and the
 * chunked downloader. Pure so the edge cases (resume offsets, the last
 * partial chunk, unknown totals) are unit-tested without Media3's
 * DataSpec / android.net.Uri, which are throwing stubs on the JVM.
 *
 * Why chunk at all: googlevideo paces a single request for more than about
 * 11.8 MB down to ~32 KiB/s — barely 2x realtime for itag 140, so an
 * open-ended Range request starves playback at LofiPod's 2x+ speeds. Every
 * request is therefore kept to [PLAYBACK_CHUNK_BYTES] (player; small so a
 * seek never opens a large range) or [DOWNLOAD_CHUNK_BYTES] (downloader;
 * yt-dlp's `CHUNK_SIZE = 10 << 20`).
 */
object ChunkMath {
    const val PLAYBACK_CHUNK_BYTES = 4L shl 20
    const val DOWNLOAD_CHUNK_BYTES = 10L shl 20

    /** Value meaning "end not known yet". */
    const val UNKNOWN = -1L

    /**
     * Length of the next request starting at [position]: [chunkSize], or
     * what remains before [endExclusive] when the end is known. Zero at or
     * past the end.
     */
    fun chunkLength(position: Long, endExclusive: Long, chunkSize: Long): Long {
        require(chunkSize > 0) { "chunkSize must be positive" }
        if (endExclusive == UNKNOWN) return chunkSize
        return (endExclusive - position).coerceIn(0L, chunkSize)
    }

    /**
     * Where a download may continue its partial file, or 0 to start over.
     *
     * The persisted byte count lags the file: it is written on progress
     * ticks, so a failure or a process kill leaves the file holding every
     * byte written since the last tick. Requiring the two to be equal made
     * resume practically unreachable. The file length is the truth, as long
     * as the partial belongs to the same file:
     *   - [rowTotal] (the persisted size) equals the fresh [freshTotal],
     *     and that size is known;
     *   - the file is at least as long as [rowBytes] (shorter means bytes
     *     the row vouched for went missing) and shorter than the whole.
     * The offset is aligned down to [alignment] (the write buffer), so a
     * resume never continues from the middle of a write whose tail a kill
     * may have lost; the caller truncates the file to it.
     */
    fun resumeOffset(rowBytes: Long, rowTotal: Long, fileLength: Long, freshTotal: Long, alignment: Long): Long {
        require(alignment > 0) { "alignment must be positive" }
        if (freshTotal <= 0L || rowTotal != freshTotal) return 0L
        if (rowBytes < 0L || fileLength < rowBytes || fileLength >= freshTotal) return 0L
        return fileLength - fileLength % alignment
    }

    /** `Range` header value for [length] bytes at [position] (inclusive end). */
    fun rangeHeader(position: Long, length: Long): String {
        require(length > 0) { "length must be positive" }
        return "bytes=$position-${position + length - 1}"
    }

    /** Every request range (start to inclusive end) covering
     *  [position, endExclusive) in [chunkSize] steps. */
    fun plan(position: Long, endExclusive: Long, chunkSize: Long): List<LongRange> {
        require(endExclusive >= 0) { "plan needs a known end" }
        val out = mutableListOf<LongRange>()
        var p = position
        while (p < endExclusive) {
            val len = chunkLength(p, endExclusive, chunkSize)
            out += p until p + len
            p += len
        }
        return out
    }

    /** Parsed `Content-Range: bytes <start>-<end>/<total>`. [total] is
     *  [UNKNOWN] when the server sends a star for it; [start] and
     *  [endInclusive] are [UNKNOWN] for the unsatisfied-range form (a star
     *  in place of the range, as in a 416). Spelled out in words because
     *  the literal header would close this comment. */
    data class ContentRange(val start: Long, val endInclusive: Long, val total: Long)

    fun parseContentRange(header: String?): ContentRange? {
        val h = header?.trim() ?: return null
        if (!h.startsWith("bytes", ignoreCase = true)) return null
        val spec = h.substring(5).trim()
        val slash = spec.indexOf('/')
        if (slash < 0) return null
        val range = spec.substring(0, slash).trim()
        val totalPart = spec.substring(slash + 1).trim()
        val total = if (totalPart == "*") UNKNOWN else totalPart.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        if (range == "*") return ContentRange(UNKNOWN, UNKNOWN, total)
        val dash = range.indexOf('-')
        if (dash <= 0) return null
        val start = range.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = range.substring(dash + 1).trim().toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        return ContentRange(start, end, total)
    }

    /** True for googlevideo media hosts (`*.googlevideo.com`). */
    fun isGooglevideoHost(host: String?): Boolean {
        val h = host?.lowercase()?.trimEnd('.') ?: return false
        return h == "googlevideo.com" || h.endsWith(".googlevideo.com")
    }
}
