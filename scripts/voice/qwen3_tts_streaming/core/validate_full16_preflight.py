"""Functional streaming/native-head parity against the actual LLM phrases and the known K8 failure regression."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import sys
import threading
import time
import wave

os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")
ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "decoder"))

import numpy as np
from incremental_decoder import IncrementalDecoder
from streaming_tts import StreamingTts, TtsConfig, TtsCancelled


def digest(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write_wav(path, values):
    with wave.open(str(path), "wb") as stream:
        stream.setnchannels(1)
        stream.setsampwidth(2)
        stream.setframerate(24000)
        stream.writeframes(np.rint(values * 32767).astype("<i2").tobytes())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--baseline", type=Path,
                        default=ROOT / "core/full16-reference")
    parser.add_argument("--library", type=Path,
                        default=ROOT / "native/host/liblami_cp_host.so")
    parser.add_argument("--head-backend", choices=("native", "numpy"), default="native")
    args = parser.parse_args()
    if args.output_dir.exists():
        parser.error("Use a fresh output directory")
    reference = json.loads((args.baseline / "report.json").read_text())
    texts = reference["fixture_texts"]
    args.output_dir.mkdir(parents=True)
    config = TtsConfig(library=str(args.library), head_backend=args.head_backend, codebooks=16, decoder_batch_frames=8, first_decoder_batch_frames=2)
    results = []
    with StreamingTts(config, lambda eager: IncrementalDecoder(eager, codebooks=16)) as model:
        for index, text in enumerate(texts):
            chunks = []
            events = []
            codec_callbacks = []
            with (args.output_dir / f"case-{index}-events.jsonl").open("w") as log:
                def event(value):
                    events.append(value)
                    log.write(json.dumps(value, ensure_ascii=False) + "\n")
                    log.flush()
                result = model.generate(text, chunks.append, on_codec_frame=codec_callbacks.append,
                                        on_event=event)
            codes = np.asarray(result["codes"], dtype=np.int64)
            prior_codes = np.load(args.baseline / "audio" / f"case-{index}-codes.npy")
            same_codes = bool(np.array_equal(codes, prior_codes))
            if not np.array_equal(codes, np.asarray(codec_callbacks)):
                raise RuntimeError("Codec callback changed or lost frames")
            np.save(args.output_dir / f"case-{index}-codes.npy", codes)
            streamed = np.concatenate(chunks)
            np.save(args.output_dir / f"case-{index}-streamed.f32.npy", streamed)
            full = model.decode_full(codes)
            delta = streamed.astype(np.float64) - full.astype(np.float64)
            if streamed.shape != full.shape:
                raise RuntimeError("Streaming/full decoder shape mismatch")
            write_wav(args.output_dir / f"case-{index}-streamed.wav", streamed)
            write_wav(args.output_dir / f"case-{index}-full.wav", full)
            streamed_pcm = np.rint(streamed * 32767).astype("<i2")
            full_pcm = np.rint(full * 32767).astype("<i2")
            with wave.open(str(args.baseline / "audio" / f"case-{index}.wav")) as stream:
                prior_pcm = np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2")
            cuts = np.cumsum([len(chunk) for chunk in chunks])[:-1]
            near_seams = np.concatenate(
                [delta[max(0, int(cut)-16):min(len(delta), int(cut)+16)] for cut in cuts]
            ) if len(cuts) else delta
            result.pop("codes")
            result.update(
                codes_identical_to_previous=same_codes,
                codec_callbacks_identical=True, actual_pcm_chunks=len(chunks),
                pcm_callback_samples=[len(chunk) for chunk in chunks],
                pcm_callback_lengths_valid=bool(sum(map(len, chunks)) == len(codes) * 1920),
                stream_vs_full_max_abs=float(np.max(np.abs(delta))),
                stream_vs_full_rms=float(np.sqrt(np.mean(delta * delta))),
                stream_vs_full_pcm16_max_abs=int(np.max(np.abs(
                    streamed_pcm.astype(np.int32) - full_pcm.astype(np.int32)))),
                stream_vs_previous_pcm16_max_abs=int(np.max(np.abs(
                    streamed_pcm.astype(np.int32) - prior_pcm.astype(np.int32)))) if same_codes else None,
                full_vs_previous_pcm16_max_abs=int(np.max(np.abs(
                    full_pcm.astype(np.int32) - prior_pcm.astype(np.int32)))) if same_codes else None,
                stream_vs_full_seam_max_abs=float(np.max(np.abs(near_seams))),
                peak=float(np.max(np.abs(streamed))), all_finite=bool(np.isfinite(streamed).all()),
                decoder_statistics=model.decoder.statistics())
            results.append(result)
            if result["stream_vs_full_pcm16_max_abs"] > 1:
                raise RuntimeError("Full16 streaming waveform exceeded one PCM16 unit difference")
            print(json.dumps(dict(index=index, text=text, codes_identical=same_codes,
                                  pcm_before_eos=result["pcm_before_eos"],
                                  first_delivery_ms=(result["first_pcm_emitted_ns"]-result["started_ns"])/1e6,
                                  elapsed_ms=result["elapsed_ms"],
                                  pcm16_max_error=result["stream_vs_full_pcm16_max_abs"]),
                             ensure_ascii=False), flush=True)
            if not same_codes:
                raise RuntimeError("Generation code parity failed; do not benchmark this candidate")

        cancellation = dict(scope="Not repeated here; shared queue lifecycle already has actual-model and unit cancellation tests")
        report = dict(
            status="passed", scope="PC functional streaming and native-head parity; no playback device or LLM",
            kernel=config.kernel, head_backend=config.head_backend, tts_config=config.__dict__,
            library_sha256=digest(args.library), source_sha256=digest(Path(__file__).with_name("streaming_tts.py")),
            decoder_sha256=digest(ROOT / "decoder/incremental_decoder.py"),
            baseline_report_sha256=digest(args.baseline / "report.json"),
            codebooks=16, frames_limit=128, preflight_fixture="Actual four LLM sentences plus unchanged failed short-clause regression",
            model_load_ms=model.load_ms, cases=results, cancellation=cancellation,
            all_codes_identical=all(row["codes_identical_to_previous"] for row in results),
            all_pcm_before_eos=all(row["pcm_before_eos"] for row in results),
            max_pcm16_error=max(row["stream_vs_full_pcm16_max_abs"] for row in results),
            limits=["No model speed claims under potentially concurrent functional checks.",
                    "PCM callback acceptance is not acoustic playback onset.",
                    "Floating-point waveform differences are measured separately from exact code parity."])
        (args.output_dir / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        print(json.dumps(dict(status="passed", output=str(args.output_dir),
                              all_codes_identical=report["all_codes_identical"],
                              all_pcm_before_eos=report["all_pcm_before_eos"],
                              max_pcm16_error=report["max_pcm16_error"],
                              codebooks=16)),
              flush=True)


if __name__ == "__main__":
    main()
