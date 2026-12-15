#!/usr/bin/env bash
# Stage the prebuilt NuxMachine Android product library (libnux_machine_capi.so)
# from a `build-android.sh --purpose product` output directory into
# runtime/machine-prebuilt/ for local development builds with NUX_MACHINE_USE_LOCAL=1.
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
REPO_ROOT="$(cd -- "${SCRIPT_DIR}/.." && pwd -P)"

if [[ $# -ne 1 ]]; then
  echo "Usage: $(basename -- "$0") <staged-product-dir>" >&2
  exit 64
fi

RUNTIME_DIR="${REPO_ROOT}/runtime"
LOCK_FILE="${RUNTIME_DIR}/.machine-install.lock"

# Serialize staging and Gradle machineFetch via a shared POSIX fcntl lock so
# overlapping runs never delete each other's active .tmp/.backup trees.
if [[ "${_NUX_MACHINE_STAGE_LOCKED:-0}" != "1" ]]; then
  exec python3 -c '
import fcntl, os, subprocess, sys
lock_path, script_path = sys.argv[1], sys.argv[2]
args = sys.argv[3:]
with open(lock_path, "a+") as lock_handle:
    fcntl.lockf(lock_handle.fileno(), fcntl.LOCK_EX)
    env = dict(os.environ, _NUX_MACHINE_STAGE_LOCKED="1")
    raise SystemExit(subprocess.call(["bash", script_path, *args], env=env))
' "${LOCK_FILE}" "${BASH_SOURCE[0]}" "$@"
fi

DEST="${RUNTIME_DIR}/machine-prebuilt"
PROVENANCE_DEST="${RUNTIME_DIR}/local-machine-artifact.json"
BUDGET_FILE="${RUNTIME_DIR}/machine-size-budget.json"
TOOLCHAIN_FILE="${RUNTIME_DIR}/android-toolchain.properties"

if [[ ! -f "${TOOLCHAIN_FILE}" ]]; then
  echo "Android toolchain pin is missing: ${TOOLCHAIN_FILE}" >&2
  exit 65
fi
# shellcheck disable=SC1090
source "${TOOLCHAIN_FILE}"
if [[ -z "${ndkVersion:-}" ]]; then
  echo "Android toolchain pin has no ndkVersion." >&2
  exit 65
fi
PINNED_NDK_VERSION="${ndkVersion}"

validate_stage_pair() {
  local tree_dir="$1"
  local prov_file="$2"
  [[ -d "${tree_dir}" && ! -L "${tree_dir}" && -f "${prov_file}" && ! -L "${prov_file}" ]] || return 1
  python3 "${SCRIPT_DIR}/bazel/machine_artifacts.py" verify-local \
    --tree "${tree_dir}" \
    --provenance "${prov_file}" \
    --budget "${BUDGET_FILE}" \
    --toolchain "${TOOLCHAIN_FILE}" >/dev/null 2>&1 || return 1
  python3 "${SCRIPT_DIR}/verify-android-release.py" elf \
    "${tree_dir}/jniLibs/arm64-v8a/libnux_machine_capi.so" \
    "${tree_dir}/jniLibs/x86_64/libnux_machine_capi.so" >/dev/null 2>&1 || return 1
}

# Recover the previous verified tree + provenance before any input validation
# can exit. Validate the live tree against live provenance before discarding
# backups, so an interruption between moving the tree and moving provenance
# restores the last verified stage instead of deleting its backup.
shopt -s nullglob
BACKUPS=("${RUNTIME_DIR}"/.machine-prebuilt-*.backup)
if (( ${#BACKUPS[@]} > 0 )); then
  if validate_stage_pair "${DEST}" "${PROVENANCE_DEST}"; then
    for backup in "${BACKUPS[@]}"; do rm -rf -- "${backup}"; done
    for prov_backup in "${RUNTIME_DIR}"/.local-machine-artifact-*.backup; do rm -f -- "${prov_backup}"; done
  else
    RECOVERY=""
    RECOVERY_PROV=""
    for (( idx=${#BACKUPS[@]} - 1; idx >= 0; idx-- )); do
      candidate="${BACKUPS[$idx]}"
      token_part="${candidate##*/.machine-prebuilt-}"
      token_part="${token_part%.backup}"
      paired_prov="${RUNTIME_DIR}/.local-machine-artifact-${token_part}.backup"
      if validate_stage_pair "${candidate}" "${PROVENANCE_DEST}"; then
        RECOVERY="${candidate}"
        break
      elif [[ -f "${paired_prov}" ]] && validate_stage_pair "${candidate}" "${paired_prov}"; then
        RECOVERY="${candidate}"
        RECOVERY_PROV="${paired_prov}"
        break
      fi
    done
    if [[ -n "${RECOVERY}" ]]; then
      if [[ -e "${DEST}" ]]; then
        rm -rf -- "${DEST}"
        echo "Discarded an inconsistent runtime/machine-prebuilt/ tree in favor of its verified backup."
      fi
      mv -- "${RECOVERY}" "${DEST}"
      if [[ -n "${RECOVERY_PROV}" ]]; then
        mv -- "${RECOVERY_PROV}" "${PROVENANCE_DEST}"
      fi
      for backup in "${BACKUPS[@]}"; do
        if [[ "${backup}" != "${RECOVERY}" ]]; then rm -rf -- "${backup}"; fi
      done
      for prov_backup in "${RUNTIME_DIR}"/.local-machine-artifact-*.backup; do
        rm -f -- "${prov_backup}"
      done
      echo "Recovered runtime/machine-prebuilt/ from an interrupted installation."
    fi
  fi
fi
for stale in "${RUNTIME_DIR}"/.machine-prebuilt-*.tmp "${RUNTIME_DIR}"/.local-machine-artifact-*.tmp; do
  rm -rf -- "${stale}"
done

if [[ ! -d "$1" ]]; then
  echo "NuxMachine product directory does not exist: $1" >&2
  exit 66
fi
SRC="$(cd -- "$1" && pwd -P)"
METADATA="${SRC}/NuxMachineAndroid.metadata.json"

if [[ ! -f "${METADATA}" ]]; then
  echo "NuxMachine product metadata is missing: ${METADATA}" >&2
  exit 66
fi
if [[ -e "${SRC}/include/nux_machine_compile.h" ]]; then
  echo "Refusing to stage tests-only NuxMachine directory containing include/nux_machine_compile.h." >&2
  exit 65
fi

SOURCE_ARTIFACTS=(
  "${SRC}/include/nux_machine.h"
  "${SRC}/jniLibs/arm64-v8a/libnux_machine_capi.so"
  "${SRC}/jniLibs/x86_64/libnux_machine_capi.so"
)
for artifact in "${SOURCE_ARTIFACTS[@]}"; do
  if [[ ! -f "${artifact}" || -L "${artifact}" ]]; then
    echo "NuxMachine staging input is missing or a symlink: ${artifact}" >&2
    exit 66
  fi
done

TOKEN="$(date +%s)-$$-${RANDOM}"
STAGED="${RUNTIME_DIR}/.machine-prebuilt-${TOKEN}.tmp"
BACKUP="${RUNTIME_DIR}/.machine-prebuilt-${TOKEN}.backup"
LOCAL_PROVENANCE="${RUNTIME_DIR}/.local-machine-artifact-${TOKEN}.tmp"
PROVENANCE_BACKUP="${RUNTIME_DIR}/.local-machine-artifact-${TOKEN}.backup"
mkdir -p "${STAGED}/jniLibs/arm64-v8a" "${STAGED}/jniLibs/x86_64" "${STAGED}/include"

recover_on_exit() {
  status=$?
  rm -rf -- "${STAGED}"
  rm -f -- "${LOCAL_PROVENANCE}"
  if [[ -d "${BACKUP}" ]]; then
    if ! validate_stage_pair "${DEST}" "${PROVENANCE_DEST}"; then
      rm -rf -- "${DEST}" || true
      mv -- "${BACKUP}" "${DEST}" || true
      if [[ -f "${PROVENANCE_BACKUP}" ]]; then
        mv -- "${PROVENANCE_BACKUP}" "${PROVENANCE_DEST}" || true
      fi
    fi
  fi
  rm -f -- "${PROVENANCE_BACKUP}" || true
  return "${status}"
}
trap recover_on_exit EXIT

cp "${SOURCE_ARTIFACTS[0]}" "${STAGED}/include/nux_machine.h"
cp "${SOURCE_ARTIFACTS[1]}" "${STAGED}/jniLibs/arm64-v8a/libnux_machine_capi.so"
cp "${SOURCE_ARTIFACTS[2]}" "${STAGED}/jniLibs/x86_64/libnux_machine_capi.so"

REQUIRED_ARTIFACTS=(
  "include/nux_machine.h"
  "jniLibs/arm64-v8a/libnux_machine_capi.so"
  "jniLibs/x86_64/libnux_machine_capi.so"
)
for relative_path in "${REQUIRED_ARTIFACTS[@]}"; do
  if [[ ! -f "${STAGED}/${relative_path}" ]]; then
    echo "Staged NuxMachine artifact set is missing ${relative_path}." >&2
    exit 67
  fi
done
ACTUAL_FILE_COUNT="$(find "${STAGED}" -type f | wc -l | tr -d '[:space:]')"
if [[ "${ACTUAL_FILE_COUNT}" != "${#REQUIRED_ARTIFACTS[@]}" ]]; then
  echo "Staged NuxMachine artifact set contains unexpected files." >&2
  exit 67
fi

python3 "${SCRIPT_DIR}/verify-android-release.py" elf \
  "${STAGED}/jniLibs/arm64-v8a/libnux_machine_capi.so" \
  "${STAGED}/jniLibs/x86_64/libnux_machine_capi.so"

python3 "${SCRIPT_DIR}/bazel/machine_artifacts.py" stamp \
  --tree "${STAGED}" \
  --metadata "${METADATA}" \
  --ndk "${PINNED_NDK_VERSION}" \
  --budget "${BUDGET_FILE}" \
  --toolchain "${TOOLCHAIN_FILE}" \
  --output "${LOCAL_PROVENANCE}"

# Preserve both the previous tree and provenance until both new files are live,
# then remove backups so any crash point recovers a consistent verified pair.
if [[ -f "${PROVENANCE_DEST}" ]]; then cp -- "${PROVENANCE_DEST}" "${PROVENANCE_BACKUP}"; fi
if [[ -e "${DEST}" ]]; then mv -- "${DEST}" "${BACKUP}"; fi
mv -- "${STAGED}" "${DEST}"
mv -- "${LOCAL_PROVENANCE}" "${PROVENANCE_DEST}"
rm -rf -- "${BACKUP}" "${PROVENANCE_BACKUP}"
trap - EXIT

echo "Staged NuxMachine product prebuilts from ${SRC}."
