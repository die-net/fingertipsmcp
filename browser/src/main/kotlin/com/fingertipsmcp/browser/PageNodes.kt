package com.fingertipsmcp.browser

import com.fingertipsmcp.core.settled
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.PAGE_NODES_OFF
import com.fingertipsmcp.model.Rect

/**
 * Brings back a page's accessibility nodes. Chrome can turn them off while the page stays on
 * screen, and only something like Chrome being started again undoes that, as docs/device-notes.md
 * records. Chrome's timer is out of FingertipsMCP's reach, since UiAutomation is no service it
 * lists. [start] starts the app, as tapping its icon would, which keeps the page selected. [bounds]
 * is the helper's read of where the page is, which fails until the nodes are back.
 */
class PageNodes(
    private val start: suspend (String) -> Unit,
    private val bounds: suspend (String) -> Rect,
) {
    /**
     * Runs [block], and once more after a start of [pkg] when it failed for want of the nodes. A
     * start changes the screen, so only calls that act on it come here, and [block] has to be safe
     * to run again from that failure. When the nodes stay off, the second run fails with
     * [STAYED_OFF_MESSAGE], which says the start did not help, since [block]'s own message for a
     * page with its nodes off is for a call that never started Chrome. A start hides the keyboard,
     * which moves the page, so [moved] waits that out before the second run.
     */
    suspend fun <T> restoring(
        pkg: String?,
        moved: suspend () -> Unit = {},
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (e: ApiException) {
            if (e.error != PAGE_NODES_OFF || pkg == null) throw e
            start(pkg)
            settled(RETURN_MS) { hasContent { bounds(pkg) } }
            moved()
            try {
                block()
            } catch (again: ApiException) {
                if (again.error != PAGE_NODES_OFF) throw again
                throw ApiException(again.status, PAGE_NODES_OFF, STAYED_OFF_MESSAGE, cause = again)
            }
        }

    companion object {
        private const val RETURN_MS = 5_000L

        /** What a call that acts says when starting Chrome did not bring a page's nodes back. */
        const val STAYED_OFF_MESSAGE: String =
            "Chrome turned off its accessibility nodes for this page, and starting Chrome did not " +
                "turn them back on, so FingertipsMCP cannot place a touch on it. The page itself is " +
                "fine: browser_read works, and so do input cdp-mouse for a tap and input cdp for " +
                "text and keys."
    }
}

/** Whether [bounds] finds the app's content, which is missing until its window is up. */
internal suspend fun hasContent(bounds: suspend () -> Rect): Boolean =
    try {
        val _ = bounds()
        true
    } catch (e: ApiException) {
        if (e.error != "content_unavailable" && e.error != PAGE_NODES_OFF) throw e
        false
    }
