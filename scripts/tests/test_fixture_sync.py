from __future__ import annotations

import json
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


REPO_ROOT = Path(__file__).resolve().parents[2]
SYNC_SCRIPT = REPO_ROOT / "scripts/sync-fixtures.sh"
VERIFY_SCRIPT = REPO_ROOT / "scripts/verify-fixtures.sh"


class FixtureSyncContractTests(unittest.TestCase):
    def test_sync_fixtures_excludes_legacy_riv_files_and_passes_verify(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            ios_repo = root / "nuxie-ios"
            (ios_repo / "fixtures/runtime/demo").mkdir(parents=True)
            (ios_repo / "fixtures/runtime/only-riv").mkdir(parents=True)
            (ios_repo / "fixtures/runtime/demo/spec.json").write_text('{"ok": true}\n', encoding="utf-8")
            (ios_repo / "fixtures/runtime/demo/screen.riv").write_bytes(b"RIVE\x07\x00")
            (ios_repo / "fixtures/runtime/demo/screen.riv.base64").write_text("UklWRQcA\n", encoding="utf-8")
            (ios_repo / "fixtures/runtime/only-riv/legacy.riv").write_bytes(b"RIVE\x07\x00")

            subprocess.run(["git", "init", "-q"], cwd=ios_repo, check=True)
            subprocess.run(["git", "config", "user.email", "test@nuxie.ai"], cwd=ios_repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=ios_repo, check=True)
            subprocess.run(["git", "add", "."], cwd=ios_repo, check=True)
            subprocess.run(["git", "commit", "-q", "-m", "fixtures"], cwd=ios_repo, check=True)

            android_repo = root / "nuxie-android"
            (android_repo / "scripts").mkdir(parents=True)
            shutil.copy2(SYNC_SCRIPT, android_repo / "scripts/sync-fixtures.sh")
            shutil.copy2(VERIFY_SCRIPT, android_repo / "scripts/verify-fixtures.sh")
            # Seed a pre-existing legacy .riv file to ensure sync removes it too.
            (android_repo / "fixtures/runtime/stale").mkdir(parents=True)
            (android_repo / "fixtures/runtime/stale/old.riv").write_bytes(b"RIVE")

            sync = subprocess.run(
                ["bash", str(android_repo / "scripts/sync-fixtures.sh"), str(ios_repo)],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(sync.returncode, 0, sync.stderr)

            verify = subprocess.run(
                ["bash", str(android_repo / "scripts/verify-fixtures.sh")],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertEqual(verify.returncode, 0, verify.stderr)

            manifest = json.loads((android_repo / "fixtures/MANIFEST.json").read_text(encoding="utf-8"))
            self.assertEqual(list(manifest["files"].keys()), ["runtime/demo/spec.json"])
            self.assertFalse((android_repo / "fixtures/runtime/demo/screen.riv").exists())
            self.assertFalse((android_repo / "fixtures/runtime/demo/screen.riv.base64").exists())
            self.assertFalse((android_repo / "fixtures/runtime/only-riv").exists())
            self.assertFalse((android_repo / "fixtures/runtime/stale").exists())

    def test_verify_fixtures_rejects_riv_entries_in_manifest(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            android_repo = Path(tmp) / "nuxie-android"
            (android_repo / "scripts").mkdir(parents=True)
            (android_repo / "fixtures/runtime").mkdir(parents=True)
            shutil.copy2(VERIFY_SCRIPT, android_repo / "scripts/verify-fixtures.sh")
            riv_file = android_repo / "fixtures/runtime/screen.riv"
            riv_file.write_bytes(b"RIVE")
            (android_repo / "fixtures/MANIFEST.json").write_text(
                json.dumps(
                    {
                        "sourceRepo": "nuxieai/nuxie-ios",
                        "sourceCommit": "0" * 40,
                        "files": {
                            "runtime/screen.riv": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
                        },
                    }
                ),
                encoding="utf-8",
            )
            verify = subprocess.run(
                ["bash", str(android_repo / "scripts/verify-fixtures.sh")],
                capture_output=True,
                text=True,
                check=False,
            )
            self.assertNotEqual(verify.returncode, 0)
            self.assertIn("Legacy .riv fixture is forbidden in manifest", verify.stderr)


if __name__ == "__main__":
    unittest.main()
