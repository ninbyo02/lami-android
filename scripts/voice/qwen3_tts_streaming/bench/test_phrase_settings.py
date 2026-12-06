"""Model-free coverage for explicit, lossless benchmark phrase settings."""
import contextlib
import io
from pathlib import Path
import tempfile
import types
import unittest
from unittest.mock import patch

import run_benchmark
from llm_stream import Delta, PhraseChunker, NaturalPhraseChunker
from test_runner import FakeConfig, FakeTts, Stream

TEXT = '\nさらに、動きやすい服装を選び、タオルやウェットティッシュも用意しておくと便利です。'
EXPECTED = ['\nさらに、動きやすい服装を選び、', 'タオルやウェットティッシュも用意しておくと便利です。']


def collect(parts, settings):
    chunker = PhraseChunker(**settings)
    phrases = []
    for index, part in enumerate(parts):
        phrases.extend(chunker.feed(Delta(part, index + 10, index)))
    phrases.extend(chunker.finish(1000))
    assert chunker.finish(1001) == []
    return phrases


class PhraseSettingsTests(unittest.TestCase):
    def test_defaults_and_partial_override(self):
        self.assertEqual(run_benchmark.phrase_settings(types.SimpleNamespace()),
                         dict(min_chars=6, target_chars=24, max_chars=40))
        self.assertEqual(run_benchmark.phrase_settings(types.SimpleNamespace(phrase_target_chars=12)),
                         dict(min_chars=6, target_chars=12, max_chars=40))

    def test_invalid_ranges_and_types(self):
        for minimum, target, maximum in [(0, 12, 40), (6, 5, 40), (6, 41, 40),
                                         (6, 12, 0), (True, 12, 40), (6, '12', 40)]:
            with self.subTest(values=(minimum, target, maximum)), self.assertRaises(ValueError):
                run_benchmark.phrase_settings(types.SimpleNamespace(
                    phrase_min_chars=minimum, phrase_target_chars=target, phrase_max_chars=maximum))

    def test_invalid_cli_fails_before_output_or_model_import(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / 'must-not-be-created'
            argv = ['run_benchmark.py', '--output-dir', str(output),
                    '--phrase-target-chars', '41', '--phrase-max-chars', '40']
            with patch('sys.argv', argv), patch.dict('sys.modules', {'streaming_tts': None}), \
                    contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit) as failure:
                run_benchmark.main()
            self.assertEqual(failure.exception.code, 2)
            self.assertFalse(output.exists())

    def test_observed_failure_uses_comma_without_losing_suffix(self):
        settings = run_benchmark.phrase_settings(types.SimpleNamespace(phrase_target_chars=12))
        partitions = [[TEXT], list(TEXT)] + [[TEXT[:i], TEXT[i:]] for i in range(len(TEXT) + 1)]
        for parts in partitions:
            phrases = collect(parts, settings)
            self.assertEqual([p.text for p in phrases], EXPECTED)
            self.assertEqual([p.reason for p in phrases], ['clause', 'sentence'])
            self.assertEqual([(p.start, p.end) for p in phrases], [(0, 16), (16, 42)])
        old = collect([TEXT], run_benchmark.phrase_settings(types.SimpleNamespace()))
        self.assertEqual(old[0].reason, 'max_chars')
        self.assertEqual(old[0].text, TEXT[:40])
        self.assertEqual(old[1].text, 'す。')

    def test_unicode_offsets_and_unpunctuated_bounds(self):
        settings = dict(min_chars=6, target_chars=12, max_chars=40)
        for text in ['', 'はい。', 'か\u3099くせい🌸です。\r\n 末尾 ', 'あ' * 105,
                     '短い節、次の節、さらに続く内容を保持します。']:
            for parts in [[text], list(text)] + [[text[:i], text[i:]] for i in range(len(text) + 1)]:
                phrases = collect(parts, settings)
                self.assertEqual(''.join(p.text for p in phrases), text)
                self.assertEqual([p.start for p in phrases],
                                 [0] + [p.end for p in phrases[:-1]] if phrases else [])
                self.assertTrue(all(p.end - p.start == len(p.text) <= 40 for p in phrases))
                self.assertEqual(phrases[-1].end if phrases else 0, len(text))

    def test_runner_applies_settings_and_replay_keeps_source_metadata(self):
        class LongStream(Stream):
            pieces = list(TEXT)
        fake = types.SimpleNamespace(OllamaStream=LongStream, PhraseChunker=PhraseChunker)
        args = types.SimpleNamespace(phrase_queue=2, pulse_null=False, startup_ms=20,
            pcm_capacity_ms=100, startup_deadline_ms=2000, timeout=3, phrase_target_chars=12)
        with tempfile.TemporaryDirectory() as directory, patch.dict('sys.modules', {'llm_stream': fake}):
            actual = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages': []},
                                           Path(directory) / 'actual', args)
            self.assertEqual([p['text'] for p in actual['phrases']], EXPECTED)
            self.assertEqual(actual['phrase_chunking_settings'],
                             dict(min_chars=6, target_chars=12, max_chars=40))
            args.phrase_target_chars = 24
            replay = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages': []},
                                           Path(directory) / 'replay', args, replay=actual)
            self.assertEqual(replay['phrase_chunking_settings'], actual['phrase_chunking_settings'])
            self.assertEqual([p['text'] for p in replay['phrases']], EXPECTED)
            self.assertEqual(replay['audio']['pcm_f32_sha256'], actual['audio']['pcm_f32_sha256'])


    def test_natural_runner_and_replay_preserve_source_policy(self):
        class LongStream(Stream):
            pieces = list(TEXT)
        fake = types.SimpleNamespace(OllamaStream=LongStream, PhraseChunker=PhraseChunker,
                                     NaturalPhraseChunker=NaturalPhraseChunker)
        args = types.SimpleNamespace(phrase_queue=2, pulse_null=False, startup_ms=20,
            pcm_capacity_ms=100, startup_deadline_ms=2000, timeout=3,
            phrase_policy='natural', phrase_max_chars=64)
        with tempfile.TemporaryDirectory() as directory, patch.dict('sys.modules', {'llm_stream': fake}):
            actual = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages': []},
                                           Path(directory) / 'actual', args)
            self.assertEqual([p['text'] for p in actual['phrases']], [TEXT])
            self.assertEqual(actual['phrase_policy'], 'natural')
            self.assertEqual(actual['phrase_chunking_policy'], 'natural_sentence_v1')
            self.assertEqual(actual['phrase_chunking_settings']['max_chars'], 64)
            args.phrase_policy = 'current'
            args.phrase_max_chars = 40
            replay = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages': []},
                                           Path(directory) / 'replay', args, replay=actual)
            for key in ('phrase_policy','phrase_chunking_policy','phrase_chunking_settings'):
                self.assertEqual(replay[key], actual[key])
            self.assertEqual([p['text'] for p in replay['phrases']], [TEXT])
            self.assertEqual(replay['audio']['pcm_f32_sha256'],actual['audio']['pcm_f32_sha256'])
            legacy = dict(actual)
            legacy.pop('phrase_policy'); legacy.pop('phrase_chunking_policy')
            legacy_replay = run_benchmark.run_case(FakeTts(), FakeConfig(), {'messages': []},
                Path(directory) / 'legacy-replay', args, replay=legacy)
            self.assertIsNone(legacy_replay['phrase_policy'])
            self.assertEqual(legacy_replay['phrase_chunking_policy'], 'unknown_legacy_replay')

    def test_unknown_policy_is_rejected_before_output(self):
        with self.assertRaises(ValueError):
            run_benchmark.phrase_settings(types.SimpleNamespace(phrase_policy='guess'))


if __name__ == '__main__':
    unittest.main()
