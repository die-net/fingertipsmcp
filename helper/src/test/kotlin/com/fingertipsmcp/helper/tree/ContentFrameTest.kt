package com.fingertipsmcp.helper.tree

import android.graphics.Rect as AndroidRect
import android.view.accessibility.AccessibilityNodeInfo
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.Rect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** Chrome's window as UiAutomation showed it on Chrome 133, with the page's nodes on and off. */
class ContentFrameTest {
    private val page = AndroidRect(0, 283, 1080, 2339)

    private fun window(view: FakeNode) =
        FakeNode(
            children =
                listOf(
                    FakeNode(
                        id = "com.android.chrome:id/toolbar",
                        bounds = AndroidRect(0, 0, 1080, 283),
                    ),
                    FakeNode(
                        id = "com.android.chrome:id/compositor_view_holder",
                        bounds = page,
                        children = listOf(view),
                    ),
                )
        )

    private val nodesOn =
        window(
            FakeNode(
                kind = "android.webkit.WebView",
                description = "Web View",
                bounds = page,
                children = listOf(FakeNode(kind = "android.widget.EditText")),
            )
        )
    private val nodesOff = window(FakeNode(description = "Web View", bounds = page))

    private fun frame(roots: () -> List<AccessibilityNodeInfo>) =
        ContentFrame(NodeCacheAge(clearCache = { true }, now = { 0L })) { roots() }

    @Test
    fun `a page with nodes has bounds`() {
        val found = frame { listOf(nodesOn) }.find("com.android.chrome")
        assertEquals(Rect(0, 283, 1080, 2339), found)
        assertFalse(frame { listOf(nodesOn) }.nodesOff())
    }

    @Test
    fun `one app's nodes are its own`() {
        // Split screen: Chrome has its nodes, and another Chromium browser has none.
        val windows = mapOf("com.android.chrome" to nodesOn, "com.other.browser" to nodesOff)
        val frame =
            ContentFrame(NodeCacheAge(clearCache = { true }, now = { 0L })) { pkg ->
                windows.filterKeys { pkg == null || it == pkg }.values.toList()
            }
        assertFalse(frame.nodesOff("com.android.chrome"))
        assertTrue(frame.nodesOff("com.other.browser"))
        assertTrue(frame.nodesOff())
    }

    @Test
    fun `an empty page is not off`() {
        val blank =
            window(
                FakeNode(kind = "android.webkit.WebView", description = "Web View", bounds = page)
            )
        assertFalse(frame { listOf(blank) }.nodesOff())
    }

    @Test
    fun `a bare view is nodes off`() {
        assertTrue(frame { listOf(nodesOff) }.nodesOff())
        val failure = ContentFrame.pageNodesOff()
        assertEquals("page_nodes_off", failure.error)
        // A read never starts Chrome, and the message names what works without the nodes.
        assertTrue(failure.message!!.contains("Chrome 158"))
        assertTrue(failure.message!!.contains("browser_tap"))
        assertFalse(failure.message!!.contains("app_launch"))
    }

    /**
     * Chrome 158's window on the Android 12 test phone, where Chrome builds no page nodes: the
     * content view fills the compositor view, behind the toolbar, and the page starts at the
     * toolbar's bottom, where touches landed.
     */
    private fun chrome158(
        toolbar: AndroidRect?,
        holder: AndroidRect = AndroidRect(0, 77, 1080, 2028),
    ) =
        FakeNode(
            children =
                listOfNotNull(
                    FakeNode(
                        id = "com.android.chrome:id/compositor_view_holder",
                        bounds = holder,
                        children = listOf(FakeNode(description = "Web View", bounds = holder)),
                    ),
                    toolbar?.let {
                        FakeNode(
                            id = "com.android.chrome:id/control_container",
                            bounds = AndroidRect(it.left, it.top, it.right, it.bottom + 3),
                            children =
                                listOf(
                                    FakeNode(id = "com.android.chrome:id/toolbar", bounds = it),
                                    FakeNode(
                                        id = "com.android.chrome:id/toolbar_hairline",
                                        bounds = AndroidRect(0, it.bottom, 1080, it.bottom + 3),
                                    ),
                                ),
                        )
                    },
                )
        )

    @Test
    fun `no nodes, below the toolbar`() {
        val window = chrome158(toolbar = AndroidRect(0, 77, 1080, 231))
        assertTrue(frame { listOf(window) }.nodesOff())
        assertEquals(Rect(0, 231, 1080, 2028), frame { listOf(window) }.find("com.android.chrome"))
    }

    @Test
    fun `toolbar away, the whole view`() {
        val window = chrome158(toolbar = null)
        assertEquals(Rect(0, 77, 1080, 2028), frame { listOf(window) }.find("com.android.chrome"))
    }

    @Test
    fun `keyboard keeps the top`() {
        // With the keyboard up the view ends above it, and the page still starts below the toolbar.
        val window =
            chrome158(
                toolbar = AndroidRect(0, 77, 1080, 231),
                holder = AndroidRect(0, 77, 1080, 1224),
            )
        assertEquals(Rect(0, 231, 1080, 1224), frame { listOf(window) }.find("com.android.chrome"))
    }

    @Test
    fun `toolbar at the bottom`() {
        val window = chrome158(toolbar = AndroidRect(0, 1874, 1080, 2028))
        assertEquals(Rect(0, 77, 1080, 2028), frame { listOf(window) }.find("com.android.chrome"))
    }

    @Test
    fun `a short view with a toolbar`() {
        // Split screen or a keyboard can leave the view shorter than two toolbars.
        val view = AndroidRect(0, 1180, 1080, 1480)
        val top = chrome158(toolbar = AndroidRect(0, 1180, 1080, 1334), holder = view)
        assertEquals(Rect(0, 1334, 1080, 1480), frame { listOf(top) }.find("com.android.chrome"))
        val bottom = chrome158(toolbar = AndroidRect(0, 1326, 1080, 1480), holder = view)
        assertEquals(Rect(0, 1180, 1080, 1480), frame { listOf(bottom) }.find("com.android.chrome"))
    }

    @Test
    fun `no room below the toolbar`() {
        // The page is not showing, and a touch placed on it would land on the toolbar.
        val window =
            chrome158(
                toolbar = AndroidRect(0, 1180, 1080, 1334),
                holder = AndroidRect(0, 1180, 1080, 1340),
            )
        val failure =
            assertThrows(ApiException::class.java) {
                frame { listOf(window) }.find("com.android.chrome")
            }
        assertEquals("content_unavailable", failure.error)
    }

    @Test
    fun `a dialog over it is no page`() {
        val covered = FakeNode(children = listOf(FakeNode(kind = "android.widget.Button")))
        val failure =
            assertThrows(ApiException::class.java) {
                frame { listOf(covered) }.find("com.android.chrome")
            }
        assertEquals("content_unavailable", failure.error)
        assertFalse(frame { listOf(covered) }.nodesOff())
    }

    @Test
    fun `an old read is not trusted`() {
        // Chrome sends no event for a tab brought forward, so only the cache's age clears it.
        var clock = 0L
        var cached: FakeNode? = null
        var showing = FakeNode(children = emptyList())
        val cache =
            NodeCacheAge(
                clearCache = {
                    cached = null
                    true
                },
                now = { clock },
            )
        val frame = ContentFrame(cache) { _ -> listOf(cached ?: showing.also { cached = it }) }
        assertThrows(ApiException::class.java) { frame.find("com.android.chrome") }
        showing = nodesOn
        clock += MAX_NODE_CACHE_AGE_MS
        assertEquals(Rect(0, 283, 1080, 2339), frame.find("com.android.chrome"))
    }
}
