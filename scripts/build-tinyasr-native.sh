#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "$0")/.." && pwd)"
ndk="${ANDROID_NDK_HOME:-}"
if [[ -z "$ndk" ]]; then
    echo "Set ANDROID_NDK_HOME to an installed Android NDK." >&2
    exit 1
fi

host_tag=linux-x86_64
toolchain="$ndk/toolchains/llvm/prebuilt/$host_tag"
if [[ ! -x "$toolchain/bin/aarch64-linux-android29-clang" ]]; then
    echo "Android NDK toolchain not found under $ndk." >&2
    exit 1
fi

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$toolchain/bin/aarch64-linux-android29-clang"
rustup target add aarch64-linux-android
cargo build --manifest-path "$root/native/Cargo.toml" --locked --release --target aarch64-linux-android

prebuilt="$root/app/src/main/cpp/prebuilt/arm64-v8a"
mkdir -p "$prebuilt"
cp "$root/target/aarch64-linux-android/release/libtinyasr_android.a" "$prebuilt/libtinyasr.a"

build="$root/build/tinyasr-cmake"
cmake -S "$root/app/src/main/cpp" -B "$build" \
    -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=29 \
    -DCMAKE_BUILD_TYPE=Release
cmake --build "$build" --config Release
cp "$build/libtinyasr_jni.so" "$root/app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so"
