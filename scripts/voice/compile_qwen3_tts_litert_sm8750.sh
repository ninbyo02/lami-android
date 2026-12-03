#!/usr/bin/env bash
set -euo pipefail

if (( $# != 4 )); then
    echo "Usage: $0 AI_EDGE_LITERT_PACKAGE_DIR QAIRT_SDK_DIR CODEC_TFLITE OUTPUT_TFLITE" >&2
    exit 2
fi

litert=$(realpath -e "$1")
qairt=$(realpath -e "$2")
source_model=$(realpath -e "$3")
output=$(realpath -m "$4")
if [[ "$source_model" == "$output" || ! -x "$litert/tools/apply_plugin_main" ||
      ! -f "$litert/vendors/qualcomm/compiler/libLiteRtCompilerPlugin_Qualcomm.so" ||
      ! -f "$qairt/lib/x86_64-linux-clang/libQnnHtp.so" ]]; then
    echo "Use separate input/output paths and matching x86_64 LiteRT and QAIRT SDK installations." >&2
    exit 2
fi

temp_dir=$(mktemp -d "$(dirname -- "$output")/.litert-sm8750.XXXXXX")
trap 'rm -rf -- "$temp_dir"' EXIT
temp_model="$temp_dir/$(basename -- "$output")"
LD_LIBRARY_PATH="$qairt/lib/x86_64-linux-clang:$litert" \
    "$litert/tools/apply_plugin_main" --cmd=apply --model="$source_model" --o="$temp_model" \
    --soc_manufacturer=Qualcomm --soc_model=SM8750 --libs="$litert/vendors/qualcomm/compiler" --err=--
test -s "$temp_model"
mv -- "$temp_model" "$output"
sha256sum -- "$source_model" "$output"
