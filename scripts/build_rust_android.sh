#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RUST_DIR="$ROOT_DIR/rust"
OUT_DIR="$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
NDK_DIR="${ANDROID_NDK_HOME:-/opt/android-sdk/ndk/28.2.13676358}"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
API_LEVEL=30

if [[ ! -d "$TOOLCHAIN" ]]; then
  echo "Android NDK toolchain not found at $TOOLCHAIN" >&2
  exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang"
export CC_aarch64_linux_android="$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang"
export AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar"

echo "Building localdive_core (release, aarch64-linux-android, 16KB page aligned)..."
cargo build --manifest-path "$RUST_DIR/Cargo.toml" --target aarch64-linux-android --release

mkdir -p "$OUT_DIR"
cp "$RUST_DIR/target/aarch64-linux-android/release/liblocaldive_core.so" "$OUT_DIR/liblocaldive_core.so"
ls -lh "$OUT_DIR/liblocaldive_core.so"
