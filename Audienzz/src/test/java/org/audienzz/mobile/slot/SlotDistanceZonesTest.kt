package org.audienzz.mobile.slot

import org.audienzz.mobile.slot.SlotDistanceZones.Edge
import org.junit.Assert.assertEquals
import org.junit.Test

class SlotDistanceZonesTest {

    private fun SlotDistanceZones.feed(vararg distances: Int?): List<Edge> =
        distances.flatMap { onDistance(it) }

    @Test fun `clear fires once when the slot goes beyond the clear distance`() {
        val zones = SlotDistanceZones(returnDistancePx = null, clearDistancePx = 2000)
        assertEquals(emptyList<Edge>(), zones.feed(-10, 500, 2000))
        assertEquals(listOf(Edge.EXCEEDED_CLEAR), zones.feed(2001, 3000, 2500))
    }

    @Test fun `clear can be re-armed and reset`() {
        val zones = SlotDistanceZones(returnDistancePx = null, clearDistancePx = 100)
        assertEquals(listOf(Edge.EXCEEDED_CLEAR), zones.feed(200))
        zones.rearmClear()
        assertEquals(listOf(Edge.EXCEEDED_CLEAR), zones.feed(200))
        zones.reset()
        assertEquals(listOf(Edge.EXCEEDED_CLEAR), zones.feed(0, 200))
    }

    @Test fun `the first approach is not a return`() {
        // Prefetched at 700, then scrolled into view (return distance 0).
        val zones = SlotDistanceZones(returnDistancePx = 0, clearDistancePx = null)
        assertEquals(emptyList<Edge>(), zones.feed(700, 300, 0, -50))
    }

    @Test fun `leaving and coming back is a return`() {
        val zones = SlotDistanceZones(returnDistancePx = 0, clearDistancePx = null)
        assertEquals(emptyList<Edge>(), zones.feed(300, -10))
        assertEquals(listOf(Edge.LEFT_RETURN), zones.feed(1, 400))
        assertEquals(listOf(Edge.RETURNED), zones.feed(200, -5))
        assertEquals(emptyList<Edge>(), zones.feed(-100))
        assertEquals(listOf(Edge.LEFT_RETURN, Edge.RETURNED), zones.feed(10, 0))
    }

    @Test fun `a creative loaded while away waits for its own first approach`() {
        val zones = SlotDistanceZones(returnDistancePx = 200, clearDistancePx = null)
        zones.feed(100, 500) // within, then left
        zones.onCreativeLoaded() // e.g. a refresh completed out of range
        assertEquals("first approach of the new creative", emptyList<Edge>(), zones.feed(150))
        assertEquals(listOf(Edge.LEFT_RETURN, Edge.RETURNED), zones.feed(300, 100))
    }

    @Test fun `a creative loaded within range keeps the slot within`() {
        val zones = SlotDistanceZones(returnDistancePx = 700, clearDistancePx = null)
        zones.feed(0, 1000, 650) // returned → the return refresh loads at 650
        zones.onCreativeLoaded()
        assertEquals("scrolling into view is not another return", emptyList<Edge>(), zones.feed(300, 0))
    }

    @Test fun `unknown distances change nothing`() {
        val zones = SlotDistanceZones(returnDistancePx = 0, clearDistancePx = 100)
        assertEquals(emptyList<Edge>(), zones.feed(0, null, null))
        assertEquals(listOf(Edge.EXCEEDED_CLEAR, Edge.LEFT_RETURN), zones.feed(500))
    }

    @Test fun `clear and return combined on one scroll`() {
        val zones = SlotDistanceZones(returnDistancePx = 0, clearDistancePx = 2000)
        zones.feed(0)
        assertEquals(listOf(Edge.LEFT_RETURN), zones.feed(1500))
        assertEquals(listOf(Edge.EXCEEDED_CLEAR), zones.feed(2500))
    }
}
