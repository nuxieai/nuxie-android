import groovy.json.JsonSlurper
import kotlinx.validation.KotlinApiBuildTask
import kotlinx.validation.KotlinApiCompareTask
import org.gradle.api.publish.maven.tasks.AbstractPublishToMaven
import org.gradle.plugins.signing.Sign

plugins {
  alias(libs.plugins.android.library)
  alias(libs.plugins.kotlin.android)
  `maven-publish`
  signing
}

@Suppress("UNCHECKED_CAST")
val nuxiePublication = JsonSlurper().parse(rootProject.file("scripts/bazel/publication.json")) as Map<String, Any>
fun publicationFields(name: String): Map<String, String> {
  @Suppress("UNCHECKED_CAST")
  return nuxiePublication[name] as Map<String, String>
}

// Reuse the independently maintained API validator against the actual Bazel
// publication. These tasks inspect a supplied JAR and do not compile SDK sources.
val bazelApiBuild = tasks.register<KotlinApiBuildTask>("bazelApiBuild") {
  inputJar.fileProvider(providers.gradleProperty("nuxieBazelApiJar").map { rootProject.file(it) })
  outputApiFile.set(layout.buildDirectory.file("bazel-api/nuxie-android.api"))
  runtimeClasspath.from(configurations.named("bcv-rt-jvm-cp-resolver"))
}
tasks.register<KotlinApiCompareTask>("bazelApiCheck") {
  group = "verification"
  description = "Checks the Bazel publication against the reviewed public API dump."
  projectApiFile.set(layout.projectDirectory.file("api/nuxie-android.api"))
  generatedApiFile.set(bazelApiBuild.flatMap { it.outputApiFile })
}

android {
  namespace = "ai.nuxie.sdk"
  publishing {
    singleVariant("release") {
      withSourcesJar()
      withJavadocJar()
    }
  }
  compileSdk = 36
  buildToolsVersion = rootProject.extra["nuxieBuildToolsVersion"] as String
  ndkVersion = rootProject.extra["nuxieNdkVersion"] as String

  defaultConfig {
    minSdk = 23
    consumerProguardFiles("consumer-rules.pro")
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }

  kotlinOptions {
    jvmTarget = "17"
    freeCompilerArgs += "-Xjvm-default=all"
  }

  testOptions {
    targetSdk = 36
    unitTests.isReturnDefaultValues = true
    unitTests.isIncludeAndroidResources = true
    // Native font qualification adds a Robolectric graphics sandbox; the full
    // suite exhausts the default worker heap even though isolated tests pass.
    unitTests.all { it.maxHeapSize = "1g" }
  }

  // runtimeFetch verifies the staged engine in runtime/prebuilt by default.
  // Set NUX_RUNTIME_USE_LOCAL=0 to fetch the pin in runtime/artifact.json.
  val runtimePrebuilt = rootProject.file("runtime/prebuilt")
  externalNativeBuild {
    cmake {
      path = file("src/main/cpp/CMakeLists.txt")
      version = "3.22.1"
    }
  }
  sourceSets.getByName("main") {
    jniLibs.srcDir(runtimePrebuilt.resolve("jniLibs"))
    resources.srcDir(layout.buildDirectory.dir("generated/runtime-notices"))
  }
  sourceSets.getByName("test") {
    // Give the dedicated host-only source tree friend access to SDK internals
    // by compiling it with JVM tests; it is never part of an Android variant/AAR.
    java.srcDir("src/hostRenderHarness/kotlin")
  }
  sourceSets.getByName("test").java.srcDir("src/sharedTest/kotlin")
  sourceSets.getByName("androidTest").java.srcDir("src/sharedTest/kotlin")
  sourceSets.getByName("androidTest").assets.srcDir(rootProject.file("fixtures"))
  defaultConfig {
    ndk {
      abiFilters += listOf("arm64-v8a", "x86_64")
    }
  }
}

val stageRuntimeThirdPartyNotices by tasks.registering(Copy::class) {
  dependsOn(rootProject.project(":runtime").tasks.named("fetch"))
  from(rootProject.file("runtime/prebuilt/THIRD_PARTY_NOTICES.md"))
  into(layout.buildDirectory.dir("generated/runtime-notices/META-INF"))
  rename { "NUX_THIRD_PARTY_NOTICES.md" }
}
tasks.matching { it.name.startsWith("process") && it.name.endsWith("JavaRes") }.configureEach {
  dependsOn(stageRuntimeThirdPartyNotices)
}

publishing {
  publications {
    register<MavenPublication>("release") {
      artifactId = "nuxie-android"
      afterEvaluate { from(components["release"]) }
      pom {
        name.set(nuxiePublication["name"] as String)
        description.set(nuxiePublication["description"] as String)
        url.set(nuxiePublication["url"] as String)
        licenses {
          license {
            name.set(publicationFields("license")["name"])
            url.set(publicationFields("license")["url"])
          }
        }
        developers {
          developer {
            id.set(publicationFields("developer")["id"])
            name.set(publicationFields("developer")["name"])
            url.set(publicationFields("developer")["url"])
          }
        }
        scm {
          connection.set(publicationFields("scm")["connection"])
          developerConnection.set(publicationFields("scm")["developerConnection"])
          url.set(publicationFields("scm")["url"])
        }
      }
    }
  }
  repositories {
    maven {
      name = "staging"
      url = uri(rootProject.layout.buildDirectory.dir("maven-repository"))
    }
  }
}

val releaseSigningKey = providers.environmentVariable("NUXIE_SIGNING_KEY")
fun requirePublishedRuntime() {
  check(providers.environmentVariable("NUX_RUNTIME_USE_LOCAL").orNull == "0") {
    "Release publishing requires NUX_RUNTIME_USE_LOCAL=0 for the pinned runtime."
  }
}
tasks.withType<AbstractPublishToMaven>().configureEach {
  doFirst { requirePublishedRuntime() }
}
tasks.withType<Sign>().configureEach {
  doFirst { requirePublishedRuntime() }
}
if (releaseSigningKey.isPresent) {
  signing {
    useInMemoryPgpKeys(releaseSigningKey.get(), providers.environmentVariable("NUXIE_SIGNING_PASSWORD").orNull)
    sign(publishing.publications["release"])
  }
}

dependencies {
  lintPublish(project(":nuxie-lint"))
  lintChecks(project(":nuxie-lint"))
  implementation(libs.androidx.sqlite.framework)
  implementation(libs.androidx.browser)
  // Brief 10 Q2: Material owns modal sheet presentation and drag dismissal.
  implementation(libs.google.material)
  // Standalone NuxFragment extends androidx.fragment.app.Fragment (already
  // shipped transitively via Material 1.12.0); expose as api for consumers.
  api(libs.androidx.fragment)
  // StoreProduct exposes ProductDetails, so Billing is part of consumers'
  // compile classpath. Use the plain artifact: billing-ktx ships Kotlin 2.2
  // metadata this repo's pinned compiler cannot read.
  api(libs.google.play.billing)
  // FeatureInfo exposes StateFlow; consumers must not rely on Billing's
  // incidental transitive coroutine dependency to compile that public API.
  api(libs.kotlinx.coroutines.android)
  implementation(libs.kotlinx.serialization.json)

  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.robolectric)

  androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.junit)
}

val hostCapiLibrary = providers.environmentVariable("NUXIE_HOST_CAPI_LIB")
val hostVulkanIcd = providers.environmentVariable("VK_ICD_FILENAMES")
val hostDyldLibraryPath = providers.environmentVariable("DYLD_LIBRARY_PATH")
val hostOperatingSystem = System.getProperty("os.name")
val hostIsMac = hostOperatingSystem.startsWith("Mac")
val hostIsLinux = hostOperatingSystem.startsWith("Linux")
val hostLibrarySuffix = if (hostIsMac) "dylib" else "so"
val hostBridgeDirectory = layout.buildDirectory.dir("host-render/native")
val hostBridgeLibrary = hostBridgeDirectory.map {
  it.file("libnuxie_runtime_android_host.$hostLibrarySuffix")
}

val compileHostRenderBridge by tasks.registering(Exec::class) {
  group = "host render"
  description = "Compiles the host JVM JNI adapter against scripting-enabled NUXIE_HOST_CAPI_LIB."
  inputs.file("src/main/cpp/nuxie_runtime_android.c")
  inputs.file("src/main/cpp/nuxie_audio_stream_android.c")
  inputs.file("src/main/cpp/nuxie_executor_jni.c")
  inputs.file("src/main/cpp/nux_machine_jni.c")
  inputs.file("src/main/cpp/nux_machine_abi.h")
  inputs.file("src/main/cpp/nuxie_jni_attachment.c")
  inputs.file("src/main/cpp/nuxie_jni_attachment.h")
  inputs.file(rootProject.file("runtime/prebuilt/include/nux_capi.generated.h"))
  hostCapiLibrary.orNull?.let { inputs.file(it) }
  outputs.file(hostBridgeLibrary)

  doFirst {
    check(hostIsMac || hostIsLinux) {
      "The host render JNI adapter supports macOS and Linux (found $hostOperatingSystem)."
    }
    val capi = hostCapiLibrary.orNull?.let(::file)?.canonicalFile
      ?: throw GradleException(
        "Set NUXIE_HOST_CAPI_LIB to nux_capi built with " +
          "`python3 tools/bazel/runtime.py build -p nux-capi --features android-authored-wgsl,android-vulkan,scripting`."
      )
    if (!capi.isFile) {
      throw GradleException("NUXIE_HOST_CAPI_LIB is not a file: $capi")
    }
    val requiredScriptingSymbols = listOf(
      "nux_file_new_empty",
      "nux_file_new_empty_android_vulkan",
      "nux_file_register_script",
      "nux_file_register_shader_with_trusted_wgsl",
      "nux_player_step_result_host_command",
      "nux_player_step_result_host_value",
      "nux_player_step_result_host_value_child",
    )
    val nm = ProcessBuilder("nm", "-g", capi.path)
      .redirectErrorStream(true)
      .start()
    val exportedSymbols = nm.inputStream.bufferedReader().use { it.readText() }
    if (nm.waitFor() != 0) {
      throw GradleException("Could not inspect symbols exported by $capi:\n$exportedSymbols")
    }
    val missingSymbols = requiredScriptingSymbols.filterNot(exportedSymbols::contains)
    if (missingSymbols.isNotEmpty()) {
      throw GradleException(
        "NUXIE_HOST_CAPI_LIB lacks required scripting symbols " +
          "${missingSymbols.joinToString()}. Build it with " +
          "`python3 tools/bazel/runtime.py build -p nux-capi --features android-authored-wgsl,android-vulkan,scripting`."
      )
    }
    val output = hostBridgeLibrary.get().asFile
    output.parentFile.mkdirs()
    val javaHome = file(System.getProperty("java.home"))
    val platformInclude = if (hostIsMac) "darwin" else "linux"
    val compiler = if (hostIsMac) "clang" else "cc"
    val linkMode = if (hostIsMac) "-dynamiclib" else "-shared"
    val command = mutableListOf(
      compiler,
      linkMode,
      "-fPIC",
      "-O2",
      "-DNUX_CAPI_ANDROID_VULKAN",
      "-DNUX_CAPI_ANDROID_AUTHORED_WGSL",
      "-I${javaHome.resolve("include")}",
      "-I${javaHome.resolve("include/$platformInclude")}",
      "-I${rootProject.file("runtime/prebuilt/include")}",
      file("src/main/cpp/nuxie_runtime_android.c"),
      file("src/main/cpp/nuxie_audio_stream_android.c"),
      file("src/main/cpp/nuxie_executor_jni.c"),
      file("src/main/cpp/nux_machine_jni.c"),
      file("src/main/cpp/nuxie_jni_attachment.c"),
      capi,
      "-Wl,-rpath,${capi.parentFile}",
    )
    if (hostIsLinux) command += "-Wl,-z,defs"
    command += listOf("-o", output)
    commandLine(command)
  }
}

// Executor qualification uses the real portable runtime and production JNI
// callbacks, without loading the rendering bridge or its GPU/scripting hooks.
val executorBridgeDirectory = layout.buildDirectory.dir("executor-contract/native")
val executorBridgeLibrary = executorBridgeDirectory.map {
  it.file("libnuxie_runtime_android.$hostLibrarySuffix")
}
val compileExecutorBridge by tasks.registering(Exec::class) {
  group = "verification"
  description = "Compiles the executor-only host JNI bridge against NUXIE_HOST_CAPI_LIB."
  dependsOn(":runtime:fetch")
  inputs.files("src/main/cpp/nuxie_executor_jni.c", "src/main/cpp/nuxie_jni_attachment.c",
    "src/main/cpp/nuxie_jni_attachment.h")
  inputs.file(rootProject.file("runtime/prebuilt/include/nux_capi.generated.h"))
  hostCapiLibrary.orNull?.let { inputs.file(it) }
  outputs.file(executorBridgeLibrary)
  doFirst {
    check(hostIsMac || hostIsLinux) { "Executor qualification supports macOS and Linux." }
    val capi = hostCapiLibrary.orNull?.let(::file)?.canonicalFile
      ?: throw GradleException("Set NUXIE_HOST_CAPI_LIB to a host nux_capi library (no GPU features required).")
    check(capi.isFile) { "NUXIE_HOST_CAPI_LIB is not a file: $capi" }
    val output = executorBridgeLibrary.get().asFile
    output.parentFile.mkdirs()
    val javaHome = file(System.getProperty("java.home"))
    val platformInclude = if (hostIsMac) "darwin" else "linux"
    commandLine(buildList<Any> {
      add(if (hostIsMac) "clang" else "cc")
      add(if (hostIsMac) "-dynamiclib" else "-shared")
      addAll(listOf("-fPIC", "-O2", "-pthread", "-I${javaHome.resolve("include")}",
        "-I${javaHome.resolve("include/$platformInclude")}",
        "-I${rootProject.file("runtime/prebuilt/include")}",
        file("src/main/cpp/nuxie_executor_jni.c"), file("src/main/cpp/nuxie_jni_attachment.c"),
        capi, "-Wl,-rpath,${capi.parentFile}"))
      if (hostIsLinux) add("-Wl,-z,defs")
      addAll(listOf("-o", output))
    })
  }
}

tasks.register<Test>("executorContractTest") {
  group = "verification"
  description = "Runs the real native executor lifecycle contracts without rendering or a device."
  dependsOn(compileExecutorBridge, "compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac",
    "processDebugUnitTestJavaRes")
  testClassesDirs = tasks.named<Test>("testDebugUnitTest").get().testClassesDirs
  classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
  filter.includeTestsMatching("ai.nuxie.sdk.runtime.RuntimeExecutorHostTest")
  maxParallelForks = 1
  forkEvery = 1
  // Load the isolated executor bridge through the ordinary library loader.
  // The rendering harness's separate loader requires Vulkan and scripting.
  environment("NUXIE_HOST_CAPI_LIB", "")
  systemProperty("java.library.path", executorBridgeDirectory.get().asFile.absolutePath)
  hostCapiLibrary.orNull?.let { systemProperty("nuxie.executor.capi.lib", file(it).absolutePath) }
  jvmArgs("-Xcheck:jni")
  inputs.file(executorBridgeLibrary)
}

// Host JVM JNI qualification for `nux_machine_jni.c` against a real `nux-machine-capi`
// staticlib (`.a`) or shared library (`.dylib`/`.so`) without needing an Android device.
val hostMachineCapiLibrary = providers.systemProperty("nux.machine.capi.lib")
  .orElse(providers.gradleProperty("nux.machine.capi.lib"))
  .orElse(providers.environmentVariable("NUX_HOST_MACHINE_CAPI_LIB"))
val machineBridgeDirectory = layout.buildDirectory.dir("machine-jni/native")
val machineBridgeLibrary = machineBridgeDirectory.map {
  it.file("libnux_machine_android_host.$hostLibrarySuffix")
}
val compileMachineBridge by tasks.registering(Exec::class) {
  group = "verification"
  description = "Compiles the Nux machine host JNI bridge against NUX_HOST_MACHINE_CAPI_LIB."
  inputs.files(
    "src/main/cpp/nux_machine_jni.c",
    "src/main/cpp/nux_machine_abi.h",
    "src/main/cpp/nuxie_jni_attachment.c",
    "src/main/cpp/nuxie_jni_attachment.h",
    "src/main/cpp/nuxie_logging_policy.h",
  )
  hostMachineCapiLibrary.orNull?.let { inputs.file(it) }
  hostCapiLibrary.orNull?.let { inputs.file(it) }
  outputs.file(machineBridgeLibrary)
  doFirst {
    check(hostIsMac || hostIsLinux) { "Machine JNI qualification supports macOS and Linux." }
    val machineLib = hostMachineCapiLibrary.orNull?.let(::file)?.canonicalFile
      ?: throw GradleException(
        "Set NUX_HOST_MACHINE_CAPI_LIB (or -Pnux.machine.capi.lib=...) to libnux_machine_capi.a/.dylib/.so built from nux-machine-capi.",
      )
    check(machineLib.isFile) { "NUX_HOST_MACHINE_CAPI_LIB is not a file: $machineLib" }
    val output = machineBridgeLibrary.get().asFile
    output.parentFile.mkdirs()
    val javaHome = file(System.getProperty("java.home"))
    val platformInclude = if (hostIsMac) "darwin" else "linux"
    commandLine(buildList<Any> {
      add(if (hostIsMac) "clang" else "cc")
      add(if (hostIsMac) "-dynamiclib" else "-shared")
      addAll(listOf(
        "-fPIC", "-O2", "-pthread",
        "-I${javaHome.resolve("include")}",
        "-I${javaHome.resolve("include/$platformInclude")}",
        file("src/main/cpp/nux_machine_jni.c"),
        file("src/main/cpp/nuxie_jni_attachment.c"),
      ))
      if (machineLib.extension == "a") {
        if (hostIsMac) {
          addAll(listOf("-Wl,-force_load", machineLib))
        } else {
          addAll(listOf("-Wl,--whole-archive", machineLib, "-Wl,--no-whole-archive"))
        }
      }
      if (hostIsLinux) addAll(listOf("-ldl", "-Wl,-z,defs"))
      addAll(listOf("-o", output))
    })
  }
}

tasks.register<Test>("machineHostTest") {
  group = "verification"
  description = "Runs real native Nux machine JNI qualification tests with -Xcheck:jni."
  dependsOn(compileMachineBridge, "compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac",
    "processDebugUnitTestJavaRes")
  testClassesDirs = tasks.named<Test>("testDebugUnitTest").get().testClassesDirs
  classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
  filter.includeTestsMatching("ai.nuxie.sdk.runtime.NuxMachineNativeHostTest")
  maxParallelForks = 1
  forkEvery = 1
  environment("NUXIE_HOST_CAPI_LIB", "")
  systemProperty("nux.machine.jni.lib", machineBridgeLibrary.get().asFile.absolutePath)
  hostMachineCapiLibrary.orNull?.let { systemProperty("nux.machine.capi.lib", file(it).absolutePath) }
  hostCapiLibrary.orNull?.let { systemProperty("nuxie.runtime.capi.lib", file(it).absolutePath) }
  jvmArgs("-Xcheck:jni")
  inputs.file(machineBridgeLibrary)
}

tasks.register<Test>("machineContractTest") {
  group = "verification"
  description = "Runs real native Nux machine JNI contracts with -Xcheck:jni."
  dependsOn(compileMachineBridge, "compileDebugUnitTestKotlin", "compileDebugUnitTestJavaWithJavac",
    "processDebugUnitTestJavaRes")
  testClassesDirs = tasks.named<Test>("testDebugUnitTest").get().testClassesDirs
  classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
  filter.includeTestsMatching("ai.nuxie.sdk.runtime.NuxMachineNativeHostTest")
  maxParallelForks = 1
  forkEvery = 1
  environment("NUXIE_HOST_CAPI_LIB", "")
  systemProperty("nux.machine.jni.lib", machineBridgeLibrary.get().asFile.absolutePath)
  hostMachineCapiLibrary.orNull?.let { systemProperty("nux.machine.capi.lib", file(it).absolutePath) }
  hostCapiLibrary.orNull?.let { systemProperty("nuxie.runtime.capi.lib", file(it).absolutePath) }
  jvmArgs("-Xcheck:jni")
  inputs.file(machineBridgeLibrary)
}

tasks.register<JavaExec>("hostRenderHarness") {
  group = "host render"
  description = "Renders a published Experience to deterministic headless Vulkan CPU frames."
  dependsOn(
    compileHostRenderBridge,
    "compileDebugUnitTestKotlin",
    "compileDebugUnitTestJavaWithJavac",
    "processDebugUnitTestJavaRes",
  )
  mainClass.set("ai.nuxie.sdk.hostrender.HostRenderHarnessKt")
  systemProperty("nuxie.host.jni.lib", hostBridgeLibrary.get().asFile.absolutePath)
  if (hostVulkanIcd.isPresent) environment("VK_ICD_FILENAMES", hostVulkanIcd.get())
  if (hostDyldLibraryPath.isPresent) {
    environment("DYLD_LIBRARY_PATH", hostDyldLibraryPath.get())
  }
  // Resolve the runtime classpath before Gradle builds the dependency graph,
  // so its runtime JAR producer runs even without a preceding unit-test task.
  classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
}

tasks.withType<Test>().matching {
  it.name.startsWith("test") && it.name.endsWith("UnitTest")
}.configureEach {
  filter.excludeTestsMatching("ai.nuxie.sdk.hostrender.HostRenderSmokeTest")
  filter.excludeTestsMatching("ai.nuxie.sdk.runtime.RuntimeExecutorHostTest")
  filter.excludeTestsMatching("ai.nuxie.sdk.runtime.NuxMachineNativeHostTest")
  // Host runtime selection is process-wide. Keep ordinary unit tests isolated
  // from a developer shell that happens to configure the live host harness.
  environment("NUXIE_HOST_CAPI_LIB", "")
  environment("NUX_HOST_MACHINE_CAPI_LIB", "")
  // A failed test prints its assertion's message, not only its class and line,
  // since the repository check keeps no test reports.
  testLogging {
    events(org.gradle.api.tasks.testing.logging.TestLogEvent.FAILED)
    exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
  }
}

tasks.register<Test>("hostRenderSmoke") {
  group = "host render"
  description = "Runs only the live host render smoke tests in a fresh worker JVM."
  dependsOn(
    "compileDebugUnitTestKotlin",
    "compileDebugUnitTestJavaWithJavac",
    "processDebugUnitTestJavaRes",
  )
  testClassesDirs = tasks.named<Test>("testDebugUnitTest").get().testClassesDirs
  classpath = tasks.named<Test>("testDebugUnitTest").get().classpath
  filter.includeTestsMatching("ai.nuxie.sdk.hostrender.HostRenderSmokeTest")
  maxParallelForks = 1
  forkEvery = 1

  if (hostCapiLibrary.isPresent) {
    dependsOn(compileHostRenderBridge)
    systemProperty("nuxie.host.jni.lib", hostBridgeLibrary.get().asFile.absolutePath)
    if (hostVulkanIcd.isPresent) environment("VK_ICD_FILENAMES", hostVulkanIcd.get())
    if (hostDyldLibraryPath.isPresent) {
      environment("DYLD_LIBRARY_PATH", hostDyldLibraryPath.get())
    }
  }
}

// The cross-SDK conformance fixtures live at the repository root; register
// them as test inputs so fixture-only changes re-run the tests instead of
// hitting Gradle up-to-date or build-cache reuse.
tasks.withType<Test>().configureEach {
  systemProperty("nuxie.repo.root", rootProject.projectDir.absolutePath)
  inputs.dir(rootProject.layout.projectDirectory.dir("fixtures"))
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("crossSdkFixtures")
  inputs.files(fileTree("src/androidTest/assets") { include("native-converter*/release-entry.json") })
    .withPathSensitivity(PathSensitivity.RELATIVE)
    .withPropertyName("nativeConverterReleaseFixtures")
}

// Native readiness invokes this module's test task; keep shipped lint rules qualified too.
tasks.matching { it.name == "test" || it.name == "check" }.configureEach {
  dependsOn(":nuxie-lint:test")
}
