"""Enforce the bridge's write boundary without requiring Linux user namespaces."""
import ctypes
import os
from pathlib import Path
import sys


def restrict_writes(roots):
    libc = ctypes.CDLL(None, use_errno=True)

    def checked(result):
        if result < 0:
            raise OSError(ctypes.get_errno(), os.strerror(ctypes.get_errno()))
        return result

    abi = checked(libc.syscall(444, None, 0, 1))
    if abi < 6:
        raise RuntimeError("This bridge requires Landlock ABI 6 or later")

    class Ruleset(ctypes.Structure):
        _fields_ = [("fs", ctypes.c_uint64), ("net", ctypes.c_uint64), ("scoped", ctypes.c_uint64)]

    class PathRule(ctypes.Structure):
        _pack_ = 1
        _fields_ = [("access", ctypes.c_uint64), ("parent_fd", ctypes.c_int32)]

    # Handle every write-related filesystem operation through ABI 6. Read/execute
    # retain normal user permissions. Signals/abstract sockets stay in this tree.
    writes = ((1 << 16) - 1) & ~((1 << 0) | (1 << 2) | (1 << 3))
    ruleset = Ruleset(writes, 0, 3)
    fd = checked(libc.syscall(444, ctypes.byref(ruleset), ctypes.sizeof(ruleset), 0))
    try:
        paths = [Path(p).resolve(strict=True) for p in roots]
        paths.extend(Path(p) for p in ["/dev/null", "/dev/tty", "/dev/ptmx", "/dev/pts"] if Path(p).exists())
        for path in paths:
            parent = os.open(path, os.O_PATH | os.O_CLOEXEC)
            try:
                access = writes if path.is_dir() else (1 << 1) | (1 << 14) | (1 << 15)
                rule = PathRule(access, parent)
                checked(libc.syscall(445, fd, 1, ctypes.byref(rule), 0))
            finally:
                os.close(parent)
        checked(libc.prctl(38, 1, 0, 0, 0))  # PR_SET_NO_NEW_PRIVS
        checked(libc.syscall(446, fd, 0))
    finally:
        os.close(fd)


if __name__ == "__main__":
    boundary = sys.argv.index("--")
    restrict_writes(sys.argv[1:boundary])
    os.execv(sys.argv[boundary + 1], sys.argv[boundary + 1:])
