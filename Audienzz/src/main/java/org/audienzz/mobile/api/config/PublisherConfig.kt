package org.audienzz.mobile.api.config

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PublisherConfig(
    @SerialName("id")
    val id: Int,
    /** The id analytics reports as `sdk_id`. Absent from older configs → the id the app passed. */
    @SerialName("sdkId")
    @Serializable(with = SdkIdSerializer::class)
    val sdkId: String? = null,
    @SerialName("prebidServer")
    val prebidServerConfig: PrebidServerConfig,
    @SerialName("gamConfig")
    val gamConfig: GamConfig? = null,
    @SerialName("ortb")
    val ortbConfig: OrtbConfig? = null,
    @SerialName("android")
    val androidConfig: AndroidConfig? = null,
    @SerialName("ios")
    val iosConfig: IosConfig? = null,
    /**
     * Backend switch for the screen-aware smart-refresh model (directional viewport gate +
     * screen-navigation pause/reload). Absent/null → the SDK default (legacy smart refresh).
     * A local override on [org.audienzz.mobile.AudienzzPrebidMobile.smartRefreshV2Override] wins.
     */
    @SerialName("smartRefreshV2")
    val smartRefreshV2: Boolean? = null,
    /**
     * Master backend switch for Publisher Provided Identifiers. `false` suppresses every PPID,
     * including one the app supplied through `setPublisherPpid` — it is a per-publisher privacy
     * switch, not a preference. Absent/null → enabled.
     */
    @SerialName("ppidEnabled")
    val ppidEnabled: Boolean? = null,
    /** Analytics events per POST. Missing/invalid → 10, positive integers capped at 15. */
    @SerialName("analyticsBatchSize")
    @Serializable(with = AnalyticsBatchSizeSerializer::class)
    val analyticsBatchSize: Int? = null,
    /**
     * Backend switch for `au_mediationExcl=1` (own campaigns served above AdX and the GAM floors).
     * `false` → the key is never sent for this publisher (e.g. one whose own GAM sponsorships must
     * not be overbooked). Absent/null → enabled.
     */
    @SerialName("mediationExclEnabled")
    val mediationExclEnabled: Boolean? = null,
)

/**
 * Google Mobile Ads global configuration, sourced from the backend publisher config.
 */
@Serializable
data class GamConfig(
    /**
     * Global app volume for GMA ad audio. Range: 0.0 (muted) – 1.0 (full volume).
     * Defaults to 0.0 (muted) if absent. The backend sends `appVolume`; the legacy key
     * `setAppVolume` (what the SDK used to read) is still accepted.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @SerialName("appVolume")
    @JsonNames("setAppVolume")
    val appVolume: Float? = 0f,
)

@Serializable
data class PrebidServerConfig(
    @SerialName("url")
    val url: String,
    @SerialName("accountId")
    val accountId: Int,
    @SerialName("statusUrl")
    val statusUrl: String? = null,
)

@Serializable
data class OrtbConfig(
    @SerialName("schain")
    val schainConfig: SchainConfig? = null,
    @SerialName("publisherName")
    val publisherName: String? = null,
    @SerialName("domain")
    val domain: String? = null,
)

@Serializable
data class SchainConfig(
    @SerialName("sellerId")
    val sellerId: String? = null,
    @SerialName("advertisingSystemDomain")
    val advertisingSystemDomain: String? = null,
)

@Serializable
data class AndroidConfig(
    @SerialName("ortb")
    val ortbConfig: AndroidOrtbConfig? = null,
)

@Serializable
data class IosConfig(
    @SerialName("ortb")
    val ortbConfig: IosOrtbConfig? = null,
)

@Serializable
data class AndroidOrtbConfig(
    @SerialName("bundleName")
    val bundleName: String? = null,
    @SerialName("storeUrl")
    val storeUrl: String? = null,
)

@Serializable
data class IosOrtbConfig(
    @SerialName("bundleId")
    val bundleId: String? = null,
    @SerialName("sourceApp")
    val sourceApp: String? = null,
    @SerialName("storeUrl")
    val storeUrl: String? = null,
)

/** A malformed optional tuning field must not invalidate the publisher's ad configuration. */
/** Accepts the id as a JSON string or number; blank or missing → null. */
internal object SdkIdSerializer : KSerializer<String?> {
    override val descriptor = String.serializer().nullable.descriptor
    override fun deserialize(decoder: Decoder): String? {
        val primitive = (decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive
        return primitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }
    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value)
    }
}

internal object AnalyticsBatchSizeSerializer : KSerializer<Int?> {
    override val descriptor = Int.serializer().nullable.descriptor
    override fun deserialize(decoder: Decoder): Int? {
        val primitive = (decoder as JsonDecoder).decodeJsonElement() as? JsonPrimitive
        return primitive?.contentOrNull?.trim()?.toLongOrNull()
            ?.takeIf { it > 0 }?.coerceAtMost(15)?.toInt()
    }
    override fun serialize(encoder: Encoder, value: Int?) {
        if (value == null) encoder.encodeNull() else encoder.encodeInt(value)
    }
}
