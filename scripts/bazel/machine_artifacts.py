#!/usr/bin/env python3
"""Validate the three-file NuxMachine Android product boundary for Bazel, Gradle, and local staging."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import sys
import urllib.parse
import zipfile

FILES = (
    "include/nux_machine.h",
    "jniLibs/arm64-v8a/libnux_machine_capi.so",
    "jniLibs/x86_64/libnux_machine_capi.so",
)

REQUIRED_ABIS = ["arm64-v8a", "x86_64"]
DEFAULT_TOOLCHAIN_PATH = Path(__file__).resolve().parents[2] / "runtime/android-toolchain.properties"
COMPILER_HEADER = "nux_machine_compile.h"
RELEASE_TAG_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")
REPO_SEGMENT_RE = re.compile(r"^[A-Za-z0-9._-]+$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
COMMIT_RE = re.compile(r"^[0-9a-f]{40}$")
PIN_KEYS = frozenset({"release", "url", "checksum", "abis"})


def pinned_ndk_version(toolchain_path: Path | None = None) -> str:
    path = DEFAULT_TOOLCHAIN_PATH if toolchain_path is None else toolchain_path
    try:
        text = path.read_text(encoding="utf-8")
    except (OSError, UnicodeError) as error:
        raise ValueError(f"Could not read Android toolchain pin {path}: {error}") from error
    for raw_line in text.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, value = line.split("=", 1)
        if key.strip() == "ndkVersion":
            ndk = value.strip()
            if ndk:
                return ndk
    raise ValueError(f"Android toolchain pin {path} must contain a non-empty 'ndkVersion'.")

LOCAL_MACHINE_REQUIRED = (
    "Local NuxMachine isn't staged. Build the Android NuxMachine product library and run "
    "scripts/stage-machine.sh <staged-product-dir>, or unset NUX_MACHINE_USE_LOCAL / set NUX_MACHINE_USE_LOCAL=0."
)


def _reject_non_finite_constant(constant):
    raise ValueError(f"non-standard JSON constant {constant!r}")


def _decode_unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate JSON key {key!r}")
        result[key] = value
    return result


def load_json_object(path: Path, label: str) -> dict:
    try:
        value = json.loads(
            path.read_text(encoding="utf-8"),
            parse_constant=_reject_non_finite_constant,
            object_pairs_hook=_decode_unique_object,
        )
        json.dumps(value, allow_nan=False)
    except (OSError, UnicodeError, json.JSONDecodeError, ValueError) as error:
        raise ValueError(f"Could not read {label}: {error}") from error
    if not isinstance(value, dict):
        raise ValueError(f"{label} must contain a JSON object.")
    return value


def load_budget(budget_path: Path) -> int:
    budget = load_json_object(budget_path, "runtime/machine-size-budget.json")
    maximum = budget.get("maximumBytes")
    if not isinstance(maximum, int) or isinstance(maximum, bool) or maximum <= 0:
        raise ValueError("runtime/machine-size-budget.json must contain a positive integer 'maximumBytes'.")
    return maximum


def _parse_and_validate_pin(pin_path: Path) -> tuple[dict, bool]:
    pin = load_json_object(pin_path, "runtime/machine-artifact.json")
    if set(pin) != PIN_KEYS:
        raise ValueError("runtime/machine-artifact.json must contain only release, url, checksum, and abis.")
    for field in ("release", "url", "checksum"):
        if not isinstance(pin[field], str):
            raise ValueError(f"runtime/machine-artifact.json '{field}' must be a string.")
    abis = pin["abis"]
    if not isinstance(abis, list) or not all(isinstance(item, str) for item in abis):
        raise ValueError("runtime/machine-artifact.json 'abis' must be a list of strings.")

    populated = any((pin["release"], pin["url"], pin["checksum"], abis))
    if not populated:
        return pin, False

    if not (pin["release"] and pin["url"] and pin["checksum"] and abis):
        raise ValueError(
            "runtime/machine-artifact.json must either leave release, url, checksum, and abis empty or populate all four."
        )

    release = pin["release"]
    if RELEASE_TAG_RE.fullmatch(release) is None or ".." in release:
        raise ValueError(f"runtime/machine-artifact.json release tag is invalid: {release!r}")

    url = pin["url"]
    if any(ord(character) <= 0x20 or ord(character) >= 0x7F for character in url):
        raise ValueError("runtime/machine-artifact.json url contains invalid characters.")
    url_pattern = rf"^https://github\.com/nuxieai/[^/]+/releases/download/{re.escape(release)}/NuxMachineAndroid\.zip$"
    if re.fullmatch(url_pattern, url) is None:
        raise ValueError(
            "runtime/machine-artifact.json url must match "
            f"https://github.com/nuxieai/<repo>/releases/download/{release}/NuxMachineAndroid.zip."
        )
    parsed = urllib.parse.urlsplit(url)
    path_parts = parsed.path.split("/")
    repo = path_parts[2] if len(path_parts) > 2 else ""
    if (
        parsed.scheme != "https"
        or parsed.netloc != "github.com"
        or parsed.username is not None
        or parsed.password is not None
        or parsed.query
        or parsed.fragment
        or repo in (".", "..")
        or REPO_SEGMENT_RE.fullmatch(repo) is None
    ):
        raise ValueError("runtime/machine-artifact.json url must be an immutable nuxieai GitHub release asset.")

    if SHA256_RE.fullmatch(pin["checksum"]) is None:
        raise ValueError("runtime/machine-artifact.json checksum must be a lowercase SHA-256 digest.")

    if abis != REQUIRED_ABIS:
        raise ValueError("runtime/machine-artifact.json abis must be exactly ['arm64-v8a', 'x86_64'].")

    return pin, True


def validate_pin(pin_path: Path) -> bool:
    """Validate runtime/machine-artifact.json; return True when pinned, False when empty."""
    _, is_pinned = _parse_and_validate_pin(pin_path)
    return is_pinned


def verify_pin(pin_path: Path, *, require_pinned: bool = False) -> dict:
    pin, is_pinned = _parse_and_validate_pin(pin_path)
    if require_pinned and not is_pinned:
        raise ValueError("runtime/machine-artifact.json is not pinned.")
    return pin


def digest(path: Path) -> str:
    hasher = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            hasher.update(chunk)
    return hasher.hexdigest()


def inspect_tree(tree: Path, maximum: int, *, allow_checksum_manifest: bool = True) -> dict[str, str]:
    if tree.is_symlink() or not tree.is_dir():
        raise ValueError("Machine artifact tree is missing or invalid.")
    actual: set[str] = set()
    for path in tree.rglob("*"):
        if path.is_symlink():
            raise ValueError(f"Machine artifact tree must not contain symlinks: {path.relative_to(tree).as_posix()}")
        if path.is_file():
            relative = path.relative_to(tree).as_posix()
            if path.name == COMPILER_HEADER:
                raise ValueError(
                    f"Machine artifact tree contains compiler header {COMPILER_HEADER}; only product archives are permitted."
                )
            actual.add(relative)
    comparable = actual - {".artifact-checksum"} if allow_checksum_manifest else actual
    if comparable != set(FILES):
        raise ValueError(
            "Machine tree must contain exactly include/nux_machine.h and the two pinned ABI libnux_machine_capi.so libraries."
        )
    total_size = 0
    for name in FILES:
        size = (tree / name).stat().st_size
        if size <= 0:
            raise ValueError(f"Machine artifact file is empty: {name}")
        total_size += size
    if total_size > maximum:
        raise ValueError(
            f"Machine artifact tree size {total_size} bytes exceeds runtime/machine-size-budget.json ({maximum} bytes)."
        )
    return {name: digest(tree / name) for name in FILES}


def verify_local(tree: Path, provenance_path: Path, maximum: int, *, toolchain_path: Path | None = None) -> dict:
    expected_ndk = pinned_ndk_version(toolchain_path)
    try:
        if provenance_path.is_symlink() or not provenance_path.is_file():
            raise ValueError("Local machine provenance is missing")
        provenance = load_json_object(provenance_path, "runtime/local-machine-artifact.json")
        if provenance.get("mode") != "local":
            raise ValueError("Local machine provenance mode must be 'local'")
        if provenance.get("androidNdk") != expected_ndk:
            raise ValueError("Local machine provenance NDK version mismatch")
        source_commit = provenance.get("sourceCommit", "")
        if not isinstance(source_commit, str) or COMMIT_RE.fullmatch(source_commit) is None:
            raise ValueError("Local machine provenance sourceCommit must be a 40-char lowercase git revision")
        if "purpose" in provenance and provenance["purpose"] != "product":
            raise ValueError("Local machine provenance purpose must be 'product'")
        if provenance.get("files") != inspect_tree(tree, maximum, allow_checksum_manifest=False):
            raise ValueError("Staged machine files differ from local provenance")
        return provenance
    except (OSError, ValueError, TypeError, AttributeError) as error:
        raise ValueError(LOCAL_MACHINE_REQUIRED) from error


def select_machine(
    tree: Path,
    provenance_path: Path,
    pin_path: Path,
    maximum: int,
    *,
    toolchain_path: Path | None = None,
) -> str:
    mode = os.environ.get("NUX_MACHINE_USE_LOCAL")
    if mode == "1":
        verify_local(tree, provenance_path, maximum, toolchain_path=toolchain_path)
        return "local"
    if mode in (None, "", "0"):
        return "published" if validate_pin(pin_path) else "none"
    raise ValueError("NUX_MACHINE_USE_LOCAL must be unset, 1 or 0")


def _validate_archive_member_path(filename: str) -> PurePosixPath:
    if not filename or "\\" in filename or any(ord(ch) < 0x20 for ch in filename):
        raise ValueError(f"Machine archive contains an invalid path: {filename!r}")
    path = PurePosixPath(filename)
    if path.is_absolute() or any(part in ("", ".", "..") for part in path.parts):
        raise ValueError(f"Machine archive contains an unsafe path: {filename!r}")
    if path.name == COMPILER_HEADER:
        raise ValueError(
            f"Machine archive contains compiler header {COMPILER_HEADER}; only product archives are permitted."
        )
    return path


def extract(archive_path: Path, output: Path, maximum: int) -> None:
    if output.exists() and output.is_symlink():
        raise ValueError("Machine extraction target must not be a symlink.")
    try:
        with zipfile.ZipFile(archive_path) as archive:
            entries = []
            for entry in archive.infolist():
                _validate_archive_member_path(entry.filename)
                mode = entry.external_attr >> 16
                if stat.S_ISLNK(mode):
                    raise ValueError(f"Machine archive must not contain symlinks: {entry.filename}")
                if entry.is_dir():
                    continue
                entries.append(entry)

            names = {entry.filename for entry in entries}
            if len(entries) != len(FILES) or names != set(FILES):
                raise ValueError(
                    "Machine archive must contain exactly include/nux_machine.h and the two pinned ABI libnux_machine_capi.so libraries."
                )
            if any(entry.file_size <= 0 for entry in entries):
                raise ValueError("Machine archive contains an empty file.")
            if sum(entry.file_size for entry in entries) > maximum:
                raise ValueError("Machine archive exceeds its uncompressed size budget.")

            payloads: dict[str, bytes] = {}
            total_bytes = 0
            for entry in entries:
                chunks = []
                entry_bytes = 0
                with archive.open(entry, "r") as stream:
                    while True:
                        chunk = stream.read(1024 * 1024)
                        if not chunk:
                            break
                        entry_bytes += len(chunk)
                        total_bytes += len(chunk)
                        if total_bytes > maximum:
                            raise ValueError("Machine archive exceeds its uncompressed size budget.")
                        chunks.append(chunk)
                if entry_bytes <= 0:
                    raise ValueError(f"Machine archive entry is empty: {entry.filename}")
                payloads[entry.filename] = b"".join(chunks)
    except zipfile.BadZipFile as error:
        raise ValueError(f"Invalid machine ZIP archive {archive_path}: {error}") from error

    output.mkdir(parents=True, exist_ok=True)
    output_root = output.resolve()
    for name in FILES:
        destination = output / name
        destination.parent.mkdir(parents=True, exist_ok=True)
        resolved = destination.resolve()
        if not resolved.is_relative_to(output_root):
            raise ValueError(f"Machine archive entry escapes extraction directory: {name}")
        destination.write_bytes(payloads[name])


def stamp(
    tree: Path,
    metadata_path: Path,
    ndk: str,
    maximum: int,
    output: Path,
    *,
    toolchain_path: Path | None = None,
) -> dict:
    expected_ndk = pinned_ndk_version(toolchain_path)
    if ndk != expected_ndk:
        raise ValueError(f"Expected pinned Android NDK {expected_ndk}, got {ndk!r}.")
    metadata = load_json_object(metadata_path, str(metadata_path))
    if metadata.get("purpose") != "product":
        raise ValueError(
            f"Staged NuxMachine metadata purpose must be 'product', found {metadata.get('purpose')!r}."
        )
    source_commit = metadata.get("nuxieDevRevision")
    if not isinstance(source_commit, str) or COMMIT_RE.fullmatch(source_commit) is None:
        raise ValueError("Staged NuxMachine metadata nuxieDevRevision must be a 40-char lowercase git revision.")
    metadata_ndk = metadata.get("androidNdkVersion", metadata.get("ndkVersion"))
    if metadata_ndk != ndk:
        raise ValueError(
            f"Staged NuxMachine metadata NDK version mismatch: expected {ndk}, found {metadata_ndk!r}."
        )
    files = inspect_tree(tree, maximum, allow_checksum_manifest=False)

    if "headers" not in metadata:
        raise ValueError("Staged NuxMachine metadata is missing required 'headers' inventory.")
    headers = metadata["headers"]
    if not isinstance(headers, list) or not all(isinstance(item, dict) for item in headers):
        raise ValueError("Staged NuxMachine metadata headers must be a list of objects.")
    header_map = {}
    for item in headers:
        path = item.get("path")
        checksum = item.get("sha256")
        if not isinstance(path, str) or not isinstance(checksum, str):
            raise ValueError("Staged NuxMachine metadata header entry is malformed.")
        if PurePosixPath(path).name == COMPILER_HEADER:
            raise ValueError(f"Staged NuxMachine metadata declares compiler header {COMPILER_HEADER}.")
        header_map[path] = checksum
    if header_map != {"include/nux_machine.h": files["include/nux_machine.h"]}:
        raise ValueError("Staged NuxMachine header digest does not match NuxMachineAndroid.metadata.json.")

    if "abis" not in metadata:
        raise ValueError("Staged NuxMachine metadata is missing required 'abis' inventory.")
    abis = metadata["abis"]
    if not isinstance(abis, list) or not all(isinstance(item, dict) for item in abis):
        raise ValueError("Staged NuxMachine metadata abis must be a list of objects.")
    abi_map = {}
    for item in abis:
        abi = item.get("abi")
        library = item.get("library")
        checksum = item.get("sha256")
        if not isinstance(abi, str) or not isinstance(library, str) or not isinstance(checksum, str):
            raise ValueError("Staged NuxMachine metadata ABI entry is malformed.")
        abi_map[abi] = (library, checksum)
    expected_abi_map = {
        abi: (f"jniLibs/{abi}/libnux_machine_capi.so", files[f"jniLibs/{abi}/libnux_machine_capi.so"])
        for abi in REQUIRED_ABIS
    }
    if abi_map != expected_abi_map:
        raise ValueError("Staged NuxMachine ABI digests do not match NuxMachineAndroid.metadata.json.")

    value = {
        "mode": "local",
        "purpose": "product",
        "sourceCommit": source_commit,
        "androidNdk": ndk,
        "metadataSha256": digest(metadata_path),
        "files": files,
    }
    output.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    return value


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)

    pin = commands.add_parser("verify-pin")
    pin.add_argument("--pin", type=Path, required=True)
    pin.add_argument("--require-pinned", action="store_true")
    pin.add_argument("--print-json", action="store_true")

    download = commands.add_parser("extract")
    download.add_argument("--archive", type=Path, required=True)
    download.add_argument("--output", type=Path, required=True)
    download.add_argument("--budget", type=Path, required=True)

    local = commands.add_parser("verify-local")
    local.add_argument("--tree", type=Path, required=True)
    local.add_argument("--provenance", type=Path, required=True)
    local.add_argument("--budget", type=Path, required=True)
    local.add_argument("--toolchain", type=Path, default=None)

    selection = commands.add_parser("select")
    selection.add_argument("--tree", type=Path, required=True)
    selection.add_argument("--provenance", type=Path, required=True)
    selection.add_argument("--pin", type=Path, required=True)
    selection.add_argument("--budget", type=Path, required=True)
    selection.add_argument("--toolchain", type=Path, default=None)

    stage = commands.add_parser("stamp")
    stage.add_argument("--tree", type=Path, required=True)
    stage.add_argument("--metadata", type=Path, required=True)
    stage.add_argument("--ndk", required=True)
    stage.add_argument("--budget", type=Path, required=True)
    stage.add_argument("--output", type=Path, required=True)
    stage.add_argument("--toolchain", type=Path, default=None)

    args = parser.parse_args()
    if args.command == "verify-pin":
        validated = verify_pin(args.pin, require_pinned=args.require_pinned)
        if args.print_json:
            print(json.dumps(validated, sort_keys=True, allow_nan=False))
        return

    maximum = load_budget(args.budget)
    if args.command == "extract":
        extract(args.archive, args.output, maximum)
    elif args.command == "verify-local":
        verify_local(args.tree, args.provenance, maximum, toolchain_path=args.toolchain)
    elif args.command == "select":
        print(select_machine(args.tree, args.provenance, args.pin, maximum, toolchain_path=args.toolchain))
    else:
        stamp(args.tree, args.metadata, args.ndk, maximum, args.output, toolchain_path=args.toolchain)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
