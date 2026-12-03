# TinyTailGRU: full Android chain measurement

The standalone Android runner completed init plus all 14 sequential GRU steps, feeding each returned state into the following step. This is an actual full-chain measurement, not a single-step estimate.

| Threads | Forward calls sum median (ms) | Checked chain median (ms) | Checked p95 (ms) | Checked max (ms) |
|---:|---:|---:|---:|---:|
| 1 | 2.203 | 2.251 | 2.641 | 2.787 |
| 2 | 1.370 | 1.422 | 1.796 | 1.815 |
| 4 | 1.085 | 1.136 | 1.455 | 2.115 |

Checked chain includes initialization, 14 model calls, all input/output copies, state feedback, output shape checks, and finite-value checks. File IO and reference comparisons are outside timed regions. Each configuration uses 16 fixture rows, 2 warmup rounds and 5 timed rounds (80 full chains). All 15 models load in 43.8–44.5 ms; first checked chains take 2.05–2.71 ms.

All 224 source-model argmax decisions match at every thread count. Maximum logit absolute error is 4.292e-6 and state error is 6.348e-6; no elements exceed 0.001 + 0.0001 × abs(reference). Both logits and states are byte-identical across thread settings.

Battery was 80%, temperature 33.0°C, Thermal Status 0 before and after. Read-only shell snapshots showed UID2000, cpuset /, CPUs0–7. No affinity, scheduling, app or UI changes occurred; the owned device directory was removed.

The previous-code embeddings are teacher fixtures. Sampling, embedding lookup, original kept codebooks, Talker, waveform, audio output, and simultaneous LLM execution are excluded. The result establishes deployment speed and source numerical parity; it does not establish free-running voice quality or TTS real time.

The 15 PTEs total 58,083,840 bytes. Every PTE was checked against the exporter manifest before device use. Compound model identity: 03c86e929e6a1d0c82a42119a854aa17c1e3a0ee76c6b244871ef1115b254c77. The exact hash scheme and each model/fixture/source/executable identity are in device-summary.json.

Evidence: keep2-run1/ contains raw logits and states, per-thread reports/logs, contexts, and receipt. Build commands and pinned ET1.4 archive source revision are in build-receipt.json.
