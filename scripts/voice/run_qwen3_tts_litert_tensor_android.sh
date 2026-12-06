#!/usr/bin/env bash
# Run named LiteRT tensor signatures in a temporary shell directory. No APK required.
set -euo pipefail

if (( $# != 8 )); then
    echo "Usage: $0 SERIAL RUNNER RUNTIME_DIR MODEL SIGNATURE INPUT OUTPUT_DIR cpu|gpu-fp32|gpu-fp16" >&2
    exit 2
fi
serial=$1
runner=$2
runtime=$3
model=$4
signature=$5
input=$6
output=$7
backend=$8
[[ "$serial" =~ ^[a-zA-Z0-9:._-]+$ && "$signature" =~ ^[a-zA-Z0-9_]+$ && "$backend" =~ ^(cpu|gpu-fp32|gpu-fp16)$ ]]
[[ -f "$runner" && -f "$runtime/libLiteRt.so" && -f "$model" && -f "$input" && ! -e "$output" ]]
repeats=${QWEN_REPEATS:-3}
threads=${QWEN_THREADS:-2}
resident=${QWEN_RESIDENT_CACHE:-0}
[[ "$threads" =~ ^[1-8]$ && "$repeats" =~ ^([2-9]|[1-2][0-9]|30)$ && "$resident" =~ ^[01]$ ]]
adb=("${ADB:-adb}" -s "$serial")
exec {device_lock}>"${XDG_RUNTIME_DIR:-/tmp}/lami-qwen-android-$UID-$serial.lock"
flock "$device_lock"
mkdir -p "$output"
remote=$("${adb[@]}" shell mktemp -d /data/local/tmp/lami-qwen-tensor.XXXXXX)
[[ "$remote" =~ ^/data/local/tmp/lami-qwen-tensor\.[a-zA-Z0-9]+$ ]]
trap '"${adb[@]}" shell rm -rf "$remote" >/dev/null 2>&1 || true' EXIT

stage() {
    local name=$1 file=$2 local_sha remote_sha
    local_sha=$(sha256sum "$file" | cut -d ' ' -f 1)
    "${adb[@]}" push "$file" "$remote/$name"
    remote_sha=$("${adb[@]}" shell sha256sum "$remote/$name" | cut -d ' ' -f 1)
    [[ "$remote_sha" == "$local_sha" ]]
    printf '%s  %s\n' "$local_sha" "$name" >> "$output/payload-sha256.txt"
}

stage runner "$runner"
stage libLiteRt.so "$runtime/libLiteRt.so"
if [[ "$backend" != cpu ]]; then
    stage libLiteRtClGlAccelerator.so "$runtime/libLiteRtClGlAccelerator.so"
fi
stage model.tflite "$model"
stage input.bin "$input"
"${adb[@]}" shell chmod 755 "$remote/runner"
cache_env=""
if [[ "$resident" == 1 ]]; then cache_env="QWEN_RESIDENT_CACHE=1"; fi
"${adb[@]}" shell "cd $remote && $cache_env LD_LIBRARY_PATH=$remote ./runner $remote model.tflite $signature $backend $threads $repeats input.bin output.bin" \
    2>&1 | tee "$output/device.log"
"${adb[@]}" pull "$remote/output.bin" "$output/output.bin"
