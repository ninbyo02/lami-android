#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: bash scripts/voice/diagnose_qwen_bf16_android_exit.sh SERIAL OUTPUT_DIR MODE [OPTIONS]

MODE is delta or bf16-core. The app and instrumentation APKs must already be installed.
The script creates a run directory under OUTPUT_DIR and leaves app data intact.

  --fixture INDEX           Held-out utterance index 0, 1, or 2 (default 1, 55 frames)
  --threads COUNT           Code Predictor threads 1 through 4 (default 4)
  --library-sha256 SHA256    Required for bf16-core
  --poll-seconds SECONDS    Memory sampling interval 1 through 10 (default 1)
  --skip-gpu-waveform       Skip setup of the unused GPU decoder (55-frame fixture only)
  --unfiltered-logcat       Include other system/vendor tags in the local capture
EOF
}

if [[ ${1:-} == --help ]]; then usage; exit 0; fi
if (( $# < 3 )); then usage >&2; exit 2; fi
serial=$1
output=$2
mode=$3
shift 3
fixture=1
threads=4
poll_seconds=1
library_sha=
skip_gpu_waveform=false
unfiltered_logcat=false
while (( $# > 0 )); do
    case $1 in
        --skip-gpu-waveform) skip_gpu_waveform=true; shift; continue ;;
        --unfiltered-logcat) unfiltered_logcat=true; shift; continue ;;
    esac
    if (( $# < 2 )); then usage >&2; exit 2; fi
    case $1 in
        --fixture) fixture=$2 ;;
        --threads) threads=$2 ;;
        --poll-seconds) poll_seconds=$2 ;;
        --library-sha256) library_sha=$2 ;;
        *) usage >&2; exit 2 ;;
    esac
    shift 2
done
if [[ ! $serial =~ ^[a-zA-Z0-9_.:%-]+$ || ! $mode =~ ^(delta|bf16-core)$ ||
      ! $fixture =~ ^[012]$ || ! $threads =~ ^[1-4]$ || ! $poll_seconds =~ ^([1-9]|10)$ ]]; then
    usage >&2
    exit 2
fi
if [[ $mode == bf16-core && ! $library_sha =~ ^[a-f0-9]{64}$ ]]; then
    printf 'Pass a 64-character lowercase SHA-256 for bf16-core.\n' >&2
    exit 2
fi
if [[ $mode == delta && -n $library_sha ]]; then
    printf '%s\n' '--library-sha256 applies to bf16-core.' >&2
    exit 2
fi
if [[ $skip_gpu_waveform == true && $fixture != 1 ]]; then
    printf '%s\n' '--skip-gpu-waveform requires the 55-frame fixture (--fixture 1).' >&2
    exit 2
fi

adb=(adb -s "$serial")
package=io.github.ninbyo02.lami
test=$package.tts.LamiQwenBf16HeldOutInstrumentedTest#captureHeldOutJapaneseSpeech
runner=$package.test/androidx.test.runner.AndroidJUnitRunner
exec {device_lock}>"${XDG_RUNTIME_DIR:-/tmp}/lami-qwen-android-$UID-$serial.lock"
flock "$device_lock"
[[ $(timeout 10s "${adb[@]}" get-state) == device ]]
mkdir -p "$output"
run_dir=$(mktemp -d "$output/$mode-$fixture-XXXXXXXX")
printf '%s\n' "$run_dir"
printf 'serial=%s\nmode=%s\nfixture=%s\nthreads=%s\nlibrary_sha256=%s\nskip_gpu_waveform=%s\nunfiltered_logcat=%s\n' \
    "$serial" "$mode" "$fixture" "$threads" "$library_sha" "$skip_gpu_waveform" \
    "$unfiltered_logcat" >"$run_dir/config.txt"

logcat_pid=
poll_pid=
cleanup() {
    for process in "$logcat_pid" "$poll_pid"; do
        if [[ -n $process ]]; then
            kill "$process" 2>/dev/null || true
            wait "$process" 2>/dev/null || true
        fi
    done
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# Event tags identify the killed PID and any framework reason. Vendor builds
# may log a kill through the ActivityManager, a power policy, or the kernel.
logcat_filters=(
    LamiQwenTts:V LamiQwenBf16Memory:V ActivityManager:I OomAdjuster:I Zygote:I AndroidRuntime:I \
    am_kill:I am_proc_died:I am_proc_start:I am_mem_factor:I am_low_memory:I \
    lowmemorykiller:V lmkd:V LMKD:V libc:I DEBUG:I tombstoned:I kernel:I \
    PowerKeeper:I ProcessManager:I SmartPower:I Athena:I Hans:I KGSL:I kgsl:I '*:S'
)
if [[ $unfiltered_logcat == true ]]; then logcat_filters=('*:V'); fi
"${adb[@]}" logcat -b all -v epoch -T 1 "${logcat_filters[@]}" \
    >"$run_dir/logcat.log" 2>"$run_dir/logcat.stderr" &
logcat_pid=$!

snapshot() {
    local prefix=$1
    timeout 15s "${adb[@]}" shell dumpsys activity exit-info "$package" \
        >"$run_dir/$prefix-exit-info.txt" 2>&1 || true
    timeout 10s "${adb[@]}" shell '
        date +%s
        uname -a
        cat /proc/uptime /proc/pressure/memory
        grep -E "^(oom_kill|pgmajfault|pswpin|pswpout|allocstall[^ ]*|pgscan[^ ]*|pgsteal[^ ]*) " /proc/vmstat
        grep -E "^(MemAvailable|MemFree|SwapFree|SReclaimable|Unevictable):" /proc/meminfo
    ' >"$run_dir/$prefix-memory.txt" 2>&1 || true
    timeout 10s "${adb[@]}" shell run-as "$package" id -u >"$run_dir/$prefix-app-uid.txt" 2>/dev/null || true
    local app_uid
    read -r app_uid <"$run_dir/$prefix-app-uid.txt" || return 0
    if [[ $app_uid =~ ^[0-9]+$ ]]; then
        timeout 10s "${adb[@]}" shell cat "/sys/fs/cgroup/apps/uid_$app_uid/memory.events" \
            >"$run_dir/$prefix-app-memory-events.txt" 2>&1 || true
    fi
}

"${adb[@]}" shell -T "sh -s $poll_seconds $package" >"$run_dir/poll.log" 2>"$run_dir/poll.stderr" <<'DEVICE_SCRIPT' &
interval=$1
package=$2
while :; do
    printf '\n=== epoch=%s uptime=%s ===\n' "$(date +%s)" "$(cut -d ' ' -f 1 /proc/uptime)"
    grep -E '^(MemAvailable|MemFree|SwapFree|SReclaimable|Unevictable):' /proc/meminfo
    grep -E '^(oom_kill|pgmajfault|pswpin|pswpout|allocstall[^ ]*) ' /proc/vmstat
    if [ -r /proc/pressure/memory ]; then cat /proc/pressure/memory 2>/dev/null; fi
    processes=$(ps -A -o PID,PPID,UID,RSS,VSZ,NAME |
        awk -v pkg="$package" 'NR == 1 || $NF == pkg || index($NF, pkg ":") == 1')
    printf '%s\n' "$processes"
    for pid in $(printf '%s\n' "$processes" | awk 'NR > 1 {print $1}'); do
        printf '%s\n' "--- pid=$pid ---"
        run-as "$package" sh -c '
            grep -E "^(VmHWM|VmRSS|RssAnon|RssFile|RssShmem|VmSwap|Threads):" "/proc/$1/status"
            printf "oom_score_adj: "
            cat "/proc/$1/oom_score_adj"
        ' sh "$pid"
    done
    sleep "$interval"
done
DEVICE_SCRIPT
poll_pid=$!

snapshot before
flags=(-e class "$test" -e qwenBf16HeldOut "$mode" -e qwenBf16HeldOutIndex "$fixture"
    -e qwenPredictorThreads "$threads" -e qwenBf16MemoryDiagnostics true)
if [[ -n $library_sha ]]; then flags+=(-e qwenBf16LibrarySha256 "$library_sha"); fi
if [[ $skip_gpu_waveform == true ]]; then flags+=(-e qwenBf16SkipGpuWaveform true); fi
instrument_status=0
timeout 210s "${adb[@]}" shell am instrument -w -r "${flags[@]}" "$runner" \
    >"$run_dir/instrumentation.log" 2>&1 || instrument_status=$?
snapshot after
printf 'instrumentation_exit_status=%s\n' "$instrument_status" >>"$run_dir/config.txt"
cat "$run_dir/instrumentation.log"
if (( instrument_status != 0 )); then exit "$instrument_status"; fi
if grep -q '^INSTRUMENTATION_RESULT: shortMsg=' "$run_dir/instrumentation.log"; then
    timeout 15s "${adb[@]}" shell dumpsys activity exit-info "$package" \
        >"$run_dir/after-exit-info-confirmed.txt" 2>&1 || true
fi
grep -Eq '^OK \(1 test\)' "$run_dir/instrumentation.log"
grep -Eq '^INSTRUMENTATION_STATUS: qwen_bf16_held_out=.*"stage":"pcm16"' "$run_dir/instrumentation.log"
