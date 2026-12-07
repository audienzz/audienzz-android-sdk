package org.audienzz.mobile

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.audienzz.mobile.util.addDistanceListener
import org.audienzz.mobile.util.distanceToVisibleAreaPx
import org.audienzz.mobile.util.isWithinPrefetchMargin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** `distanceToVisibleAreaPx` measures how far a slot is from where it can be seen, on both axes. */
@RunWith(RobolectricTestRunner::class)
class SlotDistanceTest {

    private class Feed(val activity: Activity, val root: FrameLayout, val scroll: ScrollView, val slot: View, val wrapper: ViewGroup)

    /** A [SCROLL_HEIGHT] px scroll viewport with the slot at [SLOT_TOP] in its content. */
    private fun feed(reactNative: Boolean = false): Feed {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val scroll = ScrollView(activity).apply { if (reactNative) clipChildren = false }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            if (reactNative) clipChildren = false
        }
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, SLOT_TOP))
        val wrapper = FrameLayout(activity)
        content.addView(wrapper, ViewGroup.LayoutParams(300, SLOT_HEIGHT))
        val slot = View(activity)
        wrapper.addView(slot, ViewGroup.LayoutParams(300, SLOT_HEIGHT))
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, 5000))
        scroll.addView(content)
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, SCROLL_HEIGHT))
        activity.setContentView(root)
        layout(root)
        return Feed(activity, root, scroll, slot, wrapper)
    }

    private fun layout(root: View) {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(ROOT_HEIGHT, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, ROOT_HEIGHT)
    }

    @Test fun `distance below, inside and above the scroll viewport`() {
        for (rn in listOf(false, true)) {
            val feed = feed(reactNative = rn)
            feed.scroll.scrollTo(0, SLOT_TOP - SCROLL_HEIGHT - 150)
            assertEquals("rn=$rn 150 px below", 150, feed.slot.distanceToVisibleAreaPx())
            feed.scroll.scrollTo(0, SLOT_TOP - 20)
            assertTrue("rn=$rn overlapping is negative", feed.slot.distanceToVisibleAreaPx()!! < 0)
            feed.scroll.scrollTo(0, SLOT_TOP + SLOT_HEIGHT + 400)
            assertEquals("rn=$rn 400 px above", 400, feed.slot.distanceToVisibleAreaPx())
        }
    }

    @Test fun `distance agrees with the prefetch margin`() {
        val feed = feed()
        for (gap in listOf(0, 50, 199, 200, 201, 700)) {
            feed.scroll.scrollTo(0, SLOT_TOP - SCROLL_HEIGHT - gap)
            val distance = feed.slot.distanceToVisibleAreaPx()!!
            assertEquals("gap $gap", feed.slot.isWithinPrefetchMargin(200), distance <= 200)
        }
    }

    @Test fun `a slot in a horizontal carousel is measured along the carousel`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val root = FrameLayout(activity)
        val carousel = HorizontalScrollView(activity)
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(View(activity), LinearLayout.LayoutParams(1000, 250))
        val slot = View(activity)
        row.addView(slot, LinearLayout.LayoutParams(300, 250))
        row.addView(View(activity), LinearLayout.LayoutParams(1000, 250))
        carousel.addView(row)
        root.addView(carousel, FrameLayout.LayoutParams(320, 250))
        activity.setContentView(root)
        layout(root)
        assertEquals("1000 px to the right of a 320 px carousel", 680, slot.distanceToVisibleAreaPx())
        carousel.scrollTo(900, 0)
        assertTrue(slot.distanceToVisibleAreaPx()!! < 0)
        carousel.scrollTo(1980, 0) // the end of the 2300 px row
        assertEquals("680 px to the left", 680, slot.distanceToVisibleAreaPx())
    }

    @Test fun `hidden, detached and collapsed slots have no distance`() {
        val feed = feed()
        feed.wrapper.visibility = View.GONE
        assertNull(feed.slot.distanceToVisibleAreaPx())
        feed.wrapper.visibility = View.VISIBLE
        layout(feed.root)
        feed.wrapper.layout(0, SLOT_TOP, 300, SLOT_TOP) // collapsed clipping wrapper
        assertNull(feed.slot.distanceToVisibleAreaPx())
        feed.wrapper.removeView(feed.slot)
        assertNull(feed.slot.distanceToVisibleAreaPx())
    }

    @Test fun `the distance listener reports every frame until removed`() {
        val feed = feed()
        val seen = mutableListOf<Int?>()
        val remove = feed.slot.addDistanceListener { seen += it }
        feed.scroll.scrollTo(0, SLOT_TOP - SCROLL_HEIGHT - 300)
        feed.slot.viewTreeObserver.dispatchOnPreDraw()
        feed.scroll.scrollTo(0, SLOT_TOP - SCROLL_HEIGHT - 100)
        feed.slot.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(listOf<Int?>(300, 100), seen)
        remove()
        remove()
        feed.slot.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(2, seen.size)
    }

    companion object {
        const val ROOT_HEIGHT = 800
        const val SCROLL_HEIGHT = 400
        const val SLOT_TOP = 1200
        const val SLOT_HEIGHT = 250
    }
}
