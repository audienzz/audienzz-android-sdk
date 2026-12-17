package org.audienzz.mobile.refresh

/**
 * A reason periodic refresh is currently blocked.
 *
 * Reasons are independent and additive: clearing one never clears another. A single boolean could
 * not express "the publisher paused this banner AND it also scrolled out of view", so a visibility
 * resume silently undid a publisher pause.
 */
enum class RefreshBlockReason {
    /** The app called a public pause API. Only a public resume clears it. */
    PUBLISHER,

    /** The banner's page is not the active one (see the page coordinator). */
    PAGE_INACTIVE,

    /** The app is backgrounded. */
    APP_BACKGROUND,

    /** An SDK interstitial covers the page. Never exempted for first loads. */
    INTERSTITIAL,

    /** The ad view is not attached to a window. */
    DETACHED,

    /** The banner is not sufficiently visible in the viewport. */
    NOT_VISIBLE,

    /**
     * A host that does its own visibility detection says the banner cannot be seen — a React
     * Native or Flutter cover the native geometry listener has no way to observe.
     *
     * Kept separate from [NOT_VISIBLE] because the two answer different questions and have
     * different owners. Sharing one reason meant a scroll that brought the banner back into the
     * viewport cleared a cover the host had reported, and removing a cover cleared a genuine
     * offscreen hold — each writer silently undoing the other.
     */
    HOST_REPORTED_HIDDEN,

    /**
     * Scroll-aware loading: the reader is scrolling past this slot too fast for it to become
     * viewable on this pass (see [ScrollMotionPolicy]). Unlike the visibility reasons it is NOT
     * exempt for a first load — holding the first load during a fling is the point. Cleared when
     * the scroll slows down or stops, which re-evaluates the slot.
     */
    FAST_SCROLL,
}

/**
 * Why a request is being made. The kinds have different eligibility rules, so they are not
 * interchangeable: only [PERIODIC_REFRESH] is governed by the refresh interval and the full block
 * set, while a first load keeps its lazy/prefetch behaviour.
 */
enum class RefreshRequestReason {
    /** The banner's very first load, driven by lazy loading or an immediate load. */
    FIRST_LOAD,

    /** A page impression reported this banner's page, so it serves a fresh creative. */
    PAGE_IMPRESSION,

    /** The refresh interval elapsed while the banner was eligible. */
    PERIODIC_REFRESH,

    /** A bounded retry after a failed load. */
    LOAD_RETRY,

    /**
     * Ad config `refreshOnReturnMinSeconds`: a slot that still shows its ad came back within its
     * return distance and the ad is old enough. Exempt from the viewport blocks like [FIRST_LOAD]:
     * with a return distance above 0 the replacement is fetched off screen on purpose, and with 0
     * the SDK has already checked refresh eligibility itself.
     */
    RETURN_REFRESH,
}
