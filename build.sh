#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK_DIR="${ANDROID_HOME:-/opt/android-sdk}"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "$SDK_DIR"/ndk/* 2>/dev/null | sort -V | tail -n 1)}"

if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "Không tìm thấy Android NDK trong $SDK_DIR/ndk"
  exit 1
fi

NDK_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
echo "Using NDK: $NDK_DIR"

export CC_aarch64_linux_android="$NDK_BIN/aarch64-linux-android26-clang"
export AR_aarch64_linux_android="$NDK_BIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$NDK_BIN/aarch64-linux-android26-clang"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

export CC_armv7_linux_androideabi="$NDK_BIN/armv7a-linux-androideabi26-clang"
export AR_armv7_linux_androideabi="$NDK_BIN/llvm-ar"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_LINKER="$NDK_BIN/armv7a-linux-androideabi26-clang"
export CARGO_TARGET_ARMV7_LINUX_ANDROIDEABI_RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384"

echo "=== [1/3] Biên dịch Rust core (arm64-v8a & armeabi-v7a) ==="
(
  cd "$ROOT_DIR/rust-core"
  cargo build --release --target aarch64-linux-android
  cargo build --release --target armv7-linux-androideabi
)

echo "=== [2/3] Sao chép native .so vào jniLibs ==="
mkdir -p "$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$ROOT_DIR/android/app/src/main/jniLibs/armeabi-v7a"
cp "$ROOT_DIR/rust-core/target/aarch64-linux-android/release/libmonoplay_core.so" \
   "$ROOT_DIR/android/app/src/main/jniLibs/arm64-v8a/libmonoplay_core.so"
cp "$ROOT_DIR/rust-core/target/armv7-linux-androideabi/release/libmonoplay_core.so" \
   "$ROOT_DIR/android/app/src/main/jniLibs/armeabi-v7a/libmonoplay_core.so"

echo "=== [3/3] Build APK release ==="
echo "sdk.dir=$SDK_DIR" > "$ROOT_DIR/android/local.properties"
(
  cd "$ROOT_DIR/android"
  gradle assembleRelease --no-daemon
)

APK_PATH="$ROOT_DIR/android/app/build/outputs/apk/release/app-release.apk"
cp "$APK_PATH" "$ROOT_DIR/HieuMusic-release.apk"
echo "=== HOÀN TẤT ==="
ls -lh "$ROOT_DIR/HieuMusic-release.apk"
