#!/usr/bin/env bash
set -euo pipefail

ndk=${1:?Usage: build_haas_asr_android.sh ANDROID_NDK_DIRECTORY JNI_OUTPUT_DIRECTORY}
output=${2:?Supply the JNI output directory}
repo=$(cd "$(dirname "$0")/../.." && pwd)
compiler=$(find "$ndk/toolchains/llvm/prebuilt" -path '*/bin/x86_64-linux-android28-clang++' -print -quit)
test -x "$compiler"
mkdir -p "$output/x86_64"
"$compiler" -std=c++20 -O2 -fPIC -shared -static-libstdc++ -Wl,--no-undefined -Wl,-z,max-page-size=16384 \
    "$repo/app/src/main/cpp/lami_haas_asr.cpp" -lEGL -lGLESv3 -llog -ldl \
    -o "$output/x86_64/liblami_haas_asr_jni.so"
