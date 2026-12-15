"""Checksummed publication inputs; the Android SDK never compiles runtime sources."""

_FILES = [
    "include/nux_capi.generated.h",
    "jniLibs/arm64-v8a/libc++_shared.so",
    "jniLibs/arm64-v8a/libnux_capi.so",
    "jniLibs/x86_64/libc++_shared.so",
    "jniLibs/x86_64/libnux_capi.so",
]

_MACHINE_FILES = [
    "include/nux_machine.h",
    "jniLibs/arm64-v8a/libnux_machine_capi.so",
    "jniLibs/x86_64/libnux_machine_capi.so",
]

def _runtime_impl(ctx):
    python = ctx.which("python3")
    if python == None:
        fail("python3 is required to verify runtime artifact inputs")
    verifier = ctx.path(ctx.attr.verifier)
    ctx.watch(verifier)
    budget = ctx.path(ctx.attr.budget)
    directory = ctx.path(ctx.attr.pin).dirname
    tree = directory.get_child("prebuilt")
    provenance_path = directory.get_child("local-artifact.json")
    selection = ctx.execute(
        [python, verifier, "select", "--tree", tree, "--provenance", provenance_path, "--budget", budget],
        environment = {"NUX_RUNTIME_USE_LOCAL": ctx.getenv("NUX_RUNTIME_USE_LOCAL", "1")},
    )
    if selection.return_code:
        fail(selection.stderr.strip())
    if selection.stdout.strip() == "local":
        provenance = json.decode(ctx.read(provenance_path, watch = "yes"))
        for path in _FILES:
            ctx.watch(tree.get_child(path))
        for path in _FILES:
            ctx.symlink(tree.get_child(path), path)
    else:
        pin_path = ctx.path(ctx.attr.pin)
        ctx.watch(pin_path)
        verify = ctx.execute([python, verifier, "verify-pin", "--pin", pin_path, "--print-json"])
        if verify.return_code:
            fail("Runtime artifact pin verification failed:\n" + verify.stderr.strip())
        pin = json.decode(verify.stdout)
        if pin["abis"] != ["arm64-v8a", "x86_64"]:
            fail("The SDK requires exactly arm64-v8a and x86_64 runtime artifacts")
        ctx.download(url = pin["url"], sha256 = pin["checksum"], output = "runtime.zip")
        result = ctx.execute([python, verifier, "extract", "--archive", ctx.path("runtime.zip"), "--output", ctx.path("."), "--budget", budget])
        if result.return_code:
            fail("Runtime artifact verification failed:\n" + result.stderr)
        ctx.delete("runtime.zip")
        provenance = dict(pin, mode = "published")
    ctx.file("provenance.json", json.encode(provenance))
    for path in _FILES:
        if not ctx.path(path).exists:
            fail("Pinned runtime archive is missing " + path)
    ctx.file("BUILD.bazel", """load("@rules_cc//cc:cc_import.bzl", "cc_import")
load("@rules_cc//cc:cc_library.bzl", "cc_library")
package(default_visibility = ["//visibility:public"])
config_setting(name = "arm64", constraint_values = ["@platforms//cpu:arm64"])
cc_import(name = "capi_shared", shared_library = select({
    ":arm64": "jniLibs/arm64-v8a/libnux_capi.so",
    "//conditions:default": "jniLibs/x86_64/libnux_capi.so",
}))
cc_library(name = "capi_headers", hdrs = ["include/nux_capi.generated.h"], includes = ["include"])
cc_library(name = "capi", deps = [":capi_headers", ":capi_shared"])
filegroup(name = "jni_libraries", srcs = glob(["jniLibs/**/*.so"]))
exports_files(["provenance.json"])
""")

_runtime = repository_rule(
    implementation = _runtime_impl,
    attrs = {
        "pin": attr.label(default = Label("//runtime:artifact.json")),
        "budget": attr.label(default = Label("//runtime:size-budget.json")),
        "verifier": attr.label(default = Label("//scripts/bazel:runtime_artifacts.py")),
    },
    environ = ["NUX_RUNTIME_USE_LOCAL"],
)

def _host_runtime_impl(ctx):
    selected = ctx.getenv("NUXIE_HOST_CAPI_LIB", "")
    if not selected or not selected.startswith("/"):
        fail("Set NUXIE_HOST_CAPI_LIB to an absolute scripting-enabled host runtime library")
    source = ctx.path(selected)
    ctx.watch(source)
    python = ctx.which("python3")
    if python == None:
        fail("python3 is required to verify the host runtime input")
    result = ctx.execute([python, ctx.path(ctx.attr.verifier), source])
    if result.return_code:
        fail("Host runtime verification failed:\n" + result.stderr)
    suffix = ".dylib" if selected.endswith(".dylib") else ".so"
    name = "libnux_capi" + suffix
    ctx.symlink(source, name)
    ctx.file("BUILD.bazel", """load("@rules_cc//cc:cc_import.bzl", "cc_import")
package(default_visibility = ["//visibility:public"])
cc_import(name = "capi", shared_library = "%s")
filegroup(name = "library", srcs = ["%s"])
""" % (name, name))

_host_runtime = repository_rule(
    implementation = _host_runtime_impl,
    attrs = {"verifier": attr.label(default = Label("//scripts/bazel:host_runtime.py"))},
    environ = ["NUXIE_HOST_CAPI_LIB"],
)

def _machine_impl(ctx):
    python = ctx.which("python3")
    if python == None:
        fail("python3 is required to verify NuxMachine artifact inputs")
    verifier = ctx.path(ctx.attr.verifier)
    ctx.watch(verifier)
    elf_verifier = ctx.path(ctx.attr.elf_verifier)
    ctx.watch(elf_verifier)
    pin_path = ctx.path(ctx.attr.pin)
    ctx.watch(pin_path)
    budget = ctx.path(ctx.attr.budget)
    ctx.watch(budget)
    toolchain = ctx.path(ctx.attr.toolchain)
    ctx.watch(toolchain)
    directory = pin_path.dirname
    tree = directory.get_child("machine-prebuilt")
    provenance_path = directory.get_child("local-machine-artifact.json")
    selection = ctx.execute(
        [
            python,
            verifier,
            "select",
            "--tree",
            tree,
            "--provenance",
            provenance_path,
            "--pin",
            pin_path,
            "--budget",
            budget,
            "--toolchain",
            toolchain,
        ],
        environment = {"NUX_MACHINE_USE_LOCAL": ctx.getenv("NUX_MACHINE_USE_LOCAL", "")},
    )
    if selection.return_code:
        fail(selection.stderr.strip())
    mode = selection.stdout.strip()
    if mode == "none":
        ctx.file("provenance.json", json.encode({"mode": "none"}))
        ctx.file("BUILD.bazel", """package(default_visibility = ["//visibility:public"])
filegroup(name = "jni_libraries", srcs = [])
exports_files(["provenance.json"])
""")
        return
    if mode == "local":
        provenance = json.decode(ctx.read(provenance_path, watch = "yes"))
        ctx.watch_tree(tree)
        for path in _MACHINE_FILES:
            ctx.symlink(tree.get_child(path), path)
    elif mode == "published":
        verify = ctx.execute([python, verifier, "verify-pin", "--pin", pin_path, "--require-pinned", "--print-json"])
        if verify.return_code:
            fail("NuxMachine artifact pin verification failed:\n" + verify.stderr.strip())
        pin = json.decode(verify.stdout)
        if pin["abis"] != ["arm64-v8a", "x86_64"]:
            fail("The SDK requires exactly arm64-v8a and x86_64 NuxMachine artifacts")
        ctx.download(url = pin["url"], sha256 = pin["checksum"], output = "machine.zip")
        result = ctx.execute([python, verifier, "extract", "--archive", ctx.path("machine.zip"), "--output", ctx.path("."), "--budget", budget])
        if result.return_code:
            fail("NuxMachine artifact verification failed:\n" + result.stderr)
        ctx.delete("machine.zip")
        provenance = dict(pin, mode = "published")
    else:
        fail("Unexpected NuxMachine selection mode: " + mode)
    ctx.file("provenance.json", json.encode(provenance))
    for path in _MACHINE_FILES:
        if not ctx.path(path).exists:
            fail("NuxMachine artifact set is missing " + path)
    elf_check = ctx.execute([
        python,
        elf_verifier,
        "elf",
        ctx.path("jniLibs/arm64-v8a/libnux_machine_capi.so"),
        ctx.path("jniLibs/x86_64/libnux_machine_capi.so"),
    ])
    if elf_check.return_code:
        fail("NuxMachine ELF verification failed:\n" + elf_check.stderr.strip())
    ctx.file("BUILD.bazel", """package(default_visibility = ["//visibility:public"])
filegroup(
    name = "jni_libraries",
    srcs = [
        "jniLibs/arm64-v8a/libnux_machine_capi.so",
        "jniLibs/x86_64/libnux_machine_capi.so",
    ],
)
exports_files(["provenance.json", "include/nux_machine.h"])
""")

_machine = repository_rule(
    implementation = _machine_impl,
    attrs = {
        "pin": attr.label(default = Label("//runtime:machine-artifact.json")),
        "budget": attr.label(default = Label("//runtime:machine-size-budget.json")),
        "toolchain": attr.label(default = Label("//runtime:android-toolchain.properties")),
        "verifier": attr.label(default = Label("//scripts/bazel:machine_artifacts.py")),
        "elf_verifier": attr.label(default = Label("//scripts:verify-android-release.py")),
    },
    environ = ["NUX_MACHINE_USE_LOCAL"],
)

def _extension_impl(ctx):
    _runtime(name = "nuxie_runtime_android")
    _machine(name = "nuxie_machine_android")
    _host_runtime(name = "nuxie_runtime_host")

runtime_artifacts = module_extension(implementation = _extension_impl)
