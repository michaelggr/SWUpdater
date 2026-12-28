package com.swupdater.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VersionCompareTest {

    @Test
    fun compareVersionsHandlesNumericSegments() {
        assertTrue(AppInfoUtil.isNewerVersion("2.8.3", "2.7.3"))
        assertTrue(AppInfoUtil.isNewerVersion("2.10.0", "2.9.9"))
        assertFalse(AppInfoUtil.isNewerVersion("2.7.3", "2.8.3"))
        assertEquals(0, AppInfoUtil.compareVersions("2.8.3", "2.8.3"))
        assertEquals(0, AppInfoUtil.compareVersions("2.8", "2.8.0"))
    }
}
