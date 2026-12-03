# StudentTailMLP: Android device result

Both experimental models completed all device fixture checks. Phone execution is fast; voice quality and end-to-end real time are not established by this measurement.

| Original codebooks kept | Threads | Forward median (ms) | Checked median (ms) | Checked p95 (ms) | Checked max (ms) |
|---:|---:|---:|---:|---:|---:|
| 2 | 1 | 0.676 | 0.695 | 0.767 | 0.854 |
| 2 | 2 | 0.597 | 0.617 | 0.763 | 0.895 |
| 2 | 4 | 0.570 | 0.591 | 0.632 | 0.781 |
| 4 | 1 | 0.910 | 0.938 | 0.965 | 0.997 |
| 4 | 2 | 0.535 | 0.563 | 0.600 | 0.641 |
| 4 | 4 | 0.452 | 0.482 | 0.526 | 0.545 |

Checked roundtrip includes three input copies, inference, output copy, and finite scan; file IO is excluded. Each configuration has 16 fixture rows, 2 warmup rounds, and 5 timed rounds (80 samples). Models load in 17.4–23.1 ms in these runs.

All three thread settings produced byte-identical logits within each model. Keep2 matches all 224 source argmax decisions, max absolute error 1.1444e-5. Keep4 matches all 192 decisions, max error 1.2398e-5. No elements exceeded tolerance 0.001 + 0.0001 × abs(reference). These are student source-model comparisons, not comparisons with Qwen teacher.

The device remained at 80% battery and 33.0°C. Read-only shell snapshots showed UID2000, cpuset /, CPUs0–7. No scheduling, affinity, app, UI or settings changes were made. The same runner SHA was used for both models. Owned temporary directories were removed after successful collection.

Measurements use ordinary ADB shell execution with no concurrent LLM or waveform workload. They are short samples rather than sustained thermal tests; one-thread differences between model sizes should not be treated as a stable architecture ranking.

Evidence: device-summary.json, keep2-run1/, keep4-run1/, keep2-before.json, keep2-after.json, keep4-after.json. Model and fixture identities, executable identity, report details and output hashes are in device-summary.json.
