package com.lofipod.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Calvary Chapel Modesto's Sunday feeds link a dead web server; the files
 * live in the church's DigitalOcean bucket. Every case below is a real link
 * from podcastam.xml / podcast.xml (2026-12-13), with the bucket key the
 * full listing showed for it.
 */
class AudioUrlFixupsTest {

    private val base = AudioUrlFixups.CCM_AUDIO_BASE

    @Test
    fun theCommonMp3FolderMapsToTheBucket() {
        assertEquals(base + "sm1476.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sm1476.mp3"))
        assertEquals(base + "sn3538.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sn3538.mp3"))
        assertEquals(base + "sp0687.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sp0687.mp3"))
        assertEquals(base + "sp0683.mp3", AudioUrlFixups.fix("https://www.ccmodesto.com/mp3/sp0683.mp3"))
    }

    @Test
    fun fiveDigitNamesLoseTheirLeadingZero() {
        assertEquals(base + "sm1098.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/am/sm01098.mp3"))
        assertEquals(base + "sm1113.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/am/sm1113.mp3"))
    }

    @Test
    fun theOtherOldHostsAndTheSiteRootMapToo() {
        assertEquals(base + "sp0445.mp3", AudioUrlFixups.fix("http://media04.ccmodesto.com/sp0445.mp3"))
        assertEquals(base + "sp0444.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/sp0444.mp3"))
        assertEquals(base + "sm1476.mp3", AudioUrlFixups.fix("http://ccmodesto.com/mp3/SM1476.mp3"))
        assertEquals(base + "sm1476.mp3", AudioUrlFixups.fix("  http://www.ccmodesto.com/mp3/sm1476.mp3?x=1 "))
    }

    @Test
    fun damianKylesGoneSermonPlaysFromItsArchiveCopy() {
        // sm1445, "No Condemnation -- Romans 8:33-34" (2018), is in the
        // church's bucket under no name; the Internet Archive's crawl of
        // the Sunday Morning feed kept it.
        assertEquals(
            "https://archive.org/download/calvary-chapel-modesto-195462/" +
                "2018-08-06-No-Condemnation-Romans-833-34-Damian-Kyle-50160425.mp3",
            AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sm1445.mp3"),
        )
    }

    @Test
    fun goneGuestSermonsAreNotRoutedToTheArchive() {
        // Guest files that also survive in that crawl stay on the church's
        // own (dead) path: user direction, skip guest pastors.
        assertEquals(base + "sp0565.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sp0565.mp3"))
        assertEquals(base + "sp0562.mp3", AudioUrlFixups.fix("http://www.ccmodesto.com/mp3/sp0562.mp3"))
    }

    @Test
    fun linksThatAlreadyWorkOrAreNotOldAudioAreUntouched() {
        val urls = listOf(
            base + "sm1766.mp3",
            "https://ccmodesto.sfo2.digitaloceanspaces.com/2021/01/12100214/sm1445.mp3",
            "https://ccmodesto.com?enmse_mid=1815",
            "https://www.ccmodesto.com/podcast/podcast-cc.jpg",
            "http://www.ccmodesto.com/mp3/notes.mp3",
            "http://www.ccmodesto.com/mp3/sm12345.mp3",
            "http://notccmodesto.com/mp3/sm1476.mp3",
            "https://example.com/mp3/sm1476.mp3",
            "lofipod-yt://video/abc",
        )
        for (u in urls) assertSame(u, AudioUrlFixups.fix(u))
    }
}
