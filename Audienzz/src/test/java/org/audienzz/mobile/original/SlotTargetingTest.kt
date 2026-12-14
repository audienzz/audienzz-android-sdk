package org.audienzz.mobile.original

import com.google.android.gms.ads.admanager.AdManagerAdRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verifyOrder
import kotlinx.serialization.json.Json
import org.audienzz.mobile.AudienzzAdUnit
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzTargetingParams
import org.audienzz.mobile.api.config.RemoteAdUnitConfig
import org.audienzz.mobile.screen.ScreenAdCoordinator
import org.audienzz.mobile.screen.screenAdCoordinatorOverride
import org.audienzz.mobile.targeting.AudienzzAdRequestContext
import org.audienzz.mobile.targeting.SlotTargeting
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.prebid.mobile.AdUnit
import org.prebid.mobile.OnCompleteListener
import org.prebid.mobile.TargetingParams
import org.robolectric.RobolectricTestRunner

/** Per-slot key-values: GAM layering, the Prebid keywords merge, and the remote `targeting` field. */
@RunWith(RobolectricTestRunner::class)
class SlotTargetingTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        explicitNulls = false
    }

    private val position = mapOf("position" to setOf("wideboard_3"))

    @Before fun setup() {
        AudienzzPrebidMobile.sdkInitializedOverride = true
        screenAdCoordinatorOverride = ScreenAdCoordinator().also { it.onScreenResumed("home") }
        AudienzzTargetingParams.clearGlobalTargeting()
    }

    @After fun cleanup() {
        AudienzzTargetingParams.clearGlobalTargeting()
        AudienzzPrebidMobile.sdkInitializedOverride = null
        screenAdCoordinatorOverride = null
        unmockkAll()
    }

    private fun keywords(ortb: String?): String =
        JSONObject(ortb!!).getJSONObject("app").getJSONObject("content").getString("keywords")

    private fun global(keywords: String) =
        """{"app":{"content":{"keywords":"$keywords"}},"source":{"schain":{}}}"""

    private fun merged(slot: Map<String, Set<String>>, globalOrtb: String?) =
        keywords(SlotTargeting.prebidOrtbConfig(slot, globalOrtb))

    private fun config(targeting: String?): RemoteAdUnitConfig {
        val targetingField = targeting?.let { ",\"targeting\":$it" }.orEmpty()
        val body = "{\"id\":1,\"config\":{\"adType\":\"banner\"}," +
            "\"gamConfig\":{\"adUnitPath\":\"/1/x\",\"adSizes\":[\"300x250\"]}," +
            "\"prebidConfig\":{\"placementId\":\"p\",\"adSizes\":[\"300x250\"]}" +
            targetingField + "}"
        return json.decodeFromString(body)
    }

    // Prebid keywords merge

    /**
     * The React Native and Flutter plugins call `setSlotTargeting(Map)` by reflection, so they still
     * build against SDKs without it. This is the shape they look up.
     */
    @Test fun `SDK-owned keys come only from the SDK layer`() {
        val slot = SlotTargeting()
        slot.setRemote(mapOf("au_bp" to listOf("1"), "position" to listOf("top")))
        slot.set("au_sm", listOf("2"))
        assertNull(slot.effective()["au_bp"])
        assertNull(slot.effective()["au_sm"])
        assertEquals(setOf("top"), slot.effective()["position"])
        slot.setSdk(mapOf("au_bp" to "390", "au_sm" to "0", "other" to "x"))
        assertEquals(setOf("390"), slot.effective()["au_bp"])
        assertEquals(setOf("0"), slot.effective()["au_sm"])
        assertNull(slot.effective()["other"])
        slot.setSdk(emptyMap())
        assertNull(slot.effective()["au_bp"])
    }

    @Test fun `a global SDK-owned key is dropped from the keywords`() {
        assertEquals(
            "department=accueil,position=wideboard_3",
            merged(position, global("au_bp=9999,department=accueil")),
        )
    }

    @Test fun `the bridges can reach setSlotTargeting by reflection`() {
        listOf(
            org.audienzz.mobile.AudienzzAdUnit::class.java,
            org.audienzz.mobile.AudienzzRemoteBannerView::class.java,
            org.audienzz.mobile.AudienzzRemoteConfigInterstitial::class.java,
        ).forEach { type ->
            assertTrue(
                type.name,
                type.methods.any {
                    it.name == "setSlotTargeting" && it.parameterTypes.size == 1 &&
                        it.parameterTypes[0].isAssignableFrom(Map::class.java)
                },
            )
        }
        val unit = org.audienzz.mobile.AudienzzBannerAdUnit("", 320, 50)
        unit.javaClass.methods.first { it.name == "setSlotTargeting" }
            .invoke(unit, mapOf("position" to listOf("wideboard_3")))
        assertEquals(position, unit.getSlotTargeting())
    }

    /**
     * What Prebid itself puts on the wire: its own request model, given the global config the SDK
     * builds and the ad unit's slot config, keeps the schain and sends the combined keywords.
     */
    @Test fun `Prebid's own bid request carries the combined keywords and keeps the schain`() {
        AudienzzTargetingParams.addGlobalTargeting(key = "department", value = "accueil")
        AudienzzPrebidMobile.setSchainObject(
            """{"source":{"schain":{"ver":"1.0","complete":1,"nodes":[]}}}""",
        )
        try {
            val request = org.prebid.mobile.rendering.models.openrtb.BidRequest()
            request.setGlobalOrtbConfig(
                SlotTargeting.prebidOrtbConfig(position, TargetingParams.getGlobalOrtbConfig()),
            )
            val sent = request.jsonObject
            assertEquals(
                "department=accueil,position=wideboard_3",
                sent.getJSONObject("app").getJSONObject("content").getString("keywords"),
            )
            assertEquals("1.0", sent.getJSONObject("source").getJSONObject("schain").getString("ver"))
        } finally {
            AudienzzPrebidMobile.setSchainObject("{}")
        }
    }

    @Test fun `update with no values removes the key, add replaces the values`() {
        val slot = SlotTargeting()
        slot.set("k", listOf("1", "2"))
        slot.set("k", listOf("2"))
        assertEquals(mapOf("k" to setOf("2")), slot.effective())
        slot.update("k", listOf(" "))
        assertEquals(emptyMap<String, Set<String>>(), slot.effective())
    }

    @Test fun `no slot key-values clears the ad unit config`() {
        assertNull(SlotTargeting.prebidOrtbConfig(emptyMap(), global("department=accueil")))
    }

    @Test fun `slot pairs only when there is no global config`() {
        assertEquals("position=wideboard_3", merged(position, null))
        assertEquals("position=wideboard_3", merged(position, "{}"))
        assertEquals("position=wideboard_3", merged(position, "not json"))
    }

    @Test fun `global pairs come first, slot pairs are added`() {
        val ortb = SlotTargeting.prebidOrtbConfig(position, global("department=accueil, lang=fr"))
        assertEquals("department=accueil,lang=fr,position=wideboard_3", keywords(ortb))
        // Only keywords: everything else comes from Prebid's own deep merge of the global config.
        assertEquals(setOf("app"), JSONObject(ortb!!).keys().asSequence().toSet())
    }

    @Test fun `a slot key replaces the global pairs with the same key`() {
        val slot = mapOf("department" to setOf("sport"))
        val global = global("department=accueil,department=news,lang=fr")
        assertEquals("lang=fr,department=sport", merged(slot, global))
    }

    @Test fun `multiple values become one pair each, keys and values sorted`() {
        val slot = mapOf("tag" to setOf("b", "a"), "position" to setOf("top"))
        assertEquals("position=top,tag=a,tag=b", merged(slot, null))
    }

    // Layers

    @Test fun `publisher and remote layers add up and blanks are ignored`() {
        val slot = SlotTargeting()
        slot.setRemote(
            mapOf("position" to listOf("remote"), "zone" to listOf("z1"), " " to listOf("x")),
        )
        slot.set("position", listOf("publisher"))
        slot.set("empty", listOf(" ", ""))
        slot.set("multi", listOf("a, b"))
        slot.set("a=b", listOf("x"))
        slot.set("a,b", listOf("x"))
        val expected = mapOf(
            "multi" to setOf("a", "b"),
            "position" to setOf("publisher", "remote"),
            "zone" to setOf("z1"),
        )
        assertEquals(expected, slot.effective())
        slot.set("position", listOf("remote", "other"))
        assertEquals("a value both set is sent once", setOf("other", "remote"), slot.effective()["position"])
        slot.update("position", listOf("updated"))
        assertEquals(setOf("remote", "updated"), slot.effective()["position"])
        slot.remove("position")
        assertEquals(setOf("remote"), slot.effective()["position"])
        slot.clear()
        assertEquals(mapOf("position" to setOf("remote"), "zone" to setOf("z1")), slot.effective())
    }

    @Test fun `setSlotTargeting replaces the publisher layer only`() {
        val prebid = mockk<AdUnit>(relaxed = true)
        val unit = object : AudienzzAdUnit(prebid) {}
        unit.slotTargeting.setRemote(mapOf("zone" to listOf("z1"), "position" to listOf("remote")))
        unit.addSlotTargeting("old", "x")
        unit.setSlotTargeting(mapOf("position" to listOf("top", " "), " " to listOf("y")))
        val expected = mapOf("position" to setOf("remote", "top"), "zone" to setOf("z1"))
        assertEquals(expected, unit.getSlotTargeting())
        unit.setSlotTargeting(emptyMap())
        val remoteOnly = mapOf("position" to setOf("remote"), "zone" to setOf("z1"))
        assertEquals(remoteOnly, unit.getSlotTargeting())
        unit.destroy()
    }

    // Remote ad config

    @Test fun `remote targeting reads strings and string arrays, skips the rest`() {
        val parsed = config(
            "{\"position\":\"wideboard_3\",\"tags\":[\"a\",\"b\"],\"n\":3,\"o\":{\"a\":\"b\"}," +
                "\"mixed\":[\"x\",1],\"nil\":null,\"none\":[]}",
        )
        val expected = mapOf(
            "position" to setOf("wideboard_3"),
            "tags" to setOf("a", "b"),
            "mixed" to setOf("x"),
        )
        assertEquals(expected, parsed.targeting)
    }

    @Test fun `missing or malformed remote targeting never drops the ad config`() {
        assertEquals(emptyMap<String, Set<String>>(), config(null).targeting)
        assertEquals(emptyMap<String, Set<String>>(), config("\"position=top\"").targeting)
        assertEquals(emptyMap<String, Set<String>>(), config("[1,2]").targeting)
    }

    // GAM layering

    @Test fun `GAM layers publisher, global, slot, then the SDK's keys`() {
        AudienzzTargetingParams.addGlobalTargeting("section", "news")
        AudienzzTargetingParams.addGlobalTargeting("position", "global")
        val builder = AdManagerAdRequest.Builder()
            .addCustomTargeting("category", "sports")
            .addCustomTargeting("position", "publisher-request")
        val slot = mapOf(
            "position" to setOf("wideboard_3"),
            "tags" to setOf("b", "a"),
            "au_sdk" to setOf("spoofed"),
            "au_slot" to setOf("999"),
        )
        val request = AudienzzAdRequestContext().buildRequest(builder, slotTargeting = slot)
        val sent = request.customTargeting
        assertEquals("sports", sent.getString("category"))
        assertEquals("news", sent.getString("section"))
        assertEquals("wideboard_3", sent.getString("position"))
        assertEquals("a,b", sent.getString("tags"))
        assertTrue(sent.getString("au_sdk")!!.startsWith("android"))
        assertEquals("1", sent.getString("au_slot"))
    }

    @Test fun `an ad without slot key-values sends the global ones only`() {
        AudienzzTargetingParams.addGlobalTargeting("position", "global")
        val request = AudienzzAdRequestContext().buildRequest(AdManagerAdRequest.Builder())
        assertEquals("global", request.customTargeting.getString("position"))
    }

    // Prebid ad unit

    @Test fun `the ad unit's ORTB config is set right before every demand request`() {
        val prebid = mockk<AdUnit>(relaxed = true)
        every { prebid.fetchDemand(any<Any>(), any<OnCompleteListener>()) } answers {}
        val unit = object : AudienzzAdUnit(prebid) {}
        AudienzzTargetingParams.addGlobalTargeting("department", "accueil")

        unit.addSlotTargeting("position", "wideboard_3")
        unit.fetchDemand(AdManagerAdRequest.Builder().build()) {}
        val expected = SlotTargeting.prebidOrtbConfig(position, TargetingParams.getGlobalOrtbConfig())
        assertEquals("department=accueil,position=wideboard_3", keywords(expected))

        unit.clearSlotTargeting()
        unit.fetchDemand(AdManagerAdRequest.Builder().build()) {}

        verifyOrder {
            prebid.setGlobalOrtbConfig(expected)
            prebid.fetchDemand(any<Any>(), any<OnCompleteListener>())
            prebid.setGlobalOrtbConfig(null)
            prebid.fetchDemand(any<Any>(), any<OnCompleteListener>())
        }
        unit.destroy()
    }
}
