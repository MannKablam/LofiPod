package com.lofipod.app.data

import com.lofipod.app.data.model.Podcast

/**
 * Episodes a built-in source still publishes that the app hides, keyed by
 * feed and by guid (the feeds below are frozen, so their guids never move).
 * Applied with the canon's other source overrides
 * ([PodcastRepository]'s applySourceOverrides: every fetch, every
 * 304/same-hash revalidation and the disk hydrate), so a copy cached before
 * the item was hidden loses it too. At startup [ALL_GUIDS] also clears the
 * rows other tables hold for them (Canon Browse passage rows, queue
 * entries, episode_state rows with no listening), and the last-played
 * restore skips them.
 *
 * Calvary Chapel Modesto, Sunday Morning and Sunday Evening (2026-12-13):
 * guest and associate speakers' messages from 2008-2015 whose audio is gone
 * from the church's storage under any name (a full listing of its bucket),
 * so they could only ever fail with a 404. 40 of the morning ones survive
 * in the Internet Archive's crawl of that feed, but the user's direction was
 * to skip guest pastors, so they are hidden rather than re-pointed. The one
 * gone non-guest file, Damian Kyle's sm1445, plays from that crawl instead
 * ([AudioUrlFixups]). Comments give each guid's file and speaker.
 */
object HiddenEpisodes {

    private const val CCM_SUNDAY_MORNING = "https://www.ccmodesto.com/podcast/podcastam.xml"
    private const val CCM_SUNDAY_EVENING = "https://www.ccmodesto.com/podcast/podcast.xml"

    private val CCM_MORNING_GONE_GUESTS = setOf(
        "F196093E-148B-4F68-8995-B9C999ADA6FC", // sp0421 Matt Phillips
        "BD14C560-7CB6-4D6C-A026-142007B9143D", // sp0433 Eric Britt
        "E62E2758-8557-4F50-BA6C-84DE50758333", // sp0436 Eric Britt
        "A75A3670-ACA6-4927-B15D-82012814F030", // sp0437 Eric Britt
        "4F7EB899-5F9A-43B1-9394-C8E2D4D117D3", // sp0446 Eric Britt
        "C0F06E89-7BE3-4FE3-91A8-5E9F006C04FC", // sp0453 Eric Britt
        "4D1241E7-1F71-4A3C-9D20-499560B7EE35", // sp0455 David Burdick
        "B65C0410-D1DB-4481-9092-7D91934E62DA", // sp0458 Jonathan Kehler
        "7A710096-96FB-4E4F-B9B0-9025AFCA7D8B", // sp0463 David Burdick
        "C25ABDCD-75C3-415B-85C6-34D8A3836B6E", // sp0466 Eric Britt
        "5F5CB23A-DA77-43B1-8299-B2A9EDFA562D", // sp0469 David Burdick
        "CE484609-844A-409F-96F4-BFC0E2CF1372", // sp0471 Matt Phillips
        "57992D6D-34A9-40F1-A90C-421F174B2E05", // sp0473 Matt Phillips
        "C2080336-2A9F-43F3-A987-C9EDB2C99B42", // sp0477 Matt Phillips
        "9465CF45-23FC-4ABC-87CA-9CA9DA946F76", // sp0479 Matt Phillips
        "B3BEF64D-E8A4-4D68-87E2-40B813BD5C68", // sp0483 Jonathan Kehler
        "D6367709-7C2A-47C2-BD6C-184A4822668C", // sp0488 Jonathan Kehler
        "3E26134B-6E6F-4797-A71F-9087FE40AB67", // sp0490 Jonathan Kehler
        "D2C785A2-DE1F-4F57-BE90-2C51DFDAE4EC", // sp0492 Matt Phillips
        "755D1948-9E14-439A-BBC6-9AAAF1AC8DBB", // sp0498 Matt Kehler
        "987F26D1-9C61-49DF-9585-AE29B024DF87", // sp0501 Matt Phillips
        "11380A79-414E-43CA-A6C0-E0BD4135EEF6", // sp0504 Jonathan Kehler
        "CB70B540-5612-4489-BC0A-A42A4B36A7DA", // sp0506 Matt Phillips
        "E1DF7692-D28B-4FA5-9400-262499689DDB", // sp0508 Franz Bischof
        "3D964E14-EB24-4783-9512-748369B13E0E", // sp0510 David Burdick
        "DE424CA1-13F7-49C4-B30E-A065EC1DB67B", // sp0512 Matt Phillips
        "CA3291B3-DB1C-46B2-92E4-7C865D43151C", // sp0518 David Burdick
        "3948054F-DEFF-40C7-A7EA-A7832A99315A", // sp0520 Jonathan Kehler
        "CB218E24-73F2-4897-870B-93C4C4CEBCA5", // sp0525 David Burdick
        "C26F7537-C4D9-404C-9F8C-9C1DDF97FA20", // sp0527 David Burdick
        "FB4EC561-E88F-4AC6-A661-E905D3551271", // sp0530 David Burdick
        "8710A24E-1B19-47D5-A2A1-EC14B798F045", // sp0535 David Burdick
        "6E139852-465B-4E2C-B7DB-9805489F29A2", // sp0537 K.P. Yohannan
        "B8C9CCCE-C667-429F-8971-A6E3441323D1", // sp0539 Jonathan Kehler
        "29CA1474-6337-42CC-A289-956D0CC788D9", // sp0541 David Burdick
        "764ED4BC-F3A4-489A-BB3B-A1CC1578E40E", // sp0543 Matt Phillips
        "3777E2A0-3306-4C21-914F-5A99F33044DD", // sp0545 Matt Phillips
        "5AA5C262-B12E-4CF3-8AC6-1B819AF61AA1", // sp0550 David Burdick
        "6CFCBBF4-A17E-4C86-9C4B-9489FB686C05", // sp0554 David Burdick
        "451BF1BB-B3A0-4AB8-A82B-B3E6C43EE3E6", // sp0556 David Burdick
        "36C5DC6E-43B2-4355-9C2B-37CC48A642C7", // sp0558 David Burdick
        "7C633091-0E8A-4FB8-BDDC-116BE4484BDA", // sp0560 David Burdick
        "8363F8C2-F104-47E8-A6A1-7221FE090286", // sp0562 Matt Phillips
        "49133272-4C14-41F1-93E0-3045C97CEE94", // sp0565 David Burdick
    )

    private val CCM_EVENING_GONE_GUESTS = setOf(
        "78A50A5D-290E-4DD7-B291-084124E7344F", // sp0395 Matt Phillips
        "2C03638C-D5FA-4E7F-9E6A-5F835989C3D7", // sp0400 Tom Hindman
        "D3A07F82-4E1A-4745-B547-283DB66F388E", // sp0406 Eric Britt
        "FDF5036D-794D-4BC9-A1AC-3266E017426C", // sp0408 Matt Kehler
        "57765A90-8267-4740-8336-9F6BAC781581", // sp0409 Matt Phillips
        "BE4045A0-6AE1-45C3-B870-F1B27057FEE5", // sp0410 Eric Britt
        "A6A1EA9F-3C73-49D7-998A-7C3993FB9D5B", // sp0431 David Burdick
        "776AC2E7-BE6E-4C1E-8A0A-BCAAC9E47F3D", // sp0434 Matt Phillips
        "E0501637-F28D-4205-B396-329CE6751CBB", // sp0435 Matt Phillips
        "EF81ADA0-7B70-4B38-B011-916C99111135", // sp0439 Eric Britt
        "1FFC7224-43B3-4C86-9687-27D3270282B8", // sp0441 Matt Kehler
        "45737831-0568-4AA4-8442-E7BB50F898DE", // sp0447 Jonathan Kehler
        "3A576EF3-772A-4FFF-A863-65A7C0DD67C8", // sp0454 Eric Britt
        "1A3A6F41-B012-4044-9657-C1189949509F", // sp0456 Matt Kehler
        "06547D82-D31D-46BB-BCCA-A97ACFDB9838", // sp0459 Matt Phillips
        "0D857CC2-87CA-482F-8439-6AF718D7337D", // sp0462 Eric Britt
        "FA005144-953B-4CFE-9256-00C015D22A39", // sp0464 Johnathan Kehler
        "38B3B3AE-FDF3-4FFC-9C5A-EA1619E3D36A", // sp0467 Franz Bischof
        "E6DC63A8-064A-4AB7-BE9E-13F22BC6ED11", // sp0470 Jonathan Kehler
        "858B0CAC-722A-4A2A-B29C-0A79AC476119", // sp0474 Jonathan Kehler
        "FBE83D8F-DE9C-4D68-85E6-0CD5F09AF2B5", // sp0478 Matt Kehler
        "A5E4F6F5-3B50-4996-92EE-B5FD13467015", // sp0484 Matt Kehler
        "10990A50-EDFA-4899-B1AA-FC0D44A839D2", // sp0487 Matt Kehler
        "B24AEBF8-A1D8-4AAA-9428-651C4AA8A6A0", // sp0491 Franz Bischof
        "F2C93411-04F8-48C3-A78A-215857EFEF52", // sp0502 Jonathan Kehler
        "695A0B00-22C0-4245-81CC-B5F4A8463589", // sp0509 David Burdick
        "E24B5957-C55C-4044-BA81-6BC1245128D2", // sp0521 David Burdick
        "0E1A41FF-F631-4B63-BDF4-877972AE6EE8", // sp0523 Matt Phillips
        "492B7A03-604C-4EFD-8D25-1188AA2837AB", // sp0528 Matt Kehler
        "F5121921-F618-468F-AB4A-F92E9F0D59F3", // sp0531 Matt Phillips
        "1F0833B9-EDF4-47EF-B115-9065C0DC5E68", // sp0542 Matt Kehler
        "A9C1CCC7-4B1D-4514-85ED-D672CDF364C1", // sp0544 Franz Bischof
        "FFBA247D-069C-4601-81F3-E2F42EB22DDB", // sp0555 Matt Phillips
        "57A4D08E-CA29-4662-B13C-8FC5186C2EB9", // sp0559 Matt Phillips
        "6F6D22A7-1FF5-4C56-9FD0-E616F1226E30", // sp0563 Franz Bischof
    )

    private val BY_FEED: Map<String, Set<String>> = mapOf(
        CCM_SUNDAY_MORNING to CCM_MORNING_GONE_GUESTS,
        CCM_SUNDAY_EVENING to CCM_EVENING_GONE_GUESTS,
    )

    /** Every hidden guid, for clearing rows other tables hold for them. */
    val ALL_GUIDS: Set<String> = BY_FEED.values.flatten().toSet()

    fun isHidden(feedUrl: String, guid: String): Boolean =
        BY_FEED[feedUrl]?.contains(guid) == true

    /** [pod] without its hidden episodes; the same instance when it has none. */
    fun filter(pod: Podcast): Podcast {
        val hidden = BY_FEED[pod.feedUrl] ?: return pod
        if (pod.episodes.none { it.guid in hidden }) return pod
        return pod.copy(episodes = pod.episodes.filterNot { it.guid in hidden })
    }
}
