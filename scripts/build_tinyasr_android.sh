#!/usr/bin/env bash
# Builds tinyasr (https://github.com/dkaraush/tinyasr, GPLv-3.0) as a static
# library for every Android ABI and installs it where CMake expects it:
#
#   app/src/main/cpp/tinyasr/lib/<abi>/libtinyasr.a
#
# Gradle enables the on-device speech-to-text feature (BuildConfig.TINYASR_ENABLED)
# only when this script has been run for all active ABIs, so a plain checkout
# still builds without any of this.
#
# Requirements:
#   - Rust toolchain with the Android targets installed (rustup target add ...)
#   - Android NDK (r27+ recommended), via ANDROID_NDK_HOME / ANDROID_NDK_ROOT
#     or the side-by-side ndk/ directory of an Android SDK
#
# Usage:
#   scripts/build_tinyasr_android.sh              # all four ABIs
#   ABIS="arm64-v8a" scripts/build_tinyasr_android.sh
set -euo pipefail

TINYASR_REF="${TINYASR_REF:-27a9038d667b49350b529dfcadb45c210f98be75}"
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"
# minSdk of the app; tinyasr needs no API above this.
ANDROID_API="${ANDROID_API:-26}"

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SRC_DIR="${REPO_ROOT}/build/tinyasr-src"
OUT_DIR="${REPO_ROOT}/app/src/main/cpp/tinyasr/lib"

log() { printf '==> %s\n' "$*"; }
die() { printf 'error: %s\n' "$*" >&2; exit 1; }

command -v cargo >/dev/null 2>&1 || die "cargo not found; install Rust via rustup"
command -v rustup >/dev/null 2>&1 || die "rustup not found; install Rust via rustup"

# ---------------------------------------------------------------------------
# Locate the NDK.
# ---------------------------------------------------------------------------
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "${NDK}" ]]; then
  for candidate in "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/ndk"/* "${HOME}/Android/Sdk/ndk"/*; do
    if [[ -d "${candidate}" ]]; then NDK="${candidate}"; fi
  done
fi
[[ -n "${NDK}" && -d "${NDK}" ]] || die "Android NDK not found; set ANDROID_NDK_HOME"

case "$(uname -s)" in
  Linux)  HOST_TAG=linux-x86_64 ;;
  Darwin) HOST_TAG=darwin-x86_64 ;;
  *)      die "unsupported host $(uname -s)" ;;
esac
TOOLCHAIN="${NDK}/toolchains/llvm/prebuilt/${HOST_TAG}"
[[ -d "${TOOLCHAIN}" ]] || die "NDK LLVM toolchain not found at ${TOOLCHAIN}"

# ---------------------------------------------------------------------------
# Fetch the pinned tinyasr source.
# ---------------------------------------------------------------------------
if [[ ! -d "${SRC_DIR}/.git" ]]; then
  log "cloning tinyasr @ ${TINYASR_REF}"
  mkdir -p "${SRC_DIR}"
  git -C "${SRC_DIR}" init -q
  git -C "${SRC_DIR}" remote add origin https://github.com/dkaraush/tinyasr.git
fi
git -C "${SRC_DIR}" fetch -q --depth 1 origin "${TINYASR_REF}"
git -C "${SRC_DIR}" checkout -q --detach FETCH_HEAD
[[ "$(git -C "${SRC_DIR}" rev-parse HEAD)" == "${TINYASR_REF}" ]] || die "checkout mismatch"

# ---------------------------------------------------------------------------
# Build one ABI.
# ---------------------------------------------------------------------------
build_abi() {
  local abi="$1" triple="$2" rust_target="$3"
  local linker="${TOOLCHAIN}/bin/${triple}${ANDROID_API}-clang"
  [[ -x "${linker}" ]] || die "NDK compiler not found: ${linker}"

  log "building tinyasr for ${abi} (${rust_target})"
  rustup target add "${rust_target}" >/dev/null

  local cargo_linker_var
  cargo_linker_var="CARGO_TARGET_$(echo "${rust_target}" | tr 'a-z-' 'A-Z_')_LINKER"
  (
    cd "${SRC_DIR}"
    env "${cargo_linker_var}=${linker}" \
      CC_${rust_target//-/_}="${linker}" \
      CFLAGS_${rust_target//-/_}="-O2 -fPIC" \
      cargo build --release --features c-api --target "${rust_target}"
  )

  local abi_out="${OUT_DIR}/${abi}"
  mkdir -p "${abi_out}"
  cp "${SRC_DIR}/target/${rust_target}/release/libtinyasr.a" "${abi_out}/libtinyasr.a"
  log "installed ${abi_out}/libtinyasr.a"
}

for abi in ${ABIS}; do
  # abi|ndk-clang-prefix|rust-target
case "${abi}" in
  arm64-v8a)    triple=aarch64-linux-android;          rust_target=aarch64-linux-android ;;
  armeabi-v7a)  triple=armv7a-linux-androideabi;       rust_target=armv7-linux-androideabi ;;
  x86)          triple=i686-linux-android;             rust_target=i686-linux-android ;;
  x86_64)       triple=x86_64-linux-android;           rust_target=x86_64-linux-android ;;
  *)            die "unknown ABI ${abi}" ;;
esac
build_abi "${abi}" "${triple}" "${rust_target}"
done

log "done; Gradle will now set TINYASR_ENABLED=true for: ${ABIS}"
