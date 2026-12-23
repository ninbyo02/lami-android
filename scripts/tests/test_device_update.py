import argparse
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import Mock, patch
import zipfile

from scripts import device_update as deploy


PACKAGE = deploy.PACKAGE


def fake_receipt(root, apk, source, package):
    with zipfile.ZipFile(apk) as archive:
        inventory = {entry.filename: {"size": entry.file_size, "crc32": f"{entry.CRC:08x}"}
                     for entry in archive.infolist()}
    return {"commit": source, "tree": deploy.git(root, "rev-parse", f"{source}^{{tree}}"),
            "embedded_sha": source[:7], "sha256": deploy.sha256_file(apk),
            "inventory": inventory, "package": package, "bytes": apk.stat().st_size}


def options(**kwargs):
    return argparse.Namespace(clean_install=False, allow_removed=[], removal_reason=None, **kwargs)


class FakeDevice:
    identity = hashlib.sha256(b"same physical phone").hexdigest()
    serial = "192.0.2.1:12345"

    def __init__(self, current=None):
        self.current = current
        self.installs = []
        self.interrupt = None

    def read_identity(self):
        return self.identity

    def installed_sha(self, package):
        return self.current

    def shell(self, *args):
        return "0"

    def install(self, apk, package, clean, opts, previous_sha):
        assert self.current == previous_sha
        digest = deploy.sha256_file(apk)
        self.installs.append(digest)
        if self.interrupt == "uninstalled":
            self.current = None
            raise subprocess.CalledProcessError(1, "adb")
        if self.interrupt == "wrong":
            self.current = "f" * 64
            return
        self.current = digest
        if self.interrupt == "installed":
            raise subprocess.CalledProcessError(1, "adb")


class SelectedAssistantBindingTest(unittest.TestCase):
    component = PACKAGE + "/.assistant.LamiVoiceInteractionService"
    ready = "  mComponent=" + component + "\n  mBound=true mService=android.service.voice.IVoiceInteractionService$Stub$Proxy@abc"
    stale = "  mComponent=" + component + "\n  mBound=true mService=null"

    def test_only_the_running_selected_service_counts_as_connected(self):
        self.assertTrue(deploy.assistant_bound(self.ready, self.component))
        self.assertTrue(deploy.assistant_bound(self.ready, PACKAGE + "/" + deploy.VOICE_SERVICE))
        self.assertFalse(deploy.assistant_bound(self.stale, self.component))
        self.assertFalse(deploy.assistant_bound(self.ready.replace("mBound=true", "mBound=false"), self.component))
        self.assertFalse(deploy.assistant_bound(self.ready.replace(self.component, "other/.Service"), self.component))

    def device(self, selection=None, binding=None):
        device = Mock()
        device.identity = "known-device"
        device.read_identity.return_value = device.identity
        device.selection = selection if selection is not None else self.component
        device.binding = binding if binding is not None else self.ready

        def shell(*args):
            if args[0] == "settings":
                return device.selection
            if args[0] == "am":
                return "0"
            if args[0] == "dumpsys":
                return device.binding
            if args[0] == "sh":
                device.binding = self.ready
                return ""
            raise AssertionError(args)

        device.shell.side_effect = shell
        return device

    @patch.object(deploy.time, "sleep")
    def test_rebinds_stale_selected_assistant_once(self, _sleep):
        device = self.device(binding=self.stale)
        deploy.ensure_selected_assistant_binding(device, PACKAGE)
        rebinds = [call for call in device.shell.call_args_list if call.args[0] == "sh"]
        self.assertEqual(len(rebinds), 1)
        self.assertEqual(rebinds[0].args[-1], self.component)
        self.assertEqual(device.selection, self.component)
        self.assertEqual(device.binding, self.ready)

    @patch.object(deploy.time, "sleep")
    def test_healthy_and_other_assistants_are_left_connected(self, sleep):
        for device in [self.device(), self.device(selection="other/.Service"), self.device(selection="")]:
            deploy.ensure_selected_assistant_binding(device, PACKAGE)
            self.assertFalse(any(call.args[0] == "sh" for call in device.shell.call_args_list))
        sleep.assert_not_called()

    @patch.object(deploy.time, "sleep")
    def test_selection_change_during_binding_wait_is_preserved(self, sleep):
        device = self.device(binding=self.stale)
        sleep.side_effect = lambda _: setattr(device, "selection", "other/.Service")
        deploy.ensure_selected_assistant_binding(device, PACKAGE)
        self.assertFalse(any(call.args[0] == "sh" for call in device.shell.call_args_list))
        self.assertEqual(device.selection, "other/.Service")


class DeviceWorkflowTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.folder = Path(self.tmp.name)
        self.root = self.folder / "repo"
        self.remote = self.folder / "remote.git"
        self.root.mkdir()
        self.command(self.root, "init", "-b", "future")
        self.command(self.root, "config", "user.name", "Device Test")
        self.command(self.root, "config", "user.email", "device-test@example.invalid")
        (self.root / "base.txt").write_text("official\n")
        self.command(self.root, "add", ".")
        self.command(self.root, "commit", "-m", "Official source")
        self.command(self.folder, "init", "--bare", str(self.remote))
        self.command(self.root, "remote", "add", "origin", str(self.remote))
        self.command(self.root, "push", "-u", "origin", "future")
        self.base = deploy.commit(self.root, "HEAD")
        self.device_root, self.previous = self.work("old-device", "device.txt")
        self.home = patch.object(Path, "home", return_value=self.folder / "home")
        self.home.start()
        self.addCleanup(self.home.stop)
        self.inspector = patch.object(deploy, "inspect_apk", side_effect=fake_receipt)
        self.inspector.start()
        self.addCleanup(self.inspector.stop)
        self.old_apk = self.apk("old", ("assets/voice.gguf", "lib/arm64-v8a/libmodel.so"))
        self.device = FakeDevice(deploy.sha256_file(self.old_apk))
        self.manager = deploy.Deployment(self.root, self.device, PACKAGE)
        with self.manager.locked():
            self.manager.register(argparse.Namespace(
                worktree=self.device_root, source=self.previous, apk=self.old_apk,
                gradle_arg=["--offline"], verified_sha256=None))

    def command(self, root, *args):
        return subprocess.check_output(["git", *args], cwd=root, text=True,
                                       stderr=subprocess.STDOUT).strip()

    def work(self, branch, filename, start=None):
        path = self.folder / branch
        self.command(self.root, "worktree", "add", "-b", branch, str(path), start or self.base)
        (path / filename).write_text(branch + "\n")
        self.command(path, "add", filename)
        self.command(path, "commit", "-m", branch)
        return path, deploy.commit(path, "HEAD")

    def apk(self, name, entries=("assets/voice.gguf", "lib/arm64-v8a/libmodel.so")):
        apk = self.folder / (name + ".apk")
        with zipfile.ZipFile(apk, "w") as archive:
            for entry in entries:
                archive.writestr(entry, name + ":" + entry)
        return apk

    def candidate(self, manager, state, name, entries=None):
        apk = self.apk(name, entries) if entries is not None else self.apk(name)
        return apk, fake_receipt(manager.root, apk, state["head"], manager.package)

    def install_candidate(self, manager, state, name):
        apk, receipt = self.candidate(manager, state, name)
        self.assertTrue(manager.install(state, apk, receipt, options()))

    def test_two_linked_worktrees_wait_and_preserve_each_other(self):
        a_root, a = self.work("fix-a", "a.txt")
        b_root, b = self.work("fix-b", "b.txt")
        first = deploy.Deployment(a_root, self.device, PACKAGE)
        second = deploy.Deployment(b_root, self.device, PACKAGE)
        entered = threading.Event()
        attempted = threading.Event()
        release = threading.Event()
        second_entered = threading.Event()

        def first_worker():
            with first.locked():
                state = first.load()
                first.prepare(state, [a])
                entered.set()
                self.assertTrue(release.wait(10))
                self.install_candidate(first, state, "a")

        def second_worker():
            self.assertTrue(entered.wait(10))
            attempted.set()
            with second.locked():
                second_entered.set()
                state = second.load()
                second.prepare(state, [b])
                self.install_candidate(second, state, "b")

        with ThreadPoolExecutor(max_workers=2) as workers:
            future_a = workers.submit(first_worker)
            future_b = workers.submit(second_worker)
            try:
                self.assertTrue(attempted.wait(10))
                self.assertFalse(second_entered.wait(0.1), "A concurrent install bypassed the device lock")
            finally:
                release.set()
            future_a.result(timeout=20)
            future_b.result(timeout=20)
        state = self.manager.load()
        for source in (self.previous, a, b, self.base):
            self.assertTrue(deploy.ancestor(self.root, source, state["head"]))
        self.assertEqual(state["installed"]["sha256"], self.device.current)
        self.assertEqual(len(self.device.installs), 2)
        self.assertEqual(deploy.commit(a_root, "HEAD"), a)
        self.assertEqual(deploy.commit(b_root, "HEAD"), b)

    def test_queued_source_remains_reachable_after_worker_branch_is_deleted(self):
        root, source = self.work("worker-disposable", "worker.txt")
        with self.manager.locked():
            state = self.manager.load()
            self.manager.enqueue(state, [source])
            self.command(self.root, "worktree", "remove", str(root))
            self.command(self.root, "branch", "-D", "worker-disposable")
            ref = f"refs/lami-device/{self.device.identity}/{PACKAGE}/{source}"
            self.assertEqual(deploy.git(self.root, "rev-parse", ref), source)
            self.manager.prepare(state, [])
            self.assertTrue(deploy.ancestor(self.root, source, state["head"]))

    def test_submission_survives_interruption_while_waiting_for_device_lock(self):
        root, source = self.work("interrupted-submitter", "pending.txt")
        ref = f"refs/lami-device/{self.device.identity}/{PACKAGE}/{source}"
        manager = deploy.Deployment(self.device_root, self.device, PACKAGE)

        @contextmanager
        def interrupt_wait(_manager):
            # The CLI has submitted the commit, but has not acquired the device
            # lock or changed the shared deployment registry.
            self.assertEqual(deploy.git(self.root, "rev-parse", ref), source)
            self.assertNotIn(source, self.manager.load()["queued"])
            raise KeyboardInterrupt
            yield

        with self.manager.locked():
            state = self.manager.load()
            self.manager.prepare(state, [])
            apk, receipt = self.candidate(self.manager, state, "built-before-submission")
            with patch.object(deploy, "Device", return_value=self.device), \
                    patch.object(deploy.Deployment, "locked", interrupt_wait), \
                    patch.object(Path, "cwd", return_value=root), \
                    patch.object(sys, "argv", ["device_update.py", "deploy", "--serial", self.device.serial,
                                               "--include", "interrupted-submitter"]):
                with self.assertRaises(KeyboardInterrupt):
                    deploy.main()
            self.command(self.root, "worktree", "remove", str(root))
            self.command(self.root, "branch", "-D", "interrupted-submitter")
            self.assertEqual(deploy.git(self.root, "rev-parse", ref), source)
            self.assertFalse(self.manager.install(state, apk, receipt, options()))
            self.assertEqual(self.device.installs, [])
            self.assertIn(source, self.manager.load()["queued"])
            with self.assertRaisesRegex(deploy.DeploymentError, "awaiting integration"):
                manager.status(manager.load())
            with self.assertRaisesRegex(deploy.DeploymentError, "stale"):
                manager.install_apk(manager.load(), options(
                    source=state["head"], apk=apk, sha256=deploy.sha256_file(apk)))
            self.manager.prepare(state, [])
            self.assertTrue(deploy.ancestor(self.root, source, state["head"]))
            self.assertEqual(state["queued"], [])
            self.install_candidate(self.manager, state, "after-recovering-submission")

    def test_install_apk_checks_submissions_not_yet_in_the_registry(self):
        _, source = self.work("new-submission", "new-submission.txt")
        manager = deploy.Deployment(self.device_root, self.device, PACKAGE)
        with manager.locked():
            state = manager.load()
            manager.prepare(state, [])
            apk, _ = self.candidate(manager, state, "prebuilt")
            manager.submit([source])
            self.assertNotIn(source, manager.load()["queued"])
            with self.assertRaisesRegex(deploy.DeploymentError, "stale"):
                manager.install_apk(state, options(source=state["head"], apk=apk,
                                                   sha256=deploy.sha256_file(apk)))
            self.assertIn(source, manager.load()["queued"])
            self.assertEqual(self.device.installs, [])

    def test_drift_observation_is_retained_if_another_apk_is_installed_later(self):
        with self.manager.locked():
            state = self.manager.load()
            expected = state["expected_sha256"]
            unknown = "d" * 64
            self.device.current = unknown
            with self.assertRaisesRegex(deploy.DeploymentError, "drift"):
                self.manager.require_current(state)
            self.device.current = expected
            self.assertEqual(self.manager.require_current(state), expected)
            record = json.loads((self.manager.directory / "drift" / (unknown + ".json")).read_text())
            self.assertEqual(record["observed_sha256"], unknown)
            self.assertEqual(self.manager.load()["last_drift"]["expected_sha256"], expected)

    def test_queued_commit_survives_merge_conflict_and_abort(self):
        a_root, _ = self.work("conflict-a", "a.txt")
        b_root, _ = self.work("conflict-b", "b.txt")
        for root, value in ((a_root, "first"), (b_root, "second")):
            (root / "base.txt").write_text(value + "\n")
            self.command(root, "add", "base.txt")
            self.command(root, "commit", "-m", value)
        a = deploy.commit(a_root, "HEAD")
        b = deploy.commit(b_root, "HEAD")
        with self.manager.locked():
            state = self.manager.load()
            self.manager.prepare(state, [a])
            for _ in range(2):
                with self.assertRaises(subprocess.CalledProcessError):
                    self.manager.prepare(state, [b])
                self.assertIn(b, self.manager.load()["queued"])
                self.command(self.device_root, "merge", "--abort")
            with self.assertRaises(subprocess.CalledProcessError):
                self.manager.prepare(state, [])
            (self.device_root / "base.txt").write_text("first and second\n")
            self.command(self.device_root, "add", "base.txt")
            self.command(self.device_root, "commit", "-m", "Resolve both changes")
            self.manager.prepare(state, [])
            self.assertEqual(state["queued"], [])
            self.assertTrue(deploy.ancestor(self.root, a, state["head"]))
            self.assertTrue(deploy.ancestor(self.root, b, state["head"]))

    def test_deploy_on_drift_retains_requested_commit(self):
        _, source = self.work("queued-on-drift", "queued.txt")
        self.device.current = "a" * 64
        with self.manager.locked():
            state = self.manager.load()
            with self.assertRaisesRegex(deploy.DeploymentError, "drift"):
                self.manager.deploy(state, options(include=[source], flavor="standard", gradle_arg=[]))
            self.assertIn(source, self.manager.load()["queued"])
            self.assertEqual(self.device.installs, [])

    def test_deploy_builds_the_selected_variant_from_managed_checkout(self):
        (self.device_root / ".gitignore").write_text("/app/build/\n")
        gradlew = self.device_root / "gradlew"
        gradlew.write_text("""#!/usr/bin/env python3
import json, pathlib, sys, zipfile
root = pathlib.Path('app/build')
root.mkdir(parents=True, exist_ok=True)
with (root / 'commands.jsonl').open('a') as file:
    file.write(json.dumps(sys.argv[1:]) + chr(10))
if ':app:assembleStandardDebug' in sys.argv:
    output = root / 'outputs/apk/standard/debug'
    output.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output / 'app-standard-debug.apk', 'w') as zip_file:
        zip_file.writestr('assets/voice.gguf', 'new asset')
        zip_file.writestr('lib/arm64-v8a/libmodel.so', 'new binary')
    (output / 'output-metadata.json').write_text(json.dumps({
        'applicationId': 'io.github.ninbyo02.lami',
        'variantName': 'standardDebug',
        'elements': [{'type': 'SINGLE', 'outputFile': 'app-standard-debug.apk'}],
    }))
""")
        gradlew.chmod(0o755)
        self.command(self.device_root, "add", ".gitignore", "gradlew")
        self.command(self.device_root, "commit", "-m", "Test Gradle runner")
        head = deploy.commit(self.device_root, "HEAD")
        with self.manager.locked():
            state = self.manager.load()
            self.manager.deploy(state, options(include=[], flavor="standard", gradle_arg=[]))
        commands = [json.loads(line) for line in
                    (self.device_root / "app/build/commands.jsonl").read_text().splitlines()]
        self.assertEqual(len(commands), 2)
        self.assertIn(":app:testStandardDebugUnitTest", commands[0])
        self.assertIn(":app:assembleStandardDebug", commands[1])
        self.assertIn("--offline", commands[1])
        self.assertEqual(self.manager.load()["installed"]["commit"], head)

    def test_update_script_routes_device_install_without_switching_worktrees(self):
        scripts = self.root / "scripts"
        scripts.mkdir()
        source_script = Path(__file__).resolve().parents[2] / "update.sh"
        shutil.copyfile(source_script, self.root / "update.sh")
        (self.root / "update.sh").chmod(0o755)
        (scripts / "device_update.py").write_text(
            "import json, os, sys\n"
            "with open(os.environ['LAMI_TEST_ARGS'], 'a') as file:\n"
            "    file.write(json.dumps(sys.argv[1:]) + chr(10))\n")
        gradlew = self.root / "gradlew"
        gradlew.write_text("#!/bin/sh\nexit 0\n")
        gradlew.chmod(0o755)
        self.command(self.root, "add", ".")
        self.command(self.root, "commit", "-m", "Test update script")
        self.command(self.root, "push", "origin", "future")
        head = deploy.commit(self.root, "HEAD")
        binaries = self.folder / "bin"
        binaries.mkdir()
        adb = binaries / "adb"
        adb.write_text('#!/bin/sh\nif [ "$3" = get-state ]; then echo device; fi\n')
        adb.chmod(0o755)
        args_file = self.folder / "manager-args.jsonl"
        env = dict(os.environ, PATH=str(binaries) + os.pathsep + os.environ["PATH"],
                   LAMI_TEST_ARGS=str(args_file))
        for arguments, expected in [
            (["here-install"], head),
            (["test", "--commit", self.base, "--install"], self.base),
            (["update"], head),
        ]:
            subprocess.run(["./update.sh", *arguments, "--host", "192.168.52.52",
                            "--port", "33613"], cwd=self.root, env=env,
                           check=True, stdout=subprocess.DEVNULL)
            recorded = json.loads(args_file.read_text().splitlines()[-1])
            self.assertEqual(recorded[:3], ["deploy", "--serial", "192.168.52.52:33613"])
            self.assertEqual(recorded[recorded.index("--include") + 1], expected)
            self.assertEqual(deploy.commit(self.root, "HEAD"), head)
        deploy.enable_alias(self.root)
        # The shared Git alias also runs from a checkout which lacks the script.
        subprocess.run(["git", "lami-device", "status", "--serial", "example"], cwd=self.device_root,
                       env=env, check=True)
        self.assertEqual(json.loads(args_file.read_text().splitlines()[-1]),
                         ["status", "--serial", "example"])

    def test_old_prebuilt_apk_cannot_replace_the_managed_branch(self):
        root, source = self.work("stale", "stale.txt")
        manager = deploy.Deployment(root, self.device, PACKAGE)
        apk = self.apk("stale")
        with manager.locked(), self.assertRaisesRegex(deploy.DeploymentError, "stale"):
            manager.install_apk(manager.load(), options(
                source=source, apk=apk, sha256=deploy.sha256_file(apk)))
        self.assertEqual(self.device.installs, [])
        self.assertEqual(self.manager.load()["head"], self.previous)

    def test_new_official_commit_during_build_requires_reconciliation(self):
        with self.manager.locked():
            state = self.manager.load()
            self.manager.prepare(state, [])
            apk, receipt = self.candidate(self.manager, state, "before-future")
            (self.root / "new-official.txt").write_text("merged while building\n")
            self.command(self.root, "add", ".")
            self.command(self.root, "commit", "-m", "new official PR")
            self.command(self.root, "push", "origin", "future")
            self.assertFalse(self.manager.install(state, apk, receipt, options()))
            self.assertEqual(self.device.installs, [])
            self.manager.prepare(state, [])
            self.assertTrue(deploy.ancestor(self.root, deploy.commit(self.root, "HEAD"), state["head"]))
            self.install_candidate(self.manager, state, "after-future")

    def test_out_of_band_drift_blocks_install_then_reconciles_both_sources(self):
        observed_root, observed_source = self.work("unexpected", "new-device.txt")
        observed = self.apk("outside", ("assets/other.gguf", "lib/arm64-v8a/libmodel.so"))
        self.device.current = deploy.sha256_file(observed)
        with self.manager.locked():
            state = self.manager.load()
            with self.assertRaisesRegex(deploy.DeploymentError, "drift"):
                self.manager.require_current(state)
            self.manager.reconcile(state, argparse.Namespace(
                apk=observed, source=observed_source, sha256=self.device.current, record_only=False, previously_verified=False))
            self.assertTrue(deploy.ancestor(self.root, self.previous, state["head"]))
            self.assertTrue(deploy.ancestor(self.root, observed_source, state["head"]))
            apk, receipt = self.candidate(self.manager, state, "missing-other")
            with self.assertRaisesRegex(deploy.DeploymentError, "assets/other.gguf"):
                self.manager.install(state, apk, receipt, options())
            apk, receipt = self.candidate(self.manager, state, "all-assets",
                                          ("assets/voice.gguf", "assets/other.gguf",
                                           "lib/arm64-v8a/libmodel.so"))
            self.assertTrue(self.manager.install(state, apk, receipt, options()))
        self.assertEqual(len(self.device.installs), 1)
        self.assertEqual(deploy.commit(observed_root, "HEAD"), observed_source)

    def test_historical_observation_preserves_source_and_inventory(self):
        _, source = self.work("observed-before-rollback", "observed.txt")
        apk = self.apk("observed", ("assets/new-voice.gguf",))
        with self.manager.locked():
            state = self.manager.load()
            self.manager.reconcile(state, argparse.Namespace(
                apk=apk, source=source, sha256=deploy.sha256_file(apk),
                record_only=True, previously_verified=True))
            self.assertEqual(state["expected_sha256"], self.device.current)
            self.assertIn(source, state["queued"])
            self.assertIn("assets/new-voice.gguf", state["protected_entries"])
            self.assertIn(deploy.sha256_file(apk), state["observations"])
            self.assertEqual(self.device.installs, [])
            self.manager.prepare(state, [])
            self.assertTrue(deploy.ancestor(self.root, source, state["head"]))

    def test_successful_adb_interrupted_before_receipt_is_recovered(self):
        with self.manager.locked():
            state = self.manager.load()
            apk, receipt = self.candidate(self.manager, state, "interrupted")
            self.device.interrupt = "installed"
            with self.assertRaises(subprocess.CalledProcessError):
                self.manager.install(state, apk, receipt, options())
            state = self.manager.load()
            self.assertIsNotNone(state["pending"])
            self.assertEqual(state["installed"]["sha256"], deploy.sha256_file(self.old_apk))
            self.assertEqual(self.manager.require_current(state), receipt["sha256"])
            self.assertIsNone(state["pending"])
            self.assertEqual(state["installed"]["sha256"], receipt["sha256"])

    def test_wrong_device_hash_keeps_previous_receipt_and_blocks_retry(self):
        with self.manager.locked():
            state = self.manager.load()
            apk, receipt = self.candidate(self.manager, state, "wrong")
            self.device.interrupt = "wrong"
            with self.assertRaisesRegex(deploy.DeploymentError, "verification failed"):
                self.manager.install(state, apk, receipt, options())
            state = self.manager.load()
            self.assertEqual(state["installed"]["sha256"], deploy.sha256_file(self.old_apk))
            self.assertIsNotNone(state["pending"])
            with self.assertRaisesRegex(deploy.DeploymentError, "unexpected APK"):
                self.manager.require_current(state)
            self.assertEqual(len(self.device.installs), 1)

    def test_clean_install_interruption_preserves_previous_source_and_inventory(self):
        with self.manager.locked():
            state = self.manager.load()
            apk, receipt = self.candidate(self.manager, state, "clean")
            args = options()
            args.clean_install = True
            self.device.interrupt = "uninstalled"
            with self.assertRaises(subprocess.CalledProcessError):
                self.manager.install(state, apk, receipt, args)
            state = self.manager.load()
            self.assertIsNone(self.manager.require_current(state))
            self.assertEqual(state["installed"]["commit"], self.previous)
            self.assertIn("assets/voice.gguf", state["protected_entries"])
            self.device.interrupt = None
            self.install_candidate(self.manager, state, "recovered")

    def test_intentional_asset_removal_requires_exact_entries_and_reason(self):
        with self.manager.locked():
            state = self.manager.load()
            apk, receipt = self.candidate(self.manager, state, "remove", ("assets/voice.gguf",))
            with self.assertRaisesRegex(deploy.DeploymentError, "libmodel.so"):
                self.manager.install(state, apk, receipt, options())
            args = options()
            args.allow_removed = ["lib/arm64-v8a/libmodel.so"]
            with self.assertRaisesRegex(deploy.DeploymentError, "removal-reason"):
                self.manager.install(state, apk, receipt, args)
            args.removal_reason = "Runtime removal reviewed"
            self.assertTrue(self.manager.install(state, apk, receipt, args))
            self.assertEqual(state["installed"]["removed_entries"], args.allow_removed)
            self.assertNotIn(args.allow_removed[0], state["protected_entries"])

    def test_same_hardware_cannot_be_managed_by_another_clone(self):
        clone = self.folder / "another-clone"
        self.command(self.folder, "clone", "-b", "future", str(self.remote), str(clone))
        other = deploy.Deployment(clone, self.device, PACKAGE)
        with self.assertRaisesRegex(deploy.DeploymentError, "managed by"):
            with other.locked():
                self.fail("Another repository acquired the managed device")

    def test_matching_hash_with_newer_managed_source_is_not_up_to_date(self):
        _, source = self.work("not-deployed-yet", "new.txt")
        with self.manager.locked():
            state = self.manager.load()
            self.manager.prepare(state, [source])
            with self.assertRaisesRegex(deploy.DeploymentError, "ahead of the installed APK"):
                self.manager.status(state)

    def test_managed_checkout_rewind_is_rejected(self):
        with self.manager.locked():
            state = self.manager.load()
            self.command(self.device_root, "reset", "--hard", self.base)
            with self.assertRaisesRegex(deploy.DeploymentError, "rewound"):
                self.manager.prepare(state, [])

    def test_empty_package_creates_one_dedicated_worktree(self):
        self.device.current = None
        other = deploy.Deployment(self.root, self.device, PACKAGE + ".fresh")
        with other.locked():
            other.register(argparse.Namespace(worktree=None, source=None, apk=None,
                                              gradle_arg=[], verified_sha256=None))
            state = other.load()
            self.assertTrue(Path(state["worktree"]).is_dir())
            self.assertEqual(deploy.commit(Path(state["worktree"]), "HEAD"), self.base)
            self.assertIsNone(state["expected_sha256"])
            self.assertEqual(deploy.git(Path(state["worktree"]), "branch", "--show-current"),
                             other.branch)

    def test_diagnostic_cannot_replace_a_managed_package(self):
        apk = self.apk("unmanaged-diagnostic")
        with self.manager.locked(), patch.object(deploy, "apk_package", return_value=PACKAGE):
            with self.assertRaisesRegex(deploy.DeploymentError, "differs from the managed"):
                self.manager.probe_install(apk)
            self.assertEqual(self.device.installs, [])

    def test_register_previous_verified_even_if_current_apk_is_unknown(self):
        # A different package can be initialized independently without trusting
        # the unknown installed hash as the baseline.
        other = deploy.Deployment(self.root, self.device, PACKAGE + ".experiment")
        root, source = self.work("other-device", "other.txt", self.previous)
        actual = "a" * 64
        self.device.current = actual
        with other.locked():
            other.register(argparse.Namespace(worktree=root, source=source, apk=self.old_apk,
                                              gradle_arg=[], verified_sha256=deploy.sha256_file(self.old_apk)))
            state = other.load()
            self.assertNotEqual(state["expected_sha256"], actual)
            with self.assertRaisesRegex(deploy.DeploymentError, "drift"):
                other.require_current(state)


class ApkGitFieldTest(unittest.TestCase):
    def test_extracts_initializer_field_not_accidental_dex_string(self):
        with tempfile.TemporaryDirectory() as folder:
            folder = Path(folder)
            apk = folder / "test.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                archive.writestr("classes.dex", b"Lio/github/ninbyo02/lami/BuildConfig; other aaaaaaa")
            tool = folder / "dexdump"
            tool.write_text("""#!/bin/sh
cat <<'EOF'
Class #0
  Class descriptor  : 'Lio/github/ninbyo02/lami/BuildConfig;'
    name          : 'GIT_SHA'
    value         : null
  | const-string v0, "aaaaaaa"
  | const-string v1, "123abcd"
  | invoke-static {v1}, Ljava/lang/String;.valueOf:(Ljava/lang/Object;)Ljava/lang/String;
  | move-result-object v1
  | sput-object v1, Lio/github/ninbyo02/lami/BuildConfig;.GIT_SHA:Ljava/lang/String;
Class #1
EOF
""")
            tool.chmod(0o755)
            self.assertEqual(deploy.embedded_git_sha(apk, str(tool)), "123abcd")


if __name__ == "__main__":
    unittest.main()
