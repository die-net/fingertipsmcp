package com.fingertipsmcp.stream

/**
 * When [FrameRelay] draws onto the encoder's surface, on a clock in nanoseconds. Draws are at most
 * `fps` a second, so what the plan has to guarantee is that no two draws start closer than [gapNs],
 * less [slackNs] for a timer that wakes late, and that no more is lost than that needs.
 *
 * The plan is a few facts, each set in one place, and one function of them, [dueAt]:
 * - [hasFrame]: the mirror has sent a frame. Set by [mirrored]. Nothing is drawn before it.
 * - [freshSinceNs]: when the oldest mirrored frame not yet drawn arrived. Set by [mirrored],
 *   cleared by [drew]. The texture holds only the latest frame, so frames that arrive before a draw
 *   are skipped and the latest is drawn.
 * - [redrawSinceNs]: when a client first asked for a redraw that has not happened, such as a viewer
 *   waiting for a key frame. Set by [redrawRequested], cleared by [drew].
 * - [lastMirrorDrawNs] and [settled]: the start of the last draw that showed a new mirrored frame,
 *   and how many of [settleMs] after it have passed. Set by [drew]. A few redraws at those times
 *   let the encoder sharpen a picture it blurred while things moved.
 * - [lastDrawNs]: the start of the last draw of any kind. Set by [drew]. One redraw every [idleMs]
 *   after it tells a viewer the stream is alive on a still screen.
 * - [slotNs]: the earliest the next draw may start, which is the pacing. Set by [drew].
 *
 * A draw is due at the later of [slotNs] and the earliest of its reasons: a mirrored frame, a
 * redraw request, the next settle time, or the idle time. So a frame that arrives before the slot
 * waits for it, a request made meanwhile joins that draw, and nothing is drawn sooner than the
 * slot.
 *
 * [drew] sets the next slot from when the draw was due, not from when it ended, so what a draw
 * costs does not count against the rate. If the draw started within [slackNs] of its due time, a
 * timer woke late, and the timeline goes on from the due time: later slots keep their places and
 * the stream holds `fps`. Otherwise the draw started late for another reason, such as a stall, and
 * the timeline starts again from the start, so the frames that queued up are not drawn back to
 * back. Either way the next slot is a full gap after the due time or the start, so two draws are
 * never closer than [gapNs] less [slackNs]. A mirror no faster than the cap is not held back.
 *
 * [slackNs] is half a gap, and at least [TIMER_SLACK_NS]. On a loaded emulator the relay's timer
 * woke 1 to 2 ms late at the median and 13 to 16 ms at the 90th percentile at `fps=30`, and a slack
 * of 2 ms restarted the timeline so often that the stream ran at 25 frames a second. Half a gap
 * holds the rate through that and keeps draws at least half a gap apart. It is a trade, not a
 * measured optimum, and a phone's timer jitter was not measured.
 *
 * A draw counts for every settle time it has passed, so a long gap, such as at a low frame rate,
 * does not make up the draws it skipped.
 *
 * Not thread-safe; the relay uses it on its own thread.
 */
internal class RedrawPlan(
    settleMs: LongArray = SETTLE_MS,
    idleMs: Long = IDLE_MS,
    private val gapNs: Long = 0,
) {
    /** How late a draw may start and still count as a late timer. */
    private val slackNs = maxOf(TIMER_SLACK_NS, gapNs / 2)

    private val settleNs = LongArray(settleMs.size) { settleMs[it] * NS_PER_MS }
    private val idleNs = idleMs * NS_PER_MS
    private var hasFrame = false
    private var freshSinceNs = NEVER
    private var redrawSinceNs = NEVER
    private var lastMirrorDrawNs = NEVER
    private var settled = 0
    private var lastDrawNs = NEVER
    private var slotNs = LONG_AGO

    /** A new frame came from the mirror at [nowNs]. */
    fun mirrored(nowNs: Long) {
        hasFrame = true
        freshSinceNs = minOf(freshSinceNs, nowNs)
    }

    /**
     * A client needs the last frame drawn again at [nowNs], such as a viewer waiting for a key
     * frame.
     */
    fun redrawRequested(nowNs: Long) {
        if (hasFrame) redrawSinceNs = minOf(redrawSinceNs, nowNs)
    }

    /**
     * The relay started a draw at [startNs], for a mirrored frame or a redraw. This is the time
     * [due] last said yes at, not when the draw ended.
     */
    fun drew(startNs: Long) {
        val dueNs = dueAt()
        val onTime = dueNs != NEVER && startNs - dueNs <= slackNs
        slotNs = (if (onTime) dueNs else startNs) + gapNs
        lastDrawNs = startNs
        if (freshSinceNs != NEVER) {
            lastMirrorDrawNs = startNs
            settled = 0
        }
        freshSinceNs = NEVER
        redrawSinceNs = NEVER
        while (settled < settleNs.size && startNs >= settleDueNs(settled)) settled++
    }

    /** Whether a draw is due at [nowNs]. Nothing is due until the mirror sends a frame. */
    fun due(nowNs: Long): Boolean = hasFrame && nowNs >= dueAt()

    /** Nanoseconds from [nowNs] until the next draw is due, or null before the first frame. */
    fun delayNs(nowNs: Long): Long? {
        if (!hasFrame) return null
        val at = dueAt()
        return if (at <= nowNs) 1 else at - nowNs
    }

    private fun dueAt(): Long = maxOf(slotNs, reasonDueNs())

    private fun reasonDueNs(): Long {
        val settle = if (settled < settleNs.size) settleDueNs(settled) else NEVER
        val idle = if (lastDrawNs == NEVER) NEVER else lastDrawNs + idleNs
        return minOf(freshSinceNs, redrawSinceNs, settle, idle)
    }

    private fun settleDueNs(index: Int): Long =
        if (lastMirrorDrawNs == NEVER) NEVER else lastMirrorDrawNs + settleNs[index]

    companion object {
        /** Redraws after the screen stops changing, in ms after its last frame. */
        val SETTLE_MS = longArrayOf(100, 300, 700)

        /** Longest gap between frames on a still screen. The viewer's stall check waits longer. */
        const val IDLE_MS = 4_000L

        const val NS_PER_MS = 1_000_000L

        /**
         * The least lateness a timer is allowed, for a gap shorter than twice this. The relay's
         * tick rounds up to a whole ms, so this is above that.
         */
        const val TIMER_SLACK_NS = 2 * NS_PER_MS

        /**
         * The `uptimeMillis` to post a tick at for a draw due [delayNs] after [nowNs], read from
         * the same clock. Rounded up, so the Looper does not run the tick before the draw is due.
         */
        fun tickAtMs(nowNs: Long, delayNs: Long): Long =
            (nowNs + delayNs + NS_PER_MS - 1) / NS_PER_MS

        /** The time between draws that holds the stream to [fps] frames a second. */
        fun gapNs(fps: Int): Long = 1_000_000_000L / fps

        /** No time yet: later than any other, so a minimum ignores it. */
        private const val NEVER = Long.MAX_VALUE

        /** Before any draw: earlier than any other, since the clock's origin is arbitrary. */
        private const val LONG_AGO = Long.MIN_VALUE
    }
}
