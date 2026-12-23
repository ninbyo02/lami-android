#!/usr/bin/env bash
set -euo pipefail

if (( $# < 4 || $# > 6 )); then
    echo "Usage: $0 SERIAL APP_APK TEST_APK DECODER_ONNX [ORT_THREADS] [ITERATIONS]" >&2
    exit 2
fi

serial=$1
app_apk=$2
test_apk=$3
decoder=$4
threads=${5:-2}
iterations=${6:-5}
package=io.github.ninbyo02.lami
test_class="$package.tts.LamiQwenDecoderComparisonInstrumentedTest#compareSameVoiceCodes"
adb_command=("${ADB:-adb}" -s "$serial")
check_device="$(dirname -- "${BASH_SOURCE[0]}")/check_lami_test_device.sh"
decoder_digest=$(sha256sum "$decoder" | cut -d ' ' -f 1)

bash "$check_device" "${adb_command[@]}"
root_dir="$(cd "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
app_apk="$(realpath "$app_apk")"
(cd "$root_dir" && python3 scripts/device_update.py probe-install --serial "$serial" \
    --package "$package" --apk "$app_apk")
bash "$check_device" "${adb_command[@]}"
"${adb_command[@]}" install -r -t "$test_apk"
"${adb_command[@]}" shell -T run-as "$package" mkdir -p files/diagnostics/qwen-runtime
"${adb_command[@]}" shell -T "run-as $package sh -c 'cat > files/diagnostics/qwen-runtime/decoder.onnx.tmp && mv files/diagnostics/qwen-runtime/decoder.onnx.tmp files/diagnostics/qwen-runtime/decoder.onnx'" < "$decoder"

report=$(mktemp)
trap 'rm -f "$report"' EXIT
bash "$check_device" "${adb_command[@]}"
"${adb_command[@]}" shell am instrument -w -r \
    -e class "$test_class" -e qwenOrtSha256 "$decoder_digest" \
    -e qwenOrtThreads "$threads" -e qwenIterations "$iterations" \
    "$package.test/androidx.test.runner.AndroidJUnitRunner" | tee "$report"
if ! grep -q '^OK (1 test)' "$report" || [[ $(grep -c 'qwen_decoder_comparison=' "$report") != 2 ]]; then
    exit 1
fi
