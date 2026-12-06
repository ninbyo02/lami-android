"""Reusable PC Q4 TTS (full16 default, K8 experimental) with bounded concurrent incremental waveform output.

The arithmetic and sampling order follow the previously validated full16/K8 adapters.
This module does not implement a playback device: on_pcm must enqueue promptly or
cooperatively observe cancellation. Timestamps use time.monotonic_ns().
"""
from __future__ import annotations

import ctypes
import hashlib
import json
import math
import os
from pathlib import Path
import queue
import threading
import time
import unicodedata
from dataclasses import dataclass
from typing import Callable

import numpy as np

SAMPLE_RATE = 24000
SAMPLES_PER_FRAME = 1920
SUPPORTED_CODEBOOKS = (8, 16)


class TtsCancelled(RuntimeError):
    pass


class TtsGenerationLimit(RuntimeError):
    pass


class JavaRandom:
    """java.util.Random sequence used by the Android sampler."""
    def __init__(self, seed=42):
        self.state = (seed ^ 0x5DEECE66D) & ((1 << 48) - 1)
        self.draws = 0

    def bits(self, count):
        self.state = (self.state * 0x5DEECE66D + 0xB) & ((1 << 48) - 1)
        return self.state >> (48 - count)

    def next_double(self):
        self.draws += 1
        return ((self.bits(26) << 27) + self.bits(27)) / float(1 << 53)


def _top_token_ids(logits, allowed):
    """Preselect top50; retain scalar sampling arithmetic and unusual-input behavior."""
    if allowed is None:
        token_ids = None
        values = logits
    elif type(allowed) in (list, tuple, range, np.ndarray):
        # Lists containing bools or custom integer objects can have different
        # scalar indexing semantics from an integer array. Leave those alone.
        if type(allowed) in (list, tuple):
            if len(allowed) <= 50 or not all(type(i) is int for i in allowed):
                return allowed
        token_ids = np.asarray(allowed)
        if (token_ids.ndim != 1 or not np.issubdtype(token_ids.dtype, np.integer)
                or token_ids.size <= 50):
            return allowed
        # Let the original scalar indexing raise for invalid indices, including
        # uint64 values that advanced indexing could otherwise reinterpret.
        if int(token_ids.min()) < -len(logits) or int(token_ids.max()) >= len(logits):
            return allowed
        values = logits[token_ids]
    else:
        return allowed
    if values.size <= 50:
        return range(len(logits)) if allowed is None else allowed

    # Dividing FP32 values by 0.9 as Python floats is strictly monotonic,
    # so partition before temperature scaling without changing the order.
    cutoff = np.partition(values, values.size - 50)[values.size - 50]
    above = np.flatnonzero(values > cutoff)
    tied = np.flatnonzero(values == cutoff)
    remaining = 50 - above.size
    if token_ids is not None:
        tied = tied[np.argsort(token_ids[tied], kind="stable")[:remaining]]
    else:
        tied = tied[:remaining]
    positions = np.concatenate((above, tied))
    if allowed is None:
        return (int(position) for position in positions)
    return (allowed[int(position)] for position in positions)


def sample_logits(logits, random, allowed=None, seen=()):
    logits = np.array(logits, dtype=np.float32, copy=True)
    if logits.ndim != 1 or not np.isfinite(logits).all():
        raise ValueError("Sampler requires finite one-dimensional logits")
    for token in seen:
        logits[token] = (logits[token] * np.float32(1.05) if logits[token] < 0
                         else logits[token] / np.float32(1.05))
    allowed = _top_token_ids(logits, allowed)
    candidates = sorted(((i, float(logits[i]) / 0.9) for i in allowed),
                        key=lambda item: (-item[1], item[0]))[:50]
    if not candidates:
        raise ValueError("No valid sampler tokens")
    peak = candidates[0][1]
    weights = [math.exp(score - peak) for _, score in candidates]
    target = random.next_double() * sum(weights)
    cumulative = 0.0
    for (token, _), weight in zip(candidates, weights):
        cumulative += weight
        if target < cumulative:
            return token
    return candidates[-1][0]


class StreamingPipeline:
    """One utterance's bounded producer/decoder handoff; decoder owns its state."""
    _END = object()

    def __init__(self, decoder, on_pcm, *, codebooks=8, batch_frames=2, first_batch_frames=None, queue_batches=4,
                 cancel_event=None, on_event=None, join_timeout=10.0):
        if codebooks not in SUPPORTED_CODEBOOKS:
            raise ValueError("codebooks must be 8 or 16")
        self.codebooks = codebooks
        if not 1 <= batch_frames <= 8 or not 1 <= queue_batches <= 32:
            raise ValueError("Invalid bounded streaming batch/queue configuration")
        if first_batch_frames is None:
            first_batch_frames = batch_frames
        if not 1 <= first_batch_frames <= 8:
            raise ValueError("Invalid first decoder batch size")
        self.first_batch_frames = first_batch_frames
        self.queued_batches = 0
        self.decoder = decoder
        self.on_pcm = on_pcm
        self.batch_frames = batch_frames
        self.cancel_event = cancel_event
        self.on_event = on_event
        self.join_timeout = join_timeout
        self.queue = queue.Queue(maxsize=queue_batches)
        self.stop = threading.Event()
        self.done = threading.Event()
        self.event_lock = threading.Lock()
        self.pending = []
        self.error = None
        self.frames = 0
        self.samples = 0
        self.chunks = 0
        self.queue_wait_ns = 0
        self.decoder_call_ms = []
        self.decoder_reset_ms = 0.0
        self.decoder_finish_ms = 0.0
        self.pcm_sink_ms = 0.0
        self.queue_high_water = 0
        self.first_pcm_ready_ns = None
        self.first_pcm_emitted_ns = None
        self.first_audible_pcm_ready_ns = None
        self.first_audible_pcm_emitted_ns = None
        self.last_pcm_ns = None
        self.closed = False
        self.abort_attempted = False
        self.thread = threading.Thread(target=self._worker, name="qwen-pcm-decoder", daemon=True)
        self.thread.start()

    def event(self, event, **fields):
        if self.on_event is not None:
            with self.event_lock:
                self.on_event(dict(event=event, monotonic_ns=time.monotonic_ns(), **fields))

    def check(self):
        if isinstance(self.error, TtsCancelled):
            raise self.error
        if self.error is not None:
            raise RuntimeError(f"Waveform worker failed: {self.error}") from self.error
        if self.stop.is_set() or (self.cancel_event is not None and self.cancel_event.is_set()):
            raise TtsCancelled("TTS streaming cancelled")

    def _put(self, item):
        started = time.monotonic_ns()
        try:
            while True:
                self.check()
                try:
                    self.queue.put(item, timeout=0.05)
                    self.queue_high_water = max(self.queue_high_water, self.queue.qsize())
                    return
                except queue.Full:
                    pass
        finally:
            self.queue_wait_ns += time.monotonic_ns() - started

    def push(self, frame):
        if self.closed:
            raise RuntimeError("Cannot append to a finished streaming pipeline")
        self.check()
        frame = np.asarray(frame)
        if frame.shape != (self.codebooks,) or not np.issubdtype(frame.dtype, np.integer):
            raise ValueError("Codec frame does not match configured codebook count")
        if np.any(frame < 0) or np.any(frame >= 2048):
            raise ValueError("Codec token outside vocabulary")
        self.pending.append(np.array(frame, dtype=np.int64, copy=True))
        self.frames += 1
        target = self.first_batch_frames if self.queued_batches == 0 else self.batch_frames
        if len(self.pending) == target:
            self._put(np.stack(self.pending))
            self.queued_batches += 1
            self.pending.clear()

    def _emit(self, pcm):
        self.check()
        pcm = np.asarray(pcm, dtype=np.float32)
        if pcm.ndim != 1 or not np.isfinite(pcm).all():
            raise ValueError("Decoder returned nonfinite or non-mono PCM")
        if pcm.size == 0:
            return
        if float(np.max(np.abs(pcm))) > 1.0:
            raise ValueError("Decoder PCM exceeds normalized audio range")
        pcm = np.array(pcm, copy=True)
        ready = time.monotonic_ns()
        audible = bool(np.any(np.abs(pcm) > 1e-5))
        if self.first_pcm_ready_ns is None:
            self.first_pcm_ready_ns = ready
        if self.first_audible_pcm_ready_ns is None and audible:
            self.first_audible_pcm_ready_ns = ready
        self.event("pcm_ready", chunk=self.chunks, samples=int(pcm.size),
                   sample_offset=self.samples)
        self.check()
        callback_started = time.monotonic_ns()
        self.on_pcm(pcm)
        self.last_pcm_ns = time.monotonic_ns()
        self.pcm_sink_ms += (self.last_pcm_ns - callback_started) / 1e6
        if self.first_pcm_emitted_ns is None:
            self.first_pcm_emitted_ns = self.last_pcm_ns
        if self.first_audible_pcm_emitted_ns is None and audible:
            self.first_audible_pcm_emitted_ns = self.last_pcm_ns
        self.samples += pcm.size
        self.chunks += 1
        self.event("pcm_emitted", chunk=self.chunks - 1, samples=int(pcm.size),
                   total_samples=int(self.samples))

    def _worker(self):
        try:
            self.check()
            self.event("decoder_reset_start")
            decoder_started = time.monotonic_ns()
            self.decoder.reset()
            self.decoder_reset_ms = (time.monotonic_ns() - decoder_started) / 1e6
            self.event("decoder_reset_done")
            while True:
                self.check()
                try:
                    batch = self.queue.get(timeout=0.05)
                except queue.Empty:
                    continue
                if batch is self._END:
                    decoder_started = time.monotonic_ns()
                    tail = self.decoder.finish()
                    self.decoder_finish_ms = (time.monotonic_ns() - decoder_started) / 1e6
                    self._emit(tail)
                    return
                self.event("waveform_batch_start", frames=int(batch.shape[0]))
                decoder_started = time.monotonic_ns()
                pcm = self.decoder.append(batch)
                decoder_ms = (time.monotonic_ns() - decoder_started) / 1e6
                self.decoder_call_ms.append(decoder_ms)
                self.event("waveform_batch_done", frames=int(batch.shape[0]), decoder_ms=decoder_ms)
                self._emit(pcm)
        except BaseException as failure:
            self.error = failure
            self.stop.set()
        finally:
            self.done.set()

    def finish(self):
        if self.closed:
            raise RuntimeError("Streaming pipeline already finished")
        try:
            if self.pending:
                self._put(np.stack(self.pending))
                self.pending.clear()
            self._put(self._END)
            self.closed = True
            while not self.done.wait(0.05):
                self.check()
            self.thread.join()
            self.check()
            expected = self.frames * SAMPLES_PER_FRAME
            if self.samples != expected:
                raise RuntimeError(f"PCM sample count mismatch: {self.samples} != {expected}")
            return self.report()
        except BaseException:
            self.abort()
            raise

    def abort(self):
        if self.abort_attempted:
            if self.thread.is_alive():
                raise RuntimeError("Waveform callback still has not stopped; TTS instance cannot be reused")
            return
        self.abort_attempted = True
        self.closed = True
        self.stop.set()
        self.pending.clear()
        while True:
            try:
                self.queue.get_nowait()
            except queue.Empty:
                break
        self.thread.join(timeout=self.join_timeout)
        if self.thread.is_alive():
            raise RuntimeError("Waveform callback did not stop cooperatively; TTS instance cannot be reused")

    def report(self):
        return dict(pcm_samples=int(self.samples), pcm_chunks=self.chunks,
                    duration_seconds=self.samples / SAMPLE_RATE,
                    first_pcm_ns=self.first_pcm_emitted_ns,
                    first_pcm_ready_ns=self.first_pcm_ready_ns,
                    first_pcm_emitted_ns=self.first_pcm_emitted_ns,
                    first_audible_pcm_ns=self.first_audible_pcm_emitted_ns,
                    first_audible_pcm_ready_ns=self.first_audible_pcm_ready_ns,
                    first_audible_pcm_emitted_ns=self.first_audible_pcm_emitted_ns,
                    last_pcm_ns=self.last_pcm_ns, codec_queue_wait_ms=self.queue_wait_ns / 1e6,
                    codec_queue_high_water=self.queue_high_water,
                    waveform_append_calls=len(self.decoder_call_ms),
                    waveform_append_ms=sum(self.decoder_call_ms),
                    waveform_reset_ms=self.decoder_reset_ms,
                    waveform_finish_ms=self.decoder_finish_ms, pcm_sink_ms=self.pcm_sink_ms)


@dataclass
class TtsConfig:
    bundle: str = "/home/sato/project/lami-android-voice-dataset/releases/prepared-hai-android-v1"
    checkpoint: str = "/home/sato/project/lami-android-voice-dataset/releases/lami-cute-0.6b-partial-v1-rc1/model"
    predictor: str = "/mnt/cache/lami-qwen-bf16-20261114/cp-bf16-storage-fp32.pte"
    library: str = "/mnt/cache/lami-cp-dot-20261116/host/liblami_cp_host.so"
    quant_cache_dir: str | None = "/mnt/cache/lami-cp-dot-20261116/q4-weight-cache"
    kernel: str = "q4_k"
    codebooks: int = 16
    head_backend: str = "numpy"
    talker_library: str | None = None
    talker_small_model: str | None = None
    talker_middle_model: str | None = None
    talker_prefix_cache: bool = True
    talker_cache_mode: str = "slot"
    delegate_threads: int = 1
    projection_threads: int = 4
    torch_threads: int = 2
    executorch_threads: int = 2
    max_frames: int = 128
    decoder_batch_frames: int = 2
    first_decoder_batch_frames: int = 2
    codec_queue_batches: int = 4
    verify_bundle_hashes: bool = True
    join_timeout: float = 10.0
    seed: int = 42


class NativePredictor:
    def __init__(self, library, config, cosine, sine):
        self.library = library
        self.pointer = ctypes.POINTER(ctypes.c_float)
        library.lami_cp_open.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.c_int, ctypes.c_char_p]
        library.lami_cp_open.restype = ctypes.c_void_p
        library.lami_cp_open_cached.argtypes = [
            ctypes.c_char_p, ctypes.c_int, ctypes.c_int, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_int]
        library.lami_cp_open_cached.restype = ctypes.c_void_p
        library.lami_cp_step.argtypes = [ctypes.c_void_p, self.pointer, self.pointer, self.pointer,
                                         ctypes.c_int, self.pointer, self.pointer, self.pointer]
        library.lami_cp_step.restype = ctypes.c_int
        library.lami_cp_last_error.argtypes = []
        library.lami_cp_last_error.restype = ctypes.c_char_p
        library.lami_cp_close.argtypes = [ctypes.c_void_p]
        library.lami_cp_close.restype = None
        parameters = (str(Path(config.predictor).resolve()).encode(), config.delegate_threads,
                      config.projection_threads, config.kernel.encode())
        self.handle = (library.lami_cp_open_cached(
            *parameters, str(Path(config.quant_cache_dir).resolve()).encode(), 1)
            if config.quant_cache_dir else library.lami_cp_open(*parameters))
        if not self.handle:
            raise RuntimeError(self.error())
        self.cosine = [np.ascontiguousarray(row, dtype=np.float32) for row in cosine[:16]]
        self.sine = [np.ascontiguousarray(row, dtype=np.float32) for row in sine[:16]]
        self.outputs = [np.empty(1024, np.float32), np.empty(5120, np.float32), np.empty(5120, np.float32)]
        self.calls = []

    def error(self):
        value = self.library.lami_cp_last_error()
        return value.decode(errors="replace") if value else "Native Code Predictor failed"

    def step(self, hidden, position):
        hidden = np.ascontiguousarray(hidden, dtype=np.float32).reshape(-1)
        if hidden.shape != (1024,) or not 0 <= position < 16:
            raise ValueError("Invalid native CP step")
        values = [hidden, self.cosine[position], self.sine[position]]
        started = time.monotonic_ns()
        status = self.library.lami_cp_step(
            self.handle, *(value.ctypes.data_as(self.pointer) for value in values), position,
            *(value.ctypes.data_as(self.pointer) for value in self.outputs))
        self.calls.append((time.monotonic_ns() - started) / 1e6)
        if status != 0:
            raise RuntimeError(self.error())
        if not all(np.isfinite(value).all() for value in self.outputs):
            raise RuntimeError("Nonfinite native Code Predictor output")
        return self.outputs[0].copy()

    def close(self):
        if self.handle:
            self.library.lami_cp_close(self.handle)
            self.handle = None


class StreamingTts:
    """Loaded, serial-use model session; waveform work overlaps its codec generation."""
    def __init__(self, config: TtsConfig, decoder_factory: Callable):
        if config.codebooks not in SUPPORTED_CODEBOOKS:
            raise ValueError("codebooks must be 8 or 16")
        if config.head_backend not in ("numpy", "native"):
            raise ValueError("head_backend must be numpy or native")
        if config.talker_cache_mode not in ("slot", "audit", "full"):
            raise ValueError("talker_cache_mode must be slot, audit or full")
        if not 1 <= config.max_frames <= 240:
            raise ValueError("max_frames must be in 1..240")
        for key in ("delegate_threads", "projection_threads", "torch_threads", "executorch_threads"):
            if not 1 <= getattr(config, key) <= 8:
                raise ValueError(f"Invalid {key}")
        self.config = config
        self.guard = threading.Lock()
        self.closed = False
        self.poisoned = False
        self.stalled_pipeline = None
        self.cp = None
        self.decoder = None
        self.native_talkers = []
        self.active_talker = None
        self._talker_identity = None
        self._talker_prefix_rows = None
        self._talker_prefix_identity = None
        self.talker_prefix_hits = 0
        self.talker_prefix_hits_total = 0
        self.talker_grows = []
        os.environ["HF_HUB_OFFLINE"] = "1"
        os.environ["TRANSFORMERS_OFFLINE"] = "1"
        os.environ.setdefault("OPENBLAS_NUM_THREADS", "1")
        os.environ.setdefault("TOKENIZERS_PARALLELISM", "false")
        import torch
        if config.talker_library is None:
            from executorch.runtime import Runtime
            from executorch.extension.pybindings import portable_lib
        from transformers import AutoTokenizer
        from qwen_tts.core.tokenizer_12hz.modeling_qwen3_tts_tokenizer_v2 import Qwen3TTSTokenizerV2Model
        self.torch = torch
        torch.set_num_threads(config.torch_threads)
        # Inter-op must be set only before any parallel Torch work. Existing embedding
        # hosts may have already initialized it; do not mutate a live global executor.
        try:
            torch.set_num_interop_threads(1)
        except RuntimeError:
            if torch.get_num_interop_threads() != 1:
                raise RuntimeError("Initialize Torch inter-op threads to 1 before constructing StreamingTts")
        if config.talker_library is None:
            portable_lib._unsafe_reset_threadpool(config.executorch_threads)
        started = time.monotonic_ns()
        root = Path(config.bundle)
        self.manifest = json.loads((root / "voice-text-bundle.json").read_text())
        if config.verify_bundle_hashes:
            for name, expected in self.manifest["sha256"].items():
                with (root / name).open("rb") as stream:
                    if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
                        raise ValueError(f"Bundle hash mismatch: {name}")
        def matrix(name, rows):
            return np.memmap(root / (name + ".f32"), dtype="<f4", mode="r", shape=(rows, 1024))
        self.main_head = matrix("main.head", 3072)
        self.embedding = matrix("main.embedding", 3072)
        self.projected = matrix("text_frontend/projected-text", 151936)
        self.heads = [matrix(f"cp.head.{i}", 2048) for i in range(config.codebooks - 1)]
        self.embeddings = [matrix(f"cp.embedding.{i}", 2048) for i in range(config.codebooks - 1)]
        self.tokenizer = AutoTokenizer.from_pretrained(root / "text_frontend", local_files_only=True)
        main_program = self.manifest.get("main_program", "stateless-28-int4-cache256-et14.pte")
        if main_program not in self.manifest["sha256"] or Path(main_program).name != main_program:
            raise ValueError("Invalid Talker program name")
        self.main_program = self.main_method = None
        self.k = self.v = None
        self.main_inputs = []
        self.main_calls = []
        self.head_calls = []
        try:
            if config.talker_library is not None:
                self._load_native_talkers(root / main_program)
            else:
                self.main_program = Runtime.get().load_program(root / main_program)
                self.main_method = self.main_program.load_method("forward")
                self.k = torch.zeros(28, 1, 8, 256, 128)
                self.v = torch.zeros_like(self.k)
                self.main_inputs = []
                for position in range(256):
                    c = torch.tensor(self.manifest["rope_cos"][position]).repeat(3).reshape(3, 1, 1, 128)
                    s = torch.tensor(self.manifest["rope_sin"][position]).repeat(3).reshape(3, 1, 1, 128)
                    mask = torch.tensor([0.0 if i <= position else -1e9 for i in range(256)]).reshape(1, 1, 1, -1)
                    self.main_inputs.append((c, s, mask, torch.tensor([position])))
            self.library = ctypes.CDLL(str(Path(config.library).resolve()), mode=ctypes.RTLD_LOCAL)
            self.cp = NativePredictor(self.library, config,
                                      self.manifest["rope_cos"], self.manifest["rope_sin"])
            self.packed_heads = {}
            if config.head_backend == "native":
                if not hasattr(self.library, "lami_cp_score_head"):
                    raise RuntimeError("Native head scoring was requested but the library lacks lami_cp_score_head")
                pointer = ctypes.POINTER(ctypes.c_float)
                self.library.lami_cp_score_head.argtypes = [pointer, ctypes.c_int, pointer, pointer]
                self.library.lami_cp_score_head.restype = ctypes.c_int
                for weights in [self.main_head] + self.heads:
                    if not np.isfinite(weights).all():
                        raise ValueError("Native scoring requires finite head weights")
                    rows = weights.shape[0]
                    self.packed_heads[id(weights)] = np.ascontiguousarray(
                        weights.reshape(rows // 4, 4, 1024).transpose(0, 2, 1))
            tokenizer_model = Qwen3TTSTokenizerV2Model.from_pretrained(
                str(Path(config.checkpoint) / "speech_tokenizer"), local_files_only=True,
                dtype=torch.float32, attn_implementation="eager")
            self.eager_decoder = tokenizer_model.decoder.eval()
            del tokenizer_model
            if self.eager_decoder.config.num_quantizers != 16:
                raise ValueError("Expected the original full16 tokenizer weights")
            self.eager_decoder.config.num_quantizers = config.codebooks
            self.decoder = decoder_factory(self.eager_decoder)
            if getattr(self.decoder, "codebooks", config.codebooks) != config.codebooks:
                raise ValueError("Decoder factory codebook count does not match TtsConfig")
        except BaseException as failure:
            try:
                self._close_loaded_resources()
            except BaseException as close_failure:
                failure.add_note(f"Cleanup also failed: {close_failure}")
            raise
        self.load_ms = (time.monotonic_ns() - started) / 1e6

    def _load_native_talkers(self, main_model):
        from native_talker import NativeTalker
        if self.native_talkers:
            raise RuntimeError("Native Talker sessions are already loaded")
        small = self.config.talker_small_model or (
            Path(self.config.bundle) / "stateless-28-int4-cache64-et14.pte")
        models = [(small, 64)]
        if self.config.talker_middle_model is not None:
            models.append((self.config.talker_middle_model, 128))
        models.append((main_model, 256))
        for model, expected_capacity in models:
            talker = NativeTalker(
                self.config.talker_library, model, self.manifest["rope_cos"],
                self.manifest["rope_sin"], threads=self.config.executorch_threads,
                cache_mode=self.config.talker_cache_mode)
            self.native_talkers.append(talker)
            if talker.capacity != expected_capacity:
                raise ValueError(f"Expected native Talker capacity {expected_capacity}")
        self.active_talker = self.native_talkers[0]
        # The adapter owns read-only RoPE arrays and pins the loaded model hash.
        # This immutable identity binds a cached prefix to these exact sessions.
        self._talker_identity = tuple(
            (id(talker), talker.model_path, talker.model_sha256, talker.capacity,
             talker.cosine.tobytes(), talker.sine.tobytes())
            for talker in self.native_talkers)

    def _reset_talker(self):
        self.talker_prefix_hits = 0
        self.talker_grows.clear()
        if self.native_talkers:
            self.active_talker = self.native_talkers[0]
            self.active_talker.reset()
            # grow_from clears the complete larger destination before copying,
            # so inactive larger sessions need no redundant reset here.
        else:
            self.k.zero_()
            self.v.zero_()

    def _prefill_talker(self, prefill, pipeline):
        start = 0
        cache_prefix = (bool(self.native_talkers) and self.config.talker_prefix_cache
                        and len(prefill) > 9)
        prefix_rows = None
        if cache_prefix:
            prefix_rows = tuple(np.ascontiguousarray(row, dtype=np.float32).tobytes()
                                for row in prefill[:9])
            if (self._talker_prefix_rows == prefix_rows
                    and self._talker_prefix_identity == self._talker_identity):
                pipeline.check()
                self.active_talker.restore_prefix()
                start = 9
                self.talker_prefix_hits = 1
                self.talker_prefix_hits_total += 1
                pipeline.event("talker_prefix_restored", tokens=9)
        for position in range(start, len(prefill)):
            pipeline.check()
            hidden = self._main_step(prefill[position], position)
            if cache_prefix and position == 8:
                self.active_talker.save_prefix(9)
                self._talker_prefix_rows = prefix_rows
                self._talker_prefix_identity = self._talker_identity
        return hidden

    def _talker_report(self):
        return dict(
            talker_backend="native" if self.native_talkers else "python_et",
            talker_cache_mode=self.config.talker_cache_mode if self.native_talkers else "full",
            talker_capacities=[talker.capacity for talker in self.native_talkers] or [256],
            talker_active_capacity=(self.active_talker.capacity if self.native_talkers else 256),
            talker_prefix_hits=self.talker_prefix_hits,
            talker_prefix_hits_total=self.talker_prefix_hits_total,
            talker_grows=len(self.talker_grows),
            talker_grow_transitions=list(self.talker_grows))

    def _close_loaded_resources(self):
        errors = []
        resources = [getattr(self, "cp", None)]
        resources += list(getattr(self, "native_talkers", ()))
        resources.append(getattr(self, "decoder", None))
        for resource in resources:
            if resource is not None and hasattr(resource, "close"):
                try:
                    resource.close()
                except BaseException as failure:
                    errors.append(failure)
        if errors:
            raise errors[0]

    def _main_step(self, hidden, position):
        if self.native_talkers:
            started = time.monotonic_ns()
            if position == self.active_talker.capacity:
                previous = self.active_talker
                larger = next((talker for talker in self.native_talkers
                               if talker.capacity > previous.capacity), None)
                if larger is None:
                    raise ValueError("Talker position exceeds loaded capacities")
                larger.grow_from(previous)
                self.active_talker = larger
                self.talker_grows.append(dict(position=position,
                                              source=previous.capacity, target=larger.capacity))
            result = self.active_talker.step(hidden, position)
            self.main_calls.append((time.monotonic_ns() - started) / 1e6)
        else:
            torch = self.torch
            c, s, mask, pos = self.main_inputs[position]
            started = time.monotonic_ns()
            h, k, v = self.main_method.execute((
                torch.from_numpy(np.array(hidden, dtype=np.float32)).reshape(1, 1, 1024),
                self.k, self.v, c, s, mask, pos))
            self.main_calls.append((time.monotonic_ns() - started) / 1e6)
            self.k, self.v = k.clone(), v.clone()
            result = h.flatten().numpy().copy()
        if not np.isfinite(result).all():
            raise RuntimeError("Nonfinite Talker output")
        return result

    def _score(self, weights, hidden):
        started = time.monotonic_ns()
        try:
            if self.config.head_backend == "numpy":
                return np.cumsum(weights * hidden[None, :], axis=1, dtype=np.float32)[:, -1].copy()
            pointer = ctypes.POINTER(ctypes.c_float)
            hidden = np.ascontiguousarray(hidden, dtype=np.float32)
            packed = self.packed_heads[id(weights)]
            scores = np.empty(weights.shape[0], dtype=np.float32)
            status = self.library.lami_cp_score_head(
                packed.ctypes.data_as(pointer), scores.size,
                hidden.ctypes.data_as(pointer), scores.ctypes.data_as(pointer))
            if status != 0:
                raise RuntimeError(self.cp.error())
            return scores
        finally:
            self.head_calls.append((time.monotonic_ns() - started) / 1e6)

    def generate(self, text, on_pcm, *, on_codec_frame=None, cancel_event=None, on_event=None):
        if not self.guard.acquire(blocking=False):
            raise RuntimeError("StreamingTts does not permit concurrent utterances on one session")
        pipeline = None
        started = time.monotonic_ns()
        main_start = head_start = cp_start = 0
        frames = []
        try:
            if self.closed or self.poisoned:
                raise RuntimeError("TTS session is closed or unusable")
            if not isinstance(text, str) or not text.strip():
                raise ValueError("TTS requires nonempty text")
            # Per-utterance histories stay bounded across a long-lived session.
            # The session guard prevents resetting counters used by another call.
            self.main_calls.clear()
            self.head_calls.clear()
            if self.cp is not None:
                self.cp.calls.clear()
            text = unicodedata.normalize("NFC", text)
            if on_event is not None:
                on_event(dict(event="utterance_start", monotonic_ns=time.monotonic_ns(), text=text))
            pipeline = StreamingPipeline(
                self.decoder, on_pcm, codebooks=self.config.codebooks,
                batch_frames=self.config.decoder_batch_frames,
                first_batch_frames=self.config.first_decoder_batch_frames,
                queue_batches=self.config.codec_queue_batches, cancel_event=cancel_event,
                on_event=on_event, join_timeout=self.config.join_timeout)
            random = JavaRandom(self.config.seed)
            ids = self.tokenizer.encode(
                f"<|im_start|>assistant\n{text}<|im_end|>\n<|im_start|>assistant\n")
            pad, bos, eos = (self.projected[i] for i in (151671, 151672, 151673))
            tags = [2154, 2156, 2058, 2157, 3000, 2148, 2149]
            prefill = [self.projected[i].copy() for i in ids[:3]]
            prefill += [(bos if j == len(tags) - 2 else pad) + self.embedding[i]
                        for j, i in enumerate(tags[:-1])]
            prefill += [self.projected[i] + self.embedding[2148] for i in ids[3:-5]]
            prefill += [eos + self.embedding[2148], pad + self.embedding[2149]]
            if len(prefill) >= 256:
                raise ValueError("Phrase leaves no Talker generation capacity; split it earlier")
            finished = False
            with self.torch.inference_mode():
                self._reset_talker()
                pipeline.event("prefill_start", tokens=len(prefill))
                hidden = self._prefill_talker(prefill, pipeline)
                pipeline.event("prefill_done", tokens=len(prefill))
                seen = set()
                for frame in range(min(self.config.max_frames, 256 - len(prefill))):
                    pipeline.check()
                    allowed = list(range(2048)) + ([2150] if frame >= 2 else [])
                    token = sample_logits(self._score(self.main_head, hidden), random, allowed, seen)
                    if token == 2150:
                        finished = True
                        break
                    seen.add(token)
                    row = [token]
                    last = self.embedding[token]
                    summed = last.copy()
                    self.cp.step(hidden, 0)
                    cp_hidden = self.cp.step(last, 1)
                    for group in range(self.config.codebooks - 1):
                        pipeline.check()
                        residual = sample_logits(self._score(self.heads[group], cp_hidden), random)
                        row.append(residual)
                        summed += self.embeddings[group][residual]
                        if group < self.config.codebooks - 2:
                            cp_hidden = self.cp.step(self.embeddings[group][residual], group + 2)
                    for _ in range(16 - self.config.codebooks):
                        random.next_double()
                    value = np.array(row, dtype=np.int64)
                    frames.append(value)
                    pipeline.event("codec_frame", index=frame, frame_count=frame + 1)
                    if on_codec_frame is not None:
                        on_codec_frame(value.copy())
                    pipeline.push(value)
                    if frame < 255 - len(prefill):
                        hidden = self._main_step(summed + pad, len(prefill) + frame)
                if random.draws != len(frames) * 16 + int(finished):
                    raise RuntimeError("Sampler draw count mismatch")
                if len(self.cp.calls) - cp_start != len(frames) * self.config.codebooks:
                    raise RuntimeError("Predictor call count mismatch")
                if not finished:
                    pipeline.event("generation_limit", frames=len(frames))
                    raise TtsGenerationLimit("Phrase did not reach EOS; already emitted PCM is incomplete")
                codec_eos = time.monotonic_ns()
                pipeline.event("codec_eos", frames=len(frames), draws=random.draws)
                pcm_report = pipeline.finish()
            completed = time.monotonic_ns()
            return dict(text=text, eos_reached=True, codebooks=self.config.codebooks, codec_frames=len(frames),
                        codes=np.stack(frames).tolist(), rng_draws=random.draws,
                        cp_calls=len(self.cp.calls) - cp_start,
                        native_cp_ms=sum(self.cp.calls[cp_start:]),
                        talker_ms=sum(self.main_calls[main_start:]),
                        talker_calls=len(self.main_calls) - main_start,
                        head_score_ms=sum(self.head_calls[head_start:]),
                        head_score_calls=len(self.head_calls) - head_start,
                        head_backend=self.config.head_backend, kernel=self.config.kernel,
                        prefill_tokens=len(prefill), started_ns=started, codec_eos_ns=codec_eos,
                        completed_ns=completed, elapsed_ms=(completed - started) / 1e6,
                        pcm_before_eos=(pcm_report["first_pcm_ns"] is not None
                                        and pcm_report["first_pcm_ns"] < codec_eos),
                        **self._talker_report(), **pcm_report)
        except BaseException:
            if pipeline is not None:
                try:
                    pipeline.abort()
                finally:
                    if pipeline.thread.is_alive():
                        self.poisoned = True
                        self.stalled_pipeline = pipeline
            raise
        finally:
            self.guard.release()

    def decode_full(self, codes):
        """Serial numerical reference only; never used by streaming generation."""
        if not self.guard.acquire(blocking=False):
            raise RuntimeError("Full decoder reference cannot run during streaming generation")
        try:
            if self.closed or self.poisoned:
                raise RuntimeError("TTS session is closed or unusable")
            torch = self.torch
            codes = np.asarray(codes, dtype=np.int64)
            if codes.ndim != 2 or codes.shape[1] != self.config.codebooks:
                raise ValueError("Full decoder expects frames x configured codebooks")
            with torch.inference_mode():
                return self.eager_decoder(torch.from_numpy(codes.T.copy()).unsqueeze(0)).flatten().numpy().copy()
        finally:
            self.guard.release()

    def close(self):
        if not self.guard.acquire(blocking=False):
            raise RuntimeError("Cancel/join active generation before closing its native session")
        try:
            if self.stalled_pipeline is not None and self.stalled_pipeline.thread.is_alive():
                raise RuntimeError("A waveform callback is still active; release/join it before closing")
            if not self.closed:
                self._close_loaded_resources()
                self.closed = True
        finally:
            self.guard.release()

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()
