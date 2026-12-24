#!/usr/bin/env python3
"""Serialize LAMI deployments and keep the verified APK and its source together."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile


PACKAGE = "io.github.ninbyo02.lami"
VOICE_SERVICE = PACKAGE + ".assistant.LamiVoiceInteractionService"
BRANCH_PREFIX = "local/device/"
SHA256 = re.compile(r"[0-9a-f]{64}")
GIT_SHA = re.compile(r"[0-9a-f]{7,40}")
CHAT_TESTS = (
    "io.github.ninbyo02.lami.viewmodels.DisplayedChatCleanupTest",
    "io.github.ninbyo02.lami.db.dao.MessageLifecycleDaoTest",
    "io.github.ninbyo02.lami.ui.screens.home.AssistantMessageLifecycleCoordinatorTest",
    "io.github.ninbyo02.lami.db.ChatDatabaseMigration*",
)


class DeploymentError(RuntimeError):
    pass


def require(condition, message):
    if not condition:
        raise DeploymentError(message)


def output(args, cwd=None):
    return subprocess.check_output(args, cwd=cwd, text=True).strip()


def git(root, *args):
    return output(["git", *args], root)


def git_run(root, *args):
    subprocess.run(["git", *args], cwd=root, check=True)


def commit(root, ref):
    return git(root, "rev-parse", "--verify", "--end-of-options", f"{ref}^{{commit}}")


def ancestor(root, parent, child):
    result = subprocess.run(
        ["git", "merge-base", "--is-ancestor", parent, child], cwd=root
    )
    if result.returncode not in (0, 1):
        result.check_returncode()
    return result.returncode == 0


def common_dir(root):
    return Path(git(root, "rev-parse", "--path-format=absolute", "--git-common-dir"))


def clean_checkout(root):
    require(not git(root, "status", "--porcelain", "--untracked-files=normal"),
            f"Commit or resolve changes in {root} before using the device.")


def sha256_file(path):
    with Path(path).open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, value):
    """Publish a whole receipt even if a process is interrupted during writing."""
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
        try:
            json.dump(value, file, indent=2, ensure_ascii=False)
            file.write("\n")
            file.flush()
            os.fsync(file.fileno())
            os.replace(temporary, path)
        finally:
            temporary.unlink(missing_ok=True)
    directory = os.open(path.parent, os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def timestamp():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def component_name(value):
    package, separator, name = value.partition("/")
    if not separator:
        return None
    return package, package + name if name.startswith(".") else name


def assistant_bound(dump, component):
    active = re.search(r"^\s*mComponent=(\S+)", dump, re.MULTILINE)
    binding = re.search(r"^\s*mBound=true\s+mService=(\S+)", dump, re.MULTILINE)
    return (active is not None and component_name(active[1]) == component_name(component) and
            binding is not None and binding[1] != "null")


def ensure_selected_assistant_binding(device, package):
    """Restore the selected LAMI assistant after a package replacement if its binder is stale."""
    setting = ("settings", "--user", "0", "get", "secure", "voice_interaction_service")
    try:
        component = device.shell(*setting)
        if component_name(component) != (package, VOICE_SERVICE):
            return
        if device.shell("am", "get-current-user") != "0":
            return

        def wait_for_binding():
            for attempt in range(6):
                if device.shell(*setting) != component:
                    return None  # The user's assistant choice changed.
                if assistant_bound(device.shell("dumpsys", "-t", "2", "voiceinteraction"), component):
                    return True
                if attempt < 5:
                    time.sleep(1)
            return False

        connected = wait_for_binding()
        if connected is False:
            # Keep the temporary setting change inside one device shell, with
            # restoration on interruption. Do not overwrite a newly chosen assistant.
            require(device.read_identity() == device.identity, "ADB target changed during assistant recovery.")
            device.shell("sh", "-c", """
get_service() { settings --user 0 get secure voice_interaction_service; }
get_assistant() { settings --user 0 get secure assistant; }
selected="$1"
current="$(get_service)" || exit 1
[ "$current" = "$selected" ] || exit 0
original_assistant="$(get_assistant)" || exit 1
restore() {
    current="$(get_service)" || return 1
    if [ -z "$current" ] || [ "$current" = null ]; then
        settings --user 0 put secure voice_interaction_service "$selected" || return 1
    fi
    if [ "$(get_service)" = "$selected" ] && [ -n "$original_assistant" ] && [ "$original_assistant" != null ]; then
        current_assistant="$(get_assistant)" || return 1
        if [ -z "$current_assistant" ] || [ "$current_assistant" = null ]; then
            settings --user 0 put secure assistant "$original_assistant"
        fi
    fi
}
trap restore EXIT
trap 'exit 1' HUP INT TERM
settings --user 0 put secure voice_interaction_service '' || exit 1
for attempt in 1 2 3 4 5; do
    if ! dumpsys -t 2 voiceinteraction | grep -q 'mComponent=.*LamiVoiceInteractionService$'; then
        break
    fi
    sleep 0.2
done
restore || exit 1
trap - EXIT
""", "lami-assistant-rebind", component)
            connected = wait_for_binding()
        if connected is True:
            print("Selected LAMI voice assistant is connected.", flush=True)
        elif connected is False:
            print("APK verified, but the selected LAMI voice assistant has not connected.", file=sys.stderr)
    except (OSError, DeploymentError, subprocess.CalledProcessError) as error:
        print(f"APK verified, but assistant connection recovery failed: {error}", file=sys.stderr)


def sdk_tool(root, name):
    sdk_dirs = [Path(os.environ[key]) for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT")
                if os.environ.get(key)]
    for checkout in (root, common_dir(root).parent):
        properties = checkout / "local.properties"
        if properties.is_file():
            for line in properties.read_text().splitlines():
                if line.startswith("sdk.dir="):
                    sdk_dirs.append(Path(line.removeprefix("sdk.dir=")))
    sdk_dirs.append(Path.home() / "Android" / "Sdk")
    for sdk in sdk_dirs:
        versions = sorted((sdk / "build-tools").glob("*"),
                          key=lambda p: tuple(int(n) for n in re.findall(r"\d+", p.name)),
                          reverse=True)
        for version in versions:
            tool = version / name
            if tool.is_file() and os.access(tool, os.X_OK):
                return str(tool)
    tool = shutil.which(name)
    require(tool, f"Android SDK build tool {name} was not found.")
    return tool


def embedded_git_sha(apk, dexdump):
    """Read the BuildConfig field itself, including the non-inlined initializer."""
    descriptor = "Lio/github/ninbyo02/lami/BuildConfig;"
    with zipfile.ZipFile(apk) as archive, tempfile.TemporaryDirectory() as temporary:
        dex = Path(temporary) / "classes.dex"
        for entry in archive.infolist():
            if not re.fullmatch(r"classes\d*\.dex", entry.filename):
                continue
            data = archive.read(entry)
            if descriptor.encode() not in data:
                continue
            dex.write_bytes(data)
            with subprocess.Popen([dexdump, "-d", str(dex)], stdout=subprocess.PIPE,
                                  stderr=subprocess.DEVNULL, text=True,
                                  errors="replace") as process:
                in_class = False
                registers = {}
                field = False
                try:
                    for line in process.stdout:
                        if "Class descriptor" in line:
                            in_class = descriptor in line
                        elif in_class and line.startswith("Class #"):
                            break
                        if not in_class:
                            continue
                        if "name          :" in line:
                            field = bool(re.search(r"name\s*:\s*'GIT_SHA'", line))
                        if field:
                            value = re.search(r'value\s*:\s*"([0-9a-f]{7,40})"', line)
                            if value:
                                return value.group(1)
                        literal = re.search(r'const-string(?:/jumbo)?\s+(v\d+),\s*"([^"]*)"', line)
                        if literal:
                            registers[literal.group(1)] = literal.group(2)
                        store = re.search(r"sput-object\s+(v\d+),\s*" + re.escape(descriptor) +
                                          r"\.GIT_SHA:Ljava/lang/String;", line)
                        if store:
                            value = registers.get(store.group(1), "")
                            require(GIT_SHA.fullmatch(value),
                                    "Could not read the APK's BuildConfig.GIT_SHA.")
                            return value
                finally:
                    if process.poll() is None:
                        process.terminate()
    raise DeploymentError("APK has no readable LAMI BuildConfig.GIT_SHA.")


def apk_package(root, apk):
    badging = output([sdk_tool(root, "aapt"), "dump", "badging", str(apk)])
    match = re.search(r"^package: name='([^']+)'", badging, re.MULTILINE)
    require(match, f"Could not read applicationId from {apk}.")
    return match.group(1)


def inspect_apk(root, apk, source, package):
    source = commit(root, source)
    require(apk.is_file(), f"APK does not exist: {apk}")
    digest = sha256_file(apk)
    require(apk_package(root, apk) == package,
            f"APK applicationId does not match {package}: {apk}")
    prefix = embedded_git_sha(apk, sdk_tool(root, "dexdump"))
    require(source.startswith(prefix) and commit(root, prefix) == source,
            f"APK was built from {prefix}, expected {source}. Rebuild the merged source.")
    subprocess.run([sdk_tool(root, "apksigner"), "verify", str(apk)], check=True)
    inventory = {}
    with zipfile.ZipFile(apk) as archive:
        for entry in archive.infolist():
            if not entry.is_dir() and entry.filename.startswith(("assets/", "lib/")):
                require(entry.filename not in inventory, f"Duplicate APK entry: {entry.filename}")
                inventory[entry.filename] = {"size": entry.file_size, "crc32": f"{entry.CRC:08x}"}
    require(sha256_file(apk) == digest, "APK changed while its provenance was being checked.")
    return {
        "commit": source, "tree": git(root, "rev-parse", f"{source}^{{tree}}"),
        "embedded_sha": prefix, "sha256": digest, "bytes": apk.stat().st_size,
        "inventory": inventory, "package": package, "verified_at": timestamp(),
    }


class Device:
    def __init__(self, serial):
        self.adb_bin = os.environ.get("ADB", "adb")
        if not serial:
            serial = os.environ.get("ANDROID_SERIAL")
        if not serial:
            connected = [line.split()[0] for line in output([self.adb_bin, "devices"]).splitlines()
                         if len(line.split()) >= 2 and line.split()[1] == "device"]
            require(len(connected) == 1, "Select exactly one ADB target with --serial or ANDROID_SERIAL.")
            serial = connected[0]
        self.serial = serial
        self.identity = self.read_identity()

    def adb(self, *args):
        return [self.adb_bin, "-s", self.serial, *args]

    def shell(self, *args):
        return output(self.adb("shell", shlex.join(args)))

    def read_identity(self):
        require(output(self.adb("get-state")) == "device",
                f"ADB target {self.serial} is not connected.")
        hardware = self.shell("getprop", "ro.serialno")
        if not hardware or hardware.lower() in ("unknown", "null"):
            hardware = self.shell("getprop", "ro.boot.serialno")
        require(hardware and hardware.lower() not in ("unknown", "null"),
                "The device has no stable hardware serial; connect a supported target.")
        return hashlib.sha256(hardware.encode()).hexdigest()

    def installed_sha(self, package):
        require(self.read_identity() == self.identity,
                "ADB endpoint now refers to a different device.")
        result = subprocess.run(self.adb("shell", "pm", "path", "--user", "0", package),
                                text=True, capture_output=True)
        paths = [line.removeprefix("package:") for line in result.stdout.splitlines()
                 if line.startswith("package:")]
        if not paths:
            # Distinguish an absent package from an ADB/PackageManager failure.
            require(not result.stdout.strip() and not result.stderr.strip(),
                    f"Cannot query {package}: {result.stdout} {result.stderr}")
            packages = self.shell("pm", "list", "packages", "--user", "0", package).splitlines()
            require(f"package:{package}" not in packages, f"Cannot locate installed {package}.")
            return None
        result.check_returncode()
        require(len(paths) == 1 and paths[0].endswith("/base.apk"),
                f"{package} is a split installation; a single APK cannot verify its contents.")
        digest = self.shell("sha256sum", paths[0]).split()
        require(digest and SHA256.fullmatch(digest[0]), "Failed to hash the installed APK.")
        return digest[0]

    def install(self, apk, package, clean, options, previous_sha):
        require(self.installed_sha(package) == previous_sha,
                "The installed APK changed before the ADB install command.")
        if clean:
            subprocess.run(self.adb("uninstall", "--user", "0", package), check=True)
        subprocess.run(self.adb("install", "-r", "-t", "--user", "0",
                                *options, str(apk)), check=True)


class Deployment:
    def __init__(self, root, device, package):
        require(re.fullmatch(r"io\.github\.ninbyo02\.lami(?:\.[A-Za-z0-9_]+)*", package),
                f"Unsupported LAMI package: {package}")
        self.root = root
        self.device = device
        self.package = package
        self.common = common_dir(root)
        self.shared = self.common / "lami-device" / device.identity
        self.host_directory = Path.home() / ".local/state/lami-android/devices" / device.identity
        self.owner_file = self.host_directory / (package + ".json")
        self.directory = self.shared / package
        self.state_file = self.directory / "state.json"
        self.branch = f"{BRANCH_PREFIX}{device.identity}/{package}"
        self.source_ref_prefix = f"refs/lami-device/{device.identity}/{package}"

    def require_owner(self):
        if self.owner_file.exists():
            owner = json.loads(self.owner_file.read_text())
            require(owner["git_common_dir"] == str(self.common),
                    f"This device/package is managed by {owner['git_common_dir']}. Use that repository.")

    @contextmanager
    def locked(self):
        self.host_directory.mkdir(parents=True, exist_ok=True)
        with (self.host_directory / "device.lock").open("a") as lock:
            fcntl.flock(lock, fcntl.LOCK_EX)
            require(self.device.read_identity() == self.device.identity,
                    "ADB device changed while waiting for the deployment lock.")
            self.require_owner()
            yield

    def pin_sources(self, sources):
        commands = []
        for source in sorted(set(sources)):
            require(re.fullmatch(r"[0-9a-f]{40}", source), "Invalid recorded source commit.")
            commands.append(f"update {self.source_ref_prefix}/{source} {source}\n")
        if commands:
            subprocess.run(["git", "update-ref", "--stdin"], cwd=self.root,
                           input="".join(commands), text=True, check=True)

    def submit(self, includes):
        # Publish immutable commit refs before waiting for the device lock. If
        # the submitter is interrupted, the next holder can recover the refs.
        self.require_owner()
        sources = [commit(self.root, ref) for ref in includes]
        self.pin_sources(sources)
        return sources

    def queued_sources(self, state, sources=()):
        queued = [target for target in dict.fromkeys([*state["queued"], *sources])
                  if not ancestor(self.root, target, state["head"])]
        pinned = git(self.root, "for-each-ref", "--format=%(objectname)",
                     f"--no-merged={state['head']}", self.source_ref_prefix + "/").splitlines()
        return list(dict.fromkeys([*queued, *pinned]))

    def save(self, state):
        # The registry must survive deletion of a submitting work branch or
        # worktree. Pin every recorded source before publishing its JSON.
        sources = {state["head"], *state["queued"], *state["observations"].values()}
        if state["installed"]:
            sources.add(state["installed"]["commit"])
        if state["pending"]:
            sources.add(state["pending"]["receipt"]["commit"])
        self.pin_sources(sources)
        write_json(self.state_file, state)

    def load(self):
        require(self.state_file.is_file(),
                f"No managed branch for {self.package}. Run device register first.")
        state = json.loads(self.state_file.read_text())
        require(state["version"] == 1 and state["branch"] == self.branch and state["package"] == self.package,
                "Device registry does not match the selected target.")
        state.setdefault("observations", {})
        return state

    def worktree(self, state):
        root = Path(state["worktree"])
        require(root.is_dir() and common_dir(root) == common_dir(self.root),
                f"Managed checkout is missing: {root}")
        require(git(root, "branch", "--show-current") == self.branch,
                f"Managed checkout must remain on {self.branch}.")
        clean_checkout(root)
        head = commit(root, "HEAD")
        require(ancestor(root, state["head"], head),
                "The managed branch was rewound. Restore its recorded head before deploying.")
        if state["installed"]:
            installed = state["installed"]["commit"]
            require(ancestor(root, installed, head) or installed in state["queued"],
                    "The managed branch lost a verified installation.")
        return root

    def fetch_future(self):
        git_run(self.root, "fetch", "--no-tags", "origin",
                "refs/heads/future:refs/remotes/origin/future")
        return commit(self.root, "origin/future")

    def retain(self, apk, receipt):
        destination = self.directory / "apks" / (receipt["sha256"] + ".apk")
        destination.parent.mkdir(parents=True, exist_ok=True)
        if not destination.exists():
            with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as file:
                temporary = Path(file.name)
            try:
                shutil.copyfile(apk, temporary)
                require(sha256_file(temporary) == receipt["sha256"],
                        "APK changed while being staged; rebuild it.")
                with temporary.open("rb") as stream:
                    os.fsync(stream.fileno())
                os.replace(temporary, destination)
                directory = os.open(destination.parent, os.O_DIRECTORY)
                try:
                    os.fsync(directory)
                finally:
                    os.close(directory)
            finally:
                temporary.unlink(missing_ok=True)
        require(sha256_file(destination) == receipt["sha256"], "Retained APK is corrupted.")
        return {**receipt, "apk": str(destination)}

    def finish(self, state, receipt, *, reconcile=False, historical=False):
        old = state["installed"]
        if old and old["sha256"] != receipt["sha256"]:
            state["previous_sha256"] = old["sha256"]
        receipt = {**receipt, "installed_sha256": receipt["sha256"]}
        if historical:
            receipt["registered_at"] = timestamp()
            receipt.pop("verified_at", None)
        else:
            receipt["verified_at"] = timestamp()
        state["installed"] = receipt
        state["expected_sha256"] = receipt["sha256"]
        if reconcile:
            # An out-of-band APK may also contain newer assets. Preserve both inventories.
            state["protected_entries"].update(receipt["inventory"])
        else:
            state["protected_entries"] = receipt["inventory"]
            state["observations"] = {}
        state["pending"] = None
        write_json(self.directory / "receipts" / (receipt["sha256"] + ".json"), receipt)
        self.save(state)
        # Only manager-owned binaries are pruned; all source/hash receipts remain.
        keep = {receipt["sha256"], state["previous_sha256"], *state["observations"]}
        for path in (self.directory / "apks").glob("*.apk"):
            if SHA256.fullmatch(path.stem) and path.stem not in keep:
                path.unlink()
        print(f"Verified {self.package}: {receipt['commit']} {receipt['sha256']}", flush=True)

    def record_drift(self, state, actual):
        if actual == state["expected_sha256"]:
            return
        name = actual or "absent"
        require(name == "absent" or SHA256.fullmatch(name), "Invalid observed SHA-256.")
        path = self.directory / "drift" / (name + ".json")
        previous = json.loads(path.read_text()) if path.exists() else {}
        record = {**previous, "first_seen": previous.get("first_seen", timestamp()),
                  "last_seen": timestamp(), "expected_sha256": state["expected_sha256"],
                  "observed_sha256": actual, "managed_head": state["head"]}
        write_json(path, record)
        state["last_drift"] = record
        self.save(state)

    def resolve_pending(self, state):
        actual = self.device.installed_sha(self.package)
        pending = state["pending"]
        if pending:
            receipt = pending["receipt"]
            if actual == receipt["sha256"]:
                self.worktree(state)
                require(ancestor(self.root, receipt["commit"], state["head"]),
                        "Interrupted installation source was lost from the managed branch.")
                self.finish(state, receipt)
            elif actual == state["expected_sha256"]:
                state["pending"] = None
                self.save(state)
            elif pending["clean"] and actual is None:
                # Explicit clean install was interrupted after uninstalling. Keep the
                # previous verified source/inventory and build the newest candidate again.
                state["expected_sha256"] = None
                state["pending"] = None
                self.save(state)
            else:
                self.record_drift(state, actual)
                raise DeploymentError(f"Interrupted installation and unexpected APK: {actual}. "
                                      "Inspect/reconcile the currently installed APK.")
        self.record_drift(state, actual)
        return actual

    def require_current(self, state):
        actual = self.resolve_pending(state)
        require(actual == state["expected_sha256"],
                f"Installed APK drift: expected {state['expected_sha256']}, actual {actual}. "
                "Reconcile the exact installed APK/source before updating.")
        return actual

    def register(self, args):
        require(not self.state_file.exists(), "This device/package is already registered.")
        actual = self.device.installed_sha(self.package)
        receipt = None
        if args.apk:
            require(args.source, "Registering an APK requires its source commit.")
            receipt = inspect_apk(self.root, args.apk, args.source, self.package)
            if args.verified_sha256:
                require(receipt["sha256"] == args.verified_sha256,
                        "APK does not match the previously verified SHA-256.")
            else:
                require(actual == receipt["sha256"], "APK is not the installed APK.")
        else:
            require(actual is None and not args.verified_sha256 and not args.source,
                    "An existing installation must be registered with its verified APK/source.")
        baseline = receipt["commit"] if receipt else self.fetch_future()
        write_json(self.owner_file, {"git_common_dir": str(self.common), "branch": self.branch})
        if args.worktree:
            worktree = args.worktree.resolve()
            require(common_dir(worktree) == common_dir(self.root), "Worktree belongs to another repository.")
            clean_checkout(worktree)
            current = git(worktree, "branch", "--show-current")
            require(current and current not in ("main", "future") and
                    (not current.startswith(BRANCH_PREFIX) or current == self.branch),
                    "Choose a dedicated, clean local device checkout to register.")
            require(ancestor(worktree, baseline, commit(worktree, "HEAD")),
                    "Selected worktree does not contain the verified source.")
            if current != self.branch:
                git_run(worktree, "switch", "-c", self.branch)
        else:
            worktree = self.directory / "worktree"
            if worktree.exists():
                require(git(worktree, "branch", "--show-current") == self.branch and
                        ancestor(worktree, baseline, commit(worktree, "HEAD")),
                        "Existing managed worktree does not contain the registration source.")
                clean_checkout(worktree)
            else:
                git_run(self.root, "worktree", "add", "-b", self.branch, str(worktree), baseline)
        state = {
            "version": 1, "package": self.package, "branch": self.branch,
            "worktree": str(worktree), "head": commit(worktree, "HEAD"),
            "gradle_args": args.gradle_arg, "installed": None, "previous_sha256": None,
            "expected_sha256": None, "protected_entries": {}, "pending": None, "queued": [],
            "observations": {},
        }
        if receipt:
            receipt = self.retain(args.apk, receipt)
            if not args.verified_sha256:
                require(self.device.installed_sha(self.package) == receipt["sha256"],
                        "Installed APK changed during registration.")
            self.finish(state, receipt, historical=actual != receipt["sha256"])
        else:
            self.save(state)
        print(f"Managed branch: {self.branch}\nWorktree: {worktree}", flush=True)
        if actual != state["expected_sha256"]:
            print(f"WARNING: current APK {actual} differs from the registered verified baseline. "
                  "Deployment is blocked until reconciled.", file=sys.stderr)

    def enqueue(self, state, includes):
        # Recover submissions from refs even when their workers stopped before
        # they could acquire the lock and write the registry.
        sources = self.submit(includes)
        state["queued"] = self.queued_sources(state, sources)
        self.save(state)

    def prepare(self, state, includes):
        self.enqueue(state, includes)
        root = self.worktree(state)
        future = self.fetch_future()
        self.enqueue(state, [future])
        targets = list(dict.fromkeys([future, *state["queued"]]))
        for target in targets:
            if not ancestor(root, target, commit(root, "HEAD")):
                # Leave conflicted merges in the dedicated checkout for review.
                git_run(root, "merge", "--no-edit", target)
        head = commit(root, "HEAD")
        require(ancestor(root, state["head"], head), "Device integration lost its previous head.")
        for target in targets:
            require(ancestor(root, target, head), f"Device integration lost {target}.")
        clean_checkout(root)
        state["head"] = head
        self.enqueue(state, [])
        print(f"Prepared {self.branch}: {head}\nWorktree: {root}", flush=True)
        return root

    def reconcile(self, state, args):
        actual = self.device.installed_sha(self.package)
        receipt = inspect_apk(self.root, args.apk, args.source, self.package)
        require(receipt["sha256"] == args.sha256, "APK does not match the supplied SHA-256.")
        if args.previously_verified:
            require(args.record_only, "Historical observations must be recorded without installing.")
            receipt = self.retain(args.apk, receipt)
            receipt["registered_at"] = timestamp()
            receipt["previously_verified"] = True
            receipt.pop("verified_at", None)
            write_json(self.directory / "receipts" / (receipt["sha256"] + ".json"), receipt)
            state["observations"][receipt["sha256"]] = receipt["commit"]
            state["protected_entries"].update(receipt["inventory"])
            self.enqueue(state, [receipt["commit"]])
            print("Previously verified source and inventory recorded; current APK was not changed.")
            return
        require(receipt["sha256"] == actual,
                "Reconciliation requires the exact APK currently installed on this device.")
        receipt = self.retain(args.apk, receipt)
        require(self.device.installed_sha(self.package) == actual,
                "The installed APK changed during reconciliation.")
        # Record the observed, verified build and preserve both source histories
        # before attempting a merge. This also survives a conflict or interruption.
        self.enqueue(state, [receipt["commit"]])
        self.finish(state, receipt, reconcile=True)
        if args.record_only:
            print("Observed source has been queued; resolve the integration before deploying.")
        else:
            self.prepare(state, [])

    def install(self, state, apk, receipt, args):
        self.enqueue(state, [])
        if state["queued"]:
            return False
        removed = sorted(set(state["protected_entries"]) - set(receipt["inventory"]))
        permitted = sorted(set(args.allow_removed))
        require(removed == permitted and (not removed or args.removal_reason),
                f"APK lost packaged assets/native entries: {removed}. "
                "For an intentional removal, name each entry with --allow-removed and "
                "provide --removal-reason.")
        receipt = self.retain(apk, receipt)
        receipt["removed_entries"] = removed
        if removed:
            receipt["removal_reason"] = args.removal_reason
        actual = self.require_current(state)
        root = self.worktree(state)
        require(commit(root, "HEAD") == receipt["commit"] == state["head"],
                "The managed branch changed after the APK was built.")
        future = self.fetch_future()
        self.enqueue(state, [])
        if state["queued"] or not ancestor(root, future, receipt["commit"]):
            return False
        require(self.device.installed_sha(self.package) == actual,
                "The installed APK changed before installation.")
        if actual != receipt["sha256"] or args.clean_install:
            options = shlex.split(os.environ.get("LAMI_ADB_INSTALL_OPTIONS", "--no-streaming"))
            require(not any(option in ("-d", "--downgrade", "--user") or
                            option.startswith("--user=") for option in options),
                    "ADB downgrade/user override flags are not supported for managed installations.")
            state["pending"] = {"receipt": receipt, "clean": args.clean_install}
            self.save(state)
            self.device.install(Path(receipt["apk"]), self.package,
                                args.clean_install and actual is not None, options, actual)
        final_sha = self.device.installed_sha(self.package)
        require(final_sha == receipt["sha256"],
                f"Installed APK verification failed: {final_sha} != {receipt['sha256']}. "
                "The pending receipt has been retained.")
        self.finish(state, receipt)
        ensure_selected_assistant_binding(self.device, self.package)
        return True

    def deploy(self, state, args):
        self.enqueue(state, args.include)
        self.require_current(state)
        for _ in range(3):
            root = self.prepare(state, [])
            if state["queued"]:
                print("A newer source was submitted during integration. Integrating again.", flush=True)
                continue
            source = state["head"]
            gradle_args = state["gradle_args"] + args.gradle_arg
            require(all(arg.startswith("-") for arg in gradle_args),
                    "Use option=value for Gradle arguments; task arguments are chosen by the manager.")
            if args.flavor == "standard":
                tasks = [":app:testStandardDebugUnitTest"]
                for name in CHAT_TESTS:
                    tasks.extend(["--tests", name])
                subprocess.run(["./gradlew", *gradle_args, *tasks], cwd=root, check=True)
            variant = args.flavor[0].upper() + args.flavor[1:]
            subprocess.run(["./gradlew", *gradle_args, f":app:assemble{variant}Debug"],
                           cwd=root, check=True)
            clean_checkout(root)
            require(commit(root, "HEAD") == source, "Managed source changed during build.")
            output_dir = root / "app/build/outputs/apk" / args.flavor / "debug"
            metadata = json.loads((output_dir / "output-metadata.json").read_text())
            require(metadata["applicationId"] == self.package and
                    metadata["variantName"] == args.flavor + "Debug",
                    "Gradle produced the wrong variant or applicationId.")
            elements = metadata["elements"]
            require(len(elements) == 1 and elements[0]["type"] == "SINGLE",
                    "Managed installation requires a single APK.")
            apk = output_dir / elements[0]["outputFile"]
            receipt = inspect_apk(root, apk, source, self.package)
            receipt["gradle_args"] = gradle_args
            if self.install(state, apk, receipt, args):
                future = self.fetch_future()
                self.enqueue(state, [])
                if not state["queued"] and ancestor(root, future, source):
                    return
                # A new source arrived during installation. The installed source
                # still includes the preceding device head.
                args.clean_install = False
                args.allow_removed = []
            print("A newer source was submitted or origin/future advanced. Integrating and rebuilding.", flush=True)
        raise DeploymentError("Sources changed repeatedly; rerun the managed deployment.")

    def install_apk(self, state, args):
        self.enqueue(state, [])
        self.require_current(state)
        source = commit(self.root, args.source)
        require(commit(self.root, "HEAD") == source,
                "Run install-apk from the clean source checkout used to build it.")
        clean_checkout(self.root)
        root = self.worktree(state)
        future = self.fetch_future()
        require(ancestor(root, commit(root, "HEAD"), source) and ancestor(root, future, source) and
                all(ancestor(root, target, source) for target in state["queued"]),
                "Prebuilt APK source is stale. Integrate the managed branch, queued commits and origin/future first.")
        receipt = inspect_apk(self.root, args.apk, source, self.package)
        require(receipt["sha256"] == args.sha256, "APK differs from its expected SHA-256.")
        git_run(root, "merge", "--ff-only", source)
        state["head"] = source
        self.enqueue(state, [])
        require(self.install(state, args.apk, receipt, args),
                "A newer source was submitted or origin/future advanced. Deploy the merged source.")
        future = self.fetch_future()
        self.enqueue(state, [])
        require(not state["queued"] and ancestor(root, future, source),
                "A newer source arrived during installation. Deploy the merged source.")

    def probe_install(self, apk):
        digest = sha256_file(apk)
        require(apk_package(self.root, apk) == self.package,
                f"Probe APK applicationId does not match {self.package}.")
        actual = self.device.installed_sha(self.package)
        emulator = (self.device.serial.startswith("emulator-") and
                    self.device.shell("getprop", "ro.kernel.qemu") == "1")
        if self.state_file.exists() or self.owner_file.exists() or (self.package == PACKAGE and not emulator):
            state = self.load()
            self.require_current(state)
            require(digest == actual,
                    "Diagnostic APK differs from the managed installation. "
                    "Deploy the committed source or use install-apk with its recorded build SHA-256 first.")
            require(sha256_file(apk) == digest, "Probe APK changed during verification.")
            print(f"Verified managed {self.package}: {digest}", flush=True)
            return
        # Separate diagnostic packages and dedicated emulators can run exact
        # historical APKs without changing any managed branch on the phone.
        with tempfile.TemporaryDirectory(dir=self.host_directory) as temporary:
            staged = Path(temporary) / "probe.apk"
            shutil.copyfile(apk, staged)
            require(sha256_file(staged) == digest, "Probe APK changed while being staged.")
            if digest != actual:
                self.device.install(staged, self.package, False, ["--no-streaming"], actual)
            require(self.device.installed_sha(self.package) == digest,
                    "Installed probe APK SHA-256 does not match.")
        print(f"Verified isolated probe {self.package}: {digest}", flush=True)

    def status(self, state):
        actual = self.resolve_pending(state)
        self.enqueue(state, [])
        root = Path(state["worktree"])
        head = commit(root, "HEAD")
        known_future = commit(self.root, "origin/future")
        installed = state["installed"]
        hash_matches = actual == state["expected_sha256"]
        source_matches = (installed is not None and actual is not None and
                          installed["tree"] == git(root, "rev-parse", f"{head}^{{tree}}"))
        future_included = ancestor(root, known_future, head)
        print(json.dumps({"branch": self.branch, "worktree": str(root),
                          "managed_head": head, "known_future": known_future,
                          "last_verified": installed["commit"] if installed else None,
                          "expected_sha256": state["expected_sha256"], "installed_sha256": actual,
                          "matches": hash_matches, "source_matches_managed": source_matches,
                          "known_future_included": future_included,
                          "queued": state["queued"], "last_drift": state.get("last_drift"),
                          "registry": str(self.state_file)}, indent=2))
        require(hash_matches, "Installed APK differs from the verified registry; reconcile first.")
        self.worktree(state)
        require(not state["queued"], "Requested source commits are still awaiting integration.")
        require(source_matches and future_included,
                "Managed source or known future is ahead of the installed APK. Deploy the latest source.")


def add_target(parser):
    parser.add_argument("--serial", required=True, help="Explicit adb device serial or HOST:PORT")
    parser.add_argument("--package", default=PACKAGE)


def add_install_options(parser):
    parser.add_argument("--clean-install", action="store_true")
    parser.add_argument("--allow-removed", action="append", default=[], metavar="APK_ENTRY")
    parser.add_argument("--removal-reason")


def enable_alias(root):
    aliases = {
        "lami-device": ("scripts/device_update.py", "python3"),
        "lami-update": ("update.sh", "bash"),
    }
    definitions = {}
    for name, (path, interpreter) in aliases.items():
        definition = ("""!f() { script=$(mktemp) || return; trap 'rm -f -- "$script"' EXIT; """
                      f'git show refs/remotes/origin/future:{path} >"$script" && '
                      f'{interpreter} "$script" "$@"; }}; f')
        existing = subprocess.run(["git", "config", "--local", "--get", f"alias.{name}"],
                                  cwd=root, text=True, capture_output=True)
        require(existing.returncode in (0, 1), f"Could not read the local {name} alias.")
        require(existing.returncode or existing.stdout.strip() == definition,
                f"The local {name} alias already has a different definition.")
        definitions[name] = definition
    for name, definition in definitions.items():
        git_run(root, "config", "--local", f"alias.{name}", definition)
    print("Shared commands enabled: git lami-device and git lami-update")



def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("enable", help="Install the shared Git alias for all linked worktrees")
    register = commands.add_parser("register")
    add_target(register)
    register.add_argument("--worktree", type=Path)
    register.add_argument("--apk", type=Path)
    register.add_argument("--source")
    register.add_argument("--verified-sha256", help="Previously verified baseline, even if the device drifted")
    register.add_argument("--gradle-arg", action="append", default=[])
    status = commands.add_parser("status")
    add_target(status)
    probe = commands.add_parser("probe-install", help="Verified diagnostic install; managed packages use the deployment guard")
    probe.add_argument("--serial", help="Explicit ADB target; otherwise require a single connected device")
    probe.add_argument("--package", required=True)
    probe.add_argument("--apk", required=True, type=Path)
    for name in ("queue", "prepare"):
        command = commands.add_parser(name)
        add_target(command)
        command.add_argument("--include", action="append", default=[])
    deploy = commands.add_parser("deploy")
    add_target(deploy)
    deploy.add_argument("--include", action="append", default=[])
    deploy.add_argument("--flavor", default="standard")
    deploy.add_argument("--gradle-arg", action="append", default=[])
    add_install_options(deploy)
    for name in ("install-apk", "reconcile"):
        command = commands.add_parser(name)
        add_target(command)
        command.add_argument("--apk", required=True, type=Path)
        command.add_argument("--source", required=True)
        command.add_argument("--sha256", required=True)
        if name == "install-apk":
            add_install_options(command)
        else:
            command.add_argument("--record-only", action="store_true",
                                 help="Record the verified observed APK/source and queue its merge")
            command.add_argument("--previously-verified", action="store_true",
                                 help="With --record-only, preserve a previous verified observation")
    args = parser.parse_args()
    try:
        root = Path(git(Path.cwd(), "rev-parse", "--show-toplevel"))
        if args.command == "enable":
            enable_alias(root)
            return 0
        if hasattr(args, "apk") and args.apk:
            args.apk = args.apk.resolve()
        manager = Deployment(root, Device(args.serial), args.package)
        if args.command in ("queue", "prepare", "deploy") and args.include:
            args.include = manager.submit(args.include)
        with manager.locked():
            if args.command == "register":
                manager.register(args)
            elif args.command == "probe-install":
                manager.probe_install(args.apk)
            else:
                if args.command == "deploy" and not manager.state_file.exists():
                    # A first install on an empty target can safely establish a branch.
                    # Existing unknown installations must be explicitly registered.
                    manager.register(argparse.Namespace(apk=None, source=None,
                                                        verified_sha256=None, worktree=None,
                                                        gradle_arg=[]))
                state = manager.load()
                if args.command == "status":
                    manager.status(state)
                elif args.command == "queue":
                    require(args.include, "Supply at least one --include commit.")
                    manager.enqueue(state, args.include)
                    print(json.dumps({"queued": state["queued"]}, indent=2))
                elif args.command == "prepare":
                    manager.prepare(state, args.include)
                elif args.command == "deploy":
                    require(re.fullmatch(r"[A-Za-z][A-Za-z0-9]*", args.flavor), "Invalid flavor.")
                    manager.deploy(state, args)
                elif args.command == "install-apk":
                    manager.install_apk(state, args)
                elif args.command == "reconcile":
                    manager.reconcile(state, args)
    except (DeploymentError, OSError, ValueError, KeyError, subprocess.CalledProcessError,
            zipfile.BadZipFile) as error:
        print(f"Device update stopped: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
