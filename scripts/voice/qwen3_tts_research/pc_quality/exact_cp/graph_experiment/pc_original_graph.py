"""Opt-in original LAMI streaming voice with an exact FP32 Code Predictor graph."""
from pathlib import Path
import hashlib
import sys
import threading

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(HERE.parents[2] / 'pc_stream'))
from pc_streaming_tts import PcStreamingTts
from graph_books import GraphBookGenerator


class PcOriginalGraphTts(PcStreamingTts):
    """Retain the original teacher voice; reject accidental student configuration."""

    def __init__(self, config):
        if config.mode != 'teacher':
            raise ValueError('Original graph voice requires mode="teacher"')
        self._graph_session_guard = threading.Lock()
        self._graph_generator = None
        self._hf_cp = None
        self._graph_capture_failed = False
        self._graph_source_hashes = {
            str(path): hashlib.sha256(path.read_bytes()).hexdigest()
            for path in [Path(__file__).resolve(), HERE/'graph_books.py',
                         HERE/'fixed_books_graphsafe.py',
                         HERE.parents[2]/'pc_stream/pc_streaming_tts.py']
        }
        super().__init__(config)
        try:
            self._hf_cp = self._original_cp
            self._graph_generator = GraphBookGenerator(self.cp)
            self._original_cp = self._graph_generator
        except BaseException:
            self.close()
            raise

    def generate(self, text, on_pcm, **kwargs):
        if not self._graph_session_guard.acquire(blocking=False):
            raise RuntimeError('Concurrent original graph session use is unsupported')
        try:
            if self.config.mode != 'teacher':
                raise ValueError('Original graph voice requires mode="teacher"')
            result = super().generate(text, on_pcm, **kwargs)
            graph = self._graph_generator
            result['backend'] = 'Original LAMI FP32 Talker + exact FP32 CP graph + CPU incremental waveform'
            result['cp_backend'] = 'original_graph'
            result['cp_graph_setup_ms'] = graph.setup_ms
            result['cp_graph_replays_total'] = graph.replays
            result['approximate_codebooks'] = 0
            result['cp_graph_source_sha256'] = dict(self._graph_source_hashes)
            return result
        except BaseException:
            if self._graph_generator is not None and self._graph_generator.failed:
                self.poisoned = True
                self._graph_capture_failed = True
            raise
        finally:
            self._graph_session_guard.release()

    def _release_resources(self):
        graph, self._graph_generator = self._graph_generator, None
        failed = self._graph_capture_failed or (graph is not None and graph.failed)
        try:
            if graph is not None:
                graph.close()
        finally:
            if self._hf_cp is not None:
                self._original_cp = self._hf_cp
                self._hf_cp = None
            super()._release_resources(clear_cuda_cache=not failed)

    def close(self):
        if not self._graph_session_guard.acquire(blocking=False):
            raise RuntimeError('Cancel and join original graph generation before closing')
        try:
            super().close()
        finally:
            self._graph_session_guard.release()
