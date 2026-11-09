package org.audienzz.mobile.refresh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The scroll-aware loading decision, without any view: speeds, thresholds, projection, idle. */
class ScrollMotionTest {

    // Density 1 so px == dp and the numbers read directly.
    private fun policy(minDwell: Long = 1_000L) = ScrollMotionPolicy(minDwell, density = 1f)

    @Test fun `hold speed is the time to cross the viewport in the minimum dwell`() {
        // 800 dp viewport + 250 dp slot crossed in 1 s.
        assertEquals(1_050f, policy().holdSpeed(800, 250), 0.01f)
        assertEquals("a longer dwell holds at lower speeds", 525f, policy(2_000L).holdSpeed(800, 250), 0.01f)
    }

    @Test fun `reading speed never holds even on a tiny viewport`() {
        assertEquals(ScrollMotionPolicy.FLOOR_DP_PER_SECOND, policy().holdSpeed(100, 50), 0.01f)
        val p = policy()
        assertFalse(p.evaluate(399f, 100, 50, onScreenAtRest = false))
        assertFalse(p.isHolding)
    }

    @Test fun `a fling past the slot holds it and slowing down releases it with hysteresis`() {
        val p = policy()
        assertTrue(p.evaluate(3_000f, 800, 250, onScreenAtRest = false))
        assertTrue(p.isHolding)
        // Just under the hold speed is still above the release speed: no flapping.
        assertFalse(p.evaluate(1_000f, 800, 250, onScreenAtRest = false))
        assertTrue(p.isHolding)
        assertTrue(p.evaluate(600f, 800, 250, onScreenAtRest = false))
        assertFalse(p.isHolding)
    }

    @Test fun `a fling coming to rest with the slot on screen is never held`() {
        val p = policy()
        assertFalse(p.evaluate(5_000f, 800, 250, onScreenAtRest = true))
        assertFalse(p.isHolding)
        p.evaluate(5_000f, 800, 250, onScreenAtRest = false)
        assertTrue(p.evaluate(5_000f, 800, 250, onScreenAtRest = true))
        assertFalse("a hold ends as soon as the slot is projected on screen", p.isHolding)
    }

    @Test fun `settling releases a hold once`() {
        val p = policy()
        assertFalse(p.settle())
        p.evaluate(3_000f, 800, 250, onScreenAtRest = false)
        assertTrue(p.settle())
        assertFalse(p.settle())
    }

    @Test fun `a non-positive dwell falls back to the default`() {
        assertEquals(policy().holdSpeed(800, 250), policy(0).holdSpeed(800, 250), 0.01f)
    }

    @Test fun `velocity comes from the recent window and is signed`() {
        val e = ScrollVelocityEstimator(windowMillis = 100)
        assertEquals(0f, e.velocity(), 0f)
        e.add(0, 1_000)
        assertEquals("one sample has no speed", 0f, e.velocity(), 0f)
        e.add(16, 952)
        e.add(32, 904)
        assertEquals(-3_000f, e.velocity(), 1f)
        // An old fast stretch drops out of the window.
        e.add(300, 900)
        e.add(316, 899)
        assertTrue("old samples no longer dominate", kotlin.math.abs(e.velocity()) < 300f)
        e.reset()
        assertEquals(0f, e.velocity(), 0f)
    }

    @Test fun `fling projection grows with speed and keeps its direction`() {
        val f = FlingProjection(density = 2.75f)
        assertEquals(0f, f.distance(0f), 0f)
        val slow = f.distance(1_000f)
        val fast = f.distance(8_000f)
        assertTrue(slow > 0f)
        assertTrue("a faster fling goes further", fast > slow * 4)
        assertEquals(-fast, f.distance(-8_000f), 0.01f)
    }

    private class Recorder {
        val events = mutableListOf<Boolean>()
        fun tracker(project: (Float) -> Float = { 0f }) =
            ScrollMotionTracker(ScrollMotionPolicy(1_000L, 1f), project) { hold, _, _ -> events += hold }
    }

    @Test fun `tracker holds a slot flung past and releases it when scrolling stops`() {
        val r = Recorder()
        val t = r.tracker()
        // Slot 2000 px below an 800 px viewport, moving up 50 px per 16 ms frame (~3100 px/s).
        var top = 2_000
        for (frame in 0..5) {
            t.onFrame(frame * 16L, top, 250, 0, 800)
            top -= 50
        }
        assertEquals(listOf(true), r.events)
        assertFalse("no movement in a frame is not a stop", t.onFrame(200, top + 50, 250, 0, 800))
        assertTrue(t.isHolding)
        t.onIdle()
        assertEquals(listOf(true, false), r.events)
        t.onIdle()
        assertEquals("idle twice releases once", listOf(true, false), r.events)
    }

    @Test fun `tracker does not hold a slot the fling will bring to rest on screen`() {
        val r = Recorder()
        // The fling travels just far enough to stop with the slot in the middle of the viewport.
        val t = r.tracker { v -> if (v < 0) -1_700f else 0f }
        var top = 2_000
        for (frame in 0..5) {
            t.onFrame(frame * 16L, top, 250, 0, 800)
            top -= 50
        }
        assertTrue(r.events.isEmpty())
        assertTrue(t.isOnScreenAtRest())
    }

    @Test fun `slow reading never holds`() {
        val r = Recorder()
        val t = r.tracker()
        var top = 1_200
        for (frame in 0..30) {
            t.onFrame(frame * 16L, top, 250, 0, 800)
            top -= 4 // ~250 px/s
        }
        assertTrue(r.events.isEmpty())
    }
}
