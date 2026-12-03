#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 2 && $# != 4 ]]; then
  cat >&2 <<'EOF'
Usage: run_qwen_bf16_head_comparison.sh SERIAL OUTPUT_DIR [PACING_MODE START_MS]

Install the matching standardDebug app and Android test APK and stage the
GPU voice bundle with the FP32 KV-delta Code Predictor before running.
With two arguments, compare default FP32 and BF16 heads and repeat in reverse
order, then sweep explicit Code Predictor thread counts.
With four arguments, measure actual muted playback with the supplied pacing
mode and predeclared earliest start in ms. The run requires zero underruns.
Stateful modes also require the stateful waveform diagnostic model.
EOF
  exit 2
fi

serial=$1
output=$2
mkdir -p "$output"
adb=(adb -s "$serial")
check_device="$(dirname -- "${BASH_SOURCE[0]}")/check_lami_test_device.sh"
exec {device_lock}>"${XDG_RUNTIME_DIR:-/tmp}/lami-qwen-android-$UID-$serial.lock"
flock "$device_lock"
target=io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
test=io.github.ninbyo02.lami.tts.LamiQwenStreamingPacingInstrumentedTest#compareCodecAndPcmDelivery

run() {
  local name=$1 mode=$2 rounds=$3
  shift 3
  local log="$output/$name.log"
  bash "$check_device" "${adb[@]}"
  "${adb[@]}" shell am instrument -w -r -e class "$test" \
    -e qwenStreamingPacing "$mode" -e qwenStreamingRounds "$rounds" \
    "$@" "$target" | tee "$log"
  grep -q '^OK (1 test)' "$log" &&
    grep -q '^INSTRUMENTATION_STATUS: qwen_streaming_pacing=' "$log"
}

if [[ $# == 4 ]]; then
  run "playback-$3-$4" "$3" 2 \
    -e qwenStreamingPlaybackStartMs "$4" -e qwenStreamingRequireContinuous true
  exit
fi

run fp32-a delta 2
run bf16-a bf16-heads 2
run bf16-b bf16-heads 2
run fp32-b delta 2
for threads in 1 2 4; do
  run "fp32-threads$threads" delta 2 -e qwenPredictorThreads "$threads"
done
