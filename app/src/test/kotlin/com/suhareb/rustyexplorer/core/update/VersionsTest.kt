package com.suhareb.rustyexplorer.core.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionsTest {
    @Test
    fun parsesTagsAndSuffixes() {
        assertEquals(listOf(0, 4, 12), Versions.parse("v0.4.12"))
        assertEquals(listOf(1, 2), Versions.parse("1.2-beta"))
        assertEquals(listOf(3), Versions.parse("3"))
        assertEquals(emptyList<Int>(), Versions.parse("nightly"))
    }

    @Test
    fun comparesNumericallyNotAlphabetically() {
        assertTrue(Versions.isNewer("0.4.12", "0.4.9"))
        assertTrue(Versions.isNewer("v1.0.0", "0.9.99"))
        assertTrue(Versions.isNewer("0.4.1", "0.4"))
        assertFalse(Versions.isNewer("0.4.0", "0.4"))
        assertFalse(Versions.isNewer("0.4.9", "0.4.12"))
        assertEquals(0, Versions.compare("1.0", "1.0.0"))
    }
}
