"""Private ctypes adapter: one serial owner, explicit reset and close.

ctypes.CDLL releases the Python GIL during native graph execution. Returned
hidden states own their storage. Selected-slot retention is permitted only for
the exact graph validated by the accompanying audit/parity test.
"""
import ctypes
import hashlib
from pathlib import Path
import threading
import numpy as np

VALIDATED_MODEL_SHA256 = "3feda3e5abeee83c02fd027ad2202e1dc45027d21108d278b497267cff90dc90"
VALIDATED_MODEL_HASHES = {
    VALIDATED_MODEL_SHA256: 256,
    "75734fade97696c781da407793aed86d4713c94f4d1fa22cb44245ac1d4a8d6c": 128,
    "b34300262cdfc0000e05f2735d2e635320ac8746461d677239a9249c257d426b": 64,
}
CACHE_SHAPE = (28, 1, 8, 256, 128)
_MODES = {"full": 0, "slot": 1, "audit": 2}
_FLOAT = ctypes.POINTER(ctypes.c_float)

class NativeTalker:
    def __init__(self, library, model, cosine, sine, *, threads=2, cache_mode="full"):
        if cache_mode not in _MODES or not 1 <= threads <= 8:
            raise ValueError("Invalid native Talker threads/cache mode")
        model = Path(model).resolve()
        with model.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if cache_mode == "slot" and digest not in VALIDATED_MODEL_HASHES:
            raise ValueError("Selected-slot Talker retention requires the validated model SHA-256")
        self.model_sha256 = digest
        self.model_path = str(model)
        self.guard = threading.Lock()
        self.handle = None
        self.library = ctypes.CDLL(str(Path(library).resolve()), mode=ctypes.RTLD_LOCAL)
        lib = self.library
        lib.lami_talker_open.argtypes = [ctypes.c_char_p, ctypes.c_int, ctypes.c_int]
        lib.lami_talker_open.restype = ctypes.c_void_p
        lib.lami_talker_capacity.argtypes = [ctypes.c_void_p]
        lib.lami_talker_capacity.restype = ctypes.c_int
        lib.lami_talker_grow_from.argtypes = [ctypes.c_void_p, ctypes.c_void_p]
        lib.lami_talker_grow_from.restype = ctypes.c_int
        lib.lami_talker_step.argtypes = [ctypes.c_void_p, _FLOAT, _FLOAT, _FLOAT, ctypes.c_int, _FLOAT]
        lib.lami_talker_step.restype = ctypes.c_int
        for name in ("reset", "close", "restore_prefix"):
            fn = getattr(lib, "lami_talker_" + name)
            fn.argtypes = [ctypes.c_void_p]
            fn.restype = ctypes.c_int
        lib.lami_talker_save_prefix.argtypes = [ctypes.c_void_p, ctypes.c_int]
        lib.lami_talker_save_prefix.restype = ctypes.c_int
        lib.lami_talker_snapshot.argtypes = [ctypes.c_void_p, _FLOAT, _FLOAT]
        lib.lami_talker_snapshot.restype = ctypes.c_int
        lib.lami_talker_last_error.argtypes = []
        lib.lami_talker_last_error.restype = ctypes.c_char_p
        self.cosine = np.array(cosine, dtype=np.float32, order="C", copy=True)
        self.sine = np.array(sine, dtype=np.float32, order="C", copy=True)
        if (self.cosine.shape != (256, 128) or self.sine.shape != (256, 128) or
                not np.isfinite(self.cosine).all() or not np.isfinite(self.sine).all()):
            raise ValueError("Invalid Talker rotary table")
        self.cosine.flags.writeable = False
        self.sine.flags.writeable = False
        self.output = np.empty(1024, dtype=np.float32)
        self.handle = lib.lami_talker_open(str(model).encode(), threads, _MODES[cache_mode])
        if not self.handle:
            raise RuntimeError(self.error())
        self.capacity = lib.lami_talker_capacity(self.handle)
        if self.capacity not in (64, 128, 256):
            lib.lami_talker_close(self.handle)
            self.handle = None
            raise RuntimeError("Unexpected native Talker capacity")
        self.cache_shape = (28, 1, 8, self.capacity, 128)

    def error(self):
        error = self.library.lami_talker_last_error()
        return error.decode(errors="replace") if error else "Native Talker failed"

    def _acquire(self):
        if not self.guard.acquire(blocking=False):
            raise RuntimeError("Concurrent calls on one native Talker are forbidden")
        if not self.handle:
            self.guard.release()
            raise RuntimeError("Native Talker is closed")

    def _check(self, status):
        if status != 0:
            raise RuntimeError(self.error())

    def reset(self):
        self._acquire()
        try:
            self._check(self.library.lami_talker_reset(self.handle))
        finally:
            self.guard.release()

    def step(self, hidden, position):
        if not isinstance(position, (int, np.integer)) or not 0 <= position < self.capacity:
            raise ValueError("Invalid Talker position")
        hidden = np.ascontiguousarray(hidden, dtype=np.float32).reshape(-1)
        if hidden.shape != (1024,) or not np.isfinite(hidden).all():
            raise ValueError("Invalid Talker hidden input")
        self._acquire()
        try:
            self._check(self.library.lami_talker_step(
                self.handle, hidden.ctypes.data_as(_FLOAT),
                self.cosine[position].ctypes.data_as(_FLOAT),
                self.sine[position].ctypes.data_as(_FLOAT), int(position),
                self.output.ctypes.data_as(_FLOAT)))
            return self.output.copy()
        finally:
            self.guard.release()

    def save_prefix(self, length=9):
        if not isinstance(length, int) or not 1 <= length < self.capacity:
            raise ValueError("Invalid Talker prefix length")
        self._acquire()
        try:
            self._check(self.library.lami_talker_save_prefix(self.handle, length))
        finally:
            self.guard.release()

    def restore_prefix(self):
        """Caller must establish exact prefix input/RoPE/model identity first."""
        self._acquire()
        try:
            self._check(self.library.lami_talker_restore_prefix(self.handle))
        finally:
            self.guard.release()

    def grow_from(self, source):
        """Copy an owned smaller cache with its absolute position into this one."""
        if source is self or not isinstance(source, NativeTalker):
            raise ValueError("Talker growth requires a different native source")
        if (self.library._name != source.library._name or self.capacity <= source.capacity or
                not np.array_equal(self.cosine.view(np.uint32), source.cosine.view(np.uint32)) or
                not np.array_equal(self.sine.view(np.uint32), source.sine.view(np.uint32))):
            raise ValueError("Talker growth requires matching runtime/RoPE and increasing capacity")
        self._acquire()
        try:
            source._acquire()
            try:
                self._check(self.library.lami_talker_grow_from(self.handle, source.handle))
            finally:
                source.guard.release()
        finally:
            self.guard.release()

    def snapshot(self):
        """Diagnostic only: copy both complete owned cache arrays."""
        self._acquire()
        try:
            keys = np.empty(self.cache_shape, dtype=np.float32)
            values = np.empty_like(keys)
            self._check(self.library.lami_talker_snapshot(
                self.handle, keys.ctypes.data_as(_FLOAT), values.ctypes.data_as(_FLOAT)))
            return keys, values
        finally:
            self.guard.release()

    def close(self):
        if not self.guard.acquire(blocking=False):
            raise RuntimeError("Finish active Talker call before close")
        try:
            if self.handle:
                self._check(self.library.lami_talker_close(self.handle))
                self.handle = None
        finally:
            self.guard.release()

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()
