package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerAdView
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteConfig
import org.audienzz.mobile.api.config.RemoteGamConfig
import org.audienzz.mobile.api.config.RemotePrebidConfig
import org.audienzz.mobile.api.config.mediationEnabled
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.manager.RemoteConfigManager
import org.audienzz.mobile.mediation.AudienzzBannerMediationPartner
import org.audienzz.mobile.mediation.AudienzzMediationSlot
import org.audienzz.mobile.mediation.AudienzzMediationSlotBinding
import org.audienzz.mobile.mediation.MediationPartners
import org.audienzz.mobile.original.AudienzzAdViewHandler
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

/**
 * Optional mediation partners (com.audienzz:sdk-teads) on the remote banner: the slot key-value,
 * the ad config switch, request decoration, sizing to the partner's creative, and release.
 */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerMediationTest {

    private class FakeBinding : AudienzzMediationSlotBinding {
        var decorations = 0
        var released = false
        override fun decorate(builder: AdManagerAdRequest.Builder) {
            decorations++
            builder.addCustomTargeting("fake_partner", "decorated")
        }
        override fun release() { released = true }
    }

    private class FakePartner : AudienzzBannerMediationPartner {
        override val name = "teads"
        override val adapterClassNames = setOf("tv.teads.adapter.admob.TeadsAdapter")
        val slots = mutableListOf<AudienzzMediationSlot>()
        val bindings = mutableListOf<FakeBinding>()
        override fun attach(slot: AudienzzMediationSlot): AudienzzMediationSlotBinding {
            slots += slot
            return FakeBinding().also { bindings += it }
        }
    }

    private lateinit var activity: Activity
    private lateinit var partner: FakePartner
    private var loaded = false

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        loaded = false
        partner = FakePartner()
        MediationPartners.lookup = { listOf(partner) }
        mockkConstructor(AudienzzAdViewHandler::class)
        every {
            anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any())
        } answers { loaded = true }
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
    }

    @After fun cleanup() {
        MediationPartners.resetForTest()
        unmockkAll()
    }

    private fun serve(mediation: JsonElement? = null) {
        val config = RemoteAdUnitConfig(
            1,
            RemoteConfig(adType = "banner"),
            RemoteGamConfig("/1234/unit", listOf("300x250")),
            RemotePrebidConfig("placement", listOf("300x250")),
            mediationJson = mediation,
        )
        val manager = mockk<RemoteConfigManager>()
        coEvery { manager.getAdUnitConfig(any()) } returns config
        mockkObject(MainComponent.Companion)
        every { MainComponent.remoteConfigManager } returns manager
    }

    private fun pump(maxMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline && !loaded) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun <T> AudienzzRemoteBannerView.field(name: String): T {
        val field = AudienzzRemoteBannerView::class.java.getDeclaredField(name)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(this) as T
    }

    private fun loadedBanner(): AudienzzRemoteBannerView {
        val view = AudienzzRemoteBannerView(activity, "remote-banner")
        view.loadAd()
        pump()
        assertTrue(loaded)
        return view
    }

    @Test fun `a linked partner is on by default - slot key, attach, and every request decorated`() {
        serve()
        val view = loadedBanner()

        assertEquals(setOf("1"), view.field<AudienzzAdUnit>("adUnit").getSlotTargeting()["au_teads"])
        assertEquals(1, partner.slots.size)
        assertEquals("/1234/unit", partner.slots.single().adUnitPath)

        val handler = view.field<AudienzzAdViewHandler>("adViewHandler")
        val builder = AdManagerAdRequest.Builder()
        handler.requestDecorator!!.invoke(builder)
        handler.requestDecorator!!.invoke(builder)
        assertEquals(2, partner.bindings.single().decorations)
        assertEquals("decorated", builder.build().customTargeting.getString("fake_partner"))
        view.destroy()
    }

    @Test fun `the ad config switches a partner off for its slot`() {
        serve(JsonObject(mapOf("teads" to JsonObject(mapOf("enabled" to JsonPrimitive(false))))))
        val view = loadedBanner()

        assertNull(view.field<AudienzzAdUnit>("adUnit").getSlotTargeting()["au_teads"])
        assertTrue(partner.slots.isEmpty())
        assertNull(view.field<AudienzzAdViewHandler>("adViewHandler").requestDecorator)
        view.destroy()
    }

    @Test fun `the slot follows the partner creative and gives its size back after another fill`() {
        serve()
        val view = loadedBanner()
        val sizes = mutableListOf<AdSize>()
        view.onAdSizeChanged = { sizes += it }
        val density = activity.resources.displayMetrics.density
        val widthPx = (360 * density).toInt()
        view.layout(0, 0, widthPx, (250 * density).toInt())

        val ad = view.field<AdManagerAdView>("adView")
        val before = ad.layoutParams.width to ad.layoutParams.height
        partner.slots.single().resizeToRatio { it * 9 / 16 }

        assertEquals(FrameLayout.LayoutParams.MATCH_PARENT, ad.layoutParams.width)
        assertEquals(widthPx * 9 / 16, ad.layoutParams.height)
        assertEquals(360, sizes.single().width)

        val onFill = AudienzzRemoteBannerView::class.java.getDeclaredMethod("onMediationFill")
        onFill.isAccessible = true
        // The fill of the request the partner sized counts as the partner's, whatever adapter
        // class name Google reports for the custom event.
        onFill.invoke(view)
        assertEquals(widthPx * 9 / 16, ad.layoutParams.height)

        // The next request is filled by another source: the ad view's own size again.
        val handler = view.field<AudienzzAdViewHandler>("adViewHandler")
        handler.requestDecorator!!.invoke(AdManagerAdRequest.Builder())
        onFill.invoke(view)
        assertEquals(before, ad.layoutParams.width to ad.layoutParams.height)
        view.destroy()
    }

    @Test fun `a companion view sits behind the ad and is replaced, destroy releases it`() {
        serve()
        val view = loadedBanner()
        val slot = partner.slots.single()
        val first = View(activity)
        val second = View(activity)
        slot.setCompanionView(first)
        slot.setCompanionView(second)

        assertNull(first.parent)
        assertSame(view, second.parent)
        assertEquals(0, view.indexOfChild(second))
        assertNotNull(view.field<AdManagerAdView>("adView").parent)

        view.destroy()
        assertTrue(partner.bindings.single().released)
    }

    @Test fun `no partner linked - no key and no decorator`() {
        MediationPartners.lookup = { emptyList() }
        serve()
        val view = loadedBanner()
        assertFalse(view.field<AudienzzAdUnit>("adUnit").getSlotTargeting().containsKey("au_teads"))
        assertNull(view.field<AudienzzAdViewHandler>("adViewHandler").requestDecorator)
        view.destroy()
    }

    @Test fun `mediation block is read leniently`() {
        fun config(mediation: JsonElement?) = RemoteAdUnitConfig(
            1,
            RemoteConfig(adType = "banner"),
            RemoteGamConfig("/1234/unit", listOf("300x250")),
            RemotePrebidConfig("placement", listOf("300x250")),
            mediationJson = mediation,
        )
        fun teads(value: JsonElement) =
            JsonObject(mapOf("teads" to JsonObject(mapOf("enabled" to value))))

        assertNull(config(null).mediationEnabled("teads"))
        assertNull(config(JsonPrimitive("on")).mediationEnabled("teads"))
        assertNull(config(teads(JsonPrimitive("false"))).mediationEnabled("teads"))
        assertEquals(false, config(teads(JsonPrimitive(false))).mediationEnabled("teads"))
        assertEquals(true, config(teads(JsonPrimitive(true))).mediationEnabled("teads"))
        assertNull(config(teads(JsonPrimitive(false))).mediationEnabled("meta"))
    }
}
