package com.lofipod.app.data

import com.lofipod.app.data.db.LofiDownloadEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * What an automatic YouTube download that stands down (after getting its
 * download slot) leaves in the in-memory map: exactly what start() found.
 */
class DownloadStandDownTest {

    private val guid = "yt:SynthVid001"
    private val path = "/data/episode_audio/abc.bin"

    private val priorFailed = LofiDownload(
        guid = guid,
        state = LofiDownload.State.FAILED,
        bytesDownloaded = 47_185_920L,
        contentLength = 115_343_360L,
        filePath = path,
        errorMessage = "YouTube isn't serving this sermon right now. A LofiPod update may be needed.",
    )
    private val queued = LofiDownload(guid, LofiDownload.State.QUEUED, 47_185_920L, 115_343_360L, path, null)

    @Test fun restoresThePriorFailedEntryExactly() {
        val other = LofiDownload("other", LofiDownload.State.DOWNLOADING, 1, 2, "/x", null)
        val current = mapOf(guid to queued, "other" to other)
        val after = LofiPodDownloader.afterStandDown(current, guid, queued, priorFailed)
        // Same object: offset, total and message the resume rule reads.
        assertSame(priorFailed, after[guid])
        assertSame(other, after["other"])
    }

    @Test fun noPriorEntryMeansNoEntry() {
        val after = LofiPodDownloader.afterStandDown(mapOf(guid to queued), guid, queued, null)
        assertFalse(after.containsKey(guid))
    }

    @Test fun leavesSomeoneElsesStateAlone() {
        // A newer start or a remove() replaced the QUEUED snapshot meanwhile.
        val newer = queued.copy(state = LofiDownload.State.DOWNLOADING)
        val current = mapOf(guid to newer)
        assertSame(current, LofiPodDownloader.afterStandDown(current, guid, queued, priorFailed))
        val removed = emptyMap<String, LofiDownload>()
        assertSame(removed, LofiPodDownloader.afterStandDown(removed, guid, queued, priorFailed))
    }

    @Test fun unhydratedPriorRowRestoresWhatHydrateWouldShow() {
        fun row(state: LofiDownload.State, error: String?) = LofiDownloadEntity(
            guid = guid,
            audioUrl = "lofipod-yt://video/SynthVid001",
            mimeType = "audio/mp4",
            filePath = path,
            state = state.ordinal,
            contentLength = 115_343_360L,
            bytesDownloaded = 47_185_920L,
            errorMessage = error,
            createdAt = 1L,
            updatedAt = 2L,
        )
        val failed = LofiPodDownloader.entryFromRow(row(LofiDownload.State.FAILED, "Couldn't reach YouTube."))
        assertEquals(LofiDownload.State.FAILED, failed.state)
        assertEquals(47_185_920L, failed.bytesDownloaded)
        assertEquals(115_343_360L, failed.contentLength)
        assertEquals("Couldn't reach YouTube.", failed.errorMessage)
        // A row the dead process left QUEUED/DOWNLOADING reads as interrupted.
        val interrupted = LofiPodDownloader.entryFromRow(row(LofiDownload.State.DOWNLOADING, null))
        assertEquals(LofiDownload.State.FAILED, interrupted.state)
        assertEquals("Interrupted on app exit — tap to resume.", interrupted.errorMessage)
        assertEquals(LofiDownload.State.COMPLETED, LofiPodDownloader.entryFromRow(row(LofiDownload.State.COMPLETED, null)).state)
    }
}
