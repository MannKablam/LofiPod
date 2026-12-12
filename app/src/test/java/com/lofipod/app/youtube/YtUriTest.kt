package com.lofipod.app.youtube

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class YtUriTest {
    @Test fun roundTripsCaseSensitiveIds() {
        val id = "vzbOCSi_uRI"
        val url = YtUri.audioUrl(id)
        assertEquals("lofipod-yt://video/vzbOCSi_uRI", url)
        assertEquals(id, YtUri.videoIdOf(url))
        assertEquals("yt:vzbOCSi_uRI", YtUri.guid(id))
        assertEquals(id, YtUri.videoIdOfGuid("yt:vzbOCSi_uRI"))
    }

    @Test fun rejectsForeignUrls() {
        assertNull(YtUri.videoIdOf("https://www.youtube.com/watch?v=vzbOCSi_uRI"))
        assertNull(YtUri.videoIdOf("lofipod-yt://video/short"))
        assertNull(YtUri.videoIdOf("lofipod://note/abc"))
        assertNull(YtUri.videoIdOf(null))
        assertNull(YtUri.videoIdOfGuid("still-hos-1"))
        assertFalse(YtUri.isYouTube("https://audio.desiringgod.org/x.mp3"))
    }

    @Test fun remoteStreamSchemes() {
        assertTrue(isRemoteStreamScheme("https"))
        assertTrue(isRemoteStreamScheme("HTTP"))
        assertTrue(isRemoteStreamScheme("lofipod-yt"))
        assertFalse(isRemoteStreamScheme("file"))
        assertFalse(isRemoteStreamScheme("content"))
        assertFalse(isRemoteStreamScheme(null))
        assertTrue(isRemoteStreamUrl("lofipod-yt://video/vzbOCSi_uRI"))
        assertFalse(isRemoteStreamUrl("file:///data/x.bin"))
    }
}
