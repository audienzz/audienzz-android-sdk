package org.audienzz.mobile.original

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import org.audienzz.mobile.AudienzzAdUnit
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzResultCode
import org.audienzz.mobile.refresh.RefreshBlockReason
import org.audienzz.mobile.screen.ScreenAdCoordinator
import org.audienzz.mobile.screen.screenAdCoordinatorOverride
import org.audienzz.mobile.util.AppForegroundMonitor
import org.audienzz.mobile.util.isWithinPrefetchMargin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

/**
 * Scroll-aware loading on the real handler: the FAST_SCROLL hold, the prefetch-zone gate, the drop
 * between Prebid and GAM, and the host (bridge) API. Geometry and Google results are controlled.
 */
@RunWith(RobolectricTestRunner::class)
class ScrollAwareLoadingTest {
    private lateinit var handler: AudienzzAdViewHandler
    private lateinit var view: AdManagerAdView
    private lateinit var observer: ViewTreeObserver
    private var listener: AdListener = object : AdListener() {}
    private val responses = mutableListOf<(AudienzzResultCode?) -> Unit>()
    private var googleLoads = 0
    /** Whether the slot is within its prefetch margin (native geometry). */
    private var inZone = true

    @Before fun setup() {
        AudienzzPrebidMobile.sdkInitializedOverride = true
        AppForegroundMonitor.resetForTesting()
        screenAdCoordinatorOverride = ScreenAdCoordinator()
        AudienzzPrebidMobile.observeForegroundRecovery()
        AudienzzPrebidMobile.pageImpression("feed")
        observer = View(RuntimeEnvironment.getApplication()).viewTreeObserver
        view = mockk(relaxed = true)
        // The prefetch-margin geometry has its own tests; here the slot is simply in or out.
        mockkStatic("org.audienzz.mobile.util.ViewUtilKt")
        every { view.isWithinPrefetchMargin(any()) } answers { inZone }
        val parent = mockk<ViewGroup>(relaxed = true)
        every { view.parent } returns parent
        every { view.viewTreeObserver } returns observer
        every { view.visibility } returns View.VISIBLE
        every { view.isAttachedToWindow } returns true
        every { view.measuredHeight } returns 250
        every { view.getGlobalVisibleRect(any<Rect>()) } answers {
            if (inZone) firstArg<Rect>().set(0, 0, 320, 250)
            inZone
        }
        every { view.adListener } answers { listener }
        every { view.adListener = any() } answers { listener = firstArg() }
        val unit = mockk<AudienzzAdUnit>(relaxed = true)
        every { unit.audienzzRefreshIntervalMillis } returns 30_000L
        every { unit.autoRefreshTime } returns 30_000
        every { unit.fetchDemand(any(), any()) } answers { responses.add(secondArg()) }
        handler = AudienzzAdViewHandler(view, unit)
        handler.setScreen("feed")
    }

    @After fun cleanup() {
        AudienzzPrebidMobile.sdkInitializedOverride = null
        handler.destroy()
        AudienzzPrebidMobile.pageImpression("cleanup")
        screenAdCoordinatorOverride = null
        AppForegroundMonitor.resetForTesting()
        unmockkAll()
    }

    private fun load(scrollAware: Boolean = true, lazy: Boolean = true) {
        handler.scrollAwareLoading = scrollAware
        handler.load(withLazyLoading = lazy, prefetchMarginDp = 200) { _, _ -> googleLoads++ }
    }

    private val held get() = RefreshBlockReason.FAST_SCROLL in handler.refreshController.blockReasons

    // region Native geometry

    @Test fun `a slot that left the prefetch zone before Prebid answered never reaches GAM`() {
        load()
        assertEquals("in range at load: the lazy trigger fires", 1, responses.size)
        inZone = false
        responses[0](AudienzzResultCode.NO_BIDS)
        assertEquals("dropped before GAM", 0, googleLoads)
        assertFalse("the dropped request no longer counts as in flight", handler.refreshController.hasRequestInFlight)

        // The reader scrolls back: the re-armed trigger takes a fresh auction.
        inZone = true
        observer.dispatchOnPreDraw()
        assertEquals(2, responses.size)
        responses[1](AudienzzResultCode.NO_BIDS)
        assertEquals(1, googleLoads)
    }

    @Test fun `with the flag off a slot that left the zone still loads GAM as before`() {
        load(scrollAware = false)
        assertEquals(1, responses.size)
        inZone = false
        responses[0](AudienzzResultCode.NO_BIDS)
        assertEquals(1, googleLoads)
    }

    @Test fun `an eager banner is never dropped`() {
        load(lazy = false)
        assertEquals(1, responses.size)
        inZone = false
        responses[0](AudienzzResultCode.NO_BIDS)
        assertEquals("eager banners are out of scope", 1, googleLoads)
    }

    @Test fun `a page replacement for a slot outside the zone waits until it comes back`() {
        load()
        responses[0](AudienzzResultCode.NO_BIDS)
        listener.onAdLoaded()
        assertEquals(1, googleLoads)
        inZone = false
        handler.reloadAd()
        assertEquals("no auction for a slot out of reach", 1, responses.size)
        inZone = true
        handler.resumeSmartRefresh()
        assertEquals("the owed replacement runs once the slot is back", 2, responses.size)
    }

    @Test fun `a fling seen by the native watcher holds the slot and stopping releases it`() {
        var top = 3_000
        every { view.getLocationInWindow(any()) } answers {
            firstArg<IntArray>()[0] = 0
            firstArg<IntArray>()[1] = top
        }
        inZone = false
        load()
        val looper = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        repeat(6) {
            top -= 50
            looper.idleFor(java.time.Duration.ofMillis(16))
            observer.dispatchOnPreDraw()
        }
        assertTrue("~3000 px/s past the slot holds it", held)
        // The slot reaches the prefetch zone mid-fling: its trigger fires but must not auction.
        inZone = true
        top -= 50
        looper.idleFor(java.time.Duration.ofMillis(16))
        observer.dispatchOnPreDraw()
        assertEquals("no auction while the fling carries the slot past", 0, responses.size)
        // Scrolling stops with the slot in range: the idle timer releases it and it loads.
        looper.idleFor(java.time.Duration.ofMillis(200))
        assertFalse(held)
        assertEquals(1, responses.size)
    }

    // endregion

    // region Host-reported motion (Flutter / React Native)

    @Test fun `a host fling holds the first load and releasing it in range loads`() {
        inZone = false // native geometry cannot see the host's scroll
        load()
        handler.setHostMotionState(hold = true, inZone = true)
        assertTrue(held)
        assertEquals("held: no auction while flinging past", 0, responses.size)

        handler.setHostMotionState(hold = false, inZone = true)
        assertFalse(held)
        assertEquals("released in range: the first load starts", 1, responses.size)
        responses[0](AudienzzResultCode.NO_BIDS)
        assertEquals(1, googleLoads)
    }

    @Test fun `a host release out of range keeps the first load pending until the slot comes in`() {
        inZone = false
        load()
        handler.setHostMotionState(hold = true, inZone = false)
        handler.setHostMotionState(hold = false, inZone = false)
        assertEquals(0, responses.size)
        handler.setHostMotionState(hold = false, inZone = true)
        assertEquals("coming into range takes the deferred first load", 1, responses.size)
    }

    @Test fun `a host slot scrolled away mid-auction is dropped and reloads on return`() {
        load()
        handler.setHostMotionState(hold = false, inZone = true)
        val before = responses.size
        assertTrue(before >= 1)
        handler.setHostMotionState(hold = false, inZone = false)
        responses.last()(AudienzzResultCode.NO_BIDS)
        assertEquals(0, googleLoads)
        handler.setHostMotionState(hold = false, inZone = true)
        assertEquals(before + 1, responses.size)
        responses.last()(AudienzzResultCode.NO_BIDS)
        assertEquals(1, googleLoads)
    }

    @Test fun `a host hold also blocks refresh and clears without touching other holds`() {
        load()
        handler.setHostMotionState(hold = false, inZone = true)
        responses.last()(AudienzzResultCode.NO_BIDS)
        listener.onAdLoaded()
        handler.stopAutoRefresh()
        handler.setHostMotionState(hold = true, inZone = true)
        assertTrue(held)
        handler.setHostMotionState(hold = false, inZone = true)
        assertFalse(held)
        assertTrue(
            "a release must not clear the publisher pause",
            RefreshBlockReason.PUBLISHER in handler.refreshController.blockReasons,
        )
    }

    @Test fun `host motion is ignored unless scroll-aware loading is on`() {
        load(scrollAware = false)
        val before = responses.size
        handler.setHostMotionState(hold = true, inZone = false)
        assertFalse(held)
        assertEquals(before, responses.size)
    }

    // endregion
}
