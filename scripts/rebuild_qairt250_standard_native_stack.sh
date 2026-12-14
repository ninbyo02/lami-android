#!/usr/bin/env bash
set -euo pipefail

if [[ $# != 1 ]]; then
    echo "Usage: bash $0 BUILD_DIRECTORY" >&2
    exit 2
fi

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
build=$(realpath -m -- "$1")
sdk_version=2.50.40.260831
sdk_build=v2.50.40.260831140417
sdk=$(realpath -- "${QAIRT_SDK_ROOT:-$HOME/compose/qairt/workspace/sdk/qairt/$sdk_version}")
source_root=${LITERT_SOURCE_ROOT:-$HOME/project/litert-custom-build}
lite_rt_commit=47615eb6eaec25e8dfcd1aba922c560a57cba0a2
lite_rt_lm_commit=c87189528a758db32ead241f4fc9c64836398ee7
android_sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}
android_ndk=${ANDROID_NDK_ROOT:-${ANDROID_NDK_HOME:-$android_sdk/ndk/28.2.13676358}}
opencl=${LITERT_OPENCL_ACCELERATOR:-$repo/app/src/customBuildExperimentDebug/jniLibs/arm64-v8a/libLiteRtOpenClAccelerator.so}
opencl_sha=e3386a53095e13c37ea0b0f63ebcf5ec1698404e63baf606558664ebe8c5dcf1
provider_sha=45ca57e55d52976e5d2dadfc0e874499fc0671c169a28077772c25264f9d81f6
provider_path=prebuilt/android_arm64/libGemmaModelConstraintProvider.so

grep -Fxq "#define QNN_SDK_BUILD_ID \"$sdk_build\"" "$sdk/include/QNN/QnnSdkBuildId.h"
printf '%s  %s\n' "$opencl_sha" "$opencl" "$provider_sha" "$source_root/LiteRT-LM/$provider_path" | sha256sum -c -
mkdir -p -- "$build"
exec 9>"$build/build.lock"
flock -n 9
sources=$(mktemp -d "$build/sources.XXXXXXXX")
mkdir -p -- "$sources/LiteRT" "$sources/LiteRT-LM" "$sources/sdk/qairt" "$sources/native"
git -C "$source_root/LiteRT" archive "$lite_rt_commit" | tar -x -C "$sources/LiteRT"
git -C "$source_root/LiteRT-LM" archive "$lite_rt_lm_commit" | tar -x -C "$sources/LiteRT-LM"
cp -- "$source_root/LiteRT-LM/$provider_path" "$sources/LiteRT-LM/$provider_path"
ln -s -- "$sdk" "$sources/sdk/qairt/$sdk_version"

patches=(
    qairt244_litertlm_utf8_128token
    qairt244_litertlm_utf8_128token_persistent_probe
    qairt244_litertlm_conversation_api_probe
    qairt244_litertlm_kotlin_npu_conversation_sampler
    qairt244_litertlm_image_preface
    qairt244_litertlm_image_cancel
)
for patch in "${patches[@]}"; do
    git -C "$sources/LiteRT-LM" apply "$repo/patches/$patch.patch"
done

# The local repository override takes the place of WORKSPACE's http_archive,
# including its repository-label and Qualcomm Dispatch link adjustments.
lite_rt="$sources/LiteRT"
sed -i 's|"@//third_party/|"@litert//third_party/|g' "$lite_rt"/third_party/*/*
sed -i -e '/^def litert_dynamic_lib(/,/^    """/{/ungrte = False,/a\        dynamic_deps = [],
}' -e '/deps = \[lib_target_ref\],/a\        dynamic_deps = dynamic_deps,' \
    "$lite_rt/litert/build_common/litert_build_defs.bzl"
sed -i '/so_name = "libLiteRtDispatch_Qualcomm.so",/a\    dynamic_deps = ["//litert/c:litert_runtime_c_api_so"],' \
    "$lite_rt/litert/vendors/qualcomm/dispatch/BUILD"
sed -i "s/2\.44\.0\.260225/$sdk_version/g" "$lite_rt/third_party/qairt/workspace.bzl" "$lite_rt/litert/version.bzl"

bazel=${BAZEL:-bazelisk}
export LITERT_QAIRT_SDK="$sources/sdk/"
cd "$sources/LiteRT-LM"
"$bazel" --batch --output_base="$build/bazel" build --config=android_arm64 --jobs="${LAMI_BAZEL_JOBS:-6}" \
    --override_repository="litert=$lite_rt" \
    --repo_env="ANDROID_HOME=$android_sdk" --repo_env="ANDROID_SDK_ROOT=$android_sdk" \
    --repo_env="ANDROID_NDK_HOME=$android_ndk" --repo_env="LITERT_QAIRT_SDK=$LITERT_QAIRT_SDK" \
    --repo_env=HERMETIC_PYTHON_VERSION=3.12 \
    @litert//litert/c:litert_runtime_c_api_so \
    @litert//litert/vendors/qualcomm/dispatch:dispatch_api_so \
    @litert//litert/vendors/qualcomm/compiler:qnn_compiler_plugin_so \
    //kotlin/java/com/google/ai/edge/litertlm/jni:litertlm_jni |& tee "$sources/bazel.log"

bin="$build/bazel/execroot/litert_lm/bazel-out/arm64-v8a-opt/bin"
native="$sources/native"
cp -- "$bin/external/litert/litert/c/libLiteRt.so" \
    "$bin/external/litert/litert/vendors/qualcomm/dispatch/libLiteRtDispatch_Qualcomm.so" \
    "$bin/external/litert/litert/vendors/qualcomm/compiler/libLiteRtCompilerPlugin_Qualcomm.so" \
    "$bin/kotlin/java/com/google/ai/edge/litertlm/jni/liblitertlm_jni.so" \
    "$provider_path" "$opencl" "$native/"

# Preserve the library name and JNI entry points used by the app's diagnostic bridge.
cp -- "$native/liblitertlm_jni.so" "$native/liblami_qairt244_npu_jni.so"
chmod u+w "$native/liblami_qairt244_npu_jni.so"
patchelf --set-soname liblami_qairt244_npu_jni.so "$native/liblami_qairt244_npu_jni.so"
readelf -d "$native/libLiteRtDispatch_Qualcomm.so" | grep -F 'Shared library: [libLiteRt.so]'
readelf -Ws "$native/liblami_qairt244_npu_jni.so" | grep -F 'Qairt244ShortMultitokenSmoke_nativeRunEditablePrompt'
{
    printf 'sdk_build=%s\nlitert_commit=%s\nlitert_lm_commit=%s\n' "$sdk_build" "$lite_rt_commit" "$lite_rt_lm_commit"
    for patch in "${patches[@]}"; do
        sha256sum "$repo/patches/$patch.patch"
    done
} > "$native/build-provenance.txt"
(cd "$native" && sha256sum -- *.so > SHA256SUMS)
echo "LiteRT QAIRT $sdk_version inputs: $native"
