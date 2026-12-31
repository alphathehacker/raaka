package com.raaka.agent

import com.raaka.agent.automation.SelectorCandidate
import com.raaka.agent.automation.SelectorMatcher
import com.raaka.agent.automation.SelectorQuery
import com.raaka.agent.automation.UiBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SelectorMatcherTest {

    // Live WhatsApp case (31 Dec 2026): @e4 clickable container carries the
    // bounds+resource, @e6 child TextView carries the searched text.
    private val whatsappContainer = SelectorCandidate(
        index = 4,
        bounds = UiBounds(33, 276, 1047, 408),
        text = "",
        resourceId = "com.whatsapp:id/search_bar_inner_layout",
        clickable = true,
    )
    private val whatsappLabel = SelectorCandidate(
        index = 6,
        bounds = UiBounds(150, 300, 700, 380),
        text = "Ask Meta AI or Search",
        resourceId = "com.whatsapp:id/search_bar_text",
    )

    @Test
    fun whatsAppCasePicksContainerByResourceBoundsNotChildText() {
        val match = SelectorMatcher.bestMatch(
            SelectorQuery(
                bounds = UiBounds(33, 276, 1047, 408),
                text = null,
                resourceId = "com.whatsapp:id/search_bar_inner_layout",
                hintText = "Ask Meta AI or Search",
            ),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(4, match?.candidate?.index)
        assertEquals("resource_bounds", match?.tier)
    }

    @Test
    fun textOnlyPicksTextNode() {
        val match = SelectorMatcher.bestMatch(
            SelectorQuery(text = "Ask Meta AI or Search"),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(6, match?.candidate?.index)
        assertEquals("text_exact", match?.tier)
    }

    @Test
    fun resourceOnlyAndSuffixPickResourceNode() {
        val exact = SelectorMatcher.bestMatch(
            SelectorQuery(resourceId = "com.whatsapp:id/search_bar_inner_layout"),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(4, exact?.candidate?.index)
        assertEquals("resource", exact?.tier)

        val suffix = SelectorMatcher.bestMatch(
            SelectorQuery(resourceId = "search_bar_inner_layout"),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(4, suffix?.candidate?.index)
        assertEquals("resource_suffix", suffix?.tier)
    }

    @Test
    fun boundsOnlyPicksBoundsNode() {
        val match = SelectorMatcher.bestMatch(
            SelectorQuery(bounds = UiBounds(33, 276, 1047, 408)),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(4, match?.candidate?.index)
        assertEquals("bounds", match?.tier)
    }

    @Test
    fun partialAndHintTiersAndNoMatch() {
        val partial = SelectorMatcher.bestMatch(
            SelectorQuery(text = "Meta AI"),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(6, partial?.candidate?.index)
        assertEquals("partial", partial?.tier)

        val hint = SelectorMatcher.bestMatch(
            SelectorQuery(hintText = "Ask Meta AI or Search"),
            listOf(whatsappContainer, whatsappLabel),
        )
        assertEquals(6, hint?.candidate?.index)
        assertEquals("hint_exact", hint?.tier)

        assertNull(
            SelectorMatcher.bestMatch(
                SelectorQuery(text = "Nonexistent label"),
                listOf(whatsappContainer, whatsappLabel),
            ),
        )
        assertNull(SelectorMatcher.bestMatch(SelectorQuery(), listOf(whatsappContainer)))
    }

    @Test
    fun tiesPreferClickableVisibleEnabled() {
        val plain = SelectorCandidate(0, UiBounds(0, 0, 100, 100), text = "Search")
        val clickable = SelectorCandidate(
            1, UiBounds(0, 200, 100, 300), text = "Search", clickable = true,
        )
        val match = SelectorMatcher.bestMatch(
            SelectorQuery(text = "Search"),
            listOf(plain, clickable),
        )
        assertEquals(1, match?.candidate?.index)
    }
}
