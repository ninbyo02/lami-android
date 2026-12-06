# Optional process-isolated PCM sender

Use `--pulse-process` with `run_benchmark.py` to select `pulse_null_process.PulseNullSink`. The existing `--pulse-null` threaded path remains available for comparison. The two options are mutually exclusive. Both target an owned PulseAudio/PipeWire null sink, preserve the default sink, and emit no speaker audio.

The proxy accepts the existing constructor, mutable `origin_ns` before PCM submission, `put`, `end_input`, `drain`, `cancel`, and `report` APIs. A fresh child interpreter owns the current Pulse sink, its 2-second bounded PCM queue, `pacat`, and callback timestamps. The child loads no model. Each parent request contains at most 50 ms PCM and waits for an acceptance ACK; there is no parent PCM feeder thread. JSON/hex framing carries 192 kB/s for the tested mono FP32 24 kHz audio (96 kB/s PCM). A separate parent control watcher forwards cancellation, including while no PCM RPC is active.

Callbacks run outside the RPC lock. Cancellation and callback failures clean up the child and its owned process group. Before creating the null sink, the child announces its unique sink name; the parent can unload only that exact owned module if the child fails. Normal drain preserves accepted-frame accounting and returns child timestamps unchanged. Timing is comparable across these processes because they share the host monotonic clock.

Validation completed:

- 13 model-free unit tests passed in 1.344 seconds. They cover exact PCM hash and sample counts, bounded queue backpressure, origin propagation, child timestamps, cancellation during blocked acceptance, idle cancellation, repeated cancellation, child/init failures, abrupt helper death with its own descendant, callback-triggered cancellation, callback errors, a 1 MiB final report, fragmented framing, and oversized frames.
- A controlled 600 ms parent GIL hold with the same pre-generated 1.4-second sine PCM caused **565.0 ms internal silence in the threaded sender and 0 ms in the process sender**, measured independently from actual owned-null-sink monitor PCM captured by `parec`. See `../results/process-gil-monitor-recovery.json` and its SHA256-identified raw captures.
- The first smoke's callback-receipt duration gate was invalid: the threaded log reader was also blocked, so a real interruption appeared as only about 2 ms between received log lines. That failed report is retained at `../results/process-gil-smoke.json`.
- The first monitor attempt used an unsupported `parec --dont-move` option and failed before capture. The next attempt completed both captures, then hit NumPy-bool JSON serialization. Its PCM was analyzed offline without another audio run; the recovery report describes this explicitly. The conversion now uses Python `float` before producing report booleans.

Reproduction, when no measured model workload is running:

```sh
cd /mnt/cache/lami-tts-stream-20261116/bench
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python -m unittest -v test_pulse_null_process
OPENBLAS_NUM_THREADS=1 /home/sato/.local/share/lami-executorch-1.4/bin/python test_pulse_process_gil.py --output /path/to/new-smoke.json
```

Limits: this helper keeps already-generated PCM flowing during parent GIL holds. It cannot fix a producer slower than playback. Null-sink callbacks are child stderr receipt times, not exact server/acoustic onset. The monitor capture is actual audio-server output, not speaker recording. Parent callbacks receive preserved timestamps later, typically on the next RPC. The control watcher also needs the parent GIL to observe a new threading.Event; explicit cancellation is forwarded when Python can run. The 2-second bound covers the child application PCM queue; one writer piece, socket/pipe/server buffers and the benchmark's retained PCM/event archives are additional. Responses have an explicit 4 MiB cap; excessively long event reports fail rather than silently truncate. The real LLM/TTS benchmarks determine the remaining generation-related gaps.
