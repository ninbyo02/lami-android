"""Local coordination between Codex work and an explicit YASAKANI unload."""
from contextlib import ExitStack, contextmanager
import fcntl
import hmac
import json
import os
from pathlib import Path
import secrets
import tempfile
import time


class UnloadPending(RuntimeError):
    pass


class WorkState:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.status_file = self.directory / "unload.json"

    @contextmanager
    def _lock(self, name, mode):
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        flags = os.O_CREAT | os.O_RDWR | os.O_CLOEXEC | os.O_NOFOLLOW
        fd = os.open(self.directory / name, flags, 0o600)
        try:
            fcntl.flock(fd, mode)
            yield fd
        finally:
            os.close(fd)

    def _read(self):
        try:
            return json.loads(self.status_file.read_text())
        except FileNotFoundError:
            return {"status": "idle"}

    def _write(self, value):
        fd, name = tempfile.mkstemp(prefix=".unload-", dir=self.directory)
        temporary = Path(name)
        try:
            with os.fdopen(fd, "w") as handle:
                json.dump(value, handle)
                handle.flush()
                os.fsync(handle.fileno())
            temporary.replace(self.status_file)
            directory_fd = os.open(self.directory, os.O_RDONLY | os.O_DIRECTORY)
            try:
                os.fsync(directory_fd)
            finally:
                os.close(directory_fd)
        finally:
            temporary.unlink(missing_ok=True)

    def unload_status(self):
        with self._lock("unload.lock", fcntl.LOCK_SH):
            return self._read()

    def request_unload(self):
        with self._lock("unload.lock", fcntl.LOCK_EX):
            current = self._read()
            if current["status"] == "pending":
                return current
            request = {"id": secrets.token_hex(24), "status": "pending", "requested_at": time.time()}
            self._write(request)
            return request

    @staticmethod
    def _matches(current, request_id):
        return (current["status"] == "pending" and isinstance(request_id, str)
                and len(request_id) == len(current["id"])
                and request_id.isascii()
                and hmac.compare_digest(current["id"].encode(), request_id.encode()))

    def finish_unload(self, request_id, *, error=None):
        with self._lock("unload.lock", fcntl.LOCK_EX):
            current = self._read()
            if self._matches(current, request_id):
                current.update(status="failed" if error else "unloaded", finished_at=time.time())
                if error:
                    current["error"] = error
                self._write(current)

    @contextmanager
    def admit(self):
        # The lock outlives inference calls because Codex can run tools between them.
        with ExitStack() as locks:
            message = "YASAKANIはアンロード待ちです。解放後に作業を再開してください。"
            try:
                fd = locks.enter_context(self._lock("work.lock", fcntl.LOCK_SH | fcntl.LOCK_NB))
            except BlockingIOError as error:
                raise UnloadPending(message) from error
            with self._lock("unload.lock", fcntl.LOCK_SH):
                if self._read()["status"] == "pending":
                    raise UnloadPending(message)
            yield fd

    def busy(self):
        try:
            with self._lock("work.lock", fcntl.LOCK_EX | fcntl.LOCK_NB):
                return False
        except BlockingIOError:
            return True

    @contextmanager
    def release(self, request_id):
        # This is entered only inside the gateway's release lease. Never wait
        # here for Codex, since its in-flight work can still need that gateway.
        with self._lock("work.lock", fcntl.LOCK_EX | fcntl.LOCK_NB):
            if not self._matches(self.unload_status(), request_id):
                raise PermissionError("Invalid local unload request")
            yield


RECOVERY_INSTRUCTION = (
    "If the user asks to resume, resume the saved task from the current workspace. First inspect the actual changed files "
    "and any recorded tool results or tests. A previous write may have finished before its reply "
    "arrived. Preserve changes already on disk and continue only the remaining work. Verify the "
    "result before reporting it. If an operation's outcome is unclear, check it before retrying."
)
