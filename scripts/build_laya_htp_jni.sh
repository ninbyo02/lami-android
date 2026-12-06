#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo "Usage: $0 OUTPUT_SO" >&2
    exit 2
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
sdk=${QAIRT_SDK_ROOT:-"$HOME/compose/qairt/workspace/sdk/qairt/2.50.40.260831"}
ndk=${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-"$HOME/Android/Sdk/ndk/28.2.13676358"}}
clang="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++"
output=$1

if [[ ! -f "$sdk/include/QNN/QnnInterface.h" || ! -x "$clang" ]]; then
    echo 'Set QAIRT_SDK_ROOT to the QAIRT 2.50.40.260831 SDK and ANDROID_NDK_ROOT to the Android NDK.' >&2
    exit 1
fi
if ! grep -q '^#define QNN_SDK_BUILD_ID "v2.50.40.260831140417"$' "$sdk/include/QNN/QnnSdkBuildId.h"; then
    echo 'Laya JNI requires the pinned QAIRT 2.50.40.260831 SDK; refusing a mixed runtime build.' >&2
    exit 1
fi

mkdir -p -- "$(dirname -- "$output")"
"$clang" -shared -fPIC -std=c++17 -O2 -Wall -Wextra -Werror -fvisibility=hidden \
    -static-libstdc++ -I"$sdk/include/QNN" \
    "$repo/app/src/main/cpp/lami_laya_htp.cpp" -o "$output" -llog -ldl
