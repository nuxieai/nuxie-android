# Changelog

## 0.12.1

Updates the embedded runtime to [nux-android-v0.14.0](https://github.com/nuxieai/nux/releases/tag/nux-android-v0.14.0).

**Breaking standalone bundle format change (`PRMP` v30 → v33):** `NuxBundleManifest.SUPPORTED_PLAN_FORMAT` is updated from `30` to `33` to match `nux-android-v0.14.0`. Standalone `.nux` bundles built for `0.12.0` (`planFormat: 30`) will be rejected by manifest and binary-header validation. Consumers using standalone bundles must rebuild with a PRMP v33-compatible `nux` compiler (`0.14.0+`), re-sign signed bundles, and increment the bundle `version` when anti-rollback protection is enabled (since `NuxAntiRollbackStore` rejects modified manifests at the same version).

Nux Android 0.14.0

Source: `611beb370e111ac9f621fcf730e29c3c3b309b46`
C ABI runtime: `0.14.0@611beb370e111ac9f621fcf730e29c3c3b309b46`

Pinned release cut:

- Rust 1.94.1
- Bazel 9.3.0 (`//crates/nux-capi:nux-capi__android__cdylib`)
- Android NDK 29.0.14206865
- Android API 23
- ABIs: arm64-v8a, x86_64
- Features: android-authored-wgsl, android-vulkan, machine, scripting
- Luau bytecode versions: 3..=11

Archive bytes: 7975580
Expanded bytes: 15464675
Archive SHA-256: `9f536ee2fcdfe8f17a8656d9789c02cd0d6b0e1b6645ddb69b25c03f820159d6`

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
