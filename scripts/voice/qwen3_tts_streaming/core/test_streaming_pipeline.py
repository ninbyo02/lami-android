"""Model-free concurrency/protocol checks for the real streaming coordinator."""
import json
from pathlib import Path
import threading
import time
import unittest
from types import SimpleNamespace

import numpy as np

from streaming_tts import (
    JavaRandom, SAMPLE_RATE, SAMPLES_PER_FRAME, StreamingPipeline, TtsCancelled,
    sample_logits, StreamingTts,
)


def frame(number):
    return np.full(8, number, dtype=np.int64)


def expected(numbers):
    return np.concatenate([np.full(SAMPLES_PER_FRAME, number / 1000, dtype=np.float32)
                           for number in numbers]) if numbers else np.empty(0, np.float32)


class Decoder:
    def __init__(self, gate=None, fail=False, invalid=None, tail=0):
        self.gate = gate
        self.entered = threading.Event()
        self.fail = fail
        self.invalid = invalid
        self.tail = tail
        self.calls = []
        self.finished = 0
        self.buffer = np.empty(0, np.float32)

    def reset(self):
        self.calls.append(("reset", threading.get_ident()))
        self.buffer = np.empty(0, np.float32)

    def append(self, batch):
        self.calls.append(("append", threading.get_ident()))
        self.entered.set()
        if self.gate:
            self.gate.wait(2)
        if self.fail:
            raise ValueError("decoder broke")
        if self.invalid is not None:
            return self.invalid
        pcm = np.concatenate((self.buffer, expected([int(row[0]) for row in batch])))
        if self.tail:
            self.buffer = pcm[-self.tail:]
            return pcm[:-self.tail]
        return pcm

    def finish(self):
        self.calls.append(("finish", threading.get_ident()))
        self.finished += 1
        return self.buffer.copy()


class PipelineTests(unittest.TestCase):
    def test_utterance_metric_history_is_cleared_under_session_guard(self):
        model = object.__new__(StreamingTts)
        model.guard = threading.Lock()
        model.closed = model.poisoned = False
        model.main_calls = []
        model.head_calls = []
        model.cp = SimpleNamespace(calls=[])
        histories = (model.main_calls, model.head_calls, model.cp.calls)
        def stop_after_reset(event):
            self.assertEqual(event["event"], "utterance_start")
            self.assertTrue(model.guard.locked())
            self.assertTrue(all(not values for values in histories))
            raise LookupError("model-free boundary")
        for _ in range(3):
            for values in histories:
                values.extend([1.0] * 4096)
            with self.assertRaisesRegex(LookupError, "model-free boundary"):
                model.generate("次の文です。", lambda _: None, on_event=stop_after_reset)
            self.assertFalse(model.guard.locked())
        for values in histories:
            values.append(7.0)
        model.guard.acquire()
        try:
            with self.assertRaisesRegex(RuntimeError, "concurrent utterances"):
                model.generate("次の文です。", lambda _: None)
            self.assertTrue(all(values == [7.0] for values in histories))
        finally:
            model.guard.release()

    def test_java_random_known_values(self):
        random = JavaRandom(42)
        self.assertEqual(random.next_double(), 0.7275636800328681)
        self.assertEqual(random.next_double(), 0.6832234717598454)
        self.assertEqual(random.draws, 2)

    def test_sampler_ties_and_top_k_are_stable(self):
        random = JavaRandom(42)
        self.assertEqual(sample_logits(np.zeros(64, np.float32), random), 36)
        self.assertEqual(random.draws, 1)

    def test_pcm_arrives_before_finish_and_partial_batch_is_not_lost(self):
        decoder = Decoder()
        emitted = []
        ready = threading.Event()
        def receive(pcm):
            emitted.append(pcm)
            ready.set()
        pipe = StreamingPipeline(decoder, receive, batch_frames=2)
        pipe.push(frame(1))
        pipe.push(frame(2))
        self.assertTrue(ready.wait(1), "PCM was delayed until EOS")
        pipe.push(frame(3))
        result = pipe.finish()
        np.testing.assert_array_equal(np.concatenate(emitted), expected([1, 2, 3]))
        self.assertEqual(result["pcm_samples"], 3 * SAMPLES_PER_FRAME)
        self.assertEqual(result["pcm_chunks"], 2)

    def test_decoder_state_is_owned_by_one_worker(self):
        decoder = Decoder()
        pipe = StreamingPipeline(decoder, lambda _: None, batch_frames=1)
        pipe.push(frame(1))
        pipe.finish()
        owners = {owner for _, owner in decoder.calls}
        self.assertEqual(len(owners), 1)
        self.assertNotIn(threading.get_ident(), owners)

    def test_bounded_queue_applies_backpressure(self):
        gate = threading.Event()
        decoder = Decoder(gate=gate)
        pipe = StreamingPipeline(decoder, lambda _: None, batch_frames=1, queue_batches=1)
        pipe.push(frame(1))
        self.assertTrue(decoder.entered.wait(1))
        pipe.push(frame(2))
        accepted = threading.Event()
        failures = []
        def produce():
            try:
                pipe.push(frame(3))
                accepted.set()
            except BaseException as failure:
                failures.append(failure)
        producer = threading.Thread(target=produce)
        producer.start()
        self.assertFalse(accepted.wait(0.03))
        self.assertLessEqual(pipe.queue.qsize(), 1)
        gate.set()
        self.assertTrue(accepted.wait(1))
        producer.join(1)
        self.assertFalse(failures)
        result = pipe.finish()
        self.assertLessEqual(result["codec_queue_high_water"], 1)
        self.assertGreater(result["codec_queue_wait_ms"], 20)

    def test_cancel_unblocks_a_full_producer_queue_and_discards_audio(self):
        gate = threading.Event()
        cancel = threading.Event()
        decoder = Decoder(gate=gate)
        emitted = []
        pipe = StreamingPipeline(decoder, emitted.append, batch_frames=1, queue_batches=1,
                                 cancel_event=cancel)
        pipe.push(frame(1))
        self.assertTrue(decoder.entered.wait(1))
        pipe.push(frame(2))
        failures = []
        finished = threading.Event()
        def produce():
            try:
                pipe.push(frame(3))
            except BaseException as failure:
                failures.append(failure)
            finally:
                finished.set()
        producer = threading.Thread(target=produce)
        producer.start()
        cancel.set()
        self.assertTrue(finished.wait(1))
        gate.set()
        producer.join(1)
        pipe.abort()
        self.assertIsInstance(failures[0], TtsCancelled)
        self.assertFalse(emitted)
        self.assertEqual(decoder.finished, 0)

    def test_decoder_error_propagates_without_finish(self):
        decoder = Decoder(fail=True)
        pipe = StreamingPipeline(decoder, lambda _: self.fail("Unexpected PCM"), batch_frames=1)
        pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "decoder broke"):
            pipe.finish()
        self.assertEqual(decoder.finished, 0)
        self.assertFalse(pipe.thread.is_alive())

    def test_pcm_callback_error_propagates(self):
        def receive(_):
            raise ValueError("sink broke")
        pipe = StreamingPipeline(Decoder(), receive, batch_frames=1)
        pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "sink broke"):
            pipe.finish()
        self.assertFalse(pipe.thread.is_alive())

    def test_initial_cancel_remains_a_cancellation_error(self):
        cancel = threading.Event()
        cancel.set()
        pipe = StreamingPipeline(Decoder(), lambda _: None, cancel_event=cancel)
        with self.assertRaises(TtsCancelled):
            pipe.push(frame(1))
        pipe.abort()

    def test_decoder_must_account_for_every_final_sample(self):
        pipe = StreamingPipeline(Decoder(invalid=np.zeros(10, np.float32)), lambda _: None,
                                 batch_frames=1)
        pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "sample count mismatch"):
            pipe.finish()

    def test_nonfinite_pcm_is_rejected_before_callback(self):
        emitted = []
        pipe = StreamingPipeline(Decoder(invalid=np.array([np.nan], np.float32)),
                                 emitted.append, batch_frames=1)
        pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "nonfinite"):
            pipe.finish()
        self.assertFalse(emitted)

    def test_out_of_range_pcm_is_rejected(self):
        pipe = StreamingPipeline(Decoder(invalid=np.array([1.01], np.float32)),
                                 lambda _: self.fail("Unexpected PCM"), batch_frames=1)
        pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "range"):
            pipe.finish()

    def test_final_decoder_tail_keeps_exact_sequence(self):
        chunks = []
        pipe = StreamingPipeline(Decoder(tail=3), chunks.append, batch_frames=2)
        for value in (1, 2, 3, 4, 5):
            pipe.push(frame(value))
        result = pipe.finish()
        np.testing.assert_array_equal(np.concatenate(chunks), expected([1, 2, 3, 4, 5]))
        self.assertEqual(result["pcm_chunks"], 4)
        self.assertEqual(chunks[-1].size, 3)

    def test_ready_and_delivered_timestamps_are_distinct_when_sink_blocks(self):
        entered = threading.Event()
        release = threading.Event()
        received = []
        def receive(pcm):
            entered.set()
            release.wait(2)
            received.append(pcm)
        pipe = StreamingPipeline(Decoder(), receive, batch_frames=1)
        pipe.push(frame(1))
        self.assertTrue(entered.wait(1))
        eos = time.monotonic_ns()
        reports = []
        finisher = threading.Thread(target=lambda: reports.append(pipe.finish()))
        finisher.start()
        time.sleep(0.01)
        release.set()
        finisher.join(1)
        self.assertFalse(finisher.is_alive())
        self.assertLess(reports[0]["first_pcm_ready_ns"], eos)
        self.assertGreater(reports[0]["first_pcm_emitted_ns"], eos)
        self.assertEqual(reports[0]["first_pcm_ns"], reports[0]["first_pcm_emitted_ns"])

    def test_small_first_batch_then_larger_batches_preserves_partial_tail(self):
        chunks = []
        pipe = StreamingPipeline(Decoder(), chunks.append, batch_frames=8, first_batch_frames=2)
        for value in range(1, 14):
            pipe.push(frame(value))
        report = pipe.finish()
        self.assertEqual([len(chunk) // SAMPLES_PER_FRAME for chunk in chunks], [2, 8, 3])
        np.testing.assert_array_equal(np.concatenate(chunks), expected(list(range(1, 14))))
        self.assertEqual(report["pcm_samples"], 13 * SAMPLES_PER_FRAME)

    def test_full16_frames_preserve_samples_and_reject_eight_codes(self):
        chunks = []
        pipe = StreamingPipeline(Decoder(), chunks.append, codebooks=16, batch_frames=8, first_batch_frames=2)
        with self.assertRaises(ValueError):
            pipe.push(frame(1))
        for value in (1, 2, 3):
            pipe.push(np.full(16, value, np.int64))
        result = pipe.finish()
        np.testing.assert_array_equal(np.concatenate(chunks), expected([1, 2, 3]))
        self.assertEqual(result["pcm_samples"], 3 * SAMPLES_PER_FRAME)

    def test_finish_is_single_use(self):
        pipe = StreamingPipeline(Decoder(), lambda _: None)
        pipe.finish()
        with self.assertRaisesRegex(RuntimeError, "finished"):
            pipe.push(frame(1))
        with self.assertRaisesRegex(RuntimeError, "already"):
            pipe.finish()

    def test_invalid_codec_frames_are_rejected(self):
        pipe = StreamingPipeline(Decoder(), lambda _: None)
        for value in (np.zeros(7, np.int64), np.zeros(8, np.float32),
                      np.full(8, -1, np.int64), np.full(8, 2048, np.int64)):
            with self.assertRaises(ValueError):
                pipe.push(value)
        pipe.abort()

    def test_noncooperative_callback_has_bounded_join_failure(self):
        entered = threading.Event()
        release = threading.Event()
        def receive(_):
            entered.set()
            release.wait(2)
        pipe = StreamingPipeline(Decoder(), receive, batch_frames=1, join_timeout=0.03)
        try:
            pipe.push(frame(1))
            self.assertTrue(entered.wait(1))
            started = time.monotonic()
            with self.assertRaisesRegex(RuntimeError, "did not stop"):
                pipe.abort()
            self.assertLess(time.monotonic() - started, 0.5)
            with self.assertRaisesRegex(RuntimeError, "still has not stopped"):
                pipe.abort()
        finally:
            release.set()
            pipe.done.wait(1)
            pipe.abort()


if __name__ == "__main__":
    suite = unittest.defaultTestLoader.loadTestsFromTestCase(PipelineTests)
    result = unittest.TextTestRunner(verbosity=2).run(suite)
    receipt = dict(tests_run=result.testsRun, failures=len(result.failures),
                   errors=len(result.errors), successful=result.wasSuccessful(),
                   scope="Model-free callback, queue, cancellation and sample-accounting tests")
    Path(__file__).with_name("unit-results.json").write_text(json.dumps(receipt, indent=2) + "\n")
    raise SystemExit(0 if result.wasSuccessful() else 1)
