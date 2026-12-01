package com.spop.poverlay.control

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.pow

/**
 * Dec 1 (Test 1): the 165 W start came 4 s into pedaling, at 75 rpm on the warm-up's level 48 (163 W), so it was
 * a "small change" and nothing jumped. Cadence went on to 88 rpm, level 48 gave ~195 W, and the trim took 23 s to
 * walk 48 -> 42. A miss like that now gets one modeled jump once cadence is steady.
 */
class ErgCatchUpTest {
    private var now = 1000L
    private var level = 48
    private val history = ArrayDeque<Pair<Long, Int>>()
    private val control = BikeControl(true, { now }) { level = it; true }
    private val trace = mutableListOf<String>()
    /** When each catch-up happened (test clock). */
    private val catchUpAt = mutableListOf<Long>()

    init {
        control.trace = { trace += it; if (it.startsWith("catch-up")) catchUpAt += now }
        // The Dec 1 trim walked ~0.45 levels/s at a 25 W miss (wattsPerLevel ~10.8): about this gain.
        control.tune(2, .003f)
    }

    /** The real bike, a little off the model; its reading trails the level by 0.4 s. */
    private fun watts(cadence: Float): Float {
        val shown = history.lastOrNull { it.first <= now - 400 }?.second ?: level
        return PowerModel.seedWatts(shown) * 0.985f * (cadence / 90f).pow(1.7f)
    }
    private fun cmd(vararg b: Int) = control.procedure("ble:t", b.map { it.toByte() }.toByteArray())
    private fun target(w: Int) = cmd(5, w and 255, w shr 8)

    /** Rides [seconds] with cadence from [cadence] (seconds since this call -> rpm); returns watts per second. */
    private fun ride(seconds: Int, cadence: (Float) -> Float): List<Float> {
        val out = mutableListOf<Float>()
        repeat(seconds * 10) { i ->
            now += 100
            val c = cadence(i / 10f)
            history.addLast(now to level); while (history.size > 40) history.removeFirst()
            if (i % 2 == 0) control.acceptSample(BikeSample(watts(c), c, level, now))
            control.tick()
            if (i % 10 == 9) out += watts(c)
        }
        return out
    }

    /**
     * Pedaling from rest as on Dec 1: 0 -> 75 rpm over 4 s, 75 -> 85 over the next 3.5 s, then a slow climb to
     * [steady] over 9 s (slow enough to count as steady), then held.
     */
    private fun spinUp(steady: Float): (Float) -> Float = { t ->
        val mid = minOf(85f, steady)
        when {
            t < 4f -> 75f * t / 4f
            t < 7.5f -> 75f + (mid - 75f) * (t - 4f) / 3.5f
            t < 16.5f -> mid + (steady - mid) * (t - 7.5f) / 9f
            else -> steady
        }
    }

    /** The level whose watts at [cadence] are closest to [w]. */
    private fun levelFor(w: Float, cadence: Float) =
        (20..80).minBy { abs(PowerModel.seedWatts(it) * 0.985f * (cadence / 90f).pow(1.7f) - w) }

    private fun startLikeDec1(steady: Float): List<Float> {
        level = levelFor(165f, 75f)
        ride(2) { 0f }
        assertEquals(1, cmd(0).result)
        val first = ride(4, spinUp(steady))            // 4 s of pedaling, now at 75 rpm on a level giving ~165 W
        target(165)
        return first + ride(40) { t -> spinUp(steady)(t + 4f) }
    }

    @Test fun aStartThatDriftsFarOffWithRisingCadenceCatchesUpQuickly() {
        // Without the catch-up this bike takes 14 s to hold within 10 W (the real one took 23 s); the jump is sized
        // for 85 rpm and the trim follows the last 5 rpm of the climb.
        val w = startLikeDec1(90f).drop(6)
        val settled = (w.indices).firstOrNull { j -> w.drop(j).take(10).let { it.size == 10 && it.all { x -> abs(x - 165f) <= 10f } } }
        val log = trace.filter { it.startsWith("catch-up") || it.startsWith("write") || it.startsWith("spin-up") }
        assertNotNull("never settled: $w\n$log", settled)
        assertTrue("took ${settled}s to settle near 165 W: $w\n$log", settled!! <= 12)
        assertEquals("one catch-up per target: $log", 1, trace.count { it.startsWith("catch-up") && "jump to=" in it })
    }

    @Test fun aStartThatStaysCloseIsLeftToTheTrim() {
        startLikeDec1(76f)
        assertEquals("no catch-up when the miss stays small: $trace", 0, trace.count { it.startsWith("catch-up") })
    }

    @Test fun aTargetThatJumpedOnArrivalNeverCatchesUp() {
        level = 40
        ride(2) { 0f }
        assertEquals(1, cmd(0).result)
        ride(20) { 90f }
        target(300); ride(30) { 90f }
        assertTrue("jumped on arrival: $trace", trace.any { it.startsWith("target") && "jump to=" in it })
        assertEquals("no catch-up after a jump: $trace", 0, trace.count { it.startsWith("catch-up") })
    }

    /**
     * Riding steadily at 90 rpm on a small-change target, then cadence goes to [after] over [fade] s and is held.
     * Returns (level when the change began, time the change ended).
     */
    private fun steadyThenCadence(after: Float, fade: Float, watts: Int = 165): Pair<Int, Long> {
        level = levelFor(watts.toFloat(), 90f)
        ride(2) { 0f }
        assertEquals(1, cmd(0).result)
        ride(20) { 90f }
        target(watts)                                  // within 15 W: no jump on arrival
        ride(10) { 90f }
        val start = level
        val fadeEnd = now + (fade * 1000).toLong()
        ride(40) { t -> if (t < fade) 90f + (after - 90f) * t / fade else after }
        return start to fadeEnd
    }

    @Test fun aFadingCadenceIsNotChasedWithAJump() {
        val (_, fadeEnd) = steadyThenCadence(60f, 12f)
        // Steady again only from fadeEnd: the hold (1.5 s of steady cadence) can't complete before it.
        assertTrue("caught up during the fade (ended at $fadeEnd): $catchUpAt ${trace.filter { it.startsWith("catch-up") }}",
            catchUpAt.all { it >= fadeEnd + BikeControl.CATCH_UP_HOLD_MS })
    }

    @Test fun anUpwardCatchUpIsCappedAtFiveLevels() {
        // A slow trim (lowest gain) leaves a big miss after a sudden drop to 62 rpm at 300 W, so the catch-up comes, wanting
        // well over five levels up.
        control.tune(2, .001f)
        steadyThenCadence(62f, .5f, watts = 300)
        val ups = trace.filter { it.startsWith("catch-up") }.map { Regex("level=([0-9]+).*model=([0-9]+) jump to=([0-9]+)").find(it)!!.groupValues }
        assertEquals("expected one upward catch-up: $ups", 1, ups.size)
        val (from, model, to) = Triple(ups[0][1].toInt(), ups[0][2].toInt(), ups[0][3].toInt())
        assertTrue("model wanted only ${model - from} levels: $ups", model - from > BikeControl.CATCH_UP_MAX_RISE_LEVELS)
        assertEquals("not capped: $ups", from + BikeControl.CATCH_UP_MAX_RISE_LEVELS, to)
    }

    @Test fun aGrindingRiderGetsNoUpwardCatchUp() {
        steadyThenCadence(55f, 1f)
        assertEquals("upward catch-up at 55 rpm: $trace", 0, trace.count { it.startsWith("catch-up") })
    }
}
