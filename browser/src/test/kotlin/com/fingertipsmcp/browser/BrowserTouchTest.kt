package com.fingertipsmcp.browser

import com.fingertipsmcp.model.ActionResult
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.BrowserInput
import com.fingertipsmcp.model.BrowserInput.TOUCH
import com.fingertipsmcp.model.BrowserKeyRequest
import com.fingertipsmcp.model.BrowserTapRequest
import com.fingertipsmcp.model.BrowserTextRequest
import com.fingertipsmcp.model.Rect
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

/** How touch input brings its tab on screen first: the app in front, then the tab selected. */
@Suppress("MissingUseCall") // The service closes each socket it opens.
class BrowserTouchTest {
    private val harness = BrowserServiceTest()

    @Test
    fun `touch input brings chrome up`() {
        // Chrome is behind another app, as after cleanup: touch launches it before the key.
        val page = harness.socket(harness.switched() + empty(1) + harness.visibility(2, "visible"))
        var opens = 0
        var asks = 0
        val order = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = {
                    opens++
                    page
                },
                inFront = { asks++ > 0 },
                showPackage = { pkg -> order += "launch $pkg" },
                press = {
                    order += "key"
                    ActionResult(ok = true, backend = "inject")
                },
            )
        harness.virtual {
            service.key(TAB, BrowserKeyRequest(key = "ENTER", input = BrowserInput.TOUCH))
        }
        assertEquals(listOf("launch com.android.chrome", "key"), order)
        // One session: the tab is selected, and the page's text is not waited on.
        assertEquals(1, opens)
        assertEquals(listOf("Page.bringToFront") + SHOWING, page.methods())
    }

    @Test
    fun `focusing tap is humanized`() {
        val page =
            harness.socket(
                harness.switched() +
                    empty(1) +
                    harness.visibility(2, "visible") +
                    harness.serverTextFrame("""{"id":5,"result":{"root":{"nodeId":1}}}""") +
                    harness.serverTextFrame("""{"id":6,"result":{"nodeId":4}}""") +
                    empty(7) +
                    harness.serverTextFrame(harness.quad(8)) +
                    harness.serverTextFrame(harness.metrics(9))
            )
        val taps = mutableListOf<Boolean>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = { Rect(0, 283, 1080, 2339) },
                touch = { _, humanize ->
                    taps += humanize
                    ActionResult(ok = true, backend = "inject")
                },
                type = { ActionResult(ok = true, backend = "inject") },
            )
        harness.virtual {
            service.text(TAB, BrowserTextRequest(text = "hi", selector = "input", input = TOUCH))
        }
        assertEquals(listOf(true), taps)
    }

    @Test
    fun `text waits for focusing tap`() {
        val page =
            harness.socket(
                harness.switched() +
                    empty(1) +
                    harness.visibility(2, "visible") +
                    harness.serverTextFrame("""{"id":5,"result":{"root":{"nodeId":1}}}""") +
                    harness.serverTextFrame("""{"id":6,"result":{"nodeId":4}}""") +
                    empty(7) +
                    harness.serverTextFrame(harness.quad(8)) +
                    harness.serverTextFrame(harness.metrics(9))
            )
        var typed = false
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = { Rect(0, 283, 1080, 2339) },
                touch = { _, _ -> ActionResult(ok = false, backend = "inject") },
                type = {
                    typed = true
                    ActionResult(ok = true, backend = "inject")
                },
            )
        val result = harness.virtual {
            service.text(TAB, BrowserTextRequest(text = "hi", selector = "input", input = TOUCH))
        }
        // The field never got focus, so the text would have gone to the one that had it.
        assertFalse(typed)
        assertFalse(result.ok)
    }

    @Test
    fun `touch wakes only when asked`() {
        val page = harness.socket(harness.switched() + empty(1) + harness.visibility(2, "visible"))
        val wakes = mutableListOf<Boolean>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                prepare = { autoWake ->
                    wakes += autoWake
                    false
                },
                press = { ActionResult(ok = true, backend = "inject") },
            )
        val result = harness.virtual {
            service.key(
                TAB,
                BrowserKeyRequest(key = "ENTER", input = BrowserInput.TOUCH, autoWake = false),
            )
        }
        assertEquals(listOf(false), wakes)
        assertFalse(result.woke)
    }

    @Test
    fun `covered page is not relaunched`() {
        // Chrome is in front, but a menu covers its page, so there is no content to tap.
        val page =
            harness.socket(
                harness.switched() +
                    empty(1) +
                    harness.visibility(2, "visible") +
                    harness.serverTextFrame("""{"id":5,"result":{"root":{"nodeId":1}}}""") +
                    harness.serverTextFrame("""{"id":6,"result":{"nodeId":4}}""") +
                    empty(7) +
                    harness.serverTextFrame(harness.quad(8)) +
                    harness.serverTextFrame(harness.metrics(9))
            )
        val launched = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = {
                    throw ApiException(409, "content_unavailable", "A menu covers the page")
                },
                showPackage = { launched += it },
            )
        val error = harness.virtual {
            val start = harness.clock.now
            harness
                .failure {
                    service.tap(
                        TAB,
                        BrowserTapRequest(selector = "a", humanize = false, waitMs = 0),
                    )
                }
                .also { assertEquals(start, harness.clock.now) }
        }
        assertEquals("content_unavailable", error)
        assertEquals(emptyList<String>(), launched)
    }

    /**
     * A tap's page socket when its nodes were off: the layout is read until it holds still after
     * the start, with [moving] reads of it still moving, and only then the element's box.
     */
    private fun restoredPage(moving: Int = 0): StallingSocket {
        val layout =
            (5 until 5 + moving).map { harness.metrics(it).replace("\"pageY\":0", "\"pageY\":40") }
        val still = 5 + moving
        val firstId = still + 2
        return harness.socket(
            harness.switched() +
                empty(1) +
                harness.visibility(2, "visible") +
                layout.fold(byteArrayOf()) { all, frame -> all + harness.serverTextFrame(frame) } +
                harness.serverTextFrame(harness.metrics(still)) +
                harness.serverTextFrame(harness.metrics(still + 1)) +
                harness.serverTextFrame("""{"id":$firstId,"result":{"root":{"nodeId":1}}}""") +
                harness.serverTextFrame("""{"id":${firstId + 1},"result":{"nodeId":4}}""") +
                empty(firstId + 2) +
                harness.serverTextFrame(harness.quad(firstId + 3)) +
                harness.serverTextFrame(harness.metrics(firstId + 4))
        )
    }

    private fun nodesOff() = ApiException(409, "page_nodes_off", "Chrome turned the nodes off")

    @Test
    fun `a start moves the page first`() {
        // A start hides the keyboard, so a box read before it is where the page used to be. The
        // tap missed its button 9 of 9 times on the phone.
        val page = restoredPage(moving = 1)
        val launched = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = {
                    if (launched.isEmpty()) throw nodesOff()
                    Rect(0, 283, 1080, 2339)
                },
                showPackage = { launched += it },
                touch = { _, _ -> ActionResult(ok = true, backend = "inject") },
            )
        harness.virtual {
            service.tap(TAB, BrowserTapRequest(selector = "a", humanize = false, waitMs = 0))
        }
        val read = page.methods().dropWhile { it != "Page.getLayoutMetrics" }
        assertEquals(
            listOf(
                "Page.getLayoutMetrics",
                "Page.getLayoutMetrics",
                "Page.getLayoutMetrics",
                "DOM.getDocument",
                "DOM.querySelector",
                "DOM.scrollIntoViewIfNeeded",
                "DOM.getContentQuads",
                "Page.getLayoutMetrics",
            ),
            read,
        )
    }

    @Test
    fun `nodes off come back`() {
        // Chrome turned the page's nodes off, with nothing over the page. Starting it undoes that.
        val page = restoredPage()
        val launched = mutableListOf<String>()
        val touched = mutableListOf<Rect>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = {
                    if (launched.isEmpty()) throw nodesOff()
                    Rect(0, 283, 1080, 2339)
                },
                showPackage = { launched += it },
                touch = { hit, _ ->
                    touched += hit
                    ActionResult(ok = true, backend = "inject")
                },
            )
        harness.virtual {
            service.tap(TAB, BrowserTapRequest(selector = "a", humanize = false, waitMs = 0))
        }
        assertEquals(listOf("com.android.chrome"), launched)
        assertEquals(1, touched.size)
    }

    @Test
    fun `plain typing needs no nodes`() {
        // Keyboard keys are in the keyboard's window, so nothing is restarted for them.
        val page = harness.socket(harness.switched() + empty(1) + harness.visibility(2, "visible"))
        val launched = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = { throw nodesOff() },
                showPackage = { launched += it },
                type = { ActionResult(ok = true, backend = "inject") },
            )
        harness.virtual { service.text(TAB, BrowserTextRequest(text = "hi", input = TOUCH)) }
        assertEquals(emptyList<String>(), launched)
    }

    @Test
    fun `nodes that stay off fail once`() {
        val page = restoredPage()
        val launched = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = { throw nodesOff() },
                showPackage = { launched += it },
            )
        val error = harness.virtual {
            harness.failure {
                service.tap(TAB, BrowserTapRequest(selector = "a", humanize = false, waitMs = 0))
            }
        }
        assertEquals("page_nodes_off", error)
        assertEquals(listOf("com.android.chrome"), launched)
    }

    @Test
    fun `a launch counts with nodes off`() {
        // Chrome came forward for the key, and its page has no nodes. A key needs no box.
        val page = harness.socket(harness.switched() + empty(1) + harness.visibility(2, "visible"))
        var asks = 0
        val launched = mutableListOf<String>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                inFront = { asks++ > 0 },
                content = { throw nodesOff() },
                showPackage = { launched += it },
                press = { ActionResult(ok = true, backend = "inject") },
            )
        harness.virtual {
            service.key(TAB, BrowserKeyRequest(key = "ENTER", input = BrowserInput.TOUCH))
        }
        assertEquals(listOf("com.android.chrome"), launched)
    }

    @Test
    fun `unloaded tab reloads first`() {
        // Chrome reports the crash, so input fails with tab_reloaded and nothing is brought up.
        val page =
            harness.socket(
                harness.switched() +
                    harness.serverTextFrame(
                        """{"method":"Inspector.targetCrashed","afterId":1,"params":{}}"""
                    ) +
                    empty(1) +
                    empty(2)
            )
        val launched = mutableListOf<String>()
        var touched = false
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                openProbe = { harness.socket(harness.switched()) },
                inFront = { false },
                showPackage = { launched += it },
                touch = { _, _ ->
                    touched = true
                    ActionResult(ok = true)
                },
            )
        val error = harness.virtual {
            harness.failure {
                service.tap(TAB, BrowserTapRequest(selector = "a", input = BrowserInput.TOUCH))
            }
        }
        assertEquals("tab_reloaded", error)
        assertEquals(listOf("Inspector.enable", "Page.reload"), page.methods())
        assertEquals(emptyList<String>(), launched)
        assertFalse(touched)
    }

    private fun empty(id: Int): ByteArray = harness.serverTextFrame("""{"id":$id,"result":{}}""")

    private companion object {
        const val TAB = BrowserServiceTest.TAB

        /** The read of visibilityState that says the tab is selected. */
        val SHOWING = listOf("Page.getFrameTree", "Page.createIsolatedWorld", "Runtime.evaluate")
    }
}
