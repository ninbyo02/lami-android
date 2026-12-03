#!/usr/bin/env python3
"""Compare original HF CP with fixed15 original-weight loop, fixtures + full PCM."""
from __future__ import annotations
import argparse, dataclasses, hashlib, json, statistics, sys, time
from pathlib import Path
import numpy as np
import torch
from graph_books import GraphBookGenerator as FixedBookGenerator

def digest(tensor):
    return hashlib.sha256(tensor.cpu().numpy().tobytes()).hexdigest()

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--source-root", type=Path, required=True, help="pc_stream source directory")
    p.add_argument("--config", type=Path, required=True)
    p.add_argument("--output", type=Path, required=True)
    p.add_argument("--text", action="append", required=True)
    p.add_argument("--fixture-count", type=int, default=6)
    p.add_argument("--fixture-repeats", type=int, default=2)
    p.add_argument("--repeats", type=int, default=2)
    a = p.parse_args()
    a.output.mkdir(parents=True, exist_ok=False)
    sys.path.insert(0, str(a.source_root))
    from pc_streaming_tts import PcStreamingTts, PcTtsConfig
    import soundfile as sf
    config = dataclasses.replace(PcTtsConfig(**json.loads(a.config.read_text())), mode="teacher")
    receipt = {"schema": 1, "config": dataclasses.asdict(config), "passed": False,
               "runtime": {"torch": torch.__version__, "hip": torch.version.hip},
               "fixtures": [], "utterances": []}
    fixtures = []
    with PcStreamingTts(config) as tts:
        original = tts._original_cp
        fixed = FixedBookGenerator(tts.cp)
        def capture(*args, **kwargs):
            item = None
            if len(fixtures) < a.fixture_count:
                item = {"input": kwargs["inputs_embeds"].detach().cpu().clone(),
                        "kwargs": {k:v for k,v in kwargs.items() if k != "inputs_embeds"},
                        "rng_cpu_before": torch.get_rng_state(),
                        "rng_gpu_before": torch.cuda.get_rng_state(tts.device)}
            value = original(*args, **kwargs)
            if item is not None:
                item.update(codes=value.sequences.detach().cpu().clone(),
                            rng_cpu_after=torch.get_rng_state(),
                            rng_gpu_after=torch.cuda.get_rng_state(tts.device))
                fixtures.append(item)
            return value
        try:
            tts._original_cp = capture
            warm = tts.generate(a.text[0], lambda pcm: None)
            torch.save(fixtures, a.output / "fixtures.pt")
            receipt["warmup"] = {k:v for k,v in warm.items() if k != "codes"}
            for index, fixture in enumerate(fixtures):
                kwargs = dict(fixture["kwargs"], inputs_embeds=fixture["input"].to(tts.device))
                row = {"index": index, "runs": []}
                for rep in range(a.fixture_repeats):
                    for name, generate in (("original", original), ("masked_eager", fixed.fixed), ("graph15", fixed)):
                        torch.set_rng_state(fixture["rng_cpu_before"])
                        torch.cuda.set_rng_state(fixture["rng_gpu_before"], tts.device)
                        torch.cuda.synchronize(tts.device)
                        start = torch.cuda.Event(enable_timing=True)
                        end = torch.cuda.Event(enable_timing=True)
                        before = time.perf_counter()
                        start.record()
                        with torch.inference_mode():
                            result = generate(**kwargs)
                        end.record()
                        torch.cuda.synchronize(tts.device)
                        wall_ms = (time.perf_counter() - before) * 1000
                        same_codes = torch.equal(result.sequences.cpu(), fixture["codes"])
                        same_gpu_rng = torch.equal(torch.cuda.get_rng_state(tts.device), fixture["rng_gpu_after"])
                        same_cpu_rng = torch.equal(torch.get_rng_state(), fixture["rng_cpu_after"])
                        row["runs"].append(dict(mode=name, repeat=rep, wall_ms=wall_ms,
                            gpu_ms=start.elapsed_time(end), codes_match=same_codes,
                            gpu_rng_match=same_gpu_rng, cpu_rng_match=same_cpu_rng))
                        if not (same_codes and same_gpu_rng and same_cpu_rng):
                            raise AssertionError("Fixture code or RNG mismatch: " + str(row))
                receipt["fixtures"].append(row)
            receipt["cp_generation_config"] = fixed.last_contract
            receipt["graph_setup_ms"] = fixed.setup_ms
            receipt["graph_replays_after_fixtures"] = fixed.replays
            for text_index, text in enumerate(a.text):
                reference = None
                for rep in range(a.repeats):
                    for mode, generate in (("original", original), ("graph15", fixed)):
                        tts._original_cp = generate
                        chunks, callbacks = [], []
                        def receive(pcm):
                            callbacks.append(time.monotonic_ns())
                            chunks.append(pcm.copy())
                        result = tts.generate(text, receive)
                        audio = np.concatenate(chunks).astype("<f4")
                        result.update(candidate=mode, text_index=text_index, repeat=rep,
                                      pcm_sha256=hashlib.sha256(audio.tobytes()).hexdigest(),
                                      gpu_rng_sha256=digest(torch.cuda.get_rng_state(tts.device)),
                                      cpu_rng_sha256=digest(torch.get_rng_state()),
                                      audio_seconds=len(audio)/24000,
                                      rtf=result["elapsed_ms"]/(len(audio)/24),
                                      callback_ns=callbacks,
                                      callback_samples=[len(chunk) for chunk in chunks])
                        current = (result["codes"], result["gpu_rng_sha256"],
                                   result["cpu_rng_sha256"], result["pcm_sha256"])
                        if reference is None:
                            reference = current
                        result["codes_match_original"] = current[0] == reference[0]
                        result["rng_match_original"] = current[1:3] == reference[1:3]
                        result["pcm_match_original"] = current[3] == reference[3]
                        if not (result["codes_match_original"] and result["rng_match_original"] and result["pcm_match_original"]):
                            raise AssertionError("Full utterance code/RNG/PCM mismatch")
                        stem = f"text{text_index}-{mode}-{rep}"
                        if rep == 0:
                            sf.write(a.output / (stem + ".wav"), audio, 24000, subtype="FLOAT")
                        (a.output / (stem + ".json")).write_text(json.dumps(result, ensure_ascii=False, indent=2))
                        receipt["utterances"].append({k:v for k,v in result.items() if k not in ("codes",)})
                        print(json.dumps({k:result[k] for k in ("candidate","text_index","repeat","rtf","cp_host_ms","cp_gpu_ms","codec_frames","eos_reached","codes_match_original","pcm_match_original")}), flush=True)
            receipt["passed"] = True
        finally:
            tts._original_cp = original
            fixed.close()
            (a.output / "report.json").write_text(json.dumps(receipt, ensure_ascii=False, indent=2))
    print(json.dumps({"passed": receipt["passed"], "report": str(a.output/"report.json")}), flush=True)

if __name__ == "__main__":
    main()
