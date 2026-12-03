"""Experimental original-prefix/GRU tradeoff; unchanged production PC engine."""
from __future__ import annotations
import sys, threading, time
from pathlib import Path
import torch
sys.path.insert(0, str(Path(__file__).resolve().parent.parent / "pc_stream"))
from pc_streaming_tts import PcTtsConfig, PcStreamingTts

class PrefixStreamingTts(PcStreamingTts):
    """Warm the trained keep=2 GRU with original sampled codes before its tail."""
    def __init__(self, config: PcTtsConfig):
        self._quality_guard = threading.Lock()
        self._teacher_codebooks = 2
        super().__init__(config)

    def generate(self, text, on_pcm, *, teacher_codebooks=2, **kwargs):
        if type(teacher_codebooks) is not int or not 2 <= teacher_codebooks <= 16:
            raise ValueError("teacher_codebooks must be an integer from 2 through 16")
        if not self._quality_guard.acquire(blocking=False):
            raise RuntimeError("Concurrent quality requests on one session are unsupported")
        try:
            self._teacher_codebooks = teacher_codebooks
            result = super().generate(text, on_pcm, **kwargs)
            effective = 16 if result["mode"] == "teacher" else teacher_codebooks
            result["keep_original_codebooks"] = effective
            result["experimental_prefix"] = {
                "teacher_codebooks": effective, "trained_gru_keep": 2,
                "teacher_forced_gru_steps": max(0, effective - 2) if effective < 16 else 0,
                "sampled_gru_books": 16 - effective, "draws_per_frame": 15,
            }
            if effective == 16:
                result["student_sha256"] = None
            return result
        finally:
            self._quality_guard.release()

    def _generate_cp(self, *args, **kwargs):
        if self._pipeline is not None:
            self._pipeline.check()
        started = time.monotonic_ns()
        first = torch.cuda.Event(enable_timing=True)
        last = torch.cuda.Event(enable_timing=True)
        first.record(torch.cuda.current_stream(self.device))
        keep = self._teacher_codebooks
        if self._active_mode == "teacher" or keep == 16:
            result = self._original_cp(*args, **kwargs)
        else:
            initial = kwargs["inputs_embeds"]
            options = dict(kwargs, max_new_tokens=keep - 1, output_hidden_states=True)
            result = self._original_cp(*args, **options)
            prefix = result.sequences
            if prefix.shape != (1, keep - 1):
                raise RuntimeError("Original Code Predictor returned incomplete prefix")
            # Always initialize at the trained keep=2 boundary, then advance the
            # recurrent state using the actual original sampled prefix.
            hidden = result.hidden_states[0][-1][:, -1, :]
            previous = self.cp.get_input_embeddings()[0](prefix[:, 0])
            state = self.student.init_state(initial[:, 0], hidden, previous)
            tail = []
            for index in range(14):
                if self._pipeline is not None:
                    self._pipeline.check()
                logits, state = self.student.step(state, previous, index)
                book = index + 2
                if book < keep:
                    sampled = prefix[:, book - 1]
                else:
                    scaled = logits[0] / .9
                    threshold = scaled.topk(50).values[-1]
                    probabilities = scaled.masked_fill(scaled < threshold, float("-inf")).softmax(-1)
                    sampled = torch.multinomial(probabilities.unsqueeze(0), num_samples=1)[0]
                tail.append(sampled)
                if index < 13:
                    previous = self.cp.get_input_embeddings()[index + 1](sampled)
            result.sequences = torch.cat((prefix[:, :1], torch.stack(tail).reshape(1, 14)), dim=1)
        if result.sequences.shape != (1, 15):
            raise RuntimeError("Code Predictor must return all 15 residual books")
        last.record(torch.cuda.current_stream(self.device))
        self._cp_events.append((first, last))
        self._cp_times.append((time.monotonic_ns() - started) / 1e6)
        return result
