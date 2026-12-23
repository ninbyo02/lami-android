# Experimental Rust Ozaki2 Android integration

Companion: https://github.com/ninbyo02/lami-ozaki2/pull/12
The existing Drive exact decimal CPU computation can use Rust's bounded
signed-i16 CRT grid in explicitly enabled standardDebug builds. Exact input
scaling is retained; values outside the grid, missing or wrong CPU JNI results
continue through the original BigInteger CRT. Existing HTP verification is unchanged.

Build the local CPU artifact in lami-ozaki2:
`bash prototype/snapdragon_backend/build_rust_android.sh <output> <NDK>`
Then pass `-Plami.ozaki2RustArtifactDir=<output>` to the Android Gradle build.
Default and release builds do not include the JNI.

For the opt-in accelerator artifact, build:
`bash prototype/snapdragon_backend/build_rust_accel_android.sh <output> <NDK> <CL-headers> <QNN-include>`
Pass `-Plami.ozaki2RustArtifactDir=<output> -Plami.ozaki2RustAccelerators=true`.
The matching five app-owned ARM64 libraries are required; no vendor libraries
are accepted from that directory. For NPU, the existing standard QAIRT runtime
staging and pinned V79 context asset must also be enabled (the existing
`lami.ozaki2HtpContext` property). Match the app's QAIRT 2.50.40 headers.
The existing HTP path and default/release packaging remain independent.

Internal caller API:
`Ozaki2DotProduct.dotColumns(left, columns, exactGridBackend = Ozaki2RustAccelerators.gpu())`
or `Ozaki2RustAccelerators.npu(context)`. These are explicit APIs, not automatic
accelerator or UI selection. They return null on unsupported grid,
unavailable runtime, or mismatched result, never a disguised CPU result.
NPU is restricted to SM8750, ARM64, pinned context hash and app-local
V79 runtime, with exact compiled SDK build ID checked in native code.
Its private temporary context file is deleted after use. DSP search path
preparation preserves existing entries and runs only upon explicit NPU use.

Host-side validation: Rust CPU and R9700 OpenCL JNI end-to-end; Android ARM64
cross-linked CPU/GPU/NPU JNI, 16KiB ELF segments; Kotlin exact grid and explicit
failure tests against Android API 36. No Adreno/HTP real-device execution,
no speed/power estimate, no deployment, and no arbitrary floating-point guarantee.
