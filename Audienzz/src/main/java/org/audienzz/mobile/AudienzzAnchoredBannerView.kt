package org.audienzz.mobile

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.transition.TransitionManager
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.annotation.ColorInt
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteAnchorConfig
import org.audienzz.mobile.di.MainComponent
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import kotlin.math.abs
import kotlin.math.max

/**
 * A remote-config banner docked to the bottom (or top) edge of a screen: an "anchor ad". Google's
 * SDK only picks the anchored size (ad config `adaptiveBannerConfig.type = ANCHORED`); placing the
 * view is up to the app, so this wrapper does it for the publisher.
 *
 * [attach] adds it to a host `FrameLayout` (by default the activity's content view) and grows the
 * bottom (top) margin of the app's content by the banner height, so the content is not covered;
 * [detach] gives the space back. The bar follows the system bars and display cutout, so in an
 * edge-to-edge app it sits above the navigation bar with its background running down behind it,
 * and the ad stays inside the horizontal safe area in landscape. Inside an app with its own bottom
 * navigation, attach it to a host above that navigation instead of the content view.
 *
 * A small tab OUTSIDE the ad area (above a bottom anchor) collapses / expands the banner for every
 * demand source ([ControlStyle.COLLAPSE]; refresh paused while collapsed) or closes it for the rest
 * of the app session ([ControlStyle.CLOSE]). Google's own collapse chevron only exists for
 * collapsible Google creatives, so with [collapsible] on, a COLLAPSE tab is not shown.
 * [collapsibleMaxPerSession] / [collapsibleMinIntervalSeconds] cap how often the expanded overlay
 * may open; a capped load is a normal anchor (with the COLLAPSE tab, if set).
 *
 * Nothing shows before the first ad arrives: the slot is reserved but transparent (no bar, no tab,
 * no margin, touches pass through), and the bar, tab and margin come in on fill. With no fill
 * nothing ever appears; the empty slot keeps its place so a later refresh can still fill it. The ad
 * itself is never hidden, so the viewport gate and impressions work as for any banner. Banners are
 * page-scoped: report the screen's `pageImpression` first, and attach the anchor per screen.
 *
 * Inline mode ([attachInline]): the anchor goes into a container the app places, e.g. above its
 * own bottom navigation, and takes space in the layout instead of docking to the host's edge
 * and moving the content. Its height is 0 until the first ad and wraps the ad (plus the tab)
 * after that.
 *
 * ```kotlin
 * val anchor = AudienzzAnchoredBannerView(this, "611")   // ad config with type ANCHORED
 * anchor.attach(this)                                     // e.g. in onCreate, after pageImpression
 * // anchor.detach()                                      // in onDestroy
 * ```
 *
 * Optional show conditions ([showAfterScrollDp], [showAfterSeconds]) and [closeDuration] need no
 * publisher code either.
 *
 * The backend `anchorConfig` block does not exist yet; until it does, everything is set on the
 * view. Content descriptions are English only.
 */
@SuppressLint("ViewConstructor")
class AudienzzAnchoredBannerView(
    context: Context,
    val adConfigId: String,
) : LinearLayout(context) {

    enum class Position { BOTTOM, TOP }

    /**
     * User control on the anchor. Set before [attach].
     * - NONE: no control, the banner stays.
     * - COLLAPSE: chevron tab, collapses/expands (refresh pauses while collapsed). Not shown when
     *   [collapsible] is on, since Google's chevron would sit next to ours.
     * - CLOSE: × tab, removes the banner and keeps it away for this ad config for as long as
     *   [closeDuration] says (by default the rest of the app session; attaching again does nothing).
     */
    enum class ControlStyle { NONE, COLLAPSE, CLOSE }

    /**
     * How long a close (× tab) lasts.
     * - SESSION: until the app restarts (default).
     * - PAGE: until the anchor is attached again (next screen).
     * - TIMED: [closeDurationSeconds], survives app restarts.
     */
    enum class CloseDuration { SESSION, PAGE, TIMED }

    /** One color for light and one for dark mode. */
    data class AnchorColor(@ColorInt val light: Int, @ColorInt val dark: Int = light) {
        companion object {
            /**
             * From backend hex values (`#F2F2F7`, alpha as `#RRGGBBAA`). A missing dark value reuses
             * light; null when neither parses.
             */
            @JvmStatic
            fun fromHex(light: String?, dark: String?): AnchorColor? {
                val l = parseHex(light) ?: return parseHex(dark)?.let { AnchorColor(it) }
                return AnchorColor(l, parseHex(dark) ?: l)
            }
        }
    }

    /**
     * Colors of the bar, hairline and tab. null = backend `anchorConfig.colors`, else the SDK
     * default. Light/dark follows the host context's night mode (so an app forcing light mode via
     * `AppCompatDelegate` keeps a light anchor). Call [applyAppearance] after changing them on an
     * attached anchor.
     */
    class Appearance {
        var background: AnchorColor? = null
        var hairline: AnchorColor? = null
        var tab: AnchorColor? = null
        var icon: AnchorColor? = null
    }

    var appearance = Appearance()
    private var remoteAppearance = Appearance()

    var position: Position = Position.BOTTOM
        set(value) {
            field = value
            positionSetByApp = true
        }
    private var positionSetByApp = false

    /**
     * Ask Google for a collapsible banner (opens expanded over the content, then collapses to the
     * anchored size). Only Google demand can expand; others serve as a normal anchor.
     */
    var collapsible: Boolean = false
        set(value) {
            field = value
            collapsibleSetByApp = true
        }
    private var collapsibleSetByApp = false

    /**
     * Frequency cap for the expanded state of [collapsible]: at most this many expanded Google
     * collapsible ads per ad config and app session. Once reached, the anchor asks for a normal
     * (non-collapsible) anchored banner. 0 = no cap.
     */
    var collapsibleMaxPerSession: Int = 0
        set(value) {
            field = value
            maxPerSessionSetByApp = true
        }
    private var maxPerSessionSetByApp = false

    /**
     * Minimum time between two expanded collapsible ads of this ad config, in seconds. Until it has
     * passed, the anchor asks for a normal anchored banner. 0 = no minimum.
     */
    var collapsibleMinIntervalSeconds: Int = 0
        set(value) {
            field = value
            minIntervalSetByApp = true
        }
    private var minIntervalSetByApp = false

    /**
     * true while the current load asks Google for a collapsible banner ([collapsible] on and the
     * frequency cap allows it).
     */
    var requestsCollapsible = false
        private set

    /**
     * The current load asked for a collapsible banner and no collapsible ad has filled it yet; the
     * first one that does counts against the cap.
     */
    private var collapsibleExpansionPending = false

    var controlStyle: ControlStyle = ControlStyle.COLLAPSE
        set(value) {
            field = value
            controlSetByApp = true
        }
    private var controlSetByApp = false

    var isCollapsed = false
        private set

    /**
     * true while no ad has filled this attach yet (before the first ad, or after a first no-fill):
     * bar, tab and margin hidden; inline, the height is 0.
     */
    var isEmpty = true
        private set

    /** true when attached with [attachInline]. */
    var isInline = false
        private set

    /** true while a close by the user still applies (see [closeDuration]). */
    val isClosedForSession: Boolean
        get() {
            if (adConfigId in closedAdConfigIds) return true
            val until = prefs()?.getLong(CLOSED_UNTIL_KEY_PREFIX + adConfigId, 0L) ?: 0L
            return until > System.currentTimeMillis()
        }

    /** See [CloseDuration]. Backend `anchorConfig.closeDuration` unless set here. */
    var closeDuration: CloseDuration = CloseDuration.SESSION
        set(value) {
            field = value
            closeDurationSetByApp = true
        }
    private var closeDurationSetByApp = false

    /** Seconds for [CloseDuration.TIMED]. */
    var closeDurationSeconds: Long = 0

    /**
     * Show only after the user scrolled this many dp (0 = no scroll condition). The scroll view is
     * found in the host's hierarchy (or set [triggerScrollView]); without one the condition is
     * skipped. Set before [attach].
     */
    var showAfterScrollDp: Float = 0f
        set(value) {
            field = value
            scrollTriggerSetByApp = true
        }
    private var scrollTriggerSetByApp = false

    /** Show only after this many seconds (0 = no delay). With both set, the first one wins. */
    var showAfterSeconds: Double = 0.0
        set(value) {
            field = value
            delayTriggerSetByApp = true
        }
    private var delayTriggerSetByApp = false

    private var triggerScrollViewRef: WeakReference<View>? = null

    /**
     * Scroll container watched for [showAfterScrollDp]; null = the largest vertically scrollable
     * view in the host. Held weakly.
     */
    var triggerScrollView: View?
        get() = triggerScrollViewRef?.get()
        set(value) {
            triggerScrollViewRef = value?.let { WeakReference(it) }
        }

    /** true while the anchor waits for its show condition. */
    var isWaitingForTrigger = false
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingDelay: Runnable? = null
    private var scrollListener: ViewTreeObserver.OnScrollChangedListener? = null
    private var scrollObserver: ViewTreeObserver? = null

    /** Google callbacks of the banner, after the anchor has handled them. */
    var adListener: AdListener? = null

    /** The banner was resized to a Prebid creative ([AudienzzRemoteBannerView.onAdSizeChanged]). */
    var onAdSizeChanged: ((AdSize) -> Unit)? = null

    /** Called after the user collapsed (true) or expanded (false) the anchor. */
    var onCollapseChanged: ((Boolean) -> Unit)? = null

    /** Called after the user closed the anchor ([ControlStyle.CLOSE]). */
    var onClose: (() -> Unit)? = null

    /**
     * The space the anchor takes from the content, in px, whenever it changes (0 when detached,
     * empty or closed). For hosts that make room themselves (Compose) instead of passing `content`.
     * Inline ([attachInline]) it is the anchor's own height in the container.
     */
    var onInsetChanged: ((Int) -> Unit)? = null

    /** The banner of the current attach, e.g. to pause refresh. null while not attached. */
    var banner: AudienzzRemoteBannerView? = null
        private set

    private var screenKey: Any? = null

    /** Same as [AudienzzRemoteBannerView.setScreen]; kept across attaches. */
    fun setScreen(screenKey: Any) {
        this.screenKey = screenKey
        banner?.setScreen(screenKey)
    }

    private var slotTargeting: Map<String, Collection<String>> = emptyMap()

    /**
     * Same as [AudienzzRemoteBannerView.setSlotTargeting]: per-slot key-values for GAM and Prebid,
     * next to the ad config's own `targeting`. Kept across attaches and handed to every banner the
     * anchor loads; on a banner already showing it applies from the next auction.
     */
    fun setSlotTargeting(targeting: Map<String, Collection<String>>) {
        slotTargeting = targeting.toMap()
        banner?.setSlotTargeting(slotTargeting)
    }

    // Test seams.
    internal var configProvider: suspend (String) -> RemoteAdUnitConfig? = { id ->
        val manager = MainComponent.remoteConfigManager
        manager?.getAdUnitConfig(id)
            // First launch without network: wait for the SDK's retry; detach() cancels the wait.
            ?: if (manager?.isRecoveringConfig == true) manager.awaitAdUnitConfig(id) else null
    }
    internal var bannerFactory: (Context, String) -> AudienzzRemoteBannerView =
        { ctx, id -> AudienzzRemoteBannerView(ctx, id) }
    internal var configDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate
    internal var isCollapsibleFill: (AudienzzRemoteBannerView) -> Boolean = { it.isCollapsible }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density + 0.5f).toInt()
    private val tabHeightPx = dp(TAB_HEIGHT_DP)

    private val tabRow = FrameLayout(context)
    private val tabTarget = FrameLayout(context)
    private val tabPill = TabPill(context)
    private val hairline = View(context)
    private val bar = FrameLayout(context)
    private val adContainer = FrameLayout(context)

    private var host: ViewGroup? = null
    private var contentViews: List<View> = emptyList()
    private var scope: CoroutineScope? = null
    private var started = false
    private var hasFill = false
    private var appliedInset = 0
    private var loadedWidth = 0
    private var hostLayoutListener: OnLayoutChangeListener? = null

    private val bannerListener = object : AdListener() {
        override fun onAdLoaded() {
            hasFill = true
            adContainer.minimumHeight = 0
            setEmpty(false, animated = true)
            // Google expands a collapsible ad once per request id: count the first collapsible fill.
            val b = banner
            if (collapsibleExpansionPending && b != null && isCollapsibleFill(b)) {
                collapsibleExpansionPending = false
                CollapsibleCap.record(adConfigId)
            }
            adListener?.onAdLoaded()
        }

        override fun onAdFailedToLoad(error: LoadAdError) {
            // A failed refresh keeps showing the previous creative; only a slot that never filled is
            // empty.
            if (!hasFill) {
                adContainer.minimumHeight = 0
                setEmpty(true)
            }
            adListener?.onAdFailedToLoad(error)
        }

        override fun onAdImpression() { adListener?.onAdImpression() }
        override fun onAdClicked() { adListener?.onAdClicked() }
        override fun onAdOpened() { adListener?.onAdOpened() }
        override fun onAdClosed() { adListener?.onAdClosed() }
    }

    internal val listenerForTesting: AdListener get() = bannerListener
    internal val tabForTesting: View get() = tabTarget
    internal val barForTesting: View get() = bar

    init {
        orientation = VERTICAL
        appContext = context.applicationContext ?: context
        clipChildren = false
        clipToPadding = false

        tabPill.layoutParams = FrameLayout.LayoutParams(dp(TAB_WIDTH_DP), tabHeightPx)
        tabTarget.addView(tabPill)
        tabTarget.isClickable = true
        tabTarget.isFocusable = true
        // Added once: a listener per attach would make one tap toggle several times.
        tabTarget.setOnClickListener { onTabTapped() }
        tabRow.addView(tabTarget)

        adContainer.layoutParams = FrameLayout.LayoutParams(
            LayoutParams.MATCH_PARENT,
            LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        )
        bar.addView(adContainer)
        adContainer.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val width = r - l
            if (started && loadedWidth > 0 && width > 0 && width != loadedWidth) {
                // Rotation / multi-window: the anchored size depends on the width.
                loadedWidth = width
                post { reloadForCurrentWidth() }
            }
        }
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateInset() }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            post { updateSystemOverlap() }
            insets
        }
    }

    /** Adds the anchor to the activity's content view and loads the ad. */
    fun attach(activity: Activity) {
        val root = activity.findViewById<FrameLayout>(android.R.id.content)
        attach(root, null)
    }

    /**
     * Adds the anchor to [host] at its bottom (top) edge and loads the ad once the ad config is
     * known (and the show condition, if any, is met); nothing shows before that. [content] is the view whose margin makes room for the
     * anchor; null takes the host's other children (the activity's layout when the host is the
     * content view). Use [onInsetChanged] to make room yourself.
     */
    @JvmOverloads
    fun attach(host: FrameLayout, content: View? = null) {
        begin(host, inline = false) {
            content?.let { listOf(it) }
                ?: (0 until host.childCount).map { host.getChildAt(it) }.filter { it !== this }
        }
    }

    /**
     * Inline mode: adds the anchor to [container] (full width, wrap content) and loads the ad once
     * the ad config is known (and the show condition, if any, is met). Place the container where
     * the anchor belongs, e.g. above a custom bottom navigation; the anchor takes its height there
     * (0 until the first ad) instead of moving other views, and [onInsetChanged] reports it.
     */
    fun attachInline(container: ViewGroup) {
        begin(container, inline = true) { emptyList() }
    }

    private fun begin(host: ViewGroup, inline: Boolean, content: () -> List<View>) {
        detach()
        if (isClosedForSession) return
        this.host = host
        isInline = inline
        contentViews = content()
        isCollapsed = false
        hasFill = false
        isEmpty = true
        val attachScope = CoroutineScope(configDispatcher + SupervisorJob())
        scope = attachScope
        attachScope.launch {
            val config = runCatching { configProvider(adConfigId) }.getOrNull()
            if (config == null) {
                Log.w(TAG, "No ad config for id=$adConfigId — anchor not shown")
                return@launch
            }
            if (this@AudienzzAnchoredBannerView.host === host) start(host, config)
        }
    }

    /** Removes the anchor, destroys the banner and gives the content its space back. */
    fun detach() {
        cancelTrigger()
        scope?.cancel()
        scope = null
        banner?.destroy()
        banner = null
        adContainer.removeAllViews()
        started = false
        loadedWidth = 0
        setInset(0)
        host?.let { h -> hostLayoutListener?.let { h.removeOnLayoutChangeListener(it) } }
        hostLayoutListener = null
        (parent as? ViewGroup)?.removeView(this)
        host = null
        contentViews = emptyList()
    }

    /** Collapse or expand programmatically (the tab calls this too). */
    @JvmOverloads
    fun setCollapsed(collapsed: Boolean, animated: Boolean = true) {
        if (collapsed == isCollapsed) return
        isCollapsed = collapsed
        if (animated) layoutRoot?.let { TransitionManager.beginDelayedTransition(it) }
        if (collapsed) banner?.onPause() else banner?.onResume()
        adContainer.visibility = if (collapsed) View.GONE else View.VISIBLE
        updateTab()
        updateInset()
        onCollapseChanged?.invoke(collapsed)
    }

    /** Re-applies the colors to an attached anchor. */
    fun applyAppearance() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        fun pick(app: AnchorColor?, remote: AnchorColor?, fallback: AnchorColor): Int {
            val c = app ?: remote ?: fallback
            return if (dark) c.dark else c.light
        }
        val background = appearance.background ?: remoteAppearance.background ?: DEFAULT_BACKGROUND
        val barColor = if (isEmpty) Color.TRANSPARENT else pick(background, null, DEFAULT_BACKGROUND)
        bar.setBackgroundColor(barColor)
        hairline.setBackgroundColor(
            pick(appearance.hairline, remoteAppearance.hairline, DEFAULT_HAIRLINE),
        )
        tabPill.fillColor = pick(appearance.tab, remoteAppearance.tab, background)
        tabPill.iconColor = pick(appearance.icon, remoteAppearance.icon, DEFAULT_ICON)
        tabPill.invalidate()
    }

    /** Closes the anchor for as long as [closeDuration] says (the × tab calls this). */
    fun close() {
        if (host == null) return
        when (closeDuration) {
            CloseDuration.SESSION -> closedAdConfigIds += adConfigId
            CloseDuration.PAGE -> Unit
            CloseDuration.TIMED -> prefs()?.edit()
                ?.putLong(
                    CLOSED_UNTIL_KEY_PREFIX + adConfigId,
                    System.currentTimeMillis() + closeDurationSeconds * MILLIS_PER_SECOND,
                )
                ?.apply()
        }
        animate().alpha(0f).setDuration(CLOSE_FADE_MS).withEndAction {
            detach()
            alpha = 1f
            onClose?.invoke()
        }.start()
    }

    override fun onConfigurationChanged(newConfig: Configuration?) {
        super.onConfigurationChanged(newConfig)
        applyAppearance()
    }

    // An empty slot lets touches through to the content underneath.
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean =
        if (isEmpty) false else super.dispatchTouchEvent(ev)

    // region Private

    /** The control actually shown (see [ControlStyle.COLLAPSE]). */
    private val effectiveControl: ControlStyle
        get() = if (controlStyle == ControlStyle.COLLAPSE && requestsCollapsible) {
            ControlStyle.NONE
        } else {
            controlStyle
        }

    /** Runs once the config is known: shows now, or waits for the show condition. */
    private fun start(host: ViewGroup, config: RemoteAdUnitConfig) {
        applyRemoteAnchorConfig(config.anchorConfig)
        if (showAfterScrollDp > 0f || showAfterSeconds > 0.0) armTrigger(host) else show(host)
    }

    /** Waits for the first show condition (scroll distance or delay), then shows. */
    private fun armTrigger(host: ViewGroup) {
        cancelTrigger()
        isWaitingForTrigger = true
        val fire = {
            if (isWaitingForTrigger && this.host === host && !started) {
                cancelTrigger()
                show(host)
            }
        }
        val scrollView = if (showAfterScrollDp > 0f) {
            // Inline the container holds only the anchor: look through the whole screen.
            triggerScrollView
                ?: findScrollView(if (isInline) host.rootView else host, exclude = this)
        } else {
            null
        }
        if (scrollView != null) {
            val start = verticalScrollOffset(scrollView)
            val distancePx = showAfterScrollDp * density
            val listener = ViewTreeObserver.OnScrollChangedListener {
                if (abs(verticalScrollOffset(scrollView) - start) >= distancePx) {
                    mainHandler.post(fire)
                }
            }
            val observer = scrollView.viewTreeObserver
            observer.addOnScrollChangedListener(listener)
            scrollListener = listener
            scrollObserver = observer
        }
        if (showAfterSeconds > 0.0) {
            val delayed = Runnable { fire() }
            pendingDelay = delayed
            mainHandler.postDelayed(delayed, (showAfterSeconds * MILLIS_PER_SECOND).toLong())
        } else if (scrollView == null) {
            Log.d(TAG, "$adConfigId: no scroll view, showing now")
            fire()
        }
    }

    private fun cancelTrigger() {
        isWaitingForTrigger = false
        pendingDelay?.let { mainHandler.removeCallbacks(it) }
        pendingDelay = null
        scrollListener?.let { listener ->
            scrollObserver?.takeIf { it.isAlive }?.removeOnScrollChangedListener(listener)
        }
        scrollListener = null
        scrollObserver = null
    }

    /** Lays the anchor out and loads. */
    private fun show(host: ViewGroup) {
        started = true
        updateCollapsibleRequest()
        buildLayout()
        applyAppearance()
        applyEmptyChrome()
        // Inline the tab is inside, and the empty (0 high) anchor must clip the loading ad, which
        // also keeps the viewport gate and `placementVisible` from seeing it before it shows.
        clipChildren = isInline
        clipToPadding = isInline
        host.addView(
            this,
            if (isInline) {
                ViewGroup.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
            } else {
                FrameLayout.LayoutParams(
                    LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT,
                    if (position == Position.BOTTOM) Gravity.BOTTOM else Gravity.TOP,
                )
            },
        )
        val listener = OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateSystemOverlap() }
        hostLayoutListener = listener
        host.addOnLayoutChangeListener(listener)
        ViewCompat.requestApplyInsets(this)
        updateSystemOverlap()
        // Load once the slot has its width: the adaptive size is computed from it.
        if (host.width > 0) loadBanner(host.width) else post { loadBanner(host.width) }
    }

    private fun buildLayout() {
        removeAllViews()
        val bottom = position == Position.BOTTOM
        val touch = dp(TOUCH_TARGET_DP)
        // Docked, the row is a touch target tall and overlaps the content; inline it takes space in
        // the app's layout, so it is only the pill's height.
        val rowHeight = if (isInline) tabHeightPx else touch
        tabTarget.layoutParams = FrameLayout.LayoutParams(
            touch,
            rowHeight,
            (if (bottom) Gravity.BOTTOM else Gravity.TOP) or Gravity.END,
        ).apply { marginEnd = dp(TAB_END_MARGIN_DP) - (touch - dp(TAB_WIDTH_DP)) / 2 }
        (tabPill.layoutParams as FrameLayout.LayoutParams).gravity =
            (if (bottom) Gravity.BOTTOM else Gravity.TOP) or Gravity.CENTER_HORIZONTAL
        tabPill.roundTop = bottom
        // The tab row is a touch target tall; only the pill's height is reserved from the content,
        // the rest overlaps it transparently and lets touches through.
        tabRow.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, rowHeight)
        hairline.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, max(1, (density / 2).toInt()))
        bar.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        if (bottom) {
            addView(tabRow)
            addView(hairline)
            addView(bar)
        } else {
            addView(bar)
            addView(hairline)
            addView(tabRow)
        }
    }

    private fun loadBanner(width: Int) {
        if (!started) return
        val b = bannerFactory(context, adConfigId)
        b.collapsiblePlacement = if (requestsCollapsible) {
            if (position == Position.BOTTOM) "bottom" else "top"
        } else {
            null
        }
        b.setAdListener(bannerListener)
        // Inline the slot is 0 high until the ad arrives, so the viewport gate never sees it: load
        // at once. Docked, the reserved (transparent) slot is on screen anyway.
        b.loadsEagerly = isInline
        b.onAdSizeChanged = { size -> onAdSizeChanged?.invoke(size) }
        screenKey?.let { b.setScreen(it) }
        b.setSlotTargeting(slotTargeting)
        banner = b
        adContainer.removeAllViews()
        adContainer.addView(b)
        // Reserve the expected anchored height up front: the inset should not jump after the first
        // creative, and the slot must be measurable for the lazy-load gate.
        val contentWidth = width - bar.paddingLeft - bar.paddingRight
        val widthDp = (contentWidth / density).toInt()
        adContainer.minimumHeight = AdSize.getLargeAnchoredAdaptiveBannerAdSize(context, widthDp)
            .getHeightInPixels(context)
        loadedWidth = contentWidth
        b.loadAd()
    }

    private fun reloadForCurrentWidth() {
        if (!started) return
        banner?.destroy()
        banner = null
        // Keeps the bar state (filled or empty) until the new banner fills or fails.
        hasFill = false
        // The new banner gets a new collapsible request id, i.e. may expand again: ask the cap.
        updateCollapsibleRequest()
        updateTab()
        updateInset()
        loadBanner(host?.width ?: width)
    }

    /**
     * Decides whether the next banner asks for a collapsible ad. Runs before every banner with a
     * new `collapsible_request_id` (attach, width change); refreshes keep the decision.
     */
    private fun updateCollapsibleRequest() {
        requestsCollapsible = collapsible && CollapsibleCap.allows(
            adConfigId,
            collapsibleMaxPerSession,
            collapsibleMinIntervalSeconds,
        )
        collapsibleExpansionPending = requestsCollapsible
        if (collapsible && !requestsCollapsible) {
            Log.d(TAG, "$adConfigId: collapsible capped, normal anchor")
        }
    }

    private fun onTabTapped() {
        if (effectiveControl == ControlStyle.CLOSE) close() else setCollapsed(!isCollapsed)
    }

    private fun applyRemoteAnchorConfig(remote: RemoteAnchorConfig?) {
        remoteAppearance = Appearance()
        remote ?: return
        if (!positionSetByApp) {
            when (remote.position?.uppercase()) {
                "TOP" -> position = Position.TOP
                "BOTTOM" -> position = Position.BOTTOM
            }
            positionSetByApp = false
        }
        if (!controlSetByApp) {
            when (remote.control?.uppercase()) {
                "NONE" -> controlStyle = ControlStyle.NONE
                "COLLAPSE" -> controlStyle = ControlStyle.COLLAPSE
                "CLOSE" -> controlStyle = ControlStyle.CLOSE
            }
            controlSetByApp = false
        }
        if (!closeDurationSetByApp) {
            val raw = remote.closeDuration?.trim()?.uppercase()
            val seconds = raw?.let { parseDuration(it) }
            when {
                raw == "SESSION" -> closeDuration = CloseDuration.SESSION
                raw == "PAGE" -> closeDuration = CloseDuration.PAGE
                seconds != null -> {
                    closeDuration = CloseDuration.TIMED
                    closeDurationSeconds = seconds
                }
            }
            closeDurationSetByApp = false
        }
        if (!scrollTriggerSetByApp) {
            remote.showAfterScrollPoints?.takeIf { it > 0 }?.let { showAfterScrollDp = it.toFloat() }
            scrollTriggerSetByApp = false
        }
        if (!delayTriggerSetByApp) {
            remote.showAfterSeconds?.takeIf { it > 0 }?.let { showAfterSeconds = it }
            delayTriggerSetByApp = false
        }
        if (!collapsibleSetByApp && remote.collapsible != null) {
            collapsible = remote.collapsible
            collapsibleSetByApp = false
        }
        if (!maxPerSessionSetByApp && remote.collapsibleMaxPerSession != null) {
            collapsibleMaxPerSession = max(0, remote.collapsibleMaxPerSession)
            maxPerSessionSetByApp = false
        }
        if (!minIntervalSetByApp && remote.collapsibleMinIntervalSeconds != null) {
            collapsibleMinIntervalSeconds = max(0, remote.collapsibleMinIntervalSeconds)
            minIntervalSetByApp = false
        }
        remote.colors?.let { colors ->
            fun pair(p: RemoteAnchorConfig.ColorPair?) = AnchorColor.fromHex(p?.light, p?.dark)
            remoteAppearance.background = pair(colors.background)
            remoteAppearance.hairline = pair(colors.hairline)
            remoteAppearance.tab = pair(colors.tab)
            remoteAppearance.icon = pair(colors.icon)
        }
    }

    private fun updateTab() {
        val control = effectiveControl
        tabRow.visibility = if (control == ControlStyle.NONE) View.GONE else View.VISIBLE
        tabTarget.visibility = if (isEmpty) View.INVISIBLE else View.VISIBLE
        val bottom = position == Position.BOTTOM
        tabPill.icon = when {
            control == ControlStyle.CLOSE -> TabPill.Icon.CLOSE
            // Bottom anchor: "down" hides it, "up" brings it back. Mirrored for top.
            isCollapsed == bottom -> TabPill.Icon.CHEVRON_UP
            else -> TabPill.Icon.CHEVRON_DOWN
        }
        tabTarget.contentDescription = when {
            control == ControlStyle.CLOSE -> "Close ad"
            isCollapsed -> "Expand ad"
            else -> "Collapse ad"
        }
        tabPill.invalidate()
    }

    /**
     * Empty = the first request of this attach failed: no bar, no tab, no margin, touches pass
     * through. The slot keeps its size so the viewport gate still lets a refresh run.
     */
    private fun setEmpty(empty: Boolean, animated: Boolean = false) {
        if (empty == isEmpty) return
        isEmpty = empty
        applyEmptyChrome()
        // The first fill fades the tab and hairline in. (No layout transition: a transition on the
        // host still running when the screen detaches the anchor kept it from attaching again.)
        if (animated && !empty && isAttachedToWindow) {
            for (view in listOf(tabRow, hairline)) {
                view.alpha = 0f
                view.animate().alpha(1f).setDuration(FILL_FADE_MS).start()
            }
        }
        updateInset()
        if (isInline) requestLayout()
    }

    private fun applyEmptyChrome() {
        applyAppearance()
        hairline.visibility = if (isEmpty) View.INVISIBLE else View.VISIBLE
        updateTab()
    }

    /**
     * The view whose layout an anchor change moves: the host docked (the content's margin
     * changes), the container's parent inline (the container's height changes).
     */
    private val layoutRoot: ViewGroup?
        get() = if (isInline) (host?.parent as? ViewGroup) ?: host else host

    // Inline, the anchor is as tall as its content whatever the container offers: a host that
    // sizes the container from [onInsetChanged] (Flutter, React Native) starts it at 0, and a
    // squeezed ad would report a squeezed height. Empty, it takes no space; its children still
    // measure at full size, so the banner loads into a properly sized (clipped) slot.
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (!isInline) return super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        if (isEmpty) setMeasuredDimension(measuredWidth, 0)
    }

    /** Space taken from the content: the ad area (not the system bars it covers) plus the tab. */
    private fun updateInset() {
        if (!started) return setInset(0)
        if (isEmpty) return setInset(0)
        val ad = if (isCollapsed) 0 else adContainer.height
        val tab = if (effectiveControl != ControlStyle.NONE) tabHeightPx else 0
        setInset(ad + tab)
    }

    private fun setInset(inset: Int) {
        if (inset == appliedInset) return
        val delta = inset - appliedInset
        appliedInset = inset
        val bottom = position == Position.BOTTOM
        contentViews.forEach { view ->
            val lp = view.layoutParams as? ViewGroup.MarginLayoutParams ?: return@forEach
            if (bottom) lp.bottomMargin += delta else lp.topMargin += delta
            view.layoutParams = lp
        }
        onInsetChanged?.invoke(inset)
    }

    /**
     * Pads the bar by the part of the system bars / display cutout the host overlaps: the ad sits
     * above the navigation bar (below the status bar) and inside the horizontal safe area, while
     * the bar's background runs to the screen edge.
     */
    private fun updateSystemOverlap() {
        val h = host ?: return
        val types = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
        val insets = ViewCompat.getRootWindowInsets(h)?.getInsets(types) ?: return
        val loc = IntArray(2)
        h.getLocationInWindow(loc)
        val root = h.rootView
        val left = max(0, insets.left - loc[0])
        val right = max(0, loc[0] + h.width - (root.width - insets.right))
        val top = max(0, insets.top - loc[1])
        val bottomOverlap = max(0, loc[1] + h.height - (root.height - insets.bottom))
        val padTop = if (position == Position.TOP) top else 0
        val padBottom = if (position == Position.BOTTOM) bottomOverlap else 0
        if (bar.paddingLeft != left || bar.paddingRight != right ||
            bar.paddingTop != padTop || bar.paddingBottom != padBottom
        ) {
            bar.setPadding(left, padTop, right, padBottom)
            (tabTarget.layoutParams as FrameLayout.LayoutParams).marginEnd =
                right + dp(TAB_END_MARGIN_DP) - (dp(TOUCH_TARGET_DP) - dp(TAB_WIDTH_DP)) / 2
            tabTarget.requestLayout()
        }
    }

    // endregion

    /** The visible tab: a 44x22 dp pill with a chevron or ×, drawn without resources. */
    private class TabPill(context: Context) : View(context) {
        enum class Icon { CHEVRON_UP, CHEVRON_DOWN, CLOSE }

        var fillColor = Color.LTGRAY
        var iconColor = Color.BLACK
        var roundTop = true
        var icon = Icon.CHEVRON_DOWN

        private val d = resources.displayMetrics.density
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val r = 8f * d
            rect.set(0f, 0f, width.toFloat(), height.toFloat())
            val radii = if (roundTop) {
                floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            } else {
                floatArrayOf(0f, 0f, 0f, 0f, r, r, r, r)
            }
            path.reset()
            path.addRoundRect(rect, radii, Path.Direction.CW)
            fill.color = fillColor
            canvas.drawPath(path, fill)

            stroke.color = iconColor
            val cx = width / 2f
            val cy = height / 2f
            val s = 4f * d
            path.reset()
            when (icon) {
                Icon.CHEVRON_DOWN -> {
                    path.moveTo(cx - s, cy - s / 2)
                    path.lineTo(cx, cy + s / 2)
                    path.lineTo(cx + s, cy - s / 2)
                }
                Icon.CHEVRON_UP -> {
                    path.moveTo(cx - s, cy + s / 2)
                    path.lineTo(cx, cy - s / 2)
                    path.lineTo(cx + s, cy + s / 2)
                }
                Icon.CLOSE -> {
                    val c = s * 0.85f
                    path.moveTo(cx - c, cy - c)
                    path.lineTo(cx + c, cy + c)
                    path.moveTo(cx + c, cy - c)
                    path.lineTo(cx - c, cy + c)
                }
            }
            canvas.drawPath(path, stroke)
        }
    }

    companion object {
        private const val TAG = "AudienzzAnchoredBanner"
        internal const val TAB_HEIGHT_DP = 22
        private const val TAB_WIDTH_DP = 44
        private const val TAB_END_MARGIN_DP = 12
        /** Material minimum touch target. */
        internal const val TOUCH_TARGET_DP = 48
        private const val FILL_FADE_MS = 250L
        private const val CLOSE_FADE_MS = 200L

        private val DEFAULT_BACKGROUND = AnchorColor(0xFFF2F2F7.toInt(), 0xFF1C1C1E.toInt())
        private val DEFAULT_HAIRLINE = AnchorColor(0xFFC6C6C8.toInt(), 0xFF38383A.toInt())
        private val DEFAULT_ICON = AnchorColor(Color.BLACK, Color.WHITE)

        private const val MILLIS_PER_SECOND = 1000
        private const val PREFS_NAME = "org.audienzz.mobile.anchor"
        internal const val CLOSED_UNTIL_KEY_PREFIX = "au_anchor_closed_until_"

        /** Ad configs the user closed in this app session. */
        private val closedAdConfigIds = mutableSetOf<String>()

        /** Set by the first anchor; reaches the SharedPreferences holding timed closes. */
        @Volatile private var appContext: Context? = null

        private fun prefs(): SharedPreferences? =
            appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        /** Forgets every close (session and persisted [CloseDuration.TIMED] ones). */
        @JvmStatic
        fun resetClosedForSession() {
            closedAdConfigIds.clear()
            val p = prefs() ?: return
            val editor = p.edit()
            p.all.keys.filter { it.startsWith(CLOSED_UNTIL_KEY_PREFIX) }.forEach { editor.remove(it) }
            editor.apply()
        }

        /** `30m`, `24h`, `7d` (case-insensitive) to seconds; null for anything else. */
        @JvmStatic
        fun parseDuration(raw: String): Long? {
            val value = raw.trim().uppercase()
            if (value.length < 2) return null
            val n = value.dropLast(1).toDoubleOrNull()?.takeIf { it > 0 } ?: return null
            val unit = when (value.last()) {
                'M' -> 60L
                'H' -> 3_600L
                'D' -> 86_400L
                else -> return null
            }
            return (n * unit).toLong()
        }

        /**
         * The largest vertically scrollable view under [root] (breadth-first), skipping [exclude].
         * Scrollable = can scroll up or down now (ScrollView, NestedScrollView, RecyclerView, any
         * view whose content is taller than it).
         */
        internal fun findScrollView(root: View, exclude: View? = null): View? {
            val queue = ArrayDeque<View>().apply { add(root) }
            var best: View? = null
            var bestArea = -1L
            while (queue.isNotEmpty()) {
                val view = queue.removeFirst()
                if (view === exclude) continue
                if (view.visibility == View.VISIBLE && view.alpha > 0f && isVerticalScroller(view)) {
                    val area = view.width.toLong() * view.height
                    if (area > bestArea) {
                        best = view
                        bestArea = area
                    }
                }
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) queue.add(view.getChildAt(i))
                }
            }
            return best
        }

        private fun isVerticalScroller(view: View) =
            view.canScrollVertically(1) || view.canScrollVertically(-1)

        private val offsetMethods = HashMap<Class<*>, Method?>()

        /**
         * Scroll distance of [view] from its top: `computeVerticalScrollOffset()` where the class
         * makes it public (RecyclerView, whose scrollY stays 0), else `scrollY`.
         */
        internal fun verticalScrollOffset(view: View): Int {
            val method = offsetMethods.getOrPut(view.javaClass) {
                runCatching { view.javaClass.getMethod("computeVerticalScrollOffset") }.getOrNull()
            }
            return method?.let { runCatching { it.invoke(view) as? Int }.getOrNull() } ?: view.scrollY
        }

        /** Forgets the expanded collapsible ads counted in this app session (all ad configs). */
        @JvmStatic
        fun resetCollapsibleCapForSession() = CollapsibleCap.reset()

        /** `#RGB`, `#RRGGBB` or `#RRGGBBAA` (`#` optional) to an ARGB int; null if invalid. */
        @JvmStatic
        fun parseHex(hex: String?): Int? {
            var h = hex?.trim()?.removePrefix("#")?.takeIf { it.isNotEmpty() } ?: return null
            if (h.length == 3) h = h.map { "$it$it" }.joinToString("")
            if (h.length == 6) h += "FF"
            if (h.length != 8) return null
            val v = h.toLongOrNull(16) ?: return null
            return Color.argb(
                (v and 0xFF).toInt(),
                ((v shr 24) and 0xFF).toInt(),
                ((v shr 16) and 0xFF).toInt(),
                ((v shr 8) and 0xFF).toInt(),
            )
        }
    }
}

/**
 * Expanded Google collapsible anchors per ad config in this app session. Memory only: nothing is
 * written to the device, the count starts over with the next app launch.
 */
internal object CollapsibleCap {
    private class Entry(var count: Int = 0, var lastMillis: Long = 0)

    private val entries = mutableMapOf<String, Entry>()

    /** Clock in ms (seam for tests). */
    @Volatile
    var now: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    @Synchronized
    fun allows(adConfigId: String, maxPerSession: Int, minIntervalSeconds: Int): Boolean {
        val entry = entries[adConfigId] ?: return true
        if (maxPerSession > 0 && entry.count >= maxPerSession) return false
        if (minIntervalSeconds > 0 && now() - entry.lastMillis < minIntervalSeconds * 1000L) return false
        return true
    }

    @Synchronized
    fun record(adConfigId: String) {
        val entry = entries.getOrPut(adConfigId) { Entry() }
        entry.count += 1
        entry.lastMillis = now()
    }

    @Synchronized
    fun reset() {
        entries.clear()
        now = { android.os.SystemClock.elapsedRealtime() }
    }
}
