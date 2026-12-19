#!/usr/bin/env bash
# Stage the prebuilt Nux engine (nux_capi) from a built nux
# checkout into runtime/prebuilt/ for the default local development builds.
# NUX_RUNTIME_USE_LOCAL=0 selects the pinned release in runtime/artifact.json.
set -euo pipefail
SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd -- "${SCRIPT_DIR}/.." && pwd -P)"
if [[ $# -lt 1 || $# -gt 2 ]]; then
  echo "Usage: $(basename -- "$0") <path-to-nux-checkout> [runtime-build-dir]" >&2
  exit 64
fi
DEST="${REPO_ROOT}/runtime/prebuilt"
RUNTIME_DIR="${REPO_ROOT}/runtime"
TOOLCHAIN_FILE="${RUNTIME_DIR}/android-toolchain.properties"
if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
  echo "Android toolchain pin is missing: ${TOOLCHAIN_FILE}" >&2
  exit 65
fi
# The committed file contains shell-safe key=value pairs so Gradle and this
# staging boundary consume one exact toolchain pin.
# shellcheck disable=SC1090
source "${TOOLCHAIN_FILE}"
if [[ -z "${ndkVersion:-}" ]]; then
  echo "Android toolchain pin has no ndkVersion." >&2
  exit 65
fi
PINNED_NDK_VERSION="${ndkVersion}"

# Recover the previous complete tree before any input validation can exit.
# A live tree wins when publication completed before the process died.
shopt -s nullglob
BACKUPS=("${RUNTIME_DIR}"/.prebuilt-*.backup)
if (( ${#BACKUPS[@]} > 0 )); then
  if [[ -e "${DEST}" ]]; then
    for backup in "${BACKUPS[@]}"; do rm -rf -- "${backup}"; done
  else
    RECOVERY="${BACKUPS[${#BACKUPS[@]} - 1]}"
    mv -- "${RECOVERY}" "${DEST}"
    for backup in "${BACKUPS[@]}"; do
      if [[ "${backup}" != "${RECOVERY}" ]]; then rm -rf -- "${backup}"; fi
    done
    echo "Recovered runtime/prebuilt/ from an interrupted installation."
  fi
fi
for stale in "${RUNTIME_DIR}"/.prebuilt-*.tmp; do rm -rf -- "${stale}"; done

SRC="$(cd -- "$1" && pwd -P)"

# Consume the runtime builder's verified publication tree rather than
# reconstructing one from arbitrary Cargo and locally installed NDK outputs.
# Its captured build inputs make the NDK source of libc++_shared.so explicit.
RUNTIME_BUILD="${2:-${SRC}/target/nux-capi-android}"
RUNTIME_PREBUILT="${RUNTIME_BUILD}/build/prebuilt"
RUNTIME_BUILD_INPUTS="${RUNTIME_BUILD}/NuxAndroid-BUILD_INPUTS.json"
if [[ ! -f "${RUNTIME_BUILD_INPUTS}" ]]; then
  echo "Runtime build provenance is missing: ${RUNTIME_BUILD_INPUTS}" >&2
  exit 66
fi
BUILD_NDK_VERSION="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["configuration"]["androidNdk"])' "${RUNTIME_BUILD_INPUTS}")"
BUILD_SOURCE_REVISION="$(python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))["sourceRevision"])' "${RUNTIME_BUILD_INPUTS}")"
SOURCE_REVISION="$(git -C "${SRC}" rev-parse HEAD)"
if [[ "${BUILD_NDK_VERSION}" != "${PINNED_NDK_VERSION}" ]]; then
  echo "Runtime provenance mismatch: expected NDK ${PINNED_NDK_VERSION}, found ${BUILD_NDK_VERSION:-unknown}." >&2
  exit 65
fi
if [[ "${BUILD_SOURCE_REVISION}" != "${SOURCE_REVISION}" ]]; then
  echo "Runtime provenance mismatch: the staged build was not produced from the checkout's current HEAD." >&2
  exit 65
fi

SOURCE_ARTIFACTS=(
  "${RUNTIME_PREBUILT}/THIRD_PARTY_NOTICES.md"
  "${RUNTIME_PREBUILT}/include/nux_capi.generated.h"
  "${RUNTIME_PREBUILT}/include/nux_machine.h"
  "${RUNTIME_PREBUILT}/jniLibs/arm64-v8a/libnux_capi.so"
  "${RUNTIME_PREBUILT}/jniLibs/x86_64/libnux_capi.so"
)
for artifact in "${SOURCE_ARTIFACTS[@]}"; do
  if [[ ! -f "${artifact}" ]]; then
    echo "Runtime staging input is missing: ${artifact}" >&2
    exit 66
  fi
done

TOKEN="$(date +%s)-$$-${RANDOM}"
STAGED="${RUNTIME_DIR}/.prebuilt-${TOKEN}.tmp"
BACKUP="${RUNTIME_DIR}/.prebuilt-${TOKEN}.backup"
LOCAL_PROVENANCE="${RUNTIME_DIR}/.local-artifact-${TOKEN}.tmp"
mkdir -p "${STAGED}/jniLibs/arm64-v8a" "${STAGED}/jniLibs/x86_64" "${STAGED}/include"

recover_on_exit() {
  status=$?
  rm -rf -- "${STAGED}"
  rm -f -- "${LOCAL_PROVENANCE}"
  if [[ -d "${BACKUP}" && ! -e "${DEST}" ]]; then
    mv -- "${BACKUP}" "${DEST}" || true
  fi
  return "${status}"
}
trap recover_on_exit EXIT

cp "${SOURCE_ARTIFACTS[0]}" "${STAGED}/THIRD_PARTY_NOTICES.md"
cp "${SOURCE_ARTIFACTS[1]}" "${STAGED}/include/nux_capi.generated.h"
cp "${SOURCE_ARTIFACTS[2]}" "${STAGED}/include/nux_machine.h"
cp "${SOURCE_ARTIFACTS[3]}" "${STAGED}/jniLibs/arm64-v8a/libnux_capi.so"
cp "${SOURCE_ARTIFACTS[4]}" "${STAGED}/jniLibs/x86_64/libnux_capi.so"

REQUIRED_ARTIFACTS=(
  "THIRD_PARTY_NOTICES.md"
  "include/nux_capi.generated.h"
  "include/nux_machine.h"
  "jniLibs/arm64-v8a/libnux_capi.so"
  "jniLibs/x86_64/libnux_capi.so"
)
for relative_path in "${REQUIRED_ARTIFACTS[@]}"; do
  if [[ ! -f "${STAGED}/${relative_path}" ]]; then
    echo "Staged runtime artifact set is missing ${relative_path}." >&2
    exit 67
  fi
done
ACTUAL_FILE_COUNT="$(find "${STAGED}" -type f | wc -l | tr -d '[:space:]')"
if [[ "${ACTUAL_FILE_COUNT}" != "${#REQUIRED_ARTIFACTS[@]}" ]]; then
  echo "Staged runtime artifact set contains unexpected files." >&2
  exit 67
fi

# Validate staged binaries against the 16 KiB ELF + ABI contract and, when
# present, producer NuxAndroid.json digests before replacing the live tree.
python3 "${SCRIPT_DIR}/verify-android-release.py" elf \
  "${STAGED}/jniLibs/arm64-v8a/libnux_capi.so" \
  "${STAGED}/jniLibs/x86_64/libnux_capi.so"
RUNTIME_MANIFEST="${RUNTIME_BUILD}/NuxAndroid.json"
if [[ ! -f "${RUNTIME_MANIFEST}" ]]; then
  echo "Producer runtime manifest is missing: ${RUNTIME_MANIFEST}" >&2
  exit 66
fi
python3 - "${RUNTIME_MANIFEST}" "${STAGED}" "${SOURCE_REVISION}" "${RUNTIME_BUILD_INPUTS}" <<'PY'
import hashlib, json, pathlib, sys
manifest = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))
staged = pathlib.Path(sys.argv[2])
expected_rev = sys.argv[3]
build_inputs_sha = hashlib.sha256(pathlib.Path(sys.argv[4]).read_bytes()).hexdigest()
if manifest.get("buildSourceRevision") != expected_rev:
    raise SystemExit(
        f"Producer NuxAndroid.json buildSourceRevision ({manifest.get('buildSourceRevision')}) "
        f"differs from checkout HEAD ({expected_rev})."
    )
if manifest.get("buildInputsHash") != build_inputs_sha:
    raise SystemExit(
        f"Producer NuxAndroid.json buildInputsHash ({manifest.get('buildInputsHash')}) "
        f"differs from NuxAndroid-BUILD_INPUTS.json ({build_inputs_sha})."
    )
entries = manifest.get("artifact", {}).get("files", [])
required_paths = {
    "THIRD_PARTY_NOTICES.md",
    "include/nux_capi.generated.h",
    "include/nux_machine.h",
    "jniLibs/arm64-v8a/libnux_capi.so",
    "jniLibs/x86_64/libnux_capi.so",
}
if not isinstance(entries, list) or len(entries) != len(required_paths):
    raise SystemExit("Producer NuxAndroid.json must list exactly the five unified runtime files.")
expected = {}
for entry in entries:
    path = entry.get("path")
    sha = entry.get("sha256")
    if path in expected or path not in required_paths or not isinstance(sha, str):
        raise SystemExit(f"Producer NuxAndroid.json contains duplicate or unexpected entry: {path!r}")
    expected[path] = sha
if set(expected) != required_paths:
    raise SystemExit(f"Producer NuxAndroid.json inventory mismatch: {sorted(expected)}")
for rel, want in expected.items():
    actual = hashlib.sha256((staged / rel).read_bytes()).hexdigest()
    if actual != want:
        raise SystemExit(f"Producer digest mismatch for {rel}: expected {want}, got {actual}")
PY

# Keep the local source identity outside the five-file prebuilt tree, so the
# existing Gradle integrity boundary and Bazel import consume the same files.
python3 "${SCRIPT_DIR}/bazel/runtime_artifacts.py" stamp \
  --tree "${STAGED}" --build-inputs "${RUNTIME_BUILD_INPUTS}" \
  --source-revision "${SOURCE_REVISION}" --ndk "${PINNED_NDK_VERSION}" \
  --budget "${RUNTIME_DIR}/size-budget.json" --output "${LOCAL_PROVENANCE}"

# Publication is a pair of same-filesystem atomic renames: preserve the old
# complete tree until the new complete tree is live, then discard the backup.
if [[ -e "${DEST}" ]]; then mv -- "${DEST}" "${BACKUP}"; fi
mv -- "${STAGED}" "${DEST}"
mv -- "${LOCAL_PROVENANCE}" "${RUNTIME_DIR}/local-artifact.json"
rm -rf -- "${BACKUP}"
# Remove any retired pre-cutover machine-prebuilt directory.
rm -rf -- "${RUNTIME_DIR}/machine-prebuilt" "${RUNTIME_DIR}/local-machine-artifact.json"
trap - EXIT

echo "Staged unified nux_capi prebuilts from ${SRC}."
