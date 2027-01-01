# Changelog

## 0.18.0

- **TalkBack semantic accessibility for engine-drawn Experiences:** exposes headings, text, buttons, scroll regions, and interactive semantic nodes rendered by Nux to Android TalkBack via virtual `AccessibilityNodeInfo` bounds, focus traversal, screen-reader scroll forwarding, and double-tap activation.
- **Live-synthesized Luau audio (`Audio.start(...)`):** wires `nux_player_audio_processor_*` and `nux_audio_mixer_*` to a real-time native AAudio output stream (dynamically loaded for `minSdk = 23` compatibility) with `AudioTrack` `ENCODING_PCM_FLOAT` fallback, non-blocking mute/background reconciliation, and disconnect recovery.
- **Coexistence & migration support (Wave A & Wave E):** adds `passiveStoreSync` coexistence mode (default `true` with opt-out via `NuxieConfiguration.passiveStoreSync` / `Nuxie.setPassiveStoreSync`), `:example-adapty` reference adapter, and sync migration directives (`Nuxie.getMigrationState`, `Nuxie.isInMigrationCanaryCohort`, `NuxieBillingAuthority`, `NuxieConfiguration.allowRemoteBillingAuthoritySwitch`).
- **Embedded runtime performance & Primer updates (`nux-android-v0.20.0`):** direct-to-screen leading shaders, static leaf box filter and shader caches, Primer-native instance overrides, preview route jump, and native `appId` verification on identity-bound v1 manifests.

Updates the embedded runtime to [nux-android-v0.20.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.20.0).

Nux Android 0.20.0

Source: `26d4eb69370589345adfd748b0766772d41bbe01`
C ABI runtime: `0.20.0@26d4eb69370589345adfd748b0766772d41bbe01`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 7257469
Expanded bytes: 12579793
Archive SHA-256: `bd031824527ca51ec033df7ff26a82ea27a00f604fd5189e50cd9d1f1ad74bfc`

## 0.17.0

Updates the embedded runtime to [nux-android-v0.19.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.19.0).

- **Breaking standalone bundle & wire format change (`PRMP` v37 → v44, wire v7 → v8):** `NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT` and `SUPPORTED_PLAN_FORMAT` enforce a strict `PRMP` v44 floor to match `nux-android-v0.19.0` (adding mutation `then(val)`/`else(err)` failure handling, `parse_digits`/`parse_int`/`parse_number`/`append` builtins, generalized `presentationend=` and reactive `e.presented`, anchored overlays + declarative `focus=`/`blur=`, single-flight `drop` default mutation mode + explicit `latest`, associated-value enums, declarative resource `retry=backoff(...)`, and strict `WIRE_VERSION = 8`). Standalone `.nux` bundles built for `0.16.x` (`planFormat: 37`) or earlier are rejected fail-closed; rebuild bundles with `nux@0.19.0+`.

Nux Android 0.19.0

Source: `ff814b3301eff225168321ec459d9e501bcb3a19`
C ABI runtime: `0.19.0@ff814b3301eff225168321ec459d9e501bcb3a19`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 7217265
Expanded bytes: 12497841
Archive SHA-256: `51545bd524c8801fb9aec6412ae73c2362ef7aab5388b76a9854fd20f414055d`

## 0.16.0

- **Breaking standalone bundle format change (`PRMP` v36 → v37, wire v7):** `NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT` and `SUPPORTED_PLAN_FORMAT` enforce a strict `PRMP` v37 floor to match `nux-android-v0.18.0` (adding unified `needs` capabilities, `app.open` / `AppOpen`, and finite owed timed tasks `within <dur> [else <action>]`). Standalone `.nux` bundles built for `0.15.x` (`planFormat: 36`) or earlier pre-v37 plans are rejected by manifest and binary-header validation. Rebuild standalone bundles with a PRMP v37-compatible `nux` compiler (`0.18.0+`), re-sign signed bundles, and increment the bundle `version` when anti-rollback protection is enabled (since `NuxAntiRollbackStore` rejects modified manifests at the same version).
- **SDK custom data (`sdk_public_read`, `GET /v1/custom-data`) and signed customer identity proofs:** adds cached public custom-data read APIs (`Nuxie.getPublishedCustomData`, `Nuxie.getPublicCustomRecords`, `Nuxie.getPublishedCustomTypeDefinitions` with `SdkCustomDataFilter`, `SdkPublicCustomData`, `SdkExposedCustomRecord`, and `SdkExposedCustomTypeDefinition`), authenticated no-store customer-scoped reads via `Nuxie.fetchCustomData` (`GET /v1/custom-data`, `SdkCustomerCustomData`, and `SdkCustomDataException`), and in-memory signed HMAC-SHA256 customer identity proof support via `Nuxie.identify(..., proof = ...)`, `Nuxie.setIdentityProof`, and `Nuxie.getIdentityProof`.

Updates the embedded runtime to [nux-android-v0.18.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.18.0).

Nux Android 0.18.0

Source: `f8ddd659a0dbf21eb2e18356ce8a972ceed98eec`
C ABI runtime: `0.18.0@f8ddd659a0dbf21eb2e18356ce8a972ceed98eec`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 6821459
Expanded bytes: 11838692
Archive SHA-256: `52af95d42dd66296e290d303dec7b7c6d13799b7a043f309e1e1e80ea558495e`

## 0.15.1

- **Preview `Show` sync ordering:** Defers `/v1/wait` preview push commands when `changed == true` until the follow-up `/v1/sync` publishes the updated Draft catalog (without coalescing onto pre-change syncs), delivers preview commands off the serial sync lane once a non-deferred sync completes, and gates unseen periodic heartbeat commands on a post-push sync while respecting `Retry-After`.
- **Smooth preview live-swap without premature dismissal:** Keeps the currently showing preview Experience visible in `NuxHost` while the updated `.nux` plan downloads and opens, then awaits full sheet/dialog dismissal and copy release before queuing the replacement.
- Keeps the embedded runtime pinned at [nux-android-v0.17.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.17.0) (C-API ABI v5, `PRMP` v36, archive SHA-256 `bd67c81f134f02d175e478088f8f9a8dcfe8ca475b56115f3e6ef0780cbb9b66`).

## 0.15.0

- Adds Host-App QR preview link handling and unified deep-link routing (`NuxieDeepLinkResult`, `Nuxie.handleDeepLinkSync`, `Nuxie.handleIntentSync`, and unified `Nuxie.handleDeepLink` / `Nuxie.handleIntent`), build-gated preview authorization (`NuxiePreviewMode`, `NuxieConfiguration.previewMode`), and automatic merged `AndroidManifest.xml` URL scheme discovery (`NuxieConfiguration.previewUrlScheme`, `X-Nuxie-URL-Schemes`), including split-APK base-APK cookie scanning, confirmation dialog rotation rebinding and resumed-activity attachment, full web-claim identity pinning, and cancellation-safe deep-link admission.
- **Breaking change — retires `NuxieRuntimeMode.STAGING` and the `pk_draft_` staging namespace:** removes `NuxieRuntimeMode.STAGING` from the public API (`NuxieRuntimeMode` now exposes `PRODUCTION` and `PREVIEW_SESSION` only) and removes `pk_draft_` staging storage namespace routing in favor of isolated `PreviewSession` links.
- Hardens Android system bars and `NuxMachine` modal presentation: requires the `nux_machine_scene_system_bars` JNI symbol on `nux-android-v0.17.0` (`RESOLVE_REQ`), adds an API 23–25 dialog navigation bar scrim sized from unconsumed `rootWindowInsets` stable navigation insets with physical gravity, and coordinates root sheet visibility with system bar updates.
- Keeps the embedded runtime pinned at [nux-android-v0.17.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.17.0) (C-API ABI v5, `PRMP` v36, archive SHA-256 `bd67c81f134f02d175e478088f8f9a8dcfe8ca475b56115f3e6ef0780cbb9b66`).

## 0.14.0

- Updates the embedded runtime from `nux-android-v0.16.0` to [nux-android-v0.17.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.17.0) (C-API ABI v5, zero legacy `.riv` engine code; `NuxAndroid.zip` reduced from 8.01 MB to 6.37 MB, `arm64-v8a/libnux_capi.so` reduced from 6.24 MB to 4.78 MB).
- **Breaking standalone bundle format change (`PRMP` v35 → v36):** `NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT` and `SUPPORTED_PLAN_FORMAT` enforce a strict `PRMP` v36 floor to match `nux-android-v0.17.0` (adding root `status-bar` and `home-bar` appearance fields to compiled components). Standalone `.nux` bundles built for `0.13.0` (`planFormat: 35`) or earlier pre-v36 plans are rejected by manifest and binary-header validation. Rebuild standalone bundles with a PRMP v36-compatible `nux` compiler (`0.17.0+`), re-sign signed bundles, and increment the bundle `version` when anti-rollback protection is enabled (since `NuxAntiRollbackStore` rejects modified manifests at the same version).
- Removes legacy `.riv` import paths, retired ABI v4 C-API wrappers, and `.riv` fixtures in favor of zero-`.riv` empty-surface command views (`NXCB`).
- Wires Primer root `status-bar` and `home-bar` appearance to Android `WindowInsetsControllerCompat` with modal edge-to-edge gating and inline stack ownership preservation.
- Adds `pk_draft` staging preview keys, W25 `PreviewSession` redemption, `show_experience` push delivery, and fail-closed HTTP 410 handling.

Nux Android 0.17.0

Source: `a9f419961e97c3181dd49ce5e6e725c03d7400d9`
C ABI runtime: `0.17.0@a9f419961e97c3181dd49ce5e6e725c03d7400d9`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 6372235
Expanded bytes: 11048259
Archive SHA-256: `bd67c81f134f02d175e478088f8f9a8dcfe8ca475b56115f3e6ef0780cbb9b66`

## 0.13.0

- Updates the embedded runtime from `nux-android-v0.13.0` to [nux-android-v0.16.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.16.0).
- **Breaking standalone bundle format change (`PRMP` v30 → v35):** `NuxBundleManifest.MIN_SUPPORTED_PLAN_FORMAT` and `SUPPORTED_PLAN_FORMAT` enforce a strict `PRMP` v35 floor to match `nux-android-v0.16.0`. Standalone `.nux` bundles built for `0.12.0` (`planFormat: 30`) or earlier pre-v35 plans are rejected by manifest and binary-header validation. Rebuild standalone bundles with a PRMP v35-compatible `nux` compiler, re-sign signed bundles, and increment the bundle `version` when anti-rollback protection is enabled (since `NuxAntiRollbackStore` rejects modified manifests at the same version).
- Adds multi-tier Android `Vibrator` / `VibratorManager` haptic playback (Phase 1 + Phase 2) via `NuxHapticAdapter`, `NuxHapticPreset`, `NuxHapticPulse`, and `NuxieConfiguration.hapticsEnabled` / `hapticAdapter`, supporting Luau scripting haptic host commands, Exit & Follow tracks, reusable `haptic <name>` tokens, and lifecycle-aware cancellation.
- Adds Phase 3C host-extensible auth, health, and system adapters (`NuxAuthAdapter` / `NuxDefaultAuthAdapter`, `NuxHealthAdapter` / `NuxUnavailableHealthAdapter`, and `NuxSystemAdapter` / `NuxDefaultSystemAdapter`) wired through `NuxExternRouter`, `NuxActivityResultBridge`, `NuxFragment`, `NuxSurfaceView`, and `NuxSession`.
- Expands `NuxAppAdapter` with exhaustive Android permission status & request APIs (including PRMP v35 `can_prompt` reporting), `openAppSettings(section)`, Play Store review/sheet outcomes (`NuxStoreReviewOutcome`, `NuxStoreSheetOutcome`), and `NuxManifestCapabilities.requiredCapabilities` / `hasHaptics`.
- Adopts Screen-1 asset promotion, deferred held reads, server-gate revalidation after async pre-start reads, off-screen disk prefetch retry hardening, and `NuxDevice` 421 reset fencing / `stateSequence` renewal floor parity.

Nux Android 0.16.0

Source: `3cbc514bf1d5955d051bb631bfe73e5c288f2b6b`
C ABI runtime: `0.16.0@3cbc514bf1d5955d051bb631bfe73e5c288f2b6b`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 8011679
Expanded bytes: 14695111
Archive SHA-256: `4bb13d16ce92bf7237ea8979f08699ab9924c7a374262ac8499bc26c4c6e9c50`

## 0.12.0

- Adds standalone zero-cloud Nux + Primer runtime APIs (`NuxLoader`, `NuxSurfaceView`, `NuxActivity`, `NuxPresenter`, `NuxPresentationHandle`, `NuxTrustPolicy`, `NuxSessionConfiguration`) for running compiled `.nux` bundles from APK assets, local disk, or self-hosted HTTPS URLs without a Nuxie API key or cloud calls.
- Adds unified Ed25519 bundle signature verification (`nux.sig.v2`), trust-domain scoped monotonic anti-rollback version watermarks (`antiRollbackTrustDomain`), deduplicated `CACHE_FIRST_THEN_REFRESH` background refreshes, and checkpoint-preserving `NuxPresentationHandle.teardown()`.
- Adds the optional `:nuxie-compose` companion module exposing `@Composable fun NuxView(...)` over `NuxSurfaceView` while keeping `:nuxie-android` free of Jetpack Compose dependencies.
- Pins the published product `NuxMachine` native artifact [nux-machine-v0.12.0](https://github.com/nuxieai/nuxie-android/releases/tag/nux-machine-v0.12.0) alongside embedded Nux Android runtime [nux-android-v0.11.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.11.0).

## [0.11.0]

- Adds procedural `<scene3d>` Luau 3D + `Material3D` runtime support on Android Vulkan.
- Adds bounded Android `MediaPlayer`-backed `<scene3d>` audio playback (`Scene3dAudioPlayer` / `AndroidMediaPlayerScene3dBackend`) with voice limits, `(ownerId, path)` isolation, loop deduplication, mute/pause lifecycle handling, and deterministic temp-file cleanup.
- Updates the embedded runtime to [nux-android-v0.11.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.11.0).
- Updates the embedded NuxMachine native artifact to [nux-machine-v0.11.0](https://github.com/nuxieai/nuxie-android/releases/tag/nux-machine-v0.11.0).

Nux Android runtime 0.11.0

Source: `7c4b74b44693db91d4dc1aa28dc544414a0599d3`
C ABI runtime: `0.11.0@7c4b74b44693db91d4dc1aa28dc544414a0599d3`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 16718248
Expanded bytes: 45513892
Archive SHA-256: `9c882d995971e801b6f462bcf23709f6a8f3e5cdbf94eb42fe12728551975ce7`

## 0.10.0

Updates the embedded runtime to [nux-android-v0.10.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.10.0).

Nux Android runtime 0.10.0

Source: `96ea74a20ea3dd4ebe4d3b16d8c85ab87897844c`
C ABI runtime: `0.10.0@96ea74a20ea3dd4ebe4d3b16d8c85ab87897844c`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, scripting

Archive bytes: 15683287
Expanded bytes: 42957675
Archive SHA-256: `fc8caf2fd5572b9e9fbe428985ffc7ec352b97d386d790e0f01e74d5b80f25d5`

Android downloads and their release evidence use the `NuxAndroid` filenames.

## 1.1.0

Updates the embedded runtime to [android-runtime-v1.2.0](https://github.com/nuxieai/nuxie-runtime/releases/tag/android-runtime-v1.2.0).

Nuxie Android runtime 1.2.0

Source: `826d2cc24d4ee7ec0900ab32b00af8ef8e27f17b`
C ABI runtime: `1.2.0@826d2cc24d4ee7ec0900ab32b00af8ef8e27f17b`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, scripting

Archive bytes: 27181074
Expanded bytes: 77587703
Archive SHA-256: `75389537f1e30046615661f784b7efab92f651a7b9e4db90091aa2bcfd828985`

## 1.0.0

First public 1.0.0 release of the Nuxie Android SDK.

Uses [Android runtime 1.0.0](https://github.com/nuxieai/nuxie-runtime/releases/tag/android-runtime-v1.0.0) with a versioned, SHA-256 verified native artifact.
