package org.audienzz.mobile.mediation

import android.content.Context
import android.view.View
import com.google.android.gms.ads.admanager.AdManagerAdRequest

/**
 * A Google Mobile Ads mediation partner that needs code on every banner slot: its own settings on
 * each request, and a slot that follows the creative's aspect ratio.
 *
 * Implemented by the optional Audienzz mediation modules (`com.audienzz:sdk-teads`), which the core
 * SDK finds at runtime (see [MediationPartners]). Apps do not implement it.
 */
interface AudienzzBannerMediationPartner {

    /**
     * Short lower-case name, e.g. `teads`. Names the ad config switch (`mediation.<name>.enabled`),
     * the request key-value (`au_<name>=1`) and the diagnostics lines.
     */
    val name: String

    /** Class names of the partner's GMA adapters, as Ad Manager reports them in `ResponseInfo`. */
    val adapterClassNames: Set<String>

    /** Called once for each GAM ad view of a slot the partner is on for. */
    fun attach(slot: AudienzzMediationSlot): AudienzzMediationSlotBinding
}

/** The slot a partner is attached to, as the partner sees it. Main thread only. */
interface AudienzzMediationSlot {

    val context: Context

    /** The ad unit path of the GAM ad view. */
    val adUnitPath: String?

    /**
     * Sizes the slot to the partner's creative: full slot width, [heightForWidthPx] of that width
     * (both in pixels). Stays until another source fills the slot or the partner calls it again.
     */
    fun resizeToRatio(heightForWidthPx: (Int) -> Int)

    /**
     * Places a view of the partner's next to the ad, in the slot (Teads' ad opportunity tracker).
     * Replaces the one placed before; removed when the slot is rebuilt or destroyed.
     */
    fun setCompanionView(view: View)
}

/** One slot's attachment, held by the slot until it is rebuilt or destroyed. */
interface AudienzzMediationSlotBinding {

    /** Adds the partner's settings to the request builder. Called before every auction. */
    fun decorate(builder: AdManagerAdRequest.Builder)

    /** The slot is gone: drop listeners and references. */
    fun release()
}
