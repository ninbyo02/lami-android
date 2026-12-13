from contextlib import contextmanager
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import socket
import tempfile
import threading
import time
import unittest

from coordinator import Backend, ClientGone, Coordinator, GatewayError, Snapshot
from server import GatewayServer, action


class FakeBackend:
    def __init__(self, name, events):
        self.name, self.events = name, events
        self.models = []
        self.busy = False
        self.fail = False
        self.unload_gate = None
        self.base_url = "http://127.0.0.1:1"

    def snapshot(self):
        if self.fail:
            raise GatewayError("backend unavailable")
        return Snapshot(self.models[:], self.busy)

    def unload(self, snapshot, timeout):
        self.events.append(("unload", self.name))
        if self.unload_gate and not self.unload_gate.wait(3):
            raise GatewayError("release not confirmed")
        self.models.clear()
        self.busy = False


class GatewayTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.events = []
        self.backends = {name: FakeBackend(name, self.events) for name in ("lemonade", "strata", "ollama")}
        self.config = {"state_dir": self.directory.name, "services": {name: {} for name in self.backends},
                       "queue_timeout_seconds": 2, "unload_timeout_seconds": 1}
        self.coordinator = Coordinator(self.config, self.backends)

    def tearDown(self):
        self.coordinator.close()
        self.directory.cleanup()

    def wait_for(self, predicate):
        deadline = time.monotonic() + 3
        while not predicate():
            if time.monotonic() > deadline:
                self.fail("Timed out waiting for test state")
            time.sleep(0.005)

    def test_three_services_cannot_overlap_and_unload_precedes_next_work(self):
        entered, release = threading.Event(), threading.Event()
        errors = []

        def work(name, first=False):
            try:
                with self.coordinator.lease(name):
                    self.assertFalse(any(b.models for n, b in self.backends.items() if n != name))
                    self.backends[name].models = [name + "-model"]
                    self.events.append(("start", name))
                    if first:
                        entered.set()
                        self.assertTrue(release.wait(3))
                    self.events.append(("end", name))
            except BaseException as e:
                errors.append(e)

        first = threading.Thread(target=work, args=("lemonade", True))
        first.start()
        self.assertTrue(entered.wait(2))
        second = threading.Thread(target=work, args=("strata",))
        second.start()
        self.wait_for(lambda: self.coordinator.status()["queued"] == 1)
        third = threading.Thread(target=work, args=("ollama",))
        third.start()
        self.wait_for(lambda: self.coordinator.status()["queued"] == 2)
        self.assertEqual([("start", "lemonade")], self.events)
        release.set()
        for thread in (first, second, third):
            thread.join(3)
        self.assertEqual([], errors)
        self.assertEqual([("start", "lemonade"), ("end", "lemonade"), ("unload", "lemonade"),
                          ("start", "strata"), ("end", "strata"), ("unload", "strata"),
                          ("start", "ollama"), ("end", "ollama")], self.events)

    def test_waiting_client_cancellation_does_not_interrupt_current_generation(self):
        cancel = threading.Event()
        errors = []

        def wait():
            try:
                with self.coordinator.lease("strata", cancelled=cancel.is_set):
                    self.fail("Cancelled request was admitted")
            except ClientGone:
                errors.append("cancelled")

        with self.coordinator.lease("lemonade"):
            self.backends["lemonade"].models = ["loom"]
            thread = threading.Thread(target=wait)
            thread.start()
            self.wait_for(lambda: self.coordinator.status()["queued"] == 1)
            cancel.set()
            thread.join(2)
            self.assertEqual(["cancelled"], errors)
            self.assertEqual(["loom"], self.backends["lemonade"].models)
            self.assertEqual([], self.events)

    def test_busy_or_pinned_backend_is_preserved(self):
        self.backends["lemonade"].models = ["loom"]
        self.backends["lemonade"].busy = True
        with self.assertRaisesRegex(GatewayError, "生成中"):
            with self.coordinator.lease("ollama"):
                self.fail("Busy model was evicted")
        self.assertEqual(["loom"], self.backends["lemonade"].models)
        self.assertEqual([], self.events)

    def test_missing_backend_state_fails_closed(self):
        self.backends["ollama"].fail = True
        with self.assertRaises(GatewayError):
            with self.coordinator.lease("strata"):
                self.fail("Unknown occupancy allowed a new model")

    def test_queued_background_job_prevents_switching_even_before_models_load(self):
        backend = Backend("lemonade", {"upstream": "http://127.0.0.1:1"})

        def request(path, *args):
            if path.endswith("/health"):
                return {"all_models_loaded": []}
            return {"jobs": [{"id": "job-1", "status": "queued"}]}

        backend.request = request
        self.coordinator.backends["lemonade"] = backend
        with self.assertRaises(GatewayError) as error:
            with self.coordinator.lease("strata"):
                self.fail("A queued GPU job was bypassed")
        self.assertEqual(409, error.exception.status)

    def test_cancelled_async_submission_interrupts_job_before_releasing_models(self):
        backend = Backend("lemonade", {"upstream": "http://127.0.0.1:1"})
        job = {"id": "job-1", "status": "running"}
        events = []

        def request(path, body=None, *args):
            if path.endswith("/interrupt"):
                events.append("interrupted")
                job["status"] = "interrupted"
            return {"jobs": [job]}

        backend.request = request
        backend.interrupt_jobs(1)
        self.assertEqual(["interrupted"], events)
        self.assertEqual("interrupted", job["status"])

    def test_cancelled_generation_holds_lease_until_release_is_confirmed(self):
        drain = threading.Event()
        self.backends["lemonade"].unload_gate = drain
        stopped, next_entered = threading.Event(), threading.Event()

        def current():
            try:
                with self.coordinator.lease("lemonade"):
                    self.backends["lemonade"].models = ["loom"]
                    stopped.set()
                    raise ClientGone()
            except ClientGone:
                pass

        def next_work():
            with self.coordinator.lease("strata"):
                next_entered.set()

        first = threading.Thread(target=current)
        first.start()
        self.assertTrue(stopped.wait(2))
        self.wait_for(lambda: self.coordinator.status()["phase"] == "draining")
        second = threading.Thread(target=next_work)
        second.start()
        self.wait_for(lambda: self.coordinator.status()["queued"] == 1)
        self.assertFalse(next_entered.is_set())
        drain.set()
        first.join(2)
        second.join(2)
        self.assertTrue(next_entered.is_set())

    def test_crash_recovery_drains_stale_residency_before_new_work(self):
        self.coordinator.persist("serving", "lemonade")
        self.coordinator.close()
        self.backends["lemonade"].models = ["loom"]
        self.coordinator = Coordinator(self.config, self.backends)
        self.assertTrue(self.coordinator.recovery)
        with self.coordinator.lease("ollama"):
            self.assertEqual([], self.backends["lemonade"].models)
            self.assertFalse(self.coordinator.recovery)

    def test_second_coordinator_cannot_create_an_independent_lock(self):
        with self.assertRaises(GatewayError):
            Coordinator(self.config, self.backends)

    def test_failed_cancellation_cleanup_quarantines_gpu_until_recovery_succeeds(self):
        with self.assertRaises(GatewayError):
            with self.coordinator.lease("lemonade"):
                self.backends["lemonade"].models = ["loom"]
                self.backends["lemonade"].fail = True
                raise ClientGone()
        self.assertTrue(self.coordinator.status()["recovery_required"])
        with self.assertRaises(GatewayError):
            with self.coordinator.lease("ollama"):
                self.fail("GPU was admitted without draining")
        self.backends["lemonade"].fail = False
        with self.coordinator.lease("ollama"):
            self.assertEqual([], self.backends["lemonade"].models)
            self.assertFalse(self.coordinator.recovery)

    def test_queue_timeout_returns_busy_without_evicting_running_model(self):
        self.config["queue_timeout_seconds"] = 0.01
        result = []

        def request():
            try:
                with self.coordinator.lease("ollama"):
                    self.fail("Should have waited")
            except GatewayError as error:
                result.append(error.status)

        with self.coordinator.lease("lemonade"):
            self.backends["lemonade"].models = ["loom"]
            thread = threading.Thread(target=request)
            thread.start()
            thread.join(1)
            self.assertEqual([409], result)
            self.assertEqual(["loom"], self.backends["lemonade"].models)

    def test_unloading_an_idle_service_does_not_evict_the_current_owner(self):
        self.backends["strata"].models = ["strata-model"]
        with self.coordinator.lease("lemonade", release=True):
            pass
        self.assertEqual(["strata-model"], self.backends["strata"].models)
        self.assertEqual([], self.events)

    def test_memory_is_checked_after_other_models_are_unloaded(self):
        device = Path(self.directory.name) / "gpu"
        device.mkdir()
        (device / "mem_info_vram_total").write_text(str(32 * 1024**3))
        (device / "mem_info_vram_used").write_text(str(30 * 1024**3))
        self.config["gpu_device"] = str(device)
        self.config["services"]["lemonade"]["min_free_mib"] = {"loom": 28000}
        self.backends["strata"].models = ["strata-model"]
        original = self.backends["strata"].unload

        def unload(*args):
            original(*args)
            (device / "mem_info_vram_used").write_text(str(1024**3))

        self.backends["strata"].unload = unload
        with self.coordinator.lease("lemonade", "loom"):
            self.assertEqual([], self.backends["strata"].models)

    def test_model_list_empty_does_not_release_lease_while_gpu_process_still_exists(self):
        root = Path(self.directory.name)
        gpu, processes = root / "kfd", root / "proc"
        (gpu / "123").mkdir(parents=True)
        (processes / "123").mkdir(parents=True)
        (processes / "123/cgroup").write_text("0::/system.slice/lemond.service")
        self.config.update(gpu_process_root=str(gpu), process_root=str(processes))
        for name in self.backends:
            self.config["services"][name]["cgroup_match"] = "/lemond.service" if name == "lemonade" else "/" + name + ".service"
        self.backends["lemonade"].models = ["loom"]
        admitted = threading.Event()

        def next_work():
            with self.coordinator.lease("strata"):
                admitted.set()

        thread = threading.Thread(target=next_work)
        thread.start()
        self.wait_for(lambda: ("unload", "lemonade") in self.events)
        self.assertEqual([], self.backends["lemonade"].models)
        self.assertFalse(admitted.is_set())
        (gpu / "123").rmdir()
        thread.join(2)
        self.assertTrue(admitted.is_set())

    def test_delayed_driver_memory_release_is_waited_for_before_loading(self):
        device = Path(self.directory.name) / "gpu"
        device.mkdir()
        (device / "mem_info_vram_total").write_text(str(32 * 1024**3))
        used = device / "mem_info_vram_used"
        used.write_text(str(8 * 1024**3))
        self.config["gpu_device"] = str(device)
        self.config["services"]["lemonade"]["min_free_mib"] = {"loom": 28000}
        timer = threading.Timer(0.03, lambda: used.write_text(str(1024**3)))
        timer.start()
        with self.coordinator.lease("lemonade", "loom"):
            self.assertEqual(str(1024**3), used.read_text())
        timer.join()

    @contextmanager
    def front(self, name, entered=None, finish=None):
        backend = self.backends[name]

        class Upstream(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.headers.get("Upgrade") == "websocket":
                    if "realtime" in self.path:
                        backend.models = [name + "-model"]
                    self.send_response(101)
                    self.send_header("Upgrade", "websocket")
                    self.send_header("Connection", "Upgrade")
                    self.end_headers()
                    try:
                        while True:
                            data = self.connection.recv(1024)
                            if not data:
                                return
                            self.connection.sendall(data)
                    except OSError:
                        return
                data = b'{"data":[{"id":"model"}]}'
                self.send_response(200)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

            def do_POST(self):
                self.rfile.read(int(self.headers.get("Content-Length", 0)))
                backend.models = [name + "-model"]
                self.send_response(200)
                self.send_header("Content-Type", "text/event-stream")
                self.end_headers()
                self.wfile.write(b'data: {"content":"first"}\n\n')
                self.wfile.flush()
                if entered:
                    entered.set()
                if finish:
                    finish.wait(3)
                try:
                    self.wfile.write(b"data: [DONE]\n\n")
                except OSError:
                    pass

        upstream = ThreadingHTTPServer(("127.0.0.1", 0), Upstream)
        backend.base_url = f"http://127.0.0.1:{upstream.server_port}"
        front = GatewayServer(("127.0.0.1", 0), self.coordinator, name)
        threads = [threading.Thread(target=s.serve_forever, kwargs={"poll_interval": 0.01}, daemon=True)
                   for s in (upstream, front)]
        for t in threads:
            t.start()
        try:
            yield front.server_port
        finally:
            if finish:
                finish.set()
            for s in (front, upstream):
                s.shutdown()
                s.server_close()
            for t in threads:
                t.join(2)

    def test_stream_remains_incremental_and_metadata_does_not_wait_for_gpu(self):
        entered, finish = threading.Event(), threading.Event()
        with self.front("lemonade", entered, finish) as port, self.front("ollama") as other:
            client = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
            client.request("POST", "/v1/chat/completions", body='{"model":"loom"}',
                           headers={"Content-Type": "application/json"})
            response = client.getresponse()
            self.assertEqual(b'data: {"content":"first"}\n', response.readline())
            self.assertFalse(finish.is_set())
            metadata = http.client.HTTPConnection("127.0.0.1", other, timeout=1)
            metadata.request("GET", "/v1/models")
            result = metadata.getresponse()
            self.assertEqual(200, result.status)
            result.read()
            metadata.close()
            self.assertEqual("lemonade", self.coordinator.status()["active_service"])
            finish.set()
            self.assertIn(b"[DONE]", response.read())
            client.close()

    def test_http_client_disconnect_drains_the_owner(self):
        entered, finish = threading.Event(), threading.Event()
        with self.front("lemonade", entered, finish) as port:
            client = http.client.HTTPConnection("127.0.0.1", port, timeout=3)
            client.request("POST", "/v1/chat/completions", body='{"model":"loom"}',
                           headers={"Content-Type": "application/json"})
            response = client.getresponse()
            response.readline()
            response.close()
            client.close()
            self.wait_for(lambda: ("unload", "lemonade") in self.events)
            self.wait_for(lambda: self.coordinator.status()["active_service"] is None)
            self.assertEqual([], self.backends["lemonade"].models)

    def test_management_release_and_load_paths_are_distinguished(self):
        self.assertEqual("release", action("POST", "/api/v1/unload", {}))
        self.assertEqual("release", action("POST", "/api/models/unload/model", {}))
        self.assertEqual("release", action("POST", "/api/generate", {"model": "q", "keep_alive": 0}))
        self.assertEqual("use", action("POST", "/api/generate", {"model": "q", "keep_alive": 0, "prompt": "hi"}))
        self.assertEqual("use", action("GET", "/upstream/model/v1/models", {}))
        self.assertEqual("use", action("GET", "/ui/../upstream/model/v1/models", {}))
        self.assertEqual("use", action("GET", "/v1/realtime", {}, websocket=True))
        self.assertEqual("read", action("GET", "/api/v1/logs/stream", {}, websocket=True))
        self.assertEqual("read", action("GET", "/api/v1/jobs/job-1", {}))
        self.assertEqual("release", action("POST", "/api/v1/jobs/job-1/interrupt", {}))
        self.assertEqual("use", action("POST", "/api/v1/jobs/job-1/resume", {}))

    def test_log_websocket_does_not_take_gpu_but_realtime_holds_it_until_disconnect(self):
        with self.front("lemonade") as port:
            for path, gpu in (("/api/v1/logs/stream", False), ("/v1/realtime", True)):
                client = socket.create_connection(("127.0.0.1", port), timeout=2)
                client.sendall(f"GET {path} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n".encode())
                head = b""
                while b"\r\n\r\n" not in head:
                    head += client.recv(1024)
                self.assertIn(b"101", head)
                client.sendall(b"test")
                self.assertEqual(b"test", client.recv(4))
                owner = self.coordinator.status()["active_service"]
                self.assertEqual("lemonade" if gpu else None, owner)
                client.close()
                self.wait_for(lambda: self.coordinator.status()["active_service"] is None)
                if gpu:
                    self.assertIn(("unload", "lemonade"), self.events)

    def test_ambiguous_http_body_is_rejected_before_upstream_admission(self):
        with self.front("lemonade") as port:
            client = socket.create_connection(("127.0.0.1", port), timeout=2)
            client.sendall(b"POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\nContent-Length: 2\r\nTransfer-Encoding: chunked\r\n\r\n{}")
            result = client.recv(4096)
            client.close()
            self.assertIn(b"400", result)
            self.assertEqual([], self.backends["lemonade"].models)


if __name__ == "__main__":
    unittest.main()
