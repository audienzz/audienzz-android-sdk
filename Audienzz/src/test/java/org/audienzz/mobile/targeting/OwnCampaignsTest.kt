package org.audienzz.mobile.targeting

import com.google.android.gms.ads.admanager.AdManagerAdRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * `au_mediationExcl=1` is a contract with ad-ops: a GAM sponsorship line item targets it to serve zero-price
 * own campaigns (publisher self-bookings) above AdX. Getting it wrong either hides those campaigns
 * (today's bug) or lets any zero bid beat AdX.
 */
@RunWith(RobolectricTestRunner::class)
class OwnCampaignsTest {

    private val own = "794543854"
    private var now = 1_000_000_000L
    private var fetches = 0
    private var nextBody: String? = null

    @Before
    fun setUp() {
        OwnCampaigns.resetForTest(initial = setOf(own), fetchedAt = now)
        OwnCampaigns.clock = { now }
        OwnCampaigns.fetcher = { onResult ->
            fetches++
            onResult(nextBody)
        }
    }

    @After
    fun tearDown() {
        OwnCampaigns.clock = System::currentTimeMillis
        OwnCampaigns.resetForTest()
    }

    private fun request(vararg keys: Pair<String, String>): AdManagerAdRequest {
        val builder = AdManagerAdRequest.Builder()
        keys.forEach { (k, v) -> builder.addCustomTargeting(k, v) }
        return builder.build()
    }

    @Test
    fun `zero-price Xandr win of a listed creative is tagged`() {
        val request = request("hb_pb" to "0.00", "hb_bidder" to "appnexus")
        OwnCampaigns.apply(request, "appnexus", "0.00", own)
        assertEquals("1", request.customTargeting.getString("au_mediationExcl"))
        // Prebid's own keys are untouched.
        assertEquals("0.00", request.customTargeting.getString("hb_pb"))
    }

    @Test
    fun `other wins are not tagged`() {
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", "0.00", "123"))
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", "1.20", own))
        assertFalse(OwnCampaigns.isOwnCampaign("rubicon", "0.00", own))
        assertFalse(OwnCampaigns.isOwnCampaign(null, null, null))
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", "0.00", null))
        assertTrue(OwnCampaigns.isOwnCampaign("AppNexus", "0.00", own))
    }

    @Test
    fun `a stale or publisher-set key is cleared`() {
        val request = request("au_mediationExcl" to "1")
        OwnCampaigns.apply(request, "appnexus", "3.50", own)
        assertNull(request.customTargeting.getString("au_mediationExcl"))
    }

    @Test
    fun `list is refreshed after 30 minutes and failures keep the cached ids`() {
        OwnCampaigns.refreshIfStale()
        assertEquals(0, fetches)

        now += OwnCampaigns.REFRESH_INTERVAL_MS
        nextBody = null // network failure
        OwnCampaigns.refreshIfStale()
        assertEquals(1, fetches)
        assertTrue(OwnCampaigns.isOwnCampaign("appnexus", "0.00", own))

        // A failure is not retried before the retry interval.
        OwnCampaigns.refreshIfStale()
        assertEquals(1, fetches)

        now += OwnCampaigns.RETRY_INTERVAL_MS
        nextBody = "[111, 222]"
        OwnCampaigns.refreshIfStale()
        assertEquals(2, fetches)
        assertTrue(OwnCampaigns.isOwnCampaign("appnexus", "0.00", "111"))
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", "0.00", own))
    }

    @Test
    fun `parses the ws-appnexus-proxy array`() {
        assertEquals(setOf("114275614", "246705347"), OwnCampaigns.parse("[114275614, 246705347]"))
        assertEquals(setOf("1"), OwnCampaigns.parse("[\"1\"]"))
        assertNull(OwnCampaigns.parse("{\"creativeIds\":[]}"))
        assertNull(OwnCampaigns.parse("not json"))
    }
}
