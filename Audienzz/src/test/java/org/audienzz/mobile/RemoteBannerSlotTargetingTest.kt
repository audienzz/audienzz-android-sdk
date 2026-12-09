package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteConfig
import org.audienzz.mobile.api.config.RemoteGamConfig
import org.audienzz.mobile.api.config.RemotePrebidConfig
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.manager.RemoteConfigManager
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The ad config's `targeting` and the publisher's slot calls reach the remote banner's ad unit. */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerSlotTargetingTest {

    private lateinit var activity: Activity
    private var loaded = false

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        loaded = false
        mockkConstructor(AudienzzAdViewHandler::class)
        every {
            anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any())
        } answers { loaded = true }
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
        val targeting = JsonObject(
            mapOf(
                "position" to JsonPrimitive("wideboard_3"),
                "zone" to JsonArray(listOf(JsonPrimitive("a"), JsonPrimitive("b"))),
            ),
        )
        val config = RemoteAdUnitConfig(
            1,
            RemoteConfig(adType = "banner"),
            RemoteGamConfig("/1234/unit", listOf("320x50")),
            RemotePrebidConfig("placement", listOf("320x50")),
            targetingJson = targeting,
        )
        val manager = mockk<RemoteConfigManager>()
        coEvery { manager.getAdUnitConfig(any()) } returns config
        mockkObject(MainComponent.Companion)
        every { MainComponent.remoteConfigManager } returns manager
    }

    @After fun cleanup() = unmockkAll()

    private fun pump(maxMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline && !loaded) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun AudienzzRemoteBannerView.adUnit(): AudienzzAdUnit {
        val field = AudienzzRemoteBannerView::class.java.getDeclaredField("adUnit")
        field.isAccessible = true
        return field.get(this) as AudienzzAdUnit
    }

    @Test fun `remote layer plus publisher calls made before and after the config arrives`() {
        val view = AudienzzRemoteBannerView(activity, "remote-banner")
        view.addSlotTargeting("position", "publisher")
        view.loadAd()
        pump()
        assertTrue(loaded)
        view.addSlotTargeting("extra", setOf("x"))

        val expected = mapOf(
            "extra" to setOf("x"),
            "position" to setOf("publisher", "wideboard_3"),
            "zone" to setOf("a", "b"),
        )
        assertEquals(expected, view.getSlotTargeting())
        assertEquals(expected, view.adUnit().getSlotTargeting())

        view.setSlotTargeting(mapOf("position" to listOf("declarative")))
        assertEquals(
            mapOf("position" to setOf("declarative", "wideboard_3"), "zone" to setOf("a", "b")),
            view.adUnit().getSlotTargeting(),
        )

        view.clearSlotTargeting()
        val remoteOnly = mapOf("position" to setOf("wideboard_3"), "zone" to setOf("a", "b"))
        assertEquals(remoteOnly, view.adUnit().getSlotTargeting())
        view.destroy()
    }
}
