package com.lofipod.app.data

import com.lofipod.app.bible.BibleCanon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pack covers and pack order (v0.11.10). Reads the bundled assets straight
 * from the module's source tree (unit tests run with the module directory
 * as the working directory).
 */
class KabodArtTest {

    private val assets = File("src/main/assets")

    private fun bookOfPack(feedUrl: String): String {
        val id = feedUrl.removePrefix("kabod://")
        val text = File(assets, "kabod/$id.kabod").readText()
        return Regex("<kabod:bookOfBible>([^<]+)</kabod:bookOfBible>").find(text)?.groupValues?.get(1)
            ?: error("$id has no <kabod:bookOfBible>")
    }

    @Test fun everyBookHasACoverTile() {
        for (book in BibleCanon.BOOKS) {
            val url = KabodArt.coverUrl(book.canonicalName)
                ?: error("no cover for ${book.canonicalName}")
            assertTrue(url.startsWith("file:///android_asset/kabod_art/"))
            val file = File(assets, url.removePrefix("file:///android_asset/"))
            assertTrue("missing ${file.path}", file.isFile && file.length() > 1000)
        }
        assertEquals(66, File(assets, "kabod_art").listFiles()!!.count { it.name.endsWith(".webp") })
    }

    @Test fun everyBookHasADarkCoverForSermonsByBook() {
        for (book in BibleCanon.BOOKS) {
            val url = KabodArt.coverUrl(book.canonicalName, sermonsByBook = true)
                ?: error("no dark cover for ${book.canonicalName}")
            assertTrue(url.startsWith("file:///android_asset/kabod_art_dark/"))
            val file = File(assets, url.removePrefix("file:///android_asset/"))
            assertTrue("missing ${file.path}", file.isFile && file.length() > 1000)
        }
        assertEquals(66, File(assets, "kabod_art_dark").listFiles()!!.count { it.name.endsWith(".webp") })
    }

    @Test fun sermonsByBookIsItsOwnKindWithoutPartNumbers() {
        val kabod = Sources.KABOD_PACKS.map { it.feedUrl }.toSet()
        val books = Sources.SERMONS_BY_BOOK.map { it.feedUrl }.toSet()
        assertTrue("a pack is in both lists", kabod.intersect(books).isEmpty())
        assertTrue("kabod://gospel-of-matthew" in books && "kabod://gospel-of-john" in books)
        assertTrue(Sources.isSermonsByBook("kabod://gospel-of-john"))
        assertTrue(!Sources.isSermonsByBook("kabod://desiringgod-piper-romans"))
        assertTrue(!Sources.showsPartNumbers("gospel-of-matthew"))
        assertTrue(Sources.showsPartNumbers("desiringgod-piper-romans"))
        assertTrue(Sources.showsPartNumbers(null))
        // Both kinds are fetched on launch and named for other screens.
        assertTrue(Sources.ALL.map { it.feedUrl }.containsAll(kabod + books))
    }

    @Test fun packBooksResolveByNameOrAlias() {
        assertEquals("file:///android_asset/kabod_art/matthew.webp", KabodArt.coverUrl("Matthew"))
        assertEquals("file:///android_asset/kabod_art/matthew.webp", KabodArt.coverUrl(" matthew "))
        assertEquals("file:///android_asset/kabod_art/songofsongs.webp", KabodArt.coverUrl("Song of Solomon"))
        assertEquals("file:///android_asset/kabod_art/songofsongs.webp", KabodArt.coverUrl("Song of Songs"))
        assertEquals("file:///android_asset/kabod_art/1john.webp", KabodArt.coverUrl("1 John"))
        assertEquals("file:///android_asset/kabod_art/john.webp", KabodArt.coverUrl("John"))
        assertNull(KabodArt.coverUrl(null))
        assertNull(KabodArt.coverUrl("Not A Book"))
    }

    @Test fun bundledPacksAreInCanonicalOrder() {
        for ((name, list) in listOf("KABOD_PACKS" to Sources.KABOD_PACKS,
                                    "SERMONS_BY_BOOK" to Sources.SERMONS_BY_BOOK)) {
            val orders = list.map { entry ->
                val book = bookOfPack(entry.feedUrl)
                val order = KabodArt.canonOrder(book)
                assertTrue("${entry.feedUrl}: unknown book $book", order in 1..66)
                order
            }
            assertEquals("$name must read Genesis to Revelation", orders.sorted(), orders)
        }
    }
}
