# Changelog

All notable changes to the Audienzz Android SDK are documented here. This project
adheres to [Semantic Versioning](https://semver.org/).

## 0.3.11

- **First launch after install uses the publisher config.** `initializeRemoteSdk` read the publisher
  config from the cache only, which is empty until the first refresh lands. Prebid was then set up
  with the default server and account, while the ad configs (which do wait for the refresh) carried
  the publisher's stored request IDs, so the first session after install got no bids. The SDK now
  waits for the initial refresh on an empty cache, as it already did for ad configs. A failed
  refresh still falls back to the defaults. Affects native and React Native apps; Flutter fetches
  the config in Dart and was not affected.
- Test: an ad in a React Native list cell detached by `removeClippedSubviews` is not in prefetch
  range (fixed in 0.3.8; 0.3.3 loaded such slots at once).

## 0.3.10

- **Own campaigns are tagged whatever their price (`au_mediationExcl=1`).** The key used to be set
  only for a zero-price win (`hb_pb=0.00`), so a priced own campaign still had to beat the GAM floor
  through the regular Prebid line items, and lost (Le Nouvelliste: 2.56 CHF below a 3.25 CHF floor,
  0 of 32 delivered). Now any Xandr win whose creative is on the mediation-excluded list is tagged,
  on banners and interstitials, as htag does on web. Nothing changes in GAM.
- **Backend switch `mediationExclEnabled`.** A publisher config with `"mediationExclEnabled": false`
  never sends `au_mediationExcl` (for a publisher whose own GAM sponsorships must not be
  overbooked). Absent or `true` → on, so nothing changes until the backend sets it.

## 0.3.9

- **Own campaigns can win in GAM on interstitials too (`au_mediationExcl=1`).** A zero-price Xandr win
  whose creative is on the mediation-excluded list now tags the GAM request of
  `AudienzzInterstitialAdHandler` (and so `AudienzzRemoteConfigInterstitial`), as it already did for
  banners; every other request has the key cleared. Needs a sponsorship line item on the
  interstitial ad units targeting `au_mediationExcl=1`. Rewarded ads are unchanged.

## 0.3.8

- **Minified release builds no longer fail on AppLovin classes.** Prebid's MAX adapters come with
  the SDK, but AppLovin itself is excluded, so R8 stopped an app's release build with "Missing
  class com.applovin…" (Flutter apps shrink release builds by default). The SDK's consumer
  ProGuard rules now include `-dontwarn com.applovin.**`; apps no longer need their own rule.
- **Anchor: hidden until the first ad, and inline mode.** `AudienzzAnchoredBannerView` no longer
  shows its bar, tab or content margin before the first ad arrives: the slot is reserved but
  transparent (touches pass through), and the tab and hairline fade in on fill; with no fill
  nothing appears. The ad itself is never hidden, so the viewport gate and impressions are
  unchanged. New `attachInline(container)` puts the anchor in a container the app places (e.g.
  above its own bottom navigation) instead of docking it to the host's edge: it takes space in the
  layout (0 until the first ad, then ad plus tab), moves no other view, loads at once whatever
  `lazyLoad` says, and reports its height through `onInsetChanged`; `isInline` tells the mode.
- **Anchor close duration and show triggers.** `AudienzzAnchoredBannerView` reads three new
  `anchorConfig` fields (app values on the view win): `closeDuration` (`SESSION` default, `PAGE` =
  shows again on the next attach, or `<n>m` / `<n>h` / `<n>d`, persisted in SharedPreferences and
  surviving app restarts), `showAfterScrollPoints` (dp scrolled in the largest vertically scrollable
  view the SDK finds in the host, or `triggerScrollView`) and `showAfterSeconds`. With a show
  condition the anchor neither lays out nor loads until the first condition is met; a scroll
  condition without a scroll view (and no delay) shows at once, and `detach()` cancels a pending
  trigger. New API: `closeDuration` / `CloseDuration`, `closeDurationSeconds`, `showAfterScrollDp`,
  `showAfterSeconds`, `triggerScrollView`, `isWaitingForTrigger`; `resetClosedForSession()` also
  clears timed closes.
- **Interstitials request banner only by default.** An interstitial whose ad config has no
  `prebidConfig.format` (or an unknown value), and every hand-built interstitial, used to ask for
  banner + video. The bid is rendered by a GAM display creative (Prebid Universal Creative), which
  cannot play a video bid, and with video in the impression Xandr bid no banner line item: the
  ESH interstitials got no Xandr demand until their configs were set to `banner`. The default is
  now `banner`; `video` and `bannerAndVideo` stay available per ad config. The analytics subtype
  of a default interstitial changes from `multiformat` to `html`. See
  `docs/interstitial-capabilities.md`.
- **Remote banners ask Prebid for all their sizes.** Since 0.0.12 `AudienzzRemoteBannerView`
  sent bidders only the largest `prebidConfig` size. The other sizes were never added. iOS and the
  Flutter plugin always sent all of them. Affects native Android apps and React Native apps on
  Android. Expect more sizes in Prebid bid requests, and bids on the smaller ones.
- **Ad sizes per slot: `config.sizeMapping` and `config.fitFilter`** (remote-config banners).
  - `sizeMapping` gives size lists per slot width (and optionally window height), so a tablet or
    landscape slot can request 728x90, 800x250 or 970x250 while a phone requests 320x50 and 300x250.
  - `fitFilter` keeps only the sizes that fit the slot's width and a share of the window height.
  - Both are checked again before every request, so a rotation or split screen rebuilds the banner
    for the new space, from the current ad config.
  - When no size is left, nothing is requested, and the `AdListener` gets one `onAdFailedToLoad`
    with code `AudienzzRemoteBannerView.NO_FITTING_SIZE_ERROR_CODE` (1001), so the host can collapse
    the slot.
  - While nothing fits, the slot is watched: once it is resized and a size fits, the banner is built
    and loads without another call from the app.
  - New SDK-owned key-values `au_bp` (slot width, rounded down to 10) and `au_sm` (matched rule).
    They need to be created in GAM.
  - Off unless the ad config has the blocks. See `docs/ad-sizes-per-slot.md`.
- **Lazy loading honours the prefetch distance again.** The prefetch check cut the margin down to
  the bounds of every view around the ad, so a wrapper the size of the slot (the SDK's own banner
  views, the React Native host view, a list cell) reduced it to zero: banners only started loading
  once they were on screen, whatever the ad config's `prefetchDistanceDp` said. The check now
  measures the distance between the slot and the scroll viewport (or the window) instead. Scroll
  containers that do not clip their children, like React Native's ScrollView, count as the
  viewport. Expect lazy-loaded banners to request earlier than before, by up to
  `prefetchDistanceDp`.
- **Slot clearing (ad config `clearDistanceDp`).** A remote-config banner farther than this from the
  visible area has its ad destroyed (its OMID session ends) and keeps its height; when it comes back
  within the prefetch distance it runs a new auction in the same slot, reported as a refresh
  (`is_refresh=true`, `slot_reload=1`, same `au_slot`, `hb_refresh_count` +1). Publishers keep the
  ad view mounted instead of unmounting it off screen. Needs lazy loading and must exceed both the
  prefetch and the return distance, otherwise it is ignored (`AUDZ slot config-invalid`). Off when
  absent or `null`.
- **Refresh on return (ad config `refreshOnReturnMinSeconds`, `refreshOnReturnDistanceDp`).** A
  slot that still shows its ad refreshes when it comes back within `refreshOnReturnDistanceDp`
  (default: the prefetch distance) and its ad is at least `refreshOnReturnMinSeconds` old. The first
  approach after a creative loads is not a return. With a return distance of 0 the slot must stay
  in view and refresh-eligible for 1 s first. Off when absent or `null`.
- **Public slot hooks for view layers that measure distance themselves** (the Flutter plugin):
  `AudienzzAdViewHandler.markContinuesSlot()` (before `load`, on a handler that replaces a cleared
  one in the same request context), `refreshOnReturn(minAgeMillis, visibleDwellMillis = 0)` and
  `cancelReturnRefresh()`. They were internal to `AudienzzRemoteBannerView`; no behaviour change.
- **Distances apply on both axes**, so a slot in a horizontal carousel is measured along the
  carousel. Gallery slots never use these settings.
- Diagnostics: `AUDZ slot clear`, `AUDZ slot returnRefresh`, `AUDZ slot returnSkip reason=…`.
- **Own campaigns can win in GAM (`au_mediationExcl=1`).** Publisher self-bookings and other own campaigns
  (Xandr priority >= 17 or roadblock) win Xandr at a price of zero, so they reached GAM as
  `hb_pb=0.00` and lost to AdX. A zero-price Xandr win whose creative is on the
  mediation-excluded list (the list htag uses, refreshed every 30 minutes) now adds `au_mediationExcl=1` to
  the GAM request, for a sponsorship line item to serve. Banners through `AudienzzAdViewHandler`. Needs the `au_mediationExcl` key and the line
  item in GAM; until then the key has no effect. See `docs/ad-request-targeting.md`.
- **Anchor ads: frequency cap for the collapsible overlay.** Google opens a collapsible anchor
  expanded over the content once per load, so every new screen expanded it again.
  `AudienzzAnchoredBannerView.collapsibleMaxPerSession` (expanded ads per ad config and app session)
  and `collapsibleMinIntervalSeconds` (time between two of them) cap that; a capped load asks for a
  normal anchored banner and shows the collapse tab, if set. Backend:
  `anchorConfig.collapsibleMaxPerSession` / `collapsibleMinIntervalSeconds`; app values win; `0` /
  missing = no cap. Only a collapsible ad that filled counts (`AdView.isCollapsible`, now also
  `AudienzzRemoteBannerView.isCollapsible`). Counted in memory only, nothing stored on the device.
  New: `requestsCollapsible`, `resetCollapsibleCapForSession()`.
- **Anchor ads: `AudienzzAnchoredBannerView`.** A remote-config banner docked to the bottom (or top)
  edge of a screen, the Android counterpart of iOS `AUAnchoredBannerView`. `attach(activity)` (or
  `attach(host, content)`) adds it to the host `FrameLayout` and grows the content's bottom (top)
  margin by the banner height, so the content is not covered; `detach()` gives the space back
  (`onInsetChanged` reports it for hosts that make room themselves, e.g. Compose). It sits above
  the navigation bar in edge-to-edge apps with its background running behind it, keeps the ad
  inside the display cutout's safe area, reloads for a new width, and shows nothing until the ad
  config is known. Optional tab outside the ad (48 dp touch target): `ControlStyle.COLLAPSE`
  (refresh paused while collapsed) or `ControlStyle.CLOSE` (away for this ad config for the rest
  of the app session). If the first request of an attach comes back empty, the bar and margin go
  away and touches pass through until a refresh fills it. Colors via `appearance` (light/dark,
  following the host's night mode). Banners are page-scoped, so attach it per screen after that
  screen's `pageImpression`.
- **`adaptiveBannerConfig.type = ANCHORED` requests Google's large anchored size**
  (`getLargeAnchoredAdaptiveBannerAdSize`, 50-150 dp) instead of the standard anchored size, the
  same as iOS, so one ad config has the same height on both platforms. As before it is sent
  together with `gamConfig.adSizes` unless `includeReservationSizes` is `false`.
- **Collapsible banners:** `AudienzzRemoteBannerView.collapsiblePlacement` (`"bottom"` / `"top"`)
  adds Google's `collapsible` extras, with one `collapsible_request_id` per built banner so
  refreshes stay collapsed. Google demand only; with it on, the anchor's own collapse tab is not
  shown.
- `RemoteAdUnitConfig.anchorConfig` (`position`, `control`, `collapsible`,
  `colors.{background,hairline,tab,icon}.{light,dark}`) is read leniently and applied by
  `AudienzzAnchoredBannerView`; values the app sets win. The backend does not send it yet.
- `AudienzzPrebidMobile.registerAdConfigs(json)` adds ad configs fetched outside the SDK (one
  object or an array of the backend JSON; same id replaces, kept in memory and read before the
  cache). For bridges that fetch the configs themselves, such as the Flutter plugin, so
  `AudienzzAnchoredBannerView` can read them.
- **Per-slot key-values.** `addSlotTargeting(key, value)`, `addSlotTargeting(key, values)`,
  `updateSlotTargeting`, `setSlotTargeting`, `removeSlotTargeting`, `clearSlotTargeting` and
  `getSlotTargeting` on every `AudienzzAdUnit`, `AudienzzRemoteBannerView` and
  `AudienzzRemoteConfigInterstitial`. Sent with every auction to GAM (over global targeting, under
  the SDK's keys) and to Prebid through the Prebid ad unit's own global ORTB config, as
  `app.content.keywords` combined with the global key-values so the slot does not drop them.
  Remote-config ads also read a top-level `targeting` object from the ad config (string or list of
  strings per key). The two add up: a key set by both sends the values of both (each once);
  `removeSlotTargeting` / `clearSlotTargeting` / `setSlotTargeting` change only the app's values. See
  `docs/ad-request-targeting.md`.
- **`AudienzzAnchoredBannerView.setSlotTargeting(map)`.** Per-slot key-values for an anchor, kept
  across attaches and handed to every banner the anchor loads (the banner is created per load, so
  setting them on `banner` did not last). For the React Native and Flutter anchor widgets.

- New: scroll-aware loading for lazy banners, off by default (ad config `scrollAwareLoading`,
  `scrollMinDwellMs`; `AudienzzAdViewHandler.scrollAwareLoading` / `scrollMinDwellMillis` for
  hand-built banners). While the reader scrolls past a slot too fast for it to become viewable, no
  auction starts for it (first load, page replacement or refresh); it is re-evaluated when scrolling
  slows down or stops. A request whose slot left the prefetch margin before Prebid answered is
  dropped before GAM is asked, so it never becomes an unrendered GAM response. New
  `setHostMotionState(hold, inZone)` lets the Flutter / React Native bridges report scrolling the
  native view cannot see. Diagnostics: `AUDZ load hold|release|drop`.

## 0.3.7

- **Banners are sized to the Prebid creative.** When a Prebid bid renders through a GAM creative of
  another size (a 300x250 bid in a 300x600 creative was left smaller and off-centre; a 300x600 bid
  in a 300x250 creative was cut off), the banner is resized to the winning `hb_size`. A creative GAM
  served itself keeps GAM's size. The Prebid creative is recognised by GAM's `Prebid` app event or,
  for creatives that never send it, by `hb_size` in the creative's markup, read for up to 1 s after
  `onAdLoaded`. On by default for every banner through `AudienzzAdViewHandler`
  (`resizeToPrebidCreative = false` turns it off); remote banners take it from the ad config's
  `config.resizeToPrebidCreative`. The proper fix is still in GAM: size the Prebid line items'
  creatives by `hb_size`.
- **`AudienzzRemoteBannerView.onAdSizeChanged`** is called with the Prebid creative's size when the
  banner was resized to it, for hosts that size the slot themselves (React Native, Flutter). A
  banner the owner has replaced no longer reports.

## 0.3.6

- **Gallery ads (`AudienzzGalleryAds`) for paged screens (ePaper).** Wraps the ad pages of a
  horizontal pager: each `AudienzzGalleryAdSlot(slotKey, adConfigId, pageIndex)` requests its
  remote-config banner once the reader is within the ad config's new `config.preloadDistancePages`
  (default 2) of its page, instead of when the screen opens or when the page is bound, and keeps it
  while pages are recycled (`bind(slotKey, container)`). Refresh is the ad config's
  `refreshTimeSeconds`, counted only while the ad is on screen. Pass the screen you report to
  `pageImpression`: leaving it and coming back keeps the ad (`keepsAdAcrossPages`), unless the ad
  config's new `config.refreshOnBack` is `true` (default `false`), which reloads it on return like
  any other banner. Feed the reader's position with `updatePosition(page)` (ViewPager2:
  `position + positionOffset`).
- **`AudienzzAdViewHandler.keepsAdAcrossPages`** (default `false`). When on, a banner that has
  loaded is only paused while its page is not the active one: the creative stays (no release, no
  blanking), no auction runs and no viewability or `placementVisible` is counted (an impression Google
  records meanwhile is recorded too, so the two agree); on return (page or foreground) its refresh
  resumes with the remaining eligible interval instead of a forced new auction. For bridges' gallery
  (ePaper) slots that a reader leaves for an article and comes back to. Set before `load`.
- **Fluid GAM size for remote banners.** An ad config can set `gamConfig.includeFluid: true`. The
  banner then also asks GAM for the fluid size next to its fixed `gamConfig.adSizes`, so fluid
  creatives such as GAM native styles can serve into the same slot (full width, height set by the
  creative). Prebid is unaffected and keeps bidding on `prebidConfig.adSizes`. Off when absent or
  not a JSON boolean. At least one fixed GAM size is still required. `getAdSize()` returns
  `AdSize.FLUID` after a fluid ad; use the view's measured size then. Analytics logs it as `fluid`.

## 0.3.5

- New analytics event `placementVisible` (banners) for fill rate: sent once per auction when at
  least 1 px of the slot is on screen with the app in the foreground after the auction ended,
  filled or not. Carries `auction_id` (same as `adImpression`), `slot_reload` and `ad_unit_code`.
  Never sent for a slot that does not appear; a refresh or leaving the page closes the auction.
- Analytics field `publisher_id` is renamed `sdk_id` (same ws-sdk-config id). Events queued by an
  older version are re-sent under the new name. Its value is the remote config's `sdkId`; before
  the config is available (or if it has none) it is the id passed to `initializeRemoteSdk`.
- Remote config is fetched from ws-sdk-config `sdks/{sdkId}` (and `sdks/{sdkId}/ad-configs`)
  instead of `publishers/{id}`. Same response; a server without the new route (HTTP 404) falls
  back to the old one.
- Fix analytics `consent_string` missing on pages reported before Prebid finished initializing
  (typically the first page of every session): the CMP's stored `IABTCF_TCString` is now read
  directly when Prebid has no value yet. A consent string set through `AudienzzTargetingParams`
  still takes precedence.

## 0.3.4

- **Behavior change: a remote banner without a refresh interval no longer refreshes.** When the ad
  config's `refreshTimeSeconds` is missing or `null`, the banner now has no periodic refresh (same
  as `0`) instead of the 10-second fallback introduced in 0.3.3. Explicit backend values are
  unchanged. Initial prefetch and page/foreground/interstitial recovery reloads still apply.
- Fix backend app volume being ignored: the publisher config's `gamConfig.appVolume` is now read
  (the SDK looked for `setAppVolume`, which the backend never sends, so ads always started muted).
  The legacy `setAppVolume` key is still accepted.

## 0.3.3

- Fix late SDK initialization followed by a translucent interstitial leaving the app permanently
  marked as backgrounded. Returning to the host without a new `onStart` now preserves foreground
  state, so new banners and page-return replacements can load. Real backgrounding still blocks
  refresh. This native fix is also required by the Flutter Android interstitial-return update.
- Banner periodic refresh now counts only eligible time, preserving the remaining interval across
  visibility, attachment, app, page, cover and publisher holds. Loading time is excluded.
- Remote banners use backend `config.refreshTimeSeconds`, defaulting to 10 seconds when absent/null.
  Positive intervals are honored without the old Prebid clamp; 0 disables periodic refresh.
  Initial prefetch and explicit page/foreground/interstitial recovery are unchanged.

## 0.3.0 (unreleased) — breaking: interstitial formats and API frameworks are backend-controlled

- **Breaking: `AudienzzMultiformatAdHandler.load` callback is now `(AudienzzBidInfo,
  AdManagerAdRequest) -> Unit`.** Load the request it hands back in Google; it carries global
  targeting, the SDK's keys and Prebid's bid keys. A request rebuilt from your builder carries none
  of them, because the builder is no longer modified.
- **Publisher key-values and the SDK's never clear each other.** Global targeting and `au_sdk` were
  written into the publisher's retained request builder, so a global key-value removed later kept
  being sent on every refresh, and the SDK's keys ended up in the publisher's builder (rewarded and
  multiformat too). They are now applied to each built request; the builder is never modified.
- `prebidConfig.format` (`banner` / `video` / `bannerAndVideo`, default `bannerAndVideo`) and
  `prebidConfig.apis` (default `[3, 5, 6, 7]`) now decide what every interstitial requests.
  Validated, and resolved once per accepted load. See `docs/interstitial-capabilities.md`.
- **Removed:** `AudienzzInterstitialAdUnit(configId, adUnitFormats)` and
  `(configId, adUnitFormats, adSizes)`. Use `(configId)` or `(configId, minWidthPerc, minHeightPerc)`.
- An interstitial's `bannerParameters.api`, `videoParameters.api` and `impOrtbConfig` `api` /
  format keys are ignored; their other settings are kept.
- The remote interstitial now requests banner **and video** by default (it requested banner only)
  and gets playable video parameters when video is asked for. Set `"format": "banner"` in the
  backend to keep a placement banner-only. Malformed `format` / `apis` no longer drop the config.

## [0.1.7] — 2026-08-19

Hardening release: fixes the refresh-loop, lifecycle, callback, remote-config, and
targeting issues found in the July 2026 audit. No breaking changes. (0.1.6 was skipped.)

### Fixed

- **Duplicate/parallel banner refresh loops** — a banner no longer spawns extra
  self-re-arming Prebid refresh loops on prefetch/scroll/resume, which was inflating
  ad-request volume and invalid-traffic exposure.
- **Prefetched off-screen banners refreshing forever** — a banner loaded off-screen no
  longer auto-refreshes at 0% viewability; refresh stops until it enters the viewport.
- **Rendering-API interstitial callbacks dying after the first event** — publisher
  listeners (`onAdDisplayed/Clicked/Closed/Failed`) keep firing, so `onAdClosed`-chained
  reloads work again.
- **Duplicated banner callbacks & analytics after refresh** — click/impression callbacks
  and events are no longer multiplied by the number of refreshes.
- **Refresh requests firing while backgrounded** — `onPause()` now cancels the pending
  refresh; no ad requests off-screen or in the background.
- **Publisher `FullScreenContentCallback` overwritten** — interstitial/rewarded preserve a
  callback you set on the ad instead of clobbering it.
- **Detached/recycled ad views treated as visible** — prevents per-frame refresh storms in
  `RecyclerView` reuse; one-shot visibility listeners no longer leak.
- **Remote-config banners blank on cold start** — the first banner waits for the initial
  config fetch instead of returning empty with no retry.
- **One bad remote config discarding all configs** — ad-unit configs are decoded
  individually; a malformed entry is skipped, not fatal.
- **Stale refresh requests** — refreshed banner auctions carry the current
  PPID/consent/targeting instead of values frozen at first load.
- **Consent set before init silently dropped** — GDPR/COPPA/consent values set before
  `initializeSdk` are buffered and applied once init completes.
- **Remote-config interstitial silent failures** — reported via `Events.onError(reason)`;
  `destroy()` releases the loaded ad.
- **Reloading a remote banner leaking a refresh loop** — the previous ad unit/view is
  destroyed before rebuilding.
- **Sticky ad wrapper overwriting the host's scroll listener** — the wrapper now attaches
  additively to your `NestedScrollView`.

### Changed

- **Global ORTB is now a single canonical merge** of publisher ORTB + schain +
  custom-targeting keywords + SDK identity — targeting/schain calls no longer wipe each
  other. No action needed; QA may want to confirm a bid-request payload.
- **SDK retains the application context** instead of the Activity passed to
  `initializeSdk`, fixing an Activity leak.

### Added

- **`AudienzzAdViewHandler.destroy()`** — stops smart refresh, cancels pending refreshes,
  and destroys the underlying Prebid ad unit. Call it from your view/Activity teardown
  (e.g. `onDestroy` / `onViewRecycled`).
- **`AudienzzRemoteConfigInterstitial.Events.onError(reason: String)`** — optional
  (default no-op) callback for config-missing / SDK-not-initialized / no-Activity-to-show
  cases.

### Notes

- Both API additions are additive and non-breaking.
- The rendering-API interstitial now hands your listener the **same**
  `AudienzzInterstitialAdUnit` instance across callbacks (previously a new wrapper each
  time).
- Muted-by-default GMA volume (introduced in 0.1.5) is unchanged.

## [0.1.5] — 2026-07-16

### Changed

- Mute GMA ads by default via `setAppMuted` (backend-driven): ads are muted when the
  backend-resolved app volume is 0 and audible when it is non-zero.

## [0.1.4] — 2026-07-06

### Added

- Backend-driven sticky-ads configuration.
- SDK name and version in keywords targeting.

### Fixed

- Replaced dev-api URLs with production endpoints.

[0.1.7]: https://github.com/audienzz/audienzz-android-sdk/compare/0.1.5...0.1.7
[0.1.5]: https://github.com/audienzz/audienzz-android-sdk/compare/0.1.4...0.1.5
[0.1.4]: https://github.com/audienzz/audienzz-android-sdk/compare/0.1.3...0.1.4
