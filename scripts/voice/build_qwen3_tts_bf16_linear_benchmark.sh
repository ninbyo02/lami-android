#!/usr/bin/env bash
set -euo pipefail

usage() {
    printf 'Usage: %s OUT_DIR [EXECUTORCH_SOURCE NDK_DIR]\n' "${0##*/}" >&2
    printf 'Builds a host benchmark, and an ARM64 Android benchmark when both source paths are supplied.\n' >&2
}

if [[ $# -ne 1 && $# -ne 3 ]]; then
    usage
    exit 2
fi

script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
out=$1
mkdir -p -- "$out"
source_file="$script_dir/benchmark_qwen3_tts_bf16_linear.cpp"
options=(-std=c++20 -O3 -Wall -Wextra -Werror)
"${CXX:-clang++}" "${options[@]}" -march=native "$source_file" -o "$out/qwen-bf16-linear-host"

if [[ $# -eq 3 ]]; then
    third_party="$2/backends/xnnpack/third-party"
    xnnpack="$third_party/XNNPACK"
    pthreadpool="$third_party/pthreadpool/include"
    ndk_bin="$3/toolchains/llvm/prebuilt/linux-x86_64/bin"
    common=(-I "$xnnpack" -I "$pthreadpool")
    kernels="$xnnpack/src/f32-gemm/gen"
    "$ndk_bin/aarch64-linux-android29-clang" -O3 -DNDEBUG "${common[@]}" -c \
        "$kernels/f32-gemm-1x16-minmax-aarch64-neonfma-lane-ld128.c" -o "$out/xnn-neon16.o"
    "$ndk_bin/aarch64-linux-android29-clang" -O3 -DNDEBUG "${common[@]}" -c \
        "$kernels/f32-gemm-1x8-minmax-asm-aarch64-neonfma-ld128-2.S" -o "$out/xnn-neon8.o"
    "$ndk_bin/aarch64-linux-android29-clang++" "${options[@]}" "${common[@]}" -static-libstdc++ \
        -DLAMI_COMPARE_XNNPACK "$source_file" "$out/xnn-neon16.o" "$out/xnn-neon8.o" \
        -o "$out/qwen-bf16-linear-arm64"
fi
