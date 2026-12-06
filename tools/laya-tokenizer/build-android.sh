#!/usr/bin/env bash
set -euo pipefail

tool_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Android/Sdk"}}
ndk=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-"$sdk/ndk/28.2.13676358"}}
toolchain="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
output=${1:?Usage: build-android.sh <jniLibs-output-root>}
target_dir=${CARGO_TARGET_DIR:-"$tool_dir/../../build/laya-tokenizer"}

export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$toolchain/aarch64-linux-android34-clang"
export CC_aarch64_linux_android="$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
export AR_aarch64_linux_android="$toolchain/llvm-ar"
test -x "$CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER"
cargo build --locked --release --target aarch64-linux-android \
  --manifest-path "$tool_dir/Cargo.toml" --target-dir "$target_dir"
install -Dm644 "$target_dir/aarch64-linux-android/release/liblami_laya_tokenizer.so" \
  "$output/arm64-v8a/liblami_laya_tokenizer.so"
