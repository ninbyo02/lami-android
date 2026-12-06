import threading
import time
import unittest
import numpy as np

from playout import PlayoutLedger, ClockedPcmSink, simulate_trace

MS = 1_000_000


class LedgerTests(unittest.TestCase):
    def test_initial_buffering_excluded(self):
        result = simulate_trace([(0, 2400), (200 * MS, 2400)], startup_ms=200,
                                eos_ns=250 * MS)
        self.assertEqual(result['first_playback_ms'], 200)
        self.assertEqual(result['underrun_count'], 0)
        self.assertEqual(result['playback_end_ms'], 400)

    def test_exact_boundary_is_not_gap(self):
        result = simulate_trace([(0, 2400), (100 * MS, 2400)], startup_ms=0,
                                eos_ns=200 * MS)
        self.assertEqual(result['underrun_count'], 0)

    def test_recovered_gaps_counted_once(self):
        result = simulate_trace([(0, 2400), (350 * MS, 2400), (700 * MS, 2400)],
                                startup_ms=0, eos_ns=800 * MS)
        self.assertEqual(result['underrun_count'], 2)
        self.assertEqual(result['underrun_total_ms'], 500)
        self.assertEqual(result['underrun_max_ms'], 250)

    def test_late_eos_tail_is_not_gap(self):
        result = simulate_trace([(0, 2400)], startup_ms=0, eos_ns=900 * MS)
        self.assertEqual(result['underrun_count'], 0)
        self.assertEqual(result['trailing_empty_wait_ms'], 800)
        self.assertEqual(result['playback_end_ms'], 100)

    def test_interphrase_gap_is_gap(self):
        result = simulate_trace([(0, 2400), (900 * MS, 2400)], startup_ms=0,
                                eos_ns=1200 * MS)
        self.assertEqual(result['underrun_count'], 1)
        self.assertEqual(result['underrun_total_ms'], 800)

    def test_empty_stream(self):
        result = simulate_trace([], eos_ns=100 * MS)
        self.assertIsNone(result['first_playback_ms'])
        self.assertEqual(result['underrun_count'], 0)
        self.assertEqual(result['audio_frames'], 0)

    def test_eos_flushes_short_initial_buffer(self):
        result = simulate_trace([(0, 2400)], startup_ms=480, eos_ns=150 * MS)
        self.assertEqual(result['first_playback_ms'], 150)
        self.assertEqual(result['startup_reason'], 'short_stream_eos')

    def test_startup_deadline_does_not_wait_indefinitely(self):
        result = simulate_trace([(0, 2400), (5000 * MS, 2400)], startup_ms=480,
                                startup_deadline_ms=1000, eos_ns=5100 * MS)
        self.assertEqual(result['first_playback_ms'], 1000)
        self.assertEqual(result['startup_reason'], 'startup_deadline')
        self.assertEqual(result['underrun_total_ms'], 3900)

    def test_first_signal_is_not_first_pcm(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(2400, 0, 0)
        ledger.append(2400, 50 * MS, 50 * MS, 1200)
        ledger.finish(100 * MS)
        result = ledger.report(0)
        self.assertEqual(result['first_pcm_ms'], 0)
        self.assertEqual(result['first_non_silent_pcm_ms'], 50)
        self.assertEqual(result['first_non_silent_playback_ms'], 150)

    def test_intentional_pause_excluded(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(4800, 0, 0)
        ledger.pause(100 * MS)
        ledger.resume(600 * MS)
        ledger.append(2400, 700 * MS, 700 * MS)
        ledger.finish(800 * MS)
        result = ledger.report(0)
        self.assertEqual(result['underrun_count'], 0)
        self.assertEqual(result['intentional_pause_ms'], 500)
        self.assertEqual(result['playback_end_ms'], 800)

    def test_reject_after_eos(self):
        ledger = PlayoutLedger()
        ledger.finish(0)
        with self.assertRaises(RuntimeError):
            ledger.append(2, 1, 1)

    def test_late_clock_tick_cannot_erase_prior_gap(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(2400, 0, 0)
        ledger.append(2400, 350 * MS, 350 * MS)
        ledger.tick(500 * MS)
        ledger.finish(550 * MS)
        self.assertEqual(ledger.report(0)['underrun_total_ms'], 250)

    def test_pause_moves_future_signal(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(4800, 0, 0, 3600)
        ledger.pause(100 * MS)
        ledger.resume(600 * MS)
        self.assertEqual(ledger.report(0)['first_non_silent_playback_ms'], 650)
        self.assertEqual(ledger.played_frames(650 * MS), 3600)

    def test_pause_empty_cannot_hide_starvation(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(2400, 0, 0)
        with self.assertRaises(RuntimeError):
            ledger.pause(200 * MS)

    def test_tiny_tail_samples_all_played(self):
        ledger = PlayoutLedger(startup_ms=0)
        ledger.append(2, 0, 0)
        self.assertEqual(ledger.played_frames(ledger.end_ns), 2)


class ClockTests(unittest.TestCase):
    def test_bounded_stream_preserves_every_sample(self):
        sink = ClockedPcmSink(origin_ns=time.monotonic_ns(), startup_ms=20, capacity_ms=100)
        source = np.arange(4800, dtype=np.float32) / 4800
        sink.put(source)
        sink.finish(timeout=3)
        self.assertTrue(np.array_equal(np.concatenate(sink.pcm), source))
        result = sink.report()
        self.assertLessEqual(result['maximum_buffer_frames'], 2400)
        self.assertEqual(result['audio_frames'], 4800)
        self.assertTrue(sink.completed.is_set())

    def test_cancel_unblocks_producer(self):
        cancel = threading.Event()
        sink = ClockedPcmSink(origin_ns=time.monotonic_ns(), startup_ms=0, capacity_ms=100,
                              cancel_event=cancel)
        errors = []
        def write():
            try:
                sink.put(np.zeros(240000, dtype=np.float32))
            except BaseException as exc:
                errors.append(exc)
        worker = threading.Thread(target=write)
        worker.start()
        time.sleep(.03)
        sink.cancel()
        stopped = sink.stopped_ns
        sink.cancel()
        self.assertEqual(stopped, sink.stopped_ns)
        worker.join(1)
        self.assertFalse(worker.is_alive())
        self.assertIsInstance(errors[0], InterruptedError)

    def test_nonfinite_rejected(self):
        sink = ClockedPcmSink(origin_ns=time.monotonic_ns())
        try:
            with self.assertRaises(ValueError):
                sink.put(np.array([float('nan')], dtype=np.float32))
        finally:
            sink.cancel()


if __name__ == '__main__':
    unittest.main()
