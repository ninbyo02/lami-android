"""Exercise actual adapter/base failure handling without initializing a GPU."""
import threading
from types import SimpleNamespace
import unittest
from unittest.mock import patch
import torch
from pc_original_graph import PcOriginalGraphTts, PcStreamingTts


class CaptureFailureTests(unittest.TestCase):
    def test_failed_capture_blocks_prefill_and_skips_cuda_cleanup(self):
        adapter = PcOriginalGraphTts.__new__(PcOriginalGraphTts)
        adapter.config = SimpleNamespace(mode='teacher')
        adapter.guard = threading.Lock()
        adapter._graph_session_guard = threading.Lock()
        adapter.closed = adapter.poisoned = False
        adapter.stalled_pipeline = None
        adapter.q = adapter.decoder = adapter.student = adapter.eager_decoder = None
        adapter._original_talker_generate = None
        adapter._cp_events = []
        adapter.device = torch.device('cuda:0')
        original = object()
        cp = SimpleNamespace(generate=None)
        adapter.cp = cp
        adapter._hf_cp = original
        adapter._graph_capture_failed = False
        calls = {'prefill': 0, 'graph_close': 0}

        class FailedGraph:
            failed = False
            def close(self):
                calls['graph_close'] += 1

        graph = FailedGraph()
        adapter._graph_generator = adapter._original_cp = graph

        def generate(self, text, on_pcm, **kwargs):
            self._check_session()
            calls['prefill'] += 1
            graph.failed = True
            raise RuntimeError('controlled capture failure')

        with patch.object(PcStreamingTts, 'generate', generate), \
             patch.object(torch.cuda, 'is_available', side_effect=AssertionError('CUDA probe after failure')), \
             patch.object(torch.cuda, 'empty_cache', side_effect=AssertionError('CUDA cleanup after failure')):
            with self.assertRaisesRegex(RuntimeError, 'capture failure'):
                adapter.generate('test', lambda pcm: None)
            self.assertTrue(adapter.poisoned)
            with self.assertRaisesRegex(RuntimeError, 'unusable'):
                adapter.generate('retry', lambda pcm: None)
            self.assertEqual(calls['prefill'], 1)
            adapter.close()
            adapter.close()
        self.assertTrue(adapter.closed)
        self.assertIs(cp.generate, original)
        self.assertEqual(calls['graph_close'], 1)

    def test_student_configuration_rejected_before_model_or_gpu(self):
        with patch.object(PcStreamingTts, '__init__', side_effect=AssertionError('model loaded')):
            with self.assertRaisesRegex(ValueError, 'mode="teacher"'):
                PcOriginalGraphTts(SimpleNamespace(mode='student'))


if __name__ == '__main__':
    assert not torch.cuda.is_initialized(), 'Failure tests must not initialize a GPU'
    unittest.main()
