package org.audienzz.mobile.api.config

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

@Serializable
data class RemoteAdUnitConfig(
    @SerialName("id")
    val id: Int,
    @SerialName("config")
    val config: RemoteConfig,
    @SerialName("gamConfig")
    val gamConfig: RemoteGamConfig,
    @SerialName("prebidConfig")
    val prebidConfig: RemotePrebidConfig,
    /**
     * Anchor ad settings for `AudienzzAnchoredBannerView`. Held as raw JSON and read leniently (see
     * [anchorConfig]), so a malformed block cannot drop the whole ad config. Not sent by the backend
     * yet.
     */
    @SerialName("anchorConfig")
    private val anchorConfigJson: JsonElement? = null,
    /**
     * This slot's key-values (proposed backend contract): an object of key → string or array of
     * strings. Held as raw JSON and read leniently (see [targeting]), so a malformed value cannot
     * drop the whole ad config.
     */
    @SerialName("targeting")
    private val targetingJson: JsonElement? = null,
    /**
     * Per-slot switches for the optional mediation partners (proposed backend contract), e.g.
     * `{"teads": {"enabled": false}}`. Held as raw JSON and read leniently (see
     * [mediationEnabled]), so a malformed block cannot drop the whole ad config.
     */
    @SerialName("mediation")
    internal val mediationJson: JsonElement? = null,
) {
    /**
     * Key → values from `targeting`. A string is one value, an array of strings several; any
     * other value (number, object, null, an array holding non-strings) is skipped, as is a
     * `targeting` that is not an object.
     */
    val targeting: Map<String, Set<String>>
        get() {
            val obj = targetingJson as? JsonObject ?: return emptyMap()
            return obj.mapNotNull { (key, value) ->
                val values = when (value) {
                    is JsonPrimitive -> listOfNotNull(value.takeIf { it.isString }?.content)
                    is JsonArray -> value.mapNotNull { item ->
                        (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                    }
                    else -> emptyList()
                }
                if (values.isEmpty()) null else key to values.toSet()
            }.toMap()
        }

    /** The decoded `anchorConfig`, or null when absent or not an object of the expected shape. */
    val anchorConfig: RemoteAnchorConfig?
        get() = (anchorConfigJson as? JsonObject)?.let {
            runCatching { anchorJson.decodeFromJsonElement(RemoteAnchorConfig.serializer(), it) }
                .getOrNull()
        }
}

/**
 * Ad configs from backend JSON: one object or an array. Entries that are not ad configs are
 * skipped, so one malformed entry does not drop the others.
 */
/**
 * `mediation.<partner>.enabled`, or null when the ad config does not say (absent block, absent
 * partner, or a value that is not a boolean). Null counts as on: the app linking the partner's
 * module is the opt-in, the ad config only switches a slot off.
 */
internal fun RemoteAdUnitConfig.mediationEnabled(partner: String): Boolean? {
    val block = (mediationJson as? JsonObject)?.get(partner) as? JsonObject ?: return null
    return (block["enabled"] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
}

internal fun parseRemoteAdUnitConfigs(json: String): List<RemoteAdUnitConfig> {
    val element = runCatching { anchorJson.parseToJsonElement(json) }.getOrNull() ?: return emptyList()
    val items = when (element) {
        is JsonArray -> element
        is JsonObject -> listOf(element)
        else -> emptyList()
    }
    return items.mapNotNull {
        runCatching { anchorJson.decodeFromJsonElement(RemoteAdUnitConfig.serializer(), it) }
            .getOrNull()
    }
}

/** Reads `anchorConfig` leniently: unknown keys and wrongly typed values are skipped. */
private val anchorJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
}

/** Backend `anchorConfig`. Every value is optional; values the app sets on the anchor win. */
@Serializable
data class RemoteAnchorConfig(
    /** `BOTTOM` / `TOP`. */
    @SerialName("position")
    val position: String? = null,
    /** `NONE` / `COLLAPSE` / `CLOSE`. */
    @SerialName("control")
    val control: String? = null,
    @SerialName("collapsible")
    val collapsible: Boolean? = null,
    /** Expanded collapsible ads per ad config and app session; null/0 = no cap. */
    @SerialName("collapsibleMaxPerSession")
    val collapsibleMaxPerSession: Int? = null,
    /** Minimum seconds between two expanded collapsible ads; null/0 = no minimum. */
    @SerialName("collapsibleMinIntervalSeconds")
    val collapsibleMinIntervalSeconds: Int? = null,
    @SerialName("colors")
    val colors: Colors? = null,
    /**
     * How long a closed anchor stays hidden: `SESSION` (default, until the app restarts), `PAGE`
     * (until the anchor is attached again, e.g. next screen), or a duration `<n>m` / `<n>h` /
     * `<n>d` that survives app restarts.
     */
    @SerialName("closeDuration")
    val closeDuration: String? = null,
    /**
     * Show the anchor only after the user scrolled this many dp (the SDK finds the scroll view
     * itself). Absent = no scroll condition.
     */
    @SerialName("showAfterScrollPoints")
    val showAfterScrollPoints: Double? = null,
    /**
     * Show the anchor only after this many seconds on the screen. Absent = no delay. With both
     * conditions set, whichever happens first shows the anchor.
     */
    @SerialName("showAfterSeconds")
    val showAfterSeconds: Double? = null,
) {
    /** Hex colors (`#RGB`, `#RRGGBB`, `#RRGGBBAA`) for light and dark mode. */
    @Serializable
    data class ColorPair(
        @SerialName("light") val light: String? = null,
        @SerialName("dark") val dark: String? = null,
    )

    @Serializable
    data class Colors(
        @SerialName("background") val background: ColorPair? = null,
        @SerialName("hairline") val hairline: ColorPair? = null,
        @SerialName("tab") val tab: ColorPair? = null,
        @SerialName("icon") val icon: ColorPair? = null,
    )
}

@Serializable
data class RemoteConfig(
    @SerialName("adType")
    val adType: String,
    @SerialName("refreshTimeSeconds")
    val refreshTimeSeconds: Int? = null,
    @SerialName("prefetchDistanceDp")
    val prefetchDistanceDp: Int? = null,
    /**
     * Whether the banner defers its auction until it approaches the viewport.
     * null falls back to the SDK default (see AudienzzRemoteBannerView.DEFAULT_LAZY_LOAD).
     */
    @SerialName("lazyLoad")
    val lazyLoad: Boolean? = null,
    /**
     * Whether the banner is sized to the Prebid creative when the GAM creative that served it has
     * another size. null falls back to on. See AudienzzAdViewHandler.resizeToPrebidCreative.
     */
    @SerialName("resizeToPrebidCreative")
    val resizeToPrebidCreative: Boolean? = null,
    /** Reserved height (dp) for the sticky ad wrapper. null falls back to the SDK default (600). */
    @SerialName("stickyMaxHeight")
    val stickyMaxHeight: Int? = null,
    /** Y offset (dp) from the scroll viewport top where the sticky ad should pin.
     *  null falls back to 0. */
    @SerialName("stickyTopOffset")
    val stickyTopOffset: Int? = null,
    /**
     * Gallery ads: how many pages before the reader reaches it a slot requests its ad. Held as raw
     * JSON and read leniently (see [preloadDistancePages]), so a malformed value cannot drop the
     * whole ad config.
     */
    @SerialName("preloadDistancePages")
    private val preloadDistancePagesJson: JsonElement? = null,
    /**
     * Gallery ads: reload the slot's ad when the reader comes back to the gallery (an article
     * closed, the app back from the background), like every other banner. Read leniently (see
     * [refreshOnBack]).
     */
    @SerialName("refreshOnBack")
    private val refreshOnBackJson: JsonElement? = null,
    /**
     * Distance (dp) from the visible area beyond which the SDK destroys the slot's ad, keeping its
     * size, and re-auctions in the same slot when it comes back within the prefetch distance. Read
     * leniently (see [clearDistanceDp]).
     */
    @SerialName("clearDistanceDp")
    private val clearDistanceDpJson: JsonElement? = null,
    /**
     * A slot that still shows its ad refreshes when it comes back (see [refreshOnReturnDistanceDp])
     * if the ad is at least this many seconds old. Read leniently (see [refreshOnReturnMinSeconds]).
     */
    @SerialName("refreshOnReturnMinSeconds")
    private val refreshOnReturnMinSecondsJson: JsonElement? = null,
    /**
     * Distance (dp) at which a slot counts as "back" for [refreshOnReturnMinSeconds]. null uses the
     * effective prefetch distance. Read leniently (see [refreshOnReturnDistanceDp]).
     */
    @SerialName("refreshOnReturnDistanceDp")
    private val refreshOnReturnDistanceDpJson: JsonElement? = null,
    /**
     * Fit filter: keep only the sizes that fit the slot (see `SizeFitFilter`). The backend sends the
     * block only when it is on. Read leniently (see [fitFilter]).
     */
    @SerialName("fitFilter")
    private val fitFilterJson: JsonElement? = null,
    /**
     * Size mapping: per slot width (and optionally window height) its own GAM and Prebid sizes,
     * chosen before the fit filter (see `SizeFitFilter.selectRule`). Banners only; absent or empty is
     * off. Read leniently (see [sizeMapping]).
     */
    @SerialName("sizeMapping")
    private val sizeMappingJson: JsonElement? = null,
) {
    /**
     * The size mapping rules, sorted by [RemoteSizeRule.minWidthDp] descending (the order received
     * is not trusted). Empty (off) when absent or not an array. A rule is dropped when its
     * `minWidthDp` is not a non-negative whole number or neither list holds a valid size; a size
     * that is not `WxH` with both numbers > 0 is dropped from its list. A rule whose `minHeightDp`
     * is present (not null) but not a whole number > 0 is dropped too.
     */
    val sizeMapping: List<RemoteSizeRule>
        get() {
            val array = sizeMappingJson as? JsonArray ?: return emptyList()
            return array.mapNotNull { item ->
                val obj = item as? JsonObject ?: return@mapNotNull null
                val minWidth = obj["minWidthDp"].nonNegativeWholeNumber() ?: return@mapNotNull null
                // An explicit null is absent; any other value must be a whole number > 0.
                val minHeightJson = obj["minHeightDp"]?.takeUnless { it is JsonNull }
                val minHeight = if (minHeightJson == null) {
                    null
                } else {
                    minHeightJson.nonNegativeWholeNumber()?.takeIf { it > 0 } ?: return@mapNotNull null
                }
                val gam = obj["googleAdSizes"].lenientSizes()
                val prebid = obj["prebidAdSizes"].lenientSizes()
                if (gam.isEmpty() && prebid.isEmpty()) return@mapNotNull null
                RemoteSizeRule(minWidth, minHeight, gam, prebid)
            }.sortedByDescending { it.minWidthDp }
        }


    /**
     * The fit filter, or null (off: all configured sizes are requested) when absent or not an
     * object. A ratio outside its range or not a number is dropped, which turns that one check off.
     */
    val fitFilter: RemoteFitFilter?
        get() {
            val obj = fitFilterJson as? JsonObject ?: return null
            fun ratio(key: String) = (obj[key] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull
            return RemoteFitFilter(
                maxHeightRatio = ratio("maxHeightRatio")?.takeIf { it > 0 && it <= 1 },
                minWidthRatio = ratio("minWidthRatio")?.takeIf { it >= 0 && it < 1 },
            )
        }

    /**
     * true only for a JSON boolean `true`. Off (absent, or any other value), a gallery ad is kept
     * across leaving and returning to its screen.
     */
    val refreshOnBack: Boolean
        get() = (refreshOnBackJson as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.booleanOrNull == true

    /**
     * A non-negative whole number, else null (absent, negative, fractional or not a number);
     * [org.audienzz.mobile.AudienzzGalleryAds] then uses its default.
     */
    val preloadDistancePages: Int?
        get() = preloadDistancePagesJson.nonNegativeWholeNumber()

    /** A non-negative whole number of dp, else null (off). */
    val clearDistanceDp: Int?
        get() = clearDistanceDpJson.nonNegativeWholeNumber()

    /** A non-negative whole number of seconds, else null (off). */
    val refreshOnReturnMinSeconds: Int?
        get() = refreshOnReturnMinSecondsJson.nonNegativeWholeNumber()

    /** A non-negative whole number of dp, else null (the effective prefetch distance). */
    val refreshOnReturnDistanceDp: Int?
        get() = refreshOnReturnDistanceDpJson.nonNegativeWholeNumber()
}

private val SIZE_PATTERN = Regex("""^(\d+)x(\d+)$""")

/** The `"WxH"` strings of a JSON array with both numbers > 0; anything else is skipped. */
private fun JsonElement?.lenientSizes(): List<RemoteAdSize> =
    (this as? JsonArray).orEmpty().mapNotNull { item ->
        val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return@mapNotNull null
        val match = SIZE_PATTERN.matchEntire(text) ?: return@mapNotNull null
        val w = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        val h = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        RemoteAdSize(w, h)
    }

/** A JSON number that is a non-negative whole number fitting an Int, else null. */
private fun JsonElement?.nonNegativeWholeNumber(): Int? {
    val value = (this as? JsonPrimitive)
        ?.takeUnless { it.isString }
        ?.doubleOrNull
        ?: return null
    return if (value >= 0 && value == Math.floor(value) && value <= Int.MAX_VALUE) {
        value.toInt()
    } else {
        null
    }
}

@Serializable
data class RemoteGamConfig(
    @SerialName("adUnitPath")
    val adUnitPath: String,
    @SerialName("adSizes")
    private val adSizesRaw: List<String>,
    @SerialName("adaptiveBannerConfig")
    val adaptiveBannerConfig: RemoteAdaptiveBannerConfig? = null,
    /**
     * Also ask GAM for the fluid size, next to [adSizes]: full slot width, height set by the
     * creative (e.g. a fluid GAM native style). Prebid is unaffected and keeps bidding on
     * `prebidConfig.adSizes`. Held as raw JSON and read leniently (see [includeFluid]), like
     * `prebidConfig.format`, so a malformed value cannot drop the whole ad config.
     */
    @SerialName("includeFluid")
    private val includeFluidJson: JsonElement? = null,
) {
    val adSizes: List<RemoteAdSize>
        get() = adSizesRaw.map { RemoteAdSizeMapper.map(it) }

    /** true only for a JSON boolean `true`; absent, string or number values are off. */
    val includeFluid: Boolean
        get() = (includeFluidJson as? JsonPrimitive)
            ?.takeUnless { it.isString }
            ?.booleanOrNull == true
}

@Serializable
data class RemoteAdaptiveBannerConfig(
    @SerialName("enabled")
    val enabled: Boolean = false,
    @SerialName("type")
    val type: String? = null,
    @SerialName("widthStrategy")
    val widthStrategy: String? = null,
    /** Requested adaptive width in density-independent pixels, not Android physical pixels. */
    @SerialName("customWidth")
    val customWidth: Int? = null,
    @SerialName("maxHeight")
    val maxHeight: Int? = null,
    @SerialName("orientationHandling")
    val orientationHandling: String? = null,
    @SerialName("includeReservationSizes")
    val isIncludeReservationSizes: Boolean = true,
)

@Serializable
data class RemotePrebidConfig(
    @SerialName("placementId")
    val placementId: String,
    @SerialName("adSizes")
    private val adSizesRaw: List<String>,
    /**
     * Interstitials: the media formats the bid request asks for. Held as raw JSON and read
     * leniently (see [format]): a strict type here made one malformed value drop the whole ad
     * config, and with it every load of that placement.
     */
    @SerialName("format")
    private val formatJson: JsonElement? = null,
    /** Interstitials: the OpenRTB API framework ids the impression advertises. See [apis]. */
    @SerialName("apis")
    private val apisJson: JsonElement? = null,
) {
    val adSizes: List<RemoteAdSize>
        get() = adSizesRaw.map { RemoteAdSizeMapper.map(it) }

    /**
     * `banner`, `video` or `bannerAndVideo` — the raw backend value; `InterstitialCapabilities`
     * validates it. null when absent or not a string.
     */
    val format: String?
        get() = (formatJson as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * The raw backend API ids, keeping only integral numbers (`3` or `3.0`); strings, booleans and
     * fractions are dropped. null when absent or not an array. Validated like [format].
     */
    val apis: List<Int>?
        get() = (apisJson as? JsonArray)?.mapNotNull { element ->
            val primitive = element as? JsonPrimitive ?: return@mapNotNull null
            if (primitive.isString) return@mapNotNull null
            val number = primitive.doubleOrNull ?: return@mapNotNull null
            number.takeIf { it == Math.rint(it) && kotlin.math.abs(it) <= Int.MAX_VALUE }?.toInt()
        }
}

/**
 * Ad config `config.fitFilter`. [maxHeightRatio]: a size is kept only if its height is at most this
 * share of the viewport height. [minWidthRatio]: sizes narrower than this share of the slot width
 * are dropped, as long as a wider one remains.
 */
data class RemoteFitFilter(
    val maxHeightRatio: Double?,
    val minWidthRatio: Double?,
)

/**
 * One `config.sizeMapping` rule: applies when the slot is at least [minWidthDp] wide and, with
 * [minHeightDp], the window at least that tall. Its lists replace the top-level ones; an empty list
 * means none of that kind for this request.
 */
data class RemoteSizeRule(
    val minWidthDp: Int,
    val minHeightDp: Int?,
    val gamSizes: List<RemoteAdSize>,
    val prebidSizes: List<RemoteAdSize>,
)

data class RemoteAdSize(
    val width: Int,
    val height: Int,
)
