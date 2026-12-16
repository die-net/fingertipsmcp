package com.fingertipsmcp.browser

import com.fingertipsmcp.input.FingerMotion
import com.fingertipsmcp.input.Humanizer
import com.fingertipsmcp.input.SwipeSpec
import com.fingertipsmcp.input.TouchscreenAxes
import com.fingertipsmcp.input.fallbackTouchscreen
import com.fingertipsmcp.model.ActionResult
import com.fingertipsmcp.model.ApiException
import com.fingertipsmcp.model.BrowserGestureRequest
import com.fingertipsmcp.model.BrowserInput
import com.fingertipsmcp.model.BrowserKeyRequest
import com.fingertipsmcp.model.BrowserSwipeRequest
import com.fingertipsmcp.model.BrowserTapRequest
import com.fingertipsmcp.model.BrowserTextRequest
import com.fingertipsmcp.model.KeyRequest
import com.fingertipsmcp.model.Point
import com.fingertipsmcp.model.Rect
import com.fingertipsmcp.model.TextRequest
import com.fingertipsmcp.model.TimedPoint
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/**
 * Pointer, key, and text for one page. `touch` is a hardware event after the tab is in front: its
 * app on screen and the tab selected ([showTab]). `cdp` stays on that target: keys and text reach a
 * background tab, but Chrome only takes touch on the tab it is showing, on screen. `cdp-mouse` taps
 * with a mouse click, which reaches a background tab even with Chrome hidden.
 */
internal class PageInput(
    private val touchAt: suspend (Rect, Boolean) -> ActionResult,
    private val swipeAt: suspend (Point, Point, SwipeSpec, Rect) -> ActionResult,
    private val gestureAt: suspend (List<List<TimedPoint>>, Boolean, Rect) -> ActionResult,
    private val pressKey: suspend (KeyRequest) -> ActionResult,
    private val typeText: suspend (TextRequest) -> ActionResult,
    /**
     * Where the app's page starts on screen, and the most of it the page can cover, which
     * [pageOnScreen] trims to the page's viewport. Fails with `content_unavailable` when the page
     * is not shown.
     */
    private val pageBounds: suspend (String?) -> Rect,
    /** Brings the app up when it is not in front, and fails when it does not come. */
    private val appUp: suspend (String?) -> Unit,
    private val quads: suspend (CdpSession, String, TapTarget) -> JsonArray,
    private val focusNode: suspend (CdpSession, String, TapTarget) -> Unit,
    private val target: (String?, String?) -> TapTarget?,
    private val refreshHz: () -> Float = { DEFAULT_REFRESH_HZ },
    private val touchscreen: suspend () -> TouchscreenAxes = { fallbackTouchscreen() },
) : PageInputs {
    private val paths = Humanizer()

    /** A cdp pointer reaches only the tab Chrome is showing, so it is refused for any other. */
    override suspend fun ready(cdp: CdpSession, input: BrowserInput, pointer: Boolean) {
        if (pointer && input == BrowserInput.CDP) requireShowing(cdp)
    }

    override suspend fun tap(
        cdp: CdpSession,
        id: String,
        wanted: TapTarget,
        pkg: String?,
        request: BrowserTapRequest,
    ): ActionResult =
        when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> touchTap(cdp, id, wanted, pkg, request.humanize)
            BrowserInput.CDP -> cdpTap(cdp, id, wanted, request.humanize)
            BrowserInput.CDP_MOUSE -> mouseTap(cdp, id, wanted, request.humanize)
        }

    override fun checkSwipe(request: BrowserSwipeRequest) {
        if (request.input == BrowserInput.CDP_MOUSE) throw mouseOnlyTaps("swipe")
        checkSwipeRequest(request)
    }

    override suspend fun swipe(
        cdp: CdpSession,
        id: String,
        pkg: String?,
        request: BrowserSwipeRequest,
    ): ActionResult {
        val spec =
            SwipeSpec(
                request.durationMs,
                request.fling,
                request.humanize,
                sampleRateHz = refreshHz().takeIf { it > 0f } ?: DEFAULT_REFRESH_HZ,
            )
        return when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> {
                showTab(cdp, pkg)
                val frame = pageBounds(pkg)
                val ends = swipeEnds(cdp, id, request)
                val metrics = cdp.call("Page.getLayoutMetrics")
                val content = pageOnScreen(frame, metrics)
                swipeAt(
                    screenPoint(ends.first.x, ends.first.y, metrics, content),
                    screenPoint(ends.second.x, ends.second.y, metrics, content),
                    spec,
                    content,
                )
            }
            BrowserInput.CDP_MOUSE -> throw mouseOnlyTaps("swipe")
            BrowserInput.CDP -> {
                val metrics = cdp.call("Page.getLayoutMetrics")
                val ends = swipeEnds(cdp, id, request, metrics)
                val path = cdpSwipePath(ends.first, ends.second, spec, metrics, paths)
                val motion = if (spec.fling) FingerMotion.FLING else FingerMotion.DRAG
                dispatchTouchPath(
                    cdp,
                    listOf(path),
                    listOf(paths.finger(path.size, motion, spec.humanize)),
                    axes(),
                    dipScale(metrics),
                )
                cdpPoints(listOf(path))
            }
        }
    }

    override fun checkGesture(request: BrowserGestureRequest) {
        if (request.input == BrowserInput.CDP_MOUSE) throw mouseOnlyTaps("gesture")
        checkGestureRequest(request)
    }

    override suspend fun gesture(
        cdp: CdpSession,
        id: String,
        pkg: String?,
        request: BrowserGestureRequest,
    ): ActionResult =
        when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> {
                showTab(cdp, pkg)
                val frame = pageBounds(pkg)
                val metrics = cdp.call("Page.getLayoutMetrics")
                val content = pageOnScreen(frame, metrics)
                val mapped =
                    request.pointers.map { path ->
                        path.map { point ->
                            val screen = screenPoint(point.x, point.y, metrics, content)
                            point.copy(x = screen.x, y = screen.y)
                        }
                    }
                gestureAt(mapped, request.humanize, content)
            }
            BrowserInput.CDP_MOUSE -> throw mouseOnlyTaps("gesture")
            BrowserInput.CDP -> {
                val metrics = cdp.call("Page.getLayoutMetrics")
                val human = cdpHumanGesture(request.pointers, metrics, request.humanize, paths)
                dispatchTouchPath(cdp, human.pointers, human.fingers, axes(), dipScale(metrics))
                cdpPoints(human.pointers)
            }
        }

    /** Resolves a CDP key before the socket opens. Device keys stay on `input=touch`. */
    override fun prepareKey(request: BrowserKeyRequest): DomKey? =
        when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> null
            BrowserInput.CDP -> domKey(request.key, request.metaState)
            BrowserInput.CDP_MOUSE -> throw mouseOnlyTaps("key")
        }

    override suspend fun key(
        cdp: CdpSession,
        id: String,
        pkg: String?,
        request: BrowserKeyRequest,
        pageKey: DomKey?,
    ): ActionResult =
        when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> {
                showTab(cdp, pkg)
                pressKey(
                    KeyRequest(
                        key = request.key,
                        longPress = request.longPress,
                        metaState = request.metaState,
                        autoWake = false,
                    )
                )
            }
            BrowserInput.CDP -> {
                dispatchDomKey(
                    cdp,
                    pageKey ?: domKey(request.key, request.metaState),
                    CdpModifier.fromMetaState(request.metaState),
                    request.longPress,
                )
                ActionResult(ok = true, backend = "cdp")
            }
            BrowserInput.CDP_MOUSE -> throw mouseOnlyTaps("key")
        }

    override fun prepareText(request: BrowserTextRequest): TapTarget? {
        if (request.input == BrowserInput.CDP_MOUSE) throw mouseOnlyTaps("text")
        return checkTextRequest(request)
    }

    override suspend fun text(
        cdp: CdpSession,
        id: String,
        pkg: String?,
        request: BrowserTextRequest,
        focus: TapTarget?,
    ): ActionResult {
        if (request.input in TOUCH_INPUTS) showTab(cdp, pkg)
        if (focus != null)
            focusField(cdp, id, focus, pkg, request.input)?.let { missed ->
                return missed
            }
        return when (request.input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH ->
                typeText(
                    TextRequest(
                        text = request.text,
                        mode = request.mode,
                        clear = request.clear,
                        submit = request.submit,
                        minDelayMs = request.minDelayMs,
                        maxDelayMs = request.maxDelayMs,
                        autoWake = false,
                    )
                )
            BrowserInput.CDP -> {
                dispatchInsertText(cdp, request.text, request.clear, request.submit)
                ActionResult(ok = true, backend = "cdp")
            }
            BrowserInput.CDP_MOUSE -> throw mouseOnlyTaps("text")
        }
    }

    private suspend fun touchTap(
        cdp: CdpSession,
        id: String,
        wanted: TapTarget,
        pkg: String?,
        humanize: Boolean,
    ): ActionResult {
        showTab(cdp, pkg)
        val frame = pageBounds(pkg)
        val boxes = quads(cdp, id, wanted)
        val metrics = cdp.call("Page.getLayoutMetrics")
        return touchAt(screenTarget(boxes, metrics, pageOnScreen(frame, metrics)), humanize)
    }

    private suspend fun cdpTap(
        cdp: CdpSession,
        id: String,
        wanted: TapTarget,
        humanize: Boolean,
    ): ActionResult {
        val boxes = quads(cdp, id, wanted)
        val metrics = cdp.call("Page.getLayoutMetrics")
        val path = cdpTapPath(boxes, metrics, humanize, paths)
        dispatchTouchPath(
            cdp,
            listOf(path),
            listOf(paths.finger(path.size, FingerMotion.PRESS, humanize)),
            axes(),
            dipScale(metrics),
        )
        val down = path.first()
        return ActionResult(ok = true, backend = "cdp", points = listOf(Point(down.x, down.y)))
    }

    private suspend fun mouseTap(
        cdp: CdpSession,
        id: String,
        wanted: TapTarget,
        humanize: Boolean,
    ): ActionResult {
        val boxes = quads(cdp, id, wanted)
        val path = cdpTapPath(boxes, cdp.call("Page.getLayoutMetrics"), humanize, paths)
        dispatchMouseClick(cdp, path)
        val down = path.first()
        return ActionResult(
            ok = true,
            backend = "cdp-mouse",
            points = listOf(Point(down.x, down.y)),
        )
    }

    private fun mouseOnlyTaps(what: String): ApiException =
        ApiException.badRequest(
            "input cdp-mouse only taps. For a $what, use input cdp with Chrome on screen, " +
                "input touch, or browser_eval."
        )

    /**
     * The touchscreen's axes, which give a cdp touch its pressure and size. A helper that cannot
     * say fails the touch: the placeholder axes run 0 to 1, so every contact would be a fraction of
     * a pixel, unlike any finger.
     */
    private suspend fun axes(): TouchscreenAxes = touchscreen()

    /**
     * Brings the app up, then selects the tab, before every touch input. In that order, since
     * Chrome coming forward can select another tab after this one. Unlike a read's show, this does
     * not wait for the page's text to settle, since input acts on what is there.
     */
    private suspend fun showTab(cdp: CdpSession, pkg: String?) {
        appUp(pkg)
        selectTab(cdp)
    }

    private fun cdpPoints(pointers: List<List<TimedPoint>>): ActionResult {
        val points = pointers.flatMap { path ->
            if (path.size > 1) listOf(path.first(), path.last()) else listOf(path.first())
        }
        return ActionResult(ok = true, backend = "cdp", points = points.map { Point(it.x, it.y) })
    }

    private suspend fun swipeEnds(
        cdp: CdpSession,
        id: String,
        request: BrowserSwipeRequest,
        metrics: JsonObject? = null,
    ): Pair<Point, Point> {
        val from = request.from
        val to = request.to
        if (from != null && to != null) return from to to
        val direction =
            request.direction ?: throw ApiException.badRequest("Pass from and to, or a direction")
        val boxes = target(request.ref, request.selector)?.let { quads(cdp, id, it) }
        val frame = metrics ?: cdp.call("Page.getLayoutMetrics")
        return directionSwipe(boxes, frame, direction, request.distance)
    }

    /**
     * Focuses the field [focus] names. A focusing touch that did not land is returned, so the text
     * is not typed into whatever field had focus before.
     */
    private suspend fun focusField(
        cdp: CdpSession,
        id: String,
        focus: TapTarget,
        pkg: String?,
        input: BrowserInput,
    ): ActionResult? =
        when (input) {
            BrowserInput.AUTO,
            BrowserInput.TOUCH -> {
                val frame = pageBounds(pkg)
                val boxes = quads(cdp, id, focus)
                val metrics = cdp.call("Page.getLayoutMetrics")
                val rect = screenTarget(boxes, metrics, pageOnScreen(frame, metrics))
                // Humanized like any other touch: the request has no switch for it.
                touchAt(rect, true).takeUnless { it.ok }
            }
            BrowserInput.CDP,
            BrowserInput.CDP_MOUSE -> {
                focusNode(cdp, id, focus)
                null
            }
        }

    private companion object {
        const val DEFAULT_REFRESH_HZ = 60f
    }
}
