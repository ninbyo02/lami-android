# PC LLM + streaming TTS measurement

This driver reuses the existing bounded phrase/PCM coordinator and process-isolated silent Pulse sink. It performs actual requests to the already installed local Ollama service; it never replays saved tokens as concurrent LLM work. It does not install or alter Android voices.

Provide a JSON dictionary for `pc_stream.PcTtsConfig`, a new output directory, and explicit LLM placement:

```sh
OPENBLAS_NUM_THREADS=1 OMP_WAIT_POLICY=PASSIVE GOMP_SPINCOUNT=0 \
  /path/to/rocm/python run_pc_concurrent.py \
  --tts-config /path/to/student-config.json --output-dir /path/to/new-run \
  --llm-num-gpu 0 --llm-threads 2 --rounds 1
```

Use `--llm-num-gpu -1` for requested GPU placement. The selected model defaults to the locally installed `gemma3:4b`; no model is downloaded. Warmup and model load are separate from measured requests. Resident VRAM is inspected after warmup and before measurements; that snapshot is not per-token kernel profiling or proof of complete GPU offload. Keepalive is120s, without a global unload.

Default playback starts after480ms of PCM, has a2000ms capacity and2000ms startup deadline. Both the software clock and actual process-isolated Pulse null sink consume PCM and can impose backpressure. The default server is `unix:/run/user/1000/pulse/native` through the existing sink. `--software-only` explicitly omits audio-server evidence. No speakers are played and the default audio output is not changed.

Completion requires natural EOS, all16 codebooks, valid code IDs, nonempty finite mono FP32 PCM, and exact callback/codec sample conservation at24kHz. The callback checker can preserve/count finite sample excursions beyond[-1,1], but the current PC producer inherits a stricter pipeline guard and rejects them before delivery. The driver does not normalize or silently change the voice. Cancellation and cleanup failures cannot publish a successful final summary.

`report.json` and `events.jsonl` retain full evidence. Distinguish:

- Immediate-consumer TTS throughput, measured by the separate core benchmark.
- Source RTF in this driver, which includes input waits and bounded sink backpressure.
- First actual callback arrival, callback completion, and buffered playback start.
- Recovered software starvation and actual Pulse notifications.
- LLM client-request overlap with generation/playback, not a kernel-compute trace.

A completion pass is not a realtime, gap-free, low-latency or perceived-voice acceptance claim. Timestamp replay is only an optional explicitly labeled TTS-only control. PC measurements cannot establish smartphone performance.

Run the focused model-free checks with `python -m unittest -v test_pc_concurrent` in this directory using an environment with NumPy. They cover real runner logic with only inference/LLM boundaries mocked; they are not performance evidence.

Observed Ollama caveat: a num_gpu=-1 request immediately following CPU execution can reuse a CPU-resident runner. The placement guard rejects this before any measured case. The recorded GPU comparison succeeded after the owned120s keepalive expired naturally and /api/ps was empty; no global server unload or reconfiguration was used. Run GPU first or wait for natural expiry before requesting GPU after CPU.


## Original voice graph backend (2026-11-17)

The runner accepts `--tts-backend original-graph --tts-stream-priority high` with a teacher-mode config; high priority is rejected with the standard backend. Manifest sources include the actual factory and graph implementation. See [matched actual LLM/Pulse results and reproduction](../pc_quality/exact_cp/graph_experiment/INTEGRATION.md). Final public routing is unit-tested and the promoted wrapper has a real public synthesis smoke check. The two-round concurrent evidence was collected through its byte-identical isolated wrapper before flag promotion.


## Optional response-budget buffering and keepalive

`--startup-policy token-budget --llm-keep-alive-seconds 600` enables the tested conversation settings. Budgets below512tokens retain the requested startup reserve; budgets at/above512select at least960ms of PCM. Override with `--long-response-tokens` / `--long-startup-ms`. The policy uses requested budget, not actual answer length. Requested/effective settings are recorded separately. Fixed buffering and120s retention remain defaults. See [profile, full conversation results and limitations](../pc_latency/README.md).
