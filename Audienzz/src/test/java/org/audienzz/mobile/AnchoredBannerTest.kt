package org.audienzz.mobile

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ScrollView
import com.google.ads.mediation.admob.AdMobAdapter
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.parseRemoteAdUnitConfigs
import org.audienzz.mobile.manager.RemoteConfigManager
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.audienzz.mobile.repository.RemoteConfigRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import kotlin.math.abs

/** ANCHORED size + request sizes, collapsible extras, anchorConfig, AudienzzAnchoredBannerView. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "w360dp-h780dp-xxhdpi")
class AnchoredBannerTest {
    private lateinit var activity: Activity
    private lateinit var content: FrameLayout
    private var anchor: AudienzzAnchoredBannerView? = null
    private val builderSlot = slot<AdManagerAdRequest.Builder>()

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        content = FrameLayout(activity)
        activity.setContentView(content)
        mockkConstructor(AudienzzAdViewHandler::class)
        every {
            anyConstructed<AudienzzAdViewHandler>().load(any(), any(), capture(builderSlot), any())
        } just Runs
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
        idle()
    }

    @After fun cleanup() {
        anchor?.detach()
        AudienzzAnchoredBannerView.resetClosedForSession()
        AudienzzAnchoredBannerView.resetCollapsibleCapForSession()
        unmockkAll()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun json(
        type: String = "ANCHORED",
        anchorConfig: String? = null,
        adaptiveExtra: String = "",
    ) = """{
      "id":611,"config":{"adType":"banner","lazyLoad":false},
      "gamConfig":{"adUnitPath":"/test/anchor","adSizes":["320x50","320x100"],
        "adaptiveBannerConfig":{"enabled":true,"type":"$type","widthStrategy":"FULL_WIDTH"$adaptiveExtra}},
      "prebidConfig":{"placementId":"test","adSizes":["320x50"]}
      ${anchorConfig?.let { ",\"anchorConfig\":$it" } ?: ""}}
    """

    private fun config(
        type: String = "ANCHORED",
        anchorConfig: String? = null,
        adaptiveExtra: String = "",
    ): RemoteAdUnitConfig = Json.decodeFromString(
        RemoteAdUnitConfig.serializer(),
        json(type, anchorConfig, adaptiveExtra),
    )

    // region Remote banner: sizes and collapsible extras

    private fun buildRemote(
        cfg: RemoteAdUnitConfig,
        collapsible: String? = null,
        eager: Boolean = false,
    ): AdManagerAdView {
        val banner = AudienzzRemoteBannerView(activity, "611")
        banner.collapsiblePlacement = collapsible
        banner.loadsEagerly = eager
        content.addView(banner)
        banner.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(750, View.MeasureSpec.EXACTLY),
        )
        banner.layout(0, 0, 1080, 750)
        val method = AudienzzRemoteBannerView::class.java
            .getDeclaredMethod("createAdFromConfig", RemoteAdUnitConfig::class.java)
        method.isAccessible = true
        method.invoke(banner, cfg)
        return banner.getChildAt(0) as AdManagerAdView
    }

    @Test fun `ANCHORED requests the large anchored size first, then the reservation sizes`() {
        val google = buildRemote(config())
        val anchored = AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, 360)
        assertEquals(listOf(anchored, AdSize(320, 100), AdSize(320, 50)), google.adSizes!!.toList())
    }

    @Test fun `ANCHORED without reservation sizes requests the anchored size alone`() {
        val google = buildRemote(config(adaptiveExtra = ",\"includeReservationSizes\":false"))
        assertEquals(
            listOf(AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, 360)),
            google.adSizes!!.toList(),
        )
    }

    @Test fun `collapsible placement adds Google's collapsible extras`() {
        buildRemote(config(), collapsible = "bottom")
        val extras = builderSlot.captured.build().getNetworkExtrasBundle(AdMobAdapter::class.java)
        assertEquals("bottom", extras?.getString("collapsible"))
        assertNotNull(extras?.getString("collapsible_request_id"))
    }

    @Test fun `no collapsible extras by default`() {
        buildRemote(config())
        val extras = builderSlot.captured.build().getNetworkExtrasBundle(AdMobAdapter::class.java)
        assertNull(extras?.getString("collapsible"))
    }

    // endregion

    // region anchorConfig

    @Test fun `anchorConfig is decoded and survives the cache round trip`() {
        val cfg = config(anchorConfig = """{"position":"TOP","control":"CLOSE","collapsible":true,
            "colors":{"background":{"light":"#FF0000","dark":"#000000"}}}""")
        val again = Json.decodeFromString(
            RemoteAdUnitConfig.serializer(),
            Json.encodeToString(RemoteAdUnitConfig.serializer(), cfg),
        )
        val anchorConfig = again.anchorConfig!!
        assertEquals("TOP", anchorConfig.position)
        assertEquals("CLOSE", anchorConfig.control)
        assertEquals(true, anchorConfig.collapsible)
        assertEquals("#FF0000", anchorConfig.colors?.background?.light)
    }

    @Test fun `a malformed anchorConfig does not drop the ad config`() {
        assertNull(config(anchorConfig = "\"oops\"").anchorConfig)
        assertNull(config(anchorConfig = """{"collapsible":"yes"}""").anchorConfig?.collapsible)
    }

    @Test fun `ad configs from outside the SDK are parsed and read before the cache`() {
        val one = """{"id":"7","config":{"adType":"banner"},"gamConfig":{"adUnitPath":"/a",
            "adSizes":["320x50"]},"prebidConfig":{"placementId":"","adSizes":[]},
            "anchorConfig":{"position":"TOP"}}"""
        val parsed = parseRemoteAdUnitConfigs(one)
        assertEquals(listOf(7), parsed.map { it.id })
        assertEquals("TOP", parsed.single().anchorConfig?.position)

        val list = """[$one, {"id":8,"oops":true}, {"id":9,"config":{"adType":"banner"},
            "gamConfig":{"adUnitPath":"/b","adSizes":["320x50"]},
            "prebidConfig":{"placementId":"","adSizes":[]}}]"""
        assertEquals(listOf(7, 9), parseRemoteAdUnitConfigs(list).map { it.id })
        assertTrue(parseRemoteAdUnitConfigs("not json").isEmpty())

        val repository = mockk<RemoteConfigRepository>()
        coEvery { repository.getAdUnitConfig(any()) } returns null
        val manager = RemoteConfigManager(repository)
        manager.registerAdUnitConfigs(parseRemoteAdUnitConfigs(list))
        assertEquals("/b", runBlocking { manager.getAdUnitConfig("9") }?.gamConfig?.adUnitPath)
        assertNull(runBlocking { manager.getAdUnitConfig("8") })
    }

    @Test fun `hex parsing`() {
        assertNull(AudienzzAnchoredBannerView.parseHex(null))
        assertNull(AudienzzAnchoredBannerView.parseHex("#12"))
        assertEquals(Color.argb(0x80, 0xFF, 0, 0), AudienzzAnchoredBannerView.parseHex("#FF000080"))
        assertEquals(Color.GREEN, AudienzzAnchoredBannerView.parseHex("0f0"))
        val onlyLight = AudienzzAnchoredBannerView.AnchorColor.fromHex("#FFFFFF", null)!!
        assertEquals(onlyLight.light, onlyLight.dark)
    }

    // endregion

    // region AudienzzAnchoredBannerView

    private fun newAnchor(
        cfg: RemoteAdUnitConfig? = config(),
        configure: (AudienzzAnchoredBannerView) -> Unit = {},
    ): AudienzzAnchoredBannerView {
        val a = AudienzzAnchoredBannerView(activity, "611")
        a.configDispatcher = Dispatchers.Main
        a.configProvider = { cfg }
        configure(a)
        anchor = a
        return a
    }

    /** [filled]: the first ad arrived (the bar, tab and margin only show from then on). */
    private fun attached(
        cfg: RemoteAdUnitConfig? = config(),
        filled: Boolean = true,
        configure: (AudienzzAnchoredBannerView) -> Unit = {},
    ): AudienzzAnchoredBannerView {
        val a = newAnchor(cfg, configure)
        a.attach(activity)
        idle()
        if (filled && a.banner != null) fill(a)
        return a
    }

    /** A creative as tall as the reserved anchored slot. */
    private fun fill(a: AudienzzAnchoredBannerView) {
        a.banner?.minimumHeight = reserved
        a.listenerForTesting.onAdLoaded()
        idle()
    }

    private val reserved: Int
        get() = AdSize.getLargeAnchoredAdaptiveBannerAdSize(activity, 360).getHeightInPixels(activity)
    private val tab: Int get() = dp(AudienzzAnchoredBannerView.TAB_HEIGHT_DP)
    private val contentMargin: Int
        get() = (content.layoutParams as FrameLayout.LayoutParams).bottomMargin

    @Test fun `attach docks the anchor at the bottom and makes room in the content`() {
        val a = attached()
        assertSame(content.parent, a.parent)
        assertEquals(Gravity.BOTTOM, (a.layoutParams as FrameLayout.LayoutParams).gravity)
        assertEquals(reserved + tab, contentMargin)
        a.detach()
        assertNull(a.parent)
        assertEquals(0, contentMargin)
    }

    @Test fun `nothing shows without an ad config`() {
        val a = attached(cfg = null)
        assertNull(a.parent)
        assertEquals(0, contentMargin)
    }

    @Test fun `tab toggles once per tap after attaching again`() {
        val a = attached()
        a.detach()
        a.attach(activity)
        idle()
        a.tabForTesting.performClick()
        assertTrue(a.isCollapsed)
        a.tabForTesting.performClick()
        assertFalse(a.isCollapsed)
    }

    @Test fun `collapse keeps only the tab's room and pauses refresh`() {
        var reported = listOf<Boolean>()
        val a = attached { it.onCollapseChanged = { c -> reported = reported + c } }
        a.setCollapsed(true, animated = false)
        idle()
        assertEquals(tab, contentMargin)
        assertEquals("Expand ad", a.tabForTesting.contentDescription)
        a.setCollapsed(false, animated = false)
        idle()
        assertEquals(reserved + tab, contentMargin)
        assertEquals(listOf(true, false), reported)
    }

    @Test fun `NONE has no tab and no tab room`() {
        attached { it.controlStyle = AudienzzAnchoredBannerView.ControlStyle.NONE }
        assertEquals(reserved, contentMargin)
    }

    @Test fun `close removes the anchor for the rest of the session`() {
        var closed = false
        val a = attached {
            it.controlStyle = AudienzzAnchoredBannerView.ControlStyle.CLOSE
            it.onClose = { closed = true }
        }
        assertEquals("Close ad", a.tabForTesting.contentDescription)
        a.tabForTesting.performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
        assertTrue(closed)
        assertNull(a.parent)
        assertEquals(0, contentMargin)
        assertTrue(a.isClosedForSession)

        val b = newAnchor()
        b.attach(activity)
        idle()
        assertNull("a closed anchor stays away", b.parent)
    }

    @Test fun `nothing shows before the first ad, the slot stays measurable`() {
        val a = attached(filled = false)
        assertTrue(a.isEmpty)
        assertEquals(0, contentMargin)
        assertEquals(View.INVISIBLE, a.tabForTesting.visibility)
        assertEquals(Color.TRANSPARENT, (a.barForTesting.background as ColorDrawable).color)
        assertFalse("touches pass through", a.dispatchTouchEvent(obtainTouch()))
        assertTrue("reserved for the viewport gate", a.barForTesting.height >= reserved)
        fill(a)
        assertFalse(a.isEmpty)
        assertEquals(reserved + tab, contentMargin)
        assertEquals(View.VISIBLE, a.tabForTesting.visibility)
    }

    @Test fun `a first no-fill hides the bar, a later fill brings it back`() {
        val a = attached(filled = false)
        a.listenerForTesting.onAdFailedToLoad(mockk<LoadAdError>(relaxed = true))
        idle()
        assertTrue(a.isEmpty)
        assertEquals(0, contentMargin)
        assertEquals(View.INVISIBLE, a.tabForTesting.visibility)
        assertEquals(Color.TRANSPARENT, (a.barForTesting.background as ColorDrawable).color)
        assertFalse("touches pass through", a.dispatchTouchEvent(obtainTouch()))

        a.listenerForTesting.onAdLoaded()
        idle()
        assertFalse(a.isEmpty)
        assertTrue(contentMargin > 0)
    }

    @Test fun `a failed refresh after a fill keeps the bar`() {
        val a = attached()
        a.listenerForTesting.onAdLoaded()
        a.listenerForTesting.onAdFailedToLoad(mockk<LoadAdError>(relaxed = true))
        idle()
        assertFalse(a.isEmpty)
        assertTrue(contentMargin > 0)
    }

    @Test fun `slot targeting set before attach reaches the banner`() {
        val a = attached { it.setSlotTargeting(mapOf("position" to listOf("anchor_bottom"))) }
        assertEquals(setOf("anchor_bottom"), a.banner!!.getSlotTargeting()["position"])
    }

    @Test fun `slot targeting set while attached updates the banner and survives a new attach`() {
        val a = attached()
        a.setSlotTargeting(mapOf("position" to listOf("anchor_top")))
        assertEquals(setOf("anchor_top"), a.banner!!.getSlotTargeting()["position"])
        a.detach()
        a.attach(activity)
        idle()
        assertEquals(setOf("anchor_top"), a.banner!!.getSlotTargeting()["position"])
        a.setSlotTargeting(emptyMap())
        assertNull(a.banner!!.getSlotTargeting()["position"])
    }

    @Test fun `ad listener is forwarded`() {
        val events = mutableListOf<String>()
        val a = attached(filled = false) {
            it.adListener = object : AdListener() {
                override fun onAdLoaded() { events += "loaded" }
                override fun onAdFailedToLoad(error: LoadAdError) { events += "failed" }
            }
        }
        a.listenerForTesting.onAdFailedToLoad(mockk<LoadAdError>(relaxed = true))
        a.listenerForTesting.onAdLoaded()
        assertEquals(listOf("failed", "loaded"), events)
    }

    @Test fun `collapsible hides our collapse tab but keeps close`() {
        attached { it.collapsible = true }
        assertEquals(reserved, contentMargin)
        anchor?.detach()
        val b = attached {
            it.collapsible = true
            it.controlStyle = AudienzzAnchoredBannerView.ControlStyle.CLOSE
        }
        assertEquals(reserved + tab, contentMargin)
        assertEquals("bottom", b.banner?.collapsiblePlacement)
    }

    @Test fun `remote anchorConfig applies, app values win`() {
        val remote = """{"position":"TOP","control":"CLOSE",
            "colors":{"background":{"light":"#FF0000","dark":"#000000"}}}"""
        val a = attached(cfg = config(anchorConfig = remote))
        assertEquals(AudienzzAnchoredBannerView.Position.TOP, a.position)
        assertEquals(AudienzzAnchoredBannerView.ControlStyle.CLOSE, a.controlStyle)
        assertEquals(Gravity.TOP, (a.layoutParams as FrameLayout.LayoutParams).gravity)
        assertEquals(reserved + tab, (content.layoutParams as FrameLayout.LayoutParams).topMargin)
        assertEquals(Color.RED, (a.barForTesting.background as ColorDrawable).color)
        a.detach()

        val b = attached(cfg = config(anchorConfig = remote)) {
            it.controlStyle = AudienzzAnchoredBannerView.ControlStyle.NONE
            it.appearance.background = AudienzzAnchoredBannerView.AnchorColor(Color.GREEN)
        }
        assertEquals(AudienzzAnchoredBannerView.ControlStyle.NONE, b.controlStyle)
        assertEquals(Color.GREEN, (b.barForTesting.background as ColorDrawable).color)
    }

    @Test
    @Config(qualifiers = "night")
    fun `dark colors in night mode`() {
        val remote = """{"colors":{"background":{"light":"#FF0000","dark":"#0000FF"}}}"""
        val a = attached(cfg = config(anchorConfig = remote))
        assertEquals(Color.BLUE, (a.barForTesting.background as ColorDrawable).color)
    }

    @Test fun `the inset is reported for hosts that make room themselves`() {
        var reported = -1
        val a = attached { it.onInsetChanged = { px -> reported = px } }
        assertEquals(reserved + tab, reported)
        a.detach()
        assertEquals(0, reported)
    }

    private fun obtainTouch() = android.view.MotionEvent.obtain(0, 0, 0, 10f, 10f, 0)

    // endregion

    // region Collapsible frequency cap

    private fun collapsibleAnchor(
        max: Int = 0,
        interval: Int = 0,
        fillIsCollapsible: Boolean = true,
        cfg: RemoteAdUnitConfig = config(),
    ) = attached(cfg, filled = false) {
        it.collapsible = true
        it.collapsibleMaxPerSession = max
        it.collapsibleMinIntervalSeconds = interval
        it.isCollapsibleFill = { fillIsCollapsible }
    }


    private fun reattach(a: AudienzzAnchoredBannerView) {
        a.attach(activity)
        idle()
    }

    @Test fun `without a cap every load asks for collapsible`() {
        val a = collapsibleAnchor()
        repeat(3) { fill(a); reattach(a) }
        assertTrue(a.requestsCollapsible)
        assertEquals("bottom", a.banner?.collapsiblePlacement)
    }

    @Test fun `max per session turns later loads into a normal anchor`() {
        val a = collapsibleAnchor(max = 1)
        assertTrue(a.requestsCollapsible)
        assertEquals("bottom", a.banner?.collapsiblePlacement)
        fill(a)
        assertEquals(reserved, contentMargin)   // Google's chevron, not our tab
        reattach(a)
        fill(a)
        assertFalse(a.requestsCollapsible)
        assertNull(a.banner?.collapsiblePlacement)
        assertEquals(View.VISIBLE, a.tabForTesting.visibility)
        assertEquals(reserved + tab, contentMargin)   // normal anchor with our collapse tab
    }

    @Test fun `refresh fills of one load count once`() {
        val a = collapsibleAnchor(max = 2)
        repeat(3) { fill(a) }
        reattach(a)
        assertTrue(a.requestsCollapsible)
        fill(a)
        reattach(a)
        assertFalse(a.requestsCollapsible)
    }

    @Test fun `a non-collapsible fill does not count`() {
        val a = collapsibleAnchor(max = 1, fillIsCollapsible = false)
        fill(a)
        reattach(a)
        assertTrue(a.requestsCollapsible)
    }

    @Test fun `min interval between expansions`() {
        var now = 1_000_000L
        CollapsibleCap.now = { now }
        val a = collapsibleAnchor(interval = 60)
        fill(a)
        now += 59_000
        reattach(a)
        assertFalse(a.requestsCollapsible)
        fill(a) // a normal anchor's fill must not restart the interval
        now += 2_000
        reattach(a)
        assertTrue(a.requestsCollapsible)
    }

    @Test fun `cap is per ad config and resettable`() {
        CollapsibleCap.record("611")
        assertFalse(CollapsibleCap.allows("611", 1, 0))
        assertTrue(CollapsibleCap.allows("612", 1, 0))
        AudienzzAnchoredBannerView.resetCollapsibleCapForSession()
        assertTrue(CollapsibleCap.allows("611", 1, 0))
    }

    @Test fun `remote cap applies, app value wins`() {
        val remote = """{"collapsible":true,"collapsibleMaxPerSession":2,
            "collapsibleMinIntervalSeconds":300}"""
        val cfg = config(anchorConfig = remote)
        assertEquals(2, cfg.anchorConfig?.collapsibleMaxPerSession)
        val a = attached(cfg) { it.collapsibleMinIntervalSeconds = 0 }
        assertTrue(a.requestsCollapsible)
        assertEquals(2, a.collapsibleMaxPerSession)
        assertEquals(0, a.collapsibleMinIntervalSeconds)
    }

    @Test fun `a malformed cap value drops the anchor block, not the ad config`() {
        val cfg = config(anchorConfig = """{"collapsible":true,"collapsibleMaxPerSession":"x"}""")
        assertEquals(611, cfg.id)
        assertNull(cfg.anchorConfig?.collapsibleMaxPerSession)
    }

    // endregion

    // region closeDuration / show triggers

    private fun closeVia(a: AudienzzAnchoredBannerView) {
        a.close()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
    }

    private fun prefs() = activity.applicationContext
        .getSharedPreferences("org.audienzz.mobile.anchor", android.content.Context.MODE_PRIVATE)

    @Test fun `duration parsing`() {
        assertEquals(1800L, AudienzzAnchoredBannerView.parseDuration("30m"))
        assertEquals(86400L, AudienzzAnchoredBannerView.parseDuration("24h"))
        assertEquals(604800L, AudienzzAnchoredBannerView.parseDuration("7D"))
        assertNull(AudienzzAnchoredBannerView.parseDuration("soon"))
        assertNull(AudienzzAnchoredBannerView.parseDuration("0h"))
        assertNull(AudienzzAnchoredBannerView.parseDuration("h"))
    }

    @Test fun `anchorConfig triggers and closeDuration are decoded leniently`() {
        val c = config(anchorConfig = """{"closeDuration":"7d","showAfterScrollPoints":300,
            "showAfterSeconds":1.5}""").anchorConfig!!
        assertEquals("7d", c.closeDuration)
        assertEquals(300.0, c.showAfterScrollPoints!!, 0.0)
        assertEquals(1.5, c.showAfterSeconds!!, 0.0)
        val bad = config(anchorConfig = """{"position":"TOP","showAfterSeconds":"later"}""")
        assertEquals(611, bad.id)
        assertNull(bad.anchorConfig?.showAfterSeconds)
    }

    @Test fun `PAGE close shows again on the next attach`() {
        val remote = """{"control":"CLOSE","closeDuration":"PAGE"}"""
        val a = attached(cfg = config(anchorConfig = remote))
        assertEquals(AudienzzAnchoredBannerView.CloseDuration.PAGE, a.closeDuration)
        closeVia(a)
        assertNull(a.parent)
        assertFalse(a.isClosedForSession)
        a.attach(activity)
        idle()
        assertNotNull(a.parent)
    }

    @Test fun `timed close is persisted and survives a new view`() {
        val a = attached(cfg = config(anchorConfig = """{"control":"CLOSE","closeDuration":"24h"}"""))
        closeVia(a)
        val until = prefs().getLong("au_anchor_closed_until_611", 0L)
        val expected = System.currentTimeMillis() + 86_400_000L
        assertTrue(abs(until - expected) < 60_000L)
        // A fresh view (as after an app restart) stays hidden.
        val b = newAnchor()
        assertTrue(b.isClosedForSession)
        b.attach(activity)
        idle()
        assertNull(b.parent)
        AudienzzAnchoredBannerView.resetClosedForSession()
        assertFalse(b.isClosedForSession)
    }

    @Test fun `app closeDuration wins over the backend`() {
        val remote = """{"control":"CLOSE","closeDuration":"7d"}"""
        val a = attached(cfg = config(anchorConfig = remote)) {
            it.closeDuration = AudienzzAnchoredBannerView.CloseDuration.PAGE
        }
        assertEquals(AudienzzAnchoredBannerView.CloseDuration.PAGE, a.closeDuration)
        closeVia(a)
        assertFalse(a.isClosedForSession)
    }

    private fun addScrollView(): ScrollView {
        val scroll = ScrollView(activity)
        // ScrollView measures its child UNSPECIFIED, so the height comes from the minimum.
        scroll.addView(View(activity).apply { minimumHeight = 10_000 })
        content.addView(scroll, FrameLayout.LayoutParams(1080, 2000))
        idle()
        content.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY),
        )
        content.layout(0, 0, 1080, 2000)
        return scroll
    }

    /** Scrolls and lets the view tree report it (Robolectric does not draw). */
    private fun scrollTo(scroll: ScrollView, y: Int) {
        scroll.scrollTo(0, y)
        // On a device the draw pass dispatches this; ViewTreeObserver's method is hidden API.
        android.view.ViewTreeObserver::class.java.getDeclaredMethod("dispatchOnScrollChanged")
            .apply { isAccessible = true }
            .invoke(scroll.viewTreeObserver)
        idle()
    }

    @Test fun `scroll trigger waits for the scroll distance`() {
        val scroll = addScrollView()
        val a = attached(cfg = config(anchorConfig = """{"showAfterScrollPoints":300}"""))
        assertNull("hidden until the user scrolls", a.parent)
        assertTrue(a.isWaitingForTrigger)
        scrollTo(scroll, dp(100))
        assertNull(a.parent)
        scrollTo(scroll, dp(320))
        assertNotNull(a.parent)
        assertFalse(a.isWaitingForTrigger)
    }

    @Test fun `scroll trigger without a scroll view shows immediately`() {
        val a = attached(cfg = config(anchorConfig = """{"showAfterScrollPoints":300}"""))
        assertNotNull(a.parent)
        assertFalse(a.isWaitingForTrigger)
    }

    @Test fun `app trigger values win over the backend`() {
        val a = attached(cfg = config(anchorConfig = """{"showAfterSeconds":5}""")) {
            it.showAfterSeconds = 0.0
        }
        assertNotNull(a.parent)
    }

    @Test fun `delay trigger shows after the delay`() {
        val a = attached(cfg = config(anchorConfig = """{"showAfterSeconds":0.2}"""))
        assertNull(a.parent)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertNotNull(a.parent)
    }

    @Test fun `detach cancels a pending trigger`() {
        val a = attached(cfg = config(anchorConfig = """{"showAfterSeconds":0.2}"""))
        a.detach()
        assertFalse(a.isWaitingForTrigger)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400))
        assertNull(a.parent)
    }

    // endregion

    // region Inline mode

    /** A column: a container above a stand-in for the app's own bottom navigation. */
    private fun inlineAnchor(
        configure: (AudienzzAnchoredBannerView) -> Unit = {},
    ): Pair<AudienzzAnchoredBannerView, FrameLayout> {
        val column = android.widget.LinearLayout(activity).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        val page = View(activity)
        val container = FrameLayout(activity)
        val nav = View(activity)
        column.addView(page, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
        column.addView(container, android.widget.LinearLayout.LayoutParams(-1, -2))
        column.addView(nav, android.widget.LinearLayout.LayoutParams(-1, dp(56)))
        activity.setContentView(column)
        val a = newAnchor(config(), configure)
        a.attachInline(container)
        idle()
        return a to container
    }

    @Test fun `inline is 0 high until the first ad and loads at once`() {
        val (a, container) = inlineAnchor()
        assertTrue(a.isInline)
        assertTrue(a.isEmpty)
        assertSame(container, a.parent)
        assertEquals(0, container.height)
        assertTrue("eager load", a.banner!!.loadsEagerly)
    }

    @Test fun `an eager banner loads without the viewport gate whatever lazyLoad says`() {
        val lazy = Json.decodeFromString(
            RemoteAdUnitConfig.serializer(),
            json().replace("\"lazyLoad\":false", "\"lazyLoad\":true"),
        )
        buildRemote(lazy, eager = true)
        io.mockk.verify { anyConstructed<AudienzzAdViewHandler>().load(false, any(), any(), any()) }
    }

    @Test fun `inline fill takes the ad plus the tab, nothing else moves`() {
        var reported = -1
        val (a, container) = inlineAnchor { it.onInsetChanged = { px -> reported = px } }
        fill(a)
        assertFalse(a.isEmpty)
        assertEquals(reserved + tab, reported)
        assertTrue(container.height >= reserved + tab)
        assertTrue("no transparent touch strip inline", container.height < reserved + dp(48))
        assertEquals(View.VISIBLE, a.tabForTesting.visibility)
        assertTrue(a.clipChildren)
    }

    @Test fun `inline in a container its host sizes reports the full height`() {
        val host = FrameLayout(activity)
        activity.setContentView(host)
        val container = FrameLayout(activity)
        host.addView(container, FrameLayout.LayoutParams(-1, 1))
        var reported = -1
        val a = newAnchor(config()) { it.onInsetChanged = { px -> reported = px } }
        a.attachInline(container)
        idle()
        fill(a)
        assertEquals(reserved + tab, reported)
    }

    @Test fun `inline no-fill stays 0 high and detach reports 0`() {
        var reported = -1
        val (a, container) = inlineAnchor { it.onInsetChanged = { px -> reported = px } }
        a.listenerForTesting.onAdFailedToLoad(mockk<LoadAdError>(relaxed = true))
        idle()
        assertEquals(0, container.height)
        fill(a)
        a.detach()
        assertEquals(0, reported)
        assertNull(a.parent)
    }

    @Test fun `inline collapse keeps only the tab`() {
        val (a, container) = inlineAnchor()
        fill(a)
        a.setCollapsed(true, animated = false)
        idle()
        assertTrue("tab (+ hairline) only: ${container.height}", abs(container.height - tab) <= 2)
    }

    // endregion
}
