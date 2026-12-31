package com.raaka.agent.automation

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Collections
import java.util.IdentityHashMap

@Serializable
data class UiBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = left + width / 2
    val centerY: Int get() = top + height / 2
}

@Serializable
data class UiNodeSnapshot(
    @SerialName("element_id") val elementId: String,
    @SerialName("parent_id") val parentId: String? = null,
    @SerialName("child_ids") val childIds: List<String> = emptyList(),
    @SerialName("class_name") val className: String = "",
    val text: String = "",
    @SerialName("content_description") val contentDescription: String = "",
    @SerialName("resource_id") val resourceId: String = "",
    val bounds: UiBounds = UiBounds(0, 0, 0, 0),
    val clickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val focused: Boolean = false,
    @SerialName("is_password") val isPassword: Boolean = false,
    @SerialName("is_redacted") val isRedacted: Boolean = false,
    val depth: Int = 0,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("element_id", elementId)
        parentId?.let { put("parent_id", it) }
        if (childIds.isNotEmpty()) {
            put("child_ids", buildJsonArray { childIds.forEach { add(JsonPrimitive(it)) } })
        }
        put("class_name", className)
        put("text", text)
        put("content_description", contentDescription)
        put("resource_id", resourceId)
        put(
            "bounds",
            buildJsonObject {
                put("left", bounds.left)
                put("top", bounds.top)
                put("right", bounds.right)
                put("bottom", bounds.bottom)
            },
        )
        put("clickable", clickable)
        put("scrollable", scrollable)
        put("editable", editable)
        put("checkable", checkable)
        put("checked", checked)
        put("enabled", enabled)
        put("focused", focused)
        put("is_password", isPassword)
        put("is_redacted", isRedacted)
        put("depth", depth)
    }
}

@Serializable
data class UiTreeResult(
    @SerialName("package_name") val packageName: String = "",
    @SerialName("activity_name") val activityName: String? = null,
    val nodes: List<UiNodeSnapshot> = emptyList(),
    val truncated: Boolean = false,
    @SerialName("truncation_reason") val truncationReason: String? = null,
    @SerialName("redacted_node_count") val redactedNodeCount: Int = 0,
    val summary: String = "",
) {
    fun findByElementId(elementId: String): UiNodeSnapshot? =
        nodes.firstOrNull { it.elementId == elementId }

    fun findByTextOrDescription(query: String, exact: Boolean = false): UiNodeSnapshot? {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return null
        return nodes.firstOrNull { node ->
            !node.isRedacted && (
                if (exact) {
                    node.text.trim().lowercase() == needle ||
                        node.contentDescription.trim().lowercase() == needle ||
                        node.resourceId.lowercase() == needle
                } else {
                    node.text.lowercase().contains(needle) ||
                        node.contentDescription.lowercase().contains(needle) ||
                        node.resourceId.lowercase().contains(needle)
                }
            )
        }
    }

    fun toNodesJsonArray(): JsonArray = buildJsonArray {
        nodes.forEach { add(it.toJsonObject()) }
    }
}

/**
 * Pure Kotlin adapter interface over AccessibilityNodeInfo so UiTreeBuilder can be
 * thoroughly unit-tested on the JVM without Robolectric or a physical device.
 */
interface UiNodeSource {
    val identityKey: Any
    val className: String
    val text: String
    val contentDescription: String
    val resourceId: String
    val bounds: UiBounds
    val isClickable: Boolean
    val isScrollable: Boolean
    val isEditable: Boolean
    val isCheckable: Boolean
    val isChecked: Boolean
    val isEnabled: Boolean
    val isFocused: Boolean
    val isPassword: Boolean
    val isVisibleToUser: Boolean
    val childCount: Int
    fun getChild(index: Int): UiNodeSource?
    fun release()
}

/**
 * Safely converts an accessibility node tree into a bounded, redacted [UiTreeResult].
 *
 * Guarantees:
 * - Bounded traversal depth and node count (prevents OOM / giant payloads).
 * - Cycle detection via identity set (prevents infinite traversal).
 * - Never exposes passwords, OTPs, CVVs, or sensitive credential values.
 * - Releases every child adapter acquired during traversal.
 */
class UiTreeBuilder(
    private val maxDepth: Int = DEFAULT_MAX_DEPTH,
    private val maxNodes: Int = DEFAULT_MAX_NODES,
) {
    init {
        require(maxDepth in 1..64) { "maxDepth must be between 1 and 64" }
        require(maxNodes in 1..500) { "maxNodes must be between 1 and 500" }
    }

    fun build(
        root: UiNodeSource?,
        packageName: String = "",
        activityName: String? = null,
    ): UiTreeResult {
        if (root == null) {
            return UiTreeResult(
                packageName = packageName,
                activityName = activityName,
                summary = "No accessible window content available.",
            )
        }

        val collected = mutableListOf<UiNodeSnapshot>()
        val childMap = mutableMapOf<String, MutableList<String>>()
        val visited: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
        var truncated = false
        var truncationReason: String? = null
        var redactedCount = 0
        var counter = 0

        fun visit(node: UiNodeSource, depth: Int, parentId: String?) {
            if (!visited.add(node.identityKey)) {
                truncated = true
                if (truncationReason == null) truncationReason = "cycle_detected"
                return
            }
            if (depth > maxDepth) {
                truncated = true
                if (truncationReason == null) truncationReason = "max_depth_reached"
                return
            }
            if (collected.size >= maxNodes) {
                truncated = true
                if (truncationReason == null) truncationReason = "max_nodes_reached"
                return
            }

            val elementId = "@e${++counter}"
            val sensitive = shouldRedact(node)
            if (sensitive) redactedCount++

            val rawText = node.text
            val rawDesc = node.contentDescription
            val isInformative = node.isVisibleToUser && (
                node.isClickable || node.isScrollable || node.isEditable || node.isCheckable ||
                    rawText.isNotBlank() || rawDesc.isNotBlank() || node.resourceId.isNotBlank() ||
                    depth == 0 || sensitive
            )

            val currentParentForChildren = if (isInformative) {
                val snapshot = UiNodeSnapshot(
                    elementId = elementId,
                    parentId = parentId,
                    className = node.className.substringAfterLast('.'),
                    text = if (sensitive) REDACTED_PLACEHOLDER else rawText.take(MAX_TEXT_LENGTH),
                    contentDescription = if (sensitive) REDACTED_PLACEHOLDER else rawDesc.take(MAX_TEXT_LENGTH),
                    resourceId = node.resourceId.take(MAX_RESOURCE_ID_LENGTH),
                    bounds = node.bounds,
                    clickable = node.isClickable,
                    scrollable = node.isScrollable,
                    editable = node.isEditable,
                    checkable = node.isCheckable,
                    checked = node.isChecked,
                    enabled = node.isEnabled,
                    focused = node.isFocused,
                    isPassword = node.isPassword,
                    isRedacted = sensitive,
                    depth = depth,
                )
                collected.add(snapshot)
                childMap[elementId] = mutableListOf()
                if (parentId != null) {
                    childMap[parentId]?.add(elementId)
                }
                elementId
            } else {
                // Prune non-informative layout containers while still inspecting descendants.
                counter--
                parentId
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (collected.size >= maxNodes) {
                    truncated = true
                    if (truncationReason == null) truncationReason = "max_nodes_reached"
                    break
                }
                val child = node.getChild(i) ?: continue
                try {
                    visit(child, depth + 1, currentParentForChildren)
                } finally {
                    child.release()
                }
            }
        }

        visit(root, depth = 0, parentId = null)

        val finalized = collected.map { snap ->
            val children = childMap[snap.elementId].orEmpty()
            if (children.isEmpty()) snap else snap.copy(childIds = children)
        }
        val summary = buildSummary(packageName, finalized, truncated, redactedCount)
        return UiTreeResult(
            packageName = packageName,
            activityName = activityName,
            nodes = finalized,
            truncated = truncated,
            truncationReason = truncationReason,
            redactedNodeCount = redactedCount,
            summary = summary,
        )
    }

    private fun shouldRedact(node: UiNodeSource): Boolean {
        if (node.isPassword) return true
        val combined = buildString {
            append(node.resourceId)
            append(' ')
            append(node.contentDescription)
            append(' ')
            append(node.text)
        }.lowercase()
        val containsOtpValue = node.isEditable && OTP_DIGIT_PATTERN.containsMatchIn(node.text.trim())
        return containsOtpValue || SENSITIVE_FIELD_KEYWORDS.any { combined.contains(it) }
    }

    private fun buildSummary(
        packageName: String,
        nodes: List<UiNodeSnapshot>,
        truncated: Boolean,
        redactedCount: Int,
    ): String {
        if (nodes.isEmpty()) {
            return if (packageName.isBlank()) "Empty UI tree." else "$packageName: empty UI tree."
        }
        val labels = nodes
            .asSequence()
            .filter { !it.isRedacted }
            .map { it.text.ifBlank { it.contentDescription } }
            .filter { it.isNotBlank() }
            .distinct()
            .take(6)
            .joinToString(", ")
        val suffix = buildString {
            if (truncated) append(" [truncated]")
            if (redactedCount > 0) append(" [$redactedCount redacted]")
        }
        val header = if (packageName.isBlank()) "Screen" else packageName
        return if (labels.isNotEmpty()) "$header: $labels$suffix" else "$header: ${nodes.size} nodes$suffix"
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 16
        const val DEFAULT_MAX_NODES = 150
        const val MAX_TEXT_LENGTH = 200
        const val MAX_RESOURCE_ID_LENGTH = 160
        const val REDACTED_PLACEHOLDER = "[REDACTED]"

        private val OTP_DIGIT_PATTERN = Regex("""^\d{4,8}$""")
        private val SENSITIVE_FIELD_KEYWORDS = listOf(
            "password",
            "passcode",
            "one-time password",
            "otp",
            "verification code",
            "cvv",
            "card number",
            "pin_input",
            "enter pin",
            "auth_code",
            "2fa",
            "seed phrase",
            "recovery phrase",
        )
    }
}
