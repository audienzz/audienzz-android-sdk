package org.audienzz.mobile.teads

/**
 * Optional Teads mediation.
 *
 * Adding `com.audienzz:sdk-teads` (and Teads' Maven repository) is the integration: the core SDK
 * finds the module at runtime, sends `au_teads=1` on every remote banner request so the Ad Manager
 * setup holding the Teads custom event can target it, passes Teads its settings, and sizes the slot
 * to the Teads creative. An ad config switches Teads off for its slot with
 * `mediation.teads.enabled = false`.
 *
 * Nothing here has to be called; [articleUrl] is strongly recommended.
 */
object AudienzzTeads {

    /**
     * The `https://` URL of the article (or screen) the app is showing, passed to Teads with every
     * request. Teads uses it for brand safety and contextual targeting; requests without it get
     * less Teads demand. Set it when the content changes, before that screen's ads load. A value
     * without an `http(s)://` scheme is not sent.
     */
    @JvmStatic
    @Volatile
    var articleUrl: String? = null

    /**
     * Teads' verbose logging (filter logcat by `teads`). Debug builds only: Teads asks that it is
     * off in production.
     */
    @JvmStatic
    @Volatile
    var debugLogging: Boolean = false

    /** The version of the Teads SDK in the app, for logs and support. */
    @JvmStatic
    val teadsSdkVersion: String
        get() = tv.teads.sdk.TeadsSDK.sdkVersion

    internal fun validArticleUrl(): String? =
        articleUrl?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
}
