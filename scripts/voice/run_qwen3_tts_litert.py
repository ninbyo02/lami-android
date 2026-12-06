#!/usr/bin/env python3
"""Run the trained LAMI CustomVoice frontend and Qwen3-TTS models on host LiteRT."""

import argparse
import hashlib
from importlib.metadata import version
import json
import math
from pathlib import Path
import time
import unicodedata
import wave

from ai_edge_litert.interpreter import Interpreter
import numpy as np
from transformers import AutoTokenizer


SAMPLES_PER_FRAME = 1920
SAMPLE_RATE = 24000


class JavaRandom:
    def __init__(self, seed):
        self.state = (seed ^ 0x5DEECE66D) & ((1 << 48) - 1)

    def bits(self, count):
        self.state = (self.state * 0x5DEECE66D + 0xB) & ((1 << 48) - 1)
        return self.state >> (48 - count)

    def next_double(self):
        return ((self.bits(26) << 27) + self.bits(27)) / (1 << 53)


def project_head(weights, hidden):
    return np.cumsum(weights * hidden, axis=1, dtype=np.float32)[:, -1].copy()


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def choose(logits, rng, allow_eos=False, repeated=()):
    for token in repeated:
        value = logits[token]
        logits[token] = value * np.float32(1.05) if value < 0 else value / np.float32(1.05)
    allowed = [*range(2048), 2150] if allow_eos else range(2048)
    top = sorted(allowed, key=lambda token: (-float(logits[token]), token))[:50]
    peak = float(logits[top[0]]) / 0.9
    weights = [math.exp(float(logits[token]) / 0.9 - peak) for token in top]
    target = rng.next_double() * sum(weights)
    cumulative = 0.0
    for token, weight in zip(top, weights):
        cumulative += weight
        if target < cumulative:
            return token
    return top[-1]


def open_runner(path, threads, signature=None):
    model = Interpreter(model_path=str(path), num_threads=threads)
    return model.get_signature_runner(signature)


def decoder_cache(runner):
    return {name: np.zeros(details["shape"], np.float32)
            for name, details in runner.get_input_details().items() if name.startswith("kv_cache_")}


def talker_prefill_inputs(prefix, prefill_size, cache_size):
    if not 2 <= len(prefix) <= prefill_size:
        raise ValueError(f"GPU Talker prefill accepts up to {prefill_size} text positions")
    # Keep the last position for the decode signature, which returns logits.
    active = len(prefix) - 1
    embeddings = np.zeros((1, prefill_size, 1024), np.float32)
    embeddings[0, :active] = prefix[:active]
    positions = np.arange(prefill_size, dtype=np.int32)
    slots = np.arange(cache_size, dtype=np.int32)
    mask = np.where(slots[None, :] <= positions[:, None], np.float32(0), np.float32(-1e9))[None, None]
    return embeddings, positions, mask


class Talker:
    def __init__(self, model, threads):
        self.runner = open_runner(model, threads, "decode")
        self.cache = decoder_cache(self.runner)
        self.mask = np.full(self.runner.get_input_details()["mask"]["shape"], -1e9, np.float32)

    def step(self, embedding, position):
        self.mask[..., position] = 0
        result = self.runner(embeddings=embedding.reshape(1, 1, 1024),
                             input_pos=np.array([position], np.int32), mask=self.mask, **self.cache)
        # The converted talker packs [3072 logits | 1024 approximate identity projection].
        # Keep the original LAMI head and feed the packed hidden slice into it and the predictor.
        hidden = result.pop("logits").reshape(-1)[3072:]
        self.cache = result
        if hidden.shape != (1024,) or not np.isfinite(hidden).all():
            raise ValueError("Invalid talker hidden state")
        return hidden

    def prime(self, prefill):
        for position, row in enumerate(prefill):
            hidden = self.step(row, position)
        return hidden


class TalkerSignature:
    def __init__(self, interpreter, compiled, name):
        self.run = interpreter.get_signature_runner(name)
        self.inputs = self.run.get_input_details()
        self.outputs = self.run.get_output_details()
        self.cache = {key: np.zeros(item["shape"], item["dtype"]) for key, item in self.inputs.items()
                      if key.startswith("kv_cache_")}
        if set(self.cache) != set(self.outputs) - {"logits"}:
            raise ValueError(f"{name}: input and output KV names differ")
        if set(self.inputs) != set(self.cache) | {"embeddings", "input_pos", "mask"}:
            raise ValueError(f"{name}: unexpected model inputs")
        self.compiled = compiled
        self.name = name
        if compiled is not None:
            self.input_buffers = {key: compiled.create_input_buffer_by_name(name, key) for key in self.inputs}
            self.output_buffers = {key: compiled.create_output_buffer_by_name(name, key) for key in self.outputs}

    def __call__(self, embeddings, positions, mask, cache):
        inputs = dict(embeddings=embeddings, input_pos=positions, mask=mask, **cache)
        if self.compiled is None:
            return self.run(**inputs)
        for key, value in inputs.items():
            self.input_buffers[key].write(value)
        self.compiled.run_by_name(self.name, self.input_buffers, self.output_buffers)
        return {key: self.output_buffers[key].read(int(np.prod(item["shape"])), item["dtype"]).reshape(item["shape"])
                for key, item in self.outputs.items()}

    def resident_prefill(self, embeddings, positions, mask):
        if set(self.outputs) != set(self.cache):
            raise ValueError("Resident prefill requires the prefill signature")
        inputs = dict(embeddings=embeddings, input_pos=positions, mask=mask, **self.cache)
        for key, value in inputs.items():
            self.input_buffers[key].write(value)
        self.compiled.run_by_name(self.name, self.input_buffers, self.output_buffers)
        return self.output_buffers.copy()

    def resident_decode(self, embeddings, positions, mask, previous):
        if "logits" not in self.outputs:
            raise ValueError("Resident feedback requires the decode signature")
        for key, value in zip(("embeddings", "input_pos", "mask"), (embeddings, positions, mask), strict=True):
            self.input_buffers[key].write(value)
        inputs = self.input_buffers.copy()
        for key, value in previous.items():
            if isinstance(value, np.ndarray):
                inputs[key].write(value)
            else:
                inputs[key] = value
        self.compiled.run_by_name(self.name, inputs, self.output_buffers)
        logits = self.output_buffers["logits"].read(4096, np.float32)
        next_cache = {key: self.output_buffers[key] for key in self.cache}
        for key in self.cache:
            self.output_buffers[key], self.input_buffers[key] = self.input_buffers[key], self.output_buffers[key]
        return logits, next_cache


class GpuTalker:
    """Runs the converted Talker with ping-pong GPU KV buffers."""

    def __init__(self, path, threads):
        from ai_edge_litert.compiled_model import CompiledModel, CpuOptions, GpuOptions, HardwareAccelerator, Options

        options = Options(hardware_accelerators=HardwareAccelerator.GPU,
                          cpu_options=CpuOptions(num_threads=threads), gpu_options=GpuOptions(enforce_f32=True))
        self.model = CompiledModel.from_file(str(path), options=options)
        if not self.model.is_fully_accelerated():
            raise RuntimeError("LiteRT did not fully delegate the Talker to GPU")
        interpreter = Interpreter(model_path=str(path), num_threads=threads)
        self.prefill = TalkerSignature(interpreter, self.model, "prefill_32")
        self.decode = TalkerSignature(interpreter, self.model, "decode")
        self.mask = np.full(self.decode.inputs["mask"]["shape"], -1e9, np.float32)
        self.cache = self.decode.cache

    def prime(self, prefill):
        size = int(self.prefill.inputs["embeddings"]["shape"][1])
        active = len(prefill) - 1
        inputs = talker_prefill_inputs(prefill, size, self.mask.shape[-1])
        self.cache = self.prefill.resident_prefill(*inputs)
        self.mask[..., :active] = 0
        return self.step(prefill[-1], active)

    def step(self, embedding, position):
        self.mask[..., position] = 0
        packed, self.cache = self.decode.resident_decode(
            embedding.reshape(1, 1, 1024), np.asarray([position], np.int32), self.mask, self.cache)
        hidden = packed[3072:]
        if hidden.shape != (1024,) or not np.isfinite(hidden).all():
            raise ValueError("Invalid Talker hidden state")
        return hidden


class Predictor:
    def __init__(self, model, threads):
        self.runner = open_runner(model, threads)
        self.initial = decoder_cache(self.runner)
        self.reset()

    def reset(self):
        self.cache = self.initial
        self.mask = np.full((1, 1, 1, 32), -1e9, np.float32)

    def step(self, embedding, position):
        self.mask[..., position] = 0
        result = self.runner(embeddings=embedding.reshape(1, 1, 1024),
                             input_ids=np.array([position], np.int32), mask=self.mask, **self.cache)
        hidden = result.pop("hidden").reshape(-1)
        self.cache = result
        if hidden.shape != (1024,) or not np.isfinite(hidden).all():
            raise ValueError("Invalid predictor hidden state")
        return hidden


class ExplicitPredictor:
    """Explicit Code Predictor with recurrent LiteRT buffer bindings."""

    def __init__(self, path, threads, backend, rotary):
        from ai_edge_litert.compiled_model import CompiledModel, CpuOptions, GpuOptions, HardwareAccelerator, Options

        self.rotary = rotary
        gpu = backend != "cpu"
        options = Options(hardware_accelerators=HardwareAccelerator.GPU if gpu else HardwareAccelerator.CPU,
                          cpu_options=CpuOptions(num_threads=threads),
                          gpu_options=GpuOptions(enforce_f32=backend == "gpu-fp32") if gpu else None)
        self.model = CompiledModel.from_file(str(path), options=options)
        if gpu and not self.model.is_fully_accelerated():
            raise RuntimeError("LiteRT did not fully delegate the Code Predictor to GPU")
        self.signature, = self.model.get_signature_list()
        spec = self.model.get_signature_list()[self.signature]
        self.inputs = {name: self.model.create_input_buffer_by_name(self.signature, name) for name in spec["inputs"]}
        self.outputs = {name: self.model.create_output_buffer_by_name(self.signature, name) for name in spec["outputs"]}
        self.cache_names = [name for name in self.inputs if name.startswith("kv_cache_")]
        self.scratch = {name: self.model.create_output_buffer_by_name(self.signature, name) for name in self.cache_names}
        self.zero = np.zeros((1, 8, 32, 128), np.float32)
        self.write_mask = np.zeros((1, 1, 32, 1), np.float32)

    def reset(self):
        self.mask = np.full((1, 1, 1, 32), -1e9, np.float32)
        self.write_mask.fill(0)
        for name in self.cache_names:
            self.inputs[name].write(self.zero)
        self.previous = self.inputs

    def step(self, embedding, position):
        self.mask[..., position] = 0
        if position:
            self.write_mask[0, 0, position - 1, 0] = 0
        self.write_mask[0, 0, position, 0] = 1
        for name, value in {
            "embeddings": embedding.reshape(1, 1, 1024),
            "cosine": np.asarray(self.rotary["rope_cos"][position], np.float32).reshape(1, 1, 1, 128),
            "sine": np.asarray(self.rotary["rope_sin"][position], np.float32).reshape(1, 1, 1, 128),
            "mask": self.mask, "write_mask": self.write_mask,
        }.items():
            self.inputs[name].write(value)
        inputs = {**self.inputs, **{name: self.previous[name] for name in self.cache_names}}
        outputs = self.outputs if position % 2 == 0 else {"hidden": self.outputs["hidden"], **self.scratch}
        self.model.run_by_name(self.signature, inputs, outputs)
        hidden = outputs["hidden"].read(1024, np.float32)
        if not np.isfinite(hidden).all():
            raise ValueError("Invalid Code Predictor hidden state")
        self.previous = outputs
        return hidden


def load_tables(bundle):
    def table(name, rows):
        return np.memmap(bundle / f"{name}.f32", dtype="<f4", mode="r", shape=(rows, 1024))

    return (
        table("text_frontend/projected-text", 151936), table("main.embedding", 3072),
        table("main.head", 3072), [table(f"cp.head.{i}", 2048) for i in range(15)],
        [table(f"cp.embedding.{i}", 2048) for i in range(15)],
    )


def prepare_text(tokenizer, text, projected, embedding):
    if not text.strip() or "<|" in text:
        raise ValueError("Enter speech text without special-token syntax")
    text = unicodedata.normalize("NFC", text)
    ids = tokenizer.encode(f"<|im_start|>assistant\n{text}<|im_end|>\n<|im_start|>assistant\n")
    pad, bos, eos = (projected[token] for token in (151671, 151672, 151673))
    tags = (2154, 2156, 2058, 2157, 3000, 2148)
    prefill = [projected[token] for token in ids[:3]]
    prefill += [(bos if i == len(tags) - 1 else pad) + embedding[token] for i, token in enumerate(tags)]
    prefill += [projected[token] + embedding[2148] for token in ids[3:-5]]
    return [*prefill, eos + embedding[2148], pad + embedding[2149]], pad


def decode_waveform(runner, frames):
    codes = np.array(frames, dtype=np.int32).T
    input_name = next(iter(runner.get_input_details()))
    output_name = next(iter(runner.get_output_details()))
    pieces = []
    start = 0
    while start < len(frames):
        context = min(25, start)
        end = min(start + 64 - context, len(frames))
        padded = np.zeros((1, 16, 64), np.int32)
        padded[0, :, :end - start + context] = codes[:, start - context:end]
        waveform = runner(**{input_name: padded})[output_name].reshape(-1)
        if waveform.size != 64 * SAMPLES_PER_FRAME:
            raise ValueError("Invalid LiteRT codec waveform length")
        pieces.append(waveform[context * SAMPLES_PER_FRAME:(end - start + context) * SAMPLES_PER_FRAME])
        start = end
    pcm = np.concatenate(pieces)
    if not np.isfinite(pcm).all() or not 1e-5 < np.abs(pcm).max() <= 1:
        raise ValueError("Invalid LiteRT PCM")
    return pcm


def run(args):
    begin = time.perf_counter()
    projected, embedding, main_head, predictor_heads, predictor_embeddings = load_tables(args.bundle)
    tokenizer = AutoTokenizer.from_pretrained(args.bundle / "text_frontend", local_files_only=True)
    prefill, pad = prepare_text(tokenizer, args.text, projected, embedding)
    if len(prefill) + args.max_frames >= 256:
        raise ValueError("Text and frame bound exceed the 256-position talker cache")
    talker = (Talker(args.talker, args.threads) if args.talker_backend == "cpu"
              else GpuTalker(args.talker, args.threads))
    if args.predictor_backend == "legacy-cpu":
        predictor = Predictor(args.predictor, args.threads)
    else:
        rotary = json.loads((args.bundle / "voice-text-bundle.json").read_text())
        predictor = ExplicitPredictor(args.predictor, args.threads, args.predictor_backend, rotary)
    decoder = open_runner(args.decoder, args.threads)
    rng = JavaRandom(42)
    initialized = time.perf_counter()
    hidden = talker.prime(prefill)
    prefilled = time.perf_counter()
    frames = []
    predictor_seconds = 0.0
    seen = set()
    eos = False
    for frame in range(args.max_frames):
        main_token = choose(project_head(main_head, hidden), rng, allow_eos=frame >= 2, repeated=seen)
        if main_token == 2150:
            eos = True
            break
        seen.add(main_token)
        row = [main_token]
        summed = embedding[main_token].copy()
        predictor_started = time.perf_counter()
        predictor.reset()
        predictor.step(hidden, 0)
        candidate = predictor.step(summed, 1)
        for group, head in enumerate(predictor_heads):
            token = choose(project_head(head, candidate), rng)
            row.append(token)
            residual = predictor_embeddings[group][token]
            summed += residual
            if group < 14:
                candidate = predictor.step(residual, group + 2)
        predictor_seconds += time.perf_counter() - predictor_started
        frames.append(row)
        if (frame + 1) % 10 == 0:
            print(f"generated {frame + 1} codec frames", flush=True)
        hidden = talker.step(summed + pad, len(prefill) + frame)
    generated = time.perf_counter()
    pcm = decode_waveform(decoder, frames) if eos else None
    decoded = time.perf_counter()
    if pcm is not None:
        with wave.open(str(args.wav), "wb") as file:
            file.setnchannels(1)
            file.setsampwidth(2)
            file.setframerate(SAMPLE_RATE)
            file.writeframes(np.rint(pcm * 32767).astype("<i2").tobytes())
    report = {
        "scope": "Host LiteRT, trained LAMI CustomVoice; CPU waveform decoder",
        "talker_backend": args.talker_backend,
        "predictor_backend": args.predictor_backend,
        "text": args.text, "threads": args.threads, "prefill_positions": len(prefill),
        "litert_version": version("ai-edge-litert"),
        "models_sha256": {name: sha256(getattr(args, name)) for name in ("talker", "predictor", "decoder")},
        "frames": len(frames), "eos": eos,
        "codes_sha256": hashlib.sha256(np.array(frames, dtype="<i8").tobytes()).hexdigest(),
        "audio_duration_seconds": len(pcm) / SAMPLE_RATE if pcm is not None else None,
        "initialization_ms": (initialized - begin) * 1000, "prefill_ms": (prefilled - initialized) * 1000,
        "generation_ms": (generated - prefilled) * 1000, "waveform_decode_ms": (decoded - generated) * 1000,
        "predictor_and_sampling_ms": predictor_seconds * 1000,
        "total_ms": (decoded - begin) * 1000,
        "audio_written": str(args.wav) if pcm is not None else None,
    }
    args.report.write_text(json.dumps(report, indent=2, ensure_ascii=False) + "\n")
    print(json.dumps(report, ensure_ascii=False), flush=True)
    if not eos:
        raise SystemExit("Natural EOS was not reached; waveform withheld")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("bundle", "talker", "predictor", "decoder", "wav", "report"):
        parser.add_argument(f"--{name}", required=True, type=Path)
    parser.add_argument("--text", required=True)
    parser.add_argument("--threads", type=int, default=2)
    parser.add_argument("--talker-backend", choices=("cpu", "gpu-fp32"), default="cpu")
    parser.add_argument("--predictor-backend", choices=("legacy-cpu", "cpu", "gpu-fp32", "gpu-fp16"), default="legacy-cpu")
    parser.add_argument("--max-frames", type=int, default=128)
    args = parser.parse_args()
    if args.threads < 1 or args.max_frames < 2 or args.wav.exists() or args.report.exists():
        parser.error("Invalid thread/frame count or output already exists")
    run(args)


if __name__ == "__main__":
    main()
