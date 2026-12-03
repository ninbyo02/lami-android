# Source and dependency provenance

The research runners, GPU kernels and adaptations are part of the LAMI repository under its Apache License 2.0. A copy is in `LICENSE`.

`bf16_body/source/` preserves the CPU comparison source, including the BFDOT2/tile2 headers, from the repository snapshot used for the recorded measurements. The source hashes and original locations are retained in `PROVENANCE.json`. The snapshot's `XXHASH_LICENSE.txt` is retained with it; the XXH3 dependency is supplied through ExecuTorch's external flatcc/hash include directory.

GGML and ExecuTorch are external build dependencies. Their source or libraries are not vendored here; license texts are retained in `licenses/GGML_LICENSE` (MIT, from the supplied llama.cpp checkout) and `licenses/EXECUTORCH_LICENSE` (BSD license from the pinned ExecuTorch source). GGML quantized implementations are linked as part of the existing CPU runtime, but the measured CPU path selects BFDOT2 with quantization disabled.

The resident GPU runner uses the public LiteRT 2.3 C API from an explicitly supplied SDK. The generated header shim is derived from that SDK's build-config template; generated files remain in the caller's output directory. No LiteRT runtime, SDK source or proprietary device library is bundled.

The custom OpenCL runner uses externally supplied Khronos OpenCL declarations at build time and dynamically opens the device-provided library at runtime. No OpenCL implementation or headers are bundled.

Model weights and voice data are not included. Callers must supply the checkpoint and fixture bundle used in their authorized development context. Evidence files retain hashes and historical source paths solely for reproducibility.
