"""Isolated whole fixed-book ROCm graph. Original FP32 model and Torch sampler."""
from __future__ import annotations
import threading, time
import torch
from transformers.generation import GenerateDecoderOnlyOutput
if __package__:
    from .fixed_books_graphsafe import FixedBookGenerator
else:
    from fixed_books_graphsafe import FixedBookGenerator

class GraphBookGenerator:
    """One immutable 15-book graph, with private input/output and owned returned IDs."""
    def __init__(self, cp):
        self.cp = cp
        self.fixed = FixedBookGenerator(cp)
        self.graph = None
        self.static_input = None
        self.static_ids = None
        self.signature = None
        self.setup_ms = None
        self.lock = threading.Lock()
        self.replays = 0
        self.failed = False
        self.closed = False
        self.saved_contract = None

    @property
    def last_contract(self):
        return self.fixed.last_contract if self.fixed is not None else self.saved_contract

    def _signature(self, args, kwargs):
        if args:
            raise ValueError("GraphBookGenerator requires keyword CP arguments")
        initial = kwargs.get("inputs_embeds")
        if initial is None or initial.shape != (1, 2, self.cp.config.hidden_size):
            raise ValueError("Expected original batch1 two-embedding prompt")
        if initial.dtype != torch.float32 or initial.device.type != "cuda":
            raise ValueError("Original GPU FP32 contract required")
        accepted = {"inputs_embeds", "max_new_tokens", "do_sample", "top_p", "top_k",
                    "temperature", "output_hidden_states", "return_dict_in_generate"}
        if set(kwargs) - accepted:
            raise ValueError("Unexpected CP generation arguments")
        key = tuple(sorted((k,v) for k,v in kwargs.items() if k != "inputs_embeds"))
        return (key, tuple(initial.shape), tuple(initial.stride()), initial.dtype, initial.device,
                torch.cuda.current_stream(initial.device).cuda_stream)

    def _prepare(self, kwargs, signature):
        started = time.perf_counter()
        initial = kwargs["inputs_embeds"]
        cpu_rng = torch.get_rng_state()
        gpu_rng = torch.cuda.get_rng_state(initial.device)
        try:
            self.static_input = torch.empty_like(initial)
            self.static_input.copy_(initial)
            static_kwargs = dict(kwargs, inputs_embeds=self.static_input)
            stream = torch.cuda.Stream(device=initial.device)
            stream.wait_stream(torch.cuda.current_stream(initial.device))
            with torch.cuda.stream(stream), torch.inference_mode():
                for _ in range(3):
                    self.fixed(**static_kwargs)
            stream.synchronize()
            graph = torch.cuda.CUDAGraph()
            with torch.cuda.graph(graph, stream=stream), torch.inference_mode():
                result = self.fixed(**static_kwargs)
                static_ids = result.sequences
            torch.cuda.current_stream(initial.device).wait_stream(stream)
            torch.cuda.synchronize(initial.device)
            self.saved_contract = self.fixed.last_contract
            self.graph = graph
            self.static_ids = static_ids
            self.signature = signature
            self.setup_ms = (time.perf_counter() - started) * 1000
        except BaseException as error:
            self.failed = True
            raise RuntimeError("Graph initialization failed; discard this process") from error
        finally:
            # Initialization/capture must not consume any request's sampling RNG.
            torch.set_rng_state(cpu_rng)
            if not self.failed:
                torch.cuda.set_rng_state(gpu_rng, initial.device)

    def __call__(self, *args, **kwargs):
        if not self.lock.acquire(blocking=False):
            raise RuntimeError("Concurrent graph calls are unsupported")
        try:
            if self.closed or self.failed:
                raise RuntimeError("Graph generator is closed or unusable after capture failure")
            signature = self._signature(args, kwargs)
            if self.graph is None:
                self._prepare(kwargs, signature)
            elif signature != self.signature:
                raise ValueError("Captured CP contract changed")
            self.static_input.copy_(kwargs["inputs_embeds"])
            self.graph.replay()
            self.replays += 1
            # Never expose replay-owned output or the static mutable KV object.
            return GenerateDecoderOnlyOutput(sequences=self.static_ids.clone())
        finally:
            self.lock.release()

    def close(self):
        """Release only owned graph buffers; caller must end the TTS session first.

        A failed capture may leave the HIP context invalid. Drop Python-owned
        references without further device operations and require process exit.
        """
        if not self.lock.acquire(blocking=False):
            raise RuntimeError("Graph replay is active")
        try:
            if self.closed:
                return
            if self.graph is not None and not self.failed:
                torch.cuda.synchronize(self.static_input.device)
                self.graph.reset()
            self.graph = None
            self.static_ids = None
            self.static_input = None
            self.signature = None
            if self.fixed is not None:
                self.saved_contract = self.fixed.last_contract
                self.fixed.prepared.clear()
            self.fixed = None
            self.cp = None
            self.closed = True
        finally:
            self.lock.release()
