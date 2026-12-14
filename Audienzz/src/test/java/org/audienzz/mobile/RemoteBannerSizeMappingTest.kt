package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.RemoteAdSize
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteSizeRule
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.audienzz.mobile.targeting.SlotTargeting
import org.audienzz.mobile.util.SizeFitFilter
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.prebid.mobile.BannerAdUnit
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** `config.sizeMapping`: per slot width its own sizes, chosen before the fit filter. */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerSizeMappingTest {

    private fun sizes(vararg s: String) = s.map {
        val (w, h) = it.split("x").map(String::toInt)
        RemoteAdSize(w, h)
    }

    private val rules = listOf(
        RemoteSizeRule(970, 600, sizes("970x250", "800x250", "728x90"), sizes("970x250", "800x250", "728x90")),
        RemoteSizeRule(728, null, sizes("800x250", "728x90"), sizes("800x250", "728x90")),
        RemoteSizeRule(320, null, sizes("320x50", "300x250"), sizes("320x50", "300x250")),
    )

    private fun select(w: Int, h: Int) = SizeFitFilter.selectRule(rules, SizeFitFilter.Space(w, h))?.minWidthDp

    // --- Rule selection ---

    @Test fun `boundary width matches, one less does not`() {
        assertEquals(728, select(728, 500))
        assertEquals(320, select(727, 500))
        assertEquals(320, select(320, 500))
    }

    @Test fun `min height miss falls through to the next rule`() {
        assertEquals(970, select(1000, 600))
        assertEquals(728, select(1000, 599))
    }

    @Test fun `no rule matches`() = assertNull(select(319, 800))

    @Test fun `unsorted rules are sorted`() =
        assertEquals(728, SizeFitFilter.selectRule(rules.reversed(), SizeFitFilter.Space(800, 500))?.minWidthDp)

    // --- Config parsing ---

    private fun parse(sizeMapping: String?, fitFilter: String? = null): RemoteAdUnitConfig {
        val sm = sizeMapping?.let { ""","sizeMapping":$it""" }.orEmpty()
        val ff = fitFilter?.let { ""","fitFilter":$it""" }.orEmpty()
        val json = """{"id":9,"config":{"adType":"banner","lazyLoad":false$ff$sm},""" +
            """"gamConfig":{"adUnitPath":"/1/unit","adSizes":["320x50","300x250","728x90","970x250"]},""" +
            """"prebidConfig":{"placementId":"p","adSizes":["320x50","300x250","728x90","970x250"]},""" +
            """"targeting":{"position":"top"}}"""
        return Json { ignoreUnknownKeys = true }.decodeFromString(RemoteAdUnitConfig.serializer(), json)
    }

    private val mapping = """[
        {"minWidthDp":0,"googleAdSizes":["320x50","300x250"],"prebidAdSizes":["320x50","300x250"]},
        {"minWidthDp":970,"minHeightDp":600,"googleAdSizes":["970x250","800x250","728x90"],"prebidAdSizes":["970x250","800x250","728x90"]},
        {"minWidthDp":728,"googleAdSizes":["800x250","728x90"],"prebidAdSizes":["800x250","728x90"]}
    ]"""

    @Test fun `absent, empty or not an array is off`() {
        assertEquals(emptyList<RemoteSizeRule>(), parse(null).config.sizeMapping)
        assertEquals(emptyList<RemoteSizeRule>(), parse("[]").config.sizeMapping)
        assertEquals(emptyList<RemoteSizeRule>(), parse("\"x\"").config.sizeMapping)
    }

    @Test fun `parsed rules are sorted descending`() =
        assertEquals(listOf(970, 728, 0), parse(mapping).config.sizeMapping.map { it.minWidthDp })

    @Test fun `malformed rules and sizes are dropped, not fatal`() {
        val config = parse(
            """[
            {"minWidthDp":-1,"googleAdSizes":["320x50"]},
            {"minWidthDp":1.5,"googleAdSizes":["320x50"]},
            {"minWidthDp":"700","googleAdSizes":["320x50"]},
            {"minWidthDp":500,"googleAdSizes":["0x50","abc",7],"prebidAdSizes":[]},
            {"minWidthDp":450,"minHeightDp":"tall","googleAdSizes":["320x50"]},
            {"minWidthDp":440,"minHeightDp":0,"googleAdSizes":["320x50"]},
            {"minWidthDp":430,"minHeightDp":-5,"googleAdSizes":["320x50"]},
            {"minWidthDp":420,"minHeightDp":600.5,"googleAdSizes":["320x50"]},
            {"minWidthDp":410,"minHeightDp":600,"googleAdSizes":["728x90"]},
            {"minWidthDp":400,"minHeightDp":null,"googleAdSizes":["320x50","bad","320x50.5","-1x50"," 320x50"]},
            42
            ]""",
        )
        assertEquals(
            listOf(
                RemoteSizeRule(410, 600, sizes("728x90"), emptyList()),
                RemoteSizeRule(400, null, sizes("320x50"), emptyList()),
            ),
            config.config.sizeMapping,
        )
        assertEquals("/1/unit", config.gamConfig.adUnitPath)
    }

    // --- The banner ---

    private lateinit var activity: Activity
    private lateinit var banner: AudienzzRemoteBannerView
    private val callbacks = mutableListOf<(AdManagerAdRequest, AudienzzResultCode?) -> Unit>()

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        banner = AudienzzRemoteBannerView(activity, "sm")
        activity.setContentView(banner)
        mockkConstructor(AudienzzAdViewHandler::class)
        every { anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any()) } answers {
            callbacks += arg<(AdManagerAdRequest, AudienzzResultCode?) -> Unit>(3)
        }
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
    }

    @After fun cleanup() {
        banner.destroy()
        unmockkAll()
    }

    private fun create(config: RemoteAdUnitConfig): AdManagerAdView? {
        AudienzzRemoteBannerView::class.java
            .getDeclaredMethod("createAdFromConfig", RemoteAdUnitConfig::class.java)
            .apply { isAccessible = true }
            .invoke(banner, config)
        return banner.getChildAt(0) as? AdManagerAdView
    }

    private fun prebidSizes(): List<String> {
        val unit = AudienzzRemoteBannerView::class.java.getDeclaredField("adUnit")
            .apply { isAccessible = true }
            .get(banner) as AudienzzBannerAdUnit
        val prebid = AudienzzBannerAdUnit::class.java.getDeclaredField("adUnit")
            .apply { isAccessible = true }
            .get(unit) as BannerAdUnit
        return prebid.configuration.sizes.map { "${it.width}x${it.height}" }
    }

    private fun slotTargeting(): Map<String, Set<String>> =
        (
            AudienzzRemoteBannerView::class.java.getDeclaredField("slotTargeting")
                .apply { isAccessible = true }
                .get(banner) as SlotTargeting
            ).effective()

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `mapping without fit filter uses the matched rule`() {
        val google = create(parse(mapping))!!
        assertEquals(listOf(AdSize(300, 250), AdSize(320, 50)), google.adSizes!!.toList())
        assertEquals(listOf("300x250", "320x50"), prebidSizes().sorted())
        assertEquals(setOf("0"), slotTargeting()[AudienzzRemoteBannerView.SIZE_MAPPING_KEY])
        assertEquals(setOf("390"), slotTargeting()["au_bp"])
        assertEquals(setOf("top"), slotTargeting()["position"])
    }

    @Config(qualifiers = "w1180dp-h820dp")
    @Test fun `tablet landscape picks the widest rule`() {
        val google = create(parse(mapping))!!
        assertEquals(listOf(AdSize(970, 250), AdSize(800, 250), AdSize(728, 90)), google.adSizes!!.toList())
        assertEquals(setOf("970"), slotTargeting()["au_sm"])
        assertEquals(setOf("1180"), slotTargeting()["au_bp"])
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `no rule matches uses the top-level lists and sends no au_sm`() {
        val google = create(parse("""[{"minWidthDp":728,"googleAdSizes":["728x90"]}]"""))!!
        assertEquals(4, google.adSizes!!.size)
        assertEquals(4, prebidSizes().size)
        assertNull(slotTargeting()["au_sm"])
        assertEquals(setOf("390"), slotTargeting()["au_bp"])
    }

    @Config(qualifiers = "w820dp-h1180dp")
    @Test fun `fit filter runs on the chosen rule`() {
        // Rule 728 gives 800x250 + 728x90; maxHeightRatio 0.2 of 1180 = 236 drops 800x250.
        val google = create(parse(mapping, """{"maxHeightRatio":0.2}"""))!!
        assertEquals(listOf(AdSize(728, 90)), google.adSizes!!.toList())
        assertEquals(listOf("728x90"), prebidSizes())
        assertEquals(setOf("728"), slotTargeting()["au_sm"])
        assertEquals(setOf("820"), slotTargeting()["au_bp"])
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `rule with empty prebid list serves GAM only`() {
        val google = create(parse("""[{"minWidthDp":0,"googleAdSizes":["320x50"],"prebidAdSizes":[]}]"""))!!
        assertEquals(listOf(AdSize(320, 50)), google.adSizes!!.toList())
        val handler = AudienzzRemoteBannerView::class.java.getDeclaredField("adViewHandler")
            .apply { isAccessible = true }.get(banner) as AudienzzAdViewHandler
        assertEquals(false, handler.headerBiddingEnabled)
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `rule with empty GAM list sends no request`() {
        assertNull(create(parse("""[{"minWidthDp":0,"prebidAdSizes":["320x50"]}]""")))
        assertEquals(0, callbacks.size)
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `off sends neither au_sm nor au_bp`() {
        create(parse(null))
        assertNull(slotTargeting()["au_sm"])
        assertNull(slotTargeting()["au_bp"])
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `rotation that switches the rule rebuilds exactly once`() {
        val config = parse(mapping)
        create(config)
        assertEquals(1, callbacks.size)
        assertEquals(0, banner.fitSizes!!.ruleMinWidthDp)

        RuntimeEnvironment.setQualifiers("w1180dp-h820dp")
        relayout()

        callbacks[0](mockk(relaxed = true), null)
        shadowOf(Looper.getMainLooper()).idle()
        // Robolectric's own layout pass falls back to the old window; lay out at the new one again.
        relayout()
        assertEquals(2, callbacks.size)
        assertEquals(970, banner.fitSizes!!.ruleMinWidthDp)
        assertEquals(setOf("970"), slotTargeting()["au_sm"])

        // The rebuilt banner matches the new window: its next load goes ahead, no second rebuild.
        val changed = AudienzzRemoteBannerView::class.java.getDeclaredMethod(
            "fitChanged",
            RemoteAdUnitConfig::class.java,
            AudienzzRemoteBannerView.FitResult::class.java,
        ).apply { isAccessible = true }.invoke(banner, config, banner.fitSizes) as Boolean
        assertEquals(false, changed)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, callbacks.size)
    }

    private val tabletOnly = """[
        {"minWidthDp":0,"prebidAdSizes":["320x50"]},
        {"minWidthDp":970,"googleAdSizes":["970x250"],"prebidAdSizes":["970x250"]}
    ]"""

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `a slot where nothing fitted is built once the space allows a size`() {
        val errors = mutableListOf<LoadAdError>()
        banner.setAdListener(object : AdListener() {
            override fun onAdFailedToLoad(error: LoadAdError) { errors += error }
        })
        assertNull(create(parse(tabletOnly)))
        assertEquals(1, errors.size)
        assertEquals(0, callbacks.size)

        // Nothing else would measure the slot again: there is no banner, so no refresh.
        RuntimeEnvironment.setQualifiers("w1180dp-h820dp")
        relayout()
        shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, callbacks.size)
        assertEquals(970, banner.fitSizes!!.ruleMinWidthDp)
        assertEquals(1, errors.size)
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `a resize after which still nothing fits stays quiet`() {
        val errors = mutableListOf<LoadAdError>()
        banner.setAdListener(object : AdListener() {
            override fun onAdFailedToLoad(error: LoadAdError) { errors += error }
        })
        create(parse(tabletOnly))
        RuntimeEnvironment.setQualifiers("w852dp-h393dp")
        relayout()
        shadowOf(Looper.getMainLooper()).idle()

        assertNull(banner.getChildAt(0))
        assertEquals(0, callbacks.size)
        assertEquals(1, errors.size)
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `a destroyed slot is not built on a later resize`() {
        create(parse(tabletOnly))
        banner.destroy()
        RuntimeEnvironment.setQualifiers("w1180dp-h820dp")
        relayout()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(0, callbacks.size)
    }

    @Config(qualifiers = "w1180dp-h820dp")
    @Test fun `a slot that took the creative's width is measured by the window`() {
        val density = activity.resources.displayMetrics.density
        // 300 dp is 787.5 px at 2.625x: the slot's rounded dp width (299) is not the creative's.
        val creativePx = (300 * density).toInt()
        banner.layoutParams = android.widget.FrameLayout.LayoutParams(creativePx, 250)
        relayout()
        val measure = AudienzzRemoteBannerView::class.java
            .getDeclaredMethod("measureSpace", Integer::class.java)
            .apply { isAccessible = true }
        val own = measure.invoke(banner, null) as SizeFitFilter.Space
        val ignoring = measure.invoke(banner, creativePx + 1) as SizeFitFilter.Space
        assertEquals((creativePx / density).toInt(), own.widthDp)
        assertEquals(true, ignoring.widthDp > 900)
    }

    private fun relayout() {
        activity.window.decorView.apply {
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.widthPixels, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(resources.displayMetrics.heightPixels, android.view.View.MeasureSpec.EXACTLY),
            )
            layout(0, 0, resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels)
        }
    }
}
