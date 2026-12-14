package org.audienzz.mobile.util

import org.audienzz.mobile.api.config.RemoteAdSize
import org.audienzz.mobile.api.config.RemoteFitFilter
import org.audienzz.mobile.api.config.RemoteSizeRule

/**
 * Keeps only the configured ad sizes that fit the space a slot actually has (ad config
 * `config.fitFilter`). All values are in dp.
 *
 * A size is kept when it is no wider than the slot and, with `maxHeightRatio`, no taller than that
 * share of the viewport height. `minWidthRatio` then drops sizes narrower than that share of the
 * slot width, but only when at least one wider size remains, so a small fallback stays when it is
 * the only thing that fits. The order of the configured list is kept.
 *
 * GAM and Prebid lists are filtered separately. Nothing here enlarges a list: with the filter off
 * (or nothing to measure) the configured sizes are returned unchanged. Same rules as iOS
 * `AUSizeFitFilter`.
 */
internal object SizeFitFilter {
    /** The space the slot has: its own width and the height of the window it is shown in. */
    data class Space(val widthDp: Int, val viewportHeightDp: Int)

    fun filter(sizes: List<RemoteAdSize>, settings: RemoteFitFilter?, space: Space): List<RemoteAdSize> {
        if (settings == null || space.widthDp <= 0) return sizes
        val fitting = sizes.filter { size ->
            if (size.width > space.widthDp) return@filter false
            val maxHeight = settings.maxHeightRatio
            !(maxHeight != null && space.viewportHeightDp > 0 && size.height > maxHeight * space.viewportHeightDp)
        }
        val minWidth = settings.minWidthRatio ?: return fitting
        if (minWidth <= 0) return fitting
        val wideEnough = fitting.filter { it.width >= minWidth * space.widthDp }
        return wideEnough.ifEmpty { fitting }
    }

    /**
     * The `config.sizeMapping` rule for this space: the first, by `minWidthDp` descending, with
     * `minWidthDp <= slot width` and no `minHeightDp` or `minHeightDp <= window height`. null when
     * none matches (the top-level lists apply). Same rules as iOS.
     */
    fun selectRule(rules: List<RemoteSizeRule>, space: Space): RemoteSizeRule? =
        rules.sortedByDescending { it.minWidthDp }.firstOrNull { rule ->
            space.widthDp >= rule.minWidthDp &&
                (rule.minHeightDp == null || space.viewportHeightDp >= rule.minHeightDp)
        }

    /**
     * The `au_bp` key-value: the slot width rounded down to 10 dp, so reports can be split by the
     * space ads had without one value per pixel.
     */
    fun breakpointValue(space: Space): String = ((space.widthDp / 10) * 10).toString()
}
