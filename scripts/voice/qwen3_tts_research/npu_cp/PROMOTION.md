# Source promotion and provenance

This directory preserves the resident QNN Code Predictor experiment from 2026-11-16. No model, SDK, DSP/runtime library, executable, or large fixture/output file is included. The source, explicit-path build/compile/driver tools, and small numerical/timing evidence are durable.

resident.cpp is byte-identical to the device-tested owned-metadata source (SHA256 18747f1aa1e617add5dcdaae0acb601435ed85ca39ecb8311645b4f4a9254a37). The tested executable SHA and external model/fixture identities remain in artifacts.json and evidence. Rebuilding relocated source can change executable hashes; the newly rebuilt executable has not been rerun on the phone during promotion.

All SDK, NDK, ONNX, context, runner, fixture, reference and output paths are CLI arguments. README examples use explicit placeholders. Absolute paths retained inside historical JSON evidence identify original inputs and are not executable defaults.

The direct resident probe completed 384 graph calls. The self-KV warm body/update median was 47.34 ms per 16-step frame, excluding CPU heads, sampling, embedding lookup, Talker and waveform. Its previous-code embeddings remain teacher fixtures.

An FP32 converter request did not produce a numerically FP32 HTP path: teacher-forced outputs were byte-identical to the previous FP16 vendor run. The old sampled-code agreement gate was not met. Neither this discrepancy nor the component speed proves the perceived speech quality or end-to-end real-time behavior.

The standalone SDK2.50 runner is not an application integration. Historical application libraries use QNN2.44 with overlapping SONAMEs; loading both versions into one process has not been validated. See evidence/runtime-collision-audit.json.

The parameterized resident build is host-validated. The generic compile_context.py wrapper is syntax-checked; the underlying host compile pipeline was executed and its context metadata preserved, but this wrapper was not rerun through every SDK stage during promotion. The portable driver retains the same native contract and safer local preflight/cleanup handling, but its relocated variant was not device-executed. Consult README_ja.md for exact commands and limitations.

Host rebuild validation also found byte-identical .text, .rodata, .data and .data.rel.ro sections against the original device-tested executables. This is documented in evidence/section-parity.json; it is not a new device timing run.
