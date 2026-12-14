package org.audienzz.mobile

import android.app.Activity
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.RemoteAdSize
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteFitFilter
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
import org.robolectric.annotation.Config

/** `config.fitFilter`: only the configured sizes that fit the slot are requested. */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerFitFilterTest {

    private val candidates = listOf("320x50", "300x250", "728x90", "800x250", "970x250").map {
        val (w, h) = it.split("x").map(String::toInt)
        RemoteAdSize(w, h)
    }
    private val standard = RemoteFitFilter(maxHeightRatio = 0.35, minWidthRatio = 0.5)

    private fun fit(width: Int, height: Int, settings: RemoteFitFilter? = standard) =
        SizeFitFilter.filter(candidates, settings, SizeFitFilter.Space(width, height))
            .map { "${it.width}x${it.height}" }

    // --- The filter (acceptance table of the ticket) ---

    @Test fun `iPhone portrait`() = assertEquals(listOf("320x50", "300x250"), fit(393, 852))

    @Test fun `phone landscape keeps only the leaderboard`() =
        assertEquals(listOf("728x90"), fit(852, 393))

    @Test fun `tablet portrait`() = assertEquals(listOf("728x90", "800x250"), fit(820, 1180))

    @Test fun `tablet landscape`() =
        assertEquals(listOf("728x90", "800x250", "970x250"), fit(1180, 820))

    @Test fun `min width keeps a small size that is the only fit`() {
        val sizes = SizeFitFilter.filter(
            listOf(RemoteAdSize(320, 50), RemoteAdSize(970, 250)),
            standard,
            SizeFitFilter.Space(800, 1000),
        )
        assertEquals(listOf(RemoteAdSize(320, 50)), sizes)
    }

    @Test fun `nothing fits`() = assertEquals(emptyList<String>(), fit(280, 852))

    @Test fun `without ratios only the width counts`() =
        assertEquals(listOf("320x50", "300x250"), fit(393, 300, RemoteFitFilter(null, null)))

    @Test fun `off or unmeasured leaves the list alone`() {
        assertEquals(5, fit(300, 500, settings = null).size)
        assertEquals(5, fit(0, 0).size)
    }

    @Test fun `breakpoint rounds down to ten`() {
        assertEquals("390", SizeFitFilter.breakpointValue(SizeFitFilter.Space(393, 852)))
        assertEquals("1180", SizeFitFilter.breakpointValue(SizeFitFilter.Space(1180, 820)))
    }

    // --- Config parsing ---

    private fun parse(fitFilter: String?): RemoteAdUnitConfig {
        val field = fitFilter?.let { ""","fitFilter":$it""" }.orEmpty()
        val json = """{"id":9,"config":{"adType":"banner","lazyLoad":false$field},""" +
            """"gamConfig":{"adUnitPath":"/1/unit","adSizes":["320x50","300x250","728x90","970x250"]},""" +
            """"prebidConfig":{"placementId":"p","adSizes":["320x50","300x250","728x90","970x250"]},""" +
            """"targeting":{"position":"top"}}"""
        return Json { ignoreUnknownKeys = true }.decodeFromString(RemoteAdUnitConfig.serializer(), json)
    }

    @Test fun `absent block is off`() = assertNull(parse(null).config.fitFilter)

    @Test fun `block is read`() =
        assertEquals(RemoteFitFilter(0.35, 0.5), parse("""{"maxHeightRatio":0.35,"minWidthRatio":0.5}""").config.fitFilter)

    @Test fun `out of range or malformed ratios are dropped, not fatal`() {
        assertEquals(
            RemoteFitFilter(null, null),
            parse("""{"maxHeightRatio":1.5,"minWidthRatio":"half"}""").config.fitFilter,
        )
        assertNull(parse("\"yes\"").config.fitFilter)
        assertEquals("/1/unit", parse("\"yes\"").gamConfig.adUnitPath)
    }

    // --- The banner ---

    private lateinit var activity: Activity
    private lateinit var banner: AudienzzRemoteBannerView

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        banner = AudienzzRemoteBannerView(activity, "fit")
        activity.setContentView(banner)
        mockkConstructor(AudienzzAdViewHandler::class)
        every { anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any()) } just Runs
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
    @Test fun `phone requests only fitting sizes`() {
        val google = create(parse("""{"maxHeightRatio":0.35,"minWidthRatio":0.5}"""))!!
        // GAM sizes go largest first, as before the filter.
        assertEquals(listOf(AdSize(300, 250), AdSize(320, 50)), google.adSizes!!.toList())
        assertEquals(listOf("300x250", "320x50"), prebidSizes().sorted())
        assertEquals(setOf("390"), slotTargeting()["au_bp"])
        assertEquals(setOf("top"), slotTargeting()["position"])
    }

    @Config(qualifiers = "w1180dp-h820dp")
    @Test fun `tablet requests the wide sizes`() {
        val google = create(parse("""{"maxHeightRatio":0.35,"minWidthRatio":0.5}"""))!!
        assertEquals(listOf(AdSize(970, 250), AdSize(728, 90)), google.adSizes!!.toList())
        assertEquals(listOf("728x90", "970x250"), prebidSizes().sorted())
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `off requests everything as before`() {
        val google = create(parse(null))!!
        assertEquals(4, google.adSizes!!.size)
        assertNull(slotTargeting()["au_bp"])
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `nothing fits builds no ad view`() {
        assertNull(create(parse("""{"maxHeightRatio":0.01}""")))
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `nothing fits is reported once as a failure, again after a banner was built`() {
        val errors = mutableListOf<LoadAdError>()
        banner.setAdListener(object : AdListener() {
            override fun onAdFailedToLoad(error: LoadAdError) { errors += error }
        })
        val none = parse("""{"maxHeightRatio":0.01}""")
        create(none)
        create(none)
        assertEquals(1, errors.size)
        assertEquals(AudienzzRemoteBannerView.NO_FITTING_SIZE_ERROR_CODE, errors[0].code)
        assertEquals(AudienzzRemoteBannerView.ERROR_DOMAIN, errors[0].domain)

        create(parse("""{"maxHeightRatio":0.35}"""))
        create(none)
        assertEquals(2, errors.size)
    }

    @Config(qualifiers = "w393dp-h852dp")
    @Test fun `a publisher cannot set the breakpoint key`() {
        create(parse("""{"maxHeightRatio":0.35}"""))
        banner.addSlotTargeting("au_bp", "1")
        assertEquals(setOf("390"), slotTargeting()["au_bp"])
    }
}
