# SDK decisions

## 2026-10-04: in-app links use Android Custom Tabs

Levi approved this runtime dependency in L3 of the phone events and links brief: "Yes, add it so both phones match."

Use `androidx.browser:browser` for Custom Tabs. Web targets `_self`, `_parent`, `_top`, and an omitted target stay in-app. `_blank` opens externally. Non-web schemes go to the system. Journey `in_app` and `external` use the same target function. This records the explicit spec decision required by the SDK dependency rule.

Browser 1.8.0 provides the required Java Custom Tabs API and works with the existing Kotlin 2.0 toolchain. The dependency is implementation-scoped.

References: [AndroidX Browser releases](https://developer.android.com/jetpack/androidx/releases/browser), [CustomTabsIntent](https://developer.android.com/reference/androidx/browser/customtabs/CustomTabsIntent).

## 2026-10-06: modal layers use Material bottom sheets

Levi approved Material's bottom sheet in Q2 of brief 10, confirmed by `10-start.md`. The native sheet owns its slide, dimming, back handling and drag to close. Covered layers keep their mounted screen active and playing, and disable input until revealed. Authored dismiss closes the top layer after its exit completes; scope all closes the Experience. Android back uses the native window's close policy, including full-screen layers, and respects closedby none.

Use the implementation-scoped `com.google.android.material:material:1.12.0` dependency. This is the explicit dependency decision required by `AGENTS.md`. Appearance uses Material's theme defaults; no custom corner, shadow or scrim values are introduced here.

References: [Material bottom sheets](https://github.com/material-components/material-components-android/blob/master/docs/components/BottomSheet.md), [BottomSheetDialog](https://github.com/material-components/material-components-android/blob/master/lib/java/com/google/android/material/bottomsheet/BottomSheetDialog.java).

## 2026-12-16: standalone `NuxFragment` exposes AndroidX Fragment as `api`

Standalone `NuxFragment` (`ai.nuxie.nux.NuxFragment`) extends `androidx.fragment.app.Fragment` rather than the deprecated platform `android.app.Fragment` (deprecated in API 28). Because `androidx.fragment:fragment:1.3.6` is already in the runtime closure of `com.google.android.material:material:1.12.0`, declaring `api(libs.androidx.fragment)` adds no new runtime dependency while placing `Fragment` cleanly on consumers' compile classpath.

References: [AndroidX Fragment releases](https://developer.android.com/jetpack/androidx/releases/fragment).

## 2026-12-17: optional `:nuxie-compose` companion artifact isolates Jetpack Compose dependencies

Tracked in `[UNIV-8721](https://universe.basis.dev/issue/UNIV-8721)`: core `:nuxie-android` remains 100% Jetpack Compose-free (enforced by `:verifyProviderBoundary` and `test_core_sdk_remains_free_of_jetpack_compose_dependencies`) so View/XML, React Native, Flutter, Unity, Unreal, and Godot hosts never inherit Compose dependencies.

Apps adopting Jetpack Compose opt into the separate `:nuxie-compose` companion module (`ai.nuxie.nux.compose.NuxView` over `NuxSurfaceView`). Its published runtime closure introduces `androidx.compose.runtime:runtime:1.7.8` (`api`), `androidx.compose.ui:ui:1.7.8` (`api`), and `androidx.lifecycle:lifecycle-runtime-compose:2.8.7` (`implementation`), compatible with the repository's Kotlin 2.0.21 compiler and `minSdk = 23`. In Bazel these dependencies live in an isolated `@compose_maven` lockfile (`scripts/bazel/locks/compose_maven_install.json`) completely separate from `@sdk_maven`.

References: [Jetpack Compose releases](https://developer.android.com/jetpack/androidx/releases/compose), [AndroidX Lifecycle releases](https://developer.android.com/jetpack/androidx/releases/lifecycle).
