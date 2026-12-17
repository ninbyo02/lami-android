"""Opt-in Linux identity probe; no root operations or real credential reads.

Run prepare as the dedicated lami-siwc account, then check-worker as the legacy
bridge account (not as root). The fixed marker is synthetic and remains until
the operator runs cleanup as the supervisor. No output can enable inference.
"""
from __future__ import annotations

import argparse
import contextlib
import json
import os
from pathlib import Path
import pwd
import stat

SUPERVISOR = "lami-siwc"
STATE = Path("/var/lib/lami-siwc")
MARKER = "synthetic-worker-boundary"
DATA = b"LAMI synthetic identity fixture; no credentials\n"


class IdentityError(Exception):
    pass


def identities(worker):
    try:
        supervisor, legacy = pwd.getpwnam(SUPERVISOR), pwd.getpwnam(worker)
    except KeyError:
        raise IdentityError("account_missing") from None
    if (supervisor.pw_uid <= 0 or legacy.pw_uid <= 0 or supervisor.pw_uid == legacy.pw_uid
            or Path(supervisor.pw_dir) != STATE):
        raise IdentityError("invalid_account_separation")
    return supervisor, legacy


def require_current(uid):
    # A setuid or root invocation is not representative of the worker.
    if uid <= 0 or os.getuid() != uid or os.geteuid() != uid:
        raise IdentityError("incorrect_process_identity")


def open_state(uid):
    # Check the fixed ancestor chain without following symlinks or using
    # environment-provided paths. Root-owned, non-writable ancestors only.
    fd = os.open("/", os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW)
    try:
        for name in ("var", "lib", STATE.name):
            next_fd = os.open(name, os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW, dir_fd=fd)
            os.close(fd)
            fd = next_fd
            st = os.fstat(fd)
            if name == STATE.name:
                if st.st_uid != uid or stat.S_IMODE(st.st_mode) != 0o700:
                    raise IdentityError("unsafe_supervisor_state")
            elif st.st_uid != 0 or stat.S_IMODE(st.st_mode) & 0o022:
                raise IdentityError("unsafe_state_ancestor")
        return fd
    except BaseException:
        os.close(fd)
        raise


def require_preview_activation(worker_user):
    """Require the worker selected by the PC operator before real network use."""
    try:
        with contextlib.ExitStack() as stack:
            etc = os.open("/etc", os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW)
            stack.callback(os.close, etc)
            directory = os.open("lami-siwc", os.O_DIRECTORY | os.O_RDONLY | os.O_NOFOLLOW, dir_fd=etc)
            stack.callback(os.close, directory)
            for fd in (etc, directory):
                st = os.fstat(fd)
                if st.st_uid != 0 or st.st_mode & 0o022:
                    raise IdentityError("supervisor_activation_not_verified")
            marker = os.open("worker-user", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
            stack.callback(os.close, marker)
            st = os.fstat(marker)
            if (not stat.S_ISREG(st.st_mode) or st.st_uid != 0 or st.st_mode & 0o022
                    or st.st_nlink != 1 or not 0 < st.st_size <= 256):
                raise IdentityError("supervisor_activation_not_verified")
            if os.read(marker, 257) != (worker_user + "\n").encode():
                raise IdentityError("supervisor_activation_not_verified")
    except OSError:
        raise IdentityError("supervisor_activation_not_verified") from None


def check_marker(fd, uid):
    st = os.fstat(fd)
    if (not stat.S_ISREG(st.st_mode) or st.st_uid != uid or stat.S_IMODE(st.st_mode) != 0o600
            or st.st_nlink != 1 or st.st_size != len(DATA) or os.read(fd, len(DATA) + 1) != DATA):
        raise IdentityError("invalid_synthetic_marker")


def prepare(supervisor):
    require_current(supervisor.pw_uid)
    state_fd = open_state(supervisor.pw_uid)
    try:
        try:
            fd = os.open(MARKER, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                         0o600, dir_fd=state_fd)
        except FileExistsError:
            # Never overwrite an unrelated file.
            fd = os.open(MARKER, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=state_fd)
            try:
                check_marker(fd, supervisor.pw_uid)
            finally:
                os.close(fd)
        else:
            try:
                if os.write(fd, DATA) != len(DATA):
                    raise IdentityError("marker_write_failed")
                os.fsync(fd)
            finally:
                os.close(fd)
        return {"state": "prepared", "execution_enabled": False}
    finally:
        os.close(state_fd)


def cleanup(supervisor):
    require_current(supervisor.pw_uid)
    state_fd = open_state(supervisor.pw_uid)
    try:
        fd = os.open(MARKER, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=state_fd)
        try:
            check_marker(fd, supervisor.pw_uid)
            # Supervisor's private directory is not writable by other UIDs.
            os.unlink(MARKER, dir_fd=state_fd)
        finally:
            os.close(fd)
        return {"state": "cleaned", "execution_enabled": False}
    finally:
        os.close(state_fd)


def check_worker(supervisor, worker):
    require_current(worker.pw_uid)
    # No real token or directory listing is accessed. Only attempt the
    # fixed synthetic marker, immediately closing if unexpectedly accessible.
    # ENOENT is not evidence; the operator must independently verify prepare.
    try:
        fd = os.open(STATE / MARKER, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except PermissionError:
        return {"state": "worker_denied", "requires_prepared_marker": True, "execution_enabled": False}
    except OSError:
        raise IdentityError("marker_not_verified") from None
    else:
        os.close(fd)
        return {"state": "worker_accessible", "execution_enabled": False}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "check-worker", "cleanup"))
    parser.add_argument("--worker-user", required=True, help="Existing bridge OS account")
    args = parser.parse_args()
    try:
        supervisor, worker = identities(args.worker_user)
        if args.action == "prepare":
            result = prepare(supervisor)
        elif args.action == "check-worker":
            result = check_worker(supervisor, worker)
        else:
            result = cleanup(supervisor)
    except IdentityError as error:
        result = {"state": "unavailable", "reason": str(error), "execution_enabled": False}
    except OSError:
        result = {"state": "unavailable", "reason": "filesystem_unavailable", "execution_enabled": False}
    print(json.dumps(result))
    return 0 if result["state"] in ("prepared", "worker_denied", "cleaned") else 1


if __name__ == "__main__":
    raise SystemExit(main())
