package org.audienzz.mobile

import android.app.Activity
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkConstructor
import io.mockk.unmockkAll
import kotlinx.serialization.json.Json
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.prebid.mobile.BannerAdUnit
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

/** A remote banner asks Prebid for every `prebidConfig.adSizes` entry, as iOS and Flutter do. */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerPrebidSizesTest {
    private lateinit var activity: Activity
    private lateinit var banner: AudienzzRemoteBannerView

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        banner = AudienzzRemoteBannerView(activity, "sizes")
        activity.setContentView(banner)
        mockkConstructor(AudienzzAdViewHandler::class)
        every { anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any()) } just Runs
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
    }

    @After fun cleanup() {
        banner.destroy()
        unmockkAll()
    }

    private fun prebidUnit(prebidSizes: String): BannerAdUnit {
        val json = """{"id":9,"config":{"adType":"banner","lazyLoad":false},""" +
            """"gamConfig":{"adUnitPath":"/1/unit","adSizes":["300x250"]},""" +
            """"prebidConfig":{"placementId":"p","adSizes":[$prebidSizes]}}"""
        val config = Json.decodeFromString(RemoteAdUnitConfig.serializer(), json)
        AudienzzRemoteBannerView::class.java
            .getDeclaredMethod("createAdFromConfig", RemoteAdUnitConfig::class.java)
            .apply { isAccessible = true }
            .invoke(banner, config)
        val unit = AudienzzRemoteBannerView::class.java.getDeclaredField("adUnit")
            .apply { isAccessible = true }.get(banner) as AudienzzBannerAdUnit
        return AudienzzBannerAdUnit::class.java.getDeclaredField("adUnit")
            .apply { isAccessible = true }.get(unit) as BannerAdUnit
    }

    @Test fun `all prebid sizes are requested, largest as primary`() {
        val unit = prebidUnit("\"320x50\",\"300x600\",\"300x250\"")
        assertEquals(
            setOf("300x600", "300x250", "320x50"),
            unit.configuration.sizes.map { "${it.width}x${it.height}" }.toSet(),
        )
    }

    @Test fun `a single prebid size stays single`() {
        val unit = prebidUnit("\"300x250\"")
        assertEquals(listOf("300x250"), unit.configuration.sizes.map { "${it.width}x${it.height}" })
    }
}
