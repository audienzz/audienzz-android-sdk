package org.audienzz.mobile

import android.app.Activity
import android.app.Application
import android.content.Context
import android.view.View
import androidx.annotation.FloatRange
import androidx.annotation.MainThread
import com.google.android.gms.ads.MobileAds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.audienzz.mobile.api.config.AndroidOrtbConfig
import org.audienzz.mobile.api.config.GamConfig
import org.audienzz.mobile.api.config.OrtbConfig
import org.audienzz.mobile.api.config.PublisherConfig
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.parseRemoteAdUnitConfigs
import org.audienzz.mobile.api.data.AudienzzInitializationStatus
import org.audienzz.mobile.api.exceptions.AudienzzAdException
import org.audienzz.mobile.api.rendering.AudienzzPrebidMobileInterstitialControllerInterface
import org.audienzz.mobile.api.rendering.pluginrenderer.AudienzzPluginEventListener
import org.audienzz.mobile.api.rendering.pluginrenderer.AudienzzPrebidMobilePluginRenderer
import org.audienzz.mobile.configuration.AudienzzAdUnitConfiguration
import org.audienzz.mobile.configuration.AudienzzPBSConfig
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.event.eventLogger
import org.audienzz.mobile.rendering.bidding.data.bid.AudienzzBidResponse
import org.audienzz.mobile.rendering.bidding.interfaces.AudienzzInterstitialControllerListener
import org.audienzz.mobile.rendering.bidding.listeners.AudienzzDisplayVideoListener
import org.audienzz.mobile.rendering.bidding.listeners.AudienzzDisplayViewListener
import org.audienzz.mobile.rendering.listeners.AudienzzSdkInitializationListener
import org.audienzz.mobile.util.AudienzzDiagnostics
import org.audienzz.mobile.util.CurrentActivityTracker
import org.audienzz.mobile.util.PpidManager
import org.json.JSONObject
import org.prebid.mobile.PrebidMobile
import org.prebid.mobile.PrebidMobile.LogLevel
import org.prebid.mobile.TargetingParams
import org.prebid.mobile.api.data.InitializationStatus
import org.prebid.mobile.api.rendering.PrebidMobileInterstitialControllerInterface
import org.prebid.mobile.api.rendering.pluginrenderer.PluginEventListener
import org.prebid.mobile.api.rendering.pluginrenderer.PrebidMobilePluginRenderer
import org.prebid.mobile.configuration.AdUnitConfiguration
import org.prebid.mobile.rendering.bidding.data.bid.BidResponse
import org.prebid.mobile.rendering.bidding.interfaces.InterstitialControllerListener
import org.prebid.mobile.rendering.bidding.listeners.DisplayVideoListener
import org.prebid.mobile.rendering.bidding.listeners.DisplayViewListener
import org.prebid.mobile.rendering.listeners.SdkInitializationListener

object AudienzzPrebidMobile {
    val ppidManager: PpidManager?
        get() = MainComponent.ppidManager

    internal var companyId: String = ""

    /** Publisher id used for remote config — reported as analytics `website_id`. */
    internal var publisherId: String? = null

    /** Cached backend smart-refresh-v2 flag from the publisher config (set during init). */
    private var backendSmartRefreshV2: Boolean? = null

    /** Cached backend PPID switch from the publisher config (set during init). */
    private var backendPpidEnabled: Boolean? = null

    /**
     * Whether any PPID may be sent. Backend-controlled; absent → enabled.
     *
     * There is deliberately no public setter. A PPID is always sent unless the backend turns it off
     * for that publisher, and the only thing an app decides is *which* identifier to use, via
     * `PpidManager.setPublisherPpid`.
     */
    internal fun isPpidEnabled(): Boolean = backendPpidEnabled ?: true

    /**
     * Applies the publisher config's PPID switch.
     *
     * Called during remote init, and by the Flutter bridge, which fetches the publisher config in
     * Dart and so has to hand the resolved value down. Not part of the documented app-facing API.
     */
    @JvmStatic
    fun applyBackendPpidConfig(ppidEnabled: Boolean?) {
        backendPpidEnabled = ppidEnabled
    }

    @Volatile
    private var backendMediationExclEnabled: Boolean? = null

    /**
     * Whether `au_mediationExcl=1` may be sent for own campaigns. Backend-controlled
     * (`mediationExclEnabled` in the publisher config); absent → enabled. No app-facing setter.
     */
    internal fun isMediationExclEnabled(): Boolean = backendMediationExclEnabled ?: true

    /**
     * Applies the publisher config's `mediationExclEnabled` switch. Called during remote init, and
     * by the Flutter bridge, which fetches the publisher config in Dart. Not part of the documented
     * app-facing API.
     */
    @JvmStatic
    fun applyBackendMediationExclConfig(enabled: Boolean?) {
        backendMediationExclEnabled = enabled
    }

    /** For bridges that fetch publisher configuration themselves; no app-facing tuning API. */
    @JvmStatic
    fun applyBackendAnalyticsConfig(batchSize: Int?) {
        org.audienzz.mobile.event.AnalyticsBatchSettings.applyBackendConfig(batchSize)
    }

    /**
     * Local override for the screen-aware smart-refresh model (directional viewport gate +
     * screen-navigation pause/reload). Takes precedence over the backend `smartRefreshV2` for the
     * remainder of the session. `null` (default) = defer to the backend value; `false`/`true` =
     * force off/on regardless of the backend.
     */
    @JvmStatic
    var smartRefreshV2Override: Boolean? = null

    /**
     * Resolved smart-refresh-v2 flag: local override wins, else the backend publisher config, else
     * `false` (legacy smart refresh). Reads the backend value cached at init, so it is `false`
     * until remote config loads unless a local override is set.
     */
    /**
     * Adds ad configs that were fetched outside the SDK, for bridges that fetch the publisher's
     * configs themselves (the Flutter plugin does, in Dart) and then use a view that reads them from
     * the SDK, such as [AudienzzAnchoredBannerView]. [json] is the backend's ad config JSON: one
     * object or an array. A config replaces the one with the same id; they are kept in memory only.
     * Call after initializing the SDK.
     *
     * @return how many configs were added (0 when [json] holds none, or the SDK is not initialized)
     */
    @JvmStatic
    fun registerAdConfigs(json: String): Int {
        val manager = MainComponent.remoteConfigManager ?: return 0
        val configs = parseRemoteAdUnitConfigs(json)
        manager.registerAdUnitConfigs(configs)
        return configs.size
    }

    @JvmStatic
    fun isSmartRefreshV2Enabled(): Boolean =
        smartRefreshV2Override ?: backendSmartRefreshV2 ?: false

    /**
     * When true, a screen-change reload (smart refresh v2, on returning to a screen) briefly blanks
     * the current banner — keeping the slot's size — until the fresh ad renders, making the refresh
     * visually obvious. Default false. Only affects screen-change reloads, not periodic refresh.
     */
    @JvmStatic
    var blankOnScreenReload: Boolean = false

    /**
     * Emit one greppable `AUDZ …` line per decision the SDK makes about a slot: which page became
     * current, which page a slot belongs to, when an auction started, and why one did not.
     *
     * Off by default. Turn it on **before** initializing when you need a log you can capture on a
     * device (`adb logcat -s AUDZ`) and hand to someone else. Route it elsewhere with
     * [AudienzzDiagnostics.sink].
     *
     * The iOS, Flutter and React Native SDKs emit the same line format, so one flow can be
     * compared across platforms.
     */
    @JvmStatic
    var diagnosticsEnabled: Boolean
        get() = AudienzzDiagnostics.isEnabled
        set(value) { AudienzzDiagnostics.isEnabled = value }

    private data class PendingPageReport(val screen: Any, val name: String, val timestamp: Long)
    private val pendingPageReports = java.util.ArrayDeque<PendingPageReport>()
    private var drainingPageReports = false

    /** Explicit page reports may precede the dependency graph, but must precede its ads. */
    private fun notifyScreenResumed(screen: Any, screenName: String, timestamp: Long = System.currentTimeMillis()) {
        // A bridge can call off-main. Publish the analytics ID and transition the slots together,
        // so an old-page refresh cannot capture the incoming page before its release is applied.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            foregroundHandler.post { notifyScreenResumed(screen, screenName, timestamp) }
            return
        }
        android.util.Log.d(TAG, "pageImpression: firing → \"$screenName\"")
        AudienzzDiagnostics.log(
            "page", "impression",
            "id" to diagnosticToken(screen),
            "name" to screenName,
        )
        // An explicit report always wins over a pending automatic foreground one, and claims this
        // foreground visit so an activation arriving afterwards doesn't schedule a duplicate.
        reportedInThisForegroundVisit = true
        cancelPendingForegroundRecovery()
        pendingPageReports.addLast(PendingPageReport(screen, screenName, timestamp))
        drainPendingPageReports()
    }

    @MainThread
    internal fun drainPendingPageReports() {
        if (drainingPageReports || pendingPageReports.isEmpty()) return
        val coordinator = org.audienzz.mobile.screen.screenAdCoordinator ?: return
        val logger = eventLogger
        drainingPageReports = true
        try {
            while (pendingPageReports.isNotEmpty()) {
                val (screen, screenName, timestamp) = pendingPageReports.removeFirst()
                logger?.onScreenResumed(screenName, timestamp)
                // Ads are page-scoped unconditionally. This is NOT gated on isSmartRefreshV2Enabled(), which
                // now only selects the viewport gate used for scroll pause/resume: every page impression
                // releases the previous page's banners and recreates the incoming page's, so a banner can
                // never keep auctioning for a screen the user has left.
                coordinator.onScreenResumed(screen, screenName)
                // Emitted only once the transition is complete. An observer is free to report another page
                // — the bridges hand this to app code — and running it mid-transition let that nested
                // report finish first, after which this call's sweep overwrote it with the older page.
                // The ROUTING key, not the display name. A bridge matches its banners against the token the
                // coordinator is now holding, so emitting the name would leave every bridge banner unable to
                // recognise its own page impression whenever the two differ. They are identical for a
                // name-only report, so nothing changes for an app that never supplies an id.
                pageImpressionObserver?.invoke(screen as? String ?: screenName)
            }
        } finally {
            drainingPageReports = false
        }
    }

    internal fun resetPendingPageReportsForTesting() {
        pendingPageReports.clear()
        drainingPageReports = false
    }

    /**
     * Delay before an automatic foreground recovery fires. An app that reports its own page
     * impression on resume cancels the pending one within this window, so the two orderings —
     * `onActivityStarted` (which drives the foreground callback) before `onResume` (where apps
     * typically report) — both end in exactly one ad recovery.
     */
    private const val FOREGROUND_RECOVERY_DELAY_MS = 400L

    /**
     * Whether the app reported a page impression itself during the current foreground visit. Reset
     * when the app backgrounds, so each visit is judged on its own.
     */
    @Volatile
    private var reportedInThisForegroundVisit: Boolean = false

    /**
     * Page lifecycle notification after explicit navigation OR foreground/interstitial ad recovery.
     * The routing key is unchanged during recovery. Despite the legacy name, this is not an
     * analytics event: Flutter/RN use it to remount views and refresh rendering banners.
     * Their local view revision may advance without changing page_impression_id or au_page_seq.
     */
    @JvmStatic
    var pageImpressionObserver: ((String) -> Unit)? = null

    private val foregroundHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingForegroundRecovery: Runnable? = null

    /**
     * True while an automatic foreground recovery is scheduled. A banner whose auction the
     * gate deferred consults this: the recovery recreates every banner on the active page, so it
     * owns the recovery and a deferred retry must stand down rather than auction as well.
     */
    internal val hasPendingForegroundRecovery: Boolean
        get() = pendingForegroundRecovery != null

    internal fun recoverAfterInterstitial(coordinator: org.audienzz.mobile.screen.ScreenAdCoordinator) {
        if (!org.audienzz.mobile.util.AppForegroundMonitor.isForeground) return
        val screen = coordinator.activeScreen ?: return
        val name = coordinator.activeScreenName ?: screen.javaClass.name
        // A dismissal can arrive before or after the foreground task. One owner reloads.
        reportedInThisForegroundVisit = true
        cancelPendingForegroundRecovery()
        coordinator.recoverActivePage()
        pageImpressionObserver?.invoke(screen as? String ?: name)
    }

    private fun cancelPendingForegroundRecovery() {
        pendingForegroundRecovery?.let { foregroundHandler.removeCallbacks(it) }
        pendingForegroundRecovery = null
    }

    /**
     * Refresh the active page after a real background return without starting another analytics
     * page. An explicit navigation report owns recovery if it arrives before this delayed sweep.
     */
    private val foregroundRecoveryListener = object : org.audienzz.mobile.util.AppForegroundMonitor.Listener {
        override fun onEnterBackground() {
            // Backgrounding again inside the scheduling window must drop the pending recovery,
            // or it would fire while backgrounded and recreate the whole active page — auctions that
            // would pass the response guard because they carry the current generation.
            cancelPendingForegroundRecovery()
            // A new foreground visit starts when we come back, and nothing has been reported for it.
            reportedInThisForegroundVisit = false
        }

        override fun onEnterForeground() {
            val coordinator = org.audienzz.mobile.screen.screenAdCoordinator ?: return
            val screen = coordinator.activeScreen ?: run {
                android.util.Log.d(TAG, "foregroundRecovery: — no active screen yet, skipping")
                return
            }
            val name = coordinator.activeScreenName ?: screen.javaClass.name
            // Cancelling covers only "activation first". An app that reports during activity
            // creation reports BEFORE onActivityStarted, so there is nothing pending to cancel and
            // scheduling here would reload the ads again 400ms later.
            //
            // Deliberately not an elapsed-time test. Age and ownership are different questions, and
            // conflating them fails both ways: a slow start makes a report from this visit look old
            // enough to ignore, and a quick background/return makes a report from the PREVIOUS visit
            // look recent enough to suppress this one.
            if (reportedInThisForegroundVisit) {
                android.util.Log.d(TAG, "foregroundRecovery: — app already reported \"$name\" this visit, skipping")
                return
            }
            cancelPendingForegroundRecovery()
            val recoveryEpoch = coordinator.epoch
            val runnable = Runnable {
                pendingForegroundRecovery = null
                if (!org.audienzz.mobile.util.AppForegroundMonitor.isForeground) {
                    android.util.Log.d(TAG, "foregroundRecovery: → no longer foreground, skipping")
                    return@Runnable
                }
                // Recover only this visit. Explicit navigation cancels the pending work and
                // starts its own page; it must never be overwritten by an old foreground task.
                if (coordinator.epoch != recoveryEpoch) return@Runnable
                coordinator.recoverActivePage()
                // Compatibility signal for Flutter/RN remounts, not an analytics page impression.
                pageImpressionObserver?.invoke(screen as? String ?: name)
            }
            pendingForegroundRecovery = runnable
            foregroundHandler.postDelayed(runnable, FOREGROUND_RECOVERY_DELAY_MS)
        }
    }

    /** Schain object for audienzz **/
    internal var schainObject: JSONObject? = null

    /**
     * Legacy Prebid minimum (30 seconds), not applied to SDK-owned banner refresh.
     */
    @JvmStatic
    val AUTO_REFRESH_DELAY_MIN: Int = PrebidMobile.AUTO_REFRESH_DELAY_MIN

    /**
     * Legacy Prebid maximum (120 seconds), not applied to SDK-owned banner refresh.
     */
    @JvmStatic
    val AUTO_REFRESH_DELAY_MAX: Int = PrebidMobile.AUTO_REFRESH_DELAY_MAX

    @JvmStatic
    val SCHEME_HTTPS: String = PrebidMobile.SCHEME_HTTPS

    @JvmStatic
    val SCHEME_HTTP: String = PrebidMobile.SCHEME_HTTP

    /**
     * SDK version
     */
    @JvmStatic
    val SDK_VERSION: String = PrebidMobile.SDK_VERSION

    /**
     * SDK name provided for MRAID_ENV in {@link MraidEnv}
     */
    @JvmStatic
    val SDK_NAME: String = PrebidMobile.SDK_NAME

    /**
     * Currently implemented MRAID version.
     */
    @JvmStatic
    val MRAID_VERSION: String = PrebidMobile.MRAID_VERSION

    /**
     * Currently implemented Native Ads version.
     */
    @JvmStatic
    val NATIVE_VERSION: String = PrebidMobile.NATIVE_VERSION

    /**
     * Open measurement SDK version
     */
    @JvmStatic
    val OMSDK_VERSION: String = PrebidMobile.OMSDK_VERSION

    /**
     * Tested Google SDK version.
     */
    @JvmStatic
    val TESTED_GOOGLE_SDK_VERSION: String = PrebidMobile.TESTED_GOOGLE_SDK_VERSION

    @JvmStatic
    var isUseCacheForReportingWithRenderingApi: Boolean
        get() = PrebidMobile.isUseCacheForReportingWithRenderingApi()
        set(value) {
            PrebidMobile.setUseCacheForReportingWithRenderingApi(value)
        }

    @JvmStatic
    var timeoutMillis: Int
        get() = PrebidMobile.getTimeoutMillis()
        set(value) {
            PrebidMobile.setTimeoutMillis(value)
        }

    @JvmStatic
    var prebidServerAccountId: String
        get() = PrebidMobile.getPrebidServerAccountId()
        set(value) {
            PrebidMobile.setPrebidServerAccountId(value)
        }

    @JvmStatic
    var audienzzHost: AudienzzHost = AudienzzHost.APPNEXUS

    @JvmStatic
    var isShareGeoLocation: Boolean
        get() = PrebidMobile.isShareGeoLocation()
        set(value) {
            PrebidMobile.setShareGeoLocation(value)
        }

    /**
     * List containing objects that hold External User Id parameters for the current application user.
     */
    @JvmStatic
    var externalUserIds: List<AudienzzExternalUserId>
        get() = TargetingParams.getExternalUserIds()
            .map {
                AudienzzExternalUserId(
                    it,
                    it.uniqueIds.map { uniqueId ->
                        AudienzzExternalUserId.AudienzzUniqueId(
                            uniqueId.id,
                            uniqueId.atype,
                        )
                            .apply {
                                uniqueId.setExt(it.ext)
                            }
                    },
                )
            }
        set(value) {
            TargetingParams.setExternalUserIds(value.map { it.prebidExternalUserId })
        }

    /**
     * HashMap containing a list of custom headers to add to requests
     */
    @JvmStatic
    var customerHeaders: Map<String, String>?
        get() = PrebidMobile.getCustomHeaders()
        set(value) {
            PrebidMobile.setCustomHeaders(value?.let { HashMap(it) })
        }

    @JvmStatic
    var storeAuctionResponse: String?
        get() = PrebidMobile.getStoredAuctionResponse()
        set(value) {
            PrebidMobile.setStoredAuctionResponse(value)
        }

    @JvmStatic
    val storedBidResponses: Map<String, String>
        get() = PrebidMobile.getStoredBidResponses()

    @JvmStatic
    var isPbsDebug: Boolean
        get() = PrebidMobile.getPbsDebug()
        set(value) {
            PrebidMobile.setPbsDebug(value)
        }

    /**
     * boolean that states if the ID will be set to the Asset array (in the Native Ad Request)
     */
    @JvmStatic
    var enabledAssignNativeAssetId: Boolean
        get() = PrebidMobile.shouldAssignNativeAssetID()
        set(value) {
            PrebidMobile.assignNativeAssetID(value)
        }

    /**
     * Test seam for [isSdkInitialized]. Robolectric never really initializes Prebid, so without
     * this every banner test would sit behind the not-initialized gate.
     */
    internal var sdkInitializedOverride: Boolean? = null

    // Google is configured independently of Prebid. A failed PBS health check must not
    // strand original-API slots behind a readiness gate for the rest of the session.
    @Volatile internal var prebidUnavailable = false
        private set
    internal val isOriginalApiReady: Boolean
        get() = isSdkInitialized || prebidUnavailable

    internal fun completePrebidInitialization(status: InitializationStatus): AudienzzInitializationStatus {
        prebidUnavailable = status == InitializationStatus.FAILED
        if (prebidUnavailable) {
            org.audienzz.mobile.screen.screenAdCoordinator?.resumeAllAfterSdkInit()
            android.util.Log.w(TAG, "Prebid initialization failed; original API continues with Google demand")
            return AudienzzInitializationStatus.SERVER_STATUS_WARNING.also {
                it.description = "Prebid is unavailable; Google demand remains available. Retry initialization to restore Prebid."
            }
        }
        AudienzzTargetingParams.onPrebidInitialized()
        onPrebidInitialized()
        return AudienzzInitializationStatus.fromPrebidInitializationStatus(status)
    }

    /**
     * Work that needs Prebid and arrived before it was ready. Drained once, on initialization.
     *
     * Banners do not use this — they defer through [canStartAuction] and the pending-load machinery
     * like every other reason they cannot auction yet. It is for the paths that have no such gate.
     */
    private val pendingPrebidWork = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /**
     * Run [action] once Prebid is initialized, or immediately if it already is.
     *
     * Calling Prebid's `fetchDemand` before initialization does not fail politely: Prebid logs
     * "SDK wasn't initialized. Context is null." and never calls back, so the caller waits on a
     * response that will never arrive and its slot stays empty for the rest of the session.
     */
    internal fun whenPrebidInitialized(action: () -> Unit) {
        if (isSdkInitialized) {
            action()
            return
        }
        pendingPrebidWork.add(action)
    }

    /**
     * Prebid is ready: release everything that was waiting on it.
     *
     * Banner handlers are resumed through the coordinator's registry rather than by queueing a
     * closure each, so a banner destroyed while waiting is simply no longer in the registry.
     */
    private fun onPrebidInitialized() {
        val work = pendingPrebidWork.toList()
        pendingPrebidWork.clear()
        work.forEach { it() }
        org.audienzz.mobile.screen.screenAdCoordinator?.resumeAllAfterSdkInit()
    }

    /**
     * Return 'true' if Prebid Rendering SDK is initialized completely
     */
    @JvmStatic
    val isSdkInitialized: Boolean
        get() = sdkInitializedOverride ?: PrebidMobile.isSdkInitialized()

    @JvmStatic
    var logLevel: AudienzzLogLevel
        get() = AudienzzLogLevel.fromPrebidLogLevel(PrebidMobile.getLogLevel())
        set(value) {
            PrebidMobile.setLogLevel(value.prebidLogLevel)
        }

    @JvmStatic
    var customLogger: AudienzzLogUtil.AudienzzPrebidLogger?
        get() = PrebidMobile.getCustomLogger()?.let { AudienzzLogUtil.getAudienzzPrebidLogger(it) }
        set(value) {
            value?.let { AudienzzLogUtil.getPrebidLogger(it) }
                ?.let { PrebidMobile.setCustomLogger(it) }
        }

    /**
     * Sets full valid URL for the /status endpoint of the PBS.
     * Request to /status is sent when you call
     * {@link PrebidMobile#initializeSdk(Context, SdkInitializationListener)}.
     *
     * @see <a href="https://docs.prebid.org/prebid-server/endpoints/pbs-endpoint-status.html">
     * GET /status</a>
     */
    @JvmStatic
    var customStatusEndpoint: String?
        get() = PrebidMobile.getCustomStatusEndpoint()
        set(value) {
            PrebidMobile.setCustomStatusEndpoint(value)
        }

    @JvmStatic
    var isIncludeWinnersFlag: Boolean
        get() = PrebidMobile.getIncludeWinnersFlag()
        set(value) {
            PrebidMobile.setIncludeWinnersFlag(value)
        }

    @JvmStatic
    var isIncludeBidderKeysFlag: Boolean
        get() = PrebidMobile.getIncludeBidderKeysFlag()
        set(value) {
            PrebidMobile.setIncludeBidderKeysFlag(value)
        }

    @JvmStatic
    var pbsConfig: AudienzzPBSConfig?
        get() = PrebidMobile.getPbsConfig()?.let { AudienzzPBSConfig(it) }
        set(value) {
            PrebidMobile.setPbsConfig(value?.prebidPBSConfig)
        }

    /**
     * Priority Policy: PBSConfig > SDKConfig > Default
     * creativeFactoryTimeout in ms
     */
    @JvmStatic
    var createFactoryTimeout: Int
        get() = PrebidMobile.getCreativeFactoryTimeout()
        set(value) {
            PrebidMobile.setCreativeFactoryTimeout(value)
        }

    private const val TAG = "AudienzzPrebidMobile"

    internal val CURRENT_ACTIVITY_TRACKER = CurrentActivityTracker()

    private val PLUGIN_RENDERER_CACHE =
        mutableMapOf<AudienzzPrebidMobilePluginRenderer, PrebidMobilePluginRenderer>()

    private val SCOPE = CoroutineScope(
        Dispatchers.Main + SupervisorJob() + CoroutineExceptionHandler { _, throwable ->
            android.util.Log.e(TAG, "CoroutineScope exception", throwable)
        },
    )

    init {
        prebidServerAccountId = "3927"
        // No hardcoded /status endpoint. A wrong/unreachable status URL blocks Prebid init: the
        // status request runs on a 10s executor timeout (SdkInitializer), and on timeout Prebid
        // calls initializationFailed(), which CLEARS the context — so every fetchDemand then returns
        // INVALID_CONTEXT (empty ads). With null, Prebid derives /status only for appnexus-style
        // hosts (…/openrtb2/auction) and safely SKIPS the check for custom hosts (e.g. nexx360).
        // The remote path overrides this with the backend statusUrl when the publisher config
        // provides one.
        customStatusEndpoint = null
        isShareGeoLocation = true
        enabledAssignNativeAssetId = true
        AudienzzTargetingParams.omidPartnerName = "Google"
        AudienzzTargetingParams.omidPartnerVersion = MobileAds.getVersion().toString()
    }

    private fun getPrebidMobilePluginRendererCached(
        prebidMobilePluginRenderer: AudienzzPrebidMobilePluginRenderer,
    ): PrebidMobilePluginRenderer {
        PLUGIN_RENDERER_CACHE[prebidMobilePluginRenderer]?.let { return it }
        val renderer = getPrebidMobilePluginRenderer(prebidMobilePluginRenderer)
        PLUGIN_RENDERER_CACHE[prebidMobilePluginRenderer] = renderer
        return renderer
    }

    /** Call before initialization for test/staging apps or a direct integration. */
    @JvmStatic
    fun configureAnalytics(publisherId: String?, environment: String): Boolean =
        org.audienzz.mobile.event.AnalyticsContext.configure(publisherId, environment)

    /**
     * Initializes the main SDK classes and makes request to Prebid server to check its status.
     * If you use custom /status endpoint set it with
     * ({@link PrebidMobile#setCustomStatusEndpoint(String)}) before starting initialization.
     * <p>
     * Calls SdkInitializationListener callback with enum initialization status parameter:
     * <p>
     * SUCCEEDED - Prebid SDK is initialized successfully and ready to work.
     * <p>
     * FAILED - Prebid SDK is failed to initialize and is not able to work.
     * <p>
     * SERVER_STATUS_WARNING - Prebid SDK failed to check the PBS status. The SDK is initialized and
     * able to work, though.
     * <p>
     * To get the description of the problem you can call
     * {@link InitializationStatus#getDescription()}
     *
     * @param context  any context (must be not null)
     * @param companyId Company ID provided for the app by Audienzz
     * @param appVolume Global GMA ad audio level. Range: 0.0 (muted) – 1.0 (full device volume).
     *                  Defaults to 0.0 (muted). Can be overridden at any time via [setAppVolume].
     * @param sdkInitializationListener initialization listener (can be null).
     *                 <p>
     */
    @MainThread
    @JvmStatic
    fun initializeSdk(
        context: Context,
        companyId: String,
        prebidServerUrl: String? = null,
        @FloatRange(from = 0.0, to = 1.0) appVolume: Float = 0f,
        sdkInitializationListener: AudienzzSdkInitializationListener?,
    ) {
        this.companyId = companyId
        prebidUnavailable = false
        val listener = SdkInitializationListener { status ->
            val result = completePrebidInitialization(status)
            sdkInitializationListener?.onInitializationComplete(result)
        }
        registerActivityCallbacks(context)
        org.audienzz.mobile.targeting.OwnCampaigns.start(context)
        MainComponent.init(context)
        drainPendingPageReports()
        configureGam(context, GamConfig(appVolume = appVolume))
        PrebidMobile.initializeSdk(context, prebidServerUrl ?: audienzzHost.hostUrl, listener)
    }

    /**
     * Initializes the SDK with remote configuration support.
     * This method fetches ad configurations from the backend API using the provided publisher ID.
     *
     * @param context  any context (must be not null)
     * @param publisherId Publisher ID provided by Audienzz for remote configuration
     * @param sdkInitializationListener initialization listener (can be null)
     */
    @MainThread
    @JvmStatic
    fun initializeRemoteSdk(
        context: Context,
        publisherId: String,
        sdkInitializationListener: AudienzzSdkInitializationListener?,
    ) {
        prebidUnavailable = false
        registerActivityCallbacks(context)
        org.audienzz.mobile.targeting.OwnCampaigns.start(context)
        MainComponent.init(context)

        this.publisherId = publisherId
        org.audienzz.mobile.event.AnalyticsContext.setPublisherId(publisherId)
        drainPendingPageReports()

        MainComponent.remoteConfigManager?.let { manager ->
            val appContext = context.applicationContext
            manager.onPublisherConfigRecovered = null
            manager.initialize(publisherId)

            SCOPE.launch {
                val publisherConfig = withContext(Dispatchers.IO) {
                    manager.getPublisherConfig(publisherId)
                }
                val prebidServerUrl = applyPublisherConfig(publisherConfig)

                val listener = SdkInitializationListener { status ->
                    val result = completePrebidInitialization(status)
                    sdkInitializationListener?.onInitializationComplete(result)
                }

                configureGam(context, publisherConfig?.gamConfig)
                PrebidMobile.initializeSdk(context, prebidServerUrl, listener)

                if (publisherConfig == null) {
                    // First launch without network: the config arrives later; apply it then.
                    // Hooked up only now, so the defaults applied above never land after it.
                    manager.onPublisherConfigRecovered = { config ->
                        withContext(Dispatchers.Main) { applyRecoveredPublisherConfig(appContext, config) }
                    }
                    if (manager.isRecoveringConfig) {
                        watchNetworkForConfigRecovery(appContext, manager)
                    } else {
                        // The recovery finished before the hook was set.
                        withContext(Dispatchers.IO) { manager.getPublisherConfig(publisherId) }
                            ?.let { applyRecoveredPublisherConfig(appContext, it) }
                    }
                }
            }
        }
    }

    /**
     * Applies a publisher config to the SDK and Prebid (seller id, analytics id, smart refresh,
     * PPID, mediation exclusion, Prebid account, status URL and ortb). Returns the Prebid server URL
     * to use: the config's, or the default without one. Used at init and, on a first launch
     * without network, again when the config arrives ([applyRecoveredPublisherConfig]).
     */
    private fun applyPublisherConfig(publisherConfig: PublisherConfig?): String {
        companyId = publisherConfig?.ortbConfig?.schainConfig?.sellerId ?: "1"
        // Analytics reports the config's own `sdkId`; until a config answers (or if an
        // older one has none) it is the id the app initialized with, set above.
        publisherConfig?.sdkId?.let { org.audienzz.mobile.event.AnalyticsContext.setPublisherId(it) }
        backendSmartRefreshV2 = publisherConfig?.smartRefreshV2
        applyBackendPpidConfig(ppidEnabled = publisherConfig?.ppidEnabled)
        applyBackendMediationExclConfig(enabled = publisherConfig?.mediationExclEnabled)

        val baseUrl = publisherConfig?.prebidServerConfig?.url ?: audienzzHost.hostUrl
        val prebidServerUrl = if (isPbsDebug) {
            val sep = if (baseUrl.contains("?")) "&" else "?"
            if (baseUrl.contains("test=1")) baseUrl else "$baseUrl${sep}test=1"
        } else {
            baseUrl
        }
        android.util.Log.d(TAG, "Initializing Prebid with URL: $prebidServerUrl")

        if (publisherConfig != null) {
            PrebidMobile.setPrebidServerAccountId(
                publisherConfig.prebidServerConfig.accountId.toString(),
            )

            // The Prebid init health check (GET /status) must target the configured PBS
            // server, not the hardcoded default. A failed status check aborts init and
            // clears the Prebid context, so every fetchDemand then returns INVALID_CONTEXT
            // (empty ads). Use the backend-provided statusUrl when present; otherwise keep
            // whatever default was set.
            publisherConfig.prebidServerConfig.statusUrl?.let { customStatusEndpoint = it }

            publisherConfig.ortbConfig?.let { configureOrtb(it) }
            publisherConfig.androidConfig?.ortbConfig?.let { configureAndroidOrtb(it) }
        }
        return prebidServerUrl
    }

    /**
     * The publisher config arrived only after init (first launch without network). Init used the
     * default Prebid server and account, so apply the config now. `initializeSdk` always switches
     * Prebid to the new server URL, and runs init again only if the first one failed (offline
     * status check); a finished init keeps its state.
     */
    @MainThread
    private fun applyRecoveredPublisherConfig(context: Context, publisherConfig: PublisherConfig) {
        stopNetworkWatch(context)
        android.util.Log.i(TAG, "Publisher config arrived after init — applying it")
        val prebidServerUrl = applyPublisherConfig(publisherConfig)
        // Through initialize's callback: GMA refuses the volume before it is initialized.
        configureGam(context, publisherConfig.gamConfig)
        PrebidMobile.initializeSdk(context, prebidServerUrl) { status -> completePrebidInitialization(status) }
    }

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /** Tells [manager] when the network is back, so the config recovery does not wait for its timer. */
    private fun watchNetworkForConfigRecovery(context: Context, manager: org.audienzz.mobile.manager.RemoteConfigManager) {
        if (networkCallback != null || !manager.isRecoveringConfig) return
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = manager.onNetworkAvailable()
        }
        runCatching { connectivity.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { android.util.Log.w(TAG, "Could not watch the network for config recovery", it) }
        // The recovery may have finished while registering: do not leave the callback behind.
        if (!manager.isRecoveringConfig) stopNetworkWatch(context)
    }

    private fun stopNetworkWatch(context: Context) {
        val callback = networkCallback ?: return
        networkCallback = null
        runCatching {
            context.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
        }
    }

    /**
     * Fetches a remote ad unit configuration by its ID.
     * The SDK must have been initialized via [initializeRemoteSdk] first.
     *
     * @param configId the ad unit config ID as defined in the Audienzz dashboard (e.g. "46", "47")
     * @param callback called on the main thread with the config, or null if not found / not initialized
     */
    @JvmStatic
    fun getAdUnitConfig(configId: String, callback: (RemoteAdUnitConfig?) -> Unit) {
        SCOPE.launch {
            val config = withContext(Dispatchers.IO) {
                MainComponent.remoteConfigManager?.getAdUnitConfig(configId)
            }
            callback(config)
        }
    }

    private fun configureOrtb(ortb: OrtbConfig) {
        AudienzzTargetingParams.publisherName = ortb.publisherName
        ortb.domain?.let { AudienzzTargetingParams.domain = it }
        ortb.schainConfig?.let { schain ->
            setSchainObject(
                """
                    { "source": 
                        { "schain": {
                            "ver": "1.0",
                            "complete": 1,
                            "nodes": [
                                {
                                    "asi": "${schain.advertisingSystemDomain.orEmpty()}",
                                    "sid": "${schain.sellerId.orEmpty()}",
                                    "hp": 1
                                }
                            ]
                            }
                        } 
                    }
                """.trimMargin(),
            )
        }
    }

    private fun configureAndroidOrtb(androidOrtb: AndroidOrtbConfig) {
        AudienzzTargetingParams.bundleName = androidOrtb.bundleName
        androidOrtb.storeUrl?.let { AudienzzTargetingParams.storeUrl = it }
    }

    /**
     * Initializes GMA and applies the app volume from [gamConfig].
     * If [gamConfig] is null or its [GamConfig.appVolume] is absent, defaults to 0.0 (muted).
     * The volume is clamped to the valid GMA range [0.0, 1.0].
     */
    private fun configureGam(context: Context, gamConfig: GamConfig?) {
        val volume = (gamConfig?.appVolume ?: 0f).coerceIn(0f, 1f)
        MobileAds.initialize(context) {
            MobileAds.setAppVolume(volume)
            MobileAds.setAppMuted(volume == 0f)
            android.util.Log.d(TAG, "GMA app volume set to $volume, muted=${volume == 0f}")
        }
    }

    /**
     * Subscribes the automatic foreground recovery to the lifecycle monitor. Separated from
     * [registerActivityCallbacks] so a unit test can exercise the foreground decision without
     * standing up an Application.
     */
    @androidx.annotation.VisibleForTesting
    internal fun observeForegroundRecovery() {
        org.audienzz.mobile.util.AppForegroundMonitor.addListener(foregroundRecoveryListener)
    }

    private fun registerActivityCallbacks(context: Context) {
        val app = context.applicationContext as? Application ?: return
        app.registerActivityLifecycleCallbacks(CURRENT_ACTIVITY_TRACKER)
        app.registerActivityLifecycleCallbacks(org.audienzz.mobile.util.AppForegroundMonitor)
        observeForegroundRecovery()
    }

    /**
     * Report every navigation destination, including ad-free screens, by an explicit [name]
     * (e.g. a route name from Jetpack Compose / Flutter / React Native). Each explicit report
     * creates a fresh analytics page visit; already-prefetched ads retain their request's page.
     * Do not call solely for app resume or SDK interstitial dismissal: native recovers those ads
     * without changing page identity.
     */
    @JvmStatic
    fun pageImpression(name: String) {
        android.util.Log.d(TAG, "pageImpression: name=\"$name\"")
        notifyScreenResumed(name, name)
    }

    /**
     * Report an actual navigation destination before creating its ads — pass its Activity,
     * Fragment, Dialog, or DialogFragment. The screen name is derived from the object's type unless
     * [name] is provided. Include ad-free destinations; a lifecycle onResume alone is not navigation.
     */
    @JvmStatic
    @JvmOverloads
    fun pageImpression(screen: Any, name: String? = null) {
        val screenName = name ?: deriveScreenName(screen)
        android.util.Log.d(
            TAG,
            "pageImpression: screen=${screen.javaClass.name} → \"$screenName\" (${if (name == null) "derived" else "override"})",
        )
        notifyScreenResumed(screen, screenName)
    }

    /**
     * How a screen token is named in an `AUDZ` line.
     *
     * A route key is its own string; an Activity or Fragment has none, so its object identity
     * stands in. The point is only that two visits to the same screen, and two instances of the
     * same class, are distinguishable when reading a captured log back.
     */
    private fun diagnosticToken(screen: Any): String =
        if (screen is String) screen
        else "${screen.javaClass.simpleName}#${System.identityHashCode(screen) % 100000}"

    /** Derive a stable screen name from a screen entity (Activity/Fragment/Dialog/Context/other). */
    private fun deriveScreenName(screen: Any): String = when (screen) {
        is Activity -> screen.componentName.className
        is androidx.fragment.app.Fragment -> screen.javaClass.name
        is android.app.Dialog -> screen.javaClass.name
        is android.content.Context -> (screen as? Activity)?.componentName?.className ?: screen.javaClass.name
        else -> screen.javaClass.name
    }

    @JvmStatic
    fun addStoredBidResponse(bidder: String, responseId: String) {
        PrebidMobile.addStoredBidResponse(bidder, responseId)
    }

    @JvmStatic
    fun clearStoredBidResponses() {
        PrebidMobile.clearStoredBidResponses()
    }

    /**
     * Check Google Mobile Ads compatibility for original API.
     * Show logs if version is not compatible.
     *
     * @param googleAdsVersion - MobileAds.getVersion().toString()
     */
    @JvmStatic
    fun checkGoogleMobileAdsCompatibility(googleAdsVersion: String) {
        PrebidMobile.checkGoogleMobileAdsCompatibility(googleAdsVersion)
    }

    /**
     * Sets the global app volume for Google Mobile Ads ad audio.
     *
     * Can be called at any time after SDK initialization to update the volume mid-session.
     * The value set here takes precedence over the backend [GamConfig.appVolume] for the
     * remainder of the session.
     *
     * @param volume Audio level in range [0.0, 1.0]. 0.0 = muted, 1.0 = full device volume.
     *               Values outside the range are clamped automatically.
     */
    @JvmStatic
    fun setAppVolume(@FloatRange(from = 0.0, to = 1.0) volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        if (clamped != volume) {
            android.util.Log.w(TAG, "setAppVolume: $volume is out of [0.0, 1.0], clamped to $clamped")
        }
        MobileAds.setAppVolume(clamped)
        MobileAds.setAppMuted(clamped == 0f)
        android.util.Log.d(TAG, "GMA app volume updated to $clamped, muted=${clamped == 0f}")
    }

    /**
     * Priority Policy: PBSConfig > SDKConfig > Default
     * @return creativeFactoryTimeoutPreRender in ms
     */
    @JvmStatic
    fun registerPluginRenderer(prebidMobilePluginRenderer: AudienzzPrebidMobilePluginRenderer) {
        PrebidMobile.registerPluginRenderer(
            getPrebidMobilePluginRendererCached(prebidMobilePluginRenderer),
        )
    }

    @JvmStatic
    fun unregisterPluginRenderer(prebidMobilePluginRenderer: AudienzzPrebidMobilePluginRenderer) {
        PrebidMobile.unregisterPluginRenderer(
            getPrebidMobilePluginRenderer(prebidMobilePluginRenderer),
        )
        PLUGIN_RENDERER_CACHE.remove(prebidMobilePluginRenderer)
    }

    @JvmStatic
    fun containsPluginRenderer(
        prebidMobilePluginRenderer: AudienzzPrebidMobilePluginRenderer,
    ): Boolean = PrebidMobile.containsPluginRenderer(
        getPrebidMobilePluginRenderer(prebidMobilePluginRenderer),
    )

    /**
     * Set publisher schain object to use with ad requests
     *
     * @param schain
     */
    @JvmStatic
    fun setSchainObject(schain: String) {
        // H6: store the schain as its own source and rebuild the canonical global ORTB. Routing it
        // through setGlobalOrtbConfig would have stored the schain AS the publisher's ORTB and let
        // a later targeting change wipe it (and vice-versa).
        schainObject = JSONObject(schain)
        AudienzzTargetingParams.rebuildGlobalOrtb()
    }

    private fun getPrebidMobilePluginRenderer(
        prebidMobilePluginRenderer: AudienzzPrebidMobilePluginRenderer,
    ) = object : PrebidMobilePluginRenderer {
        override fun getName(): String = prebidMobilePluginRenderer.getName()

        override fun getVersion(): String = prebidMobilePluginRenderer.getVersion()

        override fun getData(): JSONObject? = prebidMobilePluginRenderer.getData()

        override fun registerEventListener(
            pluginEventListener: PluginEventListener?,
            listenerKey: String?,
        ) {
            prebidMobilePluginRenderer.registerEventListener(
                object : AudienzzPluginEventListener {
                    override fun getPluginRendererName(): String? =
                        pluginEventListener?.pluginRendererName
                },
                listenerKey,
            )
        }

        override fun unregisterEventListener(listenerKey: String?) {
            prebidMobilePluginRenderer.unregisterEventListener(listenerKey)
        }

        override fun createBannerAdView(
            context: Context,
            displayViewListener: DisplayViewListener,
            displayVideoListener: DisplayVideoListener?,
            adUnitConfiguration: AdUnitConfiguration,
            bidResponse: BidResponse,
        ): View = prebidMobilePluginRenderer.createBannerAdView(
            context = context,
            displayViewListener = getDisplayViewListener(displayViewListener),
            displayVideoListener = displayVideoListener?.let { getDisplayVideoListener(it) },
            adUnitConfiguration = AudienzzAdUnitConfiguration(adUnitConfiguration),
            bidResponse = AudienzzBidResponse(bidResponse),
        )

        override fun createInterstitialController(
            context: Context,
            interstitialControllerListener: InterstitialControllerListener,
            adUnitConfiguration: AdUnitConfiguration,
            bidResponse: BidResponse,
        ): PrebidMobileInterstitialControllerInterface =
            getPrebidMobileInterstitialControllerInterface(
                prebidMobilePluginRenderer.createInterstitialController(
                    context,
                    getInterstitialControllerListener(interstitialControllerListener),
                    AudienzzAdUnitConfiguration(adUnitConfiguration),
                    AudienzzBidResponse(bidResponse),
                ),
            )

        override fun isSupportRenderingFor(adUnitConfiguration: AdUnitConfiguration?): Boolean =
            prebidMobilePluginRenderer.isSupportRenderingFor(
                adUnitConfiguration?.let { AudienzzAdUnitConfiguration(it) },
            )
    }

    private fun getPrebidMobileInterstitialControllerInterface(
        controllerInterface: AudienzzPrebidMobileInterstitialControllerInterface,
    ) = object : PrebidMobileInterstitialControllerInterface {
        override fun loadAd(adUnitConfiguration: AdUnitConfiguration?, bidResponse: BidResponse?) {
            controllerInterface.loadAd(
                adUnitConfiguration?.let { AudienzzAdUnitConfiguration(it) },
                bidResponse?.let { AudienzzBidResponse(it) },
            )
        }

        override fun show() {
            controllerInterface.show()
        }

        override fun destroy() {
            controllerInterface.destroy()
        }
    }

    private fun getInterstitialControllerListener(
        interstitialControllerListener: InterstitialControllerListener,
    ) = object : AudienzzInterstitialControllerListener {
        override fun onInterstitialReadyForDisplay() {
            interstitialControllerListener.onInterstitialReadyForDisplay()
        }

        override fun onInterstitialClicked() {
            interstitialControllerListener.onInterstitialClicked()
        }

        override fun onInterstitialFailedToLoad(exception: AudienzzAdException?) {
            interstitialControllerListener.onInterstitialFailedToLoad(exception?.prebidAdException)
        }

        override fun onInterstitialDisplayed() {
            interstitialControllerListener.onInterstitialDisplayed()
        }

        override fun onInterstitialClosed() {
            interstitialControllerListener.onInterstitialClosed()
        }
    }

    private fun getDisplayViewListener(displayViewListener: DisplayViewListener) =
        object : AudienzzDisplayViewListener {
            override fun onAdLoaded() {
                displayViewListener.onAdLoaded()
            }

            override fun onAdDisplayed() {
                displayViewListener.onAdDisplayed()
            }

            override fun onAdFailed(exception: AudienzzAdException?) {
                displayViewListener.onAdFailed(exception?.prebidAdException)
            }

            override fun onAdClicked() {
                displayViewListener.onAdClicked()
            }

            override fun onAdClosed() {
                displayViewListener.onAdClosed()
            }
        }

    private fun getDisplayVideoListener(displayVideoListener: DisplayVideoListener) =
        object : AudienzzDisplayVideoListener {
            override fun onVideoCompleted() {
                displayVideoListener.onVideoCompleted()
            }

            override fun onVideoPaused() {
                displayVideoListener.onVideoPaused()
            }

            override fun onVideoResumed() {
                displayVideoListener.onVideoResumed()
            }

            override fun onVideoUnMuted() {
                displayVideoListener.onVideoUnMuted()
            }

            override fun onVideoMuted() {
                displayVideoListener.onVideoMuted()
            }
        }

    enum class AudienzzLogLevel(internal val prebidLogLevel: LogLevel) {
        NONE(LogLevel.NONE),
        DEBUG(LogLevel.DEBUG),
        WARN(LogLevel.WARN),
        ERROR(LogLevel.ERROR), ;

        val value: Int = prebidLogLevel.value

        companion object {

            internal fun fromPrebidLogLevel(logLevel: LogLevel) =
                AudienzzLogLevel.entries.find { it.prebidLogLevel == logLevel } ?: NONE
        }
    }
}
