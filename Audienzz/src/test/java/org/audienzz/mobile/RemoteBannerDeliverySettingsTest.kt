package org.audienzz.mobile

import android.app.Activity
import android.os.Looper
import io.mockk.*
import org.audienzz.mobile.api.config.*
import org.audienzz.mobile.di.MainComponent
import org.audienzz.mobile.manager.RemoteConfigManager
import org.audienzz.mobile.original.AudienzzAdViewHandler
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * Lazy loading and the prefetch margin of a remote-config banner are backend-driven only: the ad
 * config's `lazyLoad` and `prefetchDistanceDp`, else the SDK defaults. There is no publisher
 * override, so one placement behaves the same in every app and on every platform.
 */
@RunWith(RobolectricTestRunner::class)
class RemoteBannerDeliverySettingsTest {

    private lateinit var activity: Activity
    private var loadedLazy: Boolean? = null
    private var loadedMargin: Int? = null

    private fun config(
        lazyLoad: Boolean? = null,
        prefetchDp: Int? = null,
        refreshSeconds: Int? = null,
        clearDp: Int? = null,
        returnMinSeconds: Int? = null,
        returnDp: Int? = null,
        scrollAware: Boolean? = null,
        minDwellMs: Int? = null,
    ) = RemoteAdUnitConfig(
        1,
        RemoteConfig(
            adType = "banner",
            refreshTimeSeconds = refreshSeconds,
            prefetchDistanceDp = prefetchDp,
            lazyLoad = lazyLoad,
            clearDistanceDpJson = clearDp?.let { kotlinx.serialization.json.JsonPrimitive(it) },
            refreshOnReturnMinSecondsJson = returnMinSeconds?.let { kotlinx.serialization.json.JsonPrimitive(it) },
            refreshOnReturnDistanceDpJson = returnDp?.let { kotlinx.serialization.json.JsonPrimitive(it) },
            scrollAwareLoading = scrollAware,
            scrollMinDwellMs = minDwellMs,
        ),
        RemoteGamConfig("/1234/unit", listOf("320x50")),
        RemotePrebidConfig("placement", listOf("320x50")),
    )

    private fun seed(config: RemoteAdUnitConfig) {
        val manager = mockk<RemoteConfigManager>()
        coEvery { manager.getAdUnitConfig(any()) } returns config
        mockkObject(MainComponent.Companion)
        every { MainComponent.remoteConfigManager } returns manager
    }

    @Before fun setup() {
        activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        loadedLazy = null
        loadedMargin = null
        mockkConstructor(AudienzzAdViewHandler::class)
        every {
            anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any())
        } answers {
            loadedLazy = firstArg()
            loadedMargin = secondArg()
        }
        every { anyConstructed<AudienzzAdViewHandler>().enableSmartRefresh() } just Runs
    }

    @After fun cleanup() = unmockkAll()

    private fun view(adConfigId: String = "remote-banner") =
        AudienzzRemoteBannerView(activity, adConfigId)

    /**
     * The config fetch hops to [Dispatchers.IO] before resuming on the main looper, so idling once
     * is not enough — pump until the handler has been driven, with a bound so a genuine failure
     * fails the assertion rather than hanging.
     */
    private fun pump(maxMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + maxMs
        while (System.currentTimeMillis() < deadline && loadedLazy == null) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    // region Resolution precedence

    @Test fun `an ad config that says nothing gets the sdk defaults`() {
        val v = view()
        assertTrue(
            "remote-config banners wait for the viewport unless something asks otherwise",
            v.resolveLazyLoad(config()),
        )
        assertEquals("null prefetchDistanceDp means 200 dp, as in every released SDK", 200, v.resolvePrefetchMarginDp(config()))
    }

    @Test fun `the ad config overrides the sdk defaults`() {
        val v = view()
        assertFalse(v.resolveLazyLoad(config(lazyLoad = false)))
        assertEquals(600, v.resolvePrefetchMarginDp(config(prefetchDp = 600)))
    }

    // endregion

    // region The resolved values reach the handler

    @Test fun `an unconfigured placement waits for the viewport`() {
        seed(config())
        view().loadAd()
        pump()
        assertEquals(true, loadedLazy)
        assertEquals(200, loadedMargin)
    }

    @Test fun `an explicitly eager placement reaches the handler eagerly`() {
        seed(config(lazyLoad = false))
        view().loadAd()
        pump()
        assertEquals(false, loadedLazy)
    }

    @Test fun `the ad config reaches the handler`() {
        seed(config(lazyLoad = true, prefetchDp = 600))
        view().loadAd()
        pump()
        assertEquals(true, loadedLazy)
        assertEquals(600, loadedMargin)
    }

    @Test fun `backend refresh seconds reach the actual ad unit and missing means no refresh`() {
        for ((seconds, expected) in listOf(null to 0L, 10 to 10_000L, 17 to 17_000L, 5 to 5_000L, 600 to 600_000L, 0 to 0L, -1 to 0L)) {
            loadedLazy = null
            seed(config(refreshSeconds = seconds))
            val remote = view()
            remote.loadAd()
            pump()
            assertEquals("the configured banner must reach the handler", true, loadedLazy)
            val unit = AudienzzRemoteBannerView::class.java.getDeclaredField("adUnit")
                .apply { isAccessible = true }.get(remote) as AudienzzAdUnit
            assertEquals("backend refreshTimeSeconds=$seconds", expected, unit.audienzzRefreshIntervalMillis)
            remote.destroy()
        }
    }

    // endregion

    // region Scroll-aware loading (backend only, off by default)

    @Test fun `scroll-aware loading is off unless the ad config turns it on`() {
        val v = view()
        assertFalse(v.resolveScrollAwareLoading(config()))
        assertTrue(v.resolveScrollAwareLoading(config(scrollAware = true)))
        assertEquals(1_000L, v.resolveScrollMinDwellMillis(config()))
        assertEquals(1_500L, v.resolveScrollMinDwellMillis(config(minDwellMs = 1_500)))
        assertEquals("a non-positive dwell falls back", 1_000L, v.resolveScrollMinDwellMillis(config(minDwellMs = 0)))
    }

    @Test fun `scroll-aware settings reach the handler before it loads`() {
        seed(config(scrollAware = true, minDwellMs = 800))
        view().loadAd()
        pump()
        verifyOrder {
            anyConstructed<AudienzzAdViewHandler>().scrollAwareLoading = true
            anyConstructed<AudienzzAdViewHandler>().scrollMinDwellMillis = 800L
            anyConstructed<AudienzzAdViewHandler>().load(any(), any(), any(), any())
        }
    }

    @Test fun `scroll-aware fields decode from the remote payload`() {
        val json = """
            {"id":1,
             "config":{"adType":"banner","scrollAwareLoading":true,"scrollMinDwellMs":1200},
             "gamConfig":{"adUnitPath":"/1234/unit","adSizes":["320x50"]},
             "prebidConfig":{"placementId":"placement","adSizes":["320x50"]}}
        """.trimIndent()
        val decoded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString(RemoteAdUnitConfig.serializer(), json)
        assertEquals(true, decoded.config.scrollAwareLoading)
        assertEquals(1200, decoded.config.scrollMinDwellMs)
    }

    // endregion

    @Test fun `lazyLoad decodes from the remote payload`() {
        val json = """
            {"id":1,
             "config":{"adType":"banner","lazyLoad":true,"prefetchDistanceDp":600},
             "gamConfig":{"adUnitPath":"/1234/unit","adSizes":["320x50"]},
             "prebidConfig":{"placementId":"placement","adSizes":["320x50"]}}
        """.trimIndent()
        val decoded = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
            .decodeFromString(RemoteAdUnitConfig.serializer(), json)
        assertEquals(true, decoded.config.lazyLoad)
        assertEquals(600, decoded.config.prefetchDistanceDp)
    }

    // region Slot clear / refresh on return

    @Test fun `nothing configured means no distance-driven behaviour`() {
        assertNull(view().resolveSlotDistanceSettings(config(prefetchDp = 700)))
    }

    @Test fun `the full Le Temps style config resolves as configured`() {
        val settings = view().resolveSlotDistanceSettings(
            config(prefetchDp = 700, clearDp = 2000, returnMinSeconds = 10, returnDp = 0),
        )
        assertEquals(AudienzzRemoteBannerView.SlotDistanceSettings(2000, 10, 0), settings)
    }

    @Test fun `the return distance defaults to the effective prefetch distance`() {
        val v = view()
        assertEquals(700, v.resolveSlotDistanceSettings(config(prefetchDp = 700, returnMinSeconds = 5))?.refreshOnReturnDistanceDp)
        assertEquals(200, v.resolveSlotDistanceSettings(config(returnMinSeconds = 5))?.refreshOnReturnDistanceDp)
        assertEquals(
            "an explicit 0 turns prefetch off",
            0,
            v.resolveSlotDistanceSettings(config(prefetchDp = 0, returnMinSeconds = 5))?.refreshOnReturnDistanceDp,
        )
        assertNull(
            "no return distance without refreshOnReturnMinSeconds",
            v.resolveSlotDistanceSettings(config(prefetchDp = 200, clearDp = 1000, returnDp = 50))?.refreshOnReturnDistanceDp,
        )
    }

    @Test fun `an invalid clear distance is ignored`() {
        val v = view()
        assertNull("not beyond the prefetch distance", v.resolveSlotDistanceSettings(config(prefetchDp = 700, clearDp = 700)))
        assertEquals(
            "not beyond the return distance, refresh on return still applies",
            AudienzzRemoteBannerView.SlotDistanceSettings(null, 10, 900),
            v.resolveSlotDistanceSettings(config(prefetchDp = 200, clearDp = 800, returnMinSeconds = 10, returnDp = 900)),
        )
        assertNull("needs lazy loading", v.resolveSlotDistanceSettings(config(lazyLoad = false, clearDp = 2000)))
        assertEquals(
            "refresh on return works without lazy loading",
            10,
            v.resolveSlotDistanceSettings(config(lazyLoad = false, returnMinSeconds = 10))?.refreshOnReturnMinSeconds,
        )
    }

    @Test fun `gallery slots never use distance-driven behaviour`() {
        val v = view().apply { galleryMode = true }
        assertNull(v.resolveSlotDistanceSettings(config(prefetchDp = 200, clearDp = 2000, returnMinSeconds = 10)))
    }

    @Test fun `the new fields decode leniently`() {
        fun decode(fields: String) = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }.decodeFromString(
            RemoteAdUnitConfig.serializer(),
            """{"id":1,"config":{"adType":"banner"$fields},
               "gamConfig":{"adUnitPath":"/1234/unit","adSizes":["320x50"]},
               "prebidConfig":{"placementId":"placement","adSizes":["320x50"]}}""",
        ).config
        val ok = decode(""","clearDistanceDp":2000,"refreshOnReturnMinSeconds":10,"refreshOnReturnDistanceDp":0""")
        assertEquals(2000, ok.clearDistanceDp)
        assertEquals(10, ok.refreshOnReturnMinSeconds)
        assertEquals(0, ok.refreshOnReturnDistanceDp)
        val off = decode(""","clearDistanceDp":null,"refreshOnReturnMinSeconds":"10","refreshOnReturnDistanceDp":-1""")
        assertNull(off.clearDistanceDp)
        assertNull(off.refreshOnReturnMinSeconds)
        assertNull(off.refreshOnReturnDistanceDp)
        assertNull(decode("").clearDistanceDp)
        assertEquals("a fractional value is not a distance", null, decode(""","clearDistanceDp":2000.5""").clearDistanceDp)
    }

    // endregion
}
