import importlib.util
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[2]
VERIFIER = ROOT / 'scripts/bazel/runtime_artifacts.py'
spec = importlib.util.spec_from_file_location('runtime_artifacts', VERIFIER)
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)
bundle_spec = importlib.util.spec_from_file_location('bundle_release', ROOT / 'scripts/bundle-maven-release.py')
bundler = importlib.util.module_from_spec(bundle_spec)
bundle_spec.loader.exec_module(bundler)


class RuntimeSelectionTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.tree = self.directory / 'prebuilt'
        self.provenance = self.directory / 'local-artifact.json'
        self.budget = self.directory / 'size-budget.json'
        self.budget.write_text(json.dumps({'maximumBytes': 10000}))
        for name in runtime.FILES:
            path = self.tree / name
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(name.encode())
        self.provenance.write_text(json.dumps({
            'mode': 'local', 'sourceCommit': 'a' * 40, 'androidNdk': '29.0.14206865',
            'files': runtime.inspect_tree(self.tree, 10000),
        }))

    def select(self, mode):
        # Override the request runner's =1, including a truly unset environment.
        environment = os.environ.copy()
        environment.pop('NUXIE_RUNTIME_USE_LOCAL', None)
        if mode is not None:
            environment['NUXIE_RUNTIME_USE_LOCAL'] = mode
        return subprocess.run([
            sys.executable, str(VERIFIER), 'select', '--tree', str(self.tree),
            '--provenance', str(self.provenance), '--budget', str(self.budget),
        ], env=environment, capture_output=True, text=True)

    def test_unset_and_one_select_verified_local(self):
        for mode in (None, '1'):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual((result.returncode, result.stdout, result.stderr), (0, 'local\n', ''))

    def test_zero_selects_published_without_local_staging(self):
        self.provenance.unlink()
        result = self.select('0')
        self.assertEqual((result.returncode, result.stdout, result.stderr), (0, 'published\n', ''))

    def test_other_values_are_refused(self):
        for mode in ('', '2', 'true'):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stdout, '')
                self.assertEqual(result.stderr, 'NUXIE_RUNTIME_USE_LOCAL must be unset, 1 or 0\n')

    def assert_not_staged(self):
        for mode in (None, '1'):
            with self.subTest(mode=mode):
                result = self.select(mode)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stdout, '')
                self.assertEqual(result.stderr, runtime.LOCAL_RUNTIME_REQUIRED + '\n')

    def test_missing_provenance_has_the_shared_staging_message(self):
        self.provenance.unlink()
        self.assert_not_staged()

    def test_incomplete_tree_has_the_shared_staging_message(self):
        (self.tree / runtime.FILES[-1]).unlink()
        self.assert_not_staged()

    def test_tampered_header_or_library_has_the_shared_staging_message(self):
        for name in (runtime.FILES[0], runtime.FILES[-1]):
            with self.subTest(name=name):
                path = self.tree / name
                previous = path.read_bytes()
                path.write_bytes(b'tampered')
                self.assert_not_staged()
                path.write_bytes(previous)

    def test_wrong_source_or_ndk_provenance_is_refused(self):
        original = json.loads(self.provenance.read_text())
        for field, value in [('mode', 'published'), ('sourceCommit', ''), ('androidNdk', '28')]:
            with self.subTest(field=field):
                self.provenance.write_text(json.dumps(dict(original, **{field: value})))
                self.assert_not_staged()

    def test_release_bundling_refuses_local_before_reading_or_signing(self):
        for mode in (None, '1', '', 'other'):
            with self.subTest(mode=mode), patch.dict(os.environ, {}, clear=True), \
                 patch.object(bundler.subprocess, 'run') as run:
                if mode is not None:
                    os.environ['NUXIE_RUNTIME_USE_LOCAL'] = mode
                with self.assertRaisesRegex(ValueError, 'NUXIE_RUNTIME_USE_LOCAL=0'):
                    bundler.bundle(self.directory, '1.0.0', self.directory / 'key.asc', 'A' * 40,
                                   self.directory / 'bundle.zip')
                run.assert_not_called()


class RuntimePinValidationTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.directory = Path(temporary.name)
        self.committed_pin = ROOT / 'runtime/artifact.json'
        self.base_pin = json.loads(self.committed_pin.read_text(encoding='utf-8'))

    def write_pin(self, data):
        path = self.directory / 'artifact.json'
        path.write_text(json.dumps(data), encoding='utf-8')
        return path

    def run_verify_pin(self, path, print_json=False):
        command = [sys.executable, str(VERIFIER), 'verify-pin', '--pin', str(path)]
        if print_json:
            command.append('--print-json')
        return subprocess.run(
            command,
            capture_output=True,
            text=True,
        )

    def test_committed_pin_passes_validation_and_round_trips_json(self):
        pin = runtime.verify_pin(self.committed_pin)
        min_version, max_version = runtime.validate_luau_bytecode_bounds(pin)
        self.assertGreaterEqual(min_version, 1)
        self.assertLessEqual(min_version, max_version)
        result = self.run_verify_pin(self.committed_pin)
        self.assertEqual((result.returncode, result.stdout, result.stderr), (0, '', ''))
        printed = self.run_verify_pin(self.committed_pin, print_json=True)
        self.assertEqual(printed.returncode, 0)
        self.assertEqual(printed.stderr, '')
        self.assertEqual(json.loads(printed.stdout), pin)

    def test_accepts_ordered_luau_bytecode_bounds(self):
        for min_version, max_version in ((1, 1), (3, 11), (6, 6), (3, 13), (1, 255), (255, 255)):
            with self.subTest(min_version=min_version, max_version=max_version):
                candidate = dict(
                    self.base_pin,
                    luauBytecodeVersionMin=min_version,
                    luauBytecodeVersionMax=max_version,
                )
                pin = runtime.verify_pin(self.write_pin(candidate))
                self.assertEqual(
                    runtime.validate_luau_bytecode_bounds(pin),
                    (min_version, max_version),
                )

    def test_rejects_missing_luau_bytecode_bounds(self):
        for keys in (
            ('luauBytecodeVersionMin',),
            ('luauBytecodeVersionMax',),
            ('luauBytecodeVersionMin', 'luauBytecodeVersionMax'),
        ):
            with self.subTest(keys=keys):
                candidate = dict(self.base_pin)
                for key in keys:
                    del candidate[key]
                path = self.write_pin(candidate)
                with self.assertRaisesRegex(ValueError, 'missing'):
                    runtime.verify_pin(path)
                result = self.run_verify_pin(path)
                self.assertEqual(result.returncode, 1)
                self.assertIn('missing', result.stderr)

    def test_rejects_bool_non_int_and_out_of_range_luau_bytecode_bounds(self):
        invalid_values = (
            True, False, None, 0, -1, -3, -18446744073709551613, 256, 1000,
            3.0, 11.5, '3', [3], {'min': 3},
        )
        for field in ('luauBytecodeVersionMin', 'luauBytecodeVersionMax'):
            for value in invalid_values:
                with self.subTest(field=field, value=value):
                    candidate = dict(self.base_pin, **{field: value})
                    path = self.write_pin(candidate)
                    with self.assertRaisesRegex(ValueError, f'{field} must be an integer in 1..255'):
                        runtime.verify_pin(path)
                    result = self.run_verify_pin(path)
                    self.assertEqual(result.returncode, 1)
                    self.assertIn(f'{field} must be an integer in 1..255', result.stderr)

    def test_rejects_inverted_luau_bytecode_bounds(self):
        for min_version, max_version in ((4, 3), (12, 11), (2, 1)):
            with self.subTest(min_version=min_version, max_version=max_version):
                candidate = dict(
                    self.base_pin,
                    luauBytecodeVersionMin=min_version,
                    luauBytecodeVersionMax=max_version,
                )
                path = self.write_pin(candidate)
                with self.assertRaisesRegex(ValueError, 'must be <='):
                    runtime.verify_pin(path)
                result = self.run_verify_pin(path)
                self.assertEqual(result.returncode, 1)
                self.assertIn('must be <=', result.stderr)

    def test_rejects_malformed_pin_metadata(self):
        with self.assertRaisesRegex(ValueError, 'JSON object'):
            runtime.verify_pin(self.write_pin([]))
        for field, value in (
            ('url', 'http://example.com/runtime.zip'),
            ('url', 'https://github.com:bad/runtime.zip'),
            ('url', 'https://github.com:/runtime.zip'),
            ('url', 'https://github.com:0/runtime.zip'),
            ('url', 'https://github.com:70000/runtime.zip'),
            ('url', 'https://user@/runtime.zip'),
            ('url', 'https://user:pass@github.com/runtime.zip'),
            ('url', 'https://github.com/has space.zip'),
            ('url', 'https://github.com/runtime%.zip'),
            ('url', 'https://github.com/runtime%2.zip'),
            ('url', 'https://github.com/runtime%ZZ.zip'),
            ('url', 'https://github.com/runtime[1].zip'),
            ('url', 'https://bad_host/runtime.zip'),
            ('url', f'https://{"a" * 64}.example/runtime.zip'),
            ('url', f'https://{".".join(["a" * 63] * 4)}.aa/runtime.zip'),
            ('url', 'https://999.999.999.999/runtime.zip'),
            ('url', 'https://[::1:zzz]/runtime.zip'),
            ('url', 'https://[::1]extra/runtime.zip'),
            ('url', 'https://[::1%25lo]/runtime.zip'),
            ('url', 'https://github.com:+443/runtime.zip'),
            ('checksum', 'not-a-sha'),
            ('sourceCommit', 'short'),
            ('abis', ['arm64-v8a']),
            ('features', ['ok', '']),
        ):
            with self.subTest(field=field, value=value):
                candidate = dict(self.base_pin, **{field: value})
                with self.assertRaises(ValueError):
                    runtime.verify_pin(self.write_pin(candidate))

        raw_valid = json.dumps(self.base_pin)[:-1]
        for raw_non_finite in ('NaN', 'Infinity', '-Infinity', '1e400'):
            with self.subTest(raw_non_finite=raw_non_finite):
                path = self.directory / 'non-finite.json'
                path.write_text(f'{raw_valid}, "extra": {raw_non_finite}}}', encoding='utf-8')
                with self.assertRaises(ValueError):
                    runtime.verify_pin(path)

        duplicate_path = self.directory / 'duplicate.json'
        duplicate_path.write_text(
            f'{{"luauBytecodeVersionMax": false, {raw_valid[1:]}}}',
            encoding='utf-8',
        )
        with self.assertRaisesRegex(ValueError, 'duplicate JSON key'):
            runtime.verify_pin(duplicate_path)

        for valid_url in (
            'https://github.com:443/nuxieai/nuxie-runtime/releases/download/v1.3.0/runtime%20v1.zip',
            'HTTPS://github.com/nuxieai/nuxie-runtime/releases/download/v1.3.0/runtime.zip',
            'https://artifacts.example',
            'https://artifacts.example/',
            'https://artifacts.example/?file=runtime.zip',
            'https://artifacts.example?file=runtime.zip',
            f'https://{"a" * 63}.example/runtime.zip',
            'https://127.0.0.1/runtime.zip',
            'https://[::1]:8443/runtime.zip',
        ):
            with self.subTest(valid_url=valid_url):
                candidate = dict(self.base_pin, url=valid_url)
                runtime.verify_pin(self.write_pin(candidate))


if __name__ == '__main__':
    unittest.main()
