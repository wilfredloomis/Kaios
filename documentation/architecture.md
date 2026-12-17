# Architecture

## Runtime flow

1. `MainActivity` hosts the Compose launcher, which lists installed packages and selects a ZIP through Android's Storage Access Framework.
2. `PackageValidator` streams the archive once to check the manifest, entry count, per-entry size, total expanded size, and path safety before anything is written.
3. `PackageArchive` extracts into private storage with traversal, native-binary, entry-count, single-file, and total-size limits. Ordinary app ZIPs wrapped in one directory are flattened. Exported packages containing `application.zip` are unwrapped through the same extractor and the same budget.
4. `LegacyViewportDetector` records the fixed screen the package was authored against, and `PermissionScanner` classifies its manifest permissions. Both are stored on the `InstalledApp` row.
5. `AppPlayerActivity` resolves a `CompatibilityProfile`, applies the per-app viewport override, and creates a `GeckoViewRuntime`.
6. `LoopbackServer` serves the package from `http://127.0.0.1:<port>` and injects `<script src="/__kaios_shim.js">` into every HTML document it serves.
7. `ShimProvider` assembles the compatibility layer for that profile; page JavaScript reaches native code by POSTing to `/__kaios_bridge`.
8. `MessageDispatcher` validates the method against `AllowedOperation` and routes it to the matching service.

## Package import formats

- Ordinary packaged apps and PWAs may store their manifest/resources at ZIP root or inside one enclosing directory.
- Supported manifests: `manifest.webapp`, `manifest.webmanifest`, `manifest.json`.
- Firefox OS/KaiOS export wrappers may contain `application.zip`, an outer `manifest.webapp`, and optional `metadata.json` / `update.webapp` files.
- Outer and nested ZIP entries share one extraction budget, so wrapping cannot raise the limits. Nested traversal and native-binary checks are identical to top-level checks.
- The inner payload manifest is authoritative when present; the outer manifest is used only as a fallback.
- Wrapper metadata and the nested archive are removed before the app is committed to private storage.

## Origin and permission model

- Every running package has a `http://127.0.0.1:<port>` origin, with the port allocated per launch.
- The compatibility shim is injected by the loopback server, so it reaches the package's own documents only. A top-level external page or a nested OAuth/login frame is served by Gecko directly and never sees the KaiOS layer.
- `GeckoViewRuntime` compares the requesting origin against the live loopback port before honouring a content permission request; external origins are denied.
- Geolocation and notification requests additionally require the matching permission in the package manifest. Camera and microphone requests require `camera` / `audio-capture`.
- Android runtime permissions are still requested from the hosting Activity and can be refused by the user independently.

## Bridge model

- The page-side entry point is `window.KaiOSHost.request(method, params)`.
- Requests are POSTed to `/__kaios_bridge` on the loopback origin and dispatched by `MessageDispatcher`.
- Only methods enumerated in `AllowedOperation` are reachable; anything else is rejected before a service is touched.
- Services cover battery, vibration, geolocation, notifications, alarms, settings, storage, contacts, camera, audio capture, mobile connection, Bluetooth, NFC, Wi-Fi, and FM radio.

## FM radio

Android exposes no public FM tuner API, so `FmRadioService` reaches for one by reflection
and reports honestly when it cannot find one.

- `android.hardware.radio.RadioManager` is the platform broadcast-radio service. It is a
  `@SystemApi` behind `ACCESS_BROADCAST_RADIO` (signature|privileged) and is not in the
  public SDK at all, so it is only reachable from a system/privileged install.
- `qcom.fmradio.FmReceiver` is Qualcomm's vendor receiver, which lives in a framework JAR
  that is only on a system app's classpath.
- `antennaAvailable` is the real wired-headset state read from `AudioManager`, because the
  headset cable is the FM antenna.

When neither backend opens, `enable()` rejects with the reason and `signalStrength` stays
0. That last detail is correctness, not just honesty: KaiOS radio apps scan the band by
stepping the frequency and keeping every point whose signal clears a threshold, so a
fabricated constant signal makes a scan report a station at all ~205 channel steps while
no audio ever plays.

## Network model

- Ordinary same-origin and normal web traffic uses Gecko's native networking stack.
- `/__kaios_proxy` exists for legacy `systemXHR`-style cross-origin reads. It accepts HTTPS only.
- Redirects are followed manually, and every hop is re-checked, so a public URL cannot redirect the proxy onto a loopback, link-local, private, carrier-grade-NAT, or IPv6 unique-local address.
- Proxy responses are size-bounded, and connect/read timeouts are enforced.
- `/__kaios_proxy?url=...&meta=1` reports the upstream status and the headers that decide
  whether a page may be framed, without transferring the body. A packaged app is served
  from `http://127.0.0.1:<port>`, so it is cross-origin with every remote site and
  `X-Frame-Options: SAMEORIGIN` refuses it just as `DENY` does. Page JavaScript cannot read
  those headers or reliably detect the refusal — a blocked frame simply stays blank — so a
  browser app has to ask before it frames. `LoopbackServer.isFrameable` implements the
  decision and is unit-tested.

## Viewport profiles

- `CompatibilityProfiles` supplies the nominal screen size, User-Agent, keyboard mode, and API set for generic web, KaiOS 2.x, KaiOS 3.x, and experimental KaiOS 4.x targets.
- `LegacyViewportDetector` overrides the profile's dimensions per package: manifest `orientation` wins, otherwise fixed `<canvas>` dimensions and CSS/JS size pairs are scored to choose 320 × 240 landscape or 240 × 320 portrait.
- A package may declare its own size with a `kai_runtime` block in the manifest (`viewport_profile`, `viewport_width`, `viewport_height`); `adaptive` opts out of the fixed facade entirely.
- The shim locks the viewport meta to that width and reports the same dimensions through `window.screen`, `screen.mozOrientation`, and `screen.orientation.type`, so apps that size themselves off `screen` agree with the layout.

## Loopback server

- Binds only to `127.0.0.1` on a free ephemeral port.
- Serves the package root with canonical-path containment, plus dedicated endpoints for the shim, key events, system messages, captured photos, audio recordings, device-storage reads, local files, and the proxy.
- Supports `GET`, `HEAD`, and single byte ranges for media playback.
- Provides media, HLS, subtitle, font, WASM, manifest, and document MIME types.

## Fullscreen and orientation

- `ContentDelegate.onFullScreen` tells the player a page entered DOM fullscreen. GeckoView
  does not resize itself for this, so `AppPlayerActivity` hides the status strip, keypad,
  KEYS toggle and system bars and gives the view the whole screen.
- `OrientationController.OrientationDelegate` implements `screen.orientation.lock()`. Gecko
  cannot rotate an Android activity, so without the delegate the lock fails and a landscape
  video is scaled to fill a portrait surface and cropped.
- A page's own lock wins. When none arrives within a short grace period, fullscreen falls
  back to landscape.
- Back exits fullscreen before it navigates.

## Input

- Hardware and virtual keypad events are published to a bounded journal and long-polled by the page from `/__kaios_keys`, so a key press survives a slow frame instead of being dropped.
- `KeyboardHandler` maps Android key codes onto KaiOS `SoftLeft` / `SoftRight` / `Enter` / arrow semantics.

## Compatibility APIs

The injected layer supplies pragmatic implementations for keypad events, Gamepad, `mozApps`, DeviceStorage, mobile connection (including dual-SIM and `mozIccManager`), wake locks, audio channels, system messages, contacts, alarms, settings, `MozActivity`, `mozL10n`, Web Share, Bluetooth, NFC, Wi-Fi, and selected native battery/network/location/notification functions.

Bridge-backed APIs talk to real Android services. The remainder are simulated so an app boots rather than throwing on a missing global. These are compatibility implementations, not exact replicas of KaiOS certified services.

## Testing

- `app/src/test` covers archive path safety, `application.zip` unwrapping and its shared budget, and legacy viewport detection.
- `tools/shim-smoke-test.mjs` extracts every embedded JavaScript block from `ShimProvider.kt`, parses it, and asserts the expected API surface — the Kotlin compiler does not check those raw strings.

## Remaining work

- Hosted (non-packaged) apps do not receive the compatibility layer, because injection is done by the loopback server rather than a WebExtension.
- Web Push and background execution.
- Downloads/save-as integration.
- Persistent per-origin permission management UI.
- Android instrumentation tests against a representative app corpus.
