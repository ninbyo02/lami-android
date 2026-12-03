"""Model-free lifecycle tests for StreamingTts native Talker integration.

These tests replace only the native adapter. The fake requires contiguous
absolute positions and preserves complete input history across cache growth.
No model, Torch, ExecuTorch, native library, or waveform decoder is loaded.
"""
import hashlib
from pathlib import Path
import re
import sys
import tempfile
import threading
import types
import unittest
from unittest import mock

import numpy as np

from streaming_tts import StreamingTts, TtsCancelled, TtsConfig


class FakeNativeTalker:
    created = []
    fail_capacity = None

    def __init__(self, library, model, cosine, sine, *, threads=2, cache_mode="slot"):
        self.model_path = str(Path(model).resolve())
        match = re.search(r"cache(64|128|256)", self.model_path)
        if match is None:
            raise AssertionError("Fake model name must contain its cache capacity")
        self.capacity = int(match.group(1))
        if self.capacity == type(self).fail_capacity:
            raise RuntimeError("injected native load failure")
        self.model_sha256 = hashlib.sha256(Path(model).read_bytes()).hexdigest()
        self.library = types.SimpleNamespace(_name=str(Path(library).resolve()))
        self.threads = threads
        self.cache_mode = cache_mode
        self.cosine = np.array(cosine, dtype=np.float32, order="C", copy=True)
        self.sine = np.array(sine, dtype=np.float32, order="C", copy=True)
        self.cosine.flags.writeable = False
        self.sine.flags.writeable = False
        self.history = []
        self.prefix = None
        self.step_positions = []
        self.save_lengths = []
        self.restore_count = 0
        self.reset_count = 0
        self.grow_records = []
        self.close_attempts = 0
        self.close_failures = 0
        self.closed = False
        type(self).created.append(self)

    def _open(self):
        if self.closed:
            raise AssertionError("Use after native close")

    def reset(self):
        self._open()
        self.reset_count += 1
        self.history = []

    def step(self, hidden, position):
        self._open()
        if position != len(self.history) or not 0 <= position < self.capacity:
            raise AssertionError(
                f"Noncontiguous position {position}, history {len(self.history)}, "
                f"capacity {self.capacity}")
        row = np.asarray(hidden, dtype=np.float32)
        if row.shape != (1024,):
            raise AssertionError("Invalid hidden shape")
        self.history.append(row.tobytes())
        self.step_positions.append(int(position))
        return np.array(row + np.float32(position), copy=True)

    def save_prefix(self, length=9):
        self._open()
        if len(self.history) != length:
            raise AssertionError("Prefix was saved at the wrong absolute position")
        self.prefix = self.history[:length]
        self.save_lengths.append(length)

    def restore_prefix(self):
        self._open()
        if self.prefix is None:
            raise AssertionError("Restored an absent prefix")
        self.history = self.prefix.copy()
        self.restore_count += 1

    def grow_from(self, source):
        self._open()
        source._open()
        if self.capacity <= source.capacity:
            raise AssertionError("Growth did not increase capacity")
        if len(source.history) != source.capacity:
            raise AssertionError("Growth occurred before the source capacity boundary")
        if not np.array_equal(self.cosine.view(np.uint32), source.cosine.view(np.uint32)):
            raise AssertionError("Growth changed rotary cosine")
        if not np.array_equal(self.sine.view(np.uint32), source.sine.view(np.uint32)):
            raise AssertionError("Growth changed rotary sine")
        self.history = source.history.copy()
        self.grow_records.append((source.capacity, tuple(source.history)))

    def close(self):
        self.close_attempts += 1
        if self.close_failures:
            self.close_failures -= 1
            raise RuntimeError("injected native close failure")
        self.closed = True


class FakeResource:
    def __init__(self, name, close_failures=0):
        self.name = name
        self.close_failures = close_failures
        self.close_attempts = 0
        self.closed = False
        self.calls = []

    def close(self):
        self.close_attempts += 1
        if self.close_failures:
            self.close_failures -= 1
            raise RuntimeError(f"injected {self.name} close failure")
        self.closed = True


class FakePipeline:
    def __init__(self, cancel_after=None):
        self.cancel_after = cancel_after
        self.checks = 0
        self.events = []

    def check(self):
        self.checks += 1
        if self.cancel_after is not None and self.checks > self.cancel_after:
            raise TtsCancelled("injected cancellation")

    def event(self, event, **fields):
        self.events.append((event, fields))


class NativeTalkerIntegrationTests(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.root = Path(self.directory.name)
        self.models = {}
        for capacity in (64, 128, 256):
            path = self.root / f"stateless-28-int4-cache{capacity}-et14.pte"
            path.write_bytes(f"fake talker capacity {capacity}".encode())
            self.models[capacity] = path
        FakeNativeTalker.created = []
        FakeNativeTalker.fail_capacity = None
        module = types.ModuleType("native_talker")
        module.NativeTalker = FakeNativeTalker
        self.module_patch = mock.patch.dict(sys.modules, {"native_talker": module})
        self.module_patch.start()
        self.sessions = []
        self.session = self.make_session()

    def tearDown(self):
        for native in FakeNativeTalker.created:
            native.close_failures = 0
            if not native.closed:
                native.close()
        self.module_patch.stop()
        self.directory.cleanup()

    def make_session(self, *, middle=True, prefix_cache=True, load=True):
        session = StreamingTts.__new__(StreamingTts)
        session.config = TtsConfig(
            bundle=str(self.root),
            talker_library=str(self.root / "libtalker.so"),
            talker_small_model=str(self.models[64]),
            talker_middle_model=str(self.models[128]) if middle else None,
            talker_prefix_cache=prefix_cache,
        )
        session.manifest = {
            "rope_cos": np.ones((256, 128), dtype=np.float32),
            "rope_sin": np.zeros((256, 128), dtype=np.float32),
        }
        session.native_talkers = []
        session.active_talker = None
        session._talker_identity = ()
        session._talker_prefix_rows = None
        session._talker_prefix_identity = None
        session.talker_prefix_hits = 0
        session.talker_prefix_hits_total = 0
        session.talker_grows = []
        session.main_calls = []
        session.head_calls = []
        session.cp = FakeResource("predictor")
        session.decoder = FakeResource("decoder")
        session.guard = threading.Lock()
        session.closed = False
        session.poisoned = False
        session.stalled_pipeline = None
        self.sessions.append(session)
        if load:
            session._load_native_talkers(self.models[256])
        return session

    @staticmethod
    def rows(count=12):
        rows = [np.full(1024, index, dtype=np.float32) for index in range(count)]
        rows[0][0] = np.float32(0.0)
        return rows

    def prefill(self, rows, *, session=None, pipeline=None):
        session = self.session if session is None else session
        session.main_calls.clear()
        session._reset_talker()
        return session._prefill_talker(rows, pipeline or FakePipeline())

    def test_load_preloads_ordered_capacities_and_owns_rope(self):
        session = self.session
        self.assertEqual([item.capacity for item in session.native_talkers], [64, 128, 256])
        self.assertIsInstance(session._talker_identity, tuple)
        self.assertTrue(session._talker_identity)
        for native in session.native_talkers:
            self.assertEqual(native.cache_mode, "slot")
            self.assertEqual(native.threads, session.config.executorch_threads)
            self.assertFalse(native.cosine.flags.writeable)
            self.assertFalse(native.sine.flags.writeable)
        session.manifest["rope_cos"][0, 0] = 77
        self.assertTrue(all(native.cosine[0, 0] == 1 for native in session.native_talkers))

    def test_configured_cache_modes_reach_every_native_session_and_report(self):
        for mode in ("slot", "audit", "full"):
            with self.subTest(mode=mode):
                session = self.make_session(load=False)
                session.config.talker_cache_mode = mode
                session._load_native_talkers(self.models[256])
                self.assertTrue(all(native.cache_mode == mode
                                    for native in session.native_talkers))
                self.assertEqual(session._talker_report()["talker_cache_mode"], mode)

    def test_invalid_cache_mode_rejected_before_model_initialization(self):
        config = TtsConfig(talker_cache_mode="invalid")
        with self.assertRaisesRegex(ValueError, "talker_cache_mode"):
            StreamingTts(config, lambda decoder: decoder)

    def test_identical_prefix_skips_exactly_nine_steps(self):
        session = self.session
        rows = self.rows()
        cold = self.prefill(rows)
        small = session.native_talkers[0]
        self.assertEqual(small.step_positions, list(range(len(rows))))
        self.assertEqual(small.save_lengths, [9])
        self.assertEqual(session.talker_prefix_hits, 0)
        old_calls = len(small.step_positions)
        warm = self.prefill([row.copy() for row in rows])
        self.assertEqual(small.step_positions[old_calls:], [9, 10, 11])
        self.assertEqual(len(session.main_calls), len(rows) - 9)
        self.assertEqual(small.restore_count, 1)
        self.assertEqual(session.talker_prefix_hits, 1)
        self.assertEqual(session.talker_prefix_hits_total, 1)
        self.assertEqual(small.history, [row.tobytes() for row in rows])
        self.assertTrue(np.array_equal(cold.view(np.uint32), warm.view(np.uint32)))

    def test_every_prefix_row_participates_in_exact_cache_key(self):
        session = self.session
        small = session.native_talkers[0]
        for changed_index in range(9):
            with self.subTest(row=changed_index):
                rows = self.rows()
                self.prefill(rows)
                changed = [row.copy() for row in rows]
                changed[changed_index][37] += np.float32(0.25)
                previous_restores = small.restore_count
                previous_calls = len(small.step_positions)
                self.prefill(changed)
                self.assertEqual(session.talker_prefix_hits, 0)
                self.assertEqual(small.restore_count, previous_restores)
                self.assertEqual(small.step_positions[previous_calls:], list(range(len(rows))))
                self.assertEqual(small.history, [row.tobytes() for row in changed])

    def test_signed_zero_in_prefix_is_not_a_cache_hit(self):
        rows = self.rows()
        self.prefill(rows)
        rows[0][0] = np.float32(-0.0)
        self.assertEqual(rows[0][0], 0.0)
        self.prefill(rows)
        self.assertEqual(self.session.talker_prefix_hits, 0)
        self.assertEqual(self.session.native_talkers[0].restore_count, 0)
        self.assertEqual(len(self.session.main_calls), len(rows))

    def test_identity_change_invalidates_cached_prefix(self):
        rows = self.rows()
        self.prefill(rows)
        session = self.session
        session._talker_identity = session._talker_identity + ("changed-identity",)
        self.prefill(rows)
        self.assertEqual(session.talker_prefix_hits, 0)
        self.assertEqual(session.native_talkers[0].restore_count, 0)
        self.assertEqual(len(session.main_calls), len(rows))
        self.prefill(rows)
        self.assertEqual(session.talker_prefix_hits, 1)

    def test_changed_suffix_reuses_only_prefix(self):
        rows = self.rows()
        self.prefill(rows)
        rows[9][0] = np.float32(123)
        self.prefill(rows)
        self.assertEqual(self.session.talker_prefix_hits, 1)
        self.assertEqual(self.session.native_talkers[0].history, [row.tobytes() for row in rows])

    def test_no_suffix_requires_computing_prefix_output(self):
        self.prefill(self.rows())
        for length in (9, 8, 1):
            with self.subTest(length=length):
                rows = self.rows(length)
                restores = self.session.native_talkers[0].restore_count
                result = self.prefill(rows)
                self.assertEqual(self.session.talker_prefix_hits, 0)
                self.assertEqual(self.session.native_talkers[0].restore_count, restores)
                self.assertEqual(len(self.session.main_calls), length)
                self.assertTrue(np.array_equal(result, rows[-1] + np.float32(length - 1)))

    def test_prefix_cache_can_be_disabled(self):
        session = self.make_session(prefix_cache=False)
        rows = self.rows()
        self.prefill(rows, session=session)
        self.prefill(rows, session=session)
        self.assertEqual(session.talker_prefix_hits, 0)
        self.assertEqual(session.talker_prefix_hits_total, 0)
        self.assertEqual(session.native_talkers[0].restore_count, 0)
        self.assertEqual(session.native_talkers[0].save_lengths, [])
        self.assertEqual(len(session.main_calls), len(rows))

    def test_growth_preserves_all_history_at_absolute_boundaries(self):
        session = self.session
        small, middle, large = session.native_talkers
        for offset in (0, 1000):
            session._reset_talker()
            expected = []
            for position in range(130):
                row = np.full(1024, position + offset, np.float32)
                expected.append(row.tobytes())
                session._main_step(row, position)
                expected_capacity = 64 if position < 64 else 128 if position < 128 else 256
                self.assertEqual(session.active_talker.capacity, expected_capacity)
                self.assertEqual(session.active_talker.history, expected)
            self.assertEqual(large.history, expected)
            self.assertEqual(middle.grow_records[-1], (64, tuple(expected[:64])))
            self.assertEqual(large.grow_records[-1], (128, tuple(expected[:128])))
            self.assertEqual(len(session.talker_grows), 2)
        self.assertEqual([small.reset_count, middle.reset_count, large.reset_count], [2, 0, 0])

    def test_growth_can_skip_optional_middle_capacity(self):
        session = self.make_session(middle=False)
        self.assertEqual([native.capacity for native in session.native_talkers], [64, 256])
        session._reset_talker()
        rows = self.rows(65)
        for position, row in enumerate(rows):
            session._main_step(row, position)
        self.assertEqual(session.active_talker.capacity, 256)
        self.assertEqual(session.active_talker.history, [row.tobytes() for row in rows])
        self.assertEqual(len(session.talker_grows), 1)

    def test_cold_prefill_cancellation_does_not_publish_partial_prefix(self):
        rows = self.rows()
        with self.assertRaises(TtsCancelled):
            self.prefill(rows, pipeline=FakePipeline(cancel_after=3))
        small = self.session.native_talkers[0]
        self.assertLess(len(small.history), 9)
        self.assertEqual(small.save_lengths, [])
        self.prefill(rows)
        self.assertEqual(self.session.talker_prefix_hits, 0)
        self.assertEqual(small.history, [row.tobytes() for row in rows])
        self.prefill(rows)
        self.assertEqual(self.session.talker_prefix_hits, 1)

    def test_warm_prefill_cancellation_is_reusable_after_reset(self):
        rows = self.rows()
        self.prefill(rows)
        for checks_before_cancel in (0, 1):
            with self.subTest(checks=checks_before_cancel):
                with self.assertRaises(TtsCancelled):
                    self.prefill(rows, pipeline=FakePipeline(cancel_after=checks_before_cancel))
                self.prefill(rows)
                self.assertEqual(self.session.talker_prefix_hits, 1)
                self.assertEqual(self.session.native_talkers[0].history,
                                 [row.tobytes() for row in rows])

    def test_partial_load_failure_cleanup_closes_every_acquired_resource(self):
        session = self.make_session(load=False)
        previous = len(FakeNativeTalker.created)
        FakeNativeTalker.fail_capacity = 128
        try:
            with self.assertRaisesRegex(RuntimeError, "native load failure"):
                session._load_native_talkers(self.models[256])
        finally:
            FakeNativeTalker.fail_capacity = None
        acquired = FakeNativeTalker.created[previous:]
        self.assertEqual([native.capacity for native in acquired], [64])
        session._close_loaded_resources()
        self.assertTrue(all(native.closed for native in acquired))
        self.assertTrue(session.cp.closed)
        self.assertTrue(session.decoder.closed)

    def test_close_attempts_all_resources_then_can_retry_failure(self):
        session = self.session
        session.cp.close_failures = 1
        session.native_talkers[1].close_failures = 1
        with self.assertRaisesRegex(RuntimeError, "predictor close failure"):
            session.close()
        self.assertFalse(session.cp.closed)
        self.assertTrue(session.native_talkers[0].closed)
        self.assertFalse(session.native_talkers[1].closed)
        self.assertTrue(session.native_talkers[2].closed)
        self.assertTrue(session.decoder.closed)
        session.close()
        self.assertTrue(session.closed)
        self.assertTrue(session.cp.closed)
        self.assertTrue(all(native.closed for native in session.native_talkers))
        self.assertEqual(session.cp.close_attempts, 2)
        self.assertEqual(session.native_talkers[1].close_attempts, 2)

    def test_session_guard_rejects_concurrent_generate_and_close(self):
        session = self.session
        session.guard.acquire()
        try:
            with self.assertRaisesRegex(RuntimeError, "concurrent"):
                session.generate("test", lambda pcm: None)
            with self.assertRaisesRegex(RuntimeError, "active generation"):
                session.close()
        finally:
            session.guard.release()
        self.assertFalse(session.closed)
        self.assertEqual(session.cp.close_attempts, 0)
        session.close()
        with self.assertRaisesRegex(RuntimeError, "closed or unusable"):
            session.generate("test", lambda pcm: None)
        self.assertTrue(session.guard.acquire(blocking=False))
        session.guard.release()

    def test_close_waits_for_stalled_decoder_callback(self):
        session = self.session
        session.stalled_pipeline = types.SimpleNamespace(
            thread=types.SimpleNamespace(is_alive=lambda: True))
        with self.assertRaisesRegex(RuntimeError, "callback is still active"):
            session.close()
        self.assertEqual(session.cp.close_attempts, 0)
        self.assertFalse(any(native.closed for native in session.native_talkers))
        session.stalled_pipeline = None
        session.close()


if __name__ == "__main__":
    unittest.main()
