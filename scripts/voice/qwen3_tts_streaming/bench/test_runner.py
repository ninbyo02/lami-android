"""Model-free integration checks for reader/dispatcher/TTS/sink coordination."""
from dataclasses import dataclass
from pathlib import Path
import tempfile
import time
import types
import unittest
from unittest.mock import patch

import numpy as np
import run_benchmark


@dataclass
class FakeConfig:
    model: str = 'fake'


@dataclass
class Delta:
    text: str
    received_ns: int
    index: int


@dataclass
class Phrase:
    text: str
    start: int
    end: int
    received_ns: int
    reason: str = 'sentence'


class Chunker:
    def __init__(self, **kwargs):
        self.offset = 0
    def feed(self, delta):
        phrase = Phrase(delta.text, self.offset, self.offset + len(delta.text), delta.received_ns)
        self.offset = phrase.end
        return [phrase]
    def finish(self, received_ns=None):
        return []


class Stream:
    pieces = ['最初です。', '\n', '二番目です。', '三番目です。', '最後です。']
    def __init__(self, config):
        self.summary = None
    def stream(self, messages, **kwargs):
        began = time.monotonic_ns()
        for index, text in enumerate(self.pieces):
            yield Delta(text, time.monotonic_ns(), index)
        self.summary = dict(text=''.join(self.pieces), thinking_chars=0,
                            terminal={'done_reason':'stop'}, request_ns=began)
    def close(self):
        pass


class FakeTts:
    config = FakeConfig()
    def generate(self, text, on_pcm, **kwargs):
        for index in range(2):
            time.sleep(.012)
            on_pcm(np.full(240, .01, dtype=np.float32))
        return dict(pcm_samples=480, codes=[[1] * 8])


class RunnerTests(unittest.TestCase):
    def test_actual_reader_is_not_throttled_by_small_tts_queue(self):
        fake = types.SimpleNamespace(OllamaStream=Stream, PhraseChunker=Chunker)
        args = types.SimpleNamespace(phrase_queue=2, pulse_null=False, startup_ms=20,
            pcm_capacity_ms=100, startup_deadline_ms=2000, timeout=3)
        with tempfile.TemporaryDirectory() as directory, patch.dict('sys.modules', {'llm_stream':fake}):
            result = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages':[]},
                                           Path(directory) / 'actual', args)
            self.assertEqual(result['status'], 'passed')
            self.assertEqual(result['llm_reader_block_events'], 0)
            self.assertEqual(len(result['tts']), 4)
            self.assertEqual(result['audio']['frames'], 1920)
            self.assertGreater(sum(p.get('enqueue_block_ms', 0) for p in result['phrases']), 1)
            replay = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages':[]},
                                          Path(directory) / 'replay', args, replay=result)
            self.assertEqual(replay['llm']['text'], result['llm']['text'])
            self.assertEqual(replay['audio']['pcm_f32_sha256'], result['audio']['pcm_f32_sha256'])


if __name__ == '__main__':
    unittest.main()
