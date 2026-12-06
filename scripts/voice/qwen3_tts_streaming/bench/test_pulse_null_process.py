"""Model-free process/IPC tests. Fake backend uses the real bounded software sink."""
import hashlib
import json
import os
import socket
import struct
import subprocess
import sys
from pathlib import Path
import threading
import time
import unittest

import numpy as np

from pulse_null_process import PulseNullSink, _MAX_PACKET, _receive


class FakePulse:
    def __init__(self, *, origin_ns, server, rate, startup_ms, capacity_ms,
                 startup_deadline_ms, cancel_event, on_event):
        from playout import ClockedPcmSink
        self.sink = ClockedPcmSink(origin_ns=origin_ns, rate=rate,
            startup_ms=startup_ms, capacity_ms=capacity_ms,
            startup_deadline_ms=startup_deadline_ms,
            cancel_event=cancel_event, on_event=on_event)
        self.origin_ns = origin_ns

    @property
    def origin_ns(self):
        return self.sink.origin_ns

    @origin_ns.setter
    def origin_ns(self, value):
        self.sink.origin_ns = value

    def put(self, values):
        self.sink.put(values)

    def end_input(self):
        self.sink.end_input()

    def drain(self, timeout):
        self.sink.drain(timeout)

    def cancel(self):
        self.sink.cancel()

    def report(self):
        result = self.sink.report()
        values = np.concatenate(self.sink.pcm) if self.sink.pcm else np.empty(0, np.float32)
        result.update(submitted_frames=self.sink.ledger.total_frames,
            pcm_sha256=hashlib.sha256(values.astype("<f4").tobytes()).hexdigest(),
            request_origin_ns=self.origin_ns, backend_pid=os.getpid())
        return result


class ExplodingPulse(FakePulse):
    def put(self, values):
        raise ValueError("injected child PCM failure")


class LargeReportPulse(FakePulse):
    def report(self):
        return dict(super().report(), large_report_probe="x" * (1024 * 1024))


class GrandchildPulse(FakePulse):
    def __init__(self, **kwargs):
        super().__init__(**kwargs)
        self.grandchild = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
    def cancel(self):
        super().cancel()
        self.grandchild.terminate()
        self.grandchild.wait(2)
    def report(self):
        return dict(super().report(), grandchild_pid=self.grandchild.pid)


class InitializationFailure:
    def __init__(self, **kwargs):
        raise ValueError("injected child initialization failure")


class ProcessTests(unittest.TestCase):
    def make(self, **kwargs):
        defaults = dict(origin_ns=time.monotonic_ns(), startup_ms=20, capacity_ms=100,
            startup_deadline_ms=200, _backend="test_pulse_null_process:FakePulse", _timeout=5)
        defaults.update(kwargs)
        return PulseNullSink(**defaults)

    def test_acceptance_ack_bound_pcm_hash_origin_and_events(self):
        events = []
        sink = self.make(on_event=events.append)
        try:
            origin = time.monotonic_ns()
            sink.origin_ns = origin
            source = (np.arange(4800, dtype=np.float32) / 4800 - .5)
            began = time.monotonic()
            sink.put(source)
            elapsed = time.monotonic() - began
            self.assertGreater(elapsed, .06)
            sink.end_input()
            sink.drain(3)
            report = sink.report()
            self.assertEqual(report["pcm_sha256"], hashlib.sha256(source.astype("<f4").tobytes()).hexdigest())
            self.assertEqual(report["submitted_frames"], len(source))
            self.assertEqual(report["parent_acknowledged_frames"], len(source))
            self.assertEqual(report["unplayed_accepted_frames"], 0)
            self.assertLessEqual(report["maximum_buffer_frames"], 2400)
            self.assertEqual(report["request_origin_ns"], origin)
            self.assertNotEqual(report["backend_pid"], os.getpid())
            self.assertTrue(events)
            self.assertTrue(all(row["callback_process_pid"] == report["backend_pid"] for row in events))
            self.assertTrue(all(row["monotonic_ns"] >= origin for row in events))
            self.assertEqual(report["helper_exit_code"], 0)
        finally:
            sink.cancel()

    def test_cancel_unblocks_outstanding_acceptance_and_is_idempotent(self):
        sink = self.make()
        failures = []
        def produce():
            try:
                sink.put(np.ones(48000, np.float32))
            except BaseException as exc:
                failures.append(exc)
        thread = threading.Thread(target=produce)
        thread.start()
        time.sleep(.08)
        began = time.monotonic()
        sink.cancel()
        thread.join(2)
        self.assertFalse(thread.is_alive())
        self.assertLess(time.monotonic() - began, 3)
        self.assertTrue(failures)
        self.assertIsInstance(failures[0], InterruptedError)
        first_report = sink.report()
        self.assertLess(first_report["submitted_frames"], 48000)
        sink.cancel()
        self.assertEqual(sink.report()["submitted_frames"], first_report["submitted_frames"])
        self.assertIsNotNone(sink.process.poll())

    def test_child_failure_propagates_without_hanging(self):
        sink = self.make(_backend="test_pulse_null_process:ExplodingPulse")
        try:
            with self.assertRaisesRegex(RuntimeError, "injected child PCM failure"):
                sink.put(np.zeros(1200, np.float32))
        finally:
            sink.cancel()
        self.assertIsNotNone(sink.process.poll())

    def test_abrupt_child_exit_and_cleanup(self):
        sink = self.make()
        sink.process.kill()
        sink.process.wait(2)
        began = time.monotonic()
        sink.cancel()
        self.assertLess(time.monotonic() - began, 1)
        self.assertIsNotNone(sink.process.poll())

    def test_cancel_drains_large_final_report(self):
        sink = self.make(_backend="test_pulse_null_process:LargeReportPulse")
        began = time.monotonic()
        sink.cancel()
        self.assertLess(time.monotonic() - began, 3)
        self.assertEqual(len(sink.report()["large_report_probe"]), 1024 * 1024)

    def test_callback_can_cancel_without_deadlock(self):
        holder = {}
        def event(row):
            if row["event"] == "pcm_accepted":
                holder["sink"].cancel()
        sink = self.make(on_event=event)
        holder["sink"] = sink
        with self.assertRaises(InterruptedError):
            sink.put(np.zeros(1200, np.float32))
        self.assertIsNotNone(sink.process.poll())

    def test_callback_exception_still_cleans_up(self):
        def event(row):
            raise RuntimeError("injected callback exception")
        sink = self.make(on_event=event)
        with self.assertRaisesRegex(RuntimeError, "injected callback exception"):
            sink.put(np.zeros(1200, np.float32))
        self.assertIsNotNone(sink.process.poll())
        self.assertTrue(sink.report()["callback_errors"])

    def test_external_cancel_forwarded_without_pcm_rpc(self):
        event = threading.Event()
        sink = self.make(cancel_event=event)
        sink.put(np.zeros(1200, np.float32))
        event.set()
        sink.process.wait(2)
        sink.cancel()
        self.assertTrue(sink.report()["helper_cancelled"])

    def test_abrupt_child_exit_stops_owned_descendant(self):
        sink = self.make(_backend="test_pulse_null_process:GrandchildPulse")
        descendant = sink.report()["grandchild_pid"]
        sink.process.kill()
        sink.process.wait(2)
        sink.cancel()
        stat = Path("/proc") / str(descendant) / "stat"
        deadline = time.monotonic() + 2
        while stat.exists() and stat.read_text().split()[2] != "Z" and time.monotonic() < deadline:
            time.sleep(.01)
        self.assertTrue(not stat.exists() or stat.read_text().split()[2] == "Z")

    def test_initialization_failure(self):
        with self.assertRaisesRegex(RuntimeError, "injected child initialization failure"):
            self.make(_backend="test_pulse_null_process:InitializationFailure")

    def test_nonfinite_rejected_and_empty_stream_drained(self):
        sink = self.make()
        try:
            with self.assertRaisesRegex(ValueError, "Non-finite"):
                sink.put(np.array([np.nan], np.float32))
            sink.put(np.empty(0, np.float32))
            sink.end_input()
            sink.drain(2)
            self.assertEqual(sink.report()["submitted_frames"], 0)
        finally:
            sink.cancel()


class ProtocolTests(unittest.TestCase):
    def test_fragmented_header_and_body(self):
        left, right = socket.socketpair()
        value = {"text": "逐次音声", "ok": True}
        payload = json.dumps(value, ensure_ascii=False).encode()
        packet = struct.pack("!I", len(payload)) + payload
        def send():
            for byte in packet:
                left.sendall(bytes([byte]))
            left.close()
        thread = threading.Thread(target=send)
        thread.start()
        try:
            self.assertEqual(_receive(right, deadline=time.monotonic() + 1), value)
        finally:
            thread.join()
            right.close()

    def test_oversized_frame_rejected_before_body(self):
        left, right = socket.socketpair()
        try:
            left.sendall(struct.pack("!I", _MAX_PACKET + 1))
            with self.assertRaisesRegex(ValueError, "Invalid IPC"):
                _receive(right)
        finally:
            left.close()
            right.close()


if __name__ == "__main__":
    unittest.main()
