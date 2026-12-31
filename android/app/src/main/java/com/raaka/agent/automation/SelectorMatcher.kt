package com.raaka.agent.automation

/**
 * Tiered selector matching for tap/type target resolution (pure, JVM-testable).
 *
 * Root cause this fixes (live, 31 Dec 2026): tap_element text=
 * "Ask Meta AI or Search" resolved in the tree to the clickable container
 * @e4 (resource search_bar_inner_layout, bounds 33,276-1047,408, text empty),
 * but the live-node lookup then required bounds AND resource AND the original
 * text to all match ONE node. The text lives on a child TextView (@e6) with
 * different bounds/resource, so no node matched, the cursor never moved and
 * no gesture was attempted. Coordinate tap at the same center worked.
 *
 * Matching is therefore scored, never all-or-nothing:
 *   resource+bounds exact > bounds exact > resource exact >
 *   text/description exact > hint exact > partial (contains).
 * Ties prefer clickable/editable, visible, enabled nodes.
 */
data class SelectorQuery(
    val bounds: UiBounds? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val resourceId: String? = null,
    /** Original user selector kept only as a low-tier fallback hint. */
    val hintText: String? = null,
) {
    val hasSelector: Boolean
        get() = bounds != null || !text.isNullOrBlank() ||
            !contentDescription.isNullOrBlank() || !resourceId.isNullOrBlank() ||
            !hintText.isNullOrBlank()
}

data class SelectorCandidate(
    val index: Int,
    val bounds: UiBounds?,
    val text: String = "",
    val contentDescription: String = "",
    val resourceId: String = "",
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
)

data class SelectorMatch(
    val candidate: SelectorCandidate,
    val tier: String,
    val score: Int,
)

object SelectorMatcher {

    /** Best match for [query] among [candidates], or null if nothing scores. */
    fun bestMatch(query: SelectorQuery, candidates: List<SelectorCandidate>): SelectorMatch? {
        if (!query.hasSelector) return null
        return candidates
            .mapNotNull { candidate -> score(query, candidate)?.let { (tier, points) -> SelectorMatch(candidate, tier, points) } }
            .maxWithOrNull(
                compareBy<SelectorMatch> { it.score }
                    .thenBy { if (it.candidate.clickable || it.candidate.editable) 1 else 0 }
                    .thenBy { if (it.candidate.visible) 1 else 0 }
                    .thenBy { if (it.candidate.enabled) 1 else 0 }
                    // Smaller area wins remaining ties (inner control over wrapper).
                    .thenBy { -(it.candidate.bounds?.let { b -> b.width.toLong() * b.height } ?: Long.MAX_VALUE) }
                    .thenBy { -it.candidate.index },
            )
    }

    /** (tier, score) for one candidate, or null when no selector matches it. */
    fun score(query: SelectorQuery, candidate: SelectorCandidate): Pair<String, Int>? {
        val boundsExact = query.bounds != null && candidate.bounds == query.bounds
        val resourceExact = !query.resourceId.isNullOrBlank() &&
            candidate.resourceId.isNotBlank() && candidate.resourceId == query.resourceId
        val resourceSuffix = !resourceExact && !query.resourceId.isNullOrBlank() &&
            candidate.resourceId.isNotBlank() &&
            (candidate.resourceId.endsWith("/" + query.resourceId) ||
                query.resourceId.endsWith("/" + candidate.resourceId))
        val textExact = exact(query.text, candidate.text) ||
            exact(query.contentDescription, candidate.contentDescription)
        val hintExact = exact(query.hintText, candidate.text) ||
            exact(query.hintText, candidate.contentDescription)
        val partial = partial(query.text, candidate.text) ||
            partial(query.contentDescription, candidate.contentDescription) ||
            partial(query.hintText, candidate.text) ||
            partial(query.hintText, candidate.contentDescription)

        // Base tier by strongest identity signal; weaker extra matches only
        // add small bonuses that cannot cross into the next tier.
        val (tier, base) = when {
            boundsExact && (resourceExact || resourceSuffix) -> "resource_bounds" to 100
            boundsExact -> "bounds" to 90
            resourceExact -> "resource" to 80
            resourceSuffix -> "resource_suffix" to 75
            textExact -> "text_exact" to 70
            hintExact -> "hint_exact" to 65
            partial -> "partial" to 60
            else -> return null
        }
        var bonus = 0
        if (textExact && tier != "text_exact") bonus += 3
        if (hintExact && tier != "hint_exact") bonus += 2
        if (partial && tier != "partial") bonus += 1
        return tier to base + bonus
    }

    private fun exact(selector: String?, value: String): Boolean =
        !selector.isNullOrBlank() && value.isNotBlank() &&
            value.trim().equals(selector.trim(), ignoreCase = true)

    private fun partial(selector: String?, value: String): Boolean {
        if (selector.isNullOrBlank() || value.isBlank()) return false
        val needle = selector.trim()
        val haystack = value.trim()
        if (haystack.equals(needle, ignoreCase = true)) return false // exact, not partial
        return haystack.contains(needle, ignoreCase = true) ||
            needle.contains(haystack, ignoreCase = true)
    }
}
