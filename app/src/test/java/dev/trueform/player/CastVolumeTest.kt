package dev.trueform.player

import dev.trueform.player.cast.CastVolume
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/** docs/plan/07-chromecast.md T4: the volume keys against receivers that report late, take their time or have other steps. */
class CastVolumeTest {
    /** Time that moves only in [run]. */
    private class Clock {
        var now = 0L
        private val due = ArrayList<Pair<Long, Runnable>>()
        fun after(r: Runnable, ms: Long) { due += (now + ms) to r }
        fun cancel(r: Runnable) { due.removeAll { it.second === r } }
        fun run(ms: Long) {
            val end = now + ms
            while (true) {
                val next = due.filter { it.first <= end }.minByOrNull { it.first } ?: break
                due.remove(next)
                now = next.first
                next.second.run()
            }
            now = end
        }
    }

    /** A TV that carries out one request after the other, [latency] ms each, and reports the level it is then at. */
    private class Tv(val clock: Clock, var level: Double, val latency: Long, val steps: Int = 100) {
        var report: (Double) -> Unit = {}
        val levels = arrayListOf(level)
        var requests = 0
        private var free = 0L
        fun ask(v: Double) {
            requests++
            free = maxOf(free, clock.now) + latency
            clock.after({ move((v * steps).roundToInt() / steps.toDouble()) }, free - clock.now)
        }
        fun move(to: Double) {
            val changed = to != level
            level = to
            levels += to
            if (changed) report(to)
        }
        fun wentUp() = levels.zipWithNext().any { (a, b) -> b > a + 1e-6 }
    }

    private class Phone(val clock: Clock, val tv: Tv) {
        val shown = ArrayList<Int>()
        val volume = CastVolume(clock::after, clock::cancel).also { v ->
            v.onChange = { v.level?.let { shown += it } }
            v.attach(tv.level, tv::ask)
            tv.report = v::report
        }
        fun press(by: Int, times: Int, every: Long) = repeat(times) { volume.step(by); clock.run(every) }
        fun shownWentUp() = shown.zipWithNext().any { (a, b) -> b > a }
    }

    private fun phone(level: Double, latency: Long, steps: Int = 100): Phone {
        val clock = Clock()
        return Phone(clock, Tv(clock, level, latency, steps))
    }

    /** What Media3 1.11.1 does (RemoteCastPlayer): a step from the last report. The simulated TV has to show the fault. */
    @Test
    fun countingFromTheLastReportTurnsTheTvUp() {
        val clock = Clock()
        val tv = Tv(clock, 0.5, 300)
        var level = 10
        tv.report = { level = (it * 20).roundToInt() }
        repeat(8) { level--; tv.ask(level / 20.0); clock.run(120) }
        clock.run(5000)
        assertTrue("${tv.levels}", tv.wentUp())
    }

    @Test
    fun downOnlyGoesDown() {
        for (latency in listOf(20L, 150L, 300L, 700L, 1500L)) for (every in listOf(50L, 120L, 400L)) {
            val p = phone(0.5, latency)
            p.press(-1, 8, every)
            p.clock.run(12_000)
            val what = "latency $latency, a press every $every ms: TV ${p.tv.levels}, shown ${p.shown}"
            assertFalse(what, p.tv.wentUp())
            assertEquals(what, 0.1, p.tv.level, 1e-6)
            assertEquals(what, 2, p.volume.level)
            assertFalse(what, p.shownWentUp())
        }
    }

    @Test
    fun aHeldKeyDoesNotQueueUp() {
        val p = phone(1.0, 400)
        p.press(-1, 20, 50)
        p.clock.run(900)
        assertEquals("${p.tv.levels}", 0.0, p.tv.level, 1e-6)   // there within a second after the key is let go
        assertTrue("${p.tv.requests} requests", p.tv.requests <= 5)
        val before = p.tv.requests
        p.press(-1, 3, 200)   // at the bottom: nothing to ask for, and up works at once
        assertEquals(before, p.tv.requests)
        p.press(1, 1, 450)
        assertEquals(0.05, p.tv.level, 1e-6)
    }

    @Test
    fun theSliderEndsWhereItWasLeft() {
        val p = phone(0.2, 300)
        for (v in 5..15) { p.volume.set(v); p.clock.run(30) }
        p.volume.set(12)
        p.clock.run(5000)
        assertEquals(0.6, p.tv.level, 1e-6)
        assertEquals(12, p.volume.level)
    }

    @Test
    fun theTvsOwnRemoteCounts() {
        val p = phone(0.5, 100)
        p.tv.move(0.32)
        assertEquals(6, p.volume.level)
        p.press(-1, 1, 500)   // from 32 %, not from the 30 % that is shown
        assertEquals(0.27, p.tv.level, 1e-6)
        p.tv.move(0.8)        // right after a press the phone keeps showing what it asked for, then what is true
        assertEquals(5, p.volume.level)
        p.clock.run(CastVolume.QUIET_MS + 1)
        assertEquals(16, p.volume.level)
    }

    @Test
    fun aReceiverWithCoarserStepsReachesTheEnd() {
        for (steps in listOf(15, 25, 30, 100)) for (every in listOf(300L, 4000L)) {
            val p = phone(1.0, 100, steps)
            p.press(-1, 31, every)
            p.clock.run(5000)
            assertFalse("$steps steps, $every ms: ${p.tv.levels}", p.tv.wentUp())
            assertEquals("$steps steps, $every ms: ${p.tv.levels}", 0.0, p.tv.level, 1e-6)
        }
    }

    @Test
    fun aReceiverThatDoesNotFollow() {
        val p = phone(0.5, 100)
        val asked = ArrayList<Double>()
        p.volume.attach(0.5) { asked += it }   // it answers nothing
        p.press(-1, 2, 100)
        assertEquals(8, p.volume.level)
        assertEquals(listOf(0.45), asked)
        p.clock.run(CastVolume.PATIENCE_MS)
        assertEquals(listOf(0.45, 0.4), asked)
        p.clock.run(CastVolume.QUIET_MS)
        assertEquals(10, p.volume.level)       // the truth again
    }

    @Test
    fun withoutAReceiver() {
        val p = phone(0.5, 100)
        p.volume.step(-1)
        p.volume.detach()
        val shown = p.shown.size
        p.clock.run(10_000)
        assertNull(p.volume.level)
        assertFalse(p.volume.step(1))
        assertFalse(p.volume.set(3))
        assertEquals(shown, p.shown.size)
        assertEquals(1, p.tv.requests)
    }
}
