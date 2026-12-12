package com.fingertipsmcp.stream

import kotlin.random.Random
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RedrawPlanTest {
    private val plan = RedrawPlan(settleMs = longArrayOf(100, 300, 700), idleMs = 4_000)

    private fun millis(value: Long): Long = value * MS

    /** Runs the relay's loop from [startMs] to [endMs] and returns when it redrew, in ms. */
    private fun redrawsUntil(startMs: Long, endMs: Long): List<Long> {
        val drawn = ArrayList<Long>()
        var now = millis(startMs)
        while (true) {
            now += plan.delayNs(now) ?: return drawn
            if (now > millis(endMs)) return drawn
            if (plan.due(now)) {
                plan.drew(now)
                drawn += now / MS
            }
        }
    }

    private fun mirror(atMs: Long) {
        plan.mirrored(millis(atMs))
        plan.drew(millis(atMs))
    }

    @Test
    fun `nothing due before a frame`() {
        assertFalse(plan.due(millis(10_000)))
        assertNull(plan.delayNs(millis(10_000)))
    }

    @Test
    fun `still screen settles, idles`() {
        mirror(1_000)
        assertEquals(
            listOf(1_100L, 1_300L, 1_700L, 5_700L, 9_700L, 13_700L),
            redrawsUntil(1_000, 14_000),
        )
    }

    @Test
    fun `moving screen gets no redraws`() {
        var now = 0L
        repeat(60) {
            mirror(now)
            assertFalse(plan.due(millis(now + 33)))
            now += 33
        }
    }

    @Test
    fun `motion restarts settling`() {
        mirror(0)
        assertEquals(listOf(100L, 300L, 700L), redrawsUntil(0, 1_000))
        mirror(2_000)
        assertEquals(listOf(2_100L, 2_300L, 2_700L), redrawsUntil(2_000, 3_000))
    }

    @Test
    fun `join redraw delays idle`() {
        mirror(0)
        redrawsUntil(0, 1_000)
        plan.drew(millis(3_000))
        assertFalse(plan.due(millis(4_700)))
        assertTrue(plan.due(millis(7_000)))
    }

    @Test
    fun `works on a negative clock`() {
        // System.nanoTime has an arbitrary origin.
        val paced = RedrawPlan(gapNs = millis(100))
        paced.mirrored(-millis(5_000))
        assertTrue(paced.due(-millis(5_000)))
        paced.drew(-millis(5_000))
        paced.mirrored(-millis(4_990))
        assertFalse(paced.due(-millis(4_950)))
        assertTrue(paced.due(-millis(4_900)))
    }

    /** One draw by the relay: when it started, and the newest mirrored frame it showed. */
    private data class Draw(val atNs: Long, val frame: Int)

    /**
     * Replays the relay's loop in virtual time, as its thread would run it. [mirrorsNs] are when
     * the mirror sent frames, numbered from 1, and [redrawsNs] when a viewer asked for a redraw.
     * Timer ticks are at whole ms, as `postAtTime` makes them, plus [jitterNs] of the tick's time.
     * A draw holds the thread for [costNs], so what arrives meanwhile is handled after it.
     */
    private fun replay(
        gapNs: Long,
        mirrorsNs: List<Long>,
        redrawsNs: List<Long> = emptyList(),
        endNs: Long,
        jitterNs: (Long) -> Long = { 0 },
        costNs: (Int) -> Long = { 0 },
    ): List<Draw> {
        val paced = RedrawPlan(settleMs = longArrayOf(100, 300, 700), idleMs = 4_000, gapNs = gapNs)
        val events =
            (mirrorsNs.map { it to true } + redrawsNs.map { it to false }).sortedBy { it.first }
        val draws = ArrayList<Draw>()
        var frame = 0
        var next = 0
        var now = 0L
        while (true) {
            val nextEvent = events.getOrNull(next)?.first
            val tickMs = paced.delayNs(now)?.let { RedrawPlan.tickAtMs(now, it) }
            val nextTick = tickMs?.let { it * MS + jitterNs(it * MS) }
            now = maxOf(now, listOfNotNull(nextEvent, nextTick).minOrNull() ?: return draws)
            if (now > endNs) return draws
            while (next < events.size && events[next].first <= now) {
                if (events[next++].second) {
                    frame++
                    paced.mirrored(now)
                } else {
                    paced.redrawRequested(now)
                }
            }
            if (paced.due(now)) {
                paced.drew(now)
                draws += Draw(now, frame)
                now += costNs(draws.size)
            }
        }
    }

    private fun every(periodNs: Long, untilNs: Long): List<Long> =
        generateSequence(0L) { it + periodNs }.takeWhile { it <= untilNs }.toList()

    @Test
    fun `burst draws its last frame`() {
        val draws =
            replay(
                gapNs = millis(100),
                mirrorsNs = listOf(0, millis(10), millis(20), millis(30)),
                endNs = millis(1_000),
            )
        assertEquals(listOf(Draw(0, 1), Draw(millis(100), 4)), draws.take(2))
    }

    @Test
    fun `last animation frame arrives`() {
        val mirrors = every(millis(16), millis(1_000))
        val draws = replay(gapNs = millis(100), mirrorsNs = mirrors, endNs = millis(2_000))
        val after = draws.first { it.atNs > millis(1_000) }
        assertEquals(mirrors.size, after.frame)
        assertTrue(after.atNs <= millis(1_000 + 100))
    }

    @Test
    fun `draws keep the rate`() {
        // 62.5 frames a second into a cap of 30, with each draw taking 2 ms.
        val gap = RedrawPlan.gapNs(30)
        val draws =
            replay(
                gapNs = gap,
                mirrorsNs = every(millis(16), millis(10_000)),
                endNs = millis(10_000),
            ) {
                millis(2)
            }
        // A draw can start a timer tick late, so one interval may be shorter than the gap, but no
        // more than a tick, and the timeline holds the rate.
        assertTrue(draws.zipWithNext().all { (a, b) -> b.atNs - a.atNs >= gap - MS })
        assertRate(30, draws.size, millis(10_000))
    }

    @Test
    fun `late timers keep the rate`() {
        // A timer that wakes up to 10 ms late, as the relay's did on a loaded emulator, into a cap
        // of 30 from a 62.5 Hz mirror. It must not slow the stream.
        val random = Random(SEED)
        val draws =
            replay(
                gapNs = RedrawPlan.gapNs(30),
                mirrorsNs = every(millis(16), millis(10_000)),
                endNs = millis(10_000),
                jitterNs = { random.nextLong(millis(10)) },
            ) {
                millis(2)
            }
        assertRate(30, draws.size, millis(10_000))
    }

    @Test
    fun `a late tick makes no burst`() {
        // At `fps=30` a frame at 10 ms waits for the slot at 33.3 ms, and its timer wakes 40 ms
        // late, over the half gap of slack. A frame at 80 ms is past the slot the old rule would
        // have kept, but must wait a full gap after the late draw.
        val gap = RedrawPlan.gapNs(30)
        val draws =
            replay(
                gapNs = gap,
                mirrorsNs = listOf(0, millis(10), millis(80)),
                endNs = millis(150),
                jitterNs = { at -> if (at in millis(30)..millis(40)) millis(40) else 0 },
            )
        assertEquals(listOf(Draw(0, 1), Draw(millis(74), 2), Draw(millis(108), 3)), draws.take(3))
        assertTrue(draws.zipWithNext().all { (a, b) -> b.atNs - a.atNs >= gap / 2 })
    }

    @Test
    fun `fps 60 loses no frame`() {
        // A 60 Hz mirror at the cap, with 3 ms draws and ms timer ticks. The old gap, rounded up
        // to 17 ms and counted from the end of the last draw, ran at 52 and dropped a frame in 9.
        val mirrors = every(16_666_667, millis(10_000))
        val draws =
            replay(gapNs = RedrawPlan.gapNs(60), mirrorsNs = mirrors, endNs = millis(11_000)) {
                millis(3)
            }
        assertEquals(mirrors.size, draws.count { it.atNs <= millis(10_000) })
        assertEquals(mirrors.size, draws.map { it.frame }.toSet().size)
        assertRate(60, draws.count { it.atNs <= millis(10_000) }, millis(10_000))
    }

    @Test
    fun `a slow mirror is not held back`() {
        val mirrors = listOf(0L, millis(200), millis(400), millis(600))
        val draws = replay(gapNs = millis(100), mirrorsNs = mirrors, endNs = millis(650))
        assertEquals(mirrors, draws.map { it.atNs }.filter { it in mirrors })
    }

    @Test
    fun `a stall makes no burst`() {
        // The first draw holds the thread for 500 ms, while four frames arrive. The draw after
        // it starts 400 ms after it was due, so the timeline starts again there: a frame that
        // arrives 20 ms later waits for a full gap instead of being drawn at once.
        val gap = millis(100)
        val draws =
            replay(
                gapNs = gap,
                mirrorsNs =
                    listOf(0, millis(100), millis(200), millis(300), millis(400), millis(520)),
                endNs = millis(2_000),
            ) {
                if (it == 1) millis(500) else 0
            }
        assertEquals(
            listOf(Draw(0, 1), Draw(millis(500), 5), Draw(millis(600), 6)),
            draws.take(3),
        )
        assertTrue(draws.drop(1).zipWithNext().all { (a, b) -> b.atNs - a.atNs >= gap })
    }

    @Test
    fun `no burst after a still screen`() {
        val gap = millis(100)
        val burst = listOf(millis(10_000), millis(10_001), millis(10_002), millis(10_003))
        val draws = replay(gapNs = gap, mirrorsNs = listOf(0L) + burst, endNs = millis(10_300))
        assertEquals(
            listOf(Draw(millis(10_000), 2), Draw(millis(10_100), 5)),
            draws.filter { it.atNs >= millis(10_000) }.take(2),
        )
    }

    @Test
    fun `join redraw waits for the gap`() {
        // The settle redraws are at 0, 100 and 300. A redraw asked for at 350 is 50 ms after the
        // last draw, so it goes at 400 instead of being dropped by the encoder.
        val draws =
            replay(
                gapNs = millis(100),
                mirrorsNs = listOf(0),
                redrawsNs = listOf(millis(350)),
                endNs = millis(1_000),
            )
        assertEquals(listOf(0L, 100L, 300L, 400L, 700L), draws.map { it.atNs / MS })
    }

    @Test
    fun `join redraw on still screen`() {
        val draws =
            replay(
                gapNs = millis(100),
                mirrorsNs = listOf(0),
                redrawsNs = listOf(millis(2_000)),
                endNs = millis(2_500),
            )
        assertTrue(draws.any { it.atNs == millis(2_000) })
    }

    @Test
    fun `burst still settles`() {
        val draws =
            replay(
                gapNs = millis(100),
                mirrorsNs = listOf(0, millis(10), millis(20), millis(30)),
                endNs = millis(1_500),
            )
        assertEquals(listOf(0L, 100L, 200L, 400L, 800L), draws.map { it.atNs / MS })
    }

    @Test
    fun `change between slots`() {
        // A settle draw at 100, a change at 290 drawn at once, and the next frame at 300. The
        // slot after the change must be a full gap from it, not from the settle draw.
        val gap = millis(100)
        val draws =
            replay(
                gapNs = gap,
                mirrorsNs = listOf(0, millis(290), millis(300)),
                endNs = millis(1_000),
            )
        assertEquals(
            listOf(Draw(0, 1), Draw(millis(100), 1), Draw(millis(290), 2), Draw(millis(390), 3)),
            draws.take(4),
        )
    }

    @Test
    fun `join between slots`() {
        // The settle redraws are at 0, 100 and 300. A join at 250 is drawn at once, 150 ms after
        // the last draw, and the settle redraw due at 300 waits a gap after it.
        val draws =
            replay(
                gapNs = millis(100),
                mirrorsNs = listOf(0),
                redrawsNs = listOf(millis(250)),
                endNs = millis(1_000),
            )
        assertEquals(listOf(0L, 100L, 250L, 350L, 700L), draws.map { it.atNs / MS })
    }

    @Test
    fun `random arrivals keep the gap`() {
        val random = Random(SEED)
        repeat(SCENARIOS) { _ ->
            val gap = RedrawPlan.gapNs(listOf(5, 10, 30, 60).random(random))
            val mirrors = List(random.nextInt(1, 40)) { random.nextLong(millis(3_000)) }.sorted()
            val joins =
                List(random.nextInt(0, 6)) { random.nextLong(millis(3_000)) }
                    .filter { join -> join >= mirrors.first() }
            val draws =
                replay(
                    gapNs = gap,
                    mirrorsNs = mirrors,
                    redrawsNs = joins,
                    endNs = millis(8_000),
                    jitterNs = { random.nextLong(millis(3)) },
                ) {
                    random.nextLong(millis(3))
                }
            val spacing = draws.zipWithNext().minOfOrNull { (a, b) -> b.atNs - a.atNs } ?: gap
            assertTrue(spacing >= gap - maxOf(RedrawPlan.TIMER_SLACK_NS, gap / 2)) {
                "draws $spacing ns apart at gap $gap, mirrors $mirrors, joins $joins"
            }
            assertTrue(draws.any { draw -> draw.frame == mirrors.size }) { "last frame lost" }
            for (join in joins) {
                assertTrue(draws.any { d -> d.atNs >= join && d.atNs <= join + gap + millis(20) }) {
                    "join at $join not drawn, gap $gap, mirrors $mirrors"
                }
            }
        }
    }

    @Test
    fun `a tick is never early`() {
        val random = Random(SEED)
        repeat(SCENARIOS * 10) { _ ->
            val now = random.nextLong(1_000_000_000_000L)
            val delay = random.nextLong(1, millis(4_000))
            val tick = RedrawPlan.tickAtMs(now, delay) * MS
            assertTrue(tick >= now + delay && tick < now + delay + MS) {
                "now $now delay $delay tick $tick"
            }
        }
    }

    @Test
    fun `gap is the exact period`() {
        assertEquals(1_000_000_000L, RedrawPlan.gapNs(1))
        assertEquals(100_000_000L, RedrawPlan.gapNs(10))
        assertEquals(16_666_666L, RedrawPlan.gapNs(60))
    }

    private fun assertRate(fps: Int, draws: Int, spanNs: Long) {
        val expected = fps * spanNs / 1e9
        assertTrue(draws > expected * 0.99 && draws < expected * 1.01 + 1) {
            "$draws draws in ${spanNs / MS} ms, expected about $expected"
        }
    }

    private companion object {
        const val MS = 1_000_000L
        const val SEED = 42
        const val SCENARIOS = 300
    }
}
