package org.audienzz.mobile.original

import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.*
import org.audienzz.mobile.AudienzzAdUnit
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzResultCode
import org.audienzz.mobile.event.entity.EventDomain
import org.audienzz.mobile.event.entity.EventType
import org.audienzz.mobile.screen.ScreenAdCoordinator
import org.audienzz.mobile.screen.screenAdCoordinatorOverride
import org.audienzz.mobile.targeting.AudienzzAdRequestContext
import org.audienzz.mobile.util.AppForegroundMonitor
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit

/**
 * Handler side of the ad config's `clearDistanceDp` (a rebuilt handler continues the cleared slot)
 * and `refreshOnReturnMinSeconds` (a slot that comes back refreshes if its ad is old enough).
 */
@RunWith(RobolectricTestRunner::class)
class SlotClearAndReturnRefreshTest {

    private inner class Slot(context: AudienzzAdRequestContext) {
        val observer: ViewTreeObserver = View(RuntimeEnvironment.getApplication()).viewTreeObserver
        val view: AdManagerAdView = mockk(relaxed = true)
        var listener: AdListener = object : AdListener() {}
        val responses = mutableListOf<(AudienzzResultCode?) -> Unit>()
        val requests = mutableListOf<AdManagerAdRequest>()
        val handler: AudienzzAdViewHandler

        init {
            var appEventListener: com.google.android.gms.ads.admanager.AppEventListener =
                com.google.android.gms.ads.admanager.AppEventListener { _, _ -> }
            every { view.viewTreeObserver } returns observer
            every { view.visibility } returns View.VISIBLE
            every { view.isAttachedToWindow } returns true
            every { view.measuredHeight } returns 50
            every { view.getGlobalVisibleRect(any<Rect>()) } answers {
                if (inViewport) firstArg<Rect>().set(0, 0, 320, 50)
                inViewport
            }
            every { view.getLocationInWindow(any()) } answers {
                firstArg<IntArray>()[0] = 0
                firstArg<IntArray>()[1] = 0
            }
            every { view.appEventListener } answers { appEventListener }
            every { view.appEventListener = any() } answers { appEventListener = firstArg() }
            every { view.adListener } answers { listener }
            every { view.adListener = any() } answers { listener = firstArg() }
            val unit = mockk<AudienzzAdUnit>(relaxed = true)
            every { unit.audienzzRefreshIntervalMillis } returns 30_000L
            every { unit.autoRefreshTime } returns 30_000
            every { unit.fetchDemand(any(), any()) } answers {
                requests += firstArg<AdManagerAdRequest>()
                responses += secondArg<(AudienzzResultCode?) -> Unit>()
            }
            handler = AudienzzAdViewHandler(view, unit, context)
            handler.setScreen("feed")
            handlers += handler
        }

        fun load() {
            handler.load(withLazyLoading = false) { _, _ -> }
            handler.enableSmartRefresh()
        }

        /** Completes the latest auction with a delivered creative. */
        fun fill() {
            responses.last()(AudienzzResultCode.NO_BIDS)
            listener.onAdLoaded()
        }
    }

    private val handlers = mutableListOf<AudienzzAdViewHandler>()
    private val events = mutableListOf<EventDomain>()
    private var inViewport = true
    private var oldV2: Boolean? = null

    @Before fun setup() {
        AudienzzPrebidMobile.sdkInitializedOverride = true
        oldV2 = AudienzzPrebidMobile.smartRefreshV2Override
        AudienzzPrebidMobile.smartRefreshV2Override = true
        AppForegroundMonitor.resetForTesting()
        screenAdCoordinatorOverride = ScreenAdCoordinator()
        AudienzzPrebidMobile.observeForegroundRecovery()
        AudienzzPrebidMobile.pageImpression("feed")
        val logger = mockk<org.audienzz.mobile.event.EventLogger>(relaxed = true)
        every { logger.logEvent(capture(events)) } just Runs
        mockkObject(org.audienzz.mobile.di.MainComponent.Companion)
        every { org.audienzz.mobile.di.MainComponent.eventLogger } returns logger
    }

    @After fun cleanup() {
        handlers.forEach { it.destroy() }
        AudienzzPrebidMobile.sdkInitializedOverride = null
        AudienzzPrebidMobile.pageImpression("cleanup")
        screenAdCoordinatorOverride = null
        AppForegroundMonitor.resetForTesting()
        AudienzzPrebidMobile.smartRefreshV2Override = oldV2
        unmockkAll()
    }

    private fun bidRequests() = events.filter { it.eventType == EventType.BID_REQUEST }

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    // region Continued slot

    @Test fun `a handler that continues a cleared slot reports its first auction as a refresh of the same slot`() {
        val context = AudienzzAdRequestContext().also { it.register() }
        val first = Slot(context)
        first.load()
        first.fill()
        assertTrue(first.handler.canClearForDistance)
        first.handler.destroy()

        val second = Slot(context)
        second.handler.markContinuesSlot()
        second.load()

        val (initial, continued) = bidRequests()
        assertEquals("control: the slot's first auction is initial", false, initial.isRefresh)
        assertEquals(0, initial.slotReload)
        assertEquals("the continued slot is a refresh", true, continued.isRefresh)
        assertEquals(1, continued.slotReload)
        val firstTargeting = first.requests.single().customTargeting
        val continuedTargeting = second.requests.single().customTargeting
        assertEquals("same au_slot", firstTargeting.getString("au_slot"), continuedTargeting.getString("au_slot"))
        assertEquals("0", firstTargeting.getString("hb_refresh_count"))
        assertEquals("1", continuedTargeting.getString("hb_refresh_count"))
    }

    @Test fun `a slot that never started loading has nothing to clear`() {
        val slot = Slot(AudienzzAdRequestContext())
        assertFalse(slot.handler.canClearForDistance)
        slot.load()
        assertTrue("an auction in flight can be cleared", slot.handler.canClearForDistance)
    }

    @Test fun `a slot on a released page is not cleared by distance`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        AudienzzPrebidMobile.pageImpression("article")
        assertFalse(slot.handler.canClearForDistance)
    }

    // endregion

    // region Refresh on return

    @Test fun `a return refreshes only an ad at least the minimum age`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()

        advance(4_000)
        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 0)
        assertEquals("a 4 s old ad is kept", 1, slot.responses.size)

        advance(7_000)
        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 0)
        assertEquals("an 11 s old ad is replaced", 2, slot.responses.size)
        assertEquals(true, bidRequests().last().isRefresh)
    }

    @Test fun `a return refresh is fetched off screen`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        inViewport = false
        slot.observer.dispatchOnPreDraw() // the slot scrolls out: viewport block
        advance(11_000)
        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 0)
        assertEquals("the viewport block does not stop a return refresh", 2, slot.responses.size)
    }

    @Test fun `a slot without a creative does not refresh on return`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.responses.last()(AudienzzResultCode.NO_BIDS)
        slot.listener.onAdFailedToLoad(mockk(relaxed = true))
        advance(60_000)
        val before = slot.responses.size
        slot.handler.refreshOnReturn(minAgeMillis = 0, visibleDwellMillis = 0)
        assertEquals(before, slot.responses.size)
    }

    @Test fun `no return refresh while an auction is in flight`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        advance(11_000)
        slot.handler.reloadAd()
        assertEquals(2, slot.responses.size)
        slot.handler.refreshOnReturn(minAgeMillis = 0, visibleDwellMillis = 0)
        assertEquals(2, slot.responses.size)
    }

    @Test fun `return distance 0 waits for the dwell and is cancelled by scrolling past`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        advance(11_000)

        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 1_000)
        advance(500)
        slot.handler.cancelReturnRefresh() // scrolled past
        advance(1_000)
        assertEquals("cancelled before the dwell elapsed", 1, slot.responses.size)

        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 1_000)
        advance(999)
        assertEquals(1, slot.responses.size)
        advance(2)
        assertEquals("refreshed after a full dwell in view", 2, slot.responses.size)
    }

    @Test fun `return distance 0 waits until the slot is refresh-eligible, then dwells`() {
        // Coming back from above, the slot is in the viewport well before its top edge is.
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        inViewport = false
        slot.observer.dispatchOnPreDraw()
        advance(11_000)

        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 1_000)
        advance(3_000)
        assertEquals("armed, but not eligible yet", 1, slot.responses.size)

        inViewport = true
        slot.observer.dispatchOnPreDraw() // the eligible edge
        advance(999)
        assertEquals(1, slot.responses.size)
        advance(2)
        assertEquals("refreshed a full dwell after becoming eligible", 2, slot.responses.size)
    }

    @Test fun `a dwell interrupted by losing eligibility restarts on the next eligible edge`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        advance(11_000)
        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 1_000)
        advance(600)
        inViewport = false
        slot.observer.dispatchOnPreDraw() // ineligible again: dwell stopped, still armed
        advance(2_000)
        assertEquals(1, slot.responses.size)
        inViewport = true
        slot.observer.dispatchOnPreDraw()
        advance(1_001)
        assertEquals(2, slot.responses.size)
    }

    @Test fun `leaving the return distance disarms the return refresh`() {
        val slot = Slot(AudienzzAdRequestContext())
        slot.load()
        slot.fill()
        inViewport = false
        slot.observer.dispatchOnPreDraw()
        advance(11_000)
        slot.handler.refreshOnReturn(minAgeMillis = 10_000, visibleDwellMillis = 1_000)
        slot.handler.cancelReturnRefresh()
        inViewport = true
        slot.observer.dispatchOnPreDraw()
        advance(2_000)
        assertEquals(1, slot.responses.size)
    }

    @Test fun `creative age is measured from the last delivered creative`() {
        val slot = Slot(AudienzzAdRequestContext())
        assertNull(slot.handler.creativeAgeMillis())
        slot.load()
        slot.fill()
        val loadedAt = SystemClock.elapsedRealtime()
        advance(3_000)
        assertEquals(SystemClock.elapsedRealtime() - loadedAt, slot.handler.creativeAgeMillis())
    }

    // endregion
}
