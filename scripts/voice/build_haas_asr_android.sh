#!/usr/bin/env bash
set -euo pipefail

ndk=${1:?Usage: build_haas_asr_android.sh ANDROID_NDK_DIRECTORY JNI_OUTPUT_DIRECTORY}
output=${2:?Supply the JNI output directory}
repo=$(cd "$(dirname "$0")/../.." && pwd)
for abi in arm64-v8a x86_64; do
    case "$abi" in
        arm64-v8a) target=aarch64 ;;
        x86_64) target=x86_64 ;;
    esac
    compiler=$(find "$ndk/toolchains/llvm/prebuilt" -path "*/bin/$target-linux-android28-clang++" -print -quit)
    test -x "$compiler"
    mkdir -p "$output/$abi"
    "$compiler" -std=c++20 -O2 -fPIC -shared -static-libstdc++ -Wl,--no-undefined -Wl,-z,max-page-size=16384 \
        "$repo/app/src/main/cpp/lami_haas_asr.cpp" -lEGL -lGLESv3 -llog -ldl \
        -o "$output/$abi/liblami_haas_asr_jni.so"
done
