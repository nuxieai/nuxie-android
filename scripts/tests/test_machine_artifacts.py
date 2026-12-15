import hashlib
import importlib.util
import json
import os
from pathlib import Path
import shutil
import struct
import subprocess
import sys
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import zipfile

ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / "scripts/bazel/machine_artifacts.py"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    loaded = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(loaded)
    return loaded


machine = load_module("machine_artifacts", VERIFIER)
packager = load_module("package_aar", ROOT / "scripts/bazel/package_aar.py")
sdk = load_module("sdk", ROOT / "scripts/bazel/sdk.py")
pool = load_module("pool", ROOT / "scripts/pool.py")
consumer = load_module("test_maven_consumer", ROOT / "scripts/test-maven-consumer.py")
bundler = load_module("bundle_release", ROOT / "scripts/bundle-maven-release.py")
publisher = load_module("publish_release", ROOT / "scripts/publish-maven-release.py")


def elf64(*, alignment: int = 0x4000, offset: int = 0, virtual_address: int = 0, machine_type: int = 183) -> bytes:
    header = bytearray(64)
    header[:16] = b"\x7fELF\x02\x01\x01" + bytes(9)
    struct.pack_into("<HHIQQQIHHHHHH", header, 16, 3, machine_type, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    program_header = struct.pack(
        "<IIQQQQQQ",
        1,
        5,
        offset,
        virtual_address,
        virtual_address,
        1,
        1,
        alignment,
    )
    return bytes(header) + program_header


class MachinePinValidationTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.committed_pin = ROOT / "runtime/machine-artifact.json"
        self.committed_budget = ROOT / "runtime/machine-size-budget.json"
        self.valid_pin = {
            "release": "nux-machine-v0.10.0",
            "url": "https://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip",
            "checksum": "a" * 64,
            "abis": ["arm64-v8a", "x86_64"],
        }

    def write_pin(self, data, name="machine-artifact.json"):
        path = self.directory / name
        path.write_text(json.dumps(data), encoding="utf-8")
        return path

    def run_verify_pin(self, path, *, require_pinned=False, print_json=False):
        command = [sys.executable, str(VERIFIER), "verify-pin", "--pin", str(path)]
        if require_pinned:
            command.append("--require-pinned")
        if print_json:
            command.append("--print-json")
        return subprocess.run(command, capture_output=True, text=True)

    def test_committed_pin_and_budget_are_valid(self):
        is_pinned = machine.validate_pin(self.committed_pin)
        self.assertIsInstance(is_pinned, bool)
        budget = machine.load_budget(self.committed_budget)
        self.assertGreater(budget, 8 * 1024 * 1024)
        result = self.run_verify_pin(self.committed_pin, print_json=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        parsed = json.loads(result.stdout)
        self.assertEqual(set(parsed), {"release", "url", "checksum", "abis"})

    def test_empty_pin_fixture_is_valid_unpinned_and_rejected_when_pin_required(self):
        empty_path = self.write_pin({"release": "", "url": "", "checksum": "", "abis": []}, name="empty.json")
        self.assertFalse(machine.validate_pin(empty_path))
        result = self.run_verify_pin(empty_path, print_json=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(
            json.loads(result.stdout),
            {"release": "", "url": "", "checksum": "", "abis": []},
        )
        required = self.run_verify_pin(empty_path, require_pinned=True)
        self.assertEqual(required.returncode, 1)
        self.assertIn("not pinned", required.stderr)

    def test_valid_populated_pin_passes_and_round_trips(self):
        path = self.write_pin(self.valid_pin)
        self.assertTrue(machine.validate_pin(path))
        result = self.run_verify_pin(path, require_pinned=True, print_json=True)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(json.loads(result.stdout), self.valid_pin)

    def test_rejects_partial_pins(self):
        empty = {"release": "", "url": "", "checksum": "", "abis": []}
        fields = ("release", "url", "checksum", "abis")
        for mask in range(1, (1 << len(fields)) - 1):
            candidate = dict(empty)
            populated = []
            for bit, field in enumerate(fields):
                if mask & (1 << bit):
                    candidate[field] = self.valid_pin[field]
                    populated.append(field)
            with self.subTest(populated=populated):
                path = self.write_pin(candidate)
                with self.assertRaisesRegex(ValueError, "either leave release, url, checksum, and abis empty"):
                    machine.validate_pin(path)

    def test_rejects_extra_missing_duplicate_non_finite_and_malformed_pins(self):
        with self.assertRaisesRegex(ValueError, "JSON object"):
            machine.validate_pin(self.write_pin([]))
        with self.assertRaisesRegex(ValueError, "only release, url, checksum, and abis"):
            machine.validate_pin(self.write_pin(dict(self.valid_pin, extra="nope")))
        missing = dict(self.valid_pin)
        del missing["abis"]
        with self.assertRaisesRegex(ValueError, "only release, url, checksum, and abis"):
            machine.validate_pin(self.write_pin(missing))

        duplicate_path = self.directory / "duplicate.json"
        duplicate_path.write_text(
            '{"release": "", "release": "", "url": "", "checksum": "", "abis": []}',
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "duplicate JSON key"):
            machine.validate_pin(duplicate_path)

        nan_path = self.directory / "nan.json"
        nan_path.write_text(
            '{"release": NaN, "url": "", "checksum": "", "abis": []}',
            encoding="utf-8",
        )
        with self.assertRaises(ValueError):
            machine.validate_pin(nan_path)

        invalid_cases = (
            ("release", "-bad-leading-dash"),
            ("release", "v1..2"),
            ("release", "has space"),
            ("release", "v1/v2"),
            ("release", 123),
            ("url", "http://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip"),
            ("url", "https://example.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip"),
            ("url", "https://github.com/other/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip"),
            ("url", "https://github.com/nuxieai/../releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip"),
            ("url", "https://github.com/nuxieai/nuxie-android/releases/download/wrong-tag/NuxMachineAndroid.zip"),
            ("url", "https://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/Wrong.zip"),
            ("url", "https://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip?x=1"),
            ("url", "https://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip#frag"),
            ("url", "https://user@github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip"),
            ("checksum", "A" * 64),
            ("checksum", "a" * 63),
            ("checksum", "not-a-sha"),
            ("abis", ["arm64-v8a"]),
            ("abis", ["x86_64", "arm64-v8a"]),
            ("abis", ["arm64-v8a", "x86_64", "armeabi-v7a"]),
            ("abis", [123, "x86_64"]),
            ("abis", "arm64-v8a"),
        )
        for field, value in invalid_cases:
            with self.subTest(field=field, value=value):
                candidate = dict(self.valid_pin, **{field: value})
                with self.assertRaises(ValueError):
                    machine.validate_pin(self.write_pin(candidate))


class MachineSelectionAndExtractionTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.tree = self.directory / "machine-prebuilt"
        self.provenance = self.directory / "local-machine-artifact.json"
        self.pin = self.directory / "machine-artifact.json"
        self.budget = self.directory / "machine-size-budget.json"
        self.budget.write_text(json.dumps({"maximumBytes": 10000}), encoding="utf-8")
        self.pin.write_text(
            json.dumps({"release": "", "url": "", "checksum": "", "abis": []}),
            encoding="utf-8",
        )
        for name in machine.FILES:
            path = self.tree / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(name.encode())
        self.provenance.write_text(
            json.dumps(
                {
                    "mode": "local",
                    "purpose": "product",
                    "sourceCommit": "b" * 40,
                    "androidNdk": "29.0.14206865",
                    "files": machine.inspect_tree(self.tree, 10000),
                }
            ),
            encoding="utf-8",
        )

    def select(self, mode):
        environment = os.environ.copy()
        environment.pop("NUX_MACHINE_USE_LOCAL", None)
        if mode is not None:
            environment["NUX_MACHINE_USE_LOCAL"] = mode
        return subprocess.run(
            [
                sys.executable,
                str(VERIFIER),
                "select",
                "--tree",
                str(self.tree),
                "--provenance",
                str(self.provenance),
                "--pin",
                str(self.pin),
                "--budget",
                str(self.budget),
            ],
            env=environment,
            capture_output=True,
            text=True,
        )

    def test_unset_empty_and_zero_select_none_when_unpinned_even_if_local_exists(self):
        for mode in (None, "", "0"):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual((result.returncode, result.stdout, result.stderr), (0, "none\n", ""))

    def test_unset_empty_and_zero_select_published_when_pinned(self):
        self.provenance.unlink()
        self.pin.write_text(
            json.dumps(
                {
                    "release": "nux-machine-v0.10.0",
                    "url": "https://github.com/nuxieai/nuxie-android/releases/download/nux-machine-v0.10.0/NuxMachineAndroid.zip",
                    "checksum": "c" * 64,
                    "abis": ["arm64-v8a", "x86_64"],
                }
            ),
            encoding="utf-8",
        )
        for mode in (None, "", "0"):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual((result.returncode, result.stdout, result.stderr), (0, "published\n", ""))

    def test_unset_empty_and_zero_fail_closed_on_partial_pin(self):
        self.pin.write_text(
            json.dumps({"release": "nux-machine-v0.10.0", "url": "", "checksum": "", "abis": []}),
            encoding="utf-8",
        )
        for mode in (None, "", "0"):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stdout, "")

    def test_one_selects_verified_local(self):
        result = self.select("1")
        self.assertEqual((result.returncode, result.stdout, result.stderr), (0, "local\n", ""))

    def test_invalid_env_values_are_refused(self):
        for mode in ("2", "true", "yes", " "):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stdout, "")
                self.assertEqual(result.stderr, "NUX_MACHINE_USE_LOCAL must be unset, 1 or 0\n")

    def test_local_selection_fails_closed_on_missing_tampered_or_wrong_provenance(self):
        # Missing provenance
        saved_prov = self.provenance.read_text(encoding="utf-8")
        self.provenance.unlink()
        result = self.select("1")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr, machine.LOCAL_MACHINE_REQUIRED + "\n")
        self.provenance.write_text(saved_prov, encoding="utf-8")

        # Tampered file
        target = self.tree / machine.FILES[-1]
        original_bytes = target.read_bytes()
        target.write_bytes(b"tampered")
        result = self.select("1")
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stderr, machine.LOCAL_MACHINE_REQUIRED + "\n")
        target.write_bytes(original_bytes)

        # Wrong provenance fields
        original_prov = json.loads(saved_prov)
        for field, value in (
            ("mode", "published"),
            ("androidNdk", "28.0.0"),
            ("sourceCommit", "not-a-sha"),
            ("purpose", "tests-only"),
        ):
            with self.subTest(field=field):
                self.provenance.write_text(json.dumps(dict(original_prov, **{field: value})), encoding="utf-8")
                result = self.select("1")
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stderr, machine.LOCAL_MACHINE_REQUIRED + "\n")
        self.provenance.write_text(saved_prov, encoding="utf-8")

        # Symlink inside tree
        symlink = self.tree / "include/link.h"
        symlink.symlink_to(self.tree / "include/nux_machine.h")
        result = self.select("1")
        self.assertEqual(result.returncode, 1)
        symlink.unlink()

    def test_extract_valid_product_archive(self):
        archive = self.directory / "product.zip"
        with zipfile.ZipFile(archive, "w") as out:
            for name in machine.FILES:
                out.writestr(name, ("payload:" + name).encode())
        dest = self.directory / "extracted"
        machine.extract(archive, dest, 10000)
        for name in machine.FILES:
            self.assertEqual((dest / name).read_bytes(), ("payload:" + name).encode())

    def test_extract_rejects_zip_slip_symlinks_compiler_header_and_budget(self):
        # Zip-slip
        for bad_path in ("../outside", "/abs/nux_machine.h", "include/../../outside", "include\\nux_machine.h"):
            with self.subTest(bad_path=bad_path):
                archive = self.directory / "zipslip.zip"
                with zipfile.ZipFile(archive, "w") as out:
                    out.writestr(bad_path, b"evil")
                with self.assertRaises(ValueError):
                    machine.extract(archive, self.directory / "out-slip", 10000)
                self.assertFalse((self.directory / "outside").exists())

        # Symlink member
        symlink_zip = self.directory / "symlink.zip"
        with zipfile.ZipFile(symlink_zip, "w") as out:
            info = zipfile.ZipInfo("include/nux_machine.h")
            info.create_system = 3
            info.external_attr = (0o120777 << 16)
            out.writestr(info, b"/etc/passwd")
            out.writestr("jniLibs/arm64-v8a/libnux_machine_capi.so", b"arm64")
            out.writestr("jniLibs/x86_64/libnux_machine_capi.so", b"x86_64")
        with self.assertRaisesRegex(ValueError, "symlink"):
            machine.extract(symlink_zip, self.directory / "out-symlink", 10000)

        # Compiler header
        compiler_zip = self.directory / "compiler.zip"
        with zipfile.ZipFile(compiler_zip, "w") as out:
            for name in machine.FILES:
                out.writestr(name, b"ok")
            out.writestr("include/nux_machine_compile.h", b"compiler header")
        with self.assertRaisesRegex(ValueError, "nux_machine_compile.h"):
            machine.extract(compiler_zip, self.directory / "out-compiler", 10000)

        # Extra or missing file
        incomplete_zip = self.directory / "incomplete.zip"
        with zipfile.ZipFile(incomplete_zip, "w") as out:
            out.writestr("include/nux_machine.h", b"hdr")
            out.writestr("jniLibs/arm64-v8a/libnux_machine_capi.so", b"arm64")
        with self.assertRaisesRegex(ValueError, "exactly include/nux_machine.h"):
            machine.extract(incomplete_zip, self.directory / "out-incomplete", 10000)

        # Budget exceeded
        large_zip = self.directory / "large.zip"
        with zipfile.ZipFile(large_zip, "w") as out:
            for name in machine.FILES:
                out.writestr(name, b"x" * 100)
        with self.assertRaisesRegex(ValueError, "budget"):
            machine.extract(large_zip, self.directory / "out-large", 250)

        # Empty file
        empty_zip = self.directory / "empty.zip"
        with zipfile.ZipFile(empty_zip, "w") as out:
            out.writestr("include/nux_machine.h", b"")
            out.writestr("jniLibs/arm64-v8a/libnux_machine_capi.so", b"arm64")
            out.writestr("jniLibs/x86_64/libnux_machine_capi.so", b"x86_64")
        with self.assertRaisesRegex(ValueError, "empty"):
            machine.extract(empty_zip, self.directory / "out-empty", 10000)

    def test_stamp_validates_product_metadata_and_digests(self):
        digests = machine.inspect_tree(self.tree, 10000)
        metadata = {
            "schemaVersion": 1,
            "purpose": "product",
            "nuxieDevRevision": "c" * 40,
            "androidNdkVersion": "29.0.14206865",
            "headers": [{"path": "include/nux_machine.h", "sha256": digests["include/nux_machine.h"]}],
            "abis": [
                {
                    "abi": "arm64-v8a",
                    "library": "jniLibs/arm64-v8a/libnux_machine_capi.so",
                    "sha256": digests["jniLibs/arm64-v8a/libnux_machine_capi.so"],
                },
                {
                    "abi": "x86_64",
                    "library": "jniLibs/x86_64/libnux_machine_capi.so",
                    "sha256": digests["jniLibs/x86_64/libnux_machine_capi.so"],
                },
            ],
        }
        meta_path = self.directory / "NuxMachineAndroid.metadata.json"
        meta_path.write_text(json.dumps(metadata), encoding="utf-8")
        out_path = self.directory / "stamped.json"
        stamped = machine.stamp(self.tree, meta_path, "29.0.14206865", 10000, out_path)
        self.assertEqual(stamped["mode"], "local")
        self.assertEqual(stamped["sourceCommit"], "c" * 40)
        machine.verify_local(self.tree, out_path, 10000)

        # Reject tests-only purpose
        meta_path.write_text(json.dumps(dict(metadata, purpose="tests-only")), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "purpose must be 'product'"):
            machine.stamp(self.tree, meta_path, "29.0.14206865", 10000, out_path)

        # Reject wrong NDK
        meta_path.write_text(json.dumps(dict(metadata, androidNdkVersion="28.0.0")), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "NDK version mismatch"):
            machine.stamp(self.tree, meta_path, "29.0.14206865", 10000, out_path)

        # Reject missing headers or abis inventories
        for missing_key in ("headers", "abis"):
            with self.subTest(missing_key=missing_key):
                partial = dict(metadata)
                del partial[missing_key]
                meta_path.write_text(json.dumps(partial), encoding="utf-8")
                with self.assertRaisesRegex(ValueError, f"missing required '{missing_key}'"):
                    machine.stamp(self.tree, meta_path, "29.0.14206865", 10000, out_path)

        # Reject digest mismatch
        bad_abis = [dict(item) for item in metadata["abis"]]
        bad_abis[0]["sha256"] = "0" * 64
        meta_path.write_text(json.dumps(dict(metadata, abis=bad_abis)), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "ABI digests do not match"):
            machine.stamp(self.tree, meta_path, "29.0.14206865", 10000, out_path)

        # Uses shared android-toolchain.properties pin rather than a hardcoded NDK
        custom_toolchain = self.directory / "android-toolchain.properties"
        custom_toolchain.write_text("ndkVersion=30.0.1\n", encoding="utf-8")
        meta_path.write_text(json.dumps(dict(metadata, androidNdkVersion="30.0.1")), encoding="utf-8")
        stamped_custom = machine.stamp(
            self.tree, meta_path, "30.0.1", 10000, out_path, toolchain_path=custom_toolchain
        )
        self.assertEqual(stamped_custom["androidNdk"], "30.0.1")
        machine.verify_local(self.tree, out_path, 10000, toolchain_path=custom_toolchain)
        with self.assertRaises(ValueError):
            machine.verify_local(self.tree, out_path, 10000)

    def test_stage_machine_recovers_verified_backup_after_interrupted_provenance_swap(self):
        workspace = self.directory / "stage-repo"
        (workspace / "runtime").mkdir(parents=True)
        (workspace / "scripts/bazel").mkdir(parents=True)
        for rel in (
            "runtime/android-toolchain.properties",
            "runtime/machine-size-budget.json",
            "scripts/stage-machine.sh",
            "scripts/verify-android-release.py",
            "scripts/bazel/machine_artifacts.py",
        ):
            shutil.copy2(ROOT / rel, workspace / rel)

        def make_product(name, marker):
            product = self.directory / name
            (product / "include").mkdir(parents=True)
            (product / "jniLibs/arm64-v8a").mkdir(parents=True)
            (product / "jniLibs/x86_64").mkdir(parents=True)
            hdr = f"// {marker}\n".encode()
            arm = elf64(machine_type=183) + marker.encode()
            x86 = elf64(machine_type=62) + marker.encode()
            (product / "include/nux_machine.h").write_bytes(hdr)
            (product / "jniLibs/arm64-v8a/libnux_machine_capi.so").write_bytes(arm)
            (product / "jniLibs/x86_64/libnux_machine_capi.so").write_bytes(x86)
            metadata = {
                "schemaVersion": 1,
                "purpose": "product",
                "nuxieDevRevision": "a" * 40,
                "androidNdkVersion": "29.0.14206865",
                "headers": [{"path": "include/nux_machine.h", "sha256": hashlib.sha256(hdr).hexdigest()}],
                "abis": [
                    {"abi": "arm64-v8a", "library": "jniLibs/arm64-v8a/libnux_machine_capi.so", "sha256": hashlib.sha256(arm).hexdigest()},
                    {"abi": "x86_64", "library": "jniLibs/x86_64/libnux_machine_capi.so", "sha256": hashlib.sha256(x86).hexdigest()},
                ],
            }
            (product / "NuxMachineAndroid.metadata.json").write_text(json.dumps(metadata), encoding="utf-8")
            return product

        old_product = make_product("old-product", "old-verified")
        staged = subprocess.run(
            ["bash", str(workspace / "scripts/stage-machine.sh"), str(old_product)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(staged.returncode, 0, staged.stderr)

        # Simulate crash after moving new tree into runtime/machine-prebuilt but
        # before moving new local-machine-artifact.json into place.
        live = workspace / "runtime/machine-prebuilt"
        backup = workspace / "runtime/.machine-prebuilt-999-1-1.backup"
        shutil.move(str(live), str(backup))
        (live / "include").mkdir(parents=True)
        (live / "jniLibs/arm64-v8a").mkdir(parents=True)
        (live / "jniLibs/x86_64").mkdir(parents=True)
        (live / "include/nux_machine.h").write_bytes(b"// mismatched new tree\n")
        (live / "jniLibs/arm64-v8a/libnux_machine_capi.so").write_bytes(elf64(machine_type=183) + b"new")
        (live / "jniLibs/x86_64/libnux_machine_capi.so").write_bytes(elf64(machine_type=62) + b"new")

        # Next invocation with an invalid input must still restore the verified
        # backup before failing on the bad input.
        failed = subprocess.run(
            ["bash", str(workspace / "scripts/stage-machine.sh"), str(self.directory / "missing-dir")],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(failed.returncode, 0)
        self.assertEqual((live / "include/nux_machine.h").read_bytes(), b"// old-verified\n")
        self.assertFalse(backup.exists())
        # Overlapping staging invocations serialize on runtime/.machine-install.lock
        second_product = make_product("second-product", "second-verified")
        procs = [
            subprocess.Popen(
                ["bash", str(workspace / "scripts/stage-machine.sh"), str(product)],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
            )
            for product in (old_product, second_product)
        ]
        results = [proc.communicate(timeout=30) for proc in procs]
        for proc, (_, stderr) in zip(procs, results):
            self.assertEqual(proc.returncode, 0, stderr)
        machine.verify_local(
            live,
            workspace / "runtime/local-machine-artifact.json",
            machine.load_budget(workspace / "runtime/machine-size-budget.json"),
        )


class MachineAarAndPrepareTests(unittest.TestCase):
    def setUp(self):
        guard = patch.object(sdk, "pool_dispatch", return_value=None)
        guard.start()
        self.addCleanup(guard.stop)
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)

    def aar_fixture(self):
        base = self.directory / "base.aar"
        with zipfile.ZipFile(base, "w") as archive:
            archive.writestr("AndroidManifest.xml", b"<manifest package='ai.nuxie.sdk'/>")
            archive.writestr("classes.jar", b"compiled SDK jar")
            archive.writestr("R.txt", b"int string nuxie_accessibility_on 0x1234")
            archive.writestr("res/values-fr/nuxie_accessibility.xml", b"<resources/>")
        lint = self.directory / "lint.jar"
        lint.write_bytes(b"compiled lint jar")
        consumer = ROOT / "nuxie-android/consumer-rules.pro"
        libraries = []
        shims = []
        machine_libs = []
        for abi in packager.ABIS:
            abi_dir = self.directory / abi
            abi_dir.mkdir()
            machine_type = 183 if abi == "arm64-v8a" else 62
            for name in packager.RUNTIME_LIBRARIES:
                path = abi_dir / name
                path.write_bytes(elf64(machine_type=machine_type))
                libraries.append(path)
            shim = abi_dir / "libnuxie_runtime_android.so"
            shim.write_bytes(elf64(machine_type=machine_type))
            shims.append(abi + "=" + str(shim))
            machine_lib = abi_dir / "libnux_machine_capi.so"
            machine_lib.write_bytes(elf64(machine_type=machine_type))
            machine_libs.append(machine_lib)
        return base, lint, consumer, shims, libraries, machine_libs

    def test_package_aar_handles_zero_two_and_rejects_partial_or_unexpected_machine_libs(self):
        base, lint, consumer, shims, libraries, machine_libs = self.aar_fixture()

        # 0 machine libs
        out_none = self.directory / "sdk-none.aar"
        packager.aar(base, lint, consumer, shims, libraries, out_none, machine=())
        with zipfile.ZipFile(out_none) as archive:
            sos = {name for name in archive.namelist() if name.endswith(".so")}
            self.assertEqual(len(sos), 6)
            self.assertFalse(any("libnux_machine_capi.so" in name for name in sos))

        # 2 machine libs (exact both ABIs, deterministic)
        out_both = self.directory / "sdk-both.aar"
        out_both_repeat = self.directory / "sdk-both-repeat.aar"
        packager.aar(base, lint, consumer, shims, libraries, out_both, machine=machine_libs)
        packager.aar(base, lint, consumer, shims, libraries, out_both_repeat, machine=machine_libs)
        self.assertEqual(out_both.read_bytes(), out_both_repeat.read_bytes())
        with zipfile.ZipFile(out_both) as archive:
            sos = {name for name in archive.namelist() if name.endswith(".so")}
            self.assertEqual(
                sos,
                {
                    f"jni/{abi}/{name}"
                    for abi in ("arm64-v8a", "x86_64")
                    for name in (
                        "libc++_shared.so",
                        "libnux_capi.so",
                        "libnuxie_runtime_android.so",
                        "libnux_machine_capi.so",
                    )
                },
            )

        # 1 machine lib (partial ABI set) -> rejected
        with self.assertRaisesRegex(ValueError, "Incomplete machine library set"):
            packager.aar(base, lint, consumer, shims, libraries, self.directory / "bad-one.aar", machine=machine_libs[:1])

        # Duplicate ABI -> rejected
        with self.assertRaisesRegex(ValueError, "Unexpected or duplicate machine library"):
            packager.aar(
                base, lint, consumer, shims, libraries, self.directory / "bad-dup.aar",
                machine=[machine_libs[0], machine_libs[0]],
            )

        # Unexpected filename -> rejected
        bogus = self.directory / "arm64-v8a/libunexpected.so"
        bogus.write_bytes(b"bad")
        with self.assertRaisesRegex(ValueError, "Unexpected or duplicate machine library"):
            packager.aar(base, lint, consumer, shims, libraries, self.directory / "bad-name.aar", machine=[bogus])

    def test_sdk_prepare_refuses_local_machine_on_signed_or_source_addressed_releases(self):
        for signed, version in ((True, "1.0.0"), (False, "1.0.0-" + "a" * 40)):
            for machine_env in ("1", "true", "2"):
                with self.subTest(signed=signed, version=version, machine_env=machine_env), \
                        patch.dict(os.environ, {"NUX_RUNTIME_USE_LOCAL": "0", "NUX_MACHINE_USE_LOCAL": machine_env}, clear=True), \
                        patch.object(sdk, "bazel") as build, \
                        patch.object(sdk, "source_identity") as source:
                    with self.assertRaisesRegex(ValueError, "NUX_MACHINE_USE_LOCAL"):
                        sdk.prepare(SimpleNamespace(maven_version=version, sign=signed, output=self.directory))
                    build.assert_not_called()
                    source.assert_not_called()

    def test_sdk_prepare_refuses_local_machine_provenance_and_records_published_or_omits_none(self):
        inputs = {}
        for suffix, label in sdk.TARGETS.items():
            path = self.directory / ("input" + suffix)
            path.write_bytes(suffix.encode())
            inputs[label] = path
        runtime_prov = self.directory / "runtime-prov.json"
        runtime_prov.write_text(json.dumps({"mode": "published", "checksum": "a" * 64}), encoding="utf-8")
        inputs["@nuxie_runtime_android//:provenance.json"] = runtime_prov
        machine_prov = self.directory / "machine-prov.json"
        inputs["@nuxie_machine_android//:provenance.json"] = machine_prov

        # Local provenance rejected on release prepare
        machine_prov.write_text(json.dumps({"mode": "local", "sourceCommit": "a" * 40}), encoding="utf-8")
        args = SimpleNamespace(output=self.directory / "out-local", maven_version="0.2.0-" + "a" * 40, sign=False)
        with patch.dict(os.environ, {"NUX_RUNTIME_USE_LOCAL": "0"}, clear=True), \
                patch.object(sdk, "source_identity", return_value=("a" * 40, False)), \
                patch.object(sdk, "toolchain", return_value=(self.directory, self.directory)), \
                patch.object(sdk, "bazel"), \
                patch.object(sdk, "artifact", side_effect=inputs.__getitem__):
            with self.assertRaisesRegex(ValueError, "locally staged NuxMachine"):
                sdk.prepare(args)

        # mode == "none" omits "machine" and passes include_machine=False
        machine_prov.write_text(json.dumps({"mode": "none"}), encoding="utf-8")
        out_none = self.directory / "out-none"
        args_none = SimpleNamespace(output=out_none, maven_version="0.2.0-" + "a" * 40, sign=False)
        with patch.dict(os.environ, {"NUX_RUNTIME_USE_LOCAL": "0"}, clear=True), \
                patch.object(sdk, "source_identity", return_value=("a" * 40, False)), \
                patch.object(sdk, "toolchain", return_value=(self.directory, self.directory)), \
                patch.object(sdk, "bazel"), \
                patch.object(sdk, "artifact", side_effect=inputs.__getitem__), \
                patch.object(sdk, "verify_api"), \
                patch.object(sdk, "verify_native") as verify_native:
            sdk.prepare(args_none)
        verify_native.assert_called_once_with(inputs["//:sdk_aar"], self.directory, include_machine=False)
        receipt_none = json.loads((out_none / "sdk-artifacts.json").read_text(encoding="utf-8"))
        self.assertNotIn("machine", receipt_none)

        # mode == "published" includes "machine" and passes include_machine=True
        published_machine = {
            "mode": "published",
            "release": "nux-machine-v0.10.0",
            "checksum": "d" * 64,
            "abis": ["arm64-v8a", "x86_64"],
        }
        machine_prov.write_text(json.dumps(published_machine), encoding="utf-8")
        out_pub = self.directory / "out-pub"
        args_pub = SimpleNamespace(output=out_pub, maven_version="0.2.0-" + "a" * 40, sign=False)
        with patch.dict(os.environ, {"NUX_RUNTIME_USE_LOCAL": "0"}, clear=True), \
                patch.object(sdk, "source_identity", return_value=("a" * 40, False)), \
                patch.object(sdk, "toolchain", return_value=(self.directory, self.directory)), \
                patch.object(sdk, "bazel"), \
                patch.object(sdk, "artifact", side_effect=inputs.__getitem__), \
                patch.object(sdk, "verify_api"), \
                patch.object(sdk, "verify_native") as verify_native:
            sdk.prepare(args_pub)
        verify_native.assert_called_once_with(inputs["//:sdk_aar"], self.directory, include_machine=True)
        receipt_pub = json.loads((out_pub / "sdk-artifacts.json").read_text(encoding="utf-8"))
        self.assertEqual(receipt_pub["machine"], published_machine)

    def test_release_bundler_and_publisher_refuse_local_machine(self):
        for bad_mode in ("1", "true", "2"):
            with self.subTest(bad_mode=bad_mode), \
                    patch.dict(os.environ, {"NUX_RUNTIME_USE_LOCAL": "0", "NUX_MACHINE_USE_LOCAL": bad_mode}, clear=True), \
                    patch.object(bundler.subprocess, "run") as bundle_run, \
                    patch.object(publisher.subprocess, "run") as publish_run:
                with self.assertRaisesRegex(ValueError, "NUX_MACHINE_USE_LOCAL"):
                    bundler.bundle(
                        self.directory, "1.0.0", self.directory / "key.asc", "A" * 40, self.directory / "bundle.zip"
                    )
                bundle_run.assert_not_called()
                with self.assertRaisesRegex(ValueError, "NUX_MACHINE_USE_LOCAL"):
                    publisher.prepare("1.0.0", self.directory / "key.asc", "A" * 40, self.directory / "out")
                publish_run.assert_not_called()

    def test_verify_native_enforces_machine_library_presence_and_absence(self):
        base, lint, consumer, shims, libraries, machine_libs = self.aar_fixture()
        aar_without = self.directory / "without.aar"
        aar_with = self.directory / "with.aar"
        packager.aar(base, lint, consumer, shims, libraries, aar_without, machine=())
        packager.aar(base, lint, consumer, shims, libraries, aar_with, machine=machine_libs)

        ndk = self.directory / "ndk"
        readelf = ndk / "toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf"
        readelf.parent.mkdir(parents=True)
        readelf.write_text("#!/bin/sh\n", encoding="utf-8")

        def fake_readelf(cmd, text=True):
            if cmd[-1].endswith("-machine.so"):
                return " 0x0000000000000001 (NEEDED) Shared library: [libc.so]\n"
            return " 0x0000000000000001 (NEEDED) Shared library: [libnux_capi.so]\n"

        with patch.object(sdk.subprocess, "check_output", side_effect=fake_readelf):
            sdk.verify_native(aar_without, ndk, include_machine=False)
            sdk.verify_native(aar_with, ndk, include_machine=True)
            with self.assertRaises(subprocess.CalledProcessError):
                sdk.verify_native(aar_with, ndk, include_machine=False)
            with self.assertRaises(subprocess.CalledProcessError):
                sdk.verify_native(aar_without, ndk, include_machine=True)

    def test_pool_dispatch_stays_local_when_nux_machine_use_local_is_active_or_invalid(self):
        for value in ("1", "invalid"):
            with self.subTest(value=value), \
                    patch.dict(os.environ, {
                        "_NUXIE_POOL_NESTED": "0",
                        "NUXIE_HOMELAB": "1",
                        "NUXIE_EXECUTION": "pool",
                        "NUXIE_CI_RUNNER_POLICY_VERSION": "0",
                        "NUX_MACHINE_USE_LOCAL": value,
                    }, clear=True):
                self.assertIsNone(pool.dispatch("gradle", [":nuxie-android:assembleRelease"]))
                args = SimpleNamespace(command="build", maven_version="0.10.0", sign=False, output=self.directory)
                self.assertIsNone(sdk.pool_dispatch(args))

    def test_maven_consumer_inventory_uses_explicit_flag_or_selected_coordinate_receipt(self):
        repo = self.directory / "maven-repo"
        repo.mkdir()

        def write_aar_and_receipt(version, aar_bytes, *, machine_entry=None, receipt_aar_bytes=None):
            aar_rel = f"ai/nuxie/nuxie-android/{version}/nuxie-android-{version}.aar"
            aar_path = repo / aar_rel
            aar_path.parent.mkdir(parents=True, exist_ok=True)
            aar_path.write_bytes(aar_bytes)
            recorded = aar_bytes if receipt_aar_bytes is None else receipt_aar_bytes
            receipt = {
                "maven": {"version": version},
                "artifacts": [
                    {
                        "kind": "maven",
                        "path": aar_rel,
                        "size": len(recorded),
                        "sha256": hashlib.sha256(recorded).hexdigest(),
                    }
                ],
            }
            if machine_entry is not None:
                receipt["machine"] = machine_entry
            (repo / "sdk-artifacts.json").write_text(json.dumps(receipt), encoding="utf-8")

        current_version = consumer.declared_sdk_version(ROOT)

        # Matching receipt says machine is present even if checkout pin is empty.
        write_aar_and_receipt(current_version, b"aar-with-machine", machine_entry={"mode": "published"})
        self.assertTrue(consumer.resolve_expect_machine(ROOT, current_version, repo.as_uri(), None))

        # Stale receipt (AAR overwritten without updating sdk-artifacts.json) is ignored.
        write_aar_and_receipt(
            current_version,
            b"gradle-overwritten-aar",
            machine_entry={"mode": "local"},
            receipt_aar_bytes=b"old-bazel-aar",
        )
        self.assertEqual(
            consumer.resolve_expect_machine(ROOT, current_version, repo.as_uri(), None),
            machine.validate_pin(ROOT / "runtime/machine-artifact.json"),
        )

        # Matching local receipt without machine says false even if NUX_MACHINE_USE_LOCAL=1 in ambient env.
        write_aar_and_receipt("0.9.0", b"aar-without-machine")
        with patch.dict(os.environ, {"NUX_MACHINE_USE_LOCAL": "1"}):
            self.assertFalse(consumer.resolve_expect_machine(ROOT, "0.9.0", repo.as_uri(), None))

        # Explicit flags always win regardless of checkout state or version.
        self.assertTrue(consumer.resolve_expect_machine(ROOT, "0.1.0", "https://repo.maven.apache.org/maven2", True))
        self.assertFalse(consumer.resolve_expect_machine(ROOT, "0.1.0", "https://repo.maven.apache.org/maven2", False))

        # Non-current remote coordinate without receipt or explicit flag fails closed.
        with self.assertRaisesRegex(RuntimeError, "--expect-machine"):
            consumer.resolve_expect_machine(ROOT, "0.1.0", "https://repo.maven.apache.org/maven2", None)


if __name__ == "__main__":
    unittest.main()
