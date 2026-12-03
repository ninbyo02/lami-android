"""Owned PipeWire/PulseAudio null sink: actual server callbacks, no speaker output."""
from __future__ import annotations

from collections import deque
import os
import re
import select
import subprocess
import threading
import time
import uuid

import numpy as np


class PulseNullSink:
    def __init__(self, *, origin_ns, server="unix:/run/user/1000/pulse/native", rate=24000,
                 startup_ms=480, capacity_ms=2000, startup_deadline_ms=2000,
                 cancel_event=None, on_event=None):
        if startup_ms > capacity_ms or capacity_ms <= 0:
            raise ValueError("Invalid null-sink buffer bound")
        self.origin_ns = origin_ns
        self.server = server
        self.rate = rate
        self.start_frames = max(1, round(rate * startup_ms / 1000))
        self.capacity_bytes = round(rate * capacity_ms / 1000) * 4
        self.deadline_ns = round(startup_deadline_ms * 1e6)
        self.cancel_event = cancel_event or threading.Event()
        self.on_event = on_event or (lambda event: None)
        self.name = "lami_stream_measure_" + uuid.uuid4().hex[:12]
        self.module = None
        self.process = None
        self.queue = deque()
        self.queued_bytes = 0
        self.first_pcm_ns = None
        self.started_ns = None
        self.eos_ns = None
        self.stop = False
        self.done = False
        self.failure = None
        self.total_frames = 0
        self.blocked_ns = 0
        self.raw_events = []
        self.cv = threading.Condition()
        self.reader = None
        self.writer = None
        self.default_before = self._pactl("get-default-sink").strip()
        try:
            self.module = self._pactl("load-module", "module-null-sink",
                "sink_name=" + self.name, "rate=" + str(rate), "channels=1",
                "sink_properties=device.description=LamiStreamMeasurement").strip()
            if not self.module.isdigit():
                raise RuntimeError("Unexpected PulseAudio module ID")
            self.default_after_create = self._pactl("get-default-sink").strip()
            if self.default_after_create != self.default_before:
                raise RuntimeError("Creating measurement sink unexpectedly changed the default sink")
            command = ["pacat", "--playback", "--raw", "--verbose", "--server=" + server,
                "--device=" + self.name, "--client-name=LamiStreamingValidation",
                "--stream-name=QwenActualGeneratedPCM", "--rate=" + str(rate),
                "--format=float32le", "--channels=1", "--latency-msec=20", "--process-time-msec=10"]
            self.process = subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.DEVNULL,
                                            stderr=subprocess.PIPE, bufsize=0)
            os.set_blocking(self.process.stdin.fileno(), False)
            self.pipe_bytes = None
            try:
                import fcntl
                fcntl.fcntl(self.process.stdin.fileno(), fcntl.F_SETPIPE_SZ, 4096)
                self.pipe_bytes = fcntl.fcntl(self.process.stdin.fileno(), fcntl.F_GETPIPE_SZ)
            except OSError:
                pass
            self.command = command
            self.reader = threading.Thread(target=self._read_stderr, name="pulse-callback-log", daemon=True)
            self.writer = threading.Thread(target=self._write_loop, name="pulse-pcm-writer", daemon=True)
            self.reader.start()
            self.writer.start()
        except BaseException:
            self.cancel()
            self._remove_module()
            raise

    def _pactl(self, *args):
        return subprocess.check_output(["pactl", "--server=" + self.server, *args],
                                       text=True, stderr=subprocess.STDOUT, timeout=10)

    def _read_stderr(self):
        pending = bytearray()
        while True:
            byte = self.process.stderr.read(1)
            if not byte:
                break
            if byte in (b"\r", b"\n"):
                if pending:
                    line = pending.decode("utf-8", errors="replace")
                    pending.clear()
                    timestamp = time.monotonic_ns()
                    event = dict(monotonic_ns=timestamp, line=line)
                    self.raw_events.append(event)
                    if "Stream underrun." in line or "Stream started." in line or "stream drained" in line:
                        self.on_event(dict(event="pulse_callback", **event))
            else:
                pending.extend(byte)
        if pending:
            self.raw_events.append(dict(monotonic_ns=time.monotonic_ns(),
                line=pending.decode("utf-8", errors="replace")))

    def _write_loop(self):
        try:
            while True:
                with self.cv:
                    while not self.queue and not self.done and not self.stop and not self.cancel_event.is_set():
                        self.cv.wait(.02)
                    if self.stop or self.cancel_event.is_set():
                        break
                    if self.started_ns is None:
                        reserve = self.queued_bytes >= self.start_frames * 4
                        expired = self.first_pcm_ns is not None and self.deadline_ns and (
                            time.monotonic_ns() - self.first_pcm_ns >= self.deadline_ns)
                        if not reserve and not expired and not self.done:
                            self.cv.wait(.01)
                            continue
                        if self.queue:
                            self.started_ns = time.monotonic_ns()
                    if not self.queue and self.done:
                        break
                    data = self.queue.popleft()
                    self.queued_bytes -= len(data)
                    self.cv.notify_all()
                view = memoryview(data)
                while view and not self.stop and not self.cancel_event.is_set():
                    if self.process.poll() is not None:
                        raise RuntimeError("pacat exited before PCM was submitted")
                    ready = select.select([], [self.process.stdin.fileno()], [], .05)[1]
                    if not ready:
                        continue
                    try:
                        count = os.write(self.process.stdin.fileno(), view)
                    except BlockingIOError:
                        continue
                    view = view[count:]
            self.process.stdin.close()
        except BaseException as exc:
            self.failure = exc
            self.cancel_event.set()
        finally:
            with self.cv:
                self.cv.notify_all()

    def put(self, samples):
        available = time.monotonic_ns()
        values = np.asarray(samples, dtype="<f4").reshape(-1)
        if not np.isfinite(values).all():
            raise ValueError('Non-finite PCM')
        raw = values.tobytes()
        if not raw:
            return
        if len(raw) % 4:
            raise ValueError("Misaligned PCM")
        # Queue includes at most capacity plus one in-flight <=50 ms writer piece.
        stride = min(self.capacity_bytes, max(4, self.rate // 20 * 4))
        for start in range(0, len(raw), stride):
            piece = raw[start:start + stride]
            began = time.monotonic_ns()
            with self.cv:
                while self.queued_bytes + len(piece) > self.capacity_bytes:
                    if self.failure or self.stop or self.cancel_event.is_set():
                        raise InterruptedError("Null sink stopped") from self.failure
                    self.cv.wait(.02)
                if self.done or self.stop or self.cancel_event.is_set():
                    raise InterruptedError("Null sink stopped")
                if self.first_pcm_ns is None:
                    self.first_pcm_ns = available
                self.blocked_ns += time.monotonic_ns() - began
                self.queue.append(piece)
                self.queued_bytes += len(piece)
                self.total_frames += len(piece) // 4
                self.cv.notify_all()

    def end_input(self):
        with self.cv:
            self.done = True
            self.eos_ns = time.monotonic_ns()
            self.cv.notify_all()

    def drain(self, timeout=300):
        self.writer.join(timeout)
        if self.writer.is_alive():
            self.cancel()
            raise TimeoutError("Null sink PCM writer did not stop")
        if self.failure is not None:
            self.cancel()
            raise RuntimeError("Null sink writer failed") from self.failure
        try:
            code = self.process.wait(timeout=timeout)
            self.reader.join(2)
            if code != 0:
                raise RuntimeError(f"pacat failed with exit code {code}")
        finally:
            self._remove_module()

    def finish(self, timeout=300):
        self.end_input()
        self.drain(timeout)

    def cancel(self):
        with self.cv:
            self.stop = True
            self.cv.notify_all()
        if self.process is not None and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(2)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(2)
        if self.writer is not None:
            self.writer.join(2)
        if self.reader is not None:
            self.reader.join(2)
        self._remove_module()

    def _remove_module(self):
        if self.module is not None:
            module, self.module = self.module, None
            self._pactl("unload-module", module)
        self.default_after_cleanup = self._pactl("get-default-sink").strip()

    def report(self):
        first_started = None
        underflow = None
        recovered = []
        ignored_initial = 0
        for event in self.raw_events:
            line, timestamp = event["line"], event["monotonic_ns"]
            if self.started_ns is None or timestamp < self.started_ns:
                if "Stream underrun." in line:
                    ignored_initial += 1
                continue
            if "Stream started." in line:
                if first_started is None:
                    first_started = timestamp
                    underflow = None
                elif underflow is not None:
                    recovered.append(dict(start_ms=(underflow - self.origin_ns) / 1e6,
                        end_ms=(timestamp - self.origin_ns) / 1e6,
                        duration_ms=(timestamp - underflow) / 1e6))
                    underflow = None
            elif "Stream underrun." in line:
                if first_started is None:
                    ignored_initial += 1
                elif underflow is None:
                    underflow = timestamp
        latencies = [float(match.group(1)) / 1000 for event in self.raw_events
                     if (match := re.search(r'Latency: ([0-9.]+) usec', event['line']))]
        return dict(measurement="actual PipeWire/PulseAudio null-sink callback notifications; Python stderr receipt timestamps, not exact server callback/acoustic times",
            first_server_started_ms=None if first_started is None else (first_started - self.origin_ns) / 1e6,
            producer_first_pcm_ms=None if self.first_pcm_ns is None else (self.first_pcm_ns - self.origin_ns) / 1e6,
            writer_start_ms=None if self.started_ns is None else (self.started_ns - self.origin_ns) / 1e6,
            recovered_underrun_count=len(recovered), recovered_underrun_total_ms=sum(x["duration_ms"] for x in recovered),
            recovered_underrun_max_ms=max((x["duration_ms"] for x in recovered), default=0),
            recovered_underruns=recovered, ignored_pre_start_underruns=ignored_initial,
            unresumed_terminal_underrun_excluded=underflow is not None,
            submitted_frames=self.total_frames, producer_block_ms=self.blocked_ns / 1e6,
            requested_server_latency_ms=20, requested_process_time_ms=10,
            pipe_capacity_bytes=self.pipe_bytes, application_queue_capacity_bytes=self.capacity_bytes,
            writer_inflight_max_ms=50, default_sink_before=self.default_before,
            default_sink_after=getattr(self, "default_after_cleanup", None),
            default_sink_unchanged=getattr(self, "default_after_cleanup", None) == self.default_before,
            owned_sink_name=self.name, owned_module_unloaded=self.module is None,
            observed_latency_min_ms=min(latencies) if latencies else None,
            observed_latency_max_ms=max(latencies) if latencies else None,
            negotiated_buffer_log=[event['line'] for event in self.raw_events if 'Buffer metrics:' in event['line']],
            raw_callbacks=self.raw_events, command=self.command)
