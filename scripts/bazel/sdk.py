#!/usr/bin/env python3
"""Build the native Android SDK directly with Bazel and prepare its Maven boundary."""

import argparse
import contextlib
import hashlib
import io
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import tomllib
import xml.etree.ElementTree as ET
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from cache import startup_options
from host_runtime import validate as validate_host_runtime

ROOT = Path(__file__).resolve().parents[2]
GROUP = "ai.nuxie"
ARTIFACT = "nuxie-android"
TARGETS = {".aar": "//:sdk_aar", "-sources.jar": "//:sdk_sources", "-javadoc.jar": "//:sdk_javadoc"}


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def declared_version():
    values = re.findall(r'^version = "([^"]+)"$', (ROOT / "build.gradle.kts").read_text(), re.MULTILINE)
    if len(values) != 1:
        raise ValueError("Expected one canonical SDK version in build.gradle.kts")
    return values[0]


def source_identity(version, signed=False):
    revision = git("rev-parse", "HEAD")
    dirty = bool(git("status", "--porcelain"))
    pinned = re.search(r"-([0-9a-f]{40})$", version)
    if pinned and pinned.group(1) != revision:
        raise ValueError("Source-addressed Maven version differs from this SDK checkout")
    if dirty and (signed or pinned):
        raise ValueError("Signed or source-addressed Maven preparation requires a clean SDK checkout; commit the reviewed implementation first")
    return revision, dirty


def sha256(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def require_space():
    if shutil.disk_usage(ROOT).free < 5 * 1024**3:
        raise ValueError("Android build needs at least 5 GiB of free disk")


def gradle(*tasks, properties=()):
    require_space()
    subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--max-workers=" + ("1" if os.environ.get("NUXIE_CI_RUNNER_POLICY_VERSION") == "2" else "2"), *properties, *tasks], cwd=ROOT, check=True)


def toolchain():
    sdk = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if not sdk:
        raise ValueError("Set ANDROID_HOME to the existing Android SDK")
    sdk = Path(sdk).resolve()
    for relative in ("platforms/android-36/android.jar", "build-tools/36.0.0/aapt2"):
        if not (sdk / relative).is_file():
            raise ValueError(f"Pinned Android tool is missing: {sdk / relative}")
    ndk = Path(os.environ.get("ANDROID_NDK_HOME", sdk / "ndk/29.0.14206865")).resolve()
    properties = dict(re.findall(r"^(\w[\w.]*)\s*=\s*(.+)$", (ndk / "source.properties").read_text(), re.MULTILINE))
    if properties.get("Pkg.Revision") != "29.0.14206865":
        raise ValueError("Android SDK compilation requires the pinned NDK29.0.14206865")
    os.environ["ANDROID_HOME"] = str(sdk)
    os.environ["ANDROID_NDK_HOME"] = str(ndk)
    return sdk, ndk


def bazel_command(workspace=None, output_base_variable="NUXIE_ANDROID_BAZEL_OUTPUT_BASE"):
    workspace = ROOT if workspace is None else workspace
    if os.environ.get("NUXIE_CI_RUNNER_POLICY_VERSION") == "2":
        if os.environ.get(output_base_variable):
            raise ValueError("Installed runner policy derives output bases from each workspace; explicit output-base overrides are local legacy controls")
        return [str(ROOT / "scripts/bazel/bazel.sh")]
    candidate = os.environ.get("NUXIE_BAZEL_BIN") or shutil.which("bazelisk") or shutil.which("bazel")
    if not candidate:
        parent = ROOT.parent.parent / "node_modules/.bin/bazelisk"
        if parent.is_file():
            candidate = str(parent)
    executable = [candidate] if candidate else [sys.executable, str(ROOT / "scripts/bazel/launcher.py")]
    startup = ["--nosystem_rc", "--nohome_rc", *startup_options(workspace)]
    for variable, option in (("NUXIE_BAZEL_OUTPUT_USER_ROOT", "--output_user_root"), (output_base_variable, "--output_base")):
        value = os.environ.get(variable)
        if value:
            if not Path(value).is_absolute():
                raise ValueError(variable + " must be absolute")
            startup.append(option + "=" + value)
    if batch_mode():
        startup.append("--batch")
    return [*executable, *startup]


def batch_mode():
    return os.environ.get("NUXIE_BAZEL_BATCH", os.environ.get("CI", "0")) == "1"


# A batch-mode JVM exits at the end of every command. A multiplex worker's
# reader thread that sees its worker die during that exit calls
# Runtime.removeShutdownHook, which throws "Shutdown in progress" and turns a
# completed build into a crash (exit 37). Multiplex workers cannot outlive a
# batch command anyway, so batch commands use singleplex workers.
BATCH_COMMAND_OPTIONS = ("--noworker_multiplex",)


def bazel(command, *args, capture=False, workspace=None, output_base_variable="NUXIE_ANDROID_BAZEL_OUTPUT_BASE"):
    require_space()
    workspace = workspace or ROOT
    executable = bazel_command(workspace, output_base_variable)
    options = []
    environment = dict(os.environ)
    if os.environ.get("NUXIE_CI_RUNNER_POLICY_VERSION") == "2":
        environment["NUXIE_BAZEL_WORKSPACE"] = str(workspace)
    elif command in {"build", "test", "run", "cquery", "aquery"}:
        jobs = os.environ.get("NUXIE_BAZEL_JOBS", "2")
        if not re.fullmatch(r"[1-9][0-9]*", jobs):
            raise ValueError("NUXIE_BAZEL_JOBS must be a positive integer")
        options = ["--jobs=" + jobs]
    if command in {"build", "test", "run", "cquery", "aquery"} and batch_mode():
        options += BATCH_COMMAND_OPTIONS
    argv = executable + [command] + options + list(args)
    if capture:
        return subprocess.check_output(argv, cwd=workspace, env=environment, text=True).strip()
    subprocess.run(argv, cwd=workspace, env=environment, check=True)


def artifact(label, *, filename=None):
    # The same label can also exist under Android split transitions in a warm
    # server. Select the configuration used by its top-level build explicitly.
    paths = bazel("cquery", f"config({label}, target)", "--universe_scope=" + label,
                  "--output=files", capture=True).splitlines()
    if filename is not None:
        paths = [path for path in paths if Path(path).name == filename]
    if len(paths) != 1:
        raise ValueError(f"Expected exactly one artifact for {label}; got {paths}")
    path = Path(paths[0])
    if path.is_absolute():
        return path
    return Path(bazel("info", "execution_root", capture=True)) / path


def dependencies():
    versions = tomllib.loads((ROOT / "gradle/libs.versions.toml").read_text())["versions"]
    return [
        ("androidx.fragment", "fragment", versions["fragment"], "compile"),
        ("com.android.billingclient", "billing", versions["billing"], "compile"),
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-android", versions["coroutines"], "compile"),
        ("org.jetbrains.kotlin", "kotlin-stdlib", versions["kotlin"], "compile"),
        ("androidx.sqlite", "sqlite-framework", versions["sqlite"], "runtime"),
        ("androidx.browser", "browser", versions["browser"], "runtime"),
        ("com.google.android.material", "material", versions["material"], "runtime"),
        ("org.jetbrains.kotlinx", "kotlinx-serialization-json", versions["serialization-json"], "runtime"),
    ]


def pom(version):
    metadata = json.loads((ROOT / "scripts/bazel/publication.json").read_text())
    namespace = "http://maven.apache.org/POM/4.0.0"
    ET.register_namespace("", namespace)
    node = ET.Element("{" + namespace + "}project")
    node.append(ET.Comment(" do_not_remove: published-with-gradle-metadata "))
    def append(parent, field, value):
        child = ET.SubElement(parent, "{" + namespace + "}" + field)
        child.text = value
        return child
    for field, value in (("modelVersion", "4.0.0"), ("groupId", GROUP), ("artifactId", ARTIFACT), ("version", version), ("packaging", "aar")):
        append(node, field, value)
    for field in ("name", "description", "url"):
        append(node, field, metadata[field])
    for plural, singular in (("licenses", "license"), ("developers", "developer")):
        parent = append(node, plural, None)
        child = append(parent, singular, None)
        for field, value in metadata[singular].items():
            append(child, field, value)
    scm = append(node, "scm", None)
    for field, value in metadata["scm"].items():
        append(scm, field, value)
    deps = append(node, "dependencies", None)
    for group, name, selected, scope in dependencies():
        dependency = append(deps, "dependency", None)
        for field, value in (("groupId", group), ("artifactId", name), ("version", selected), ("scope", scope)):
            append(dependency, field, value)
    ET.indent(node)
    return ET.tostring(node, encoding="utf-8", xml_declaration=True)


def module_metadata(version, directory):
    stem = ARTIFACT + "-" + version
    def file(suffix):
        path = directory / (stem + suffix)
        data = path.read_bytes()
        value = {"name": path.name, "url": path.name, "size": len(data)}
        value.update({algorithm: hashlib.new(algorithm, data).hexdigest() for algorithm in ("md5", "sha1", "sha256", "sha512")})
        return value
    variants = []
    for usage in ("java-api", "java-runtime"):
        deps = [{"group": group, "module": name, "version": {"requires": selected}}
                for group, name, selected, scope in dependencies() if usage == "java-runtime" or scope == "compile"]
        variants.append({"name": "releaseApiElements-published" if usage == "java-api" else "releaseRuntimeElements-published",
                         "attributes": {"org.gradle.category": "library", "org.gradle.dependency.bundling": "external",
                                        "org.gradle.libraryelements": "aar", "org.gradle.usage": usage,
                                        "org.jetbrains.kotlin.platform.type": "androidJvm"},
                         "dependencies": deps, "files": [file(".aar")]})
    for kind, suffix in (("sources", "-sources.jar"), ("javadoc", "-javadoc.jar")):
        if not (directory / (stem + suffix)).is_file():
            continue
        variants.append({"name": "release" + kind.title() + "Elements-published",
                         "attributes": {"org.gradle.category": "documentation", "org.gradle.dependency.bundling": "external",
                                        "org.gradle.docstype": kind, "org.gradle.usage": "java-runtime"},
                         "files": [file(suffix)]})
    return {"formatVersion": "1.1", "component": {"group": GROUP, "module": ARTIFACT, "version": version,
                                                   "attributes": {"org.gradle.status": "release"}}, "variants": variants}


def required_runtime_symbols():
    source = (ROOT / "nuxie-android/src/main/cpp/nux_machine_jni.c").read_text(encoding="utf-8")
    symbols = set(re.findall(r'RESOLVE_REQ\([^,]+,[^,]+,\s*"(nux_[A-Za-z0-9_]+)"\)', source))
    if not symbols:
        raise ValueError("Failed to parse required dynamically resolved nux_* symbols from nux_machine_jni.c")
    return symbols


def verify_native(aar_path, ndk):
    expected_libraries = ["libnux_capi.so", "libnuxie_runtime_android.so"]
    forbidden_libraries = ("libc++_shared.so", "libnux_machine_capi.so")
    command = [sys.executable, str(ROOT / "scripts/verify-android-release.py"), "elf-archive", str(aar_path)]
    for abi in ("arm64-v8a", "x86_64"):
        command += ["--expected-abi", abi]
    for name in expected_libraries:
        command += ["--expected-library", name]
    for forbidden in forbidden_libraries:
        command += ["--forbidden-library", forbidden]
    subprocess.run(command, check=True)
    readers = list((ndk / "toolchains/llvm/prebuilt").glob("*/bin/llvm-readelf"))
    if len(readers) != 1:
        raise ValueError("Expected one readelf in the pinned NDK")
    required_runtime = required_runtime_symbols()
    with tempfile.TemporaryDirectory(prefix="nuxie-sdk-elf-") as temporary:
        with zipfile.ZipFile(aar_path) as archive:
            expected = {f"jni/{abi}/{name}" for abi in ("arm64-v8a", "x86_64")
                        for name in expected_libraries}
            if {name for name in archive.namelist() if name.endswith(".so")} != expected:
                raise ValueError("SDK AAR contains unexpected native libraries")
            with zipfile.ZipFile(io.BytesIO(archive.read("classes.jar"))) as classes_jar:
                try:
                    notices = classes_jar.read("META-INF/NUX_THIRD_PARTY_NOTICES.md")
                except KeyError as error:
                    raise ValueError("SDK AAR classes.jar is missing META-INF/NUX_THIRD_PARTY_NOTICES.md") from error
                if not notices.strip():
                    raise ValueError("SDK AAR META-INF/NUX_THIRD_PARTY_NOTICES.md must be non-empty")
            for abi in ("arm64-v8a", "x86_64"):
                adapter_path = Path(temporary) / (abi + "-adapter.so")
                adapter_path.write_bytes(archive.read(f"jni/{abi}/libnuxie_runtime_android.so"))
                dynamic = subprocess.check_output([str(readers[0]), "--dynamic", str(adapter_path)], text=True)
                needed = re.findall(r"\(NEEDED\).*?\[(.*?)\]", dynamic)
                if "libnux_capi.so" not in needed or any("/" in value for value in needed):
                    raise ValueError("JNI adapter must link the runtime by its portable library name")
                if any(value in forbidden_libraries for value in needed):
                    raise ValueError(f"JNI adapter for {abi} depends on removed shared library: {needed}")

                runtime_path = Path(temporary) / (abi + "-runtime.so")
                runtime_path.write_bytes(archive.read(f"jni/{abi}/libnux_capi.so"))
                runtime_dynamic = subprocess.check_output([str(readers[0]), "--dynamic", str(runtime_path)], text=True)
                runtime_needed = re.findall(r"\(NEEDED\).*?\[(.*?)\]", runtime_dynamic)
                if any("/" in value for value in runtime_needed):
                    raise ValueError(f"Unified runtime for {abi} must link dependencies by portable library name")
                if any(value in forbidden_libraries for value in runtime_needed):
                    raise ValueError(f"Unified runtime for {abi} depends on removed shared library: {runtime_needed}")

                dynsyms = subprocess.check_output([str(readers[0]), "--dyn-syms", "--wide", str(runtime_path)], text=True)
                exported = set()
                for line in dynsyms.splitlines():
                    parts = line.split()
                    if len(parts) >= 8 and parts[6] != "UND":
                        exported.add(parts[7].split("@", 1)[0])
                missing_runtime = sorted(required_runtime - exported)
                if missing_runtime:
                    raise ValueError(
                        f"Unified runtime for {abi} is missing required dynamic exports: {missing_runtime[:5]}"
                    )


def verify_manifest(aar_path):
    with zipfile.ZipFile(aar_path) as archive:
        manifest = ET.fromstring(archive.read("AndroidManifest.xml"))
    android = "{http://schemas.android.com/apk/res/android}"
    minimum = manifest.find("uses-sdk")
    if manifest.get("package") != "ai.nuxie.sdk" or minimum is None or minimum.get(android + "minSdkVersion") != "23":
        raise ValueError("SDK AAR must retain its owning package and minimum Android API 23")


def verify_java_resources(bytecode):
    source = ROOT / "nuxie-android/src/main/resources"
    with zipfile.ZipFile(io.BytesIO(bytecode)) as jar:
        for path in sorted(source.rglob("*")):
            if not path.is_file():
                continue
            name = path.relative_to(source).as_posix()
            try:
                actual = jar.read(name)
            except KeyError as error:
                raise ValueError("SDK bytecode is missing its classpath resource: " + name) from error
            if actual != path.read_bytes():
                raise ValueError("SDK classpath resource differs from its authored bytes: " + name)


def verify_api(aar_path):
    verify_manifest(aar_path)
    directory = ROOT / "build/bazel-sdk/api"
    directory.mkdir(parents=True, exist_ok=True)
    jar = directory / "classes.jar"
    with zipfile.ZipFile(aar_path) as archive:
        data = archive.read("classes.jar")
    verify_java_resources(data)
    if not jar.is_file() or jar.read_bytes() != data:
        temporary = jar.with_suffix(".tmp")
        temporary.write_bytes(data)
        temporary.replace(jar)
    gradle(":nuxie-android:bazelApiCheck", properties=("-PnuxieBazelApiJar=" + str(jar),))


def verify_instrumentation_result(output):
    # adb shell can exit successfully even when AndroidJUnitRunner reports a
    # failing test or crashes. Use the runner's raw result protocol as the oracle.
    status = [int(value) for value in re.findall(r"^INSTRUMENTATION_STATUS_CODE: (-?\d+)\s*$", output, re.MULTILINE)]
    terminal = re.findall(r"^INSTRUMENTATION_CODE: (-?\d+)\s*$", output, re.MULTILINE)
    summary = re.search(r"^OK \(([1-9]\d*) tests?\)\s*$", output, re.MULTILINE)
    failed = re.search(r"^INSTRUMENTATION_(?:FAILED|ABORTED):|^INSTRUMENTATION_RESULT: shortMsg=", output, re.MULTILINE)
    if terminal != ["-1"] or summary is None or failed or any(value not in (1, 0, -3, -4) for value in status):
        raise ValueError("Android instrumentation failed or did not report a completed test run")
    if not any(value in (0, -3, -4) for value in status):
        raise ValueError("Android instrumentation reported no completed tests")


def run_instrumentation(adb, test_class=None):
    command = adb + ["shell", "am", "instrument", "-w", "-r"]
    if test_class:
        command += ["-e", "class", test_class]
    command += ["ai.nuxie.sdk.test/androidx.test.runner.AndroidJUnitRunner"]
    result = subprocess.run(command, check=False, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    print(result.stdout, end="", flush=True)
    result.check_returncode()
    verify_instrumentation_result(result.stdout)


def run_host_renderer(arguments, smoke=False):
    validate_host_runtime(os.environ.get("NUXIE_HOST_CAPI_LIB", ""))
    if smoke:
        environment = ["--test_env=" + name for name in
                       ("NUXIE_MOLTENVK_LIBRARY", "VK_ICD_FILENAMES", "DYLD_LIBRARY_PATH", "LD_LIBRARY_PATH")
                       if name in os.environ]
        bazel("test", "//:host_render_smoke", *environment)
    else:
        bazel("run", "//:host_render_harness", "--", *arguments)


def sign(directory, files):
    key = os.environ.get("NUXIE_SIGNING_KEY")
    if not key:
        raise ValueError("NUXIE_SIGNING_KEY is required for signed release preparation")
    with tempfile.TemporaryDirectory(prefix="nuxie-sdk-signing-") as temporary:
        command = ["gpg", "--batch", "--no-tty", "--homedir", temporary]
        try:
            subprocess.run(command + ["--import"], input=key, text=True, check=True, capture_output=True)
            for path in files:
                subprocess.run(command + ["--yes", "--armor", "--pinentry-mode", "loopback", "--passphrase-fd", "0",
                                          "--detach-sign", str(path)], input=os.environ.get("NUXIE_SIGNING_PASSWORD", ""),
                               text=True, check=True, capture_output=True)
        finally:
            subprocess.run(["gpgconf", "--homedir", temporary, "--kill", "gpg-agent"], check=False,
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def publish_directory(staging, destination):
    """Replace one Maven version atomically, preserving other coordinates and versions."""
    if destination.exists():
        expected = {path.name for path in staging.iterdir()}
        if {path.name for path in destination.iterdir()} == expected and all(
                (destination / path.name).is_file() and (destination / path.name).read_bytes() == path.read_bytes()
                for path in staging.iterdir()):
            return
    backup = staging.parent / (staging.name + "-backup")
    if destination.exists():
        destination.rename(backup)
    try:
        staging.rename(destination)
    except BaseException:
        if backup.exists():
            backup.rename(destination)
        raise
    if backup.exists():
        shutil.rmtree(backup)


def prepare(args):
    if not re.fullmatch(r"\d+\.\d+\.\d+(?:-[A-Za-z0-9.-]+)?", args.maven_version):
        raise ValueError("Expected a Maven version without path characters")
    release_prepare = bool(args.sign or re.search(r"-[0-9a-f]{40}$", args.maven_version))
    if release_prepare and os.environ.get("NUX_RUNTIME_USE_LOCAL") != "0":
        raise ValueError("Signed or source-addressed Maven preparation requires NUX_RUNTIME_USE_LOCAL=0 for the published pinned runtime")
    revision, dirty = source_identity(args.maven_version, args.sign)
    _, ndk = toolchain()
    targets = TARGETS if args.sign or getattr(args, "with_docs", False) else {".aar": TARGETS[".aar"]}
    bazel("build", *targets.values())
    inputs = {suffix: artifact(label) for suffix, label in targets.items()}
    provenance = json.loads(artifact("@nuxie_runtime_android//:provenance.json").read_text())
    if provenance["mode"] != "published" and release_prepare:
        raise ValueError("Signed or source-addressed Maven preparation requires the published pinned runtime")
    verify_api(inputs[".aar"])
    verify_native(inputs[".aar"], ndk)
    license_data = (ROOT / "LICENSE").read_bytes()
    if source_identity(args.maven_version, args.sign) != (revision, dirty):
        raise ValueError("SDK source identity changed during preparation")
    output = args.output.resolve()
    destination = output / "ai/nuxie/nuxie-android" / args.maven_version
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".nuxie-sdk-", dir=destination.parent) as temporary:
        staging = Path(temporary)
        stem = ARTIFACT + "-" + args.maven_version
        for suffix, path in inputs.items():
            shutil.copyfile(path, staging / (stem + suffix))
        (staging / (stem + ".pom")).write_bytes(pom(args.maven_version))
        (staging / (stem + ".module")).write_text(json.dumps(module_metadata(args.maven_version, staging), indent=2) + "\n")
        products = sorted(staging.iterdir())
        if args.sign:
            if provenance["mode"] != "published":
                raise ValueError("Signed releases must use the published pinned runtime")
            sign(staging, products)
        for path in list(staging.iterdir()):
            for algorithm in ("md5", "sha1", "sha256", "sha512"):
                (staging / (path.name + "." + algorithm)).write_text(hashlib.new(algorithm, path.read_bytes()).hexdigest())
        with (output / ".sdk-prepare.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            publish_directory(staging, destination)
            records = [{"kind": "maven", "path": path.relative_to(output).as_posix(), "sha256": sha256(path), "size": path.stat().st_size}
                       for path in sorted(destination.iterdir()) if path.is_file()]
            license_path = output / "licenses/LICENSE"
            license_path.parent.mkdir(exist_ok=True)
            if not license_path.is_file() or license_path.read_bytes() != license_data:
                temporary_license = license_path.with_name(".LICENSE.tmp")
                temporary_license.write_bytes(license_data)
                temporary_license.replace(license_path)
            records.append({"kind": "license", "path": "licenses/LICENSE", "sha256": sha256(license_path),
                            "size": license_path.stat().st_size})
            manifest = {"schemaVersion": 1, "sdk": "android", "sourceRevision": revision,
                        "sourceDirty": dirty, "runtime": provenance,
                        "maven": {"groupId": GROUP, "artifactId": ARTIFACT, "version": args.maven_version, "repository": "."}, "artifacts": records}
            temporary_manifest = output / ".sdk-artifacts.json.tmp"
            temporary_manifest.write_text(json.dumps(manifest, indent=2) + "\n")
            temporary_manifest.replace(output / "sdk-artifacts.json")
    print(output / "sdk-artifacts.json")


@contextlib.contextmanager
def host_inputs(*, include_graphics=True):
    library = Path(os.environ.get('NUXIE_HOST_CAPI_LIB', '')).expanduser().resolve()
    if not library.is_file(): raise ValueError('NUXIE_HOST_CAPI_LIB must name a prepared host library')
    state = ROOT / '.nuxie'; state.mkdir(exist_ok=True)
    if state.is_symlink(): raise ValueError('SDK driver staging must stay inside the checkout')
    with tempfile.TemporaryDirectory(dir=state, prefix='sdk-drivers-') as temporary:
        files = {'.nuxie/sdk-inputs/host-runtime/' + library.name: library}
        env = {'NUXIE_HOST_CAPI_LIB': str(library)}
        if not include_graphics:
            yield files, env
            return
        if os.environ.get('NUXIE_MOLTENVK_LIBRARY'):
            selected = Path(os.environ['NUXIE_MOLTENVK_LIBRARY']).expanduser().resolve(strict=True)
            files['.nuxie/sdk-inputs/moltenvk/' + selected.name] = selected
            env['NUXIE_MOLTENVK_LIBRARY'] = str(selected)
        descriptors = []
        for index, value in enumerate(filter(None, os.environ.get('VK_ICD_FILENAMES', '').split(os.pathsep))):
            selected = Path(value).expanduser().resolve(strict=True)
            descriptor = json.loads(selected.read_text())
            reference = Path(descriptor['ICD']['library_path']).expanduser()
            if reference.is_absolute(): candidate = reference
            elif '/' in str(reference): candidate = selected.parent / reference
            else:
                candidates = [selected.parent / reference, *(Path(directory) / reference for directory in
                    [*filter(None, os.environ.get('LD_LIBRARY_PATH', '').split(os.pathsep)), '/opt/homebrew/lib', '/usr/local/lib', '/usr/lib/x86_64-linux-gnu', '/usr/lib/aarch64-linux-gnu', '/usr/lib'])]
                candidate = next((file for file in candidates if file.is_file()), candidates[0])
            binary = candidate.resolve(strict=True)
            descriptor['ICD']['library_path'] = './' + binary.name
            rewritten = Path(temporary) / ('icd-' + str(index) + '.json')
            rewritten.write_text(json.dumps(descriptor, sort_keys=True))
            prefix = '.nuxie/sdk-inputs/vulkan-' + str(index) + '/'
            files[prefix + 'icd.json'] = rewritten; files[prefix + binary.name] = binary
            descriptors.append(str(rewritten))
        if descriptors: env['VK_ICD_FILENAMES'] = os.pathsep.join(descriptors)
        for name in ('DYLD_LIBRARY_PATH', 'LD_LIBRARY_PATH'):
            if os.environ.get(name):
                directories = []
                for index, directory in enumerate(os.environ[name].split(os.pathsep)):
                    selected = Path(directory).expanduser().resolve(strict=True)
                    staged_directory = Path(temporary) / (name.lower() + '-' + str(index))
                    staged_directory.mkdir()
                    # Loader search paths inspect this directory, not its children.
                    # Homebrew aliases often point outside lib/ into Cellar; copy
                    # their resolved payload while keeping the loader-visible name.
                    for candidate in selected.iterdir():
                        if candidate.is_file() and (candidate.name.endswith('.dylib') or '.so' in candidate.name):
                            shutil.copy2(candidate.resolve(strict=True), staged_directory / candidate.name)
                    files['.nuxie/sdk-inputs/' + name.lower() + '-' + str(index)] = staged_directory
                    directories.append(str(staged_directory))
                env[name] = os.pathsep.join(directories)
        yield files, env


def pool_dispatch(args):
    sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
    from pool import dispatch
    if (os.environ.get('_NUXIE_POOL_NESTED') == '1' or os.environ.get('NUXIE_HOMELAB') == '0'
            or os.environ.get('NUXIE_EXECUTION') == 'local' or os.environ.get('NUXIE_CI_RUNNER_POLICY_VERSION') == '2'): return None
    if args.command == 'prepare':
        identity = source_identity(args.maven_version, args.sign)
        state = ROOT / '.nuxie'; state.mkdir(exist_ok=True)
        with tempfile.TemporaryDirectory(dir=state, prefix='sdk-prepare-') as temporary:
            incoming = Path(temporary) / 'maven'
            options = ['prepare', '--output', str(incoming), '--maven-version', args.maven_version]
            if args.sign or getattr(args, 'with_docs', False):
                options.append('--with-docs')
            status = dispatch('sdk', options,
                              command='prepare', output=incoming)
            if status is None or status != 0: return status
            publish_prepared(args, incoming, identity)
            return 0
    if args.command in ('host-render', 'host-render-smoke'):
        with host_inputs() as (files, env):
            arguments = list(sys.argv[1:])
            output = None
            if args.command == 'host-render':
                source = Path(args.input).expanduser().resolve(strict=True)
                files['.nuxie/sdk-inputs/render-input'] = source
                for index, argument in enumerate(arguments):
                    if argument == '--input': arguments[index + 1] = str(source)
                    elif argument.startswith('--input='): arguments[index] = '--input=' + str(source)
                output = Path(args.output).expanduser().resolve()
                for index, argument in enumerate(arguments):
                    if argument == '--output': arguments[index + 1] = str(output)
                    elif argument.startswith('--output='): arguments[index] = '--output=' + str(output)
            return dispatch('sdk', arguments, command=args.command, output=output, input_files=files, environment=env)
    return dispatch('sdk', sys.argv[1:], command=args.command, selected_device=getattr(args, 'serial', None))


def publish_prepared(args, incoming, identity):
    """Publish one verified Maven coordinate; signing never leaves the caller."""
    receipt = json.loads((incoming / 'sdk-artifacts.json').read_text())
    if (receipt.get('sourceRevision'), receipt.get('sourceDirty')) != identity:
        raise ValueError('Prepared SDK source identity mismatch')
    if receipt.get('maven', {}).get('version') != args.maven_version:
        raise ValueError('Prepared Maven version mismatch')
    if args.sign and receipt.get('runtime', {}).get('mode') != 'published':
        raise ValueError('Signed releases must use the published pinned runtime')
    coordinate = Path('ai/nuxie/nuxie-android') / args.maven_version
    for item in receipt['artifacts']:
        relative = Path(item['path'])
        if relative.is_absolute() or '..' in relative.parts: raise ValueError('Invalid prepared artifact path')
        file = incoming / relative
        if not file.is_file() or file.stat().st_size != item['size'] or sha256(file) != item['sha256']:
            raise ValueError('Prepared SDK artifact mismatch')
    if source_identity(args.maven_version, args.sign) != identity:
        raise ValueError('SDK source identity changed during preparation')
    output = args.output.resolve(); destination = output / coordinate
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=destination.parent, prefix='.nuxie-pool-publish-') as temporary:
        staging = Path(temporary) / 'version'; shutil.copytree(incoming / coordinate, staging)
        if args.sign:
            stem = ARTIFACT + '-' + args.maven_version
            products = [staging / (stem + suffix) for suffix in ('.aar', '-sources.jar', '-javadoc.jar', '.pom', '.module')]
            if not all(product.is_file() for product in products):
                raise ValueError("Incomplete Maven publication products")
            sign(staging, products)
            for file in staging.glob('*.asc'):
                for algorithm in ('md5', 'sha1', 'sha256', 'sha512'):
                    (staging / (file.name + '.' + algorithm)).write_text(hashlib.new(algorithm, file.read_bytes()).hexdigest())
        with (output / '.sdk-prepare.lock').open('a') as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            publish_directory(staging, destination)
            license_file = output / 'licenses/LICENSE'; license_file.parent.mkdir(exist_ok=True)
            publish_file(incoming / 'licenses/LICENSE', license_file)
            receipt['artifacts'] = [dict(kind='maven', path=file.relative_to(output).as_posix(), sha256=sha256(file), size=file.stat().st_size)
                                    for file in sorted(destination.iterdir()) if file.is_file()]
            receipt['artifacts'].append(dict(kind='license', path='licenses/LICENSE', sha256=sha256(license_file), size=license_file.stat().st_size))
            pending = output / '.sdk-artifacts.json.tmp'
            pending.write_text(json.dumps(receipt, indent=2) + '\n'); pending.replace(output / 'sdk-artifacts.json')
    print(output / 'sdk-artifacts.json')


def publish_file(source, destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as stream:
        pending = Path(stream.name)
    try:
        shutil.copyfile(source, pending)
        pending.chmod(0o644)
        pending.replace(destination)
    finally:
        pending.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    prepared = commands.add_parser("prepare")
    prepared.add_argument("--output", type=Path, default=ROOT / "build/bazel-sdk/maven")
    prepared.add_argument("--maven-version", default=declared_version())
    prepared.add_argument("--with-docs", action="store_true", help="Include source and Dokka jars (automatic for signing)")
    prepared.add_argument("--sign", action="store_true")
    for name in ("build", "test", "example", "instrumentation", "doctor", "check", "api-check", "lint", "providers", "host-render-smoke"):
        commands.add_parser(name)
    host = commands.add_parser("host-render")
    host.add_argument("--input", required=True)
    host.add_argument("--output", required=True)
    for option in ("frames", "step-ms", "size"):
        host.add_argument("--" + option)
    device = commands.add_parser("instrumentation-run")
    device.add_argument("--serial", required=True)
    device.add_argument("--class", dest="test_class")
    args = parser.parse_args()
    status = pool_dispatch(args)
    if status is not None:
        raise SystemExit(status)
    if args.command == "prepare":
        prepare(args)
    elif args.command == "doctor":
        print("SDK, NDK:", *toolchain())
    else:
        toolchain_paths = toolchain()
        if args.command == "test":
            bazel("test", "//:tests")
        elif args.command == "check":
            _, ndk = toolchain_paths
            bazel("test", "//:tests")
            bazel("build", "//:sdk_aar", "//:example_app_debug", "//:sdk_instrumentation_apk")
            sdk_aar_path = artifact("//:sdk_aar")
            verify_api(sdk_aar_path)
            verify_native(sdk_aar_path, ndk)
            # These are independent compatibility oracles for the reviewed
            # public API dump, Android lint policy and AGP packaging contract.
            gradle(":nuxie-android:test", ":nuxie-android:apiCheck", ":nuxie-android:lint", ":nuxie-compose:test", ":nuxie-compose:apiCheck", ":nuxie-compose:lint", ":example-app:assembleDebug", "verifyAndroidReleaseArtifacts")
        elif args.command == "api-check":
            bazel("build", "//:sdk_aar")
            verify_api(artifact("//:sdk_aar"))
            gradle(":nuxie-android:apiCheck", ":nuxie-compose:apiCheck")
        elif args.command == "lint":
            gradle(":nuxie-android:lint", ":nuxie-compose:lint")
        elif args.command in ("host-render", "host-render-smoke"):
            arguments = []
            if args.command == "host-render":
                for option in ("input", "output", "frames", "step-ms", "size"):
                    value = getattr(args, option.replace("-", "_"))
                    if value is not None:
                        arguments += ["--" + option, value]
            run_host_renderer(arguments, smoke=args.command == "host-render-smoke")
        elif args.command == "providers":
            for provider in ("revenuecat", "superwall"):
                gradle(":example-" + provider + ":test", ":example-app:test", ":example-app:verifyPurchaseProviderSelection", ":example-app:assembleDebug",
                       properties=("-PnuxieExamplePurchaseProvider=" + provider,))
        elif args.command == "instrumentation-run":
            bazel("build", "//:sdk_instrumentation_apk")
            apk = artifact("//:sdk_instrumentation_apk", filename="sdk_instrumentation_apk.apk")
            adb = [str(Path(os.environ["ANDROID_HOME"]) / "platform-tools/adb"), "-s", args.serial]
            subprocess.run(adb + ["install", "-r", str(apk)], check=True)
            run_instrumentation(adb, args.test_class)
        else:
            label = {"build": "//:sdk_aar", "example": "//:example_app_debug", "instrumentation": "//:sdk_instrumentation_apk"}[args.command]
            bazel("build", label)
            product = artifact(label, filename=None if args.command == "build" else label.split(":", 1)[1] + ".apk")
            destination = ROOT / "build/bazel-sdk/products" / product.name
            destination.parent.mkdir(parents=True, exist_ok=True)
            publish_file(product, destination)
            print(destination)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, subprocess.CalledProcessError) as error:
        print(f"error: {error}", file=sys.stderr)
        sys.exit(1)
