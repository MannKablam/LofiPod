package com.lofipod.app.data

/**
 * Rewrites for audio links a source still publishes but whose host no longer
 * serves them. Pure string work, so it is safe to call on every play, every
 * download and every parsed or cached episode; a URL that no rule matches
 * comes back as the same instance.
 *
 * Calvary Chapel Modesto (checked 2026-12-13). The church's two frozen
 * Sunday feeds (podcastam.xml / podcast.xml, 2006-2019, 1,093 items) link
 * every sermon on its old web server, in four shapes:
 *   http://www.ccmodesto.com/mp3/sm1476.mp3      (994 items)
 *   http://www.ccmodesto.com/am/sm01098.mp3      (61; 46 with a 5-digit number)
 *   http://media04.ccmodesto.com/sp0445.mp3      (25)
 *   http://www.ccmodesto.com/sp0444.mp3          (12), plus one https /mp3/
 * Those return 404 now, and they are cleartext, which Android refuses
 * anyway. The church moved its audio to a DigitalOcean Spaces bucket:
 * every file lives at `mp3/<name>` there, and the 5-digit names lost their
 * leading zero (sm01098 -> sm1098). Checked against a full listing of the
 * bucket: 1,013 of the 1,093 links resolve this way. The other 80 (79 guest
 * "sp" files from 2008-2015 and sm1445) are in the bucket under no name at
 * all, so they rewrite to a link that still 404s, no worse than before.
 * Damian Kyle's sm1445 survives in the Internet Archive's crawl of the
 * Sunday Morning feed and plays from there ([CCM_ARCHIVED]). The 79 gone
 * guest files are hidden instead ([HiddenEpisodes]; user direction,
 * 2026-12-13: skip guest pastors), even the 40 that crawl also kept.
 *
 * The cached feed matters as much as the parse: these feeds never change,
 * so a refresh answers 304 / same-hash and the app keeps the copy it parsed
 * long ago, and queue entries, playback states and download rows carry
 * their own snapshot of the URL. So the rule is applied at the parse, on
 * the disk-cache decode, and again where a URL becomes a player item or a
 * download request.
 */
object AudioUrlFixups {

    const val CCM_AUDIO_BASE = "https://ccmodesto.sfo2.digitaloceanspaces.com/mp3/"

    /** Old CCM web-server audio link: host, any folder, `sm|sn|sp` + 4 digits
     *  (optionally with a leading zero), `.mp3`, optional query/fragment. */
    private val CCM_OLD = Regex(
        "^https?://(?:www\\.|media04\\.)?ccmodesto\\.com/(?:[^?#]*/)?(s[mnp])0?(\\d{4})\\.mp3(?:[?#].*)?$",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Files gone from the church's bucket whose copy lives elsewhere, keyed
     * by bucket name. Internet Archive item calvary-chapel-modesto-195462 is
     * a 2017-2021 crawl of the Sunday Morning feed (the church's own files:
     * byte-identical wherever both exist); its download URL redirects to a
     * storage node that serves audio/mpeg with byte ranges. Checked
     * 2026-12-13: 21,106,210 bytes, ID3 "No Condemnation -- Romans 8:33,34",
     * Damian Kyle.
     */
    private val CCM_ARCHIVED = mapOf(
        "sm1445" to "https://archive.org/download/calvary-chapel-modesto-195462/" +
            "2018-08-06-No-Condemnation-Romans-833-34-Damian-Kyle-50160425.mp3",
    )

    fun fix(url: String): String {
        // Cheap gate first: this runs over every episode of every feed.
        if (!url.contains("ccmodesto.com", ignoreCase = true)) return url
        val m = CCM_OLD.matchEntire(url.trim()) ?: return url
        val (prefix, digits) = m.destructured
        val name = prefix.lowercase() + digits
        return CCM_ARCHIVED[name] ?: (CCM_AUDIO_BASE + name + ".mp3")
    }
}
