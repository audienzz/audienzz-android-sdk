package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.*
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.audienzz.mobile.util.distanceToVisibleAreaPx
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Ad config `clearDistanceDp` on the remote banner: beyond the clear distance the slot's ad view is
 * destroyed and replaced by an unloaded one in the same slot, which keeps the slot's height; a
 * return within the return distance asks the handler for a refresh on return.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "mdpi") // density 1: dp == px
class RemoteBannerSlotClearTest {

    private lateinit var activity: Activity
    private lateinit var root: FrameLayout
    private lateinit var scroll: ScrollView
    private lateinit var banner: AudienzzRemoteBannerView
    private val continued = mutableListOf<Boolean>()
    private val returnRefreshes = mutableListOf<Pair<Long, Long>>()
    private var cancels = 0
    /**
     * Models [AudienzzAdViewHandler.canClearForDistance]: true once the slot has loaded, false for
     * the unloaded replacement a clear builds.
     */
    private var clearable = false

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        mockkConstructor(AudienzzAdViewHandler::class)
        every { anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any()) } just Runs
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
        every { anyConstructed<AudienzzAdViewHandler>().markContinuesSlot() } answers {
            continued += true
            clearable = false
        }
        every { anyConstructed<AudienzzAdViewHandler>().canClearForDistance } answers { clearable }
        every { anyConstructed<AudienzzAdViewHandler>().creativeAgeMillis() } returns 12_000L
        every { anyConstructed<AudienzzAdViewHandler>().refreshOnReturn(any(), any()) } answers {
            returnRefreshes += firstArg<Long>() to secondArg<Long>()
        }
        every { anyConstructed<AudienzzAdViewHandler>().cancelReturnRefresh() } answers { cancels++ }

        root = FrameLayout(activity)
        scroll = ScrollView(activity)
        val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, SLOT_TOP))
        banner = AudienzzRemoteBannerView(activity, "clear-test")
        content.addView(banner, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        content.addView(View(activity), LinearLayout.LayoutParams(MATCH_PARENT, 10_000))
        scroll.addView(content)
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, VIEWPORT))
        activity.setContentView(root)
        layout()
    }

    @After fun cleanup() {
        if (::banner.isInitialized) banner.destroy()
        unmockkAll()
    }

    private fun layout() {
        root.measure(
            View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(VIEWPORT, View.MeasureSpec.EXACTLY),
        )
        root.layout(0, 0, 320, VIEWPORT)
    }

    private fun create(fields: String) {
        val json = """{"id":1,"config":{"adType":"banner","lazyLoad":true$fields},
            "gamConfig":{"adUnitPath":"/1/unit","adSizes":["300x600","300x250"]},
            "prebidConfig":{"placementId":"p","adSizes":["300x250"]}}"""
        val config = kotlinx.serialization.json.Json.decodeFromString(RemoteAdUnitConfig.serializer(), json)
        AudienzzRemoteBannerView::class.java
            .getDeclaredMethod("createAdFromConfig", RemoteAdUnitConfig::class.java)
            .apply { isAccessible = true }
            .invoke(banner, config)
        layout()
    }

    /** Scrolls so the slot's top is [px] below the viewport's bottom (negative: overlapping). */
    private fun slotBelow(px: Int) = scrollTo(SLOT_TOP - VIEWPORT - px)

    /** Scrolls so the slot's bottom is [px] above the viewport's top. */
    private fun slotAbove(px: Int) = scrollTo(SLOT_TOP + banner.height + px)

    private fun scrollTo(y: Int) {
        scroll.scrollTo(0, y)
        banner.viewTreeObserver.dispatchOnPreDraw()
        shadowOf(Looper.getMainLooper()).idle()
        layout()
    }

    private fun adView() = banner.getChildAt(0) as AdManagerAdView

    @Test fun `beyond the clear distance the ad view is replaced in the same slot and the height is kept`() {
        create(""","prefetchDistanceDp":700,"clearDistanceDp":2000""")
        slotBelow(-10) // in view
        // Model a delivered 300x250 creative: the unloaded ad view measures to the largest size.
        adView().setAdSizes(com.google.android.gms.ads.AdSize(300, 250))
        adView().adListener!!.onAdLoaded()
        clearable = true
        layout()
        val shownHeight = banner.height
        assertEquals(250, shownHeight)
        val original = adView()

        slotAbove(1500)
        assertSame("within the clear distance nothing happens", original, adView())

        slotAbove(2100)
        assertNotSame("the ad view was replaced", original, adView())
        assertEquals("the replacement continues the slot", listOf(true), continued)
        assertEquals("the slot keeps the shown creative's height, not the largest size", shownHeight, banner.height)

        slotAbove(2500)
        assertEquals("cleared once", 1, continued.size)
    }

    @Test fun `the replacement's creative releases the kept height`() {
        create(""","prefetchDistanceDp":700,"clearDistanceDp":2000""")
        slotBelow(-10)
        adView().setAdSizes(com.google.android.gms.ads.AdSize(300, 250))
        adView().adListener!!.onAdLoaded()
        clearable = true
        layout()
        slotAbove(2100)
        assertEquals(250, banner.height)
        adView().setAdSizes(com.google.android.gms.ads.AdSize(300, 600))
        adView().adListener!!.onAdLoaded()
        layout()
        assertEquals(600, banner.height)
    }

    @Test fun `a slot that cannot be cleared yet is cleared once it can`() {
        create(""","prefetchDistanceDp":200,"clearDistanceDp":1000""")
        slotBelow(1500)
        assertTrue(continued.isEmpty())
        clearable = true
        slotBelow(1600)
        assertEquals(listOf(true), continued)
    }

    @Test fun `without a clear distance the slot is never replaced`() {
        create(""","prefetchDistanceDp":700""")
        clearable = true
        val original = adView()
        slotAbove(5000)
        assertSame(original, adView())
        assertTrue(continued.isEmpty())
    }

    @Test fun `coming back within the return distance asks for a refresh on return`() {
        create(""","prefetchDistanceDp":700,"refreshOnReturnMinSeconds":10,"refreshOnReturnDistanceDp":200""")
        slotBelow(150) // first approach
        assertEquals("measured to the scroll viewport", 150, banner.distanceToVisibleAreaPx())
        assertTrue(returnRefreshes.isEmpty())
        slotAbove(500) // left
        assertEquals(1, cancels)
        slotAbove(100) // back
        assertEquals(listOf(10_000L to 0L), returnRefreshes)
    }

    @Test fun `return distance 0 asks for a visible dwell`() {
        create(""","prefetchDistanceDp":700,"refreshOnReturnMinSeconds":0,"refreshOnReturnDistanceDp":0""")
        slotBelow(-10)
        slotBelow(100)
        slotBelow(-10)
        assertEquals(
            listOf(0L to AudienzzRemoteBannerView.RETURN_VISIBLE_DWELL_MS),
            returnRefreshes,
        )
    }

    @Test fun `destroy stops the monitor`() {
        create(""","prefetchDistanceDp":200,"clearDistanceDp":1000""")
        clearable = true
        banner.destroy()
        slotBelow(1500)
        assertTrue(continued.isEmpty())
    }

    companion object {
        /** Smaller than Robolectric's window, so the scroll viewport is what bounds the slot. */
        const val VIEWPORT = 300
        const val SLOT_TOP = 3000
    }
}
