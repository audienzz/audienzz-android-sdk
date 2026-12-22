# Teads mediation

Teads Media (formerly inRead: outstream video, also image) can serve into remote banner slots
(`AudienzzRemoteBannerView`, and the anchor and gallery ads built on it). Teads takes part through
Ad Manager as a **custom event** with Teads' own Google Mobile Ads adapter. It does not bid in
Prebid: Ad Manager picks Teads by the CPM set on its line item or yield group entry.

## App

1. Add Teads' Maven repository, next to `google()` and `mavenCentral()`:

   ```kotlin
   maven("https://teads.jfrog.io/artifactory/SDKAndroid-maven-prod")
   ```

2. Add the module, with the same version as the core SDK:

   ```kotlin
   implementation("com.audienzz:sdk-teads:<version>")
   ```

   It brings the Teads inApp SDK and Teads' adapter (6.3.0). Its consumer ProGuard rules keep what
   the core SDK looks up and silence Teads' optional Huawei dependency.

3. Recommended: tell Teads which article is on screen. Teads uses the URL for brand safety and
   context, and fills less without it. Set it before the page's ads load:

   ```kotlin
   AudienzzTeads.articleUrl = "https://example.com/article/123"
   ```

   Only absolute `http(s)://` URLs are sent. `AudienzzTeads.debugLogging = true` turns on Teads'
   own logging (debug builds only).

4. Let the slot's container wrap its content: a Teads creative has no fixed size (see below).

The publisher's `app-ads.txt` needs Teads' line: `teads.tv, <Teads publisher ID>, DIRECT, 15a9c44f6d26cbe1`.

## Ad Manager

Per Teads placement ID (PID, from Teads):

- A custom event (yield group entry, or a line item with an SDK-mediation creative) with
  - class name `tv.teads.adapter.admob.TeadsAdapter`,
  - parameter: the Teads PID,
  - a CPM.
- Targeting: the ad units to serve, **and the key-value `au_teads=1`**. The SDK sends that key only
  from apps that have the module and only for slots whose ad config does not switch Teads off, so
  apps without the Teads SDK never get a Teads response they cannot render.
- Sizes: the slot's sizes (Teads' sample requests 300x250). The SDK resizes the slot to the
  creative itself.

The iOS adapter class is `GADMAdapterTeadsBanner`: give the iOS ad units their own custom event.

Teads' test PIDs for Media: 84242, 127546, 127547, 128779, 128780 (never in production).

## Ad config

```json
"mediation": { "teads": { "enabled": false } }
```

switches Teads off for that slot: no `au_teads`, no Teads settings on the request. Absent (or
anything but a boolean) means on, as the app linking the module is the opt-in.

## What the SDK does

For each GAM ad view of a slot with Teads on:

- adds `au_teads=1` to the slot's key-values (SDK-owned, like `au_bp`);
- registers a listener with Teads' adapter and adds Teads' settings (listener key, article URL) to
  the network extras of every request;
- when Teads reports the creative's aspect ratio (on fill and while it plays), sizes the GAM ad view
  to the slot's full width and the height Teads computes for it, and reports the size through
  `AudienzzRemoteBannerView.onAdSizeChanged` (React Native and Flutter size their views from it);
- places Teads' ad opportunity tracker view behind the ad, in the slot;
- when a later refresh is filled by another source, gives the ad view its own size back;
- releases the listener when the slot is rebuilt or destroyed.

With diagnostics on (`AudienzzPrebidMobile.diagnosticsEnabled = true`) the log shows
`AUDZ mediation slot partners=teads`, `AUDZ mediation fill source=…` for every fill of such a slot,
and `AUDZ mediation resize widthDp=… heightDp=…`.
