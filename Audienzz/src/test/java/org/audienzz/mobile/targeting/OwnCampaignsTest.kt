package org.audienzz.mobile.targeting

import com.google.android.gms.ads.admanager.AdManagerAdRequest
import org.audienzz.mobile.AudienzzPrebidMobile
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
 * `au_mediationExcl=1` is a contract with ad-ops: a GAM sponsorship line item targets it to serve
 * own campaigns (publisher self-bookings, any price) above AdX and the GAM floors. Getting it wrong
 * either hides those campaigns or lets any Xandr bid beat AdX.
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
        AudienzzPrebidMobile.applyBackendMediationExclConfig(enabled = null)
    }

    private fun request(vararg keys: Pair<String, String>): AdManagerAdRequest {
        val builder = AdManagerAdRequest.Builder()
        keys.forEach { (k, v) -> builder.addCustomTargeting(k, v) }
        return builder.build()
    }

    @Test
    fun `a zero-price Xandr win of a listed creative is tagged`() {
        val request = request("hb_pb" to "0.00", "hb_bidder" to "appnexus")
        OwnCampaigns.apply(request, "appnexus", own)
        assertEquals("1", request.customTargeting.getString("au_mediationExcl"))
        // Prebid's own keys are untouched.
        assertEquals("0.00", request.customTargeting.getString("hb_pb"))
    }

    @Test
    fun `other wins are not tagged`() {
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", "123"))
        assertFalse(OwnCampaigns.isOwnCampaign("rubicon", own))
        assertFalse(OwnCampaigns.isOwnCampaign(null, null))
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", null))
        assertTrue(OwnCampaigns.isOwnCampaign("AppNexus", own))
    }

    @Test
    fun `the publisher config can turn the key off`() {
        AudienzzPrebidMobile.applyBackendMediationExclConfig(enabled = false)
        val off = request("au_mediationExcl" to "1")
        OwnCampaigns.apply(off, "appnexus", own)
        assertNull("off: never sent, a publisher value included", off.customTargeting.getString("au_mediationExcl"))

        AudienzzPrebidMobile.applyBackendMediationExclConfig(enabled = true)
        val on = request()
        OwnCampaigns.apply(on, "appnexus", own)
        assertEquals("1", on.customTargeting.getString("au_mediationExcl"))
    }

    /** Le Nouvelliste: an own campaign at 2.56 CHF won Xandr but fell below the 3.25 CHF GAM floor. */
    @Test
    fun `a priced Xandr win of a listed creative is tagged`() {
        val request = request("hb_pb" to "2.55", "hb_bidder" to "appnexus")
        OwnCampaigns.apply(request, "appnexus", own)
        assertEquals("1", request.customTargeting.getString("au_mediationExcl"))
        assertEquals("2.55", request.customTargeting.getString("hb_pb"))
    }

    @Test
    fun `a stale or publisher-set key is cleared`() {
        val request = request("au_mediationExcl" to "1")
        OwnCampaigns.apply(request, "appnexus", "123")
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
        assertTrue(OwnCampaigns.isOwnCampaign("appnexus", own))

        // A failure is not retried before the retry interval.
        OwnCampaigns.refreshIfStale()
        assertEquals(1, fetches)

        now += OwnCampaigns.RETRY_INTERVAL_MS
        nextBody = "[111, 222]"
        OwnCampaigns.refreshIfStale()
        assertEquals(2, fetches)
        assertTrue(OwnCampaigns.isOwnCampaign("appnexus", "111"))
        assertFalse(OwnCampaigns.isOwnCampaign("appnexus", own))
    }

    @Test
    fun `parses the ws-appnexus-proxy array`() {
        assertEquals(setOf("114275614", "246705347"), OwnCampaigns.parse("[114275614, 246705347]"))
        assertEquals(setOf("1"), OwnCampaigns.parse("[\"1\"]"))
        assertNull(OwnCampaigns.parse("{\"creativeIds\":[]}"))
        assertNull(OwnCampaigns.parse("not json"))
    }
}
