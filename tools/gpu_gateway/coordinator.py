"""Serialize GPU work and verify model eviction before changing services."""
from __future__ import annotations

from collections import deque
from contextlib import contextmanager
from dataclasses import dataclass
import fcntl
import json
import os
from pathlib import Path
import threading
import time
import urllib.error
import urllib.request
from urllib.parse import quote


class GatewayError(Exception):
    def __init__(self, message, status=503, code="gpu_unavailable"):
        super().__init__(message)
        self.status, self.code = status, code


class ClientGone(Exception):
    pass


@dataclass
class Snapshot:
    models: list[str]
    busy: bool = False


class Backend:
    def __init__(self, name, config):
        self.name = name
        self.config = config
        self.base_url = config["upstream"].rstrip("/")

    def request(self, path, body=None, timeout=10):
        headers = {"Accept": "application/json"}
        if self.config.get("api_key"):
            headers["Authorization"] = "Bearer " + self.config["api_key"]
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        request = urllib.request.Request(self.base_url + path, data=data, headers=headers)
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                data = response.read(4 * 1024 * 1024)
                return json.loads(data) if data.strip() else {}
        except (OSError, ValueError) as error:
            raise GatewayError(f"{self.name}の状態確認・モデル解放に失敗しました。") from error

    def snapshot(self):
        if self.name == "lemonade":
            data = self.request("/api/v1/health")
            if "all_models_loaded" not in data:
                raise GatewayError("Lemonadeのモデル状態を確認できません。")
            models = data["all_models_loaded"]
            jobs = self.request("/api/v1/jobs")
            if "jobs" not in jobs:
                raise GatewayError("Lemonadeのバックグラウンド処理を確認できません。")
            return Snapshot([m["model_name"] for m in models],
                            any(m.get("is_busy") or m.get("is_streaming") or m.get("pinned") for m in models) or
                            any(job.get("status") in ("queued", "running") for job in jobs["jobs"]))
        if self.name == "strata":
            data = self.request("/running")
            if "running" not in data:
                raise GatewayError("Strataのモデル状態を確認できません。")
            models = data["running"]
            return Snapshot([m["model"] for m in models],
                            any(m.get("state") not in ("ready", "stopped") for m in models))
        data = self.request("/api/ps")
        if "models" not in data:
            raise GatewayError("Ollamaのモデル状態を確認できません。")
        return Snapshot([m.get("name") or m["model"] for m in data["models"]])

    def unload(self, snapshot, timeout):
        if self.name == "lemonade":
            for model in snapshot.models:
                self.request("/api/v1/unload", {"model_name": model}, timeout)
        elif self.name == "strata":
            self.request("/api/models/unload", {}, timeout)
        else:
            for model in snapshot.models:
                self.request("/api/generate", {"model": model, "keep_alive": 0, "stream": False}, timeout)

    def interrupt_jobs(self, timeout):
        if self.name != "lemonade":
            return
        jobs = self.request("/api/v1/jobs")["jobs"]
        for job in jobs:
            if job.get("status") in ("queued", "running"):
                self.request("/api/v1/jobs/" + quote(job["id"], safe="") + "/interrupt", {}, timeout)
        deadline = time.monotonic() + timeout
        while any(job.get("status") in ("queued", "running") for job in self.request("/api/v1/jobs")["jobs"]):
            if time.monotonic() >= deadline:
                raise GatewayError("Lemonadeの中断完了を確認できません。")
            time.sleep(0.1)


class Coordinator:
    def __init__(self, config, backends=None):
        self.config = config
        self.backends = backends or {name: Backend(name, value) for name, value in config["services"].items()}
        self.condition = threading.Condition()
        self.queue = deque()
        self.active = None
        self.owner = None
        self.phase = "idle"
        self.recovery = False
        self.state_dir = Path(config["state_dir"])
        self.state_dir.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.lock_file = (self.state_dir / "coordinator.lock").open("a+")
        try:
            fcntl.flock(self.lock_file, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError:
            self.lock_file.close()
            raise GatewayError("GPUゲートウェイは既に起動しています。") from None
        self.state_path = self.state_dir / "state.json"
        if self.state_path.exists():
            try:
                previous = json.loads(self.state_path.read_text())
                self.owner = previous.get("owner")
                self.recovery = previous.get("phase") != "idle"
            except (ValueError, OSError):
                self.recovery = True

    def close(self):
        self.lock_file.close()

    def status(self):
        with self.condition:
            return {"owner": self.owner, "active_service": self.active[1] if self.active else None,
                    "phase": self.phase, "queued": len(self.queue), "recovery_required": self.recovery}

    def persist(self, phase, owner):
        self.phase, self.owner = phase, owner
        path = self.state_path.with_suffix(".tmp")
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as output:
            json.dump({"phase": phase, "owner": owner, "updated_at": time.time()}, output)
            output.flush()
            os.fsync(output.fileno())
        os.replace(path, self.state_path)

    def gpu_processes(self, service):
        root = self.config.get("gpu_process_root")
        if not root:
            return set()
        match = self.config["services"][service].get("cgroup_match")
        if not match:
            raise GatewayError(f"{service}のGPUプロセス識別が設定されていません。")
        processes = set()
        try:
            for entry in Path(root).iterdir():
                if not entry.name.isdecimal():
                    continue
                try:
                    cgroup = (Path(self.config.get("process_root", "/proc")) / entry.name / "cgroup").read_text()
                except FileNotFoundError:
                    continue
                if match in cgroup:
                    processes.add(entry.name)
        except OSError as error:
            raise GatewayError("GPUプロセスの解放状態を確認できません。") from error
        return processes

    def evict(self, name, *, cancel=False):
        backend = self.backends[name]
        timeout = self.config.get("unload_timeout_seconds", 120)
        if cancel and hasattr(backend, "interrupt_jobs"):
            backend.interrupt_jobs(timeout)
        snapshot = backend.snapshot()
        if snapshot.busy and not cancel:
            raise GatewayError(f"{name}が生成中、準備中、またはモデルを固定しています。完了後に再送してください。",
                               409, "gpu_busy")
        if not snapshot.models:
            if not self.gpu_processes(name):
                return
        previous_pids = self.gpu_processes(name)
        if snapshot.models:
            backend.unload(snapshot, timeout)
        deadline = time.monotonic() + timeout
        while (backend.snapshot().models or self.gpu_processes(name) or
               any((Path(self.config["gpu_process_root"]) / pid).exists() for pid in previous_pids)):
            if time.monotonic() >= deadline:
                raise GatewayError(f"{name}のGPUメモリ解放を確認できないため、別サービスの起動を保留しました。")
            time.sleep(0.1)
        print(f"GPU released: {name}", flush=True)

    def prepare(self, service, model):
        if self.recovery:
            self.persist("recovering", self.owner)
            for name in self.backends:
                self.evict(name, cancel=True)
            self.recovery = False
        for name in self.backends:
            if name != service:
                self.evict(name)
        current = self.backends[service].snapshot()
        if current.busy:
            raise GatewayError(f"{service}の先行処理が完了していません。", 409, "gpu_busy")
        settings = self.config["services"][service]
        canonical_model = settings.get("model_aliases", {}).get(model, model)
        minimum = settings.get("min_free_mib", {}).get(model, 0)
        if minimum and canonical_model not in current.models:
            if current.models:
                self.evict(service)
            device = Path(self.config["gpu_device"])
            deadline = time.monotonic() + self.config.get("memory_release_timeout_seconds", 15)
            while True:
                try:
                    free = (int((device / "mem_info_vram_total").read_text()) -
                            int((device / "mem_info_vram_used").read_text())) // 1048576
                except OSError as error:
                    raise GatewayError("GPUメモリの空き容量を確認できません。") from error
                if free >= minimum:
                    break
                if time.monotonic() >= deadline:
                    raise GatewayError(f"GPUメモリ不足です（空き {free} MiB、必要 {minimum} MiB）。"
                                       "他のGPU処理が完了するまで待ってから再送してください。", 503, "gpu_memory_busy")
                time.sleep(0.1)

    @contextmanager
    def lease(self, service, model=None, *, release=False, cancelled=lambda: False):
        ticket = (object(), service)
        deadline = time.monotonic() + self.config.get("queue_timeout_seconds", 120)
        with self.condition:
            if len(self.queue) >= self.config.get("max_queue", 64):
                raise GatewayError("GPUの待ち行列が満杯です。後で再送してください。", 429, "gpu_queue_full")
            self.queue.append(ticket)
            try:
                while self.active is not None or self.queue[0] is not ticket:
                    if cancelled():
                        raise ClientGone()
                    if time.monotonic() >= deadline:
                        raise GatewayError("GPUは他の要求を処理中です。処理完了後に再送してください。", 409, "gpu_busy")
                    self.condition.wait(0.1)
                if cancelled():
                    raise ClientGone()
                self.queue.popleft()
                self.active = ticket
            except BaseException:
                if ticket in self.queue:
                    self.queue.remove(ticket)
                self.condition.notify_all()
                raise
        prepared = False
        try:
            self.persist("preparing", self.owner)
            if not release:
                self.prepare(service, model)
            if cancelled():
                raise ClientGone()
            prepared = True
            self.persist("serving", service if not release else self.owner)
            print(f"GPU acquired: {service}", flush=True)
            try:
                yield
            except BaseException:
                if not release:
                    self.persist("draining", service)
                    self.recovery = True
                    self.evict(service, cancel=True)
                    self.recovery = False
                    self.owner = None
                raise
        finally:
            try:
                if not self.recovery:
                    self.persist("idle", self.owner)
            finally:
                with self.condition:
                    self.active = None
                    self.condition.notify_all()
                if prepared:
                    print(f"GPU request finished: {service}", flush=True)
