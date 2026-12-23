package org.audienzz.mobile.refresh

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max

/**
 * Scroll-aware loading: decides whether a slot is being scrolled past too fast to be worth an ad
 * request.
 *
 * A response GAM serves into a slot nobody looks at is counted as served and never as rendered, so
 * every request started for a slot the reader flings past lowers the render rate and buys nothing.
 * The rule is the Active View one turned around: a slot only becomes viewable after 50% of it has
 * been on screen for one second, so a slot crossing the viewport faster than
 * `(viewport + slot) / minDwell` cannot become viewable on this pass, and requesting it now is
 * waste. Only the decision lives here; the handler turns it into a block reason.
 */
internal class ScrollMotionPolicy(minDwellMillis: Long, private val density: Float) {

    private val minDwellSeconds =
        (if (minDwellMillis > 0) minDwellMillis else DEFAULT_MIN_DWELL_MILLIS) / 1000f

    var isHolding: Boolean = false
        private set

    /** Speed (px/s) at or above which a slot is held. Never below the reading-speed floor. */
    fun holdSpeed(viewportPx: Int, slotPx: Int): Float =
        max(FLOOR_DP_PER_SECOND * density, max(viewportPx + slotPx, 0) / minDwellSeconds)

    /**
     * Applies one sample. Returns true when the hold state changed.
     *
     * [onScreenAtRest] wins over speed: a fling that will come to rest with the slot on screen is
     * exactly the case prefetching exists for, however fast it is moving now.
     */
    fun evaluate(speedPxPerSecond: Float, viewportPx: Int, slotPx: Int, onScreenAtRest: Boolean): Boolean {
        val threshold = holdSpeed(viewportPx, slotPx)
        val next = when {
            onScreenAtRest -> false
            // Hysteresis: a speed hovering around the threshold must not flap the hold, since every
            // release re-evaluates the slot and may start a request.
            isHolding -> speedPxPerSecond >= threshold * RELEASE_FRACTION
            else -> speedPxPerSecond >= threshold
        }
        if (next == isHolding) return false
        isHolding = next
        return true
    }

    /** Scrolling stopped. Returns true when this released a hold. */
    fun settle(): Boolean {
        if (!isHolding) return false
        isHolding = false
        return true
    }

    companion object {
        const val DEFAULT_MIN_DWELL_MILLIS = 1_000L

        /** Below this nobody is skimming past: ordinary reading speed never holds a slot. */
        const val FLOOR_DP_PER_SECOND = 400f

        /** A hold releases once the speed falls under this fraction of the hold speed. */
        const val RELEASE_FRACTION = 0.6f

        /** No movement for this long means scrolling has stopped. */
        const val IDLE_MILLIS = 150L
    }
}

/**
 * Speed of a slot from its recent positions. Uses the slot's own position in window coordinates, so
 * it is the same for a RecyclerView, a NestedScrollView, Compose or a bridge platform view, with no
 * code specific to any scrolling container.
 */
internal class ScrollVelocityEstimator(private val windowMillis: Long = 100L) {
    private val times = ArrayDeque<Long>()
    private val positions = ArrayDeque<Int>()

    fun add(timeMillis: Long, positionPx: Int) {
        times.addLast(timeMillis)
        positions.addLast(positionPx)
        // Keep one sample older than the window so a slow frame still yields a speed.
        while (times.size > 2 && timeMillis - times[1] > windowMillis) {
            times.removeFirst()
            positions.removeFirst()
        }
    }

    /** Signed speed in px/s; 0 until two samples at least [MIN_SPAN_MILLIS] apart exist. */
    fun velocity(): Float {
        if (times.size < 2) return 0f
        val span = times.last() - times.first()
        if (span < MIN_SPAN_MILLIS) return 0f
        return (positions.last() - positions.first()) * 1000f / span
    }

    fun reset() {
        times.clear()
        positions.clear()
    }

    private companion object {
        const val MIN_SPAN_MILLIS = 8L
    }
}

/**
 * How far a fling at a given speed travels before it stops, using the platform's own fling curve
 * (`android.widget.OverScroller`'s spline, shared by RecyclerView, ScrollView and NestedScrollView).
 * Implemented here rather than by running an OverScroller so it needs no Context and is testable.
 */
internal class FlingProjection(density: Float) {
    private val physicalCoeff = GRAVITY_EARTH * INCHES_PER_METER * (density * 160f) * 0.84f

    /** Signed distance in px a fling at [velocityPxPerSecond] covers before coming to rest. */
    fun distance(velocityPxPerSecond: Float): Float {
        val speed = abs(velocityPxPerSecond)
        if (speed < 1f || physicalCoeff <= 0f) return 0f
        val l = ln(INFLEXION * speed / (SCROLL_FRICTION * physicalCoeff))
        val decelMinusOne = DECELERATION_RATE - 1.0
        val distance = SCROLL_FRICTION * physicalCoeff * exp(DECELERATION_RATE / decelMinusOne * l)
        return if (velocityPxPerSecond < 0) -distance.toFloat() else distance.toFloat()
    }

    private companion object {
        // Values from android.widget.OverScroller.SplineOverScroller / ViewConfiguration.
        val DECELERATION_RATE = ln(0.78) / ln(0.9)
        const val INFLEXION = 0.35
        const val SCROLL_FRICTION = 0.015
        const val GRAVITY_EARTH = 9.80665f
        const val INCHES_PER_METER = 39.37f
    }
}

/**
 * Turns per-frame slot positions into hold / release decisions. Pure, so it is driven directly by
 * tests; [ViewScrollMotionWatcher] feeds it from a real view.
 */
internal class ScrollMotionTracker(
    private val policy: ScrollMotionPolicy,
    private val projectDistance: (Float) -> Float,
    private val onHoldChanged: (hold: Boolean, speedPxPerSecond: Float, holdSpeedPxPerSecond: Float) -> Unit,
) {
    private val estimator = ScrollVelocityEstimator()
    private var lastTop: Int? = null
    private var lastHeight = 0
    private var lastViewportTop = 0
    private var lastViewportBottom = 0
    private var lastVelocity = 0f

    val isHolding: Boolean get() = policy.isHolding

    /**
     * One frame. Returns true when the slot moved, so the caller can restart its idle timer.
     * A frame with no movement says nothing about speed; scrolling has stopped only once the idle
     * timer runs out.
     */
    fun onFrame(nowMillis: Long, slotTopPx: Int, slotHeightPx: Int, viewportTopPx: Int, viewportBottomPx: Int): Boolean {
        lastHeight = slotHeightPx
        lastViewportTop = viewportTopPx
        lastViewportBottom = viewportBottomPx
        if (lastTop == slotTopPx) return false
        lastTop = slotTopPx
        estimator.add(nowMillis, slotTopPx)
        val velocity = estimator.velocity()
        lastVelocity = velocity
        val viewportPx = viewportBottomPx - viewportTopPx
        if (policy.evaluate(abs(velocity), viewportPx, slotHeightPx, isOnScreenAtRest())) {
            onHoldChanged(policy.isHolding, abs(velocity), policy.holdSpeed(viewportPx, slotHeightPx))
        }
        return true
    }

    /** Scrolling stopped: forget the speed and release any hold. */
    fun onIdle() {
        estimator.reset()
        lastVelocity = 0f
        if (policy.settle()) {
            onHoldChanged(false, 0f, policy.holdSpeed(lastViewportBottom - lastViewportTop, lastHeight))
        }
    }

    /**
     * Whether the slot will be on screen once the current motion comes to rest. With no motion this
     * is simply whether it is on screen now.
     */
    fun isOnScreenAtRest(): Boolean {
        val top = lastTop ?: return false
        val restTop = top + projectDistance(lastVelocity)
        return restTop < lastViewportBottom && restTop + lastHeight > lastViewportTop
    }
}

/**
 * Feeds a [ScrollMotionTracker] from a real view: samples its window position every pre-draw (the
 * same hook the visibility helpers use) and treats [ScrollMotionPolicy.IDLE_MILLIS] without
 * movement as "scrolling stopped".
 */
internal class ViewScrollMotionWatcher(
    private val view: View,
    minDwellMillis: Long,
    onHoldChanged: (hold: Boolean, speedPxPerSecond: Float, holdSpeedPxPerSecond: Float) -> Unit,
) {
    private val density = view.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f
    private val projection = FlingProjection(density)
    private val tracker = ScrollMotionTracker(
        policy = ScrollMotionPolicy(minDwellMillis, density),
        projectDistance = projection::distance,
        onHoldChanged = onHoldChanged,
    )
    private val idleHandler = Handler(Looper.getMainLooper())
    private val idle = Runnable { tracker.onIdle() }
    private var registrationObserver: ViewTreeObserver? = null
    private val location = IntArray(2)
    private val listener = ViewTreeObserver.OnPreDrawListener {
        sample()
        true
    }

    val isHolding: Boolean get() = tracker.isHolding

    /** Whether the slot's current motion will bring it to rest on screen. */
    fun isOnScreenAtRest(): Boolean = tracker.isOnScreenAtRest()

    fun start() {
        if (registrationObserver != null) return
        registrationObserver = view.viewTreeObserver.also { it.addOnPreDrawListener(listener) }
    }

    fun stop() {
        idleHandler.removeCallbacks(idle)
        // Remove from the observer it was registered on; after an attach/detach the view's current
        // observer can be a different instance (see addOnBecameVisibleOnScreenListener).
        val observer = registrationObserver ?: return
        registrationObserver = null
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(listener)
        } else if (view.viewTreeObserver.isAlive) {
            view.viewTreeObserver.removeOnPreDrawListener(listener)
        }
    }

    private fun sample() {
        if (view.parent == null) return
        view.getLocationInWindow(location)
        val viewportBottom = view.rootView?.height ?: 0
        val moved = tracker.onFrame(
            nowMillis = SystemClock.uptimeMillis(),
            slotTopPx = location[1],
            slotHeightPx = view.measuredHeight,
            viewportTopPx = 0,
            viewportBottomPx = viewportBottom,
        )
        if (moved) {
            idleHandler.removeCallbacks(idle)
            idleHandler.postDelayed(idle, ScrollMotionPolicy.IDLE_MILLIS)
        }
    }
}
