#!/usr/bin/env bash
# Compare a Qwen decoder on Android and through Android's TTS API.
set -euo pipefail

if (( $# < 4 || $# > 6 )); then
    echo "Usage: $0 SERIAL BACKEND CODES_I64LE OUTPUT_DIR [MODEL_RELATIVE_PATH MODEL_SHA256]" >&2
    echo "Optional: QWEN_FRAMES, QWEN_RUNTIME_DIR, QWEN_BACKEND_LIBRARY, QWEN_TEXT, QWEN_REPEATS, QWEN_TTS_REPEATS, QWEN_THREADS, ADB" >&2
    echo "QWEN_PAYLOAD_DIR stages a flat directory with the model, runtime libraries, and any external context." >&2
    echo "QWEN_HTP_HIGH_PERFORMANCE=1 requests Qualcomm HighPerformance for LiteRT NPU." >&2
    echo "QWEN_TTS_REPEATS=0 runs the fixed-code comparison only." >&2
    echo "QWEN_TTS_ONLY=1 runs Android TTS without repeating the fixed-code comparison." >&2
    echo "QWEN_TTS_RESIDENT_ROUNDS=2..7 keeps one session per trial and reports cold then resident requests." >&2
    echo "QWEN_PREDICTOR_MODEL and QWEN_PREDICTOR_RUNTIME_DIR stage an optional LiteRT GPU Code Predictor." >&2
    echo "QWEN_TALKER_MODEL and QWEN_TALKER_RUNTIME_DIR stage an optional LiteRT GPU Talker." >&2
    exit 2
fi

serial=$1
backend=$2
fixture=$3
output=$4
package=io.github.ninbyo02.lami
test_class="$package.tts.LamiQwenDecoderComparisonInstrumentedTest"
runner="$package.test/androidx.test.runner.AndroidJUnitRunner"
adb_command=("${ADB:-adb}" -s "$serial")
check_device="$(dirname -- "${BASH_SOURCE[0]}")/check_lami_test_device.sh"
[[ "$serial" =~ ^[a-zA-Z0-9:._-]+$ && "$backend" =~ ^(executorch-cpu|ort-(cpu|gpu|npu)|litert-(cpu|gpu|npu))$ ]]
[[ -f "$fixture" && ! -e "$output" ]]
lock_dir="${XDG_RUNTIME_DIR:-/tmp}"
exec {device_lock}>"$lock_dir/lami-qwen-android-$UID-$serial.lock"
flock "$device_lock"
[[ ! -e "$output" ]]
mkdir -p "$output"
case_id="hardware-$(date +%s)-$$"
remote_base="files/diagnostics/qwen-runtime/$case_id"
remote_output="$remote_base/results"
digest=$(sha256sum "$fixture" | cut -d ' ' -f 1)
payload=${QWEN_PAYLOAD_DIR:-}
runtime_dir=${QWEN_RUNTIME_DIR:-}
backend_library=${QWEN_BACKEND_LIBRARY:-}
tts_repeats=${QWEN_TTS_REPEATS:-3}
tts_only=${QWEN_TTS_ONLY:-0}
tts_resident_rounds=${QWEN_TTS_RESIDENT_ROUNDS:-1}
[[ $tts_repeats =~ ^([0-9]|10)$ ]]
[[ $tts_resident_rounds =~ ^[1-7]$ ]]
[[ $tts_only == 0 || ( $tts_only == 1 && $tts_repeats != 0 ) ]]
args=(-e qwenBackend "$backend" -e qwenCodes "$case_id/codes.i64le" -e qwenCodesSha256 "$digest"
      -e qwenOutput "$case_id/results" -e qwenIterations "${QWEN_REPEATS:-7}"
      -e qwenThreads "${QWEN_THREADS:-2}")
if [[ "$backend" != executorch-cpu ]]; then
    (( $# == 6 ))
    [[ "$6" =~ ^[0-9a-f]{64}$ ]]
    model=$5
    if [[ -n $payload ]]; then
        [[ -z $runtime_dir && -z $backend_library && -f "$payload/$model" && "$model" =~ ^[a-zA-Z0-9._-]+$ ]]
        [[ $(sha256sum "$payload/$model" | cut -d ' ' -f 1) == "$6" ]]
        model="$case_id/payload/$model"
        if [[ -f "$payload/libLiteRt.so" || -f "$payload/liblami_onnxruntime_qnn.so" ]]; then
            runtime_dir="$case_id/payload"
        fi
    fi
    args+=(-e qwenModel "$model" -e qwenModelSha256 "$6")
else
    [[ -z $payload ]]
fi
[[ -z ${QWEN_FRAMES:-} ]] || args+=(-e qwenFrames "$QWEN_FRAMES")
[[ -z $runtime_dir ]] || args+=(-e qwenRuntimeDir "$runtime_dir")
[[ -z $backend_library ]] || args+=(-e qwenBackendLibrary "$backend_library")
if [[ ${QWEN_HTP_HIGH_PERFORMANCE:-0} == 1 ]]; then
    [[ $backend == litert-npu ]]
    args+=(-e qwenHtpHighPerformance true)
fi

cleanup() {
    "${adb_command[@]}" shell -T run-as "$package" rm -r "$remote_base" >/dev/null 2>&1 || true
}
trap cleanup EXIT
"${adb_command[@]}" shell -T run-as "$package" mkdir -p "$remote_output"
"${adb_command[@]}" shell -T "run-as $package sh -c 'cat > $remote_base/codes.i64le'" < "$fixture"
stage_checked_file() {
    local file=$1 remote_file=$2 checksum=$3 actual
    "${adb_command[@]}" shell -T "run-as $package sh -c 'cat > $remote_file'" < "$file"
    actual=$("${adb_command[@]}" shell -T run-as "$package" sha256sum "$remote_file" | cut -d ' ' -f 1)
    [[ $actual == "$checksum" ]]
}
gpu_runtime_source=''
gpu_runtime_path=''
stage_code_model() {
    local argument=$1 directory=$2 model=$3 runtime=$4 model_sha name file checksum staged_runtime
    [[ -n $model || -n $runtime ]] || return 0
    [[ $tts_repeats != 0 && -f $model && -f "$runtime/libLiteRt.so" && -f "$runtime/libLiteRtClGlAccelerator.so" ]]
    model_sha=$(sha256sum "$model" | cut -d ' ' -f 1)
    "${adb_command[@]}" shell -T run-as "$package" mkdir "$remote_base/$directory"
    stage_checked_file "$model" "$remote_base/$directory/model.tflite" "$model_sha"
    printf '%s  %s/model.tflite\n' "$model_sha" "$directory" >> "$output/payload-sha256.txt"
    if [[ -n $gpu_runtime_source ]] && cmp -s "$runtime/libLiteRt.so" "$gpu_runtime_source/libLiteRt.so" &&
        cmp -s "$runtime/libLiteRtClGlAccelerator.so" "$gpu_runtime_source/libLiteRtClGlAccelerator.so"; then
        staged_runtime=$gpu_runtime_path
    else
        staged_runtime="$case_id/$directory"
        for name in libLiteRt.so libLiteRtClGlAccelerator.so; do
            file="$runtime/$name"
            checksum=$(sha256sum "$file" | cut -d ' ' -f 1)
            stage_checked_file "$file" "$remote_base/$directory/$name" "$checksum"
            printf '%s  %s/%s\n' "$checksum" "$directory" "$name" >> "$output/payload-sha256.txt"
        done
        if [[ -z $gpu_runtime_source ]]; then
            gpu_runtime_source=$runtime
            gpu_runtime_path=$staged_runtime
        fi
    fi
    args+=(-e "qwen${argument}Model" "$case_id/$directory/model.tflite" -e "qwen${argument}Sha256" "$model_sha"
           -e "qwen${argument}RuntimeDir" "$staged_runtime")
}
if [[ -n $payload ]]; then
    if [[ -f "$payload/SHA256SUMS" ]]; then
        (cd "$payload" && sha256sum --check --strict SHA256SUMS)
    fi
    "${adb_command[@]}" shell -T run-as "$package" mkdir "$remote_base/payload"
    for file in "$payload"/*; do
        name=${file##*/}
        [[ $name == SHA256SUMS ]] && continue
        [[ -f $file && $name =~ ^[a-zA-Z0-9._-]+$ ]]
        checksum=$(sha256sum "$file" | cut -d ' ' -f 1)
        remote_file="$remote_base/payload/$name"
        stage_checked_file "$file" "$remote_file" "$checksum"
        printf '%s  %s\n' "$checksum" "$name" >> "$output/payload-sha256.txt"
    done
    if [[ $backend == litert-gpu && -f "$payload/libLiteRt.so" && -f "$payload/libLiteRtClGlAccelerator.so" ]]; then
        gpu_runtime_source=$payload
        gpu_runtime_path="$case_id/payload"
    fi
fi
stage_code_model Talker talker "${QWEN_TALKER_MODEL:-}" "${QWEN_TALKER_RUNTIME_DIR:-}"
stage_code_model Predictor predictor "${QWEN_PREDICTOR_MODEL:-}" "${QWEN_PREDICTOR_RUNTIME_DIR:-}"

# Android shell reparses its command string. Escape each argument, including Japanese text.
android_shell() {
    local arg command=''
    for arg in "$@"; do
        arg=${arg//\'/\'\\\'\'}
        command+=" '$arg'"
    done
    "${adb_command[@]}" shell -T "$command"
}

log_start=$(android_shell date '+%m-%d %H:%M:%S.000')
run_test() {
    local method=$1 report=$2 status_key=$3
    shift 3
    bash "$check_device" "${adb_command[@]}" || return
    android_shell am instrument -w -r -e class "$test_class#$method" "${args[@]}" "$@" "$runner" | tee "$report"
    grep -q '^OK (1 test)' "$report" && grep -q "^INSTRUMENTATION_STATUS: $status_key=" "$report"
}

decoder_args=()
service_args=()
if [[ "$backend" =~ ^ort-(gpu|npu)$ ]]; then
    # Collect a separate diagnostic trace so profiling is excluded from warm timings.
    decoder_args=(-e qwenProfile "$case_id/results/ort-placement")
    if (( tts_repeats > 0 )); then
        service_args=(-e qwenProfile "$case_id/results/ort-tts-placement")
    fi
fi
timing_status=0
if (( tts_only == 0 )); then
    run_test compareAcceleratedDecoder "$output/decoder.log" qwen_hardware_decoder || timing_status=1
    if (( timing_status == 0 && ${#decoder_args[@]} > 0 )); then
        run_test compareAcceleratedDecoder "$output/placement.log" qwen_hardware_decoder "${decoder_args[@]}" \
            -e qwenWarmups 1 -e qwenIterations 2 || timing_status=1
    fi
fi
service_status=0
tts_args=(-e qwenAndroidTts true -e qwenText "${QWEN_TEXT:-こんにちは。ラミィがお手伝いします。}")
for ((trial = 1; trial <= tts_repeats; trial++)); do
    run_test synthesizeThroughAndroidTts "$output/android-tts-$trial.log" qwen_android_tts \
        "${tts_args[@]}" -e qwenAndroidTtsResidentRounds "$tts_resident_rounds" \
        -e qwenOutput "$case_id/results/tts-$trial" || { service_status=1; break; }
done
if (( service_status == 0 && ${#service_args[@]} > 0 )); then
    run_test synthesizeThroughAndroidTts "$output/android-tts-placement.log" qwen_android_tts \
        "${tts_args[@]}" -e qwenOutput "$case_id/results/tts-placement" "${service_args[@]}" || service_status=1
fi

"${adb_command[@]}" logcat -d -T "$log_start" LamiQwenBenchmarkTts:V LamiQwenOrtDecoder:V \
    LiteRt:V litert:V lrt-qc:V qnn:V onnxruntime:V LAMI_QNN_NATIVE:V '*:S' > "$output/runtime.log" || true
"${adb_command[@]}" exec-out run-as "$package" tar -C "$remote_output" -cf - . | tar -C "$output" -xf -
(( timing_status == 0 && service_status == 0 ))
if (( ${#decoder_args[@]} > 0 )); then
    python3 - "$output" "$tts_repeats" "$tts_only" <<'PY'
import json
from pathlib import Path
import sys

root = Path(sys.argv[1])
prefixes = [] if int(sys.argv[3]) else ["ort-placement"]
if int(sys.argv[2]):
    prefixes.append("ort-tts-placement")
for prefix in prefixes:
    profiles = list(root.glob(f"{prefix}_*.json"))
    if len(profiles) != 1:
        raise SystemExit(f"Expected one ORT profile for {prefix}")
    with profiles[0].open() as stream:
        events = json.load(stream)
    providers = {event.get("args", {}).get("provider") for event in events if event.get("cat") == "Node"}
    providers.discard(None)
    if providers != {"QNNExecutionProvider"}:
        raise SystemExit(f"Unexpected ORT placement in {profiles[0].name}: {providers}")
    print(f"{profiles[0].name}: QNNExecutionProvider")
PY
fi
