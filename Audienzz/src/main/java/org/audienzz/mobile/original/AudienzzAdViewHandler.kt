package org.audienzz.mobile.original

import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewTreeObserver
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import com.google.android.gms.ads.admanager.AppEventListener
import org.audienzz.mobile.AudienzzAdUnit
import org.audienzz.mobile.util.AudienzzDiagnostics
import org.audienzz.mobile.AudienzzWinningBid
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzResultCode
import org.audienzz.mobile.event.adClick
import org.audienzz.mobile.event.adImpression
import org.audienzz.mobile.event.bidRequest
import org.audienzz.mobile.event.bidResponse
import org.audienzz.mobile.event.AnalyticsPageContext
import org.audienzz.mobile.event.RenderEconomics
import org.audienzz.mobile.event.bidWon
import org.audienzz.mobile.event.entity.AdSubtype
import org.audienzz.mobile.event.entity.AdType
import org.audienzz.mobile.event.entity.ApiType
import org.audienzz.mobile.event.eventLogger
import org.audienzz.mobile.event.noBid
import org.audienzz.mobile.event.util.adSubtype
import org.audienzz.mobile.event.placementVisible
import org.audienzz.mobile.event.viewabilityStart
import org.audienzz.mobile.event.viewabilitySuccess
import org.audienzz.mobile.screen.screenAdCoordinator
import org.audienzz.mobile.refresh.AudienzzRefreshController
import org.audienzz.mobile.refresh.RefreshBlockReason
import org.audienzz.mobile.refresh.RefreshRequestReason
import org.audienzz.mobile.refresh.ScrollMotionPolicy
import org.audienzz.mobile.refresh.ViewScrollMotionWatcher
import org.audienzz.mobile.util.AppForegroundMonitor
import org.audienzz.mobile.util.ViewabilityTracker
import org.audienzz.mobile.util.addContinuousVisibilityListener
import org.audienzz.mobile.util.adViewId
import org.audienzz.mobile.util.addOnBecameVisibleOnScreenListener
import org.audienzz.mobile.util.addPrefetchMarginListener
import org.audienzz.mobile.util.isRefreshEligible
import org.audienzz.mobile.util.isVisibleForSmartRefresh
import org.audienzz.mobile.util.isWithinPrefetchMargin
import org.audienzz.mobile.util.noBidResultCode
import org.audienzz.mobile.util.prebidKeyword
import org.audienzz.mobile.targeting.OwnCampaigns
import org.audienzz.mobile.util.sizesJson
import org.audienzz.mobile.util.unwrapActivity
import java.util.UUID

class AudienzzAdViewHandler @JvmOverloads constructor(
    private val adView: AdManagerAdView,
    private val adUnit: AudienzzAdUnit,
    val requestContext: org.audienzz.mobile.targeting.AudienzzAdRequestContext = org.audienzz.mobile.targeting.AudienzzAdRequestContext(),
) {
    companion object {
        private const val TAG = "AudienzzAdViewHandler"

        /** Prebid targeting keys describing the winning bid. */
        private const val HB_BIDDER_KEY = "hb_bidder"
        private const val HB_PB_KEY = "hb_pb"
        private const val HB_SIZE_KEY = "hb_size"
        private const val HB_FORMAT_KEY = "hb_format"

        /**
         * App-event name the GAM Prebid line item must send when it wins. If your GAM line item
         * uses a different key, change it here.
         */
        private const val PREBID_APP_EVENT = "Prebid"

        /** Fallback bidder_code when the Prebid line item won but hb_bidder was unavailable. */
        private const val PREBID_BIDDER = "prebid"

        /** bidder_code reported when the ad server (Google/AdX/direct) rendered instead of Prebid. */
        private const val AD_SERVER_BIDDER = "google"
    }

    // Serialize Google loads across page changes, bounded by a watchdog if completion is lost.
    // Google callbacks have no request ID: after expiry, an extremely late result cannot be
    // distinguished from a newer load's result on this publisher-owned view.
    private data class GoogleLoad(val auction: Int, val refresh: Int)
    private var googleLoadTimeout: Runnable? = null
    private var creativePageGeneration = 0
    private var renderAuctionId: String? = null
    private var googleLoad: GoogleLoad? = null

    /**
     * A Google creative has been delivered to this view (and not blanked by a page release). Only
     * then is there an ad worth keeping across pages: a slot whose requests only failed retries on
     * return like any other.
     */
    private var showsCreative = false

    /** [keepsAdAcrossPages]: the page went inactive while a Google load was in flight. */
    internal var holdPending = false
        private set
    private var googleEventPageGeneration: Int? = null
    private val acceptsGoogleEvents: Boolean
        get() = googleEventPageGeneration == creativePageGeneration && screenActive && !refreshController.isDestroyed

    /**
     * Viewability and `placementVisible` may count. Not while a page hold waits for a Google load
     * to complete: that load may still finish, but its page is already away.
     */
    internal val countsExposure: Boolean
        get() = acceptsGoogleEvents && !holdPending

    /**
     * [keepsAdAcrossPages]: the displayed creative of a page that is away (or leaving, with its
     * Google load completing). Google still records its impression, and so does the SDK, so the two
     * agree; its viewability waits for the return ([countsExposure]).
     */
    private val keptOnInactivePage: Boolean
        get() = keepsAdAcrossPages && showsCreative && (holdPending || !screenActive) &&
            googleEventPageGeneration == creativePageGeneration && !refreshController.isDestroyed
    private var pendingLoadReason: RefreshRequestReason? = null

    private var isFirstDemandFetch = true
    private var installedAdListener: AdListener? = null
    private var installedAppEventListener: AppEventListener? = null
    private var publisherAdListener: AdListener? = null
    private var publisherAppEventListener: AppEventListener? = null

    // Smart refresh state
    private var smartRefreshListener: ViewTreeObserver.OnPreDrawListener? = null
    private var lastRefreshTime: Long = 0
    private val refreshHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // M1: keep the request BUILDER (not a frozen request) so each auction rebuilds a fresh request
    // carrying the current PPID/consent/targeting rather than values baked in at first load().
    private var gamRequestBuilder: AdManagerAdRequest.Builder? = null
    private var storedCallback: ((AdManagerAdRequest, AudienzzResultCode?) -> Unit)? = null

    /**
     * Whether auctions run header bidding. `false` makes every auction GAM-only: no Prebid request,
     * straight to the GAM load, with refresh, page ownership, blanking and targeting unchanged.
     *
     * For a slot with no Prebid sizes configured. Sending Prebid a request anyway meant either
     * refusing to load (this platform, before) or asking for a 0x0 format that can never fill (iOS,
     * before) — a wasted round trip on every auction, logged as a bidRequest and a noBid for a slot
     * that was never in header bidding. Set before [load].
     */
    var headerBiddingEnabled: Boolean = true

    /**
     * Keep the delivered ad across page transitions instead of releasing it and loading a new one.
     *
     * Off (the default), leaving the banner's page releases it (auction retired, creative blanked)
     * and coming back forces a fresh auction. On, a banner that has loaded is only paused while its
     * page is not the active one: the creative stays, no auction runs and no viewability or
     * `placementVisible` is counted; on return its refresh resumes with the remaining eligible
     * interval, exactly as after scrolling back into view. A return from the background is the same
     * kind of return. A banner that never loaded keeps the default behaviour (released, first load
     * re-armed on return).
     *
     * For slots a reader leaves and comes back to within one visit, such as the ad tiles of an
     * ePaper whose articles open on top of it. Set before [load].
     */
    var keepsAdAcrossPages: Boolean = false

    /**
     * Size the banner to the Prebid creative when the GAM creative that served it has another size.
     * A 300x250 bid served through a 300x600 creative was left smaller and off-centre; a 300x600
     * bid served through a 300x250 creative was cut off. A creative GAM served itself keeps GAM's
     * size. On by default; the remote banner takes it from the ad config's `resizeToPrebidCreative`.
     * See [PrebidCreativeSizer].
     */
    var resizeToPrebidCreative: Boolean
        get() = creativeSizer.enabled
        set(value) { creativeSizer.enabled = value }

    internal val creativeSizer = PrebidCreativeSizer(adView)

    /**
     * Scroll-aware loading. When on (and the banner is lazy):
     * - no auction starts while the reader scrolls past the slot too fast for it to become
     *   viewable — first loads, page replacements and refreshes alike — and the slot is
     *   re-evaluated once scrolling slows down or stops;
     * - no auction starts for a slot outside its prefetch zone;
     * - a request whose slot has left the prefetch zone by the time Prebid answers is dropped
     *   before GAM is asked, and the slot loads afresh if it comes back.
     *
     * A creative GAM has already delivered is never discarded because its slot scrolled away: its
     * response is counted either way, and only an impression can still come of it.
     *
     * Off by default. Remote-config banners take it from the ad config. Set before [load].
     */
    var scrollAwareLoading: Boolean = false

    /**
     * How long the slot must be able to stay on screen to be worth a request, in milliseconds.
     * Scrolling faster than `(viewport height + slot height) / scrollMinDwellMillis` holds it.
     * Default 1000 (the Active View rule: 50% visible for one second). Set before [load].
     */
    var scrollMinDwellMillis: Long = ScrollMotionPolicy.DEFAULT_MIN_DWELL_MILLIS

    private var motionWatcher: ViewScrollMotionWatcher? = null

    // Set once a bridge reports motion itself (see setHostMotionState); from then on the host's
    // verdict replaces native geometry, which cannot see a Flutter scroll.
    private var hostMotionReported = false
    private var hostInZone = true

    private val scrollAwareActive: Boolean
        get() = scrollAwareLoading && lazyLoadConfig?.first == true

    // Viewability tracking (viewability.start / viewability.success)
    private var viewabilityTracker: ViewabilityTracker? = null
    /** Watches whether the slot of the last completed auction reaches the screen (`placementVisible`). */
    private var placementTracker: ViewabilityTracker? = null

    // Render-winner detection (bidder_code / winner_bidder_code on adImpression).
    // prebidWinningBidder = hb_bidder from the Prebid auction; prebidLineItemWon is flipped true
    // when the GAM Prebid line item announces itself via an app event. Both reset per auction.
    private var prebidWinningBidder: String? = null
    private var prebidLineItemWon: Boolean = false
    private var lastWinningBid: AudienzzWinningBid? = null

    // Winning-bid economics from the last auction, reused on adImpression/adClick/viewability.
    private var lastRenderEconomics: RenderEconomics? = null
    // SDK-generated auction id, minted at auction start and reused across every event of that
    // auction (bidRequest → bidResponse/bidWon/noBid → adImpression/adClick/viewability). Prebid
    // only assigns its own id after the request, so we pre-generate one for full-funnel counting.
    private var currentAuctionId: String? = null
    private var currentAnalyticsPage = AnalyticsPageContext()
    // How many times this slot has (re)loaded. Internal only.
    //
    // What is REPORTED is [emittedSlotReload], a binary flag. The counter itself used to be the
    // reported value, so a slot that refreshed four times emitted slot_reload 0,1,2,3 — the
    // collector's contract is "first load or not".
    private var slotReloadCount: Int = 0
    private var requestSlotReload = 0
    private var displayedImpressionRecorded = false
    private var displayedResponseId: String? = null
    private var lastImpressionResponseId: String? = null
    private var hostReportedHidden = false

    // Economics of the creative CURRENTLY ON SCREEN, snapshotted when Google confirmed it rendered.
    //
    // Render events must describe the creative the reader is actually looking at. Reading the most
    // recent auction instead meant that as soon as a replacement's Prebid response arrived — or as
    // soon as it failed and cleared these fields — a late impression, click or viewability callback
    // belonging to the creative still on screen was reported under the replacement's auction id,
    // cpm, creative and bidder.
    private var displayedEconomics: RenderEconomics? = null

    // The Prebid seat behind the DISPLAYED creative, and whether that seat's GAM line item is what
    // actually rendered. Snapshotted rather than read live, because starting the next auction
    // resets the live values — which would silently re-attribute a creative still on screen.
    private var displayedPrebidBidder: String? = null
    private var displayedPrebidLineItemWon: Boolean = false

    // Screen-aware smart refresh (v2). screenActive defaults true so legacy, and screens that never
    // call pageImpression, behave exactly as before; the coordinator flips it on screen changes.
    @Volatile
    private var screenActive = true
    // The ad's host "screen": its host Fragment when the adView lives inside one (so ViewPager2 tabs
    // and fragment navigation are distinct screens), else its host Activity. Resolved on demand
    // (transitions are infrequent) so it stays correct once the view is attached; a non-Activity,
    // non-Fragment context yields null and the ad is never matched to any screen (behaves as today).
    // Pinned once a host Fragment is definitively resolved (the ad belongs to exactly one screen and
    // never migrates). The Activity fallback is NOT cached, so an early resolution before the ad is
    // attached to its Fragment can still upgrade to the Fragment on the next call.
    private var cachedHostScreen: Any? = null

    /**
     * Caller-supplied screen token for hosts the SDK can't infer from the view tree — a Jetpack
     * Compose destination, or any custom navigation model. When set it wins over Fragment/Activity
     * resolution, so the ad belongs to whatever screen the integrator reported to `pageImpression`.
     * Typically a route-key `String`, matched by value (see [isHostedBy]).
     */
    internal var hostScreenOverride: Any? = null

    /**
     * Associate this ad with a screen the SDK can't infer from the view tree — a Jetpack Compose
     * destination, a custom navigation model, or a Flutter / React Native route. Pass the same token
     * you report to [AudienzzPrebidMobile.pageImpression]; it is matched by value, so the key
     * reported on the page impression and the one set here only have to be equal.
     *
     * Must be called **before** [load], which is when the ad joins the current page. A `null` token
     * clears the override and falls back to Fragment/Activity resolution.
     */
    fun setScreen(screenKey: Any?) {
        hostScreenOverride = screenKey
    }

    private fun resolveHostScreen(): Any? {
        hostScreenOverride?.let { return it }
        cachedHostScreen?.let { return it }
        val fragment = try {
            FragmentManager.findFragment<Fragment>(adView)
        } catch (e: IllegalStateException) {
            null // adView is not (yet) within a Fragment's view hierarchy
        }
        if (fragment != null) {
            cachedHostScreen = fragment
            return fragment
        }
        return adView.context.unwrapActivity()
    }

    /** How this slot is named in an `AUDZ` diagnostics line. */
    internal fun diagnosticLabel(): String = adView.adUnitId ?: "unknown"

    /**
     * True when this ad lives on [screen]. Activities and Fragments match by object identity (no
     * `equals` override, so `==` collapses to `===`); an explicit [hostScreenOverride] such as a
     * route-key `String` matches by value, so the same key reported from two places still pairs up.
     */
    internal fun isHostedBy(screen: Any): Boolean {
        val host = resolveHostScreen() ?: return false
        return host === screen || host == screen
    }

    /**
     * Page transition. Active + already loaded → recreate (force a fresh auction); inactive →
     * release: stop the auction and refresh entirely and leave the slot dormant until its page comes
     * back. A never-loaded active banner is left for its normal lazy load.
     *
     * [screenActive] is what keeps the viewport gate, lazy load and [reloadAd] from reviving a
     * released banner in the meantime.
     */
    internal fun onPageActiveChanged(active: Boolean, epoch: Int) {
        if (keepsAdAcrossPages && showsCreative) {
            holdForPage(active, epoch)
            return
        }
        viewabilityTracker?.stop()
        viewabilityTracker = null
        screenActive = active
        val host = resolveHostScreen()?.javaClass?.simpleName ?: "none"
        if (active) {
            // Only an ACTIVE transition stamps the epoch. Stamping on release too would leave a
            // released banner at pageEpoch == coordinator.epoch, and the attach-time adoption test
            // (pageEpoch < epoch) could then never fire — which is exactly the case adoption exists
            // to repair: a banner released because its host wasn't resolvable yet.
            pageEpoch = epoch
            // A hard transition invalidates the outgoing auction even when the SAME page is
            // re-reported: an in-flight response from the previous visit must not load a creative
            // or overwrite this visit's auction analytics.
            auctionGeneration++
            retireCurrentAuction()
            pendingLoadReason = null
            // Blank here, after the retire that would otherwise reveal it — and before the auction,
            // which only blanks on the path where it actually starts. A slot below the fold is
            // refused (NOT_VISIBLE) and defers its replacement until it is scrolled to, so blanking
            // only in the auction path left every off-screen slot showing the PREVIOUS visit's
            // creative. iOS blanks at the same point in recreateForPage.
            blankForReloadIfNeeded()
            refreshController.unblock(RefreshBlockReason.PAGE_INACTIVE, schedule = false)
            if (AppForegroundMonitor.isForeground) {
                refreshController.unblock(RefreshBlockReason.APP_BACKGROUND, schedule = false)
            }
            if (lastRefreshTime != 0L) {
                Log.d(TAG, "pageChange adUnitId=${adView.adUnitId} host=$host — ACTIVE, recreating (loaded before)")
                reloadForScreenChange()
            } else {
                Log.d(TAG, "pageChange adUnitId=${adView.adUnitId} host=$host — ACTIVE, never loaded — re-arming initial load")
                rearmInitialLoad()
            }
        } else {
            Log.d(TAG, "pageChange adUnitId=${adView.adUnitId} host=$host — INACTIVE, releasing")
            refreshController.block(RefreshBlockReason.PAGE_INACTIVE)
            releaseForPage()
        }
    }

    /**
     * [keepsAdAcrossPages]: a page transition pauses or resumes the banner and keeps its creative.
     *
     * The viewability and `placementVisible` watchers stay installed: [countsExposure] is false
     * while [screenActive] is and while the hold is pending, so nothing is counted while the page is
     * away, and a creative that had not been seen yet is still counted once its page returns and it
     * is on screen. Restarting them would report the same creative twice. Its impression is recorded
     * when Google records it ([keptOnInactivePage]).
     */
    private fun holdForPage(active: Boolean, epoch: Int) {
        if (active) {
            holdPending = false
            screenActive = true
            pageEpoch = epoch
            Log.d(TAG, "pageChange adUnitId=${adView.adUnitId} — ACTIVE, keeping the ad")
            refreshController.unblock(RefreshBlockReason.PAGE_INACTIVE, schedule = false)
            if (AppForegroundMonitor.isForeground) {
                refreshController.unblock(RefreshBlockReason.APP_BACKGROUND, schedule = false)
            }
            resumeEligibleWork()
            return
        }
        Log.d(TAG, "pageChange adUnitId=${adView.adUnitId} — INACTIVE, holding the ad")
        // Blocking alone pauses the refresh clock and keeps the eligible time already earned, so
        // the return resumes the remaining interval.
        refreshController.block(RefreshBlockReason.PAGE_INACTIVE)
        if (googleLoad != null) {
            // Google is already loading a creative into this view, and that cannot be cancelled:
            // retiring it would let its creative replace the displayed one while its completion,
            // impression and placementVisible were dropped. Let it complete as part of the visit
            // that started it, then hold (applyPendingHold). Exposure stops now (countsExposure).
            holdPending = true
            refreshKeptTrackers()
            return
        }
        screenActive = false
        retireAuctionKeepingClock()
        refreshKeptTrackers()
    }

    /** Applies a page hold deferred while a Google load was in flight (see [holdForPage]). */
    private fun applyPendingHold() {
        if (!holdPending) return
        holdPending = false
        screenActive = false
        refreshKeptTrackers()
    }

    /**
     * Retires an auction still at the Prebid stage, keeping the displayed creative (nothing is
     * blanked). Retiring clears the refresh clock, which would leave a kept ad with nothing to
     * measure its next refresh from, so the interval restarts from now. With nothing in flight
     * there is nothing to retire, and the clock keeps the eligible time already earned.
     */
    private fun retireAuctionKeepingClock() {
        if (!refreshController.hasRequestInFlight) return
        auctionGeneration++
        retireCurrentAuction()
        refreshController.noteLoadedNow()
    }

    /** Ends any exposure in progress now, rather than on the trackers' next draw or poll. */
    private fun refreshKeptTrackers() {
        viewabilityTracker?.refreshVisibility()
        placementTracker?.refreshVisibility()
    }

    /**
     * Page release: stop everything. Cancels any pending periodic refresh and stops Prebid's
     * auto-refresh, so the handler issues no further auctions or GAM loads until its page returns.
     */
    private fun releaseForPage() {
        // Leaving the screen closes the auction: a later return must not report it as seen.
        stopPlacementVisibility()
        creativePageGeneration++
        creativeSizer.cancel()
        // Bump the generation FIRST so a response already in flight is recognised as stale.
        auctionGeneration++
        retireCurrentAuction()
        // The creative is retired here, so blank it here too. Blanking only once the replacement
        // auction starts meant the outgoing creative was still on screen when the page came back —
        // the user saw the *previous* ad, then a blank, then the new one. Clearing it on the way out
        // means the slot is already empty on the way in.
        blankForReloadIfNeeded()
    }

    /**
     * Stop the refresh timer AND retire the Prebid loader behind it.
     *
     * Cancelling the timer is not enough on its own: a response still in flight re-arms it from both
     * Prebid's success and failure handlers, and Prebid's own refresh calls `load()` directly — it
     * never passes through [canStartAuction]. Without an in-flight successor to destroy it, that
     * loader keeps auctioning forever while every callback is dropped as stale.
     *
     * `AdUnit.destroy()` retires the loader properly (nulls its listeners, kills its timer task) and
     * leaves the ad unit reusable: the next [fetchDemand] builds a fresh loader.
     */
    private fun retireCurrentAuction() {
        // A superseded initial delivery never completed. Keep its replacement initial, even
        // when Prebid had already answered and Google was still loading. Completed deliveries
        // (including no-fill/failure) keep the existing refresh/retry classification.
        // A continued slot ([markContinuesSlot]) reports its first auction as a refresh even when
        // that auction is retired before it completes.
        if (lastRefreshTime == 0L) isFirstDemandFetch = !continuesSlot
        // Retires the outstanding Prebid loader and any scheduled work, WITHOUT recording a block
        // reason. It used to route through pauseSmartRefresh(), which now means "not visible" — so
        // a page transition left the banner permanently blocked on a visibility reason that nothing
        // would ever clear, and the replacement it was supposed to issue never ran.
        //
        // Whether refresh is allowed afterwards is the caller's decision: a page release blocks
        // PAGE_INACTIVE, backgrounding blocks APP_BACKGROUND, and a page activation blocks nothing.
        refreshController.invalidatePending()
        pendingLoadReason = null
        adUnit.destroy()
        initialRequestGeneration = null
        // A cancelled replacement will never reach the Google callback that restores its blank, so
        // without this the slot would sit empty with nothing on the way to refill it. (It no longer
        // also stalls the next auction: blanking hides the ad view's children, not the ad view the
        // visibility gate reads. A caller that is retiring in order to replace — a page release, a
        // page activation — blanks again straight after.)
        restoreFromBlankIfNeeded()
    }

    /**
     * Incremented whenever this banner's liveness changes (page release, background). An auction
     * captures it at [fetchDemand] and every callback invocation re-checks it.
     *
     * Prebid's `BidLoader` re-arms its refresh timer from BOTH the success and the failure response
     * handler (`onResponse` / `failedToLoadBid` both call `setupRefreshTimer()`). So cancelling the
     * timer at release time is not enough: an auction started just before the release delivers its
     * response afterwards, re-arms the timer, and resurrects exactly the zombie loop page-scoping
     * exists to prevent.
     */
    @Volatile
    private var auctionGeneration: Int = 0

    /** The page epoch this banner was registered under; see [ScreenAdCoordinator.epoch]. */
    @Volatile
    private var pageEpoch: Int = 0

    /**
     * Join the page that is active at [load] time and start listening for the signals that can
     * change this banner's liveness: the app going to the background, and the ad view attaching
     * (which is when a host that wasn't resolvable during the page sweep finally resolves).
     *
     * Registration is unconditional — every banner is page-scoped, not just smart-refresh ones —
     * which is what lets the coordinator see banners created through the Flutter and React Native
     * bridges, since those never call [enableSmartRefresh].
     */
    private fun joinCurrentPage() {
        val coordinator = screenAdCoordinator
        coordinator?.register(this)
        pageEpoch = coordinator?.epoch ?: 0
        val active = coordinator?.activeScreen
        screenActive = active == null || isHostedBy(active)
        if (!screenActive) {
            Log.d(TAG, "joinCurrentPage() adUnitId=${adView.adUnitId} — built for a non-active page, released")
            refreshController.block(RefreshBlockReason.PAGE_INACTIVE)
            releaseForPage()
        }

        // The impression owner must be registered before the banner's recovery listener.
        AudienzzPrebidMobile.observeForegroundRecovery()
        AppForegroundMonitor.addListener(foregroundListener)
        if (!adView.isAttachedToWindow) refreshController.block(RefreshBlockReason.DETACHED)
        if (!AppForegroundMonitor.isForeground) refreshController.block(RefreshBlockReason.APP_BACKGROUND)

        // A banner whose view isn't attached yet cannot resolve its host Fragment/Activity, so a page
        // sweep running in that window releases it. Re-check on attach.
        adView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                refreshController.unblock(RefreshBlockReason.DETACHED, schedule = false)
                // Any released banner is a candidate: the coordinator re-checks the host, which is
                // the thing that just became resolvable. Requiring an older epoch here excluded the
                // common case — created during the active epoch, before its Fragment was attached.
                if (!screenActive) {
                    screenAdCoordinator?.adoptIfOnActiveScreen(this@AudienzzAdViewHandler)
                }
                resumeEligibleWork()
            }

            override fun onViewDetachedFromWindow(v: View) {
                // A detached view cannot render, so a refresh into it would be an impression-less
                // request. Reattaching clears only this reason.
                refreshController.block(RefreshBlockReason.DETACHED)
            }
        })
    }

    /**
     * Prebid's refresh on Android is a `Handler.postDelayed` on the main Looper, which keeps running
     * while the app is in the background — and the original API hardcodes its visibility check to
     * always-true, so nothing else stops it. Left alone, a backgrounded app keeps auctioning and
     * GAM-loading indefinitely, producing requests that can never become impressions. (iOS gets this
     * for free: its refresh is a main-RunLoop `Timer`, which the OS freezes on backgrounding.)
     *
     * Coming back to the foreground is handled by a current-page recovery sweep, which recreates
     * the active page's banners. An app that never calls `pageImpression` has no such transition, so
     * this restores its refresh directly — otherwise backgrounding once would silently kill refresh
     * for the rest of the process, changing behaviour for apps that don't use page impressions at
     * all.
     */
    private val foregroundListener = object : AppForegroundMonitor.Listener {
        override fun onEnterBackground() {
            Log.d(TAG, "background adUnitId=${adView.adUnitId} — stopping auto refresh")
            refreshController.block(RefreshBlockReason.APP_BACKGROUND)
            if (keepsAdAcrossPages && showsCreative) {
                // A kept ad comes back to the same creative, so the return does not reload it and
                // its refresh clock must survive: retiring unconditionally cleared it, and refresh
                // never resumed. Only an auction still at the Prebid stage is retired; a Google load
                // in flight completes as part of this visit.
                if (googleLoad == null) retireAuctionKeepingClock()
                refreshKeptTrackers()
            } else {
                // Invalidate in-flight auctions and retire the loader behind them: a response
                // landing while backgrounded re-arms Prebid's timer from both its success and
                // failure handlers, and that refresh calls load() directly without passing the
                // auction gate.
                auctionGeneration++
                retireCurrentAuction()
            }
            // The OTHER refresh owner. A GAM ad unit can carry a server-configured refresh rate,
            // which the GMA banner runs entirely on its own — the SDK cannot read it, and the
            // request it issues reuses the last auction's Prebid keywords. `BaseAdView.pause()` is
            // the one lever the GMA API gives us over it, and it is the call Google documents for
            // Activity.onPause; without it a backgrounded app keeps taking GAM refreshes nobody can
            // see. (No equivalent exists on iOS — GMA exposes no refresh, pause or resume there —
            // so the server-side setting is the only control on that platform.)
            runCatching { adView.pause() }
                .onFailure { Log.w(TAG, "adView.pause() failed for adUnitId=${adView.adUnitId}", it) }
        }

        override fun onEnterForeground() {
            // Symmetric with the pause above. Idempotent, so an app that already calls this from
            // its own Activity lifecycle is unaffected.
            runCatching { adView.resume() }
                .onFailure { Log.w(TAG, "adView.resume() failed for adUnitId=${adView.adUnitId}", it) }
            // Decide ownership BEFORE unblocking can schedule a periodic request.
            if (AudienzzPrebidMobile.hasPendingForegroundRecovery) return
            refreshController.unblock(RefreshBlockReason.APP_BACKGROUND, schedule = false)
            resumeEligibleWork()

        }
    }

    /**
     * Force a fresh auction on screen activation (v2). Unlike [resumeSmartRefresh] (remaining eligible time),
     * this always refetches when the ad has loaded before — the "new pageImpression → reload"
     * semantics on screen change.
     */
    internal fun reloadForScreenChange() {
        if (storedCallback == null || lastRefreshTime == 0L) return
        // This transition owns the replacement, so any pending periodic refresh or retry is retired
        // rather than allowed to issue a second one for the same transition.
        refreshController.invalidatePending()
        fetchDemand(RefreshRequestReason.PAGE_IMPRESSION)
    }

    // ── Slot clear / refresh on return (ad config clearDistanceDp, refreshOnReturnMinSeconds) ──

    /** Set by [markContinuesSlot]: this handler replaces a cleared one in the same slot. */
    private var continuesSlot = false

    /** When Google last delivered a creative ([SystemClock.elapsedRealtime]); 0 before the first. */
    private var creativeLoadedAtElapsed = 0L

    /** A refresh on return waiting out its visibility dwell. */
    private var pendingReturnRefresh: Runnable? = null

    /**
     * Return distance 0: the slot is back in the viewport and its refresh waits for it to be
     * refresh-eligible for [returnDwellMillis]. The minimum creative age it was armed with; null
     * when nothing is armed. Stays armed through a dwell that ends ineligible — a slot coming back
     * from above shows its top edge last — until [cancelReturnRefresh] (the slot left again).
     */
    private var armedReturnMinAgeMillis: Long? = null
    private var returnDwellMillis = 0L

    /** The smart-refresh gate in use ([enableSmartRefresh]); the return dwell uses the same one. */
    private var smartRefreshUsesV2 = true
    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * This handler continues a slot whose previous handler was cleared ([AudienzzRemoteBannerView]
     * `clearDistanceDp`): its first auction is reported as a refresh of the slot (`is_refresh`,
     * `slot_reload=1`), not as a new placement. `au_slot` and `hb_refresh_count` already continue
     * through the shared request context. Call before [load].
     *
     * Public for view layers that clear slots themselves (the Flutter plugin): give the new
     * handler the previous one's [AudienzzAdRequestContext] as well.
     */
    fun markContinuesSlot() {
        continuesSlot = true
        isFirstDemandFetch = false
        slotReloadCount = maxOf(slotReloadCount, 1)
    }

    /**
     * Whether there is anything to clear: an auction started or completed, and the slot is not
     * in a state that owns its creative for a reason other than distance (a released or leaving
     * page, or a gallery slot kept across pages).
     */
    internal val canClearForDistance: Boolean
        get() = (lastRefreshTime != 0L || refreshController.hasRequestInFlight || googleLoad != null) &&
            screenActive && !holdPending && !keepsAdAcrossPages && !refreshController.isDestroyed

    /** Age of the displayed creative in ms, or null when Google never delivered one. */
    internal fun creativeAgeMillis(): Long? =
        creativeLoadedAtElapsed.takeIf { showsCreative && it > 0L }
            ?.let { SystemClock.elapsedRealtime() - it }

    /**
     * The slot came back within its return distance (ad config `refreshOnReturnMinSeconds`).
     * Refreshes now — or, with [visibleDwellMillis] > 0 (return distance 0), once the slot has
     * stayed in view that long and is refresh-eligible — if it shows a creative at least
     * [minAgeMillis] old. Superseded by the next call and cancelled by [cancelReturnRefresh].
     *
     * Public for view layers that measure the slot's distance themselves (the Flutter plugin).
     * With the default [visibleDwellMillis] of 0 the caller has decided the slot is back: the
     * refresh may start off screen, as with a return distance above 0. Nothing starts for a slot
     * without a creative, on an inactive page, during a hold or while a request is in flight.
     */
    fun refreshOnReturn(minAgeMillis: Long, visibleDwellMillis: Long = 0L) {
        cancelReturnRefresh()
        if (visibleDwellMillis <= 0L) {
            tryReturnRefresh(minAgeMillis)
            return
        }
        armedReturnMinAgeMillis = minAgeMillis
        returnDwellMillis = visibleDwellMillis
        if (isEligibleForReturnDwell()) startReturnDwell()
    }

    /** The slot left its return distance again: an armed or running return refresh is dropped. */
    fun cancelReturnRefresh() {
        armedReturnMinAgeMillis = null
        stopReturnDwell()
    }

    private fun isEligibleForReturnDwell(): Boolean =
        if (smartRefreshUsesV2) adView.isRefreshEligible() else adView.isVisibleForSmartRefresh()

    /** The armed slot became refresh-eligible: refresh once it has stayed so for the dwell. */
    private fun startReturnDwell() {
        if (armedReturnMinAgeMillis == null || pendingReturnRefresh != null) return
        val dwell = Runnable {
            pendingReturnRefresh = null
            val minAge = armedReturnMinAgeMillis ?: return@Runnable
            if (!isEligibleForReturnDwell()) return@Runnable // still armed: the next eligible edge restarts it
            armedReturnMinAgeMillis = null
            tryReturnRefresh(minAge)
        }
        pendingReturnRefresh = dwell
        mainHandler.postDelayed(dwell, returnDwellMillis)
    }

    private fun stopReturnDwell() {
        pendingReturnRefresh?.let { mainHandler.removeCallbacks(it) }
        pendingReturnRefresh = null
    }

    private fun tryReturnRefresh(minAgeMillis: Long) {
        val age = creativeAgeMillis()
        val skip = when {
            storedCallback == null || refreshController.isDestroyed -> "not-loaded"
            age == null -> "no-creative"
            !screenActive -> "page-inactive"
            holdPending -> "hold"
            googleLoad != null || refreshController.hasRequestInFlight -> "inflight"
            age < minAgeMillis -> "young"
            // Checked before retiring anything: a refused auction must not cost the slot its
            // periodic refresh clock.
            !canStartAuction(RefreshRequestReason.RETURN_REFRESH) -> "blocked"
            else -> null
        }
        if (skip != null) {
            logReturnSkip(skip, age)
            return
        }
        Log.d(TAG, "refreshOnReturn() adUnitId=${adView.adUnitId} — creative ${age}ms old, refreshing")
        AudienzzDiagnostics.log("slot", "returnRefresh", "slot" to diagnosticLabel(), "ageMs" to age)
        auctionGeneration++
        retireCurrentAuction()
        fetchDemand(RefreshRequestReason.RETURN_REFRESH)
    }

    private fun logReturnSkip(reason: String, age: Long?) {
        Log.d(TAG, "refreshOnReturn() adUnitId=${adView.adUnitId} — skipped ($reason)")
        AudienzzDiagnostics.log("slot", "returnSkip", "slot" to diagnosticLabel(), "reason" to reason, "ageMs" to age)
    }

    /**
     * Force a fresh auction now, ignoring the remaining eligible interval of [resumeSmartRefresh].
     *
     * Public entry point for a manual reload — e.g. the React Native / Flutter bridges reloading a
     * banner when its screen (route/tab) becomes active again, or a publisher triggering a refresh
     * on demand. No-op before the handler has been set up (the initial load hasn't started yet).
     */
    fun reloadAd() {
        if (storedCallback == null) return
        // Never re-auction a banner the page sweep has released — the bridges broadcast reloads, and
        // without this a released banner on a kept-mounted route would come back to life.
        if (!screenActive) {
            Log.d(TAG, "reloadAd() adUnitId=${adView.adUnitId} — page released, skipping")
            return
        }
        // Nor one whose page is leaving: the Google load still in flight completes for the visit
        // that started it, then the hold applies. A reload now would retire that load while its
        // creative still replaced the displayed one.
        if (holdPending) {
            Log.d(TAG, "reloadAd() adUnitId=${adView.adUnitId} — page leaving, skipping")
            return
        }
        auctionGeneration++
        retireCurrentAuction()
        fetchDemand(RefreshRequestReason.PAGE_IMPRESSION)
    }

    private var blankedForReload = false

    /**
     * Hide the current creative while its replacement is on the way, keeping the slot's size.
     *
     * Hides the ad view's **children** rather than the ad view itself. [AdManagerAdView] is a
     * ViewGroup whose children are the rendered creative, and the visibility gate
     * ([org.audienzz.mobile.util.isRefreshEligible]) rejects anything whose own `visibility` is not
     * `VISIBLE` — so blanking the ad view made the slot ineligible for the very auction meant to
     * refill it. That is why blanking used to be deferred until an auction was already starting,
     * and it is what made an earlier blank unsafe. Hiding the children leaves the gate's view of
     * the world untouched.
     *
     * `INVISIBLE` rather than transparency on purpose: a fully transparent creative would still be
     * laid out and still take touches, so a tap on an apparently empty slot would click the ad that
     * is on its way out.
     */
    private fun blankForReloadIfNeeded() {
        if (!AudienzzPrebidMobile.blankOnScreenReload || blankedForReload) return
        // Do not take ownership of visibility the publisher already set to hidden.
        if (adView.visibility != View.VISIBLE) return
        if (adView.childCount == 0) return
        viewabilityTracker?.stop()
        viewabilityTracker = null
        for (i in 0 until adView.childCount) {
            adView.getChildAt(i).visibility = View.INVISIBLE
        }
        blankedForReload = true
        AudienzzDiagnostics.log(
            "slot", "blank",
            "adUnit" to adView.adUnitId,
            "children" to adView.childCount,
        )
    }

    /** Reveal a creative hidden by [blankForReloadIfNeeded]. No-op unless this slot blanked itself. */
    private fun restoreFromBlankIfNeeded() {
        if (!blankedForReload) return
        blankedForReload = false
        // Re-read the children: a freshly rendered creative may be a different child than the one
        // that was hidden.
        for (i in 0 until adView.childCount) {
            adView.getChildAt(i).visibility = View.VISIBLE
        }
        AudienzzDiagnostics.log(
            "slot", "reveal",
            "adUnit" to adView.adUnitId,
            "children" to adView.childCount,
        )
    }

    /**
     * Executes ad loading if no request is running.
     *
     * @param withLazyLoading allows to postpone fetchDemand call until view is near the viewport.
     * @param prefetchMarginDp distance in dp before the view enters the viewport that triggers
     *   loading. Only used when [withLazyLoading] is true. Pass 0 to fire only when the view is
     *   exactly on screen (legacy behaviour). **Default: 400 dp.**
     *
     *   **RecyclerView note:** [prefetchMarginDp] has no practical effect inside a RecyclerView
     *   because RecyclerView only creates ViewHolders just before the item is displayed — the view
     *   is already positioned within the margin by the time [load] is called. For RecyclerView,
     *   use `withLazyLoading = false` and rely on [androidx.recyclerview.widget.RecyclerView]'s
     *   own item prefetch (`setItemPrefetchEnabled` / `setInitialPrefetchItemCount`).
     */
    @JvmOverloads fun load(
        withLazyLoading: Boolean = true,
        prefetchMarginDp: Int = 200,
        gamRequestBuilder: AdManagerAdRequest.Builder = AdManagerAdRequest.Builder(),
        callback: (AdManagerAdRequest, AudienzzResultCode?) -> Unit,
    ) {
        this.gamRequestBuilder = gamRequestBuilder
        storedCallback = callback
        lazyLoadConfig = withLazyLoading to prefetchMarginDp
        // The configured cadence lives in the controller. Prebid is never given an interval, so it
        // schedules nothing on either its success or its failure path.
        adUnit.refreshIntervalObserver = { millis ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                refreshController.setIntervalMillis(millis)
            } else {
                refreshHandler.post {
                    if (!refreshController.isDestroyed) refreshController.setIntervalMillis(millis)
                }
            }
        }
        refreshController.setIntervalMillis(adUnit.audienzzRefreshIntervalMillis)
        joinCurrentPage()
        // Before the lazy trigger is armed, so a slot whose trigger fires mid-fling is already held.
        if (scrollAwareActive && !hostMotionReported) startMotionWatcher()

        if (withLazyLoading) {
            initialTriggerArmed = true
            if (prefetchMarginDp > 0) {
                Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy ON, prefetchMargin=${prefetchMarginDp}dp, waiting for view to enter range")
                adView.addPrefetchMarginListener(marginDp = prefetchMarginDp) { onLazyTrigger() }
            } else {
                Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy ON, prefetchMargin=0 (exact visibility), waiting for view to appear")
                adView.addOnBecameVisibleOnScreenListener { onLazyTrigger() }
            }
        } else if (screenActive) {
            Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy OFF, starting fetchDemand immediately")
            fetchDemand(RefreshRequestReason.FIRST_LOAD)
        } else {
            // Built for a page the user has already left (async setup that finished after the
            // transition). Stay dormant; onPageActiveChanged re-arms this when the page returns.
            Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy OFF but page not active, deferring")
        }
    }

    /**
     * Re-arm the very first load for a banner that never got one because its page wasn't active
     * when the trigger fired.
     *
     * The viewport helpers are one-shot: they remove their listener before invoking the callback, so
     * a callback rejected for an inactive page consumes the only trigger the banner had. Without
     * this the slot stays dormant forever — page activation does nothing, because activation only
     * recreates banners that have loaded before.
     */
    private fun rearmInitialLoad() {
        if (storedCallback == null || lastRefreshTime != 0L) return
        // Don't stack triggers. The original listener may never have fired (still outside the
        // margin), in which case it is still armed; and an initial request may already be in
        // flight, in which case lastRefreshTime is still 0 but a second fetch would double-auction.
        if (initialRequestGeneration == auctionGeneration) {
            Log.d(TAG, "rearmInitialLoad() adUnitId=${adView.adUnitId} — request in flight")
            return
        }
        if (scrollAwareActive && hostMotionReported) {
            // The host owns "is this slot near the viewport"; native geometry cannot see its scroll,
            // so a native trigger still armed says nothing and must not stand in the way.
            if (hostInZone) {
                fetchDemand(RefreshRequestReason.FIRST_LOAD)
            } else {
                pendingLoadReason = RefreshRequestReason.FIRST_LOAD
            }
            return
        }
        if (initialTriggerArmed) {
            Log.d(TAG, "rearmInitialLoad() adUnitId=${adView.adUnitId} — trigger already armed")
            return
        }
        val lazy = lazyLoadConfig
        if (lazy == null) {
            fetchDemand(RefreshRequestReason.FIRST_LOAD)
            return
        }
        val (withLazyLoading, prefetchMarginDp) = lazy
        if (!withLazyLoading) {
            fetchDemand(RefreshRequestReason.FIRST_LOAD)
        } else {
            initialTriggerArmed = true
            if (prefetchMarginDp > 0) {
                adView.addPrefetchMarginListener(marginDp = prefetchMarginDp) { onLazyTrigger() }
            } else {
                adView.addOnBecameVisibleOnScreenListener { onLazyTrigger() }
            }
        }
    }

    /** True while a one-shot lazy trigger is registered and unconsumed. */
    private var initialTriggerArmed: Boolean = false

    /**
     * Generation of the in-flight first request, or null when none is live.
     *
     * A plain "already requested" boolean could never be cleared, so once a first auction was superseded
     * (same-page re-report, background) the banner refused to re-arm and stayed blank forever.
     * Comparing against [auctionGeneration] distinguishes a live request from an invalidated one.
     */
    private var initialRequestGeneration: Int? = null

    /** Shared body for the lazy-load triggers, so [load] and [rearmInitialLoad] behave identically. */
    private fun onLazyTrigger() {
        // The helpers are one-shot: reaching here means the listener has already removed itself.
        initialTriggerArmed = false
        if (!screenActive) {
            Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy trigger fired but page released, will re-arm on activation")
            return
        }
        if (lastRefreshTime != 0L) return
        if (scrollAwareActive && hostMotionReported && !hostInZone) {
            // The native trigger fired, but the host — which can see the scroll — says the slot is
            // not near the viewport. Wait for the host to report it in range.
            pendingLoadReason = RefreshRequestReason.FIRST_LOAD
            return
        }
        Log.d(TAG, "load() adUnitId=${adView.adUnitId} — lazy trigger fired, starting fetchDemand")
        fetchDemand(RefreshRequestReason.FIRST_LOAD)
    }

    /** Lazy-load settings from [load], retained so [rearmInitialLoad] can re-register the trigger. */
    private var lazyLoadConfig: Pair<Boolean, Int>? = null

    /**
     * M1: builds a fresh [AdManagerAdRequest] from the retained builder, re-reading the PPID and
     * re-applying current global targeting so every auction (including refreshes) reflects the
     * latest PPID/consent/targeting instead of a snapshot frozen at first load. GAM's
     * addCustomTargeting/setPublisherProvidedId overwrite per key, so reusing the builder does not
     * duplicate values.
     */
    private fun buildRequest(): AdManagerAdRequest {
        val builder = gamRequestBuilder ?: AdManagerAdRequest.Builder()
        builder.applyPublisherProvidedId(AudienzzPrebidMobile.ppidManager?.getPpid())
        // Global targeting and the SDK's keys go onto the built request, not this retained
        // builder (see AudienzzAdRequestContext.buildPublisherRequest).
        return requestContext.buildRequest(builder, slotTargeting = adUnit.getSlotTargeting())
    }

    /**
     * Sets the PPID on the retained request builder, and — importantly — clears it when there is
     * none.
     *
     * The builder is deliberately reused across auctions so the publisher's own targeting survives,
     * which also means a PPID set on an earlier auction stays on it until something overwrites it.
     * Applying the PPID only when non-null therefore left the previous identifier on every
     * subsequent request after consent was withdrawn or the backend turned PPID off — exactly the
     * cases where it must stop being sent.
     *
     * GMA annotates the setter's parameter non-null, so clearing goes through the public method
     * reflectively. The method name is stable public API (not obfuscated) and the implementation is
     * a plain field assignment; if a future version rejects null we log and leave the builder as it
     * was rather than crash a publisher's ad load.
     */
    private fun AdManagerAdRequest.Builder.applyPublisherProvidedId(ppid: String?) {
        if (ppid != null) {
            setPublisherProvidedId(ppid)
            return
        }
        try {
            AdManagerAdRequest.Builder::class.java
                .getMethod("setPublisherProvidedId", String::class.java)
                .invoke(this, null)
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "Could not clear the PPID on the request builder: ${e.message}")
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not clear the PPID on the request builder: ${e.message}")
        }
    }

    /**
     * Enables viewport-aware smart refresh: pauses auto-refresh when the view scrolls off-screen
     * and resumes the remaining eligible interval when it returns to the viewport.
     *
     * Call once after [load]. Stop tracking with [disableSmartRefresh].
     */
    fun enableSmartRefresh() {
        if (smartRefreshListener != null) {
            Log.d(TAG, "enableSmartRefresh() adUnitId=${adView.adUnitId} — already enabled, skipping")
            return
        }
        val useV2 = AudienzzPrebidMobile.isSmartRefreshV2Enabled()
        smartRefreshUsesV2 = useV2
        Log.d(
            TAG,
            "enableSmartRefresh() adUnitId=${adView.adUnitId} — viewport tracking enabled (v2=$useV2), " +
                "interval=${refreshController.intervalMillis}ms",
        )
        // The listener now only reports visibility. It used to compute the remaining interval and
        // post its own delayed fetch, which is one of the two schedulers that could each issue a
        // request for the same moment. The controller alone measures eligible time and schedules
        // the remaining interval after a visibility resume.
        smartRefreshListener = adView.addContinuousVisibilityListener(
            useDirectionalGate = useV2,
            onBecameVisible = {
                clearViewportBlock()
                startReturnDwell()
            },
            onBecameHidden = {
                refreshController.block(RefreshBlockReason.NOT_VISIBLE)
                stopReturnDwell()
            },
        )

        // The hidden edge is only delivered on a visible -> hidden transition. A banner prefetched
        // while off screen never produced that edge, so its refresh would have run at 0%
        // viewability. Take an initial level reading instead of waiting for an edge.
        val eligibleAtEnable = if (useV2) adView.isRefreshEligible() else adView.isVisibleForSmartRefresh()
        if (!eligibleAtEnable) {
            Log.d(TAG, "enableSmartRefresh() adUnitId=${adView.adUnitId} — not visible at enable time, blocking refresh until it enters the viewport")
            refreshController.block(RefreshBlockReason.NOT_VISIBLE)
        }

        // Page registration happens in load(), unconditionally -- see joinCurrentPage().
    }

    /**
     * Called by the Flutter Dart visibility layer when the ad becomes hidden (< 20% on screen).
     * Cancels any pending scheduled refresh and stops Prebid's auto-refresh timer.
     *
     * Designed to be driven from outside (e.g. Flutter's RenderBox.localToGlobal() polling)
     * instead of the native [enableSmartRefresh] OnPreDrawListener, which is unreliable inside
     * Flutter because the platform view is never physically moved when a Flutter scroll occurs.
     */
    /**
     * Publisher pause. Durable and independent: a viewport resume, a page impression or a return to
     * the foreground will not undo it — only [resumeAutoRefresh] will.
     *
     * This replaces [org.audienzz.mobile.AudienzzAdUnit.stopAutoRefresh], which acted on Prebid's
     * `BidLoader` — an object `fetchDemand` replaces, so the call routinely stopped a loader that
     * had already been retired while its replacement kept auctioning.
     */
    fun stopAutoRefresh() {
        Log.d(TAG, "stopAutoRefresh() adUnitId=${adView.adUnitId} — publisher pause")
        refreshController.block(RefreshBlockReason.PUBLISHER)
    }

    /**
     * Clears the publisher pause. Refresh only actually resumes once nothing else is holding it —
     * the banner is on the active page, visible, attached, and the app is in the foreground.
     */
    fun resumeAutoRefresh() {
        Log.d(TAG, "resumeAutoRefresh() adUnitId=${adView.adUnitId} — publisher resume")
        refreshController.unblock(RefreshBlockReason.PUBLISHER, schedule = false)
        resumeEligibleWork()
    }

    fun pauseSmartRefresh() {
        hostReportedHidden = true
        viewabilityTracker?.refreshVisibility()
        Log.d(TAG, "pauseSmartRefresh() adUnitId=${adView.adUnitId} — viewport pause")
        refreshController.block(RefreshBlockReason.NOT_VISIBLE)
    }

    /**
     * Called by the Flutter Dart visibility layer when the selected viewport gate allows refresh.
     * Clears the viewport hold and resumes the remaining eligible interval once every hold clears.
     * Time spent hidden is excluded; eligible time earned before the pause is retained.
     */
    fun resumeSmartRefresh() {
        hostReportedHidden = false
        viewabilityTracker?.refreshVisibility()
        clearViewportBlock()
    }

    private fun clearViewportBlock() {
        if (storedCallback == null) {
            Log.w(TAG, "resumeSmartRefresh() adUnitId=${adView.adUnitId} — not loaded yet (no callback), skipping")
            return
        }
        refreshController.unblock(RefreshBlockReason.NOT_VISIBLE, schedule = false)
        resumeEligibleWork()
    }

    /**
     * A cover reported by the host, which native geometry cannot see: a pointer-transparent veil,
     * a painted overlay, a platform-view occlusion only the framework knows about.
     *
     * Deliberately its own block. A viewport resume must never clear a cover, and clearing a cover
     * must never clear a viewport hold — on a RemoteBanner both writers are live at once, so
     * sharing one reason let each undo the other.
     */
    fun pauseForHostCover() {
        Log.d(TAG, "pauseForHostCover() adUnitId=${adView.adUnitId} — host reported a cover")
        refreshController.block(RefreshBlockReason.HOST_REPORTED_HIDDEN)
    }

    /** Clears only the host cover. A geometry hold, a publisher stop and a page release survive. */
    fun resumeFromHostCover() {
        if (storedCallback == null) {
            Log.w(TAG, "resumeFromHostCover() adUnitId=${adView.adUnitId} — not loaded yet, skipping")
            return
        }
        Log.d(TAG, "resumeFromHostCover() adUnitId=${adView.adUnitId} — host cleared the cover")
        refreshController.unblock(RefreshBlockReason.HOST_REPORTED_HIDDEN, schedule = false)
        resumeEligibleWork()
    }

    /**
     * Scroll-aware loading for hosts whose scroll native geometry cannot see — the Flutter and
     * React Native bridges, where the ad view is a platform view the framework moves itself.
     *
     * [hold]: the reader is scrolling past the slot too fast for it to become viewable.
     * [inZone]: the slot is within its prefetch distance of the viewport.
     *
     * The first call hands both decisions to the host for good and stops the native watcher. No-op
     * unless [scrollAwareLoading] is on and the banner is lazy.
     */
    fun setHostMotionState(hold: Boolean, inZone: Boolean) {
        if (!scrollAwareActive || refreshController.isDestroyed) return
        if (!hostMotionReported) {
            hostMotionReported = true
            stopMotionWatcher()
        }
        val enteredZone = inZone && !hostInZone
        hostInZone = inZone
        when {
            hold != isMotionHeld -> onMotionHoldChanged(hold, speed = null, holdSpeed = null)
            // Coming into range is what a deferred first load or replacement is waiting for.
            enteredZone && !hold -> resumeEligibleWork()
        }
    }

    private val isMotionHeld: Boolean
        get() = RefreshBlockReason.FAST_SCROLL in refreshController.blockReasons

    private fun startMotionWatcher() {
        if (motionWatcher != null) return
        motionWatcher = ViewScrollMotionWatcher(adView, scrollMinDwellMillis) { hold, speed, holdSpeed ->
            onMotionHoldChanged(hold, speed, holdSpeed)
        }.also { it.start() }
    }

    private fun stopMotionWatcher() {
        motionWatcher?.stop()
        motionWatcher = null
    }

    private fun onMotionHoldChanged(hold: Boolean, speed: Float?, holdSpeed: Float?) {
        if (refreshController.isDestroyed) return
        val density = adView.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f
        if (hold) {
            AudienzzDiagnostics.log(
                "load", "hold",
                "adUnit" to adView.adUnitId,
                "v" to speed?.let { (it / density).toInt() },
                "vHold" to holdSpeed?.let { (it / density).toInt() },
            )
            refreshController.block(RefreshBlockReason.FAST_SCROLL)
        } else {
            AudienzzDiagnostics.log(
                "load", "release",
                "adUnit" to adView.adUnitId,
                "reason" to if (speed == null) "host" else if (speed == 0f) "idle" else "slow",
            )
            refreshController.unblock(RefreshBlockReason.FAST_SCROLL, schedule = false)
            // Re-evaluate: a deferred first load re-arms its trigger (which fires at once if the
            // slot is in range), a deferred replacement runs if it is now eligible.
            resumeEligibleWork()
        }
    }

    /**
     * True when the slot is out of reach for a request: outside its prefetch zone and not about to
     * come to rest on screen. Only meaningful while [scrollAwareActive].
     */
    private fun isOutOfReach(): Boolean {
        if (hostMotionReported) return !hostInZone
        if (adView.parent == null || !adView.isAttachedToWindow) return true
        val marginDp = (lazyLoadConfig?.second ?: 0).coerceAtLeast(0)
        val density = adView.resources?.displayMetrics?.density?.takeIf { it > 0f } ?: 1f
        if (adView.isWithinPrefetchMargin((marginDp * density).toInt())) return false
        return motionWatcher?.isOnScreenAtRest() != true
    }

    /**
     * Prebid answered, but the slot has left its prefetch zone. Skip GAM: a response served into a
     * slot nobody will see is counted as served and never as rendered. The request is owed again,
     * so the slot loads afresh when it comes back.
     */
    private fun dropBeforeGoogle(reason: RefreshRequestReason) {
        Log.d(TAG, "startGoogleLoad() adUnitId=${adView.adUnitId} — slot left the prefetch zone, dropping $reason before GAM")
        AudienzzDiagnostics.log(
            "load", "drop",
            "adUnit" to adView.adUnitId,
            "stage" to "preGam",
            "reason" to reason,
            "auction" to currentAuctionId,
        )
        // Clears the in-flight request without counting it as a load; nothing was delivered.
        refreshController.invalidatePending()
        initialRequestGeneration = null
        // A superseded first delivery stays a first delivery (see retireCurrentAuction).
        if (lastRefreshTime == 0L) isFirstDemandFetch = true
        // Owed again. A blanked slot stays blank: its replacement is still coming.
        pendingLoadReason = reason
        if (reason == RefreshRequestReason.FIRST_LOAD) rearmInitialLoad()
    }

    /** Stops smart refresh tracking started by [enableSmartRefresh]. */
    fun disableSmartRefresh() {
        Log.d(TAG, "disableSmartRefresh() adUnitId=${adView.adUnitId}")
        smartRefreshListener?.let {
            if (adView.viewTreeObserver.isAlive) {
                adView.viewTreeObserver.removeOnPreDrawListener(it)
            }
        }
        smartRefreshListener = null
        stopMotionWatcher()
        screenAdCoordinator?.deregister(this)
        refreshController.destroy()
        adUnit.refreshIntervalObserver = null
        pendingLoadReason = null
        AppForegroundMonitor.removeListener(foregroundListener)
        // disableSmartRefresh() is the teardown hook called from the ad view's destroy().
        viewabilityTracker?.stop()
        viewabilityTracker = null
    }

    /**
     * Releases all refresh and lifecycle resources held by this handler: stops smart refresh,
     * cancels any pending scheduled refresh, stops Prebid's auto-refresh and destroys the
     * underlying Prebid ad unit (tearing down its [org.prebid.mobile.BidLoader] so no further
     * auctions fire), and drops the retained request/callback.
     *
     * H1: without this there was no way to stop the refresh loop or release the
     * `BidLoader -> listener -> adView -> Activity` chain on view detach / Activity destroy when
     * smart refresh is off (the default). Call from the host's lifecycle teardown (e.g. Activity
     * `onDestroy` or a RecyclerView `onViewRecycled`). The handler must not be reused afterwards.
     */
    fun destroy() {
        Log.d(TAG, "destroy() adUnitId=${adView.adUnitId}")
        cancelReturnRefresh()
        stopPlacementVisibility()
        disableSmartRefresh()
        stopMotionWatcher()
        cancelGoogleLoadTimeout()
        googleLoad = null
        creativeSizer.cancel()
        adUnit.stopAutoRefresh()
        adUnit.destroy()
        gamRequestBuilder = null
        storedCallback = null
    }

    /**
     * The one place an auction can start. Every entry point — first load, lazy trigger, viewport
     * resume, page activation, manual reload, Prebid's own refresh — funnels through [fetchDemand],
     * so this is the single gate that decides whether auctioning is legitimate right now. Guarding
     * the call sites individually is what let earlier revisions leak an auction through whichever
     * path was missed.
     */
    /**
     * The single owner of periodic refresh for this banner. Prebid is never given an interval, so
     * nothing else schedules a request.
     */
    internal val refreshController = AudienzzRefreshController { reason, generation ->
        onRefreshDue(reason, generation)
    }

    /** Issues the request the controller asked for, re-checking that it is still wanted. */
    private fun onRefreshDue(reason: RefreshRequestReason, generation: Int) {
        if (generation != refreshController.generation) return
        if (storedCallback == null) return
        fetchDemand(reason)
    }

    private fun canStartAuction(reason: RefreshRequestReason): Boolean {
        // The first two checks are belt-and-braces: APP_BACKGROUND and PAGE_INACTIVE block reasons
        // already cover them below, and the first-load exemption is deliberately narrow enough not
        // to let either through. Mutating these two away leaves the suite green for exactly that
        // reason — the block reasons are what carry the guarantee. They are kept because they are
        // cheap and because a future exemption widened by accident would otherwise go unnoticed
        // here rather than at the one place the decision is made.
        if (refreshController.isDestroyed || !screenActive || !AppForegroundMonitor.isForeground) return false
        if (AudienzzPrebidMobile.hasPendingForegroundRecovery) return false
        // Prebid is initialized asynchronously, and a slot that is already on screen fires its
        // first load immediately — so an above-the-fold banner routinely races it. Prebid does not
        // fail politely when it loses that race: it logs "SDK wasn't initialized. Context is null."
        // and never calls back, so the request stays forever in flight, rearmInitialLoad() refuses
        // to re-arm ("request in flight") and the slot is empty for the rest of the session.
        // Refusing here instead records the pending reason, and initialization resumes it.
        if (!AudienzzPrebidMobile.isOriginalApiReady) {
            Log.d(TAG, "canStartAuction() adUnitId=${adView.adUnitId} — Prebid not initialized yet, deferring $reason")
            return false
        }
        // Scroll-aware loading: never start an auction for a slot outside its prefetch zone. The
        // FAST_SCROLL hold itself is a block reason below, deliberately not exempt for a first load.
        if (scrollAwareActive && isOutOfReach()) {
            Log.d(TAG, "canStartAuction() adUnitId=${adView.adUnitId} — out of the prefetch zone, deferring $reason")
            return false
        }
        // A first load may prefetch before attachment / refresh visibility. Publisher, page and
        // foreground blocks still apply. Later requests must satisfy all eligibility conditions.
        val viewportExempt = reason == RefreshRequestReason.FIRST_LOAD ||
            reason == RefreshRequestReason.RETURN_REFRESH
        return refreshController.blockReasons.none {
            !viewportExempt ||
                (
                    it != RefreshBlockReason.DETACHED &&
                        it != RefreshBlockReason.NOT_VISIBLE &&
                        // Two ways of saying the same thing; splitting them must not quietly
                        // change when a bridge banner takes its first load.
                        it != RefreshBlockReason.HOST_REPORTED_HIDDEN
                    )
        }
    }

    /** Independent SDK fullscreen hold; viewport and publisher pauses keep their owners. */
    internal fun setInterstitialCovered(covered: Boolean) {
        if (covered) {
            refreshController.block(RefreshBlockReason.INTERSTITIAL)
            viewabilityTracker?.refreshVisibility()
        } else {
            refreshController.unblock(RefreshBlockReason.INTERSTITIAL, schedule = false)
            viewabilityTracker?.refreshVisibility()
            resumeEligibleWork()
        }
    }

    /**
     * Prebid finished initializing: take the load that was deferred waiting for it.
     *
     * Goes through the same path as any other deferred resume, so a banner that has since been
     * destroyed, detached or released simply does nothing.
     */
    internal fun onSdkInitialized() {
        resumeEligibleWork()
    }

    private fun resumeEligibleWork() {
        if (refreshController.isDestroyed || !screenActive) return
        val pending = pendingLoadReason
        if (pending != null && pending != RefreshRequestReason.FIRST_LOAD) {
            fetchDemand(pending)
        } else if (lastRefreshTime == 0L) {
            rearmInitialLoad()
        } else {
            refreshController.scheduleNext()
        }
    }

    /** Returns false for a Google result from a page that has already been superseded. */
    private fun completeGoogleLoad(retryableFailure: Boolean): Boolean {
        val load = googleLoad ?: return acceptsGoogleEvents
        cancelGoogleLoadTimeout()
        googleLoad = null
        val current = load.auction == auctionGeneration && screenActive && !refreshController.isDestroyed
        if (current) {
            lastRefreshTime = System.currentTimeMillis()
            refreshController.onRequestCompleted(load.refresh, success = !retryableFailure)
        } else {
            // No replacement may use this GAM view until its previous load has terminated.
            resumeEligibleWork()
        }
        return current
    }

    private fun cancelGoogleLoadTimeout() {
        googleLoadTimeout?.let { refreshHandler.removeCallbacks(it) }
        googleLoadTimeout = null
    }

    private fun watchGoogleLoad(load: GoogleLoad) {
        cancelGoogleLoadTimeout()
        val timeout = Runnable {
            if (googleLoad !== load || refreshController.isDestroyed) return@Runnable
            googleLoad = null
            googleLoadTimeout = null
            Log.w(TAG, "Google banner load timed out after 120s; releasing the wait for ${adView.adUnitId}")
            // A missing callback is not a proven transport failure. Resume the configured cadence,
            // never the fast network-error retry loop. Explicit pending page work may run now.
            if (load.auction == auctionGeneration) {
                lastRefreshTime = System.currentTimeMillis()
                refreshController.onRequestCompleted(load.refresh, success = true)
                restoreFromBlankIfNeeded()
            } else {
                resumeEligibleWork()
            }
            applyPendingHold()
        }
        googleLoadTimeout = timeout
        refreshHandler.postDelayed(timeout, 120_000L)
    }

    private fun fetchDemand(reason: RefreshRequestReason = RefreshRequestReason.PERIODIC_REFRESH): Boolean {
        val callback = storedCallback ?: run {
            Log.w(TAG, "fetchDemand() adUnitId=${adView.adUnitId} — no stored callback, skipping")
            return false
        }
        if (!canStartAuction(reason) || googleLoad != null) {
            if (reason == RefreshRequestReason.FIRST_LOAD || reason == RefreshRequestReason.PAGE_IMPRESSION) {
                pendingLoadReason = reason
            }
            // Reveal only when nothing is owed. A deferral is not a cancellation: an off-screen slot
            // returning to a page is refused here (NOT_VISIBLE) but keeps a pending reason, and its
            // replacement runs the moment it is scrolled into view. Revealing it because the auction
            // could not start *yet* is what put the previous screen's creative back on screen in
            // every slot below the fold — the exact thing blanking on release exists to prevent.
            if (pendingLoadReason == null) restoreFromBlankIfNeeded()
            return false
        }
        if (refreshController.hasRequestInFlight) {
            // A request in flight will reveal on its own completion; revealing now would flash the
            // outgoing creative in the middle of its own replacement.
            return false
        }
        // Usually already blank from releaseForPage(); this covers a page re-reported without an
        // intervening release.
        if (reason == RefreshRequestReason.PAGE_IMPRESSION) blankForReloadIfNeeded()
        pendingLoadReason = null
        // An auction is actually starting, so nothing is owed any more.
        // Every new auction supersedes the previous one.
        auctionGeneration++
        initialRequestGeneration = auctionGeneration
        val refreshGeneration = refreshController.onRequestStarted(reason)
        val request = buildRequest()
        val isAutorefresh = adUnit.autoRefreshTime > 0
        val autorefreshTime = adUnit.autoRefreshTime.toLong()
        val isRefresh = !isFirstDemandFetch
        isFirstDemandFetch = false
        Log.d(TAG, "fetchDemand() adUnitId=${adView.adUnitId} — isRefresh=$isRefresh, autorefresh=${autorefreshTime}ms")

        val requestStartMs = System.currentTimeMillis()
        // A new auction closes the previous one's placementVisible window.
        stopPlacementVisibility()
        // Mint the auction id up front so bidRequest and every later event of this auction share it.
        currentAuctionId = UUID.randomUUID().toString()
        val requestPage = eventLogger?.capturePageContext() ?: AnalyticsPageContext()
        currentAnalyticsPage = requestPage
        requestSlotReload = emittedSlotReload
        if (!headerBiddingEnabled || AudienzzPrebidMobile.prebidUnavailable) {
            // No Prebid, so none of its analytics either: a bidRequest with no response — or a
            // noBid for a slot that never bid — would put an auction that never happened into the
            // header-bidding funnel. The GAM events that follow the load are still reported.
            prebidLineItemWon = false
            prebidWinningBidder = null
            lastWinningBid = null
            lastRenderEconomics = null
            Log.d(TAG, "fetchDemand() adUnitId=${adView.adUnitId} — header bidding off, GAM-only")
            startGoogleLoad(
                request,
                callback,
                auctionGeneration,
                refreshGeneration,
                resultCode = null,
                reason = reason,
            )
            return true
        }
        eventLogger?.bidRequest(
            pageContext = requestPage,
            adViewId = adView.adViewId,
            adUnitId = adView.adUnitId,
            sizes = adView.adSizes?.asIterable()?.sizesJson,
            auctionId = currentAuctionId,
            adType = AdType.BANNER,
            adSubtype = adUnit.adFormats.adSubtype,
            apiType = ApiType.ORIGINAL,
            autorefreshTime = autorefreshTime,
            isAutorefresh = isAutorefresh,
            isRefresh = isRefresh,
            slotReload = emittedSlotReload,
            adUnitCode = adUnit.configId,
            mediaTypes = mediaTypesJson(adUnit.adFormats.adSubtype),
        )
        // C1: Prebid's fetchDemand assigns a NEW BidLoader to AdUnit.bidLoader without retiring the
        // previous one, and a retired loader re-arms its own refresh timer from BOTH its success and
        // its failure handler. stopAutoRefresh() is not enough to stop it: that cancels whatever is
        // in AdUnit.bidLoader *now*, which after a replacement is the NEW loader — so the old one
        // keeps auctioning while repeatedly cancelling its successor. destroy() retires the loader
        // properly (it nulls the listeners and kills the timer task), which is what actually ends
        // the previous auction loop.
        adUnit.destroy()

        // One accepted demand completion pairs with the bidRequest above. Prebid timers are off;
        // duplicate or retired callbacks must not emit another response or hand off to Google.
        val generationAtRequest = auctionGeneration
        var responseDelivered = false
        adUnit.fetchDemand(request) { resultCode ->
            if (responseDelivered) return@fetchDemand
            responseDelivered = true
            // Stale-response guard. Prebid re-arms its refresh timer from both the success and the
            // failure handler, so a response that lands after a page release would restart the loop
            // and load a creative into a slot the user has left. Re-cancel the timer Prebid just
            // armed and drop the response.
            if (generationAtRequest != auctionGeneration || !screenActive || refreshController.isDestroyed) {
                // Drop only. Calling adUnit.stopAutoRefresh() here would cancel whatever loader is
                // current — after a reactivation that is the NEW auction's loader, so the stale
                // callback would repeatedly kill its own replacement. The superseded loader was
                // already retired by adUnit.destroy() when this auction's successor started.
                Log.d(
                    TAG,
                    "fetchDemand() adUnitId=${adView.adUnitId} — response superseded " +
                        "(gen $generationAtRequest vs $auctionGeneration, screenActive=$screenActive), dropping",
                )
                return@fetchDemand
            }
            // New auction → reset render-winner state until the GAM render / app event report back.
            prebidLineItemWon = false
            prebidWinningBidder = null
            lastWinningBid = null

            // Prebid reports SUCCESS even for an empty/error response (e.g. STORED_REQUEST_NOT_FOUND).
            // A real Prebid win always carries hb_bidder, so gate the win on it; otherwise it's a no-bid.
            val winningBidder = request.prebidKeyword(HB_BIDDER_KEY)
            val timeToRespond =
                System.currentTimeMillis() - requestStartMs
            var economics: RenderEconomics? = null
            if (resultCode == AudienzzResultCode.SUCCESS && winningBidder != null) {
                prebidWinningBidder = winningBidder
                val win = adUnit.getWinningBid()
                lastWinningBid = win
                economics = RenderEconomics(
                    bidderCode = winningBidder,
                    winnerBidderCode = winningBidder,
                    winnerType = WINNER_TYPE_RTB,
                    priceBucket = request.prebidKeyword(HB_PB_KEY),
                    hbSize = request.prebidKeyword(HB_SIZE_KEY),
                    hbFormat = request.prebidKeyword(HB_FORMAT_KEY),
                    mediaType = request.prebidKeyword(HB_FORMAT_KEY),
                    size = request.prebidKeyword(HB_SIZE_KEY),
                    cpm = win?.cpm,
                    currency = win?.currency,
                    creativeId = win?.creativeId,
                    // Reuse the SDK-minted auction id (not Prebid's) so the whole funnel counts together.
                    auctionId = currentAuctionId,
                    adId = win?.adId,
                    timeToRespond = timeToRespond,
                    slotReload = emittedSlotReload,
                )
                lastRenderEconomics = economics
            } else {
                lastRenderEconomics = null
            }

            eventLogger?.bidResponse(
                auctionId = currentAuctionId,
                pageContext = requestPage,
                adViewId = adView.adViewId,
                adUnitId = adView.adUnitId,
                sizes = adView.adSizes?.asIterable()?.sizesJson,
                adType = AdType.BANNER,
                adSubtype = adUnit.adFormats.adSubtype,
                apiType = ApiType.ORIGINAL,
                autorefreshTime = autorefreshTime,
                isAutorefresh = isAutorefresh,
                isRefresh = isRefresh,
                resultCode = resultCode?.toString(),
                // Only the initial auction has a measurable request→response delta; Prebid does not
                // expose the start time of an internal refresh.
                timeToRespond = timeToRespond,
                adUnitCode = adUnit.configId,
                economics = economics,
            )
            if (economics != null) {
                eventLogger?.bidWon(
                    pageContext = requestPage,
                    adViewId = adView.adViewId,
                    adUnitId = adView.adUnitId,
                    sizes = adView.adSizes?.asIterable()?.sizesJson,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    autorefreshTime = autorefreshTime,
                    isAutorefresh = isAutorefresh,
                    isRefresh = isRefresh,
                    adUnitCode = adUnit.configId,
                    economics = economics,
                )
            } else {
                eventLogger?.noBid(
                    pageContext = requestPage,
                    adViewId = adView.adViewId,
                    adUnitId = adView.adUnitId,
                    sizes = adView.adSizes?.asIterable()?.sizesJson,
            auctionId = currentAuctionId,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    autorefreshTime = autorefreshTime,
                    isAutorefresh = isAutorefresh,
                    isRefresh = isRefresh,
                    // Prebid returns SUCCESS with empty targeting on a no-bid; report NO_BIDS so the
                    // funnel doesn't show a "successful" no-bid. Real failures keep their result code.
                    resultCode = noBidResultCode(resultCode),
                    slotReload = emittedSlotReload,
                    adUnitCode = adUnit.configId,
                    mediaTypes = mediaTypesJson(adUnit.adFormats.adSubtype),
                )
            }
            startGoogleLoad(request, callback, generationAtRequest, refreshGeneration, resultCode, reason)
        }
        return true
    }

    /**
     * Hand the request to GAM. The one place both paths converge — with Prebid's response, or
     * straight away when header bidding is off — so the load watchdog, listener repair and render
     * attribution cannot differ between them.
     */
    private fun startGoogleLoad(
        request: AdManagerAdRequest,
        callback: (AdManagerAdRequest, AudienzzResultCode?) -> Unit,
        generationAtRequest: Int,
        refreshGeneration: Int,
        resultCode: AudienzzResultCode?,
        reason: RefreshRequestReason,
    ) {
        // The last moment a request can still be abandoned: once GAM is asked, its response is
        // counted whatever happens to the slot.
        if (scrollAwareActive && isOutOfReach()) {
            dropBeforeGoogle(reason)
            return
        }
        slotReloadCount++
        val load = GoogleLoad(generationAtRequest, refreshGeneration)
        googleLoad = load
        googleEventPageGeneration = creativePageGeneration
        renderAuctionId = currentAuctionId
        watchGoogleLoad(load)
        setEventsListenerToAdView()
        // A zero-price own campaign (publisher self-booking) gets au_mediationExcl=1 so GAM can serve it
        // above AdX; every other request has the key cleared. See OwnCampaigns.
        OwnCampaigns.apply(
            request,
            bidder = prebidWinningBidder,
            priceBucket = prebidWinningBidder?.let { request.prebidKeyword(HB_PB_KEY) },
            creativeId = lastWinningBid?.creativeId,
        )
        // Only a real Prebid win can render a Prebid creative; prebidWinningBidder is set for one.
        creativeSizer.beginLoad(prebidWinningBidder?.let { request.prebidKeyword(HB_SIZE_KEY) })
        callback.invoke(request, resultCode)
    }

    private fun setEventsListenerToAdView() {
        // Install or repair observation without wrapping our own listener. Repeated wrapping
        // multiplies publisher callbacks and analytics; listener replacement must still recover.
        if (installedAdListener != null && adView.adListener === installedAdListener && adView.appEventListener === installedAppEventListener) return
        // A publisher can replace either listener after setup. Capture that replacement rather
        // than nesting our previous wrapper; the next load repairs observation after a timeout.
        if (adView.adListener !== installedAdListener) publisherAdListener = adView.adListener
        if (adView.appEventListener !== installedAppEventListener) publisherAppEventListener = adView.appEventListener

        // GAM fires an app event when the Prebid line item wins the ad-server auction; absence of
        // it by impression time means a non-Prebid (Google/ad-server) creative rendered. Chain any
        // listener the publisher already set.
        val actualAppEventListener = publisherAppEventListener
        installedAppEventListener = AppEventListener { name, info ->
            // A kept creative whose page is away still gets its attribution: its impression is
            // recorded too ([keptOnInactivePage]), and must not be reported as an ad-server fill.
            if (!(acceptsGoogleEvents || keptOnInactivePage)) return@AppEventListener
            actualAppEventListener?.onAppEvent(name, info)
            if (name.equals(PREBID_APP_EVENT, ignoreCase = true)) {
                Log.d(TAG, "onAppEvent($name) — Prebid line item won for ${adView.adUnitId}")
                prebidLineItemWon = true
                // The app event can arrive either side of onAdLoaded. When it lands after, correct
                // the displayed snapshot in place — this is the creative on screen, so the
                // attribution belongs to it and not to whatever auction is running by then.
                if (displayedEconomics != null) {
                    displayedPrebidLineItemWon = true
                    if (displayedPrebidBidder == null) displayedPrebidBidder = prebidWinningBidder
                }
                creativeSizer.onPrebidRendered()
            }
        }

        adView.appEventListener = installedAppEventListener
        val actualListener: AdListener? = publisherAdListener
        installedAdListener = object : AdListener() {

            override fun onAdClicked() {
                if (!acceptsGoogleEvents) return
                actualListener?.onAdClicked()
                eventLogger?.adClick(
                    adUnitId = adView.adUnitId,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    adUnitCode = adUnit.configId,
                    economics = renderEconomics(),
                )
            }

            override fun onAdLoaded() {
                if (!completeGoogleLoad(retryableFailure = false)) {
                    // A pending page hold is settled by every completion, current or stale.
                    applyPendingHold()
                    return
                }
                // This is the moment the replacement becomes what the reader sees, so it is the
                // moment its economics become the ones render events describe.
                commitDisplayedCreative()
                showsCreative = true
                creativeLoadedAtElapsed = SystemClock.elapsedRealtime()
                restoreFromBlankIfNeeded()
                startPlacementVisibility()
                // Before the publisher's callback, so a size it reads there is the one shown.
                creativeSizer.onGoogleLoaded()
                actualListener?.onAdLoaded()
                applyPendingHold()
            }

            override fun onAdOpened() {
                if (!acceptsGoogleEvents) return
                actualListener?.onAdOpened()
            }

            override fun onAdClosed() {
                if (!acceptsGoogleEvents) return
                actualListener?.onAdClosed()
            }

            override fun onAdImpression() {
                // A kept creative whose page is away still had its impression recorded by Google;
                // recording it too keeps the two in step (dropping it lost it for good). Its
                // viewability waits for the return.
                if (!(acceptsGoogleEvents || keptOnInactivePage) || displayedImpressionRecorded) return
                val responseId = adView.responseInfo?.responseId
                if (responseId != null && responseId == lastImpressionResponseId) return
                displayedImpressionRecorded = true
                lastImpressionResponseId = responseId
                eventLogger?.adImpression(
                    adUnitId = adView.adUnitId,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    adUnitCode = adUnit.configId,
                    economics = renderEconomics(),
                )
                startViewabilityTracking()
                actualListener?.onAdImpression()
            }

            override fun onAdFailedToLoad(error: LoadAdError) {
                val retryable = error.code == com.google.android.gms.ads.AdRequest.ERROR_CODE_NETWORK_ERROR ||
                    error.code == com.google.android.gms.ads.AdRequest.ERROR_CODE_INTERNAL_ERROR
                if (!completeGoogleLoad(retryableFailure = retryable)) {
                    applyPendingHold()
                    return
                }
                restoreFromBlankIfNeeded()
                // Filled or not: fill rate counts a visible slot that got no ad too.
                startPlacementVisibility()
                actualListener?.onAdFailedToLoad(error)
                applyPendingHold()
            }

            override fun onAdSwipeGestureClicked() {
                if (!acceptsGoogleEvents) return
                actualListener?.onAdSwipeGestureClicked()
            }
        }
        adView.adListener = requireNotNull(installedAdListener)
    }

    /**
     * Starts (or restarts, on a refreshed creative) viewability tracking for the rendered ad.
     * Fires `viewability.start` when the banner first becomes ≥50% visible and
     * `viewability.success` once it stays ≥50% visible for one continuous second.
     */
    private fun startViewabilityTracking() {
        viewabilityTracker?.stop()
        val economics = renderEconomics()
        val tracker = ViewabilityTracker(
            view = adView,
            isEligible = {
                countsExposure && !blankedForReload && !hostReportedHidden &&
                    RefreshBlockReason.INTERSTITIAL !in refreshController.blockReasons
            },
            onStart = {
                eventLogger?.viewabilityStart(
                    adUnitId = adView.adUnitId,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    adUnitCode = adUnit.configId,
                    economics = economics,
                )
            },
            onSuccess = {
                eventLogger?.viewabilitySuccess(
                    adUnitId = adView.adUnitId,
                    adType = AdType.BANNER,
                    adSubtype = adUnit.adFormats.adSubtype,
                    apiType = ApiType.ORIGINAL,
                    adUnitCode = adUnit.configId,
                    economics = economics,
                )
            },
        ).also { viewabilityTracker = it }
        tracker.start()
    }

    /**
     * After an auction ended (filled or not): send `placementVisible` once, the first time at least
     * one pixel of the slot is on screen with the app in the foreground. The next auction, a page
     * release or [destroy] closes the window; a slot that never shows sends nothing. Same
     * eligibility as viewability (not blanked, not reported hidden, not under an interstitial).
     */
    private fun startPlacementVisibility() {
        stopPlacementVisibility()
        val auctionId = renderAuctionId ?: return
        val slotReload = requestSlotReload
        val page = currentAnalyticsPage
        var tracker: ViewabilityTracker? = null
        tracker = ViewabilityTracker(
            view = adView,
            // Any visible pixel: the fraction of a 1px sliver is above the smallest positive float.
            thresholdFraction = Float.MIN_VALUE,
            isEligible = {
                countsExposure && !blankedForReload && !hostReportedHidden &&
                    RefreshBlockReason.INTERSTITIAL !in refreshController.blockReasons
            },
            onStart = {
                tracker?.stop()
                if (placementTracker === tracker) placementTracker = null
                eventLogger?.placementVisible(
                    adUnitId = adView.adUnitId,
                    adUnitCode = adUnit.configId,
                    auctionId = auctionId,
                    slotReload = slotReload,
                    pageContext = page,
                )
            },
            onSuccess = {},
        )
        placementTracker = tracker
        tracker.start()
    }

    private fun stopPlacementVisibility() {
        placementTracker?.stop()
        placementTracker = null
    }

    /**
     * `slot_reload` as the collector defines it: `0` for a slot's first load, `1` for every load
     * after it. Serialized as a string, like the other `attributes` values.
     */
    private val emittedSlotReload: Int get() = if (slotReloadCount > 0) 1 else 0

    /**
     * Promote the pending auction's economics to "what is on screen".
     *
     * Called when Google confirms the creative was received, which is the moment the replacement
     * actually becomes the thing the reader sees. Until then the previous creative keeps its own
     * identity, so a late impression or viewability callback for it is reported under its own
     * auction — and a replacement that never arrives changes nothing at all.
     */
    private fun commitDisplayedCreative() {
        val responseId = adView.responseInfo?.responseId
        // A repeated load callback for the same creative must not cancel its exposure timer.
        if (responseId != null && responseId == displayedResponseId) return
        displayedResponseId = responseId
        viewabilityTracker?.stop()
        viewabilityTracker = null
        displayedImpressionRecorded = false
        val base = lastRenderEconomics ?: RenderEconomics()
        displayedEconomics = base.copy(
            auctionId = base.auctionId ?: currentAuctionId,
            pageContext = currentAnalyticsPage,
            // The reported flag is binary and belongs to the creative, not the slot's current count.
            slotReload = base.slotReload ?: requestSlotReload,
        )
        displayedPrebidBidder = prebidWinningBidder
        displayedPrebidLineItemWon = prebidLineItemWon
    }

    /**
     * Resolves which demand actually rendered in GAM, for `bidder_code` / `winner_bidder_code`:
     * - Prebid line item won (the GAM app event fired) → the Prebid winning bidder (`hb_bidder`)
     * - otherwise → the ad server ([AD_SERVER_BIDDER], i.e. Google/AdX/direct)
     *
     * **Reliability:** the Prebid case depends on the GAM Prebid line item being configured to emit
     * an app event named [PREBID_APP_EVENT]. Without that adops setup, every render is attributed to
     * [AD_SERVER_BIDDER]. `ResponseInfo` is read only for diagnostic logging.
     */
    private fun resolveBidderCode(): String =
        if (displayedPrebidLineItemWon) {
            displayedPrebidBidder ?: PREBID_BIDDER
        } else {
            adView.responseInfo?.loadedAdapterResponseInfo?.adSourceName?.let { adSource ->
                Log.d(TAG, "adImpression — ad server rendered for ${adView.adUnitId}, adSource=$adSource")
            }
            AD_SERVER_BIDDER
        }

    /**
     * Economics reported on render events. The Prebid line item won the GAM auction only if its app
     * event fired; otherwise the ad server rendered — report a direct impression with no Prebid
     * economics (only the ad-server bidder code).
     */
    private fun renderEconomics(): RenderEconomics {
        // Bid economics belong to a render only when the Prebid line item actually won.
        // A direct/Google fill must not inherit the losing bid's amount or IDs.
        // The DISPLAYED creative's snapshot, not the newest auction's. See [displayedEconomics].
        val base = displayedEconomics ?: RenderEconomics()
        val bidder = resolveBidderCode()
        return base.copy(
            bidderCode = bidder,
            // Ad server rendered — the Prebid bid's creative id would make the enricher misclassify a
            // direct-sold impression as RTB. GMA exposes no served-creative ID, so omit it.
            creativeId = if (bidder == AD_SERVER_BIDDER) null else base.creativeId,
            adId = if (bidder == AD_SERVER_BIDDER) null else base.adId,
            cpm = if (bidder == AD_SERVER_BIDDER) null else base.cpm,
            currency = if (bidder == AD_SERVER_BIDDER) null else base.currency,
            // Always carry the SDK-minted auction id, even on a direct fill with no Prebid economics.
            auctionId = base.auctionId ?: renderAuctionId,
        )
    }
}

/** `media_types` as a JSON array string (web-schema parity), derived from the ad subtype. */
internal fun mediaTypesJson(subtype: AdSubtype): String = when (subtype) {
    AdSubtype.VIDEO -> "[\"video\"]"
    AdSubtype.MULTIFORMAT -> "[\"banner\",\"video\"]"
    else -> "[\"banner\"]"
}

/** `winner_type` values (web-clickstream parity), shared across the original-API handlers. */
internal const val WINNER_TYPE_RTB = "RTB"
internal const val WINNER_TYPE_DIRECT = "direct"
