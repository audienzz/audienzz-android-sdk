package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.api.config.RemoteConfig
import org.audienzz.mobile.api.config.RemoteGamConfig
import org.audienzz.mobile.api.config.RemotePrebidConfig
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.manager.RemoteConfigManager
import org.audienzz.mobile.original.AudienzzInterstitialAdHandler
import org.audienzz.mobile.util.AppForegroundMonitor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** The remote interstitial hands its slot key-values to every ad unit a load builds. */
@RunWith(RobolectricTestRunner::class)
class RemoteInterstitialSlotTargetingTest {

    private lateinit var owner: AudienzzRemoteConfigInterstitial
    private val built = mutableListOf<AudienzzInterstitialAdUnit>()

    @Before fun setup() {
        AppForegroundMonitor.resetForTesting()
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val config = RemoteAdUnitConfig(
            1,
            RemoteConfig("interstitial"),
            RemoteGamConfig("/probe", emptyList()),
            RemotePrebidConfig("probe", listOf("320x480")),
            targetingJson = JsonObject(mapOf("position" to JsonPrimitive("interstitial_1"))),
        )
        val manager = mockk<RemoteConfigManager>()
        coEvery { manager.getAdUnitConfig(any()) } returns config
        mockkObject(MainComponent.Companion)
        every { MainComponent.remoteConfigManager } returns manager
        mockkConstructor(AudienzzInterstitialAdHandler::class)
        every {
            anyConstructed<AudienzzInterstitialAdHandler>().load(any(), any(), any(), any())
        } answers {}
        owner = AudienzzRemoteConfigInterstitial(activity, "probe", mockk(relaxed = true))
        owner.configDispatcher = Dispatchers.Main
        owner.onAdUnitBuilt = { built += it }
    }

    @After fun cleanup() {
        owner.destroy()
        AppForegroundMonitor.resetForTesting()
        unmockkAll()
    }

    @Test fun `keys set before the config arrives join the remote ones on the built ad unit`() {
        owner.addSlotTargeting("zone", "top")
        owner.prefetch()
        shadowOf(Looper.getMainLooper()).idle()

        val expected = mapOf("position" to setOf("interstitial_1"), "zone" to setOf("top"))
        assertEquals(expected, built.single().getSlotTargeting())

        owner.setSlotTargeting(mapOf("position" to listOf("override")))
        assertEquals(
            "the app's value is added, not swapped in",
            mapOf("position" to setOf("interstitial_1", "override")),
            built.single().getSlotTargeting(),
        )
    }
}
