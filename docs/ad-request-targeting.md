# Automatic ad-request targeting

Original-API banners (including RemoteBanners) and interstitials send these reserved GAM
custom-targeting keys automatically on Android, iOS, Flutter and React Native. No publisher
counter or new integration parameter is required.

| Key | Meaning | First value |
| --- | --- | --- |
| `au_page_seq` | Session sequence of the native `pageImpression` report | `1` |
| `au_slot` | Automatically assigned **banner** placement number within the page impression | `1` |
| `hb_refresh_count` | Additional admitted requests for this ad owner in this page impression | `0` |

Values are decimal strings. For example, on the first page, the second slot's first request
contains `au_page_seq=1`, `au_slot=2`, `hb_refresh_count=0`. Its next request has `hb_refresh_count=1`.
Refreshing that slot does not change the first slot's counter. Another `pageImpression` produces
`au_page_seq=2` and each slot starts at `hb_refresh_count=0` again.

## Page and slot ownership

- The native page coordinator owns the sequence. Re-reporting the same page, returning to it,
  or an automatic foreground report all increment it. Bridge echoes do not increment it again.
- Before the first report, `au_page_seq=0` explicitly means unreported. The SDK does not invent
  a page impression. Keep the normal integration contract: report the page before creating ads.
- Slot numbers follow SDK registration order, before lazy loading. They do **not** follow bid
  completion order. A lazy or publisher-paused first banner retains slot 1 when slot 2 loads first.
- Registration usually follows layout order, but the SDK cannot infer the position of views that
  have not been created. Virtualized lists, reverse creation, and later insertions can differ from
  visual top-to-bottom order. Numbers are stable within the page; existing requests are never
  renumbered after a layout change. Removed slots can leave gaps.
- Two ad instances using the same configuration are two slots. A retained RemoteBanner owner,
  managed Flutter banner, or React Native view shares its context with its replacement native
  ads. A wholly new banner owner is a new slot.
- Interstitials do not reserve banner numbers and omit `au_slot` from their requests, including
  any stale/publisher value under that reserved name. Their own `hb_refresh_count` still advances
  per admitted request and resets on a new page impression. A retained Flutter interstitial
  keeps this request-counter identity across successive prefetches.

## Request boundaries

Counters advance only when a request passes the SDK's gates and begins an auction. Coalesced
prefetches, readiness checks, visibility updates and rejected/blocked load attempts do not advance
it. An admitted retry or manual reload does advance it, even if that request fails or is later
cancelled. `hb_refresh_count` is therefore a request counter, not an impression counter.

Each request carries its own snapshot through Prebid and into Google. A subsequent page report
or refresh cannot relabel an outstanding request. Existing publisher targeting is preserved;
the SDK controls these reserved keys (`au_slot` is absent for interstitials). They are request-local, not global targeting. See
"Publisher key-values and the SDK's, side by side" below.

`hb_refresh_count` shares Prebid's `hb_` prefix, and Prebid iOS removes every `hb_` key from the
GAM request at the start of each auction. The SDK re-applies the request's own snapshot after
Prebid finishes and before GAM loads, so the key reaches GAM on every platform. Prebid Android
removes only the keys it applied itself.

These fields are independent of clickstream `slot_reload`, which remains a binary `0`/`1`.
No analytics schema or refresh scheduling behavior changes. Rendering-API requests are outside
this change. GAM-managed automatic refresh is not an SDK-owned request and does not advance
these counters; keep GAM automatic refresh unset, as required by the SDK-owned refresh setup.

## `au_mediationExcl` (own campaigns)

Publisher self-bookings and other own campaigns (Xandr line items with priority >= 17, or
roadblocks) win Xandr but can lose in GAM: at a price of zero (`hb_pb=0.00`) to AdX, and at any price
to the GAM floor prices. When the winning Prebid bid is a Xandr (`appnexus`) bid whose creative is
on the mediation-excluded list, **whatever its price**, the SDK adds `au_mediationExcl=1` to the GAM
request (as htag does on web); a GAM sponsorship line item targeting `au_mediationExcl=1` (with
`hb_size` creative targeting and the Prebid Universal Creative) then serves it above AdX and the
floors. All `hb_*` keys are left as Prebid set them.

- The list is the one htag uses for `excludedMediations.creativeIds`:
  `GET https://api.adnz.co/api/ws-appnexus-proxy/creatives/mediation-excluded` (JSON array of Xandr
  creative ids, global). Fetched at SDK configuration and refreshed every 30 minutes in the
  background (5 minutes after a failure), cached on disk.
- The creative id is the winning bid's `crid`, read from Prebid's bid response; no extra request.
- Like `au_sdk`, the key is the SDK's: a publisher value is removed, and every request without an
  own-campaign win has it cleared.
- Per publisher it can be switched off in the backend: `"mediationExclEnabled": false` at the top
  level of the publisher config (`GET …/publishers/{id}`) means the key is never sent (and, on iOS,
  no creative id lookup is made). Absent or `true` → on. The key changes delivery only where a GAM
  line item targets it, so switching it off matters for a publisher whose own GAM sponsorships
  would otherwise be overbooked.
- Banners through `AudienzzAdViewHandler` (remote banners, gallery ads and the bridges use it) and
  interstitials through `AudienzzInterstitialAdHandler` (also `AudienzzRemoteConfigInterstitial`).
  Rewarded and multiformat ad units do not send it. Interstitials need their own sponsorship line
  item in GAM, on the interstitial ad units, with interstitial `hb_size` creative targeting.

## `au_bp` and `au_sm` (sizes per slot)

Remote-config banners whose ad config has `config.fitFilter` or `config.sizeMapping` send:
- `au_bp`: the slot width in dp/pt, rounded down to 10;
- `au_sm`: the `minWidthDp` of the matched size-mapping rule, only when a rule matched.

Both go to GAM and Prebid. Like `au_sdk`, they are the SDK's own keys: a value under these names
from the ad config's `targeting` or from the publisher is never sent to GAM. It is not sent to Prebid
either while a block is on. See `docs/ad-sizes-per-slot.md`.

## Publisher key-values and the SDK's, side by side

The SDK preserves publisher key-values outside its reserved names, and a publisher can never remove or override the
SDK's. This holds for every original-API ad type on every platform: banners (including remote and
GAM-only ones), interstitials, remote interstitials, rewarded, native and multiformat.

Every auction's GAM request is assembled from four layers, later ones winning a name clash:

1. **The publisher's per-request key-values** — on the `AdManagerRequest` (iOS) or
   `AdManagerAdRequest.Builder` (Android) passed to the ad.
2. **Global targeting** — `addGlobalTargeting` (iOS `AUTargeting`, Android
   `AudienzzTargetingParams`, and the React Native / Flutter `Targeting` APIs, which forward to them).
3. **The ad's own key-values** — `addSlotTargeting` on the ad, over the ad config's `targeting`
   (see "Per-slot key-values" below).
4. **The SDK's keys** — `au_sdk`, `au_mediationExcl`, `au_bp`, `au_sm`, `au_page_seq`, `au_slot`, `hb_refresh_count` and any reserved
   bridge keys. `removeGlobalTargeting` / `clearGlobalTargeting` cannot remove them, and a publisher
   key of the same name is replaced (or removed for interstitial `au_slot`).

The layers are applied to a **new request for every auction**. The publisher's own request object
or builder is never modified, so one can serve several ads, and a global key-value added or removed
after an ad was created reaches that ad's next refresh.

Prebid then adds its bid keys (`hb_pb`, `hb_bidder`, …). On iOS, Prebid first deletes **every**
`hb_`-prefixed key from the request, the publisher's included; the SDK puts back everything Prebid
removed except the bid keys Prebid set in that auction. On Android, Prebid only removes keys it set
itself. Either way, a publisher key survives Prebid, and a Prebid bid key wins on its own name — a
publisher key cannot fake a bid. Avoid naming your own keys after Prebid's bid keywords.

## Per-slot key-values

Global targeting is the same for every ad. A key-value for **one** slot, such as
`position = wideboard_3` for the third wideboard on the home page, is set on the ad itself:

```kotlin
adUnit.addSlotTargeting("position", "wideboard_3")   // AudienzzAdUnit, AudienzzRemoteBannerView, AudienzzRemoteConfigInterstitial
```

`addSlotTargeting(key, values)`, `updateSlotTargeting`, `removeSlotTargeting`, `clearSlotTargeting`
and `getSlotTargeting` mirror the global API; `setSlotTargeting(map)` replaces all of the app's slot
keys at once (an empty map clears them), for declarative callers such as the React Native and
Flutter bridges. Changes apply from the ad's next auction. A remote-config banner or interstitial
accepts them before its ad config has arrived and hands them to the ad it builds.

An `AudienzzAnchoredBannerView` creates a new banner for every load, so set them on the anchor
(`anchor.setSlotTargeting(map)`), not on `anchor.banner`: the anchor keeps them across attaches and
hands them to each banner.

**From the ad config.** A remote-config ad also takes key-values from a top-level `targeting` object
in its ad config (next to `config`, `gamConfig` and `prebidConfig`), each value a string or a list
of strings:

```json
{ "id": "…", "config": { … }, "gamConfig": { … }, "prebidConfig": { … },
  "targeting": { "position": "wideboard_3", "zone": ["home", "top"] } }
```

Anything else in the object is ignored, and a malformed `targeting` never fails the ad config.

The ad config's key-values and the app's **add up**; neither overrides the other. A key both set is
sent with the values of both, each once: `"position": "wideboard_3"` in the ad config plus
`addSlotTargeting("position", "top")` sends `position=top,wideboard_3`. `addSlotTargeting(key, values)`,
`updateSlotTargeting`, `setSlotTargeting`, `removeSlotTargeting` and `clearSlotTargeting` change only
the app's values; the ad config's stay. `getSlotTargeting` returns what the next auction sends, both
together. *This field is a proposal for the ws-sdk-config backend; until the
backend sends it, slot key-values come from the app only.*

**Where they go, every auction:**

- **GAM**: layer 3 above. A slot key overrides a global key of the same name for this ad only; it
  cannot override the SDK's keys.
- **Prebid**: Prebid Mobile has an ad-unit-level global ORTB config (`AdUnit.setGlobalOrtbConfig`)
  that it deep-merges over the app-wide one (`TargetingParams.setGlobalOrtbConfig`) for that ad unit
  only. Key-values travel in `app.content.keywords` as one `key=value,key=value` string, and Prebid
  replaces a string rather than merging it, so the SDK sends the **combined** string for the slot,
  e.g. `department=accueil,position=wideboard_3`: the current global key-values with the slot's
  keys replaced and added. Everything else in the global config (schain, content data, SDK
  metadata) is untouched. An ad without slot key-values sends the global config unchanged.
  Multiformat ads (`AudienzzPrebidAdUnit`) have no ad-unit-level ORTB config in Prebid and take no
  slot key-values.

Keys may not contain `,` or `=` (they would break the string) and are dropped; a value with commas
is split into several values, as global targeting does.

*Open question:* whether Xandr matches its line-item key-value targeting on `app.content.keywords`
in app requests is not yet confirmed. Check with a request capture and Xandr debug before relying on
it.

## Internal extension point

Native `AudienzzAdRequestContext` / `AUAdRequestContext` retains logical slot identity, and a
page-local ledger produces immutable page/slot/refresh snapshots. Bridges transfer an opaque
identity, never calculate the counters themselves. Ledger entries contain no view/controller
references or publisher identifiers and are cleared at the next page impression.

Bridges require the matching native changes. Local verification uses the overrides in
`LOCAL_TESTING.md`; publish natives before updating the released bridge dependency pins.

### Android GMA compatibility

GMA 25.1.0 shares the builder's targeting Bundle with built requests and exposes no complete
request-copy API. The SDK detaches that Bundle on each newly built request, using a small
reflection adapter that matches fields by type/reference instead of obfuscated names. Consumer
R8 rules retain the necessary fields. Other publisher settings are untouched. The native tests
exercise real GMA objects and require old requests to retain their original targeting.
Re-run these tests when upgrading GMA. An unsupported GMA layout logs a warning and continues
loading, but request-object isolation is then unavailable. iOS uses Google's `NSCopying` support.
