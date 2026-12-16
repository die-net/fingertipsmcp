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
     * Chrome 158 on the Android 12 test phone, with the keyboard up: no page nodes, so the helper
     * gives the content view from the toolbar's bottom down to the keyboard's accessory bar, and
     * the page's viewport is 817 px tall.
     */
    private val bareFrame = Rect(0, 231, 1080, 1224)
    private val keyboardUp =
        """{"cssVisualViewport":{"pageX":0,"pageY":0,"clientWidth":392.727294921875,""" +
            """"clientHeight":297.0909118652344},"visualViewport":{"clientWidth":1080,""" +
            """"clientHeight":817,"scale":1}}"""

    /**
     * The same phone on Chrome 159 with the keyboard down, the toolbar shown, and the page pinched
     * to 2.63 times its size.
     */
    private val zoomed =
        """{"cssVisualViewport":{"pageX":124.727,"pageY":186.182,"clientWidth":149.23634338,""" +
            """"clientHeight":248.31268311},"visualViewport":{"clientWidth":410.39993286,""" +
            """"clientHeight":682.85986328,"scale":2.63157940}}"""

    @Test
    fun `no nodes, touch in viewport`() {
        // The button runs from 270 to 320 CSS px, past the viewport's bottom at 297, where the
        // accessory bar covers it. The touch stays on the part above.
        val touched = tapped(bareFrame, "[100,270,200,270,200,320,100,320]", keyboardUp)
        assertEquals(listOf(Rect(275, 973, 550, 1048)), touched)
    }

    @Test
    fun `a zoomed page is scaled`() {
        // Boxes are in the page's CSS pixels from the corner that shows, and each one covers
        // 2.75 * 2.63 pixels of the screen.
        val touched = tapped(Rect(0, 231, 1080, 2028), "[20,40,70,40,70,65,20,65]", zoomed)
        assertEquals(listOf(Rect(145, 520, 507, 701)), touched)
    }

    /** Where a tap on a box at [quad] touches the screen. It fails if the tap starts Chrome. */
    private fun tapped(frame: Rect, quad: String, metrics: String): List<Rect> {
        val page =
            harness.socket(
                harness.switched() +
                    empty(1) +
                    harness.visibility(2, "visible") +
                    harness.serverTextFrame("""{"id":5,"result":{"root":{"nodeId":1}}}""") +
                    harness.serverTextFrame("""{"id":6,"result":{"nodeId":4}}""") +
                    empty(7) +
                    harness.serverTextFrame("""{"id":8,"result":{"quads":[$quad]}}""") +
                    harness.serverTextFrame("""{"id":9,"result":$metrics}""")
            )
        val launched = mutableListOf<String>()
        val touched = mutableListOf<Rect>()
        val service =
            harness.service(
                byteArrayOf(),
                sockets = BrowserServiceTest.CHROME,
                open = { page },
                content = { frame },
                showPackage = { launched += it },
                touch = { hit, _ ->
                    touched += hit
                    ActionResult(ok = true, backend = "inject")
                },
            )
        harness.virtual {
            service.tap(TAB, BrowserTapRequest(selector = "a", humanize = false, waitMs = 0))
        }
        assertEquals(emptyList<String>(), launched)
        return touched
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
                content = { bareFrame },
                showPackage = { launched += it },
                type = { ActionResult(ok = true, backend = "inject") },
            )
        harness.virtual { service.text(TAB, BrowserTextRequest(text = "hi", input = TOUCH)) }
        assertEquals(emptyList<String>(), launched)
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
                content = { bareFrame },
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
