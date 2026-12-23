package com.suhareb.rustyexplorer.shizuku

import com.suhareb.rustyexplorer.core.filesystem.EngineCodec
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellOpsTest {
    private fun tmp(): File = Files.createTempDirectory("shellops").toFile().also { it.deleteOnExit() }

    private fun fixture(root: File) {
        File(root, "d/sub").mkdirs()
        File(root, "d/a.txt").writeText("new-a")
        File(root, "d/sub/b.txt").writeText("new-b")
    }

    private fun run(kind: Int, sources: List<File>, dest: File?, conflict: Int = ShellOps.SKIP): ShellCtl {
        val ctl = ShellCtl()
        ShellOps.run(kind, sources.map { it.path }, dest?.path ?: "", conflict, ctl)
        assertTrue(ctl.finished)
        return ctl
    }

    @Test
    fun copiesTreesWithoutTouchingTheSource() {
        val d = tmp(); fixture(d)
        val dst = File(d, "dst").apply { mkdirs() }
        val ctl = run(ShellOps.COPY, listOf(File(d, "d")), dst)
        assertEquals(0, ctl.errorCount())
        assertEquals("new-b", File(dst, "d/sub/b.txt").readText())
        assertTrue(File(d, "d/a.txt").exists())
        assertEquals(10L, ctl.bytesDone.get())
        assertEquals(10L, ctl.bytesTotal.get())
    }

    @Test
    fun conflictPolicies() {
        val d = tmp()
        val src = File(d, "s").apply { mkdirs() }
        val dst = File(d, "d").apply { mkdirs() }
        File(src, "f.txt").writeText("new")
        File(dst, "f.txt").writeText("old")
        run(ShellOps.COPY, listOf(File(src, "f.txt")), dst, ShellOps.SKIP)
        assertEquals("old", File(dst, "f.txt").readText())
        run(ShellOps.COPY, listOf(File(src, "f.txt")), dst, ShellOps.KEEP_BOTH)
        assertEquals("old", File(dst, "f.txt").readText())
        assertEquals("new", File(dst, "f (1).txt").readText())
        run(ShellOps.COPY, listOf(File(src, "f.txt")), dst, ShellOps.REPLACE)
        assertEquals("new", File(dst, "f.txt").readText())
    }

    @Test
    fun foldersCannotGoIntoThemselves() {
        val d = tmp(); fixture(d)
        val inner = File(d, "d/sub")
        assertEquals(1, run(ShellOps.COPY, listOf(File(d, "d")), inner).errorCount())
        assertEquals(1, run(ShellOps.MOVE, listOf(File(d, "d")), inner).errorCount())
        assertTrue(File(d, "d/a.txt").exists())
    }

    @Test
    fun movesAndMerges() {
        val d = tmp()
        val src = File(d, "src"); fixture(src)
        val dst = File(d, "dst").apply { mkdirs() }
        assertEquals(0, run(ShellOps.MOVE, listOf(File(src, "d")), dst).errorCount())
        assertFalse(File(src, "d").exists())
        assertEquals("new-a", File(dst, "d/a.txt").readText())

        val src2 = File(d, "src2"); fixture(src2)
        File(dst, "d/keep.txt").writeText("keep")
        File(dst, "d/a.txt").writeText("old")
        run(ShellOps.MOVE, listOf(File(src2, "d")), dst, ShellOps.REPLACE)
        assertEquals("new-a", File(dst, "d/a.txt").readText())
        assertEquals("keep", File(dst, "d/keep.txt").readText())
        assertFalse(File(src2, "d").exists())
    }

    @Test
    fun moveSkipKeepsBothSidesUntouched() {
        val d = tmp()
        val src = File(d, "s").apply { mkdirs() }
        val dst = File(d, "d").apply { mkdirs() }
        File(src, "f").writeText("s"); File(dst, "f").writeText("d")
        run(ShellOps.MOVE, listOf(File(src, "f")), dst, ShellOps.SKIP)
        assertEquals("s", File(src, "f").readText())
        assertEquals("d", File(dst, "f").readText())
    }

    @Test
    fun deleteRemovesTreesButNeverFollowsLinks() {
        val d = tmp(); fixture(d)
        assertEquals(0, run(ShellOps.DELETE, listOf(File(d, "d")), null).errorCount())
        assertFalse(File(d, "d").exists())

        val real = File(d, "real").apply { mkdirs() }
        File(real, "f").writeText("x")
        Files.createSymbolicLink(File(d, "link").toPath(), real.toPath())
        run(ShellOps.DELETE, listOf(File(d, "link")), null)
        assertFalse(Files.exists(File(d, "link").toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(File(real, "f").exists())
    }

    @Test
    fun copyingSkipsSymlinksWithAWarning() {
        val d = tmp()
        val src = File(d, "src").apply { mkdirs() }
        val dst = File(d, "dst").apply { mkdirs() }
        File(src, "f").writeText("x")
        Files.createSymbolicLink(File(src, "l").toPath(), File(src, "f").toPath())
        val ctl = run(ShellOps.COPY, listOf(src), dst)
        assertTrue(File(dst, "src/f").exists())
        assertFalse(File(dst, "src/l").exists())
        assertTrue(ctl.poll().contains("W\tSkipped symbolic link"))
    }

    @Test
    fun refusesRootsAndBadDestinationsAndUnsupportedKinds() {
        assertEquals(1, run(ShellOps.DELETE, listOf(File("/")), null).errorCount())
        val d = tmp()
        File(d, "f").writeText("x")
        assertEquals(1, run(ShellOps.COPY, listOf(File(d, "f")), File(d, "missing")).errorCount())
        assertEquals(1, run(4, listOf(File(d, "f")), d).errorCount())
    }

    @Test
    fun cancelledJobsDoNothing() {
        val d = tmp(); fixture(d)
        val dst = File(d, "out").apply { mkdirs() }
        val ctl = ShellCtl().apply { cancelled = true }
        ShellOps.run(ShellOps.COPY, listOf(File(d, "d").path), dst.path, ShellOps.SKIP, ctl)
        assertTrue(ctl.finished)
        assertFalse(File(dst, "d").exists())
    }

    @Test
    fun scanCounts() {
        val d = tmp(); fixture(d)
        val ctl = run(ShellOps.SCAN, listOf(File(d, "d")), null)
        assertEquals(2L, ctl.files.get())
        assertEquals(2L, ctl.dirs.get())
        assertEquals(10L, ctl.bytesDone.get())
    }

    @Test
    fun listingUsesTheSharedWireFormat() {
        val d = tmp()
        File(d, "dir").mkdirs()
        File(d, "we\tird.txt").writeText("abc")
        val entries = EngineCodec.decode(ShellOps.encodeList(d), d.path).sortedBy { it.name }
        assertEquals(listOf("dir", "we\tird.txt"), entries.map { it.name })
        assertTrue(entries[0].isDirectory)
        assertEquals(3L, entries[1].size)
    }

    @Test
    fun renameAndNewFolderValidate() {
        val d = tmp()
        File(d, "a").writeText("1"); File(d, "b").writeText("2")
        assertFailure { ShellOps.rename(File(d, "a").path, "b") }
        assertFailure { ShellOps.rename(File(d, "a").path, "x/y") }
        assertFailure { ShellOps.rename(File(d, "a").path, "..") }
        assertTrue(ShellOps.rename(File(d, "a").path, "c").endsWith("/c"))
        assertEquals("2", File(d, "b").readText())
        ShellOps.createFolder(d.path, "new")
        assertFailure { ShellOps.createFolder(d.path, "new") }
    }

    @Test
    fun pollFormatMatchesWhatTheAppParses() {
        val ctl = ShellCtl()
        ctl.finished = true
        ctl.bytesDone.set(5); ctl.bytesTotal.set(10); ctl.files.set(1)
        ctl.err("boom"); ctl.warn("careful")
        val p = EngineCodec.parseOpPoll(ctl.poll())
        assertTrue(p.finished)
        assertEquals(0.5f, p.fraction!!, 0.001f)
        assertEquals(listOf("boom"), p.errors)
        assertEquals(listOf("careful"), p.warnings)
    }

    private fun assertFailure(block: () -> Unit) {
        var failed = false
        try { block() } catch (e: Exception) { failed = true }
        assertTrue("expected an exception", failed)
    }
}
