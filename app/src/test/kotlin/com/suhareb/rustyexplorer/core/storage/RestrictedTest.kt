package com.suhareb.rustyexplorer.core.storage

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RestrictedTest {
    @Test
    fun detectsAndroidDataAndObbOnAnyVolume() {
        assertTrue(isRestrictedPath("/storage/emulated/0/Android/data"))
        assertTrue(isRestrictedPath("/storage/emulated/0/Android/data/com.example/files"))
        assertTrue(isRestrictedPath("/storage/ABCD-1234/Android/obb/com.example"))
        assertTrue(isRestrictedPath("/sdcard/Android/obb"))
    }

    @Test
    fun leavesEverythingElseAlone() {
        assertFalse(isRestrictedPath("/storage/emulated/0/Android"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Download"))
        assertFalse(isRestrictedPath("/storage/emulated/0/MyAndroid/data"))
        assertFalse(isRestrictedPath("/storage/emulated/0/Android/database"))
        assertFalse(isRestrictedPath("/data/data/com.example")) // private app data is deliberately not offered
    }
}
