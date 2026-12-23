package com.suhareb.rustyexplorer.feature.browser

import com.suhareb.rustyexplorer.core.filesystem.ArchiveItem
import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Phase3ModelsTest {
    private fun item(path: String, dir: Boolean = false, size: Long = 0) =
        ArchiveItem(path, path.substringAfterLast('/'), dir, size, 0, 0)

    private val entries = listOf(
        item("pics", dir = true),
        item("pics/a.txt", size = 5),
        item("pics/sub/b.txt", size = 6),
        item("pics/sub/deep/c.txt", size = 7),
        item("solo.txt", size = 4),
        item("loose/only.txt", size = 1),
    )

    @Test
    fun archiveTopLevelListsFoldersFirstAndSynthesizesMissingOnes() {
        val top = archiveChildren(entries, "")
        assertEquals(listOf("loose", "pics", "solo.txt"), top.map { it.name })
        assertTrue(top[0].isDirectory && top[1].isDirectory)
        assertEquals(18L, top[1].size) // 5 + 6 + 7 inside pics
    }

    @Test
    fun archiveFolderNavigation() {
        val pics = archiveChildren(entries, "pics")
        assertEquals(listOf("sub", "a.txt"), pics.map { it.name })
        assertEquals("pics/sub", pics[0].path)
        assertEquals(listOf("deep", "b.txt"), archiveChildren(entries, "pics/sub").map { it.name })
        assertTrue(archiveChildren(entries, "nope").isEmpty())
    }

    @Test
    fun archiveNames() {
        assertTrue(isArchiveName("Photos.ZIP"))
        assertTrue(isArchiveName("x.tar.gz"))
        assertTrue(isArchiveName("x.7z"))
        assertFalse(isArchiveName("x.rar"))
        assertEquals("backup", archiveStem("backup.tar.gz"))
        assertEquals("photos", archiveStem("photos.zip"))
        assertEquals("noext", archiveStem("noext"))
    }

    @Test
    fun previewKinds() {
        assertEquals(PreviewKind.IMAGE, previewKindOf("a.PNG"))
        assertEquals(PreviewKind.VIDEO, previewKindOf("a.mp4"))
        assertEquals(PreviewKind.AUDIO, previewKindOf("a.flac"))
        assertEquals(PreviewKind.PDF, previewKindOf("a.pdf"))
        assertEquals(PreviewKind.TEXT, previewKindOf("main.kt"))
        assertNull(previewKindOf("a.apk"))
        assertNull(previewKindOf("README"))
    }

    @Test
    fun searchCriteria() {
        assertFalse(SearchSpec().hasCriteria)
        assertFalse(SearchSpec(query = "  ").hasCriteria)
        assertTrue(SearchSpec(query = "a").hasCriteria)
        assertTrue(SearchSpec(minSize = 1).hasCriteria)
        assertTrue(SearchSpec(withinDays = 7).hasCriteria)
        assertTrue(SearchSpec(extensions = setOf("png")).hasCriteria)
    }

    @Test
    fun parsesArchiveListing() {
        val l = EngineCodec.parseArchiveList("pics\td\t0\t0\t0\npics/a\\tb.txt\tf\t5\t3\t1000\n")
        assertEquals(2, l.size)
        assertTrue(l[0].isDirectory)
        assertEquals("pics/a\tb.txt", l[1].path)
        assertEquals("a\tb.txt", l[1].name)
        assertEquals(3L, l[1].compressed)
    }

    @Test
    fun parsesDuplicatePolls() {
        val b = EngineCodec.parseDupePoll("H\t1\t120\t1\t1\t30\nG\t10\tabc\t/a/x\t/a/y\n")
        assertTrue(b.done)
        assertEquals(120L, b.scanned)
        assertEquals(30L, b.wastedBytes)
        assertEquals(listOf("/a/x", "/a/y"), b.groups.single().paths)
        assertEquals(10L, b.groups.single().size)
    }

    @Test
    fun parsesAnalyzePolls() {
        val b = EngineCodec.parseAnalyzePoll("H\t0\nC\tImages\t2\t150\nC\tOther\t1\t5\n")
        assertFalse(b.done)
        assertEquals(listOf("Images", "Other"), b.stats.map { it.name })
        assertEquals(150L, b.stats[0].bytes)
    }
}
