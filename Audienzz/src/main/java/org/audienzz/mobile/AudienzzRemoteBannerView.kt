package org.audienzz.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.widget.FrameLayout
import com.google.ads.mediation.admob.AdMobAdapter
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.audienzz.mobile.addentum.AudienzzAdViewUtils
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.refresh.ScrollMotionPolicy
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.audienzz.mobile.slot.SlotDistanceZones
import org.audienzz.mobile.targeting.SlotTargeting
import org.audienzz.mobile.util.AudienzzDiagnostics
import org.audienzz.mobile.util.addDistanceListener
import org.audienzz.mobile.util.pxToDp
import java.util.UUID

@SuppressLint("ViewConstructor")
@Suppress("TooManyFunctions")
class AudienzzRemoteBannerView @JvmOverloads constructor(
    context: Context,
    private val adConfigId: String,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val scope = CoroutineScope(
        Dispatchers.Main + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            Log.e(TAG, "CoroutineScope exception", throwable)
        },
    )

    /** Stable logical placement, shared with replacement handlers. */
    var requestContext = org.audienzz.mobile.targeting.AudienzzAdRequestContext()

    /** This slot's key-values: the ad config's `targeting`, overlaid by the publisher's calls. */
    private val slotTargeting = SlotTargeting()

    private var adUnit: AudienzzBannerAdUnit? = null
    private var adView: AdManagerAdView? = null
    private var adViewHandler: AudienzzAdViewHandler? = null
    private var externalAdListener: AdListener? = null
    private var pendingScreenKey: Any? = null

    /**
     * Publisher state requested before the ad handler existed.
     *
     * Remote config is fetched asynchronously, so a host can legitimately stop or cover this banner
     * while [adViewHandler] is still null. Forwarding through a nullable handler silently dropped
     * those calls, and the handler that arrived afterwards held neither — so a banner the publisher
     * had stopped went on refreshing, and a reported cover was never applied.
     */
    private var pendingPublisherStop = false
    private var pendingHostCover = false

    /**
     * Set by [AudienzzGalleryAds] before [loadAd]: load eagerly whatever the ad config's `lazyLoad`
     * says (a gallery slot is requested ahead of its page, while nothing is on screen for a viewport
     * trigger to watch), and keep the ad across page transitions unless the ad config sets
     * `config.refreshOnBack`.
     */
    internal var galleryMode = false

    // Delivery settings. Lazy loading and the prefetch margin are backend-driven only: the ad
    // config's `lazyLoad` and `prefetchDistanceDp`, else the SDK defaults. There is deliberately no
    // publisher override, so one placement behaves the same in every app and on every platform.

    /** Resolved lazy-load setting: the ad config, then [DEFAULT_LAZY_LOAD]. */
    internal fun resolveLazyLoad(config: RemoteAdUnitConfig): Boolean =
        config.config.lazyLoad ?: DEFAULT_LAZY_LOAD

    /**
     * Resolved prefetch margin in dp: the ad config's `prefetchDistanceDp`, else 0 — no prefetch,
     * the slot loads when it enters the viewport. (Before slot clearing, null meant a hidden 200 dp;
     * the backend migrates such configs to an explicit 200.)
     */
    internal fun resolvePrefetchMarginDp(config: RemoteAdUnitConfig): Int =
        config.config.prefetchDistanceDp ?: DEFAULT_PREFETCH_DISTANCE_DP

    /** Resolved scroll-aware loading: the ad config, then [DEFAULT_SCROLL_AWARE_LOADING]. Backend only. */
    internal fun resolveScrollAwareLoading(config: RemoteAdUnitConfig): Boolean =
        config.config.scrollAwareLoading ?: DEFAULT_SCROLL_AWARE_LOADING

    /** Resolved minimum dwell (ms): the ad config's `scrollMinDwellMs` if positive, then 1000. */
    internal fun resolveScrollMinDwellMillis(config: RemoteAdUnitConfig): Long =
        config.config.scrollMinDwellMs?.takeIf { it > 0 }?.toLong()
            ?: ScrollMotionPolicy.DEFAULT_MIN_DWELL_MILLIS

    /**
     * Distance-driven slot behaviour from the ad config, or null when none applies (the default):
     * - `clearDistanceDp`: farther than this from the visible area, the slot's ad is destroyed
     *   (its OMID session ends) and the slot keeps its size; coming back within the prefetch
     *   distance runs a new auction in the same slot. Needs lazy loading (with eager loading the
     *   rebuilt slot would re-auction at once) and must exceed both the prefetch and the return
     *   distance; otherwise it is ignored.
     * - `refreshOnReturnMinSeconds` / `refreshOnReturnDistanceDp`: a slot that still shows its ad
     *   refreshes when it comes back within the return distance (default: the prefetch distance)
     *   and the ad is at least that old.
     * Gallery slots are excluded: they follow their gallery's pages, not the scroll position.
     */
    internal fun resolveSlotDistanceSettings(config: RemoteAdUnitConfig): SlotDistanceSettings? {
        if (galleryMode) return null
        val prefetchDp = resolvePrefetchMarginDp(config)
        val returnMinSeconds = config.config.refreshOnReturnMinSeconds
        val returnDistanceDp = returnMinSeconds?.let { config.config.refreshOnReturnDistanceDp ?: prefetchDp }
        val requestedClearDp = config.config.clearDistanceDp
        val clearDp = requestedClearDp?.takeIf {
            resolveLazyLoad(config) && it > prefetchDp && (returnDistanceDp == null || it > returnDistanceDp)
        }
        if (requestedClearDp != null && clearDp == null) {
            Log.w(
                TAG,
                "clearDistanceDp=$requestedClearDp ignored for id=$adConfigId: needs lazyLoad and a value " +
                    "above prefetchDistanceDp=$prefetchDp and refreshOnReturnDistanceDp=$returnDistanceDp",
            )
            AudienzzDiagnostics.log(
                "slot", "config-invalid",
                "slot" to adConfigId,
                "clearDistanceDp" to requestedClearDp,
                "prefetchDistanceDp" to prefetchDp,
                "returnDistanceDp" to returnDistanceDp,
            )
        }
        if (clearDp == null && returnMinSeconds == null) return null
        return SlotDistanceSettings(clearDp, returnMinSeconds, returnDistanceDp)
    }

    internal data class SlotDistanceSettings(
        val clearDistanceDp: Int?,
        val refreshOnReturnMinSeconds: Int?,
        val refreshOnReturnDistanceDp: Int?,
    )

    /** The ad config the current slot was built from, kept to rebuild it after a clear. */
    private var currentConfig: RemoteAdUnitConfig? = null
    private var slotDistanceSettings: SlotDistanceSettings? = null
    private var slotZones: SlotDistanceZones? = null
    private var removeDistanceListener: (() -> Unit)? = null
    private var resetPending = false

    /**
     * Height kept for a cleared slot until its replacement creative arrives, so clearing (and the
     * unloaded replacement ad view, which measures to its largest requested size) never moves the
     * content around it. Ignored when the parent fixes this view's height (React Native).
     */
    private var clearedPlaceholderHeightPx: Int? = null

    /**
     * Associate this banner with a screen the SDK can't infer from the view tree — a Jetpack Compose
     * destination, or a custom navigation model. Pass the same token you report to
     * `AudienzzPrebidMobile.pageImpression(token)` (typically the route key `String`); on that
     * screen's `pageImpression` this banner reloads, and it pauses on every other. Call it before or
     * after `loadAd()` — the handler is created asynchronously, so the key is applied when ready.
     * Not needed for Activity/Fragment/ViewPager2 hosts (those are resolved automatically).
     */
    fun setScreen(screenKey: Any) {
        pendingScreenKey = screenKey
        adViewHandler?.hostScreenOverride = screenKey
    }

    init {
        layoutParams = LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        )
    }

    fun loadAd() {
        // Reserve before remote config resolves, so network completion cannot reorder slots.
        val active = org.audienzz.mobile.screen.screenAdCoordinator?.activeScreen
        if (pendingScreenKey == null || active == null || pendingScreenKey == active) requestContext.register()
        loadBannerInternal()
    }

    fun destroy() {
        // H1: route through the handler so Prebid's ad unit is actually destroyed (its BidLoader
        // torn down), not merely paused. Fall back to stopping/destroying the unit directly if the
        // handler was never created (config load failed before createAdFromConfig).
        val handler = adViewHandler
        if (handler != null) {
            handler.destroy()
        } else {
            adUnit?.stopAutoRefresh()
            adUnit?.destroy()
        }
        adViewHandler = null
        pendingScreenKey = null
        adUnit = null
        adView?.destroy()
        adView = null
        removeAllViews()
        stopSlotDistanceMonitor()
        currentConfig = null
        scope.cancel()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val placeholder = clearedPlaceholderHeightPx
        if (placeholder != null && MeasureSpec.getMode(heightMeasureSpec) != MeasureSpec.EXACTLY) {
            val available = MeasureSpec.getSize(heightMeasureSpec)
            val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
                minOf(placeholder, available)
            } else {
                placeholder
            }
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            return
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    /**
     * Visibility resume, for a host that tracks it itself. Clears only the visibility reason, so a
     * publisher pause or a released page survives; the refresh controller decides whether the
     * banner has earned its eligible interval or should wait out the remainder.
     */
    fun onResume() {
        adViewHandler?.resumeSmartRefresh()
    }

    /**
     * Applies whatever the host asked for while the handler was still being built.
     *
     * The stop goes on FIRST, before [AudienzzAdViewHandler.load] can request: installing it after
     * the load call would let an eager banner issue one request the publisher had already stopped.
     */
    private fun applyPendingPublisherState(handler: AudienzzAdViewHandler) {
        if (pendingPublisherStop) {
            handler.stopAutoRefresh()
        }
        if (pendingHostCover) {
            handler.pauseForHostCover()
        }
    }

    /** Visibility pause: the banner is off screen, so a refresh into it would go unseen. */
    fun onPause() {
        adViewHandler?.pauseSmartRefresh()
    }

    /**
     * A cover the SDK cannot infer, reported by a host that tracks it itself.
     *
     * Its own hold, independent of [onPause]/[onResume]: a scroll must not clear a cover, and
     * clearing a cover must not clear an offscreen hold.
     */
    fun setHostCover(covered: Boolean) {
        pendingHostCover = covered
        if (covered) {
            adViewHandler?.pauseForHostCover()
        } else {
            adViewHandler?.resumeFromHostCover()
        }
    }

    /**
     * Publisher pause. Durable and independent of [onPause]: nothing else clears it — not a scroll
     * back into view, not a page impression, not a return to the foreground. Only
     * [resumeAutoRefresh] does.
     */
    fun stopAutoRefresh() {
        pendingPublisherStop = true
        adViewHandler?.stopAutoRefresh()
    }

    /**
     * Clears the publisher pause. Refresh actually resumes only once nothing else is holding it.
     */
    fun resumeAutoRefresh() {
        pendingPublisherStop = false
        adViewHandler?.resumeAutoRefresh()
    }

    /**
     * Force a fresh auction now on the underlying banner, ignoring the remaining eligible refresh interval.
     * Forwards to [AudienzzAdViewHandler.reloadAd] — used by the RN/Flutter bridges to reload on
     * screen change, and for a manual reload. No-op until the underlying banner has been built.
     */
    fun reloadAd() {
        adViewHandler?.reloadAd()
    }

    fun setAdListener(listener: AdListener) {
        externalAdListener = listener
    }

    /**
     * Called on the main thread when the banner is resized after Google delivered it: to the Prebid
     * creative's size, when GAM served a Prebid bid through a creative of another size (ad config
     * `config.resizeToPrebidCreative`, on by default). May come just before [AdListener.onAdLoaded]
     * or up to about a second after it. [getAdSize] returns the same size from then on. For hosts
     * that size this view themselves (React Native, Flutter); a banner this view has since replaced
     * never reports.
     */
    var onAdSizeChanged: ((AdSize) -> Unit)? = null

    /**
     * Google collapsible banner placement (`"bottom"` / `"top"`), or null for a normal banner. Only
     * Google demand can expand; a Prebid or direct creative serves as a plain banner. Set before
     * [loadAd]; [AudienzzAnchoredBannerView] sets it. The backend has no field for it of its own.
     */
    var collapsiblePlacement: String? = null

    /**
     * The delivered size. [AdSize.FLUID] when a fluid ad served (ad config `gamConfig.includeFluid`):
     * its width/height are negative sentinels, so read this view's measured size instead.
     */
    fun getAdSize(): AdSize? = adView?.adSize

    private fun loadBannerInternal() {
        scope.launch {
            try {
                val config = withContext(Dispatchers.IO) {
                    MainComponent.remoteConfigManager
                        ?.getAdUnitConfig(configId = adConfigId)
                }

                if (config == null) {
                    Log.e(TAG, "Remote config not found for id=$adConfigId")
                    return@launch
                }

                createAdFromConfig(config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load remote banner configuration", e)
            }
        }
    }

    private fun createAdFromConfig(config: RemoteAdUnitConfig) = createAdFromConfig(config, continuesSlot = false)

    /** [continuesSlot]: a rebuild after a clear, in the same slot (see [scheduleSlotReset]). */
    @Suppress("SpreadOperator")
    private fun createAdFromConfig(config: RemoteAdUnitConfig, continuesSlot: Boolean) {
        // M11: a second loadAd()/createAdFromConfig would otherwise orphan the previous ad unit and
        // ad view with their refresh loop still armed (a zombie loop loading a detached view, feeding
        // C1). Tear the predecessor down before building the replacement.
        adViewHandler?.destroy()
        adViewHandler = null
        adUnit = null
        adView?.destroy()
        adView = null
        removeAllViews()

        val gamConfig = config.gamConfig
        val prebidConfig = config.prebidConfig

        val sortedGamSizes = gamConfig.adSizes
            .sortedByDescending { it.width * it.height }
            .map { AdSize(it.width, it.height) }

        val sortedPrebidSizes = prebidConfig.adSizes
            .sortedByDescending { it.width * it.height }

        val prebidPrimarySize = sortedPrebidSizes.firstOrNull()

        // GAM sizes are required: without them nothing can render. Prebid sizes are not — a slot
        // with none is simply not in header bidding, and serves GAM-only. This used to refuse to
        // load at all, while iOS sent Prebid a 0x0 request that could never fill; both now serve
        // GAM without asking Prebid.
        if (sortedGamSizes.isEmpty()) {
            Log.e(TAG, "No GAM sizes in remote config for id=$adConfigId")
            return
        }
        val headerBidding = prebidPrimarySize != null
        if (!headerBidding) {
            Log.i(TAG, "No Prebid sizes in remote config for id=$adConfigId — serving GAM-only")
        }

        // Fluid is a GAM-only addition: Prebid keeps bidding on its fixed sizes. At least one fixed
        // GAM size is still required (checked above): it gives the slot a measurable placeholder
        // for the lazy-load gate, which a fluid-only request (height 0 until it renders) lacks.
        val includeFluid = gamConfig.includeFluid

        val adaptiveConfig = gamConfig.adaptiveBannerConfig
        val isAdaptiveEnabled = adaptiveConfig?.enabled == true

        val primaryGamSize: AdSize = if (isAdaptiveEnabled) {
            // Backend dimensions are logical dp, like adSizes/maxHeight. Convert only measured
            // Android pixels. The production backend sends CUSTOM/FULL_WIDTH, not camelCase.
            val availableWidthDp = resources.pxToDp(width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels)
            val widthDp = if (adaptiveConfig?.widthStrategy.equals("custom", ignoreCase = true)) {
                adaptiveConfig?.customWidth?.takeIf { it > 0 } ?: availableWidthDp
            } else {
                availableWidthDp
            }

            if (adaptiveConfig.type.equals("anchored", ignoreCase = true)) {
                // Large anchored, as on iOS: 50-150 dp, at most 20% of the screen height. It
                // replaces the standard anchored size, which left the two platforms at
                // different heights for the same ad config.
                AdSize.getLargeAnchoredAdaptiveBannerAdSize(context, widthDp)
            } else if (adaptiveConfig.maxHeight != null) {
                AdSize.getInlineAdaptiveBannerAdSize(
                    widthDp,
                    adaptiveConfig.maxHeight,
                )
            } else if (adaptiveConfig.type.equals("inline", ignoreCase = true)) {
                AdSize.getCurrentOrientationInlineAdaptiveBannerAdSize(context, widthDp)
            } else {
                AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(
                    context,
                    widthDp,
                )
            }
        } else {
            sortedGamSizes.first()
        }

        val adViewLocal = AdManagerAdView(context).apply {
            adUnitId = gamConfig.adUnitPath

            val finalSizes = buildList {
                add(primaryGamSize)
                if (isAdaptiveEnabled) {
                    if (adaptiveConfig?.isIncludeReservationSizes == true) {
                        addAll(sortedGamSizes)
                    }
                } else {
                    addAll(sortedGamSizes.drop(1))
                }
                if (includeFluid) add(AdSize.FLUID)
            }

            setAdSizes(finalSizes[0], *finalSizes.drop(1).toTypedArray())
            // Inline request descriptors have zero height until Google responds. Preserve a
            // measurable first-load placeholder for the lazy gate, including a zero margin.
            if (primaryGamSize.height == 0) {
                minimumHeight = sortedGamSizes.first().getHeightInPixels(context)
            }
            adListener = createAdListener()
        }

        adView = adViewLocal
        // Center the GAM view within this full-width (MATCH_PARENT) host. Without a gravity the
        // child defaults to TOP|START, so a creative narrower than the host (a 300-wide banner on a
        // wide/tablet screen, or a smaller multisize fill) renders left-aligned. This centers the
        // CREATIVE inside the host; the `layoutParams` set in `init` centers the host inside the
        // publisher's container — two different problems, both needed. Same fix as the RN bridge
        // and AURemoteConfigBannerView. (From origin/main, 4a304c9.)
        // A fluid ad takes its width from the view, so with fluid requested the GAM view spans the
        // host (WRAP_CONTENT would measure it to nothing). Fixed-size creatives stay centered:
        // Google's ad view centers its own child.
        addView(
            adViewLocal,
            LayoutParams(
                if (includeFluid) LayoutParams.MATCH_PARENT else LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL,
            ),
        )

        val parameters = AudienzzBannerParameters().apply {
            api = listOf(
                AudienzzSignals.Api.MRAID_1,
                AudienzzSignals.Api.MRAID_2,
                AudienzzSignals.Api.MRAID_3,
                AudienzzSignals.Api.OMID_1,
            )
        }

        // With header bidding off the ad unit still carries the refresh interval and formats the
        // handler reads, but no request is ever made through it, so its size is never sent.
        val adUnitLocal = AudienzzBannerAdUnit(
            prebidConfig.placementId,
            prebidPrimarySize?.width ?: sortedGamSizes.first().width,
            prebidPrimarySize?.height ?: sortedGamSizes.first().height,
        ).apply {
            bannerParameters = parameters

            // A missing/null refreshTimeSeconds means no periodic refresh, the same as an explicit 0.
            setAutoRefreshInterval(config.config.refreshTimeSeconds ?: 0)
        }

        slotTargeting.setRemote(config.targeting)
        adUnitLocal.slotTargeting = slotTargeting
        adUnit = adUnitLocal

        val handler = AudienzzAdViewHandler(
            adView = adViewLocal,
            adUnit = adUnitLocal,
            requestContext = requestContext,
        )
        adViewHandler = handler
        currentConfig = config
        if (continuesSlot) handler.markContinuesSlot()
        handler.headerBiddingEnabled = headerBidding
        handler.resizeToPrebidCreative = config.config.resizeToPrebidCreative ?: true
        handler.creativeSizer.onResized = { size ->
            if (adViewHandler === handler) onAdSizeChanged?.invoke(size)
        }
        pendingScreenKey?.let { handler.hostScreenOverride = it }
        handler.keepsAdAcrossPages = galleryMode && !config.config.refreshOnBack
        // Before load(): a stop requested while config was resolving must be in place before the
        // handler can issue its first request.
        applyPendingPublisherState(handler)
        handler.scrollAwareLoading = resolveScrollAwareLoading(config)
        handler.scrollMinDwellMillis = resolveScrollMinDwellMillis(config)
        handler.load(
            withLazyLoading = !galleryMode && resolveLazyLoad(config),
            prefetchMarginDp = resolvePrefetchMarginDp(config),
            gamRequestBuilder = gamRequestBuilder(),
        ) { request, resultCode ->
            Log.d(TAG, "Ad request prepared, resultCode=${resultCode ?: "unknown"}")
            adViewLocal.loadAd(request)
        }
        handler.enableSmartRefresh()
        if (!continuesSlot) startSlotDistanceMonitor(config)
    }

    // ── Distance-driven slot behaviour (ad config clearDistanceDp / refreshOnReturn*) ──────────

    /**
     * Watches this view's distance to the visible area. This view, not the ad view, is measured:
     * it survives a clear, while the ad view is replaced.
     */
    private fun startSlotDistanceMonitor(config: RemoteAdUnitConfig) {
        stopSlotDistanceMonitor()
        val settings = resolveSlotDistanceSettings(config) ?: return
        val density = resources.displayMetrics.density
        fun px(dp: Int?) = dp?.let { (it * density).toInt() }
        slotDistanceSettings = settings
        val zones = SlotDistanceZones(
            returnDistancePx = px(settings.refreshOnReturnDistanceDp),
            clearDistancePx = px(settings.clearDistanceDp),
        )
        slotZones = zones
        Log.d(TAG, "slot distance monitor on for id=$adConfigId: $settings")
        removeDistanceListener = addDistanceListener { distance ->
            zones.onDistance(distance).forEach { onSlotDistanceEdge(it, distance) }
        }
    }

    private fun stopSlotDistanceMonitor() {
        removeDistanceListener?.invoke()
        removeDistanceListener = null
        slotZones = null
        slotDistanceSettings = null
        resetPending = false
    }

    private fun onSlotDistanceEdge(edge: SlotDistanceZones.Edge, distancePx: Int?) {
        val settings = slotDistanceSettings ?: return
        when (edge) {
            SlotDistanceZones.Edge.EXCEEDED_CLEAR -> {
                val handler = adViewHandler
                if (handler == null || !handler.canClearForDistance) {
                    // Nothing to clear yet (or the page owns the slot now): look again next frame.
                    slotZones?.rearmClear()
                    return
                }
                scheduleSlotReset(distancePx)
            }
            SlotDistanceZones.Edge.RETURNED -> {
                val minSeconds = settings.refreshOnReturnMinSeconds ?: return
                adViewHandler?.refreshOnReturn(
                    minAgeMillis = minSeconds * 1000L,
                    // Return distance 0 means "back in view": wait for a short, refresh-eligible
                    // dwell so a slot only scrolled past does not spend a request.
                    visibleDwellMillis = if (settings.refreshOnReturnDistanceDp == 0) RETURN_VISIBLE_DWELL_MS else 0L,
                )
            }
            SlotDistanceZones.Edge.LEFT_RETURN -> adViewHandler?.cancelReturnRefresh()
        }
    }

    /** Posted, not run inline: the edge arrives from a pre-draw pass, mid-traversal. */
    private fun scheduleSlotReset(distancePx: Int?) {
        if (resetPending) return
        resetPending = true
        post {
            if (!resetPending) return@post
            resetPending = false
            val config = currentConfig ?: return@post
            val handler = adViewHandler ?: return@post
            if (!handler.canClearForDistance) {
                slotZones?.rearmClear()
                return@post
            }
            val density = resources.displayMetrics.density
            Log.d(TAG, "clearing slot id=$adConfigId at ${distancePx}px from the visible area")
            AudienzzDiagnostics.log(
                "slot", "clear",
                "slot" to adConfigId,
                "distanceDp" to distancePx?.let { (it / density).toInt() },
                "ageMs" to handler.creativeAgeMillis(),
            )
            height.takeIf { it > 0 }?.let { clearedPlaceholderHeightPx = it }
            slotZones?.reset()
            createAdFromConfig(config, continuesSlot = true)
        }
    }

    /**
     * The request builder the handler keeps for this banner's auctions. With [collapsiblePlacement]
     * it carries Google's collapsible extras, with one `collapsible_request_id` per built banner
     * (not per refresh): Google expands a collapsible banner only for the first request carrying a
     * given id, so the SDK's refreshes stay collapsed.
     */
    private fun gamRequestBuilder(): AdManagerAdRequest.Builder {
        val builder = AdManagerAdRequest.Builder()
        val placement = collapsiblePlacement ?: return builder
        val extras = Bundle().apply {
            putString("collapsible", placement)
            putString("collapsible_request_id", UUID.randomUUID().toString())
        }
        return builder.addNetworkExtrasBundle(AdMobAdapter::class.java, extras)
    }

    private fun createAdListener() = object : AdListener() {

        override fun onAdLoaded() {
            super.onAdLoaded()
            Log.d(TAG, "onAdLoaded")
            adView?.minimumHeight = 0
            if (clearedPlaceholderHeightPx != null) {
                clearedPlaceholderHeightPx = null
                requestLayout()
            }
            slotZones?.onCreativeLoaded()
            adView?.let { AudienzzAdViewUtils.hideScrollBar(it) }
            externalAdListener?.onAdLoaded()
        }

        override fun onAdFailedToLoad(error: LoadAdError) {
            super.onAdFailedToLoad(error)
            Log.e(TAG, "onAdFailedToLoad: $error")
            externalAdListener?.onAdFailedToLoad(error)
        }

        override fun onAdClicked() {
            super.onAdClicked()
            Log.d(TAG, "onAdClicked")
            externalAdListener?.onAdClicked()
        }

        override fun onAdOpened() {
            super.onAdOpened()
            Log.d(TAG, "onAdOpened")
            externalAdListener?.onAdOpened()
        }

        override fun onAdClosed() {
            super.onAdClosed()
            Log.d(TAG, "onAdClosed")
            externalAdListener?.onAdClosed()
        }

        override fun onAdImpression() {
            super.onAdImpression()
            Log.d(TAG, "onAdImpression")
            externalAdListener?.onAdImpression()
        }
    }

    /**
     * Adds a key-value sent on every auction of this slot only: to Google Ad Manager as custom
     * targeting and to Prebid inside `app.content.keywords`. Adds to the ad config's `targeting`:
     * a key both set sends the values of both. See [AudienzzAdUnit.addSlotTargeting]. May be called before the ad
     * config arrives; it applies from the next auction.
     */
    fun addSlotTargeting(key: String, value: String) = slotTargeting.set(key, listOf(value))

    /** Multi-value form of [addSlotTargeting]. */
    fun addSlotTargeting(key: String, values: Set<String>) = slotTargeting.set(key, values)

    /**
     * Replaces every key the publisher set with [targeting]; an empty map clears them. Keys from
     * the ad config's `targeting` stay. For declarative callers such as the React Native and
     * Flutter bridges.
     */
    fun setSlotTargeting(targeting: Map<String, Collection<String>>) =
        slotTargeting.replace(targeting)

    /** Replaces the values of [key] set on this ad; the ad config's values of [key] stay. */
    fun updateSlotTargeting(key: String, values: Set<String>) = slotTargeting.update(key, values)

    /** Removes the values of [key] set on this ad. The ad config's values of [key] stay. */
    fun removeSlotTargeting(key: String) = slotTargeting.remove(key)

    /** Removes every value set on this ad. The ad config's `targeting` stays. */
    fun clearSlotTargeting() = slotTargeting.clear()

    /** The key-values this slot's next auction sends: the ad config's and this ad's together. */
    fun getSlotTargeting(): Map<String, Set<String>> = slotTargeting.effective()

    companion object {
        private const val TAG = "AudienzzRemoteConfigBannerView"
        private const val DEFAULT_PREFETCH_DISTANCE_DP = 0

        /** Return distance 0: how long the slot must stay in view before it refreshes. */
        internal const val RETURN_VISIBLE_DWELL_MS = 1_000L

        /**
         * Remote-config banners defer their auction until the slot approaches the viewport unless
         * the ad config asks otherwise.
         *
         * This was briefly flipped to eager. That made every mounted placement auction on [loadAd]
         * regardless of position, so a publisher opening an article bought fills for below-fold
         * slots the reader might never approach — responses that can never become impressions,
         * which is the delivery pattern we are trying to reduce, not create. Eager remains
         * available per placement (`lazyLoad: false` on the ad config) for slots that are always
         * on screen.
         */
        internal const val DEFAULT_LAZY_LOAD = true

        /** Off until enabled per ad config, so it can be compared against today's loading first. */
        internal const val DEFAULT_SCROLL_AWARE_LOADING = false
    }
}
