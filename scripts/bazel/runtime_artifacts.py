#!/usr/bin/env python3
"""Validate the existing five-file runtime boundary for Bazel imports and staging."""

import argparse
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import re
import sys
import urllib.parse
import zipfile

FILES = (
    "include/nux_capi.generated.h",
    "jniLibs/arm64-v8a/libc++_shared.so",
    "jniLibs/arm64-v8a/libnux_capi.so",
    "jniLibs/x86_64/libc++_shared.so",
    "jniLibs/x86_64/libnux_capi.so",
)

LOCAL_RUNTIME_REQUIRED = (
    "Local runtime isn't staged. Build the Android runtime from nuxie-runtime and run "
    "scripts/stage-runtime.sh <runtime checkout>, or set NUXIE_RUNTIME_USE_LOCAL=0 for the pinned release."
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


def load_pin_json(pin_path):
    try:
        pin = json.loads(
            pin_path.read_text(encoding="utf-8"),
            parse_constant=_reject_non_finite_constant,
            object_pairs_hook=_decode_unique_object,
        )
        json.dumps(pin, allow_nan=False)
    except (OSError, UnicodeError, json.JSONDecodeError, ValueError) as error:
        raise ValueError(f"Could not read {pin_path}: {error}") from error
    if not isinstance(pin, dict):
        raise ValueError("runtime/artifact.json must contain a JSON object.")
    return pin


def validate_luau_bytecode_bounds(pin):
    if not isinstance(pin, dict):
        raise ValueError("runtime/artifact.json must contain a JSON object.")
    bounds = {}
    for field in ("luauBytecodeVersionMin", "luauBytecodeVersionMax"):
        if field not in pin:
            raise ValueError(f"runtime/artifact.json is missing {field}")
        value = pin[field]
        if not isinstance(value, int) or isinstance(value, bool) or not (1 <= value <= 255):
            raise ValueError(f"runtime/artifact.json {field} must be an integer in 1..255")
        bounds[field] = value
    min_version = bounds["luauBytecodeVersionMin"]
    max_version = bounds["luauBytecodeVersionMax"]
    if min_version > max_version:
        raise ValueError(
            f"runtime/artifact.json luauBytecodeVersionMin ({min_version}) "
            f"must be <= luauBytecodeVersionMax ({max_version})"
        )
    return min_version, max_version


URI_PATH_RE = re.compile(r"/[A-Za-z0-9._~%!$&'()*+,;=:@/-]*")
URI_QUERY_OR_FRAGMENT_RE = re.compile(r"[A-Za-z0-9._~%!$&'()*+,;=:@/?-]*")
DNS_LABEL_RE = re.compile(r"[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")
IPV6_NETLOC_RE = re.compile(r"\[([^\[\]%]+)\](?::([0-9]+))?")
HOST_NETLOC_RE = re.compile(r"([^:]+)(?::([0-9]+))?")
HTTPS_PREFIX_RE = re.compile(r"https://", re.IGNORECASE)
INVALID_PERCENT_ESCAPE_RE = re.compile(r"%(?![0-9A-Fa-f]{2})")


URL_ERROR = "runtime/artifact.json url must be a valid absolute URL (https required)."


def validate_https_url(url):
    if (
        HTTPS_PREFIX_RE.match(url) is None
        or any(ord(character) <= 0x20 or ord(character) >= 0x7F for character in url)
        or INVALID_PERCENT_ESCAPE_RE.search(url) is not None
    ):
        raise ValueError(URL_ERROR)
    try:
        parsed = urllib.parse.urlsplit(url)
        port = parsed.port
    except ValueError as error:
        raise ValueError(URL_ERROR) from error
    if (
        parsed.scheme != "https"
        or not parsed.netloc
        or parsed.username is not None
        or parsed.password is not None
        or (port is not None and not (1 <= port <= 65535))
        or (parsed.path and URI_PATH_RE.fullmatch(parsed.path) is None)
        or URI_QUERY_OR_FRAGMENT_RE.fullmatch(parsed.query) is None
        or URI_QUERY_OR_FRAGMENT_RE.fullmatch(parsed.fragment) is None
    ):
        raise ValueError(URL_ERROR)
    if "[" in parsed.netloc or "]" in parsed.netloc:
        match = IPV6_NETLOC_RE.fullmatch(parsed.netloc)
        if match is None:
            raise ValueError(URL_ERROR)
        ipv6_host, ipv6_port = match.groups()
        try:
            ipaddress.IPv6Address(ipv6_host)
        except ValueError as error:
            raise ValueError(URL_ERROR) from error
        if ipv6_port is not None and not (1 <= int(ipv6_port) <= 65535):
            raise ValueError(URL_ERROR)
    else:
        match = HOST_NETLOC_RE.fullmatch(parsed.netloc)
        if match is None:
            raise ValueError(URL_ERROR)
        hostname, host_port = match.groups()
        if host_port is not None and not (1 <= int(host_port) <= 65535):
            raise ValueError(URL_ERROR)
        has_trailing_dot = hostname.endswith(".")
        host = hostname[:-1] if has_trailing_dot else hostname
        labels = host.split(".")
        if (
            not host
            or len(host) > 253
            or not all(DNS_LABEL_RE.fullmatch(label) for label in labels)
        ):
            raise ValueError(URL_ERROR)
        if labels[-1].isdigit():
            if has_trailing_dot:
                raise ValueError(URL_ERROR)
            try:
                ipaddress.IPv4Address(host)
            except ValueError as error:
                raise ValueError(URL_ERROR) from error


def verify_pin(pin_path):
    pin = load_pin_json(pin_path)
    for field in ("release", "url", "checksum", "sourceRepo", "sourceBranch", "sourceCommit"):
        value = pin.get(field)
        if not isinstance(value, str) or not value.strip():
            raise ValueError(f"runtime/artifact.json must contain a non-empty '{field}' string.")
    validate_https_url(pin["url"])
    if not re.fullmatch(r"[0-9a-f]{64}", pin["checksum"]):
        raise ValueError("runtime/artifact.json checksum must be a lowercase SHA-256 digest.")
    if not re.fullmatch(r"[0-9a-f]{40}", pin["sourceCommit"]):
        raise ValueError("runtime/artifact.json sourceCommit must be a 40-char lowercase git revision.")
    features = pin.get("features")
    if not isinstance(features, list) or not all(isinstance(item, str) and item.strip() for item in features):
        raise ValueError("runtime/artifact.json features must be a list of non-empty strings.")
    if pin.get("abis") != ["arm64-v8a", "x86_64"]:
        raise ValueError("The SDK requires exactly arm64-v8a and x86_64 runtime artifacts")
    validate_luau_bytecode_bounds(pin)
    return pin


def verify_local(tree, provenance_path, maximum):
    try:
        provenance = json.loads(provenance_path.read_text())
        if provenance.get("files") != inspect_tree(tree, maximum):
            raise ValueError("Staged runtime files changed")
        if provenance.get("mode") != "local" or provenance.get("androidNdk") != "29.0.14206865" or not re.fullmatch(r"[0-9a-f]{40}", provenance.get("sourceCommit", "")):
            raise ValueError("Staged runtime source or NDK identity is missing")
    except (OSError, ValueError, TypeError, AttributeError) as error:
        raise ValueError(LOCAL_RUNTIME_REQUIRED) from error


def select_runtime(tree, provenance_path, maximum):
    mode = os.environ.get("NUXIE_RUNTIME_USE_LOCAL")
    if mode == "0":
        return "published"
    if mode not in (None, "1"):
        raise ValueError("NUXIE_RUNTIME_USE_LOCAL must be unset, 1 or 0")
    verify_local(tree, provenance_path, maximum)
    return "local"


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def inspect_tree(tree, maximum):
    actual = {path.relative_to(tree).as_posix() for path in tree.rglob("*") if path.is_file()}
    if actual - {".artifact-checksum"} != set(FILES):
        raise ValueError("Runtime tree must contain exactly its generated header and four pinned ABI libraries")
    size = sum((tree / name).stat().st_size for name in FILES)
    if size > maximum or any((tree / name).stat().st_size == 0 for name in FILES):
        raise ValueError("Runtime artifact tree is empty or exceeds runtime/size-budget.json")
    return {name: digest(tree / name) for name in FILES}


def extract(archive_path, output, maximum):
    with zipfile.ZipFile(archive_path) as archive:
        entries = [entry for entry in archive.infolist() if not entry.is_dir()]
        if len(entries) != len(FILES) or {entry.filename for entry in entries} != set(FILES):
            raise ValueError("Runtime archive must contain exactly the five documented files")
        if sum(entry.file_size for entry in entries) > maximum:
            raise ValueError("Runtime archive exceeds its uncompressed size budget")
        for entry in entries:
            path = output / entry.filename
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(archive.read(entry))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    download = commands.add_parser("extract")
    download.add_argument("--archive", type=Path, required=True)
    download.add_argument("--output", type=Path, required=True)
    local = commands.add_parser("verify-local")
    local.add_argument("--tree", type=Path, required=True)
    local.add_argument("--provenance", type=Path, required=True)
    selection = commands.add_parser("select")
    selection.add_argument("--tree", type=Path, required=True)
    selection.add_argument("--provenance", type=Path, required=True)
    stage = commands.add_parser("stamp")
    stage.add_argument("--tree", type=Path, required=True)
    stage.add_argument("--build-inputs", type=Path, required=True)
    stage.add_argument("--source-revision", required=True)
    stage.add_argument("--ndk", required=True)
    stage.add_argument("--output", type=Path, required=True)
    pin = commands.add_parser("verify-pin")
    pin.add_argument("--pin", type=Path, required=True)
    pin.add_argument("--print-json", action="store_true")
    for command in (download, local, selection, stage):
        command.add_argument("--budget", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "verify-pin":
        validated = verify_pin(args.pin)
        if args.print_json:
            print(json.dumps(validated, sort_keys=True, allow_nan=False))
        return
    maximum = json.loads(args.budget.read_text())["maximumBytes"]
    if args.command == "extract":
        extract(args.archive, args.output, maximum)
    elif args.command == "verify-local":
        verify_local(args.tree, args.provenance, maximum)
    elif args.command == "select":
        print(select_runtime(args.tree, args.provenance, maximum))
    else:
        captured = json.loads(args.build_inputs.read_text())
        if captured["sourceRevision"] != args.source_revision or captured["configuration"]["androidNdk"] != args.ndk:
            raise ValueError("Staged runtime build inputs differ from its source checkout or NDK")
        value = {"mode": "local", "sourceCommit": args.source_revision, "androidNdk": args.ndk,
                 "buildInputsSha256": digest(args.build_inputs), "files": inspect_tree(args.tree, maximum)}
        args.output.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as error:
        print(error, file=sys.stderr)
        sys.exit(1)
