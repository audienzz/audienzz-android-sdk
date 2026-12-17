package org.audienzz.mobile.original

import com.google.android.gms.ads.admanager.AdManagerAdRequest
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import org.audienzz.mobile.AudienzzInterstitialAdUnit
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzResultCode
import org.audienzz.mobile.AudienzzWinningBid
import org.audienzz.mobile.original.callbacks.AudienzzInterstitialAdLoadCallback
import org.audienzz.mobile.targeting.OwnCampaigns
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Interstitials send `au_mediationExcl=1` under the same rule as banners: a Xandr win (any price) of
 * a creative on the mediation-excluded list, and never otherwise (a publisher value included).
 */
@RunWith(RobolectricTestRunner::class)
class InterstitialOwnCampaignTest {

    private val own = "794543854"

    @Before fun setUp() {
        OwnCampaigns.resetForTest(initial = setOf(own), fetchedAt = System.currentTimeMillis())
        OwnCampaigns.fetcher = { it(null) }
    }

    @After fun tearDown() {
        OwnCampaigns.resetForTest()
        AudienzzPrebidMobile.applyBackendMediationExclConfig(enabled = null)
        unmockkAll()
    }

    /** Loads one interstitial whose fake Prebid wins with these keys; returns the request GAM gets. */
    private fun gamRequest(
        bidder: String? = "appnexus",
        pb: String = "0.00",
        creativeId: String? = own,
        publisher: Map<String, String> = emptyMap(),
    ): AdManagerAdRequest? {
        val unit = mockk<AudienzzInterstitialAdUnit>(relaxed = true)
        every { unit.fetchDemand(any(), any()) } answers {
            val request = firstArg<AdManagerAdRequest>()
            if (bidder != null) {
                request.customTargeting.putString("hb_bidder", bidder)
                request.customTargeting.putString("hb_pb", pb)
                request.customTargeting.putString("hb_size", "320x480")
            }
            secondArg<(AudienzzResultCode?) -> Unit>()(
                if (bidder != null) AudienzzResultCode.SUCCESS else AudienzzResultCode.NO_BIDS,
            )
        }
        every { unit.getWinningBid() } returns
            AudienzzWinningBid(cpm = 0.0, currency = "CHF", creativeId = creativeId, auctionId = null, adId = "a")
        val builder = AdManagerAdRequest.Builder()
        publisher.forEach { (k, v) -> builder.addCustomTargeting(k, v) }
        var sent: AdManagerAdRequest? = null
        AudienzzInterstitialAdHandler(unit, "/probe").load(
            gamRequestBuilder = builder,
            adLoadCallback = object : AudienzzInterstitialAdLoadCallback() {},
            resultCallback = { _, request, _ -> sent = request },
        )
        return sent
    }

    @Test fun `Xandr win of a listed creative is tagged`() {
        val sent = gamRequest()
        assertNotNull(sent)
        assertEquals("1", sent!!.customTargeting.getString("au_mediationExcl"))
        assertEquals("0.00", sent.customTargeting.getString("hb_pb"))
    }

    @Test fun `the publisher config turns the key off on interstitials`() {
        AudienzzPrebidMobile.applyBackendMediationExclConfig(enabled = false)
        val off = gamRequest(pb = "2.55", publisher = mapOf("au_mediationExcl" to "1"))
        assertNotNull("the request must still reach GAM", off)
        assertNull(off!!.customTargeting.getString("au_mediationExcl"))
    }

    @Test fun `a priced Xandr win of a listed creative is tagged`() {
        assertEquals("1", gamRequest(pb = "2.55")!!.customTargeting.getString("au_mediationExcl"))
    }

    @Test fun `unlisted and non-Xandr wins are not tagged`() {
        assertNull(gamRequest(creativeId = "123")!!.customTargeting.getString("au_mediationExcl"))
        assertNull(gamRequest(bidder = "rubicon")!!.customTargeting.getString("au_mediationExcl"))
    }

    @Test fun `a publisher value never travels`() {
        val priced = gamRequest(pb = "2.00", creativeId = "123", publisher = mapOf("au_mediationExcl" to "1"))
        assertNull(priced!!.customTargeting.getString("au_mediationExcl"))
        val noBid = gamRequest(bidder = null, publisher = mapOf("au_mediationExcl" to "1"))
        assertNull(noBid!!.customTargeting.getString("au_mediationExcl"))
    }
}
