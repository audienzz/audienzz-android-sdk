package org.audienzz.mobile.slot

/**
 * Turns successive distances of a slot to the visible area into the two edges the remote banner
 * acts on (ad config `clearDistanceDp` and `refreshOnReturnMinSeconds`). Pure: no views, no
 * clock, so it is tested on its own.
 *
 * - [Edge.EXCEEDED_CLEAR]: the slot is farther than [clearDistancePx]. Once, until [reset].
 * - [Edge.RETURNED]: the slot is back within [returnDistancePx] after having been within it and
 *   then farther away — a return, not the first approach. The first approach after a creative
 *   loads (the slot was prefetched at 700 dp and now scrolls into view) is not a return, or every
 *   prefetched ad would be replaced before it was ever seen. [onCreativeLoaded] starts that
 *   cycle again for a replacement creative.
 * - [Edge.LEFT_RETURN]: the slot moved out of [returnDistancePx] again; a pending dwell no longer
 *   applies.
 *
 * A null distance (detached, hidden, collapsed) is no information: it changes nothing. A hidden
 * slot was not scrolled away, so clearing it would be wrong.
 */
internal class SlotDistanceZones(
    private val returnDistancePx: Int?,
    private val clearDistancePx: Int?,
) {
    enum class Edge { EXCEEDED_CLEAR, RETURNED, LEFT_RETURN }

    private enum class ReturnState { NOT_YET_WITHIN, WITHIN, LEFT }

    private var returnState = ReturnState.NOT_YET_WITHIN
    private var clearFired = false

    /** Feeds one distance sample; returns the edges it crosses, in order. */
    fun onDistance(distancePx: Int?): List<Edge> {
        if (distancePx == null) return emptyList()
        val edges = ArrayList<Edge>(1)
        if (clearDistancePx != null && !clearFired && distancePx > clearDistancePx) {
            clearFired = true
            edges += Edge.EXCEEDED_CLEAR
        }
        if (returnDistancePx != null) {
            val within = distancePx <= returnDistancePx
            returnState = when (returnState) {
                ReturnState.NOT_YET_WITHIN -> if (within) ReturnState.WITHIN else ReturnState.NOT_YET_WITHIN
                ReturnState.WITHIN -> if (within) {
                    ReturnState.WITHIN
                } else {
                    edges += Edge.LEFT_RETURN
                    ReturnState.LEFT
                }
                ReturnState.LEFT -> if (within) {
                    edges += Edge.RETURNED
                    ReturnState.WITHIN
                } else {
                    ReturnState.LEFT
                }
            }
        }
        return edges
    }

    /**
     * A new creative is on screen. Its own first approach must not count as a return: if the slot
     * is within the return distance now, it stays "within"; otherwise it waits for its first entry.
     */
    fun onCreativeLoaded() {
        if (returnState == ReturnState.LEFT) returnState = ReturnState.NOT_YET_WITHIN
    }

    /** Nothing could be cleared yet: fire [Edge.EXCEEDED_CLEAR] again on the next sample beyond. */
    fun rearmClear() {
        clearFired = false
    }

    /** The slot was rebuilt (cleared): start from scratch. */
    fun reset() {
        returnState = ReturnState.NOT_YET_WITHIN
        clearFired = false
    }
}
