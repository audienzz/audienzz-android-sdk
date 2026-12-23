package org.audienzz.mobile

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.audienzz.mobile.util.isWithinPrefetchMargin
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/**
 * `isWithinPrefetchMargin` must measure the distance to the scroll viewport, whatever wraps the ad
 * view. It used to cut the margin down to every ancestor's bounds, so a slot-sized wrapper (our
 * banner FrameLayouts, the React Native host view) made the margin zero.
 */
@RunWith(RobolectricTestRunner::class)
class PrefetchMarginTest {

    private class Feed(val scroll: ScrollView, val ad: View, val wrappers: List<ViewGroup>) {
        /** Scrolls so the slot's top edge is [px] below the scroll viewport's bottom edge. */
        fun slotBelowViewport(px: Int) {
            scroll.scrollTo(0, SLOT_TOP - SCROLL_HEIGHT - px)
        }
    }

    /**
     * A scroll view [SCROLL_HEIGHT] px tall at the top of the screen (shorter than the window, so
     * the scroll viewport and the window edge differ), with the slot starting at [SLOT_TOP] in the
     * content. [reactNative] mirrors React Native: the ScrollView and its content view do not clip
     * their children (ReactScrollView / ReactViewGroup call setClipChildren(false)).
     */
    private fun feed(
        wrappers: Int,
        reactNative: Boolean = false,
        adWidth: Int = 300,
        adHeight: Int = 250,
    ): Feed {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val scroll = ScrollView(activity).apply { if (reactNative) clipChildren = false }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (reactNative) clipChildren = false
        }
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, SLOT_TOP))
        val chain = mutableListOf<ViewGroup>()
        var parent: ViewGroup = content
        repeat(wrappers) {
            val wrapper = FrameLayout(activity)
            parent.addView(wrapper, ViewGroup.LayoutParams(SLOT_WIDTH, SLOT_HEIGHT))
            chain += wrapper
            parent = wrapper
        }
        val ad = View(activity)
        parent.addView(ad, ViewGroup.LayoutParams(adWidth, adHeight))
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, 3000))
        scroll.addView(content)
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, SCROLL_HEIGHT))
        activity.setContentView(root)
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(ROOT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, ROOT_HEIGHT)
        return Feed(scroll, ad, chain)
    }

    @Test
    fun `margin is kept when the ad view sits in slot-sized wrappers`() {
        for (wrappers in 0..2) {
            val feed = feed(wrappers)
            feed.slotBelowViewport(150)
            assertTrue("$wrappers wrappers, 150 px away, margin 200", feed.ad.isWithinPrefetchMargin(200))
            assertFalse("$wrappers wrappers, 150 px away, margin 100", feed.ad.isWithinPrefetchMargin(100))
        }
    }

    @Test
    fun `react native hierarchy measures from the scroll viewport, not the window`() {
        // RCTRemoteConfigBannerView > AudienzzRemoteBannerView > ad view, in a non-clipping scroll view.
        val feed = feed(wrappers = 2, reactNative = true)
        feed.slotBelowViewport(150)
        // The slot is inside the window here, but 150 px below the scroll viewport.
        assertFalse(feed.ad.isWithinPrefetchMargin(100))
        assertTrue(feed.ad.isWithinPrefetchMargin(200))
    }

    @Test
    fun `on screen with margin zero, off screen without`() {
        val feed = feed(wrappers = 2, reactNative = true)
        feed.slotBelowViewport(-50) // 50 px of the slot visible
        assertTrue(feed.ad.isWithinPrefetchMargin(0))
        feed.slotBelowViewport(10)
        assertFalse(feed.ad.isWithinPrefetchMargin(0))
    }

    @Test
    fun `scrolled past above the viewport is out of range beyond the margin`() {
        val feed = feed(wrappers = 2, reactNative = true)
        // Slot bottom 150 px above the viewport top.
        feed.scroll.scrollTo(0, SLOT_TOP + SLOT_HEIGHT + 150)
        assertFalse(feed.ad.isWithinPrefetchMargin(100))
        assertTrue(feed.ad.isWithinPrefetchMargin(200))
    }

    @Test
    fun `zero-sized ad view before its first load is still measured`() {
        val feed = feed(wrappers = 2, reactNative = true, adWidth = 0, adHeight = 0)
        feed.slotBelowViewport(150)
        assertFalse(feed.ad.isWithinPrefetchMargin(100))
        assertTrue(feed.ad.isWithinPrefetchMargin(200))
    }

    @Test
    fun `collapsed wrapper is never in range`() {
        val feed = feed(wrappers = 2, reactNative = true)
        feed.wrappers.first().layout(0, SLOT_TOP, SLOT_WIDTH, SLOT_TOP) // height 0, clips children
        feed.slotBelowViewport(-50)
        assertFalse(feed.ad.isWithinPrefetchMargin(200))
    }

    @Test
    fun `hidden ancestor is never in range`() {
        val feed = feed(wrappers = 2, reactNative = true)
        feed.slotBelowViewport(-50)
        feed.wrappers.first().visibility = View.INVISIBLE
        assertFalse(feed.ad.isWithinPrefetchMargin(200))
    }

    @Test
    fun `detached view is never in range`() {
        val feed = feed(wrappers = 1)
        feed.slotBelowViewport(-50)
        feed.wrappers.first().removeView(feed.ad)
        assertFalse(feed.ad.isWithinPrefetchMargin(200))
    }

    /**
     * React Native's `removeClippedSubviews` takes a whole list cell out of the hierarchy and
     * keeps the cell's own children. The ad view still has its direct parent, so a check of only
     * that parent (Android 0.3.3) counted every detached cell as in range and loaded it at once.
     */
    @Test
    fun `ad in a detached list cell is never in range`() {
        val feed = feed(wrappers = 2, reactNative = true)
        feed.slotBelowViewport(-50) // On screen while attached.
        assertTrue(feed.ad.isWithinPrefetchMargin(200))

        val cell = feed.wrappers.first()
        (cell.parent as ViewGroup).removeViewInLayout(cell)

        assertTrue("the ad keeps its direct parent", feed.ad.parent === feed.wrappers.last())
        assertFalse(feed.ad.isWithinPrefetchMargin(200))
    }

    private companion object {
        const val ROOT_HEIGHT = 400
        const val SCROLL_HEIGHT = 100
        const val SLOT_TOP = 600
        const val SLOT_WIDTH = 300
        const val SLOT_HEIGHT = 250
    }
}
