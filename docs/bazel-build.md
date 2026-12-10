# Android SDK builds

Bazel compiles the SDK's Kotlin/Java sources, both JNI adapters, Android resources,
lint library, JVM tests, example APK, and instrumentation APK. It packages the
release AAR with the verified local runtime staged in `runtime/prebuilt` by default.
The runtime remains an imported artifact; SDK builds do not compile runtime Rust.

Use Python 3.11+, JDK 21, and the Android SDK with platform 36, build-tools
36.0.0, and NDK 29.0.14206865. Set `JAVA_HOME` and `ANDROID_HOME`. The launcher
uses an installed Bazelisk or downloads Bazelisk 1.27.0 with its release SHA-256;
`.bazelversion` pins Bazel 9.3.0. Kotlin compilation remains 2.0.21 with Java 17
bytecode and `-Xjvm-default=all`. Maven resolver lockfiles retain the owning
Gradle dependency versions, including its resolved Kotlin stdlib 2.1.20.

The `rules_kotlin` override retains its Kotlin 2.0 CLI builder and adapter.
Bazel rebuilds the complete upstream dependency-tracking and skip-code-generation
plugin sources with the exact pinned compiler, since compiler plugins depend
on internal Kotlin APIs. Both the upstream source archive and builder release
are checksummed in the override. The compiler's coroutine runtime is preloaded
with its adapter so the compiler and worker do not load separate Kotlin types.
The published lint library uses a declared JDK 17 compiler, matching its owning
Gradle module. Android tools and Kotlin workers retain JDK 21. This keeps the
lint registry's PSI method references compatible with Android lint.

```sh
scripts/bazel/sdk.sh doctor
scripts/bazel/sdk.sh build
scripts/bazel/sdk.sh test
scripts/bazel/sdk.sh example
scripts/bazel/sdk.sh instrumentation
scripts/bazel/sdk.sh prepare --output build/maven-repository
```

`test` runs the ordinary SDK JVM tests and both lint rule suites. The live host
render smoke suite (`HostRenderSmokeTest`) and live native Nux machine contract
suite (`NuxMachineNativeHostTest`, run via Gradle `:nuxie-android:machineContractTest`)
remain separate. Test-only harnesses and fixture inputs are declared runfiles
and are absent from the AAR and sources JAR.
Production Java resources retain their original classpath paths, including the
pinned timezone bundle and Unicode license. Preparation compares their compiled
bytes to the source files and verifies the AAR still supports Android API 23.
The pinned Android rules have a one-line minimum-SDK floor patch to retain that
existing support level; their desugaring floor remains unchanged.
Lint tests receive the pinned Android API jar as declared runfiles and discover
it through a minimal SDK inside their private test scratch directory.
The debug example retains its original debug Activity, localhost cleartext
setting and asset-smoke fixtures. Its main and debug manifests are combined by
the Android rule's manifest merger, which also retains dependency permissions.
The instrumentation APK receives the SDK's production Activity through an
explicit manifest export.
Both debug APKs declare debugging in their generated application manifest and
package the arm64-v8a and x86_64 runtime/JNI libraries. The SDK AAR retains its
release application attributes.

`prepare` creates the AAR, sources, Javadoc, POM, Gradle module metadata and
checksum sidecars in a conventional Maven repository. `sdk-artifacts.json`
records their paths, sizes, hashes, source revision and selected runtime identity.
It also inventories `licenses/LICENSE` for downstream packages that consume
prepared artifacts without a source checkout.
It replaces only the requested Maven version and preserves unchanged artifacts'
modification times. Downstream SDKs use this stable interface:

```sh
NUXIE_RUNTIME_USE_LOCAL=0 scripts/bazel/sdk.sh prepare --output /absolute/maven/repository \
  --maven-version 0.2.0-ANDROID_SOURCE_REVISION
```

The 40-character revision suffix must equal the Android checkout's HEAD, and
source-addressed or signed preparation requires a clean committed SDK checkout.
Ignored generated/build outputs are exempt. Consumers of exact source pins must
reject `sourceDirty: true`; ordinary local development preparation records it.
`--sign` uses the existing release signing environment and requires
`NUXIE_RUNTIME_USE_LOCAL=0` for the public pinned runtime, as does source-addressed
preparation. The version defaults to the canonical root Gradle build version.
Publication scopes retain billing and coroutines as API dependencies.

Preparation also runs the existing binary compatibility validator directly on
the Bazel AAR's `classes.jar`, comparing it against the reviewed public API dump.
That validator task has no SDK source compilation dependency. The prepared AAR
must pass the two-ABI ELF alignment and portable JNI dependency-name checks.

For local runtime development, first build its Android distribution and run
`scripts/stage-runtime.sh /absolute/runtime/checkout`. Then use
`scripts/bazel/sdk.sh build`. Unset or `NUXIE_RUNTIME_USE_LOCAL=1` verifies both
ABI libraries and the header against `runtime/local-artifact.json`; missing or
invalid staging stops the build without downloading. `NUXIE_RUNTIME_USE_LOCAL=0`
imports the pin in `runtime/artifact.json`. Release publishing requires `=0`.

Gradle remains the independent public API, Android lint and AGP release-packaging
oracle. `scripts/bazel/sdk.sh check` runs Bazel tests/builds followed by the
repository's Gradle checks and 16 KiB release verification. `api-check` and `lint`
run those individual checks. `providers` retains the RevenueCat/Superwall example
build/test and provider-selection drivers; their dependencies stay outside the
SDK artifact.

`host-render --input /absolute/release --output /absolute/frames --frames 3
--step-ms 16` runs `//:host_render_harness`. Bazel compiles the existing host
Kotlin harness and JNI C adapter, preserving their internal SDK access, release
descriptor import, rendering and output manifest. The host JNI link imports the
explicit `NUXIE_HOST_CAPI_LIB` as a watched source input and verifies the same
five required scripting exports. It uses the verified SDK runtime header and
the declared JDK JNI headers, and loads the selected library from runfiles.
Absolute checkout paths are absent from native compile/link arguments.

`host-render-smoke` runs the four existing live tests through
`//:host_render_smoke` in a separate JVM. Both frontends require a macOS or Linux
scripting-enabled host runtime. Vulkan/loader environment variables are retained.
The wrapped JUnit runner requires an XML report with an executed test method;
an empty or entirely skipped run fails instead of qualifying the host renderer.
Host harness sources and libraries remain outside the published Android AAR.
See [UNIV-4194](https://universe.basis.dev/issue/UNIV-4194) for the parent headless
driver's qualification and adoption.

```sh
scripts/bazel/sdk.sh instrumentation-run --serial "$ANDROID_SERIAL" \
  --class ai.nuxie.sdk.presentation.NativeSemanticsDeviceTest
```

The instrumentation APK includes the original fixture assets, test Activities,
runner, SDK and both native ABIs. It uses the existing standalone
`ai.nuxie.sdk.test` application and can be installed/run on the device matrix.
The frontend verifies the runner's completion and test results in addition to
the `adb` exit code, including failures, crashes, and runs that execute no tests.

## Worktree caches

Bazel shares action products, dependency downloads, and fetched repositories
with `nuxie-runtime` and the other Nuxie SDKs under `~/.cache/nuxie/bazel`.
Each checkout retains its own output base, `bazel-*` links, and prepared SDK
outputs. Matching compile actions reuse the shared cache across worktrees.

Set an absolute `NUXIE_BAZEL_CACHE_DIR` when using `scripts/bazel/sdk.sh` to
relocate only the reusable caches. `NUXIE_ANDROID_BAZEL_OUTPUT_BASE`, when
explicitly set, must be unique to the checkout. `NUXIE_BAZEL_OUTPUT_USER_ROOT`
can be shared: Bazel derives separate output bases underneath it for each
checkout. Run `python3 -B -m unittest discover -s scripts/bazel -p 'test_cache.py'`
for the cache override checks.

`NUXIE_BAZEL_JOBS` defaults to 2. `NUXIE_BAZEL_BIN` selects an existing launcher.
`NUXIE_BAZEL_BATCH=1` (or `CI=1`) avoids a persistent Bazel server; set it to `0`
to keep a local server. System and home bazelrc files are excluded so declared
workspace toolchains and cache configuration apply consistently. The nested
semantic-fixture workspace uses the same caches and derives its own output base;
its optional output override is `NUXIE_ANDROID_FIXTURE_BAZEL_OUTPUT_BASE`.
Commands require at least 5 GiB of free disk before starting. Standalone CI
installs the checksummed launcher explicitly and preserves reusable caches.
Standalone Buildkite lanes source `scripts/bazel/ci-cache.sh`, matching the
installed root/runtime hook's sanitized agent directory under
`~/.nuxie-ci/editor-cargo-target/`. Existing cache, output-user-root and batch
overrides are preserved. The shared output-user-root contains a separate Bazel
output base for each repository checkout.

After intentionally changing Maven inputs, repin the owning hub:

```sh
REPIN=1 bazelisk run @sdk_maven//:pin
```

The other hubs are `test_maven`, `lint_maven`, and `docs_maven`. Their classpaths
are isolated from the published SDK. Commit updated resolver lockfiles alongside
the canonical dependency change and compare against owning Gradle resolution.
