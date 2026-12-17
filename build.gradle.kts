import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Properties
import java.util.UUID
import java.util.zip.ZipInputStream

plugins {
  alias(libs.plugins.android.application) apply false
  alias(libs.plugins.android.library) apply false
  alias(libs.plugins.kotlin.android) apply false
  alias(libs.plugins.kotlin.compose) apply false
  alias(libs.plugins.binary.compatibility.validator)
}

group = "ai.nuxie"
version = "0.11.0"

val androidToolchainFile = layout.projectDirectory.file("runtime/android-toolchain.properties").asFile
val androidToolchain = Properties().apply {
  androidToolchainFile.inputStream().use(::load)
}
fun requiredToolchainVersion(name: String): String =
  androidToolchain.getProperty(name)?.takeIf(String::isNotBlank)
    ?: throw GradleException("runtime/android-toolchain.properties must contain a non-empty '$name'.")

extra["nuxieNdkVersion"] = requiredToolchainVersion("ndkVersion")
extra["nuxieBuildToolsVersion"] = requiredToolchainVersion("buildToolsVersion")
val bundletoolVersion = requiredToolchainVersion("bundletoolVersion")
val bundletoolCli = configurations.create("bundletoolCli") {
  isCanBeConsumed = false
  isCanBeResolved = true
}
dependencies.add(bundletoolCli.name, "com.android.tools.build:bundletool:$bundletoolVersion")

apiValidation {
  ignoredProjects.add("example-app")
  ignoredProjects.add("example-revenuecat")
  ignoredProjects.add("example-superwall")
  ignoredProjects.add("nuxie-lint")
}

subprojects {
  group = rootProject.group
  version = rootProject.version
  tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    val override = providers.systemProperty("robolectric.dependency.repo.url").orNull
    if (!systemProperties.containsKey("robolectric.dependency.repo.url") && override.isNullOrBlank()) {
      systemProperty(
        "robolectric.dependency.repo.url",
        "https://maven-central.storage-download.googleapis.com/maven2",
      )
    }
  }
}

val verifyProviderBoundary = tasks.register("verifyProviderBoundary") {
  group = "verification"
  description = "Rejects example purchase-provider and Jetpack Compose dependencies in core SDK runtime configurations."
  doLast {
    val sdk = project(":nuxie-android")
    for (variant in listOf("debug", "release")) {
      val resolved = sdk.configurations.getByName("${variant}RuntimeClasspath")
        .resolvedConfiguration.resolvedArtifacts
      val leaked = resolved.filter {
        val group = it.moduleVersion.id.group
        group.startsWith("com.revenuecat") || group.startsWith("com.superwall")
      }
      check(leaked.isEmpty()) { "Purchase providers belong only in examples: ${leaked.map { it.moduleVersion.id }}" }
      val leakedCompose = resolved.filter {
        it.moduleVersion.id.group.startsWith("androidx.compose")
      }
      check(leakedCompose.isEmpty()) { "Jetpack Compose belongs only in :nuxie-compose: ${leakedCompose.map { it.moduleVersion.id }}" }
    }
  }
}

project(":nuxie-android").tasks.matching { it.name == "lint" }.configureEach {
  dependsOn(verifyProviderBoundary, ":example-revenuecat:test", ":example-revenuecat:lint")
  dependsOn(":example-superwall:test", ":example-superwall:lint")
  dependsOn(":example-app:testDebugUnitTest")
}

val runtimeDirectory = layout.projectDirectory.dir("runtime").asFile
val runtimeArtifactPin = runtimeDirectory.resolve("artifact.json")
val runtimeSizeBudget = runtimeDirectory.resolve("size-budget.json")
val runtimePrebuilt = runtimeDirectory.resolve("prebuilt")
val machineArtifactPin = runtimeDirectory.resolve("machine-artifact.json")
val machineSizeBudget = runtimeDirectory.resolve("machine-size-budget.json")
val machinePrebuilt = runtimeDirectory.resolve("machine-prebuilt")
val machineLocalProvenance = runtimeDirectory.resolve("local-machine-artifact.json")
val machineVerifier = layout.projectDirectory.file("scripts/bazel/machine_artifacts.py").asFile
val releaseVerifier = layout.projectDirectory.file("scripts/verify-android-release.py").asFile
val runtimeArtifactTests by tasks.registering(Exec::class) {
  group = "verification"
  description = "Checks runtime and NuxMachine selection, provenance and release publishing boundaries."
  commandLine(
    "python3", "-m", "unittest", "scripts/tests/test_runtime_artifacts.py",
    "scripts/tests/test_machine_artifacts.py",
    "scripts/tests/test_publish_maven_release.py", "scripts/tests/test_bazel_sdk.py",
  )
}
project(":nuxie-android").tasks.withType<Test>().configureEach {
  dependsOn(runtimeArtifactTests)
}
val requiredRuntimeArtifacts = setOf(
  "include/nux_capi.generated.h",
  "jniLibs/arm64-v8a/libc++_shared.so",
  "jniLibs/arm64-v8a/libnux_capi.so",
  "jniLibs/x86_64/libc++_shared.so",
  "jniLibs/x86_64/libnux_capi.so",
)
val requiredMachineArtifacts = setOf(
  "include/nux_machine.h",
  "jniLibs/arm64-v8a/libnux_machine_capi.so",
  "jniLibs/x86_64/libnux_machine_capi.so",
)

fun readJsonObject(file: File): Map<*, *> {
  val value = runCatching { JsonSlurper().parse(file) }
    .getOrElse { error -> throw GradleException("Could not read ${file.relativeTo(rootDir)}: ${error.message}", error) }
  return value as? Map<*, *>
    ?: throw GradleException("${file.relativeTo(rootDir)} must contain a JSON object.")
}

fun requiredString(json: Map<*, *>, field: String, file: File): String =
  (json[field] as? String)?.takeIf { it.isNotBlank() }
    ?: throw GradleException("${file.relativeTo(rootDir)} must contain a non-empty '$field' string.")

fun sha256(file: Path): String {
  val digest = MessageDigest.getInstance("SHA-256")
  Files.newInputStream(file).buffered().use { input ->
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
      val count = input.read(buffer)
      if (count < 0) break
      digest.update(buffer, 0, count)
    }
  }
  return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
}

fun deleteRecursively(path: Path) {
  if (!Files.exists(path)) return
  Files.walk(path).use { paths ->
    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
  }
}

fun atomicMoveDirectory(source: Path, destination: Path) {
  try {
    Files.move(source, destination, StandardCopyOption.ATOMIC_MOVE)
  } catch (error: AtomicMoveNotSupportedException) {
    throw GradleException(
      "Runtime installation requires atomic sibling-directory renames, but ${source.parent} does not support them.",
      error,
    )
  }
}

fun installSiblings(prefix: String, suffix: String): List<Path> =
  Files.list(runtimeDirectory.toPath()).use { paths ->
    paths
      .filter { path ->
        val name = path.fileName.toString()
        name.startsWith(prefix) && name.endsWith(suffix)
      }
      .toList()
      .sortedBy { it.fileName.toString() }
  }

fun recoverDirectoryInstall(
  targetDirectory: Path,
  siblingPrefix: String,
  label: String,
  validationFailure: (Path) -> String?,
) {
  val backups = installSiblings(siblingPrefix, ".backup")
  if (backups.isNotEmpty()) {
    // Never prune the last good tree on the strength of a directory merely
    // existing: a corrupted or tampered live tree would otherwise destroy
    // the only recoverable copy. Validate first; an invalid live tree is
    // discarded and the newest valid backup restored instead.
    val liveValid = validationFailure(targetDirectory) == null
    if (liveValid) {
      backups.forEach(::deleteRecursively)
    } else {
      val recovery = backups
        .sortedWith(
          compareByDescending<Path> { Files.getLastModifiedTime(it).toMillis() }
            .thenByDescending { it.fileName.toString() },
        )
        .firstOrNull { backup -> validationFailure(backup) == null }
      if (recovery != null) {
        if (Files.exists(targetDirectory)) {
          deleteRecursively(targetDirectory)
          logger.lifecycle("Discarded an invalid $label tree in favor of its backup.")
        }
        atomicMoveDirectory(recovery, targetDirectory)
        backups.filter { it != recovery }.forEach(::deleteRecursively)
        logger.lifecycle("Recovered $label from an interrupted installation.")
      }
    }
  }
  installSiblings(siblingPrefix, ".tmp").forEach(::deleteRecursively)
}

fun recoverRuntimeInstall(validationFailure: (Path) -> String?) {
  recoverDirectoryInstall(runtimePrebuilt.toPath(), ".prebuilt-", "runtime/prebuilt/", validationFailure)
}

fun artifactFiles(directory: Path): Set<String> {
  if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) return emptySet()
  return Files.walk(directory).use { paths ->
    paths
      .filter { path ->
        if (Files.isSymbolicLink(path)) {
          throw GradleException("Artifact directory must not contain symlinks: ${directory.relativize(path)}")
        }
        Files.isRegularFile(path)
      }
      .map { directory.relativize(it).toString().replace(File.separatorChar, '/') }
      .filter { it != ".artifact-checksum" }
      .toList()
      .toSet()
  }
}

fun artifactSize(directory: Path, requiredFiles: Set<String>, label: String): Long = requiredFiles.sumOf { relativePath ->
  val artifact = directory.resolve(relativePath)
  if (!Files.isRegularFile(artifact) || Files.isSymbolicLink(artifact)) {
    throw GradleException("$label artifact is missing $relativePath.")
  }
  Files.size(artifact)
}

fun artifactDigests(directory: Path, requiredFiles: Set<String>): Map<String, String> =
  requiredFiles.sorted().associateWith { relativePath -> sha256(directory.resolve(relativePath)) }

fun verifyArtifactSet(
  directory: Path,
  maximumBytes: Long,
  requiredFiles: Set<String> = requiredRuntimeArtifacts,
  label: String = "Runtime",
) {
  val actualFiles = artifactFiles(directory)
  if (actualFiles != requiredFiles) {
    val missing = (requiredFiles - actualFiles).sorted()
    val unexpected = (actualFiles - requiredFiles).sorted()
    val details = buildList {
      if (missing.isNotEmpty()) add("missing: ${missing.joinToString()}")
      if (unexpected.isNotEmpty()) add("unexpected: ${unexpected.joinToString()}")
    }.joinToString("; ")
    throw GradleException("$label artifact set is invalid ($details).")
  }

  val extractedBytes = artifactSize(directory, requiredFiles, label)
  if (extractedBytes > maximumBytes) {
    throw GradleException(
      "$label artifact size $extractedBytes bytes exceeds the committed budget of $maximumBytes bytes.",
    )
  }
}

fun writeChecksumManifest(
  directory: Path,
  archiveChecksum: String,
  requiredFiles: Set<String> = requiredRuntimeArtifacts,
) {
  val manifest = linkedMapOf(
    "archiveChecksum" to archiveChecksum,
    "files" to artifactDigests(directory, requiredFiles),
  )
  Files.writeString(
    directory.resolve(".artifact-checksum"),
    JsonOutput.prettyPrint(JsonOutput.toJson(manifest)) + "\n",
  )
}

fun cachedArtifactValidationFailure(
  directory: Path,
  expectedArchiveChecksum: String,
  maximumBytes: Long,
  requiredFiles: Set<String>,
  label: String,
  directoryLabel: String,
): String? {
  if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory)) return "$directoryLabel is missing"
  val manifestFile = directory.resolve(".artifact-checksum").toFile()
  if (!manifestFile.isFile) return "the checksum manifest is missing"

  val manifest = runCatching { readJsonObject(manifestFile) }
    .getOrElse { return "the checksum manifest is invalid: ${it.message}" }
  if (manifest["archiveChecksum"] != expectedArchiveChecksum) {
    return "the archive checksum pin changed"
  }

  val recordedFiles = manifest["files"] as? Map<*, *>
    ?: return "the checksum manifest has no per-file digests"
  if (recordedFiles.keys != requiredFiles) {
    return "the checksum manifest does not describe the complete $label artifact set"
  }
  val invalidDigest = recordedFiles.entries.firstOrNull { (path, digest) ->
    path !is String || digest !is String || !digest.matches(Regex("[0-9a-f]{64}"))
  }
  if (invalidDigest != null) return "the checksum manifest contains an invalid per-file digest"

  runCatching { verifyArtifactSet(directory, maximumBytes, requiredFiles, label) }
    .exceptionOrNull()
    ?.let { return it.message ?: "the $label artifact set is invalid" }

  for (relativePath in requiredFiles.sorted()) {
    val expectedDigest = recordedFiles[relativePath] as String
    val actualDigest = sha256(directory.resolve(relativePath))
    if (actualDigest != expectedDigest) {
      return "digest mismatch for $relativePath (expected $expectedDigest, got $actualDigest)"
    }
  }
  return null
}

fun cachedRuntimeValidationFailure(
  directory: Path,
  expectedArchiveChecksum: String,
  maximumBytes: Long,
): String? = cachedArtifactValidationFailure(
  directory = directory,
  expectedArchiveChecksum = expectedArchiveChecksum,
  maximumBytes = maximumBytes,
  requiredFiles = requiredRuntimeArtifacts,
  label = "Runtime",
  directoryLabel = "runtime/prebuilt/",
)

fun selectMachineMode(): String {
  val selection = providers.exec {
    commandLine(
      "python3", machineVerifier, "select",
      "--tree", machinePrebuilt,
      "--provenance", machineLocalProvenance,
      "--pin", machineArtifactPin,
      "--budget", machineSizeBudget,
      "--toolchain", androidToolchainFile,
    )
    isIgnoreExitValue = true
  }
  if (selection.result.get().exitValue != 0) {
    val detail = selection.standardError.asText.get().trim()
      .ifEmpty { "NuxMachine artifact selection failed." }
    throw GradleException(detail)
  }
  return selection.standardOutput.asText.get().trim()
}

fun <T> withMachineInstallLock(action: () -> T): T {
  val lockPath = runtimeDirectory.resolve(".machine-install.lock").toPath()
  Files.createDirectories(lockPath.parent)
  return FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
    channel.lock().use { action() }
  }
}

val runtimeFetch by tasks.registering {
  group = "runtime"
  description = "Verifies the staged local runtime, or fetches the pinned release when explicitly selected."
  inputs.file(runtimeArtifactPin)
  inputs.file(runtimeSizeBudget)
  // Deliberately do not declare prebuilt/ as a Gradle output: Gradle creates
  // declared output directories before task actions, which would leave an
  // empty prebuilt/ after a checksum failure. The local checksum manifest is
  // the task's content-integrity freshness check instead.

  doLast {
    val budget = readJsonObject(runtimeSizeBudget)
    val maximumBytes = (budget["maximumBytes"] as? Number)?.toLong()?.takeIf { it > 0L }
      ?: throw GradleException("runtime/size-budget.json must contain a positive 'maximumBytes' number.")

    val selection = providers.exec {
      commandLine(
        "python3", "scripts/bazel/runtime_artifacts.py", "select",
        "--tree", runtimePrebuilt, "--provenance", runtimeDirectory.resolve("local-artifact.json"),
        "--budget", runtimeSizeBudget,
      )
      isIgnoreExitValue = true
    }
    if (selection.result.get().exitValue != 0) throw GradleException(selection.standardError.asText.get().trim())
    if (selection.standardOutput.asText.get().trim() == "local") {
      logger.lifecycle("Using locally staged Nuxie runtime from runtime/prebuilt/.")
      return@doLast
    }

    // Validate and read the published pin through the exact same verifier used
    // by Bazel so recovery and download consume one validated snapshot.
    val pinVerification = providers.exec {
      commandLine(
        "python3", "scripts/bazel/runtime_artifacts.py", "verify-pin",
        "--pin", runtimeArtifactPin, "--print-json",
      )
      isIgnoreExitValue = true
    }
    if (pinVerification.result.get().exitValue != 0) {
      val detail = pinVerification.standardError.asText.get().trim()
        .ifEmpty { "runtime/artifact.json pin validation failed." }
      throw GradleException(detail)
    }
    val pin = runCatching { JsonSlurper().parseText(pinVerification.standardOutput.asText.get()) as? Map<*, *> }
      .getOrNull()
      ?: throw GradleException("runtime/artifact.json must contain a JSON object.")
    val release = requiredString(pin, "release", runtimeArtifactPin)
    val url = requiredString(pin, "url", runtimeArtifactPin)
    val expectedChecksum = requiredString(pin, "checksum", runtimeArtifactPin)
    if (!expectedChecksum.matches(Regex("[0-9a-f]{64}"))) {
      throw GradleException("runtime/artifact.json checksum must be a lowercase SHA-256 digest.")
    }
    // Parse the URL before recovery: every pin field must prove valid before
    // any destructive step, or a malformed pin can consume install backups.
    val pinnedUrl = runCatching { URI(url).toURL() }.getOrElse {
      throw GradleException("runtime/artifact.json url must be a valid absolute URL.", it)
    }

    recoverRuntimeInstall { candidate ->
      cachedRuntimeValidationFailure(candidate, expectedChecksum, maximumBytes)
    }

    val reuseFailure = cachedRuntimeValidationFailure(
      runtimePrebuilt.toPath(),
      expectedChecksum,
      maximumBytes,
    )
    if (reuseFailure == null) {
      logger.lifecycle("Using verified Nuxie runtime $release from runtime/prebuilt/.")
      return@doLast
    }
    logger.lifecycle("Cached Nuxie runtime cannot be reused ($reuseFailure); refetching $release.")

    val token = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
    val downloadedZip = runtimeDirectory.resolve(".runtime-$token.zip").toPath()
    val extractedDirectory = runtimeDirectory.resolve(".prebuilt-$token.tmp").toPath()
    val backupDirectory = runtimeDirectory.resolve(".prebuilt-$token.backup").toPath()

    try {
      logger.lifecycle("Downloading pinned Nuxie runtime $release.")
      pinnedUrl.openConnection().apply {
        connectTimeout = 30_000
        readTimeout = 60_000
      }.getInputStream().buffered().use { input ->
        Files.newOutputStream(downloadedZip).buffered().use(input::copyTo)
      }

      val actualChecksum = sha256(downloadedZip)
      if (actualChecksum != expectedChecksum) {
        throw GradleException(
          "Nuxie runtime checksum mismatch for $release: expected $expectedChecksum, got $actualChecksum. " +
            "The archive was not extracted.",
        )
      }

      Files.createDirectories(extractedDirectory)
      ZipInputStream(Files.newInputStream(downloadedZip).buffered()).use { archive ->
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
          val entry = archive.nextEntry ?: break
          if (entry.name.contains('\\')) {
            throw GradleException("Runtime archive contains an invalid path: ${entry.name}")
          }
          val destination = extractedDirectory.resolve(entry.name).normalize()
          if (!destination.startsWith(extractedDirectory)) {
            throw GradleException("Runtime archive entry escapes the extraction directory: ${entry.name}")
          }
          if (entry.isDirectory) {
            Files.createDirectories(destination)
          } else {
            Files.createDirectories(destination.parent)
            Files.newOutputStream(destination).buffered().use { output ->
              while (true) {
                val count = archive.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
              }
            }
          }
          archive.closeEntry()
        }
      }

      verifyArtifactSet(extractedDirectory, maximumBytes)
      writeChecksumManifest(extractedDirectory, expectedChecksum)

      val prebuiltPath = runtimePrebuilt.toPath()
      if (Files.exists(prebuiltPath)) atomicMoveDirectory(prebuiltPath, backupDirectory)
      try {
        atomicMoveDirectory(extractedDirectory, prebuiltPath)
      } catch (error: Exception) {
        if (Files.exists(backupDirectory) && !Files.exists(prebuiltPath)) {
          atomicMoveDirectory(backupDirectory, prebuiltPath)
        }
        throw error
      }
      deleteRecursively(backupDirectory)
      logger.lifecycle(
        "Verified and extracted Nuxie runtime $release " +
          "(${artifactSize(prebuiltPath, requiredRuntimeArtifacts, "Runtime")} / $maximumBytes bytes).",
      )
    } catch (error: Exception) {
      throw GradleException(
        "Cached Nuxie runtime failed integrity validation ($reuseFailure), and the verified refetch of " +
          "$release failed: ${error.message}. Refusing to use unverified runtime contents.",
        error,
      )
    } finally {
      Files.deleteIfExists(downloadedZip)
      deleteRecursively(extractedDirectory)
      // A backup is removed on successful install (or consumed by a
      // successful restore). If restoration itself fails, leave it in place
      // so the previous prebuilt remains recoverable.
    }
  }
}

val machineFetch by tasks.registering {
  group = "runtime"
  description = "Verifies staged local NuxMachine, fetches the pinned release when configured, or removes stale local NuxMachine files when unpinned."
  inputs.file(machineArtifactPin)
  inputs.file(machineSizeBudget)

  doLast {
    withMachineInstallLock {
      val budget = readJsonObject(machineSizeBudget)
      val maximumBytes = (budget["maximumBytes"] as? Number)?.toLong()?.takeIf { it > 0L }
        ?: throw GradleException("runtime/machine-size-budget.json must contain a positive 'maximumBytes' number.")

      when (val mode = selectMachineMode()) {
        "none" -> {
          deleteRecursively(machinePrebuilt.toPath())
          Files.deleteIfExists(machineLocalProvenance.toPath())
          installSiblings(".machine-prebuilt-", ".tmp").forEach(::deleteRecursively)
          installSiblings(".machine-prebuilt-", ".backup").forEach(::deleteRecursively)
          installSiblings(".local-machine-artifact-", ".tmp").forEach(Files::deleteIfExists)
          installSiblings(".local-machine-artifact-", ".backup").forEach(Files::deleteIfExists)
          installSiblings(".machine-", ".zip").forEach(Files::deleteIfExists)
          logger.lifecycle("NuxMachine is unpinned; ensured runtime/machine-prebuilt/ is absent.")
          return@withMachineInstallLock
        }
        "local" -> {
          logger.lifecycle("Using locally staged NuxMachine from runtime/machine-prebuilt/.")
          return@withMachineInstallLock
        }
        "published" -> Unit
        else -> throw GradleException("Unexpected NuxMachine selection mode: $mode")
      }

      val pinVerification = providers.exec {
        commandLine(
          "python3", machineVerifier, "verify-pin",
          "--pin", machineArtifactPin, "--require-pinned", "--print-json",
        )
        isIgnoreExitValue = true
      }
      if (pinVerification.result.get().exitValue != 0) {
        val detail = pinVerification.standardError.asText.get().trim()
          .ifEmpty { "runtime/machine-artifact.json pin validation failed." }
        throw GradleException(detail)
      }
      val pin = runCatching { JsonSlurper().parseText(pinVerification.standardOutput.asText.get()) as? Map<*, *> }
        .getOrNull()
        ?: throw GradleException("runtime/machine-artifact.json must contain a JSON object.")
      val release = requiredString(pin, "release", machineArtifactPin)
      val url = requiredString(pin, "url", machineArtifactPin)
      val expectedChecksum = requiredString(pin, "checksum", machineArtifactPin)
      if (!expectedChecksum.matches(Regex("[0-9a-f]{64}"))) {
        throw GradleException("runtime/machine-artifact.json checksum must be a lowercase SHA-256 digest.")
      }
      val pinnedUrl = runCatching { URI(url).toURL() }.getOrElse {
        throw GradleException("runtime/machine-artifact.json url must be a valid absolute URL.", it)
      }

      val prebuiltPath = machinePrebuilt.toPath()
      recoverDirectoryInstall(prebuiltPath, ".machine-prebuilt-", "runtime/machine-prebuilt/") { candidate ->
        cachedArtifactValidationFailure(
          directory = candidate,
          expectedArchiveChecksum = expectedChecksum,
          maximumBytes = maximumBytes,
          requiredFiles = requiredMachineArtifacts,
          label = "NuxMachine",
          directoryLabel = "runtime/machine-prebuilt/",
        )
      }

      val reuseFailure = cachedArtifactValidationFailure(
        directory = prebuiltPath,
        expectedArchiveChecksum = expectedChecksum,
        maximumBytes = maximumBytes,
        requiredFiles = requiredMachineArtifacts,
        label = "NuxMachine",
        directoryLabel = "runtime/machine-prebuilt/",
      )
      if (reuseFailure == null) {
        Files.deleteIfExists(machineLocalProvenance.toPath())
        logger.lifecycle("Using verified NuxMachine $release from runtime/machine-prebuilt/.")
        return@withMachineInstallLock
      }
      logger.lifecycle("Cached NuxMachine cannot be reused ($reuseFailure); refetching $release.")

      val token = "${System.currentTimeMillis()}-${UUID.randomUUID()}"
      val downloadedZip = runtimeDirectory.resolve(".machine-$token.zip").toPath()
      val extractedDirectory = runtimeDirectory.resolve(".machine-prebuilt-$token.tmp").toPath()
      val backupDirectory = runtimeDirectory.resolve(".machine-prebuilt-$token.backup").toPath()

      try {
        logger.lifecycle("Downloading pinned NuxMachine $release.")
        pinnedUrl.openConnection().apply {
          connectTimeout = 30_000
          readTimeout = 60_000
        }.getInputStream().buffered().use { input ->
          Files.newOutputStream(downloadedZip).buffered().use(input::copyTo)
        }

        val actualChecksum = sha256(downloadedZip)
        if (actualChecksum != expectedChecksum) {
          throw GradleException(
            "NuxMachine checksum mismatch for $release: expected $expectedChecksum, got $actualChecksum. " +
              "The archive was not extracted.",
          )
        }

        val extractResult = providers.exec {
          commandLine(
            "python3", machineVerifier, "extract",
            "--archive", downloadedZip.toFile(),
            "--output", extractedDirectory.toFile(),
            "--budget", machineSizeBudget,
          )
          isIgnoreExitValue = true
        }
        if (extractResult.result.get().exitValue != 0) {
          val detail = extractResult.standardError.asText.get().trim()
            .ifEmpty { "NuxMachine archive extraction failed." }
          throw GradleException(detail)
        }

        verifyArtifactSet(extractedDirectory, maximumBytes, requiredMachineArtifacts, "NuxMachine")
        val elfCheck = providers.exec {
          commandLine(
            "python3", releaseVerifier, "elf",
            extractedDirectory.resolve("jniLibs/arm64-v8a/libnux_machine_capi.so").toFile(),
            extractedDirectory.resolve("jniLibs/x86_64/libnux_machine_capi.so").toFile(),
          )
          isIgnoreExitValue = true
        }
        if (elfCheck.result.get().exitValue != 0) {
          val detail = elfCheck.standardError.asText.get().trim()
            .ifEmpty { "NuxMachine ELF 16 KiB verification failed." }
          throw GradleException(detail)
        }
        writeChecksumManifest(extractedDirectory, expectedChecksum, requiredMachineArtifacts)

        if (Files.exists(prebuiltPath)) atomicMoveDirectory(prebuiltPath, backupDirectory)
        try {
          atomicMoveDirectory(extractedDirectory, prebuiltPath)
        } catch (error: Exception) {
          if (Files.exists(backupDirectory) && !Files.exists(prebuiltPath)) {
            atomicMoveDirectory(backupDirectory, prebuiltPath)
          }
          throw error
        }
        deleteRecursively(backupDirectory)
        Files.deleteIfExists(machineLocalProvenance.toPath())
        logger.lifecycle(
          "Verified and extracted NuxMachine $release " +
            "(${artifactSize(prebuiltPath, requiredMachineArtifacts, "NuxMachine")} / $maximumBytes bytes).",
        )
      } catch (error: Exception) {
        throw GradleException(
          "Cached NuxMachine failed integrity validation ($reuseFailure), and the verified refetch of " +
            "$release failed: ${error.message}. Refusing to use unverified NuxMachine contents.",
          error,
        )
      } finally {
        Files.deleteIfExists(downloadedZip)
        deleteRecursively(extractedDirectory)
      }
    }
  }
}

fun stripSourceComments(source: String): String {
  val stripped = StringBuilder(source.length)
  var index = 0
  var lineComment = false
  var blockCommentDepth = 0
  var quote: Char? = null
  var tripleQuoted = false
  var escaped = false

  fun appendCommentCharacter(character: Char) {
    stripped.append(if (character == '\n' || character == '\r') character else ' ')
  }

  while (index < source.length) {
    val character = source[index]
    val next = source.getOrNull(index + 1)

    if (lineComment) {
      appendCommentCharacter(character)
      if (character == '\n') lineComment = false
      index += 1
      continue
    }

    if (blockCommentDepth > 0) {
      if (character == '/' && next == '*') {
        stripped.append("  ")
        blockCommentDepth += 1
        index += 2
      } else if (character == '*' && next == '/') {
        stripped.append("  ")
        blockCommentDepth -= 1
        index += 2
      } else {
        appendCommentCharacter(character)
        index += 1
      }
      continue
    }

    if (tripleQuoted) {
      if (source.startsWith("\"\"\"", index)) {
        stripped.append("\"\"\"")
        tripleQuoted = false
        index += 3
      } else {
        stripped.append(character)
        index += 1
      }
      continue
    }

    if (quote != null) {
      stripped.append(character)
      if (escaped) {
        escaped = false
      } else if (character == '\\') {
        escaped = true
      } else if (character == quote) {
        quote = null
      }
      index += 1
      continue
    }

    when {
      character == '/' && next == '/' -> {
        stripped.append("  ")
        lineComment = true
        index += 2
      }
      character == '/' && next == '*' -> {
        stripped.append("  ")
        blockCommentDepth = 1
        index += 2
      }
      source.startsWith("\"\"\"", index) -> {
        stripped.append("\"\"\"")
        tripleQuoted = true
        index += 3
      }
      character == '\"' || character == '\'' -> {
        stripped.append(character)
        quote = character
        index += 1
      }
      else -> {
        stripped.append(character)
        index += 1
      }
    }
  }
  return stripped.toString()
}

val nativeLoggingPolicy by tasks.registering(Exec::class) {
  group = "verification"
  description = "Compile positive and negative probes for native Android logging policy."
  commandLine("python3", "scripts/test-native-logging-policy.py")
}

val jniAttachmentContract by tasks.registering(Exec::class) {
  group = "verification"
  description = "Checks JNI attachment ownership, thread exit, and failure handling."
  inputs.files(
    "scripts/test-jni-attachment.sh",
    "nuxie-android/src/test/cpp/jni_attachment_test.c",
    "nuxie-android/src/main/cpp/nuxie_jni_attachment.c",
    "nuxie-android/src/main/cpp/nuxie_jni_attachment.h",
  )
  commandLine("bash", "scripts/test-jni-attachment.sh", "${System.getProperty("java.home")}/include")
}

val runtimeBoundary by tasks.registering {
  dependsOn(nativeLoggingPolicy, jniAttachmentContract)
  group = "verification"
  description =
    "Checks source-level runtime boundary references; intentionally does not inspect reflection or compiled bytecode."
  val kotlinJavaSources = fileTree("nuxie-android") {
    include("**/*.kt", "**/*.java")
    exclude("build/**", ".gradle/**")
  }
  val generatedKotlinJavaSources = fileTree("nuxie-android/build/generated") {
    include("**/*.kt", "**/*.java")
  }
  val cppSources = fileTree("nuxie-android/src/main/cpp") {
    include("**/*.c", "**/*.cc", "**/*.cpp", "**/*.cxx", "**/*.h", "**/*.hh", "**/*.hpp", "**/*.hxx")
  }
  val sources = files(kotlinJavaSources, generatedKotlinJavaSources, cppSources)
  inputs.files(kotlinJavaSources, cppSources)
  // AGP shares build/generated/ between source and resource producers. Read
  // generated Kotlin/Java at execution time rather than claiming the shared
  // tree as an input; this task has no outputs and therefore always executes.

  doLast {
    val allowedPackages = setOf(
      "ai.nuxie.sdk.runtime",
    )
    val packagePattern = Regex("(?m)^\\s*package\\s+([A-Za-z0-9_.]+)")
    val simpleBridgePattern = Regex("(?<![A-Za-z0-9_.])(?:NuxieRuntimeBridge|NuxMachineNativeBridge)\\b")
    val qualifiedBridgePattern = Regex("\\bai\\.nuxie\\.sdk\\.runtime\\.(?:NuxieRuntimeBridge|NuxMachineNativeBridge)\\b")
    val bridgeImportPattern = Regex(
      "(?m)^\\s*import\\s+ai\\.nuxie\\.sdk\\.runtime\\.(?:NuxieRuntimeBridge|NuxMachineNativeBridge)(?:\\s+as\\s+[A-Za-z0-9_]+)?\\s*$",
    )
    val bridgeTypeAliasPattern = Regex(
      "\\btypealias\\s+[A-Za-z_][A-Za-z0-9_]*(?:\\s*<[^>]+>)?\\s*=\\s*" +
        "(?:ai\\.nuxie\\.sdk\\.runtime\\.)?(?:NuxieRuntimeBridge|NuxMachineNativeBridge)\\b",
    )
    val bridgeImportAliasPattern = Regex(
      "(?m)^\\s*import\\s+ai\\.nuxie\\.sdk\\.runtime\\.(?:NuxieRuntimeBridge|NuxMachineNativeBridge)\\s+as\\s+" +
        "([A-Za-z_][A-Za-z0-9_]*)\\s*$",
    )
    val cSymbolPattern = Regex("\\bnux_[A-Za-z0-9_]+\\b")
    val runtimeShims = setOf(
      file("nuxie-android/src/main/cpp/nuxie_runtime_android.c").canonicalFile,
      file("nuxie-android/src/main/cpp/nuxie_executor_jni.c").canonicalFile,
      file("nuxie-android/src/main/cpp/nux_machine_jni.c").canonicalFile,
      file("nuxie-android/src/main/cpp/nux_machine_abi.h").canonicalFile,
    )

    val violations = buildList {
      for (source in sources.files.sortedBy { it.relativeTo(rootDir).path }) {
        val text = stripSourceComments(source.readText())
        val relativePath = source.relativeTo(rootDir)
        val extension = source.extension.lowercase()

        if (extension in setOf("c", "cc", "cpp", "cxx", "h", "hh", "hpp", "hxx")) {
          if (source.canonicalFile !in runtimeShims) {
            val lines = text.lineSequence().mapIndexedNotNull { index, line ->
              (index + 1).takeIf { cSymbolPattern.containsMatchIn(line) }
            }.toList()
            if (lines.isNotEmpty()) add("$relativePath:${lines.joinToString()} (nux_* outside the JNI shim)")
          }
          continue
        }

        val importedBridgeAliases = bridgeImportAliasPattern.findAll(text)
          .map { it.groupValues[1] }
          .toSet()
        val aliasedBridgeTypeAliasPattern = importedBridgeAliases.takeIf { it.isNotEmpty() }?.let { aliases ->
          Regex(
            "\\btypealias\\s+[A-Za-z_][A-Za-z0-9_]*(?:\\s*<[^>]+>)?\\s*=\\s*(?:" +
              aliases.joinToString("|") { Regex.escape(it) } + ")\\b",
          )
        }
        val typeAliasMatches = buildList {
          addAll(bridgeTypeAliasPattern.findAll(text).toList())
          if (aliasedBridgeTypeAliasPattern != null) {
            addAll(aliasedBridgeTypeAliasPattern.findAll(text).toList())
          }
        }
        val typeAliasLines = typeAliasMatches
          .map { match -> text.take(match.range.first).count { it == '\n' } + 1 }
          .distinct()
          .sorted()
        if (typeAliasLines.isNotEmpty()) {
          add("$relativePath:${typeAliasLines.joinToString()} (typealias re-exports NuxieRuntimeBridge)")
        }

        val packageName = packagePattern.find(text)?.groupValues?.get(1).orEmpty()
        val allowed = allowedPackages.any { packageName == it || packageName.startsWith("$it.") }
        if (allowed) continue

        val bridgeLines = text.lineSequence().mapIndexedNotNull { index, line ->
          (index + 1).takeIf {
            simpleBridgePattern.containsMatchIn(line) ||
              qualifiedBridgePattern.containsMatchIn(line) ||
              bridgeImportPattern.containsMatchIn(line)
          }
        }.toList()
        if (bridgeLines.isNotEmpty()) {
          add("$relativePath:${bridgeLines.joinToString()} (package '$packageName')")
        }
      }
    }

    if (violations.isNotEmpty()) {
      throw GradleException(
        "Direct runtime references are outside the runtime boundary:\n" +
          violations.joinToString("\n") { "  $it" },
      )
    }
  }
}

project(":runtime") {
  tasks.register("fetch") {
    group = "runtime"
    description = "Verifies the staged local runtime and NuxMachine, or fetches the explicitly selected pinned releases."
    dependsOn(runtimeFetch, machineFetch)
  }
  tasks.register("boundary") {
    group = "verification"
    description =
      "Checks source-level runtime boundary references; intentionally does not inspect reflection or compiled bytecode."
    dependsOn(runtimeBoundary)
  }
}

project(":nuxie-android") {
  tasks.matching {
    val taskName = name.lowercase()
    taskName.startsWith("generate") || taskName.startsWith("ksp") || taskName.startsWith("kapt") ||
      taskName.startsWith("databinding")
  }.configureEach {
    val sourceGenerator = this
    runtimeBoundary.configure { mustRunAfter(sourceGenerator) }
  }
  tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(project(":runtime").tasks.named("fetch"))
  }
  // The documented PR gate always runs lint, and the boundary is a static
  // source rule, so lint is the narrowest lifecycle task that cannot omit it.
  tasks.matching { it.name == "lint" }.configureEach {
    dependsOn(project(":runtime").tasks.named("boundary"))
  }
}

val releaseVerifierTests = layout.projectDirectory.file("scripts/tests/test_verify_android_release.py").asFile
val baseExpectedNativeInventoryArguments = listOf(
  "--expected-abi", "arm64-v8a",
  "--expected-abi", "x86_64",
  "--expected-library", "libc++_shared.so",
  "--expected-library", "libnux_capi.so",
  "--expected-library", "libnuxie_runtime_android.so",
)

fun expectedNativeInventoryArguments(): List<String> {
  val mode = selectMachineMode()
  return buildList {
    addAll(baseExpectedNativeInventoryArguments)
    if (mode == "local" || mode == "published") {
      add("--expected-library")
      add("libnux_machine_capi.so")
    } else {
      add("--forbidden-library")
      add("libnux_machine_capi.so")
    }
  }
}

fun configuredAndroidSdk(): File {
  val environmentPath = sequenceOf("ANDROID_SDK_ROOT", "ANDROID_HOME")
    .mapNotNull(System::getenv)
    .firstOrNull(String::isNotBlank)
  if (environmentPath != null) return file(environmentPath)

  val localPropertiesFile = file("local.properties")
  if (localPropertiesFile.isFile) {
    val localProperties = Properties().apply {
      localPropertiesFile.inputStream().use(::load)
    }
    localProperties.getProperty("sdk.dir")?.takeIf(String::isNotBlank)?.let(::file)?.let { return it }
  }
  throw GradleException("Set ANDROID_SDK_ROOT or ANDROID_HOME to the pinned Android SDK installation.")
}

val verifyAndroidReleaseVerifier by tasks.registering(Exec::class) {
  group = "verification"
  description = "Runs deterministic tests for the Android release artifact verifier."
  commandLine("python3", "-m", "unittest", releaseVerifierTests)
}

val releaseAar = project(":nuxie-android").layout.buildDirectory.file(
  "outputs/aar/nuxie-android-release.aar",
)
val verifyReleaseAar16KiB = project(":nuxie-android").tasks.register<Exec>("verifyReleaseAar16KiB") {
  group = "verification"
  description = "Verifies the complete release AAR native inventory and 16 KiB ELF contract."
  doFirst {
    commandLine(
      "python3",
      releaseVerifier,
      "elf-archive",
      releaseAar.get().asFile,
      *expectedNativeInventoryArguments().toTypedArray(),
    )
  }
}
project(":nuxie-android").tasks.matching { it.name == "assembleRelease" }.configureEach {
  finalizedBy(verifyReleaseAar16KiB)
}
verifyReleaseAar16KiB.configure { mustRunAfter(":nuxie-android:assembleRelease") }

val exampleDebugApk = project(":example-app").layout.buildDirectory.file(
  "outputs/apk/debug/example-app-debug.apk",
)
val verifyExampleApk16KiB = project(":example-app").tasks.register<Exec>("verifyDebugApk16KiB") {
  group = "verification"
  description = "Verifies the complete example APK native inventory, ELF contract, and ZIP alignment."
  doFirst {
    val buildTools = rootProject.extra["nuxieBuildToolsVersion"] as String
    val zipalign = configuredAndroidSdk().resolve("build-tools/$buildTools/zipalign")
    commandLine(
      "python3",
      releaseVerifier,
      "apk",
      exampleDebugApk.get().asFile,
      "--zipalign",
      zipalign,
      *expectedNativeInventoryArguments().toTypedArray(),
    )
  }
}
project(":example-app").tasks.matching { it.name == "assembleDebug" }.configureEach {
  finalizedBy(verifyExampleApk16KiB)
}
verifyExampleApk16KiB.configure { mustRunAfter(":example-app:assembleDebug") }

val exampleReleaseBundle = project(":example-app").layout.buildDirectory.file(
  "outputs/bundle/release/example-app-release.aab",
)
val bundleConfigDump = layout.buildDirectory.file(
  "reports/android-release/example-app-bundle-config.txt",
)
val bundleConfigCapture = ByteArrayOutputStream()
val dumpExampleBundleConfig = project(":example-app").tasks.register<JavaExec>("dumpReleaseBundleConfig") {
  group = "verification"
  description = "Dumps the release AAB configuration with the pinned bundletool."
  classpath = bundletoolCli
  mainClass.set("com.android.tools.build.bundletool.BundleToolMain")
  args("dump", "config", "--bundle=${exampleReleaseBundle.get().asFile.absolutePath}")
  standardOutput = bundleConfigCapture
  outputs.file(bundleConfigDump)
  outputs.upToDateWhen { false }
  doFirst {
    bundleConfigCapture.reset()
    val destination = bundleConfigDump.get().asFile.toPath()
    Files.createDirectories(destination.parent)
    Files.deleteIfExists(destination)
  }
  doLast {
    Files.write(bundleConfigDump.get().asFile.toPath(), bundleConfigCapture.toByteArray())
  }
}
val verifyExampleBundleElfs16KiB = project(":example-app").tasks.register<Exec>("verifyReleaseBundleElfs16KiB") {
  group = "verification"
  description = "Verifies the complete release AAB native inventory and 16 KiB ELF contract."
  doFirst {
    commandLine(
      "python3",
      releaseVerifier,
      "elf-archive",
      exampleReleaseBundle.get().asFile,
      *expectedNativeInventoryArguments().toTypedArray(),
    )
  }
}
val verifyExampleBundleConfig16KiB = project(":example-app").tasks.register<Exec>("verifyReleaseBundleConfig16KiB") {
  group = "verification"
  description = "Requires PAGE_ALIGNMENT_16K in the actual pinned-bundletool AAB config dump."
  doFirst {
    commandLine(
      "python3",
      releaseVerifier,
      "bundle-config",
      bundleConfigDump.get().asFile,
    )
  }
}
project(":example-app").tasks.matching { it.name == "bundleRelease" }.configureEach {
  finalizedBy(verifyExampleBundleElfs16KiB, dumpExampleBundleConfig)
}
verifyExampleBundleElfs16KiB.configure { mustRunAfter(":example-app:bundleRelease") }
dumpExampleBundleConfig.configure { mustRunAfter(":example-app:bundleRelease") }
dumpExampleBundleConfig.configure {
  finalizedBy(verifyExampleBundleConfig16KiB)
}
verifyExampleBundleConfig16KiB.configure { mustRunAfter(dumpExampleBundleConfig) }

tasks.register("verifyAndroidReleaseArtifacts") {
  group = "verification"
  description = "Builds and verifies the release AAR, example APK, and example AAB native contracts."
  dependsOn(
    verifyAndroidReleaseVerifier,
    ":nuxie-android:assembleRelease",
    verifyReleaseAar16KiB,
    ":example-app:assembleDebug",
    verifyExampleApk16KiB,
    ":example-app:bundleRelease",
    verifyExampleBundleElfs16KiB,
    dumpExampleBundleConfig,
    verifyExampleBundleConfig16KiB,
  )
}
