# Standard GPU OpenCL runtime

## QAIRT 2.50.40

Standard Debug と NPU 有効の Standard Release は、公式 QAIRT `2.50.40.260831` の
QNN ライブラリと、同じ SDK で再ビルドした LiteRT-LM 0.11.0 を使います。
次のコマンドが出力する `native` ディレクトリを APK ビルドに渡します。

```bash
bash scripts/rebuild_qairt250_standard_native_stack.sh /path/to/qairt250-build
./gradlew -Plami.standardQairtNativeDir=/path/to/qairt250-build/sources.XXXXXXXX/native :app:assembleStandardDebug
```

Gradle は同梱ライブラリのハッシュと QNN の構成を APK で照合します。
`QAIRT_SDK_ROOT` または `lami.standardQairtSdkDir` で SDK の場所を指定できます。

## Previous QAIRT 2.44 build

The previous StandardDebug device build used the combined OpenCL and NPU runtime pinned in `config/standard_gpu_npu_runtime.json`. These commands describe that source revision.

Stage the already validated 13-library NPU inputs in `app/src/customBuildExperimentDebug/jniLibs/arm64-v8a`, then run:

```sh
python3 scripts/stage_standard_gpu_opencl.py --native-dir app/src/customBuildExperimentDebug/jniLibs/arm64-v8a --artifact /absolute/path/to/verified-candidate.apk
./gradlew assembleStandardDebug
```

The artifact can also be the pinned `libLiteRtOpenClAccelerator.so`. Its bytes must match the manifest; an arbitrary same-name library is rejected. This reproduces the binary inputs, not a build from upstream source. The reference APK hash records the experimentally validated provenance; library hashes are the acceptance criteria.

Gradle validates the complete input set, excludes competing arm64 ClGl/Gpu providers, preserves native bytes and validates the final APK. No post-build APK modification is needed. The verified runtime selects the existing incremental callback path instead of the forced blocking GPU path. Other runtimes retain their previous routing.

`-Plami.allowMissingQairt244Jni=true` is still a non-NPU CI smoke build, with the new runtime disabled. It must not be installed as the daily NPU app. StandardRelease remains unchanged by default; an explicitly enabled NPU Release candidate also uses the pinned runtime and requires separate device qualification. `-Plami.standardGpuOpenClEnabled=false` permits controlled comparison with the previous configuration.

Runtime changes require updating the manifest only after coherent GPU/NPU qualification. Do not replace individual hashes to make a failing validation pass.

The device review records the validated arm64 routing. [Normal GPU recovery](reviews/2026-09-12-standard-gpu-recovery.md)
