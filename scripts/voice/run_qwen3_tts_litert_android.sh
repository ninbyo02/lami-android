#!/usr/bin/env bash
# Build and run the standalone Android codec probe without installing an APK.
set -euo pipefail

if (( $# < 12 )); then
    echo "Usage: $0 SERIAL SDK_ROOT ABI LITERT_AAR LITERT_API_AAR EXECUTORCH_AAR FBJNI_AAR NATIVELOADER_JAR KOTLIN_JAR PTE TFLITE CODES_I64LE..." >&2
    echo "Optional environment: LAMI_LITERT_GPU_AAR, LAMI_LITERT_NPU_AAR, LAMI_QAIRT_ROOT, LAMI_ANDROID_NDK_ROOT" >&2
    echo "LAMI_QWEN_PROBE_ACCELERATOR=cpu|gpu|npu, LAMI_QWEN_PROBE_THREADS, LAMI_QWEN_PROBE_REPEATS, LAMI_QWEN_PROBE_NATIVE_CPU=1, LAMI_QWEN_PROBE_HTP_HIGH_PERFORMANCE=true" >&2
    exit 2
fi

serial=$1
sdk=$2
abi=$3
litert_aar=$4
litert_api_aar=$5
executorch_aar=$6
fbjni_aar=$7
loader_jar=$8
kotlin_jar=$9
pte=${10}
tflite=${11}
shift 11

accelerator=${LAMI_QWEN_PROBE_ACCELERATOR:-cpu}
threads=${LAMI_QWEN_PROBE_THREADS:-2}
repeats=${LAMI_QWEN_PROBE_REPEATS:-4}
native_cpu=${LAMI_QWEN_PROBE_NATIVE_CPU:-0}
htp_high_performance=${LAMI_QWEN_PROBE_HTP_HIGH_PERFORMANCE:-false}
if [[ ! "$serial" =~ ^[a-zA-Z0-9:._-]+$ || ! "$abi" =~ ^(x86_64|arm64-v8a)$ ||
      ! "$accelerator" =~ ^(cpu|gpu|npu)$ || ! "$threads" =~ ^[1-9][0-9]*$ ||
      ! "$repeats" =~ ^[1-9][0-9]*$ || "$repeats" -lt 2 || ! "$native_cpu" =~ ^[01]$ ||
      ! "$htp_high_performance" =~ ^(true|false)$ || ( "$htp_high_performance" == true && "$accelerator" != npu ) ]]; then
    echo "Invalid serial, ABI, accelerator, thread count or repeat count." >&2
    exit 2
fi

adb=("$sdk/platform-tools/adb" -s "$serial")
android="$sdk/platforms/android-35/android.jar"
d8="$sdk/build-tools/36.0.0/d8"
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
stage=$(mktemp -d)
remote=''
cleanup() {
    if [[ "$remote" =~ ^/data/local/tmp/lami-qwen-litert\.[a-zA-Z0-9]+$ ]]; then
        "${adb[@]}" shell rm -rf "$remote" >/dev/null || true
    fi
    rm -rf -- "$stage"
}
trap cleanup EXIT

if [[ $("${adb[@]}" shell getprop ro.product.cpu.abi) != "$abi" ]]; then
    echo "Target Android ABI does not match $abi." >&2
    exit 2
fi
mkdir "$stage/classes"
unzip -p "$litert_api_aar" classes.jar > "$stage/litert-api.jar"
unzip -p "$executorch_aar" classes.jar > "$stage/executorch.jar"
unzip -p "$fbjni_aar" classes.jar > "$stage/fbjni.jar"
for aar in "$litert_aar" "$litert_api_aar" "$executorch_aar" "$fbjni_aar"; do
    unzip -jo "$aar" "jni/$abi/*.so" -d "$stage" >/dev/null
done
if [[ "$accelerator" == gpu ]]; then
    unzip -jo "${LAMI_LITERT_GPU_AAR:?Set the matching Android LiteRT GPU accelerator AAR}" \
        "jni/$abi/*.so" -d "$stage" >/dev/null
elif [[ "$accelerator" == npu ]]; then
    if [[ "$abi" != arm64-v8a ]]; then
        echo "The Qualcomm LiteRT NPU route requires arm64-v8a." >&2
        exit 2
    fi
    unzip -jo "${LAMI_LITERT_NPU_AAR:?Set the matching Android Qualcomm LiteRT NPU runtime AAR}" \
        "jni/$abi/*.so" -d "$stage" >/dev/null
    qairt=${LAMI_QAIRT_ROOT:?Set the matching QAIRT SDK version directory for the SM8750 AOT model}
    cp "$qairt/lib/aarch64-android/"{libQnnHtp.so,libQnnHtpPrepare.so,libQnnHtpV79Stub.so,libQnnSystem.so} "$stage/"
    cp "$qairt/lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so" "$stage/"
fi
native_cpu_property=false
if [[ "$native_cpu" == 1 ]]; then
    native_cpu_property=true
fi
if [[ "$accelerator" != cpu || "$native_cpu" == 1 ]]; then
    ndk=${LAMI_ANDROID_NDK_ROOT:-$sdk/ndk/28.2.13676358}
    ndk_bin="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
    if [[ "$abi" == arm64-v8a ]]; then
        target=aarch64-linux-android
    else
        target=x86_64-linux-android
    fi
    "$ndk_bin/${target}28-clang++" -std=c++17 -O2 -fPIC -shared -Wl,-z,max-page-size=16384 \
        -static-libstdc++ "$source_dir/../../app/src/debug/cpp/lami_qwen_litert_decoder.cpp" \
        -ldl -o "$stage/liblami_qwen_litert_decoder.so"
fi
javac --release 17 -cp "$android:$stage/litert-api.jar:$stage/executorch.jar:$stage/fbjni.jar:$kotlin_jar" \
    -d "$stage/classes" "$source_dir/QwenLiteRtAndroidProbe.java"
"$d8" --min-api 35 --lib "$android" --output "$stage/probe.jar" \
    "$stage/classes/io/github/ninbyo02/lami/tts/"*.class "$stage/litert-api.jar" "$stage/executorch.jar" \
    "$stage/fbjni.jar" "$loader_jar" "$kotlin_jar"

remote=$("${adb[@]}" shell mktemp -d /data/local/tmp/lami-qwen-litert.XXXXXX)
if [[ ! "$remote" =~ ^/data/local/tmp/lami-qwen-litert\.[a-zA-Z0-9]+$ ]]; then
    echo "Unexpected Android temporary directory." >&2
    exit 1
fi
"${adb[@]}" push "$stage/probe.jar" "$stage/"*.so "$remote/" >&2
"${adb[@]}" push "$pte" "$remote/baseline.pte" >&2
"${adb[@]}" push "$tflite" "$remote/candidate.tflite" >&2
fixtures=()
for fixture in "$@"; do
    name="case${#fixtures[@]}.i64le"
    "${adb[@]}" push "$fixture" "$remote/$name" >&2
    fixtures+=("$name")
done
"${adb[@]}" shell chmod 444 "$remote/probe.jar"
"${adb[@]}" shell "cd $remote && CLASSPATH=$remote/probe.jar LD_LIBRARY_PATH=$remote ADSP_LIBRARY_PATH=$remote \
    app_process -Djava.library.path=$remote -Dlami.qwen.nativeCpu=$native_cpu_property -Dlami.qwen.htpHighPerformance=$htp_high_performance \
    /system/bin io.github.ninbyo02.lami.tts.QwenLiteRtAndroidProbe \
    baseline.pte candidate.tflite $threads $repeats $accelerator ${fixtures[*]}"
