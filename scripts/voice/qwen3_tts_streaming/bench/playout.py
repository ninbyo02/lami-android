"""Bounded real-time software PCM playout; this is not an acoustic measurement."""
from __future__ import annotations

from dataclasses import dataclass, asdict
import hashlib
import math
from pathlib import Path
import threading
import time
import wave

import numpy as np


@dataclass
class Segment:
    index: int
    frames: int
    available_ns: int
    accepted_ns: int
    play_start_ns: int | None = None
    play_end_ns: int | None = None
    first_signal_offset: int | None = None


class PlayoutLedger:
    """Pure event ledger. A gap is committed only if later audio resumes.

    The last empty period before producer EOS is normal tail, not an underrun.
    Initial buffering is excluded. All arrivals are actual monotonic timestamps.
    """
    def __init__(self, rate=24000, startup_ms=480, startup_deadline_ms=2000):
        if rate <= 0 or startup_ms < 0 or startup_deadline_ms < 0:
            raise ValueError("Invalid playout configuration")
        self.rate = rate
        self.startup_frames = math.ceil(startup_ms * rate / 1000)
        self.deadline_ns = int(startup_deadline_ms * 1e6)
        self.segments: list[Segment] = []
        self.gaps: list[dict] = []
        self.first_pcm_ns = None
        self.first_signal_pcm_ns = None
        self.start_ns = None
        self.end_ns = None
        self.eos_ns = None
        self.start_reason = None
        self.pending_frames = 0
        self.total_frames = 0
        self.paused_ns = None
        self.pause_total_ns = 0
        self.pause_intervals = []
        self.first_signal_play_ns = None

    def _duration_ns(self, frames):
        return round(frames * 1e9 / self.rate)

    def _schedule(self, segment, now_ns):
        prior_end = self.end_ns
        start = max(now_ns, prior_end if prior_end is not None else now_ns)
        if prior_end is not None and now_ns > prior_end:
            self.gaps.append(dict(start_ns=prior_end, end_ns=now_ns,
                                  duration_ns=now_ns - prior_end))
        segment.play_start_ns = start
        segment.play_end_ns = start + self._duration_ns(segment.frames)
        self.end_ns = segment.play_end_ns
        if self.first_signal_play_ns is None and segment.first_signal_offset is not None:
            self.first_signal_play_ns = start + self._duration_ns(segment.first_signal_offset)

    def start(self, now_ns, reason):
        if self.start_ns is not None or not self.segments or self.paused_ns is not None:
            return
        self.start_ns = now_ns
        self.start_reason = reason
        for segment in self.segments:
            self._schedule(segment, now_ns)
        self.pending_frames = 0

    def tick(self, now_ns):
        if self.start_ns is None and self.first_pcm_ns is not None and self.deadline_ns:
            if now_ns - self.first_pcm_ns >= self.deadline_ns:
                self.start(now_ns, "startup_deadline")

    def append(self, frames, available_ns, accepted_ns, first_signal_offset=None):
        if self.eos_ns is not None:
            raise RuntimeError("PCM after producer EOS")
        if frames <= 0 or accepted_ns < available_ns:
            raise ValueError("Invalid PCM segment")
        if self.paused_ns is not None:
            raise RuntimeError("Append while deliberately paused is unsupported")
        if self.first_pcm_ns is None:
            self.first_pcm_ns = available_ns
        if first_signal_offset is not None:
            if not 0 <= first_signal_offset < frames:
                raise ValueError("Invalid signal offset")
            if self.first_signal_pcm_ns is None:
                self.first_signal_pcm_ns = available_ns
        segment = Segment(len(self.segments), frames, available_ns, accepted_ns,
                          first_signal_offset=first_signal_offset)
        self.segments.append(segment)
        self.total_frames += frames
        if self.start_ns is not None:
            self._schedule(segment, accepted_ns)
        else:
            self.pending_frames += frames
            if self.pending_frames >= max(1, self.startup_frames):
                self.start(accepted_ns, "reserve_ready")
            else:
                self.tick(accepted_ns)
        return segment

    def finish(self, now_ns):
        if self.eos_ns is not None:
            raise RuntimeError("Duplicate producer EOS")
        self.eos_ns = now_ns
        if self.paused_ns is not None:
            self.resume(now_ns)
        self.start(now_ns, "short_stream_eos")

    def queued_frames(self, now_ns):
        if self.start_ns is None:
            return self.pending_frames
        if self.paused_ns is not None:
            now_ns = self.paused_ns
        if self.end_ns is None:
            return 0
        return max(0, math.ceil((self.end_ns - now_ns) * self.rate / 1e9))

    def pause(self, now_ns):
        if self.paused_ns is not None:
            raise RuntimeError("Already paused")
        if self.start_ns is None or self.queued_frames(now_ns) == 0:
            raise RuntimeError("Pause requires active buffered playback")
        self.paused_ns = now_ns

    def resume(self, now_ns):
        if self.paused_ns is None or now_ns < self.paused_ns:
            raise RuntimeError("Not paused or clock moved backwards")
        pause_start = self.paused_ns
        shift = now_ns - pause_start
        if self.start_ns is not None:
            for segment in self.segments:
                if segment.play_end_ns is not None and segment.play_end_ns > pause_start:
                    if segment.play_start_ns >= pause_start:
                        segment.play_start_ns += shift
                    segment.play_end_ns += shift
            if self.end_ns is not None:
                self.end_ns += shift
            if self.first_signal_play_ns is not None and self.first_signal_play_ns >= pause_start:
                self.first_signal_play_ns += shift
        self.pause_total_ns += shift
        self.pause_intervals.append((pause_start, now_ns))
        self.paused_ns = None

    def played_frames(self, now_ns):
        if self.paused_ns is not None:
            now_ns = min(now_ns, self.paused_ns)
        total = 0
        for segment in self.segments:
            if segment.play_start_ns is None or now_ns <= segment.play_start_ns:
                continue
            if now_ns >= segment.play_end_ns:
                total += segment.frames
                continue
            stop = min(now_ns, segment.play_end_ns)
            duration = stop - segment.play_start_ns
            for first, last in self.pause_intervals:
                duration -= max(0, min(last, stop) - max(first, segment.play_start_ns))
            total += min(segment.frames, max(0, int(duration * self.rate // 1_000_000_000)))
        return total

    def report(self, origin_ns):
        relative = lambda value: None if value is None else (value - origin_ns) / 1e6
        gaps = [dict(start_ms=relative(x["start_ns"]), end_ms=relative(x["end_ns"]),
                     duration_ms=x["duration_ns"] / 1e6) for x in self.gaps]
        return dict(
            measurement="wall-clock software playout from measured PCM arrivals; not hardware/acoustic",
            sample_rate=self.rate, audio_frames=self.total_frames,
            audio_seconds=self.total_frames / self.rate,
            first_pcm_ms=relative(self.first_pcm_ns),
            first_non_silent_pcm_ms=relative(self.first_signal_pcm_ns),
            first_playback_ms=relative(self.start_ns),
            first_non_silent_playback_ms=relative(self.first_signal_play_ns),
            producer_eos_ms=relative(self.eos_ns), playback_end_ms=relative(self.end_ns),
            startup_reason=self.start_reason,
            startup_buffer_ms=None if self.start_ns is None else (self.start_ns - self.first_pcm_ns) / 1e6,
            underrun_count=len(gaps), underrun_total_ms=sum(x["duration_ms"] for x in gaps),
            underrun_max_ms=max((x["duration_ms"] for x in gaps), default=0.0),
            underruns=gaps, intentional_pause_ms=self.pause_total_ns / 1e6,
            trailing_empty_wait_ms=0 if self.eos_ns is None or self.end_ns is None else
                max(0, self.eos_ns - self.end_ns) / 1e6,
            segments=[asdict(x) for x in self.segments])


class ClockedPcmSink:
    """Clock thread consumes queued samples at 24kHz and wakes blocked producers.

    A finite startup deadline forces an early decision instead of hiding slow
    production behind indefinite buffering. Playback is silent/software only.
    """
    def __init__(self, *, origin_ns, rate=24000, startup_ms=480, capacity_ms=2000,
                 startup_deadline_ms=2000, on_event=None, cancel_event=None):
        if capacity_ms <= 0 or startup_ms > capacity_ms:
            raise ValueError("Startup reserve must fit the bounded PCM queue")
        self.origin_ns = origin_ns
        self.rate = rate
        self.capacity_frames = math.ceil(capacity_ms * rate / 1000)
        self.ledger = PlayoutLedger(rate, startup_ms, startup_deadline_ms)
        self.on_event = on_event or (lambda event: None)
        self.cancel_event = cancel_event or threading.Event()
        self.cv = threading.Condition()
        self.stop = False
        self.closed = False
        self.completed = threading.Event()
        self.failure = None
        self.pcm = []
        self.max_buffer_frames = 0
        self.blocked_ns = 0
        self.max_tick_lateness_ns = 0
        self.tick_count = 0
        self.started_notified = False
        self.stopped_ns = None
        self.thread = threading.Thread(target=self._run, name="pcm-clock", daemon=True)
        self.thread.start()

    def _event(self, name, now_ns=None, **details):
        self.on_event(dict(event=name, monotonic_ns=time.monotonic_ns() if now_ns is None else now_ns,
                           **details))

    def _check(self):
        if self.failure is not None:
            raise RuntimeError("PCM clock failed") from self.failure
        if self.cancel_event.is_set() or self.stop:
            raise InterruptedError("PCM playout cancelled")
        if self.closed:
            raise RuntimeError("PCM sink is closed")

    def _notify_started(self):
        if self.ledger.start_ns is not None and not self.started_notified:
            self.started_notified = True
            self._event("playback_started", self.ledger.start_ns, reason=self.ledger.start_reason)

    def _run(self):
        expected = time.monotonic_ns()
        try:
            with self.cv:
                while not self.stop and not self.cancel_event.is_set():
                    now = time.monotonic_ns()
                    self.max_tick_lateness_ns = max(self.max_tick_lateness_ns, max(0, now - expected))
                    self.tick_count += 1
                    self.ledger.tick(now)
                    self._notify_started()
                    self.cv.notify_all()
                    if self.ledger.eos_ns is not None and self.ledger.queued_frames(now) == 0:
                        self._event("playback_finished", self.ledger.end_ns or now)
                        break
                    expected = now + 10_000_000
                    self.cv.wait(0.01)
        except BaseException as exc:
            self.failure = exc
            self.cancel_event.set()
        finally:
            with self.cv:
                if self.cancel_event.is_set() or self.stop:
                    self.stopped_ns = self.stopped_ns or time.monotonic_ns()
                self.cv.notify_all()
            self.completed.set()

    def put(self, samples):
        available = time.monotonic_ns()
        values = np.asarray(samples, dtype=np.float32).reshape(-1).copy()
        if not values.size:
            return
        if not np.isfinite(values).all():
            raise ValueError("Non-finite PCM")
        self._event("pcm_available", available, frames=int(values.size))
        # Split oversized decoder outputs so a chunk cannot deadlock the bound.
        piece_frames = min(self.capacity_frames, max(1, self.rate // 20))
        for start in range(0, len(values), piece_frames):
            piece = values[start:start + piece_frames].copy()
            waiting = time.monotonic_ns()
            with self.cv:
                self._check()
                while self.ledger.queued_frames(time.monotonic_ns()) + len(piece) > self.capacity_frames:
                    self._check()
                    self.cv.wait(0.01)
                self._check()
                accepted = time.monotonic_ns()
                self.blocked_ns += accepted - waiting
                nonzero = np.flatnonzero(np.abs(piece) > 1e-5)
                gaps_before = len(self.ledger.gaps)
                segment = self.ledger.append(len(piece), available, accepted,
                    int(nonzero[0]) if nonzero.size else None)
                self.pcm.append(piece)
                queued = self.ledger.queued_frames(accepted)
                self.max_buffer_frames = max(self.max_buffer_frames, queued)
                self._event("pcm_accepted", accepted, frames=len(piece), buffer_frames=queued,
                            segment=segment.index, producer_block_ms=(accepted - waiting) / 1e6)
                if len(self.ledger.gaps) != gaps_before:
                    gap = self.ledger.gaps[-1]
                    self._event("playback_underrun_recovered", accepted,
                                start_ns=gap["start_ns"], duration_ms=gap["duration_ns"] / 1e6)
                self._notify_started()
                self.cv.notify_all()

    def end_input(self):
        with self.cv:
            self._check()
            self.closed = True
            self.ledger.finish(time.monotonic_ns())
            self._notify_started()
            self.cv.notify_all()

    def drain(self, timeout=300):
        if not self.completed.wait(timeout):
            self.cancel()
            raise TimeoutError("PCM playout did not drain")
        self.thread.join(1)
        if self.failure is not None:
            raise RuntimeError("PCM clock failed") from self.failure
        if self.cancel_event.is_set():
            raise InterruptedError("PCM playout cancelled")

    def finish(self, timeout=300):
        self.end_input()
        self.drain(timeout)

    def cancel(self):
        self.cancel_event.set()
        with self.cv:
            self.stop = True
            self.stopped_ns = self.stopped_ns or time.monotonic_ns()
            self.cv.notify_all()
        self.thread.join(2)

    def report(self):
        with self.cv:
            result = self.ledger.report(self.origin_ns)
            stopped = self.stopped_ns or time.monotonic_ns()
            played = self.ledger.played_frames(stopped)
            result.update(queue_capacity_frames=self.capacity_frames,
                          maximum_buffer_frames=self.max_buffer_frames,
                          producer_block_ms=self.blocked_ns / 1e6,
                          clock_max_wakeup_lateness_ms=self.max_tick_lateness_ns / 1e6,
                          clock_ticks=self.tick_count, cancelled=self.cancel_event.is_set(),
                          software_played_frames=played,
                          unplayed_accepted_frames=self.ledger.total_frames - played)
        return result

    def save_audio(self, directory):
        path = Path(directory)
        path.mkdir(parents=True, exist_ok=True)
        values = np.concatenate(self.pcm) if self.pcm else np.empty(0, dtype=np.float32)
        raw = values.astype("<f4").tobytes()
        pcm16 = np.rint(np.clip(values, -1, 1) * 32767).astype("<i2").tobytes()
        (path / "speech.f32").write_bytes(raw)
        with wave.open(str(path / "speech.wav"), "wb") as output:
            output.setnchannels(1)
            output.setsampwidth(2)
            output.setframerate(self.rate)
            output.writeframes(pcm16)
        rendered = None
        inserted = 0
        if not self.cancel_event.is_set() and self.ledger.segments:
            pieces = []
            previous_end = self.ledger.start_ns
            for segment, original in zip(self.ledger.segments, self.pcm):
                gap_frames = round(max(0, segment.play_start_ns - previous_end) * self.rate / 1e9)
                if gap_frames:
                    pieces.append(np.zeros(gap_frames, dtype=np.float32))
                    inserted += gap_frames
                pieces.append(original)
                previous_end = segment.play_end_ns
            rendered_values = np.concatenate(pieces)
            assert len(rendered_values) == len(values) + inserted
            rendered = path / "rendered-playout.wav"
            with wave.open(str(rendered), "wb") as output:
                output.setnchannels(1)
                output.setsampwidth(2)
                output.setframerate(self.rate)
                output.writeframes(np.rint(np.clip(rendered_values, -1, 1) * 32767).astype('<i2').tobytes())
        return dict(frames=len(values), pcm_f32_sha256=hashlib.sha256(raw).hexdigest(),
                    wav_pcm16_sha256=hashlib.sha256(pcm16).hexdigest(),
                    peak=float(np.max(np.abs(values))) if values.size else 0,
                    clipped_samples=int(np.count_nonzero(np.abs(values) > 1)),
                    wav=str((path / "speech.wav").resolve()),
                    rendered_playout_wav=None if rendered is None else str(rendered.resolve()),
                    inserted_starvation_frames=inserted,
                    rendered_note="Computed software playout with measured starvation represented by zeros; not loopback audio")


def simulate_trace(arrivals, *, rate=24000, startup_ms=480, startup_deadline_ms=2000,
                   eos_ns=None, origin_ns=0):
    """Counterfactual fixed-arrival trace; does not re-run producer backpressure."""
    ledger = PlayoutLedger(rate, startup_ms, startup_deadline_ms)
    for timestamp, frames in arrivals:
        if ledger.first_pcm_ns is not None and ledger.start_ns is None:
            deadline = ledger.first_pcm_ns + ledger.deadline_ns
            if ledger.deadline_ns and deadline < timestamp:
                ledger.tick(deadline)
        ledger.append(frames, timestamp, timestamp)
    ledger.finish(eos_ns if eos_ns is not None else (arrivals[-1][0] if arrivals else 0))
    return ledger.report(origin_ns)
