package org.audienzz.mobile.mediation

import android.util.Log
import com.google.android.gms.ads.ResponseInfo
import org.audienzz.mobile.util.AudienzzDiagnostics

/**
 * The optional banner mediation partners linked into the app.
 *
 * A partner module is found by class name, so adding its Gradle dependency is the whole
 * integration and the core SDK never depends on the partner's SDK. Each module keeps its partner
 * object under the name listed in [KNOWN_PARTNERS] (and keeps it in its consumer ProGuard rules).
 */
internal object MediationPartners {

    private const val TAG = "AudienzzMediation"

    /** Partner objects of the Audienzz mediation modules. */
    internal val KNOWN_PARTNERS = listOf(
        "org.audienzz.mobile.teads.TeadsMediationPartner",
    )

    /** Replaceable in tests; the real lookup runs once. */
    internal var lookup: () -> List<AudienzzBannerMediationPartner> = { discover() }

    private var linked: List<AudienzzBannerMediationPartner>? = null

    /** The partners linked into this app. */
    val all: List<AudienzzBannerMediationPartner>
        get() = linked ?: lookup().also { found ->
            linked = found
            found.forEach { AudienzzDiagnostics.log("mediation", it.name, "linked" to true) }
        }

    /**
     * The partners on for one ad config: linked, and not switched off by its `mediation` block
     * ([isEnabled] returns null when the ad config does not say).
     */
    fun active(isEnabled: (String) -> Boolean?): List<AudienzzBannerMediationPartner> =
        all.filter { isEnabled(it.name) != false }

    /** The request key-value that lets the partner's Ad Manager setup match a slot. */
    fun targetingKey(partner: AudienzzBannerMediationPartner): String = "au_${partner.name}"

    /** The partner whose adapter filled the response, or null for any other source. */
    fun winner(responseInfo: ResponseInfo?): AudienzzBannerMediationPartner? {
        val adapter = responseInfo?.loadedAdapterResponseInfo?.adapterClassName ?: return null
        return all.firstOrNull { adapter in it.adapterClassNames }
    }

    private fun discover(): List<AudienzzBannerMediationPartner> = KNOWN_PARTNERS.mapNotNull(::load)

    @Suppress("SwallowedException", "TooGenericExceptionCaught")
    private fun load(className: String): AudienzzBannerMediationPartner? =
        try {
            val type = Class.forName(className, true, MediationPartners::class.java.classLoader)
            // A Kotlin object: its single instance is the static INSTANCE field.
            type.getField("INSTANCE").get(null) as? AudienzzBannerMediationPartner
        } catch (e: ClassNotFoundException) {
            null
        } catch (e: LinkageError) {
            // The module is there but its partner SDK is not (or is an incompatible version).
            Log.w(TAG, "Mediation partner $className could not load: ${e.message}")
            null
        } catch (e: ReflectiveOperationException) {
            Log.w(TAG, "Mediation partner $className has no INSTANCE: ${e.message}")
            null
        } catch (e: RuntimeException) {
            Log.w(TAG, "Mediation partner $className failed to start: ${e.message}")
            null
        }

    /** Test hook: forget the cached lookup. */
    internal fun resetForTest() {
        linked = null
        lookup = { discover() }
    }
}
