package org.audienzz.mobile.original

import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import com.google.android.gms.ads.admanager.AdManagerInterstitialAd
import org.audienzz.mobile.AudienzzInterstitialAdUnit
import org.audienzz.mobile.AudienzzPrebidMobile
import org.audienzz.mobile.AudienzzResultCode
import org.audienzz.mobile.event.AnalyticsPageContext
import org.audienzz.mobile.event.RenderEconomics
import org.audienzz.mobile.event.adClick
import org.audienzz.mobile.event.adImpression
import org.audienzz.mobile.event.bidRequest
import org.audienzz.mobile.event.bidResponse
import org.audienzz.mobile.event.bidWon
import org.audienzz.mobile.event.entity.AdType
import org.audienzz.mobile.event.entity.ApiType
import org.audienzz.mobile.event.eventLogger
import org.audienzz.mobile.event.noBid
import org.audienzz.mobile.event.viewabilityStart
import org.audienzz.mobile.event.viewabilitySuccess
import org.audienzz.mobile.original.callbacks.AudienzzFullScreenContentCallback
import org.audienzz.mobile.original.callbacks.AudienzzInterstitialAdLoadCallback
import org.audienzz.mobile.targeting.OwnCampaigns
import org.audienzz.mobile.util.AD_SERVER_BIDDER
import org.audienzz.mobile.util.FullScreenViewabilityTimer
import org.audienzz.mobile.util.HB_BIDDER_KEY
import org.audienzz.mobile.util.HB_FORMAT_KEY
import org.audienzz.mobile.util.HB_PB_KEY
import org.audienzz.mobile.util.HB_SIZE_KEY
import org.audienzz.mobile.util.noBidResultCode
import org.audienzz.mobile.util.prebidKeyword
import java.util.UUID

class AudienzzInterstitialAdHandler @JvmOverloads constructor(
    private val adUnit: AudienzzInterstitialAdUnit,
    private val adUnitId: String,
    val requestContext: org.audienzz.mobile.targeting.AudienzzAdRequestContext = org.audienzz.mobile.targeting.AudienzzAdRequestContext(),
) {

    // Prebid auction winner (hb_bidder), captured on bid success and reported on adImpression.
    private var prebidWinningBidder: String? = null
    // Winning-bid economics from the last auction, reused on adImpression/adClick/viewability.
    private var lastRenderEconomics: RenderEconomics? = null
    // SDK-generated auction id, minted at auction start and reused across every event of that auction.
    private var currentAuctionId: String? = null


    /**
     * @param fullScreenContentCallback use for work with callbacks from Interstitial ad
     * @param resultCallback return result code, request and callback for Interstitial ad.
     * Then it is required to load GAM ad.
     */
    @JvmOverloads fun load(
        gamRequestBuilder: AdManagerAdRequest.Builder = AdManagerAdRequest.Builder(),
        adLoadCallback: AudienzzInterstitialAdLoadCallback,
        fullScreenContentCallback: AudienzzFullScreenContentCallback? = null,
        resultCallback: (
        (
            AudienzzResultCode?,
            AdManagerAdRequest,
            AudienzzInterstitialAdLoadCallback,
        ) -> Unit
        ),
    ) {
        // Per accepted request, after anything the publisher set on the unit: formats and API
        // frameworks are backend-controlled and win over bannerParameters, videoParameters and
        // impOrtbConfig alike. Before the bidRequest event, whose subtype follows the format.
        adUnit.applyCapabilities()
        prebidWinningBidder = null
        // Mint the auction id up front so bidRequest and every later event of this auction share it.
        currentAuctionId = UUID.randomUUID().toString()
        val requestAuctionId = currentAuctionId
        val requestPage = eventLogger?.capturePageContext() ?: AnalyticsPageContext()
        val requestStartMs = System.currentTimeMillis()
        val runPrebid = !AudienzzPrebidMobile.prebidUnavailable
        if (runPrebid) eventLogger?.bidRequest(
            pageContext = requestPage,
            adUnitId = adUnitId,
            adType = AdType.INTERSTITIAL,
            adSubtype = adUnit.getSubType(),
            apiType = ApiType.ORIGINAL,
            autorefreshTime = adUnit.autoRefreshTime.toLong(),
            isAutorefresh = adUnit.autoRefreshTime > 0,
            isRefresh = false,
            adUnitCode = adUnit.configId,
            mediaTypes = mediaTypesJson(adUnit.getSubType()),
            auctionId = requestAuctionId,
        )
        val ppid = AudienzzPrebidMobile.ppidManager?.getPpid()
        if (ppid != null) {
            gamRequestBuilder.setPublisherProvidedId(ppid)
        }

        // Global targeting and the SDK's keys go onto the built request, never the publisher's
        // builder (see AudienzzAdRequestContext.buildPublisherRequest).
        val request = requestContext.buildRequest(
            gamRequestBuilder,
            isInterstitial = true,
            slotTargeting = adUnit.getSlotTargeting(),
        )
        if (!runPrebid) {
            // No Prebid win, so never an own campaign: clears a publisher au_mediationExcl value.
            OwnCampaigns.apply(request, bidder = null, priceBucket = null, creativeId = null)
            // No Prebid attempt happened. Keep Google's render funnel, without a synthetic noBid.
            resultCallback(null, request, connectCallbacks(adLoadCallback, fullScreenContentCallback,
                RenderEconomics(bidderCode = AD_SERVER_BIDDER, auctionId = requestAuctionId,
                    slotReload = 0, pageContext = requestPage)))
            return
        }
        adUnit.fetchDemand(request) { resultCode ->
            val timeToRespond = System.currentTimeMillis() - requestStartMs
            // Prebid reports SUCCESS even for an empty/error response (e.g. STORED_REQUEST_NOT_FOUND).
            // A real Prebid win always carries hb_bidder, so gate the win on it; otherwise it's a no-bid.
            val winningBidder = request.prebidKeyword(HB_BIDDER_KEY)
            var economics: RenderEconomics? = null
            var winningCreativeId: String? = null
            if (resultCode == AudienzzResultCode.SUCCESS && winningBidder != null) {
                prebidWinningBidder = winningBidder
                val win = adUnit.getWinningBid()
                winningCreativeId = win?.creativeId
                economics = RenderEconomics(
                    bidderCode = winningBidder,
                    winnerBidderCode = winningBidder,
                    winnerType = WINNER_TYPE_RTB,
                    priceBucket = request.prebidKeyword(HB_PB_KEY),
                    hbSize = request.prebidKeyword(HB_SIZE_KEY),
                    hbFormat = request.prebidKeyword(HB_FORMAT_KEY),
                    mediaType = request.prebidKeyword(HB_FORMAT_KEY),
                    size = request.prebidKeyword(HB_SIZE_KEY),
                    cpm = win?.cpm,
                    currency = win?.currency,
                    creativeId = win?.creativeId,
                    // Reuse the SDK-minted auction id (not Prebid's) so the whole funnel counts together.
                    auctionId = requestAuctionId,
                    adId = win?.adId,
                    timeToRespond = timeToRespond,
                    slotReload = 0,
                )
                lastRenderEconomics = economics
            } else {
                lastRenderEconomics = null
            }
            eventLogger?.bidResponse(
                auctionId = requestAuctionId,
                pageContext = requestPage,
                adUnitId = adUnitId,
                adType = AdType.INTERSTITIAL,
                adSubtype = adUnit.getSubType(),
                apiType = ApiType.ORIGINAL,
                autorefreshTime = adUnit.autoRefreshTime.toLong(),
                isAutorefresh = adUnit.autoRefreshTime > 0,
                isRefresh = false,
                resultCode = resultCode?.toString(),
                timeToRespond = timeToRespond,
                adUnitCode = adUnit.configId,
                economics = economics,
            )
            if (economics != null) {
                eventLogger?.bidWon(
                    pageContext = requestPage,
                    adUnitId = adUnitId,
                    adType = AdType.INTERSTITIAL,
                    adSubtype = adUnit.getSubType(),
                    apiType = ApiType.ORIGINAL,
                    autorefreshTime = adUnit.autoRefreshTime.toLong(),
                    isAutorefresh = adUnit.autoRefreshTime > 0,
                    isRefresh = false,
                    adUnitCode = adUnit.configId,
                    economics = economics,
                )
            } else {
                eventLogger?.noBid(
                    pageContext = requestPage,
                    adUnitId = adUnitId,
                    adType = AdType.INTERSTITIAL,
                    adSubtype = adUnit.getSubType(),
                    apiType = ApiType.ORIGINAL,
                    autorefreshTime = adUnit.autoRefreshTime.toLong(),
                    isAutorefresh = adUnit.autoRefreshTime > 0,
                    isRefresh = false,
                    resultCode = noBidResultCode(resultCode),
                    adUnitCode = adUnit.configId,
                    mediaTypes = mediaTypesJson(adUnit.getSubType()),
                    auctionId = requestAuctionId,
                )
            }
            // A zero-price own campaign (publisher self-booking) gets au_mediationExcl=1 so GAM can serve
            // it above AdX, as for banners; every other request has the key cleared. See OwnCampaigns.
            OwnCampaigns.apply(
                request,
                bidder = prebidWinningBidder,
                priceBucket = prebidWinningBidder?.let { request.prebidKeyword(HB_PB_KEY) },
                creativeId = winningCreativeId,
            )
            resultCallback(
                resultCode,
                request,
                connectCallbacks(adLoadCallback, fullScreenContentCallback,
                    renderEconomics().copy(auctionId = requestAuctionId, pageContext = requestPage)),
            )
        }
    }

    private fun connectCallbacks(
        adLoadCallback: AudienzzInterstitialAdLoadCallback?,
        fullScreenContentCallback: AudienzzFullScreenContentCallback?,
        renderSnapshot: RenderEconomics,
    ): AudienzzInterstitialAdLoadCallback {
        return object : AudienzzInterstitialAdLoadCallback() {
            private var settled = false
            override fun onAdLoaded(adManagerInterstitialAd: AdManagerInterstitialAd) {
                if (settled) return
                settled = true
                super.onAdLoaded(adManagerInterstitialAd)
                // Install before onAdLoaded: remote/native publishers may show synchronously there.
                var publisherDirectCallback = adManagerInterstitialAd.fullScreenContentCallback
                val wrapper = object : FullScreenContentCallback() {
                        private val pageRecovery = org.audienzz.mobile.screen.InterstitialPageRecovery()
                        private var impressionRecorded = false
                        private var presented = false
                        private var terminal = false
                        private var viewabilityTimer: FullScreenViewabilityTimer? = null
                        override fun onAdClicked() {
                            if (terminal) return
                            super.onAdClicked()
                            if (publisherDirectCallback != null) {
                                publisherDirectCallback?.onAdClicked()
                            } else {
                                fullScreenContentCallback?.onAdClicked()
                            }
                            eventLogger?.adClick(
                                adUnitId = adUnitId,
                                adType = AdType.INTERSTITIAL,
                                adSubtype = adUnit.getSubType(),
                                apiType = ApiType.ORIGINAL,
                                adUnitCode = adUnit.configId,
                                economics = renderSnapshot,
                            )
                        }

                        override fun onAdDismissedFullScreenContent() {
                            if (terminal) return
                            terminal = true
                            viewabilityTimer?.cancel()
                            pageRecovery.finish(dismissed = true)
                            super.onAdDismissedFullScreenContent()
                            if (publisherDirectCallback != null) {
                                publisherDirectCallback?.onAdDismissedFullScreenContent()
                            } else {
                                fullScreenContentCallback?.onAdDismissedFullScreenContent()
                            }
                            viewabilityTimer?.cancel()
                        }

                        override fun onAdFailedToShowFullScreenContent(error: AdError) {
                            if (terminal) return
                            terminal = true
                            viewabilityTimer?.cancel()
                            pageRecovery.finish(dismissed = false)
                            super.onAdFailedToShowFullScreenContent(error)
                            if (publisherDirectCallback != null) {
                                publisherDirectCallback?.onAdFailedToShowFullScreenContent(error)
                            } else {
                                fullScreenContentCallback?.onAdFailedToShowFullScreenContent(error)
                            }
                            viewabilityTimer?.cancel()
                        }

                        override fun onAdImpression() {
                            if (terminal || impressionRecorded) return
                            impressionRecorded = true
                            super.onAdImpression()
                            if (publisherDirectCallback != null) {
                                publisherDirectCallback?.onAdImpression()
                            } else {
                                fullScreenContentCallback?.onAdImpression()
                            }
                            // Full-screen ad objects expose no app-event listener, so the render
                            // winner is best-effort: the Prebid auction winner's economics if there
                            // was one, else an ad-server (direct) impression.
                            eventLogger?.adImpression(
                                adUnitId = adUnitId,
                                adType = AdType.INTERSTITIAL,
                                adSubtype = adUnit.getSubType(),
                                apiType = ApiType.ORIGINAL,
                                adUnitCode = adUnit.configId,
                                economics = renderSnapshot,
                            )
                        }

                        override fun onAdShowedFullScreenContent() {
                            if (terminal || presented) return
                            presented = true
                            pageRecovery.onShown()
                            super.onAdShowedFullScreenContent()
                            if (publisherDirectCallback != null) {
                                publisherDirectCallback?.onAdShowedFullScreenContent()
                            } else {
                                fullScreenContentCallback?.onAdShowedFullScreenContent()
                            }
                            if (terminal) return
                            FullScreenViewabilityTimer(
                                onStart = {
                                    eventLogger?.viewabilityStart(
                                        adUnitId = adUnitId,
                                        adType = AdType.INTERSTITIAL,
                                        adSubtype = adUnit.getSubType(),
                                        apiType = ApiType.ORIGINAL,
                                        adUnitCode = adUnit.configId,
                                        economics = renderSnapshot,
                                    )
                                },
                                onSuccess = {
                                    eventLogger?.viewabilitySuccess(
                                        adUnitId = adUnitId,
                                        adType = AdType.INTERSTITIAL,
                                        adSubtype = adUnit.getSubType(),
                                        apiType = ApiType.ORIGINAL,
                                        adUnitCode = adUnit.configId,
                                        economics = renderSnapshot,
                                    )
                                },
                            ).also { viewabilityTimer = it }.onShown()
                        }
                    }
                adManagerInterstitialAd.fullScreenContentCallback = wrapper
                adLoadCallback?.onAdLoaded(adManagerInterstitialAd)
                // Preserve a delegate installed by the publisher inside onAdLoaded.
                if (adManagerInterstitialAd.fullScreenContentCallback !== wrapper) {
                    publisherDirectCallback = adManagerInterstitialAd.fullScreenContentCallback
                    adManagerInterstitialAd.fullScreenContentCallback = wrapper
                }
            }

            override fun onAdFailedToLoad(loadAdError: LoadAdError) {
                if (settled) return
                settled = true
                super.onAdFailedToLoad(loadAdError)
                adLoadCallback?.onAdFailedToLoad(loadAdError)
            }
        }
    }

    /**
     * Economics reported on render events. Full-screen ads expose no app event, so the render winner
     * is best-effort: the Prebid auction winner's economics if there was one, else an ad-server
     * (direct) impression.
     */
    private fun renderEconomics(): RenderEconomics {
        val base = lastRenderEconomics ?: RenderEconomics()
        val bidder = prebidWinningBidder ?: AD_SERVER_BIDDER
        return base.copy(
            bidderCode = bidder,
            // Ad server rendered — zero the creative id so a direct-sold impression isn't
            // misclassified as RTB (GMA exposes no served-creative id → "0" stub).
            creativeId = if (bidder == AD_SERVER_BIDDER) "0" else base.creativeId,
            auctionId = base.auctionId ?: currentAuctionId,
        )
    }
}
