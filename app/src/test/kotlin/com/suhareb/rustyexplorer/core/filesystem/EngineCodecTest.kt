package com.suhareb.rustyexplorer.core.filesystem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineCodecTest {
    @Test
    fun decodesEntriesAndBuildsIds() {
        val raw = "docs\td\t0\t1000\nreadme.txt\tf\t42\t2000\nlink\tl\t0\t3000\n"
        val list = EngineCodec.decode(raw, "/sdcard/")
        assertEquals(3, list.size)
        assertTrue(list[0].isDirectory)
        assertEquals("/sdcard/docs", list[0].id)
        assertEquals(42L, list[1].size)
        assertTrue(list[2].isSymlink)
        assertFalse(list[2].isDirectory)
    }

    @Test
    fun unescapesSpecialCharacters() {
        assertEquals("a\tb\\c\nd", EngineCodec.unescape("a\\tb\\\\c\\nd"))
    }

    @Test
    fun skipsMalformedLines() {
        assertEquals(0, EngineCodec.decode("broken line\n\n", "/x").size)
    }
}
