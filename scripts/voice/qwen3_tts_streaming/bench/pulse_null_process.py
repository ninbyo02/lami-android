"""Optional process-isolated Pulse PCM sender; no model or parent feeder thread.

The child owns PulseNullSink and its bounded queue. A PCM acknowledgement means
the child's bounded queue accepted that exact payload. Parent and child timestamps
use this host's CLOCK_MONOTONIC. Existing pulse_null.py remains unchanged.
"""
from __future__ import annotations

import argparse
import importlib
import json
import os
from pathlib import Path
import select
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import traceback

import numpy as np

_HEADER = struct.Struct("!I")
_MAX_PACKET = 4 * 1024 * 1024


def _send(sock, value):
    payload = json.dumps(value, ensure_ascii=False).encode("utf-8")
    if len(payload) > _MAX_PACKET:
        raise ValueError("IPC response exceeds limit")
    sock.sendall(_HEADER.pack(len(payload)) + payload)


def _exact(sock, length, before_wait=None, deadline=None):
    pieces = bytearray()
    while len(pieces) < length:
        if before_wait is not None:
            before_wait()
        if deadline is not None and time.monotonic() >= deadline:
            raise TimeoutError("PCM child IPC timed out")
        if not select.select([sock], [], [], .05)[0]:
            continue
        part = sock.recv(length - len(pieces))
        if not part:
            raise EOFError("PCM child IPC closed")
        pieces.extend(part)
    return bytes(pieces)


def _receive(sock, before_wait=None, deadline=None):
    length = _HEADER.unpack(_exact(sock, _HEADER.size, before_wait, deadline))[0]
    if not 0 < length <= _MAX_PACKET:
        raise ValueError("Invalid IPC packet length")
    return json.loads(_exact(sock, length, before_wait, deadline).decode("utf-8"))


class PulseNullSink:
    """API-compatible optional proxy; PCM transport uses synchronous send/ACK."""
    def __init__(self, *, origin_ns, server="unix:/run/user/1000/pulse/native",
                 rate=24000, startup_ms=480, capacity_ms=2000,
                 startup_deadline_ms=2000, cancel_event=None, on_event=None,
                 _backend="pulse_null:PulseNullSink", _timeout=30):
        if rate <= 0 or startup_ms < 0 or startup_ms > capacity_ms or capacity_ms <= 0:
            raise ValueError("Invalid process sink configuration")
        self._origin_ns = int(origin_ns)
        self.rate = rate
        self.server = server
        self.cancel_event = cancel_event or threading.Event()
        self.on_event = on_event or (lambda event: None)
        self._timeout = float(_timeout)
        self._io_lock = threading.Lock()
        self._cancel_lock = threading.Lock()
        self._stop = threading.Event()
        self._cancel_sent = False
        self._ended = False
        self._drained = False
        self._report = None
        self._events = []
        self._pending_events = []
        self._event_lock = threading.Lock()
        self._callback_errors = []
        self._watcher_stop = threading.Event()
        self._cancel_watcher = None
        self._accepted_frames = 0
        self._rpc_count = 0
        self._next_request = 0
        self._stderr_text = ""
        self._owned = {}
        self._cleanup_errors = []
        self._backend = _backend
        self._stderr = tempfile.TemporaryFile()
        self._data, child_data = socket.socketpair()
        self._control, child_control = socket.socketpair()
        self._control.setblocking(False)
        self._data.settimeout(self._timeout)
        # A small transport bound plus one outstanding <=50 ms payload.
        self._data.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 8192)
        config = dict(origin_ns=origin_ns, server=server, rate=rate,
            startup_ms=startup_ms, capacity_ms=capacity_ms,
            startup_deadline_ms=startup_deadline_ms)
        command = [sys.executable, "-u", str(Path(__file__).resolve()), "--worker",
            "--data-fd", str(child_data.fileno()), "--control-fd", str(child_control.fileno()),
            "--backend", _backend, "--config", json.dumps(config)]
        self.process = None
        try:
            self.process = subprocess.Popen(command, pass_fds=(child_data.fileno(), child_control.fileno()),
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=self._stderr,
                start_new_session=True)
            child_data.close()
            child_control.close()
            hello = self._response(time.monotonic() + self._timeout)
            if hello.get("kind") != "ready" or not hello.get("ok"):
                raise RuntimeError("PCM child initialization failed: " + str(hello.get("error", hello)))
            self.child_pid = hello["pid"]
            self._owned.update(hello.get("ownership", {}))
            self._cancel_watcher = threading.Thread(target=self._watch_cancellation,
                name="pcm-helper-cancel-forwarder", daemon=True)
            self._cancel_watcher.start()
        except BaseException:
            child_data.close()
            child_control.close()
            self.cancel()
            raise

    @property
    def origin_ns(self):
        return self._origin_ns

    @origin_ns.setter
    def origin_ns(self, value):
        value = int(value)
        if self._accepted_frames:
            raise RuntimeError("Set request origin before submitting PCM")
        self._rpc({"op": "origin", "value": value})
        self._origin_ns = value

    def _watch_cancellation(self):
        while not self._watcher_stop.is_set():
            if self.cancel_event.wait(.05):
                self._notify_cancel()
                return

    def _notify_cancel(self):
        if self.cancel_event.is_set() or self._stop.is_set():
            with self._cancel_lock:
                if not self._cancel_sent:
                    try:
                        self._control.send(b"C")
                    except (BrokenPipeError, OSError):
                        pass
                    self._cancel_sent = True

    def _response(self, deadline):
        while True:
            result = _receive(self._data, self._notify_cancel, deadline)
            if result.get("kind") == "ownership":
                self._owned.update(result["ownership"])
                continue
            with self._event_lock:
                self._events.extend(result.get("events", []))
                self._pending_events.extend(result.get("events", []))
            if "report" in result:
                self._report = result["report"]
            return result

    def _emit_pending(self, suppress=False):
        with self._event_lock:
            pending, self._pending_events = self._pending_events, []
        for event in pending:
            try:
                self.on_event(event)
            except BaseException as exc:
                self._callback_errors.append(str(exc))
                if not suppress:
                    self.cancel()
                    raise

    def _rpc(self, request, timeout=None):
        with self._io_lock:
            if self._drained:
                raise RuntimeError("PCM child already drained")
            self._notify_cancel()
            if self._stop.is_set() or self.cancel_event.is_set():
                raise InterruptedError("PCM child cancelled")
            self._next_request += 1
            request = dict(request, sequence=self._next_request)
            deadline = time.monotonic() + (self._timeout if timeout is None else timeout)
            _send(self._data, request)
            result = self._response(deadline)
            self._rpc_count += 1
            if not result.get("ok"):
                if self._stop.is_set() or self.cancel_event.is_set():
                    raise InterruptedError("PCM child cancelled")
                raise RuntimeError("PCM child failed: " + str(result.get("error", result)))
            if result.get("sequence") != request["sequence"] or result.get("op") != request["op"]:
                raise RuntimeError("PCM acknowledgement sequence mismatch")
            if self._stop.is_set() or self.cancel_event.is_set():
                self._notify_cancel()
                raise InterruptedError("PCM child cancelled")
        self._emit_pending()
        if self._stop.is_set() or self.cancel_event.is_set():
            self._notify_cancel()
            raise InterruptedError("PCM child cancelled")
        return result

    def put(self, samples):
        if self._ended:
            raise RuntimeError("PCM after EOS")
        values = np.asarray(samples, dtype="<f4").reshape(-1)
        if not np.isfinite(values).all():
            raise ValueError("Non-finite PCM")
        piece_frames = max(1, min(self.rate // 20, round(self.rate * 2)))
        # Hex is simple bounded framing, not a background serialization feeder.
        # At 24kHz this is 192kB/s on the local socket; PCM itself is 96kB/s.
        for start in range(0, len(values), piece_frames):
            raw = values[start:start + piece_frames].tobytes()
            result = self._rpc({"op": "pcm", "hex": raw.hex()})
            frames = len(raw) // 4
            if result.get("accepted_frames") != frames:
                raise RuntimeError("PCM acceptance count mismatch")
            self._accepted_frames += frames

    def end_input(self):
        if self._ended:
            raise RuntimeError("Duplicate PCM EOS")
        self._rpc({"op": "eos"})
        self._ended = True

    def drain(self, timeout=300):
        if self._drained:
            return
        if not self._ended:
            raise RuntimeError("PCM drain requires EOS")
        self._rpc({"op": "drain", "timeout": timeout}, timeout=timeout + 20)
        self.process.wait(timeout=5)
        if self.process.returncode:
            raise RuntimeError("PCM helper exited unsuccessfully")
        self._drained = True
        self._close_transport()
        if self._report.get("submitted_frames") != self._accepted_frames:
            raise RuntimeError("Parent/child accepted PCM counts differ")

    def finish(self, timeout=300):
        self.end_input()
        self.drain(timeout)

    def _fallback_cleanup(self):
        # Only a module with this exact child-announced sink name is ours.
        name = self._owned.get("name")
        if self._backend != "pulse_null:PulseNullSink" or not name:
            return
        if not name.startswith("lami_stream_measure_") or not name.replace("_", "").isalnum():
            self._cleanup_errors.append("Invalid owned sink name; cleanup refused")
            return
        try:
            text = subprocess.check_output(["pactl", "--server=" + self.server,
                "list", "short", "modules"], text=True, stderr=subprocess.STDOUT, timeout=10)
            for line in text.splitlines():
                parts = line.split("\t")
                if len(parts) >= 3 and parts[1] == "module-null-sink":
                    if "sink_name=" + name not in parts[2].split():
                        continue
                    subprocess.run(["pactl", "--server=" + self.server, "unload-module", parts[0]],
                        check=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10)
        except BaseException as exc:
            self._cleanup_errors.append(str(exc))

    def cancel(self):
        self._stop.set()
        self._notify_cancel()
        process = self.process
        if process is not None:
            deadline = time.monotonic() + 20
            # Drain final responses while waiting: a large report must not block
            # child cleanup. A producer RPC, if active, remains the sole reader.
            while process.poll() is None and time.monotonic() < deadline:
                acquired = self._io_lock.acquire(blocking=False)
                if acquired:
                    try:
                        if self._data.fileno() >= 0 and select.select([self._data], [], [], .05)[0]:
                            self._response(deadline)
                    except (EOFError, OSError, TimeoutError, ValueError):
                        pass
                    finally:
                        self._io_lock.release()
                else:
                    time.sleep(.01)
            if process.poll() is None:
                self._signal_owned_group(signal.SIGTERM)
                try:
                    process.wait(timeout=2)
                except subprocess.TimeoutExpired:
                    self._signal_owned_group(signal.SIGKILL)
                    process.wait(timeout=2)
            with self._io_lock:
                if self._data.fileno() >= 0:
                    try:
                        while True:
                            self._response(time.monotonic() + 1)
                    except (EOFError, OSError, TimeoutError, ValueError):
                        pass
            if not self._drained:
                self._signal_owned_group(signal.SIGTERM)
                time.sleep(.02)
                self._signal_owned_group(signal.SIGKILL)
            self._fallback_cleanup()
        self._close_transport()
        self._emit_pending(suppress=True)

    def _signal_owned_group(self, sig):
        # The helper starts a new session; only it and its own descendants use
        # this group. This also stops pacat if the helper crashed unexpectedly.
        if self.process is not None:
            try:
                os.killpg(self.process.pid, sig)
            except ProcessLookupError:
                pass

    def _close_transport(self):
        self._watcher_stop.set()
        if self._cancel_watcher is not None and self._cancel_watcher is not threading.current_thread():
            self._cancel_watcher.join(.2)
        self._data.close()
        self._control.close()
        if not self._stderr.closed:
            size = self._stderr.seek(0, 2)
            self._stderr.seek(max(0, size - 4096))
            self._stderr_text = self._stderr.read(4096).decode("utf-8", errors="replace")
            self._stderr.close()

    def report(self):
        if self.cancel_event.is_set() and not self._drained:
            self.cancel()
        if self.process is not None and self.process.poll() is None:
            self._rpc({"op": "report"})
        result = dict(self._report or {})
        result.update(process_isolated=True, helper_pid=getattr(self, "child_pid", None),
            helper_exit_code=None if self.process is None else self.process.poll(),
            transport="synchronous framed socket request/acceptance ACK; no parent feeder thread",
            parent_acknowledged_frames=self._accepted_frames,
            transport_rpc_count=self._rpc_count, cleanup_errors=list(self._cleanup_errors),
            helper_cancelled=(self._stop.is_set() or self.cancel_event.is_set()) and not self._drained,
            helper_stderr_tail=self._stderr_text, callback_errors=list(self._callback_errors),
            callback_timestamp_origin="child process monotonic_ns at stderr receipt",
            measurement_limit="Null audio-server sink; not speakers/acoustic onset. Process isolation cannot fix slow PCM production.")
        return result


def _worker(data_fd, control_fd, config, backend):
    data = socket.socket(fileno=data_fd)
    data.settimeout(30)
    control = socket.socket(fileno=control_fd)
    cancelled = threading.Event()
    cancelled_done = threading.Event()
    cancel_once = threading.Lock()
    holder = {}
    events = []
    event_lock = threading.Lock()
    event_cursor = 0
    ownership = {}
    drained = False

    def record(event):
        with event_lock:
            events.append(dict(event, callback_process_pid=os.getpid()))

    def event_delta():
        nonlocal event_cursor
        with event_lock:
            result = events[event_cursor:]
            event_cursor = len(events)
        return result

    def cancel_sink():
        if cancel_once.acquire(blocking=False):
            try:
                sink = holder.get("sink")
                if sink is not None:
                    sink.cancel()
            except BaseException as exc:
                holder["cleanup_error"] = str(exc)
            finally:
                cancelled_done.set()
        else:
            cancelled_done.wait(20)

    def control_loop():
        try:
            control.recv(1)
        except OSError:
            pass
        cancelled.set()
        # Wait for construction to finish so ownership/lifecycle remain coherent.
        holder["constructed"].wait()
        cancel_sink()
        try:
            data.shutdown(socket.SHUT_RD)
        except OSError:
            pass

    def snapshot():
        sink = holder.get("sink")
        result = {} if sink is None else sink.report()
        if "cleanup_error" in holder:
            result["helper_cleanup_error"] = holder["cleanup_error"]
        return result

    holder["constructed"] = threading.Event()
    watcher = threading.Thread(target=control_loop, name="pcm-helper-control", daemon=True)
    watcher.start()
    try:
        module_name, class_name = backend.split(":", 1)
        base = getattr(importlib.import_module(module_name), class_name)
        if backend == "pulse_null:PulseNullSink":
            class OwnedSink(base):
                def _pactl(self, *args):
                    if args and args[0] == "load-module":
                        for arg in args:
                            if arg.startswith("sink_name="):
                                ownership["name"] = arg.split("=", 1)[1]
                        _send(data, {"kind": "ownership", "ownership": dict(ownership)})
                    value = super()._pactl(*args)
                    if args and args[0] == "load-module":
                        ownership["module"] = value.strip()
                        _send(data, {"kind": "ownership", "ownership": dict(ownership)})
                    return value
            factory = OwnedSink
        else:
            factory = base
        sink = factory(**config, cancel_event=cancelled, on_event=record)
        holder["sink"] = sink
        holder["constructed"].set()
        _send(data, dict(kind="ready", ok=True, pid=os.getpid(), ownership=ownership))
        while not cancelled.is_set():
            request = _receive(data)
            op = request.get("op")
            response = {"ok": True, "op": op, "sequence": request.get("sequence")}
            if op == "pcm":
                raw = bytes.fromhex(request["hex"])
                if not raw or len(raw) % 4 or len(raw) > max(4, config["rate"] // 20 * 4):
                    raise ValueError("Invalid PCM request size")
                sink.put(np.frombuffer(raw, dtype="<f4"))
                response["accepted_frames"] = len(raw) // 4
            elif op == "origin":
                sink.origin_ns = int(request["value"])
            elif op == "eos":
                sink.end_input()
            elif op == "drain":
                sink.drain(float(request["timeout"]))
                drained = True
                response["report"] = snapshot()
            elif op == "report":
                response["report"] = snapshot()
            else:
                raise ValueError("Unknown PCM command")
            response["events"] = event_delta()
            _send(data, response)
            if drained:
                break
    except BaseException as exc:
        holder["constructed"].set()
        cancelled.set()
        cancel_sink()
        try:
            data.settimeout(1)
            _send(data, dict(kind="final", ok=False, error=str(exc),
                traceback=traceback.format_exc(), report=snapshot(), events=event_delta()))
        except (BrokenPipeError, OSError):
            pass
    finally:
        holder["constructed"].set()
        if not drained:
            cancelled.set()
            cancel_sink()
            # Cancellation may exit the loop without an exception.
            try:
                data.settimeout(1)
                _send(data, dict(kind="final", ok=False, error="PCM helper cancelled",
                    report=snapshot(), events=event_delta()))
            except (BrokenPipeError, OSError):
                pass
        data.close()
        control.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--worker", action="store_true", required=True)
    parser.add_argument("--data-fd", type=int, required=True)
    parser.add_argument("--control-fd", type=int, required=True)
    parser.add_argument("--config", required=True)
    parser.add_argument("--backend", default="pulse_null:PulseNullSink")
    args = parser.parse_args()
    _worker(args.data_fd, args.control_fd, json.loads(args.config), args.backend)
