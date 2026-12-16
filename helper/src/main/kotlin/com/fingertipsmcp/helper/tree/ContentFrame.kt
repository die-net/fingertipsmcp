package com.fingertipsmcp.helper.tree

import android.graphics.Rect as AndroidRect
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.PAGE_NODES_OFF
import com.fingertipsmcp.model.Rect

/**
 * Where the page is drawn. Chrome's window includes the toolbar, so quads have to be added to the
 * page's origin, not the window's. With the page's nodes on, that is the WebView node Chrome
 * builds. With them off, it is Chrome's content view, below its toolbar when the toolbar shows, as
 * [pageFrame] says. [roots] gives the root of each application window, of the package named or of
 * every one for null, which this recycles. Reads go through [cache]'s age limit, or a tab just
 * brought forward reads as the page that was there before, which is no page at all.
 */
internal class ContentFrame(
    private val cache: NodeCacheAge,
    private val roots: (String?) -> List<AccessibilityNodeInfo>,
) {
    /**
     * Where the page starts on screen, and the most of the screen it can cover. With its nodes off
     * the bottom is the content view's, which can reach under the keyboard's accessory bar or below
     * the page, so the caller trims it to the page's viewport.
     */
    fun find(packageName: String): Rect = cache.read {
        locate(roots(packageName.takeIf { it.isNotEmpty() }))
    }

    /**
     * Whether a window on screen has a page with its nodes off: one of [packageName]'s, or any
     * app's for null.
     */
    fun nodesOff(packageName: String? = null): Boolean = cache.read {
        val open = roots(packageName)
        try {
            open.any(::bridgeOff)
        } finally {
            open.forEach(NodeCompat::recycle)
        }
    }

    private fun locate(open: List<AccessibilityNodeInfo>): Rect =
        try {
            val best = open.fold(null as AndroidRect?) { best, root -> larger(best, search(root)) }
            val found =
                best
                    ?: open.firstNotNullOfOrNull(::pageFrame)
                    ?: throw unavailable(open.isNotEmpty())
            Rect(found.left, found.top, found.right, found.bottom)
        } finally {
            open.forEach(NodeCompat::recycle)
        }

    /**
     * Whether Chrome has no accessibility nodes for the page, which leaves the page on screen with
     * no node to say where. Chrome 158 and later build none while UiAutomation is the only client
     * (Chromium commit 79d81f252e11), and Chrome 133 to 157 turn them off about 5 s after a read of
     * a new tab, since no accessibility service is listed, as docs/device-notes.md records. Either
     * way Chrome's content view stands alone under the compositor view, childless and the same
     * size.
     */
    private fun bridgeOff(node: AccessibilityNodeInfo): Boolean = bareView(node) != null

    /**
     * The page's frame when its nodes are off: Chrome's content view, from the bottom of its
     * toolbar when the toolbar shows above it. The content view runs behind the toolbar, and the
     * page starts where the toolbar ends, as touches on the Android 12 test phone with Chrome 158
     * showed. When the toolbar has scrolled away its node is gone and the page starts at the view's
     * top. A toolbar nearer the bottom, as with the address bar there, does not move it. A window
     * can be shorter than two toolbars, as in split screen, so the toolbar's place in the view
     * decides and not how far down it reaches.
     */
    private fun pageFrame(root: AccessibilityNodeInfo): AndroidRect? {
        val view = bareView(root) ?: return null
        val toolbar = toolbarBottom(root, view)
        val top = toolbar?.coerceIn(view.top, view.bottom) ?: view.top
        if (view.bottom - top < MIN_EDGE) return null
        return AndroidRect(view.left, top, view.right, view.bottom)
    }

    /** The bounds of the bare content view under [node], or null when there is none. */
    private fun bareView(node: AccessibilityNodeInfo): AndroidRect? {
        if (node.viewIdResourceName?.endsWith(COMPOSITOR_ID) == true) return bareChild(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                bareView(child)?.let {
                    return it
                }
            } finally {
                NodeCompat.recycle(child)
            }
        }
        return null
    }

    /**
     * The content view standing alone under the compositor view. Chrome's description of it is
     * translated, so the shape decides, and the description only has to be there.
     */
    private fun bareChild(holder: AccessibilityNodeInfo): AndroidRect? {
        val box = AndroidRect().also(holder::getBoundsInScreen)
        for (index in 0 until holder.childCount) {
            val child = holder.getChild(index) ?: continue
            try {
                val rect = AndroidRect().also(child::getBoundsInScreen)
                val bare =
                    child.childCount == 0 &&
                        !child.contentDescription.isNullOrEmpty() &&
                        !isContent(child)
                if (bare && child.isVisibleToUser && rect == box) return rect
            } finally {
                NodeCompat.recycle(child)
            }
        }
        return null
    }

    /** The bottom of a toolbar across [view] and nearer its top than its bottom, or null. */
    private fun toolbarBottom(node: AccessibilityNodeInfo, view: AndroidRect): Int? {
        if (node.viewIdResourceName?.endsWith(TOOLBAR_ID) == true && node.isVisibleToUser) {
            val rect = AndroidRect().also(node::getBoundsInScreen)
            val across = rect.left < view.right && rect.right > view.left
            val atTop = rect.top + rect.bottom <= view.top + view.bottom
            if (across && rect.bottom > view.top && atTop) {
                return rect.bottom
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                toolbarBottom(child, view)?.let {
                    return it
                }
            } finally {
                NodeCompat.recycle(child)
            }
        }
        return null
    }

    /**
     * Why there is no page to tap. When the browser has a window on screen but none shows the page,
     * something of its own covers it. A dialog such as Chrome's for a download is a window of its
     * own, and while it is up, no window shows the page's view as visible.
     */
    private fun unavailable(shown: Boolean): ApiException =
        ApiException(
            409,
            "content_unavailable",
            if (shown) {
                "The browser is in front but is not showing the page: a dialog, a menu, or the " +
                    "tab switcher covers it. ui_snapshot shows what is there; tap one of its " +
                    "buttons to dismiss it."
            } else {
                "The browser did not come to the front, so the page has no box to tap. The " +
                    "phone may be locked, or something else may be in front. ui_snapshot shows " +
                    "what is there."
            },
        )

    private fun search(node: AccessibilityNodeInfo): AndroidRect? {
        var best = boundsOf(node)
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            try {
                best = larger(best, search(child))
            } finally {
                NodeCompat.recycle(child)
            }
        }
        return best
    }

    private fun boundsOf(node: AccessibilityNodeInfo): AndroidRect? {
        if (!isContent(node) || !node.isVisibleToUser) return null
        val rect = AndroidRect().also(node::getBoundsInScreen)
        if (rect.width() < MIN_EDGE || rect.height() < MIN_EDGE) return null
        return rect
    }

    private fun isContent(node: AccessibilityNodeInfo): Boolean {
        val name = node.className?.toString() ?: return false
        return name.endsWith("WebView") ||
            name.endsWith("CompositorViewHolder") ||
            name.endsWith("ContentView")
    }

    private fun larger(current: AndroidRect?, next: AndroidRect?): AndroidRect? {
        if (next == null) return current
        if (current == null || area(next) > area(current)) return next
        return current
    }

    private fun area(rect: AndroidRect): Int = rect.width() * rect.height()

    companion object {
        private const val MIN_EDGE = 20
        private const val COMPOSITOR_ID = "/compositor_view_holder"
        private const val TOOLBAR_ID = "/toolbar"

        /**
         * The page is on screen, but its nodes are gone. Actions that need them try to recover from
         * this one.
         */
        fun pageNodesOff(): ApiException =
            ApiException(
                409,
                PAGE_NODES_OFF,
                "Chrome has no accessibility nodes for this page, so FingertipsMCP cannot see what " +
                    "is in it through the phone's UI tree. Chrome 158 and later build none for " +
                    "FingertipsMCP, and older Chrome turns them off a few seconds after a read. " +
                    "The page itself is fine: browser_read and browser_find read it, browser_tap, " +
                    "browser_swipe, and browser_gesture touch it, and input cdp types text and " +
                    "keys. A call that acts may start Chrome once to bring the nodes back, which " +
                    "helps only before Chrome 158. A read never does.",
            )

        /** The roots of [windows]' application windows, of [packageName] when it is not null. */
        fun applicationRoots(
            windows: List<AccessibilityWindowInfo>,
            packageName: String?,
        ): List<AccessibilityNodeInfo> = windows.mapNotNull { ownedRoot(it, packageName) }

        private fun ownedRoot(
            window: AccessibilityWindowInfo,
            packageName: String?,
        ): AccessibilityNodeInfo? {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return null
            val root = window.root ?: return null
            if (packageName != null && root.packageName?.toString() != packageName) {
                NodeCompat.recycle(root)
                return null
            }
            return root
        }
    }
}
