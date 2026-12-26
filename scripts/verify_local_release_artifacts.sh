#!/usr/bin/env bash
# Match the Standard Release packaging gate in the manual Android CI workflow.
set -euo pipefail

python3 scripts/prepare_android_release.py check-unsigned

report_dir=app/build/reports/release-artifacts
mkdir -p "$report_dir"
mapfile -t apks < <(find app/build/outputs/apk/standard/release -type f -name '*.apk' | sort)
mapfile -t bundles < <(find app/build/outputs/bundle/standardRelease -type f -name '*.aab' | sort)
(( ${#apks[@]} == 1 && ${#bundles[@]} == 1 ))
apk=${apks[0]}
bundle=${bundles[0]}
python3 scripts/verify_manifest_processes.py "$apk" --code-mode release
scripts/tests/test_standard_release_npu_packaging.sh "$apk" disabled
scripts/tests/test_standard_release_npu_packaging.sh "$bundle" disabled
sdk_dir=${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Set ANDROID_HOME}}
"$sdk_dir/build-tools/36.0.0/zipalign" -c -P 16 -v 4 "$apk" > "$report_dir/zipalign-16k.txt"
sha256sum "$apk" "$bundle" > "$report_dir/sha256sums.txt"
stat -c '%s bytes %n' "$apk" "$bundle" > "$report_dir/artifact-sizes.txt"
unzip -l "$apk" | awk '$4 ~ /^lib\// && $4 ~ /\.so$/ {split($4,a,"/"); bytes[a[2]]+=$1; files[a[2]]++} END {for (abi in bytes) printf "%s files=%d uncompressed_bytes=%d\n", abi, files[abi], bytes[abi]}' | sort > "$report_dir/native-library-inventory.txt"
cat "$report_dir/sha256sums.txt" "$report_dir/native-library-inventory.txt"
