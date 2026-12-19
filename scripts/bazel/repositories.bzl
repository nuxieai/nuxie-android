"""Checksummed publication inputs; the Android SDK never compiles runtime sources."""

_FILES = [
    "THIRD_PARTY_NOTICES.md",
    "include/nux_capi.generated.h",
    "include/nux_machine.h",
    "jniLibs/arm64-v8a/libnux_capi.so",
    "jniLibs/x86_64/libnux_capi.so",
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
cc_library(name = "capi_headers", hdrs = ["include/nux_capi.generated.h", "include/nux_machine.h"], includes = ["include"])
cc_library(name = "capi", deps = [":capi_headers", ":capi_shared"])
filegroup(name = "jni_libraries", srcs = glob(["jniLibs/**/*.so"]))
exports_files(["provenance.json", "THIRD_PARTY_NOTICES.md", "include/nux_machine.h"])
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

def _extension_impl(ctx):
    _runtime(name = "nuxie_runtime_android")
    _host_runtime(name = "nuxie_runtime_host")

runtime_artifacts = module_extension(implementation = _extension_impl)
