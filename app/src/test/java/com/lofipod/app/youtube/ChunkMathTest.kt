package com.lofipod.app.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Range arithmetic behind the chunked player source and downloader. */
class ChunkMathTest {

    private val mib = 1L shl 20
    private val chunk = ChunkMath.PLAYBACK_CHUNK_BYTES

    @Test fun constantsMatchTheSpec() {
        assertEquals(4 * mib, ChunkMath.PLAYBACK_CHUNK_BYTES)
        assertEquals(10 * mib, ChunkMath.DOWNLOAD_CHUNK_BYTES)
    }

    @Test fun chunkLengthKnownAndUnknownEnd() {
        assertEquals(chunk, ChunkMath.chunkLength(0, 100 * mib, chunk))
        // Last partial chunk.
        assertEquals(123L, ChunkMath.chunkLength(10 * mib - 123, 10 * mib, chunk))
        // At / past the end.
        assertEquals(0L, ChunkMath.chunkLength(10 * mib, 10 * mib, chunk))
        assertEquals(0L, ChunkMath.chunkLength(11 * mib, 10 * mib, chunk))
        // Unknown end: always a full chunk.
        assertEquals(chunk, ChunkMath.chunkLength(987_654_321, ChunkMath.UNKNOWN, chunk))
    }

    @Test fun rangeHeaderIsInclusive() {
        assertEquals("bytes=0-4194303", ChunkMath.rangeHeader(0, chunk))
        assertEquals("bytes=100-199", ChunkMath.rangeHeader(100, 100))
    }

    @Test fun planCoversEveryByteOnceFromAResumeOffset() {
        val total = 10 * mib + 5
        val start = 1_234_567L
        val ranges = ChunkMath.plan(start, total, chunk)
        assertEquals(start, ranges.first().first)
        assertEquals(total - 1, ranges.last().last)
        for (i in 1 until ranges.size) assertEquals(ranges[i - 1].last + 1, ranges[i].first)
        assertTrue(ranges.all { it.last - it.first + 1 <= chunk })
        assertEquals(total - start, ranges.sumOf { it.last - it.first + 1 })
        // 8.8 MiB remaining in 4 MiB steps -> 3 requests, the last partial.
        assertEquals(3, ranges.size)
        assertTrue(ranges.last().last - ranges.last().first + 1 < chunk)
    }

    @Test fun planOfExactMultipleHasNoEmptyTail() {
        val ranges = ChunkMath.plan(0, 3 * chunk, chunk)
        assertEquals(3, ranges.size)
        assertTrue(ChunkMath.plan(5, 5, chunk).isEmpty())
    }

    @Test fun contentRangeParsing() {
        assertEquals(
            ChunkMath.ContentRange(0, 4194303, 43000000),
            ChunkMath.parseContentRange("bytes 0-4194303/43000000"),
        )
        assertEquals(
            ChunkMath.ContentRange(100, 199, ChunkMath.UNKNOWN),
            ChunkMath.parseContentRange("bytes 100-199/*"),
        )
        assertEquals(
            ChunkMath.ContentRange(ChunkMath.UNKNOWN, ChunkMath.UNKNOWN, 43000000),
            ChunkMath.parseContentRange("bytes */43000000"),
        )
        assertNull(ChunkMath.parseContentRange(null))
        assertNull(ChunkMath.parseContentRange("items 0-1/2"))
        assertNull(ChunkMath.parseContentRange("bytes 9-1/20"))
        assertNull(ChunkMath.parseContentRange("bytes garbage"))
    }

    @Test fun onlyGooglevideoHostsAreChunked() {
        assertTrue(ChunkMath.isGooglevideoHost("rr3---sn-abc.googlevideo.com"))
        assertTrue(ChunkMath.isGooglevideoHost("RR3---SN-ABC.GOOGLEVIDEO.COM"))
        assertTrue(ChunkMath.isGooglevideoHost("googlevideo.com"))
        assertFalse(ChunkMath.isGooglevideoHost("notgooglevideo.com"))
        assertFalse(ChunkMath.isGooglevideoHost("audio.desiringgod.org"))
        assertFalse(ChunkMath.isGooglevideoHost(null))
    }
    // --- resume offset ---------------------------------------------------

    private val buf = 64L * 1024
    private val clen = 115_000_000L

    private fun resume(rowBytes: Long, fileLength: Long, rowTotal: Long = clen, freshTotal: Long = clen) =
        ChunkMath.resumeOffset(rowBytes, rowTotal, fileLength, freshTotal, buf)

    @Test fun resumeFollowsTheFileWhenTheRowLagsIt() {
        // The row's last progress tick said 89.9 MB; the file holds 90 MB.
        val file = 90_000_000L
        val expected = file - file % buf
        assertEquals(expected, resume(rowBytes = 89_900_000L, fileLength = file))
        assertEquals(0L, expected % buf)
        assertTrue(expected <= file)
        // Equal counts still resume (aligned down).
        assertEquals(expected, resume(rowBytes = file, fileLength = file))
        // A row that never ticked, with a matching size, resumes too.
        assertEquals(expected, resume(rowBytes = 0L, fileLength = file))
        // Already on a boundary: nothing re-fetched.
        assertEquals(10 * buf, resume(rowBytes = 3 * buf, fileLength = 10 * buf))
    }

    @Test fun resumeStartsOverWhenThePartialIsNotTrustworthy() {
        // File shorter than the row vouched for: bytes went missing.
        assertEquals(0L, resume(rowBytes = 50_000_000L, fileLength = 40_000_000L))
        // Different file (clen changed) or unknown size.
        assertEquals(0L, resume(rowBytes = 1_000L, fileLength = 5_000_000L, freshTotal = clen + 1))
        assertEquals(0L, resume(rowBytes = 1_000L, fileLength = 5_000_000L, rowTotal = -1L))
        assertEquals(0L, resume(rowBytes = 1_000L, fileLength = 5_000_000L, rowTotal = -1L, freshTotal = -1L))
        // No row at all.
        assertEquals(0L, resume(rowBytes = -1L, fileLength = 5_000_000L))
        // Whole (or longer than the whole) but never marked complete.
        assertEquals(0L, resume(rowBytes = clen, fileLength = clen))
        assertEquals(0L, resume(rowBytes = 1_000L, fileLength = clen + 10))
        // No file: nothing to continue (aligned 0).
        assertEquals(0L, resume(rowBytes = 0L, fileLength = 0L))
        // Under one buffer: aligns to 0, i.e. a restart.
        assertEquals(0L, resume(rowBytes = 10L, fileLength = buf - 1))
    }
}
