#!/usr/bin/env python3
"""Decode fixed full-model codes with real RVQ prefix omission; no closed-loop CP skipping."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import time
import wave


DEFAULT_CHECKPOINT = Path("/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model/speech_tokenizer")


def digest(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--baseline", type=Path, default=Path(__file__).with_name("exact"))
    parser.add_argument("--checkpoint", type=Path, default=DEFAULT_CHECKPOINT)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--codebooks", type=int, nargs="+", default=[16, 8, 4])
    parser.add_argument("--threads", type=int, choices=range(1, 9), default=2)
    args = parser.parse_args()
    if args.output_dir.exists():
        parser.error("Use a new output directory")
    if len(set(args.codebooks)) != len(args.codebooks) or any(k not in (4, 8, 16) for k in args.codebooks):
        parser.error("Use distinct codebook counts selected from 16, 8, 4")
    if 16 not in args.codebooks:
        parser.error("Keep K16 eager decoding as the numerical reference")
    source = json.loads((args.baseline / "report.json").read_text())
    if source["host_validation"] != "passed":
        parser.error("Source generation must reach EOS on every fixed fixture")
    os.environ["HF_HUB_OFFLINE"] = "1"
    os.environ["TRANSFORMERS_OFFLINE"] = "1"
    os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")
    os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
    import numpy as np
    import torch
    from qwen_tts.core.tokenizer_12hz.modeling_qwen3_tts_tokenizer_v2 import Qwen3TTSTokenizerV2Model
    torch.set_num_threads(args.threads)
    torch.set_num_interop_threads(1)
    started = time.perf_counter()
    tokenizer = Qwen3TTSTokenizerV2Model.from_pretrained(
        str(args.checkpoint), local_files_only=True, dtype=torch.float32, attn_implementation="eager")
    decoder = tokenizer.decoder.eval()
    del tokenizer
    if decoder.config.num_quantizers != 16 or decoder.config.num_semantic_quantizers != 1:
        raise ValueError("Expected original 16-codebook tokenizer with one semantic codebook")
    loaded_seconds = time.perf_counter() - started
    args.output_dir.mkdir(parents=True)
    rows = []
    with torch.inference_mode():
        for count in args.codebooks:
            # Load all trained weights first. Change only the forward shape assertion.
            # Quantizer.decode iterates supplied acoustic codebooks; omitted books add nothing.
            decoder.config.num_quantizers = count
            directory = args.output_dir / f"k{count}"
            directory.mkdir()
            for index, text in enumerate(source["fixture_texts"]):
                path = args.baseline / "audio" / f"case-{index}-codes.npy"
                codes = np.load(path, allow_pickle=False)
                if codes.ndim != 2 or codes.shape[1] != 16 or len(codes) != source["cases"][index]["codec_frames"]:
                    raise ValueError("Expected all 16 original code groups on every source frame")
                prefix = np.ascontiguousarray(codes[:, :count])
                np.save(directory / f"case-{index}-codes.npy", prefix)
                tensor = torch.from_numpy(prefix.T.copy()).unsqueeze(0)
                begin = time.perf_counter()
                result = decoder(tensor).flatten().float()
                decode_seconds = time.perf_counter() - begin
                if result.numel() != len(codes) * 1920 or not torch.isfinite(result).all():
                    raise ValueError("Nonfinite or incorrect-length decoded waveform")
                if not 0 < float(result.abs().max()) <= 1:
                    raise ValueError("Silent or out-of-range decoded waveform")
                pcm = (result.numpy() * 32767).round().astype("<i2")
                wav_path = directory / f"case-{index}.wav"
                with wave.open(str(wav_path), "wb") as stream:
                    stream.setnchannels(1)
                    stream.setsampwidth(2)
                    stream.setframerate(24000)
                    stream.writeframes(pcm.tobytes())
                row = dict(index=index, text=text, codebooks=count, source_frames=len(codes),
                           source_eos_reached=source["cases"][index]["eos_reached"],
                           source_codes_sha256=digest(path), prefix_codes_sha256=digest(directory / f"case-{index}-codes.npy"),
                           wav_path=str(wav_path.resolve()), duration_seconds=len(pcm) / 24000,
                           samples=len(pcm), sample_rate=24000, all_finite=True,
                           pcm_peak=float(np.abs(pcm.astype(np.float64)).max() / 32768),
                           pcm_rms=float(np.sqrt(np.mean((pcm.astype(np.float64) / 32768) ** 2))),
                           pcm_limit_samples=int((np.abs(pcm.astype(np.int32)) >= 32767).sum()),
                           pcm_sha256=hashlib.sha256(pcm.tobytes()).hexdigest(),
                           eager_decode_seconds=decode_seconds)
                if count == 16:
                    with wave.open(str(args.baseline / "audio" / f"case-{index}.wav")) as stream:
                        prior = np.frombuffer(stream.readframes(stream.getnframes()), dtype="<i2")
                    if prior.shape != pcm.shape:
                        raise ValueError("Eager K16 and source PTE decoded lengths disagree")
                    delta = pcm.astype(np.float64) - prior.astype(np.float64)
                    row["k16_vs_source_pte_pcm_identical"] = bool(np.array_equal(prior, pcm))
                    row["k16_vs_source_pte_pcm16_max_abs_difference"] = float(np.abs(delta).max())
                    row["k16_vs_source_pte_pcm16_rms_difference"] = float(np.sqrt(np.mean(delta ** 2)))
                rows.append(row)
                print(json.dumps(row, ensure_ascii=False), flush=True)
    decoder.config.num_quantizers = 16
    report = dict(scope="Codec-only prefix ablation of saved full-feedback codes; no CP steps skipped",
                  fixture_texts=source["fixture_texts"], source_report=str((args.baseline / "report.json").resolve()),
                  source_report_sha256=digest(args.baseline / "report.json"),
                  checkpoint=str(args.checkpoint.resolve()),
                  checkpoint_config_sha256=digest(args.checkpoint / "config.json"),
                  checkpoint_weights_sha256=digest(args.checkpoint / "model.safetensors"),
                  decoder="Eager PyTorch FP32, direct whole-utterance forward, CPU",
                  threads=args.threads, codebooks=args.codebooks, model_load_seconds=loaded_seconds,
                  elapsed_seconds=time.perf_counter() - started, cases=rows,
                  limitations=["All Talker and CP codes were generated with 16 codebooks before this experiment.",
                               "EOS is inherited from full generation; prefix generation feedback was not exercised.",
                               "Decoder timing cannot establish full synthesis or device speedup.",
                               "Only original codebook contributions are omitted; no token-zero padding is used.",
                               "ASR/listening quality assessment is separate and pending."])
    (args.output_dir / "report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")


if __name__ == "__main__":
    main()
