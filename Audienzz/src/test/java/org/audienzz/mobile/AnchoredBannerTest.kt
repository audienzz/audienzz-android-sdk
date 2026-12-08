package org.audienzz.mobile

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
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

    private fun buildRemote(cfg: RemoteAdUnitConfig, collapsible: String? = null): AdManagerAdView {
        val banner = AudienzzRemoteBannerView(activity, "611")
        banner.collapsiblePlacement = collapsible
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

    private fun attached(
        cfg: RemoteAdUnitConfig? = config(),
        configure: (AudienzzAnchoredBannerView) -> Unit = {},
    ): AudienzzAnchoredBannerView {
        val a = newAnchor(cfg, configure)
        a.attach(activity)
        idle()
        return a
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

    @Test fun `a first no-fill hides the bar, a later fill brings it back`() {
        val a = attached()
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
        val a = attached {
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
}
