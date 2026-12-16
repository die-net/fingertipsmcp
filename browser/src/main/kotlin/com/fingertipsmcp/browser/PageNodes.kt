package com.fingertipsmcp.browser

import com.fingertipsmcp.core.settled
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.PAGE_NODES_OFF
import com.fingertipsmcp.model.Rect

/**
 * Brings back a page's accessibility nodes for a call that needs them, such as one that finds a
 * page's field through the phone's tree. Chrome 133 to 157 turn them off while the page stays on
 * screen, and only something like Chrome being started again undoes that. Chrome 158 and later
 * build none at all while UiAutomation is the only accessibility client (Chromium commit
 * 79d81f252e11), and a start does not change that. docs/device-notes.md records both. Touches
 * placed from a page's box need none of this, since [bounds] finds the page without its nodes.
 *
 * [start] starts the app, as tapping its icon would, which keeps the page selected. [bounds] is the
 * helper's read of where the page is, which fails until the app's window is up. [nodesOff] says
 * whether the app has a page on screen with its nodes off. [version] is the app's version name, or
 * null when that can't be told.
 */
class PageNodes(
    private val start: suspend (String) -> Unit,
    private val bounds: suspend (String) -> Rect,
    private val nodesOff: suspend (String) -> Boolean,
    private val version: (String) -> String?,
) {
    /**
     * Runs [block], and once more after a start of [pkg] when it failed for want of the nodes. A
     * start changes the screen, so only calls that act on it come here, and [block] has to be safe
     * to run again from that failure. When the nodes stay off, the second run fails with
     * [STAYED_OFF_MESSAGE], which says the start did not help. A [pkg] that never builds the nodes
     * is not started, and [block]'s own failure stands.
     */
    suspend fun <T> restoring(pkg: String?, block: suspend () -> T): T =
        try {
            block()
        } catch (e: ApiException) {
            if (e.error != PAGE_NODES_OFF || pkg == null || buildsNone(version(pkg))) throw e
            start(pkg)
            settled(RETURN_MS) { hasContent { bounds(pkg) } && !nodesOff(pkg) }
            try {
                block()
            } catch (again: ApiException) {
                if (again.error != PAGE_NODES_OFF) throw again
                throw ApiException(again.status, PAGE_NODES_OFF, STAYED_OFF_MESSAGE, cause = again)
            }
        }

    /**
     * Whether a browser of [version] never builds a page's nodes for FingertipsMCP. The version is
     * the only sign: a page whose nodes are off looks the same in one that would bring them back,
     * and a start that fails there can work the next time. An unknown version may bring them back.
     */
    private fun buildsNone(version: String?): Boolean {
        val major = version?.substringBefore('.')?.toIntOrNull() ?: return false
        return major >= FIRST_WITHOUT_NODES
    }

    companion object {
        private const val RETURN_MS = 5_000L

        /** The first Chrome with Chromium commit 79d81f252e11: 158.0.8127.107 has it. */
        private const val FIRST_WITHOUT_NODES = 158

        /** What a call that acts says when starting Chrome did not bring a page's nodes back. */
        const val STAYED_OFF_MESSAGE: String =
            "Chrome has no accessibility nodes for this page, and starting Chrome did not bring " +
                "them back, so FingertipsMCP cannot find the page's text or field through the " +
                "phone's UI tree. The page itself is fine: browser_read and browser_find read it, " +
                "browser_tap, browser_swipe, and browser_gesture touch it, browser_text types " +
                "into a field named by its CSS selector, and input cdp clears and types."
    }
}

/** Whether [bounds] finds the app's content, which is missing until its window is up. */
internal suspend fun hasContent(bounds: suspend () -> Rect): Boolean =
    try {
        val _ = bounds()
        true
    } catch (e: ApiException) {
        if (e.error != "content_unavailable") throw e
        false
    }
