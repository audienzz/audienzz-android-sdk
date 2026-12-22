package org.audienzz.mobile.teads

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import org.audienzz.mobile.mediation.AudienzzBannerMediationPartner
import org.audienzz.mobile.mediation.AudienzzMediationSlot
import org.audienzz.mobile.mediation.AudienzzMediationSlotBinding
import tv.teads.adapter.admob.TeadsAdapter
import tv.teads.sdk.AdOpportunityTrackerView
import tv.teads.sdk.AdRatio
import tv.teads.sdk.TeadsMediationSettings
import tv.teads.sdk.mediation.TeadsAdapterListener
import tv.teads.sdk.mediation.TeadsHelper

/**
 * Teads as a banner mediation partner of the core SDK. Found by class name (see the core's
 * `MediationPartners`); keep the name and the object in step with it.
 *
 * Teads Media (formerly inRead) serves through the Teads GMA adapter, set up in Ad Manager as a
 * custom event with class `tv.teads.adapter.admob.TeadsAdapter` and the Teads placement ID as its
 * parameter.
 */
object TeadsMediationPartner : AudienzzBannerMediationPartner {

    override val name: String = "teads"

    override val adapterClassNames: Set<String> = setOf(TeadsAdapter::class.java.name)

    private var initialized = false

    override fun attach(slot: AudienzzMediationSlot): AudienzzMediationSlotBinding {
        if (!initialized) {
            TeadsHelper.initialize()
            initialized = true
        }
        return TeadsSlotBinding(slot)
    }
}

/**
 * One GAM ad view's link to Teads: a listener registered with the Teads adapter, whose key goes
 * into every request's Teads extras so the adapter calls back into this slot.
 */
internal class TeadsSlotBinding(private val slot: AudienzzMediationSlot) :
    AudienzzMediationSlotBinding,
    TeadsAdapterListener {

    private val main = Handler(Looper.getMainLooper())

    // Teads keeps only a weak reference to the listener: this binding, held by the slot, keeps it.
    private val listenerKey: Int = TeadsHelper.attachListener(this)

    @Volatile
    private var released = false

    override fun decorate(builder: AdManagerAdRequest.Builder) {
        builder.addNetworkExtrasBundle(TeadsAdapter::class.java, settings().toBundle())
    }

    internal fun settings(): TeadsMediationSettings {
        val settings = TeadsMediationSettings.Builder()
        settings.setMediationListenerKey(listenerKey)
        AudienzzTeads.validArticleUrl()?.let { settings.pageSlotUrl(it) }
        if (AudienzzTeads.debugLogging) settings.enableDebug()
        return settings.build()
    }

    override fun onRatioUpdated(adRatio: AdRatio) {
        onMain { slot.resizeToRatio { widthPx -> adRatio.calculateHeight(widthPx) } }
    }

    override fun adOpportunityTrackerView(trackerView: AdOpportunityTrackerView) {
        onMain { slot.setCompanionView(trackerView) }
    }

    override fun release() {
        released = true
        TeadsHelper.detachListener(listenerKey)
    }

    private fun onMain(block: () -> Unit) {
        val run = {
            if (!released) {
                try {
                    block()
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Teads slot update failed: ${e.message}")
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
    }

    private companion object {
        const val TAG = "AudienzzTeads"
    }
}
