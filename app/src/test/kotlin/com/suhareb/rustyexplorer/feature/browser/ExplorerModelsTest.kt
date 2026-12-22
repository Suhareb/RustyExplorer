package com.suhareb.rustyexplorer.feature.browser

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import com.suhareb.rustyexplorer.core.storage.StorageEntry
import com.suhareb.rustyexplorer.data.StorageRoot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExplorerModelsTest {
    private fun file(name: String, size: Long = 0, mod: Long = 0) =
        StorageEntry(name, "/x/$name", isDirectory = false, size = size, modifiedMillis = mod)

    private fun dir(name: String) = StorageEntry(name, "/x/$name", isDirectory = true)

    private val sample = listOf(file("b.txt", 5, 30), dir("Zeta"), file("A.png", 50, 10), dir("alpha"), file("c.zip", 1, 20))

    @Test
    fun sortsByNameFoldersFirst() {
        val names = sortEntries(sample, SortSpec()).map { it.name }
        assertEquals(listOf("alpha", "Zeta", "A.png", "b.txt", "c.zip"), names)
    }

    @Test
    fun descendingKeepsFoldersOnTop() {
        val names = sortEntries(sample, SortSpec(ascending = false)).map { it.name }
        assertEquals(listOf("Zeta", "alpha", "c.zip", "b.txt", "A.png"), names)
    }

    @Test
    fun foldersFirstCanBeTurnedOff() {
        val names = sortEntries(sample, SortSpec(field = SortField.SIZE, foldersFirst = false)).map { it.name }
        assertEquals(listOf("alpha", "Zeta", "c.zip", "b.txt", "A.png"), names)
    }

    @Test
    fun sortsByDateAndType() {
        val byDate = sortEntries(sample.filter { !it.isDirectory }, SortSpec(SortField.DATE)).map { it.name }
        assertEquals(listOf("A.png", "c.zip", "b.txt"), byDate)
        val byType = sortEntries(sample.filter { !it.isDirectory }, SortSpec(SortField.TYPE)).map { it.name }
        assertEquals(listOf("A.png", "b.txt", "c.zip"), byType)
    }

    @Test
    fun hiddenFilesAreFilteredWhenAsked() {
        val tab = TabState(1, crumbs = listOf(Crumb("r", "/r")), listing = listOf(file(".secret"), file("shown")), loading = false)
        assertEquals(listOf("shown"), visibleEntries(tab, showHidden = false, sort = SortSpec()).map { it.name })
        assertEquals(2, visibleEntries(tab, showHidden = true, sort = SortSpec()).size)
    }

    @Test
    fun categoriesByExtension() {
        assertEquals(FileCategory.IMAGES, FileCategory.of("IMG_1.JPG"))
        assertEquals(FileCategory.ARCHIVES, FileCategory.of("a.tar.gz"))
        assertNull(FileCategory.of("README"))
        assertEquals("", extensionOf("README"))
    }

    @Test
    fun crumbsStartAtTheMatchingVolume() {
        val roots = listOf(
            StorageRoot("Internal storage", "/storage/emulated/0", 100, 50),
            StorageRoot("SD card", "/storage/ABCD-1234", 100, 50),
        )
        val c = crumbsFor("/storage/emulated/0/Download/pics", roots)
        assertEquals(listOf("Internal storage", "Download", "pics"), c.map { it.label })
        assertEquals("/storage/emulated/0/Download", c[1].location)
        assertEquals(1, crumbsFor("/storage/ABCD-1234", roots).size)
        assertEquals("elsewhere", crumbsFor("/data/elsewhere", roots).single().label)
    }

    @Test
    fun parsesJobPolls() {
        val raw = "H\t1\t0\t10\t20\t3\t2\t1\t/a/b\\tc\nE\tfailed: x\nW\tskipped link\n"
        val p = EngineCodec.parseOpPoll(raw)
        assertTrue(p.finished)
        assertFalse(p.cancelled)
        assertEquals(0.5f, p.fraction!!, 0.001f)
        assertEquals("/a/b\tc", p.current)
        assertEquals(listOf("failed: x"), p.errors)
        assertEquals(listOf("skipped link"), p.warnings)
        assertEquals(1L, p.skipped)
    }

    @Test
    fun parsesSearchPolls() {
        val b = EngineCodec.parseSearchPoll("H\t0\t42\n/s/a.txt\tf\t7\t9\n/s/dir\td\t0\t1\n")
        assertFalse(b.done)
        assertEquals(42L, b.scanned)
        assertEquals(listOf("a.txt", "dir"), b.hits.map { it.name })
        assertTrue(b.hits[1].isDirectory)
    }

    @Test
    fun pathListsRoundTrip() {
        val paths = listOf("/a/b", "/weird\nname\\x")
        val joined = EngineCodec.joinPaths(paths)
        assertEquals(paths, joined.split('\n').map { EngineCodec.unescape(it) })
    }
}
