import android.util.Log
import com.google.android.gms.ads.admanager.AdManagerAdRequest
import org.audienzz.mobile.targeting.SlotTargeting
import org.json.JSONObject

class CustomTargetingManager(
    private val sdkPlatform: String = "android",
    private val sdkVersion: String = "",
) {
    /**
     * The single SDK identification key sent on every GAM request: platform and version in one
     * value, e.g. `android-0.2.2`.
     *
     * It used to be two keys — `au_sdk = android` and `au_v = 0.2.2`. One key is what GAM line-item
     * targeting and reporting actually want, because "this platform on this version" is a single
     * condition; expressing it as two forced every rule to AND them together.
     *
     * **`au_v` is no longer sent.** Anything keyed on it in Ad Manager needs to move to `au_sdk`
     * matching `<platform>-<version>`. The version is omitted only when the SDK could not resolve
     * one, in which case the value is the bare platform.
     */
    private val sdkPlatformVersion: String =
        if (sdkVersion.isEmpty()) sdkPlatform else "$sdkPlatform-$sdkVersion"

    private val targetingMap = mutableMapOf<String, String>()

    /** Keys set by SDK/bridge init — invisible to publishers.
     *  Cannot be removed via removeCustomTargeting / clearCustomTargeting. */
    private val reservedTargetingMap = mutableMapOf<String, String>()

    /** Add single key-value targeting */
    fun addCustomTargeting(key: String, value: String) {
        targetingMap[key] = value
    }

    /** Add single key - multiple values targeting */
    fun addCustomTargeting(key: String, values: Set<String>) {
        targetingMap[key] = values.joinToString(",")
    }

    /** Store a reserved (SDK-internal) key-value. Never cleared by publisher calls. */
    fun setReservedTargeting(key: String, value: String) {
        reservedTargetingMap[key] = value
    }

    /** Returns true if the key is in the reserved map. */
    fun isReserved(key: String): Boolean = reservedTargetingMap.containsKey(key)

    /** Remove targeting for specific key — silently skips reserved keys. */
    fun removeCustomTargeting(key: String) {
        if (isReserved(key)) return
        targetingMap.remove(key)
    }

    /** Clear all targeting — preserves reserved keys. */
    fun clearCustomTargeting() {
        targetingMap.clear()
    }

    /** For ORTB - build the custom targeting part of JSON */
    fun buildOrtbCustomTargeting(): JSONObject {
        val ortbJson = JSONObject()

        if (targetingMap.isNotEmpty()) {
            ortbJson.put(
                "app",
                JSONObject().apply {
                    put(
                        "content",
                        JSONObject().apply {
                            put(
                                "keywords",
                                buildKeywordsString(),
                            )
                        },
                    )
                },
            )
        }

        return ortbJson
    }

    // Build keywords string in format "KEY=VALUE, KEY=VALUE2"
    private fun buildKeywordsString(): String {
        val keywordPairs = mutableListOf<String>()

        targetingMap.forEach { (key, value) ->
            if (value.contains(",")) {
                value.split(",").forEach { singleValue ->
                    keywordPairs.add("$key=${singleValue.trim()}")
                }
            } else {
                keywordPairs.add("$key=$value")
            }
        }

        return keywordPairs.joinToString(",")
    }

    /**
     * Adds global targeting, `au_sdk` and the reserved keys to an already built request, over the
     * publisher's own keys, which are kept. The request's targeting must already be detached from
     * its builder (`GamTargetingSnapshot.detach`).
     *
     * Never applied to the publisher's builder: writing there put the SDK's keys into the
     * publisher's object, and left a global key the publisher later removed in every following
     * request, because a builder only ever accumulates. Built through a scratch builder so values
     * are encoded exactly as Google encodes them (multi-value keys included).
     */
    @JvmOverloads
    fun applyToGamRequest(
        request: AdManagerAdRequest,
        slotTargeting: Map<String, Set<String>> = emptyMap(),
    ) {
        val layered = applyToGamRequestBuilder(AdManagerAdRequest.Builder(), slotTargeting)
            .build()
            .customTargeting
        request.customTargeting.putAll(layered)
        // SDK-owned slot keys travel only from the slot's SDK layer, never from the publisher's request.
        SlotTargeting.SDK_OWNED_KEYS
            .filter { it !in slotTargeting }
            .forEach { request.customTargeting.remove(it) }
    }

    /**
     * For GAM requests - apply global targeting, then the slot's own key-values
     * ([slotTargeting], see `AudienzzAdUnit.addSlotTargeting`), then the SDK's keys.
     */
    @JvmOverloads
    fun applyToGamRequestBuilder(
        requestBuilder: AdManagerAdRequest.Builder,
        slotTargeting: Map<String, Set<String>> = emptyMap(),
    ): AdManagerAdRequest.Builder {
        // Publisher keys first, then SDK keys — reserved keys always win.
        targetingMap.forEach { (key, value) ->
            // SDK-owned slot keys (au_bp, au_sm) never come from global targeting.
            if (key in SlotTargeting.SDK_OWNED_KEYS) return@forEach
            if (value.contains(",")) {
                requestBuilder.addCustomTargeting(key, value.split(","))
            } else {
                requestBuilder.addCustomTargeting(key, value)
            }
        }
        // The slot's own key-values win over global ones, never over the SDK's below.
        slotTargeting.forEach { (key, values) ->
            if (values.size == 1) {
                requestBuilder.addCustomTargeting(key, values.first())
            } else {
                requestBuilder.addCustomTargeting(key, values.sorted())
            }
        }

        // SDK-owned key applied after publisher keys so it always wins.
        requestBuilder.addCustomTargeting("au_sdk", sdkPlatformVersion)
        reservedTargetingMap.forEach { (key, value) ->
            requestBuilder.addCustomTargeting(key, value)
        }

        Log.d(TAG, "GAM custom targeting applied:")
        Log.d(TAG, "  au_sdk = $sdkPlatformVersion")
        reservedTargetingMap.forEach { (key, value) -> Log.d(TAG, "  $key = $value [reserved]") }
        targetingMap.forEach { (key, value) -> Log.d(TAG, "  $key = $value") }
        slotTargeting.forEach { (key, values) ->
            Log.d(TAG, "  $key = ${values.joinToString(",")} [slot]")
        }

        return requestBuilder
    }

    private companion object {
        const val TAG = "AUCustomTargeting"
    }
}
