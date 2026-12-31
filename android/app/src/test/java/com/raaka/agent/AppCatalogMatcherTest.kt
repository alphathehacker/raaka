package com.raaka.agent

import com.raaka.agent.automation.AppCatalogMatcher
import com.raaka.agent.automation.InstalledAppInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppCatalogMatcherTest {
    private val matcher = AppCatalogMatcher()
    private val sampleApps = listOf(
        InstalledAppInfo("com.android.settings", "Settings"),
        InstalledAppInfo("com.google.android.youtube", "YouTube"),
        InstalledAppInfo("com.whatsapp", "WhatsApp"),
        InstalledAppInfo("com.android.chrome", "Chrome"),
        InstalledAppInfo("com.android.settings", "Settings"), // duplicate
    )

    @Test
    fun filtersDeduplicatesAndSortsApps() {
        val all = matcher.filterApps(sampleApps, null)
        assertEquals(4, all.size)
        assertEquals(listOf("Chrome", "Settings", "WhatsApp", "YouTube"), all.map { it.label })

        val filtered = matcher.filterApps(sampleApps, "you")
        assertEquals(1, filtered.size)
        assertEquals("com.google.android.youtube", filtered.first().packageName)
    }

    @Test
    fun matchesByExactPackageExactLabelAndSubstring() {
        assertEquals("com.whatsapp", matcher.findBestMatch(sampleApps, "com.whatsapp")?.packageName)
        assertEquals("com.android.settings", matcher.findBestMatch(sampleApps, "settings")?.packageName)
        assertEquals("com.google.android.youtube", matcher.findBestMatch(sampleApps, "YouT")?.packageName)
        assertNull(matcher.findBestMatch(sampleApps, "NonExistentAppXYZ"))
    }
}
