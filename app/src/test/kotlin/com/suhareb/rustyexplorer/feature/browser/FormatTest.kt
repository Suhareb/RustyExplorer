package com.suhareb.rustyexplorer.feature.browser

import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun formatsSizes() {
        assertEquals("0 B", formatSize(0, Locale.US))
        assertEquals("1023 B", formatSize(1023, Locale.US))
        assertEquals("1.5 KB", formatSize(1536, Locale.US))
        assertEquals("1.0 MB", formatSize(1024L * 1024, Locale.US))
        assertEquals("2.0 GB", formatSize(2L * 1024 * 1024 * 1024, Locale.US))
    }
}
