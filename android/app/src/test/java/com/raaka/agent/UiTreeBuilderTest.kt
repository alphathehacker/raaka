package com.raaka.agent

import com.raaka.agent.automation.UiBounds
import com.raaka.agent.automation.UiNodeSource
import com.raaka.agent.automation.UiTreeBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeNode(
    override val className: String = "android.widget.TextView",
    override val text: String = "",
    override val contentDescription: String = "",
    override val resourceId: String = "",
    override val bounds: UiBounds = UiBounds(0, 0, 100, 50),
    override val isClickable: Boolean = false,
    override val isScrollable: Boolean = false,
    override val isEditable: Boolean = false,
    override val isCheckable: Boolean = false,
    override val isChecked: Boolean = false,
    override val isEnabled: Boolean = true,
    override val isFocused: Boolean = false,
    override val isPassword: Boolean = false,
    override val isVisibleToUser: Boolean = true,
    val children: MutableList<FakeNode> = mutableListOf(),
) : UiNodeSource {
    var releasedCount = 0
    override val identityKey: Any get() = this
    override val childCount: Int get() = children.size
    override fun getChild(index: Int): UiNodeSource? = children.getOrNull(index)
    override fun release() {
        releasedCount++
    }
}

class UiTreeBuilderTest {

    @Test
    fun buildsStructuredTreeAndReleasesChildren() {
        val button = FakeNode(
            className = "android.widget.Button",
            text = "Wi-Fi",
            resourceId = "com.android.settings:id/wifi",
            isClickable = true,
            isCheckable = true,
            isChecked = true,
        )
        val root = FakeNode(
            className = "android.widget.FrameLayout",
            children = mutableListOf(button),
        )
        val result = UiTreeBuilder().build(root, packageName = "com.android.settings", activityName = "Settings")

        assertFalse(result.truncated)
        assertEquals(2, result.nodes.size)
        assertEquals("@e1", result.nodes[0].elementId)
        assertEquals(listOf("@e2"), result.nodes[0].childIds)
        assertEquals("@e2", result.nodes[1].elementId)
        assertEquals("@e1", result.nodes[1].parentId)
        assertEquals("Wi-Fi", result.nodes[1].text)
        assertTrue(result.nodes[1].checked)
        assertEquals(1, button.releasedCount)
        assertTrue(result.toNodesJsonArray().size == 2)
    }

    @Test
    fun handlesNullAndEmptyTreeSafely() {
        val result = UiTreeBuilder().build(null, packageName = "com.example")
        assertTrue(result.nodes.isEmpty())
        assertTrue(result.summary.contains("No accessible window"))
    }

    @Test
    fun enforcesDepthAndNodeLimits() {
        // Deep chain exceeding maxDepth=2
        var leaf = FakeNode(text = "Deep")
        repeat(5) { idx ->
            leaf = FakeNode(text = "Level $idx", children = mutableListOf(leaf))
        }
        val depthLimited = UiTreeBuilder(maxDepth = 2, maxNodes = 50).build(leaf)
        assertTrue(depthLimited.truncated)
        assertEquals("max_depth_reached", depthLimited.truncationReason)

        // Wide list exceeding maxNodes=5
        val children = MutableList(20) { FakeNode(text = "Item $it", isClickable = true) }
        val wideRoot = FakeNode(className = "ListView", isScrollable = true, children = children)
        val countLimited = UiTreeBuilder(maxDepth = 10, maxNodes = 5).build(wideRoot)
        assertTrue(countLimited.truncated)
        assertEquals(5, countLimited.nodes.size)
        assertEquals("max_nodes_reached", countLimited.truncationReason)
    }

    @Test
    fun detectsCyclesWithoutInfiniteLoop() {
        val a = FakeNode(text = "Node A")
        val b = FakeNode(text = "Node B", children = mutableListOf(a))
        a.children.add(b)
        val result = UiTreeBuilder(maxDepth = 10, maxNodes = 20).build(a)
        assertTrue(result.truncated)
        assertEquals("cycle_detected", result.truncationReason)
        assertEquals(2, result.nodes.size)
    }

    @Test
    fun redactsPasswordAndOtpFields() {
        val pwd = FakeNode(text = "super-secret-password", isEditable = true, isPassword = true)
        val otp = FakeNode(text = "482910", resourceId = "com.bank:id/otp_field", isEditable = true)
        val normal = FakeNode(text = "Submit", isClickable = true)
        val root = FakeNode(children = mutableListOf(pwd, otp, normal))

        val result = UiTreeBuilder().build(root, packageName = "com.bank")
        assertEquals(2, result.redactedNodeCount)
        val pwdSnap = result.nodes.first { it.isPassword }
        assertTrue(pwdSnap.isRedacted)
        assertEquals(UiTreeBuilder.REDACTED_PLACEHOLDER, pwdSnap.text)
        assertFalse(result.summary.contains("super-secret-password"))
        assertFalse(result.summary.contains("482910"))
        val submitSnap = result.nodes.first { it.text == "Submit" }
        assertFalse(submitSnap.isRedacted)
    }
}
