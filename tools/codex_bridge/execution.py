"""Execution limits and recovery from repeated inspections and validations."""
from collections import Counter, deque
import hashlib
import json
import math
from pathlib import Path
import re
import shlex
import time
from urllib.parse import unquote, urlsplit


class BridgeError(Exception):
    pass


RECOVER_READ_LOOP = (
    "The bridge detected repeated inspections or equivalent browser checks of unchanged files. "
    "Keep the latest user's request and use the information already gathered. "
    "Do not restart a full file scan after context compaction. "
    "If the user asked only for progress, report confirmed results and remaining work now. "
    "If edits are still needed, make the smallest pending edit and validate the changed file. "
    "If only validation remains, use a deterministic check or report the current result and its limits. "
    "Do not invent changes or claim an edit or test was executed without a successful tool result."
)

_NODE_HEREDOC = re.compile(
    r"(?:^|&&[ \t]*)cat[ \t]+>[ \t]*(?P<script>[\w./-]+\.[cm]?js)[ \t]+"
    r"<<[ \t]*'(?P<end>\w+)'[ \t]*\n(?P<body>.*?)\n(?P=end)[ \t]*\n"
    r"[ \t]*node[ \t]+(?P=script)[ \t]*\Z", re.MULTILINE | re.DOTALL)
_FILE_NAVIGATION = re.compile(r"\.goto\(\s*['\"](file://[^'\"]+)['\"]")
_BROWSER_DELAY = re.compile(r"(\.waitForTimeout\()\s*\d+\s*(\))")


def shell_script(command):
    # App Server can prefix the script with its shell invocation.
    if command.startswith(("/bin/", "/usr/bin/")):
        try:
            shell = shlex.split(command)
        except ValueError:
            return command
        if len(shell) == 3 and shell[1] in ("-c", "-lc"):
            return shell[2]
    return command


def browser_check(command, workspace):
    if "playwright" not in command or "file://" not in command:
        return None
    match = _NODE_HEREDOC.search(shell_script(command).rstrip())
    if not match:
        return None
    script = match["body"]
    targets = {}
    for url in _FILE_NAVIGATION.findall(script):
        try:
            local = urlsplit(url)
            path = Path(unquote(local.path)).resolve()
            if local.netloc or not path.is_relative_to(workspace) or path.suffix.lower() not in (".html", ".htm"):
                return None
            info = path.stat()
        except (OSError, ValueError, RuntimeError):
            return None
        targets[path] = (info.st_mtime_ns, info.st_size)
    if not targets:
        return None
    # Different filenames and fixed delays do not change what the probe checks.
    # Keep its inputs and assertions intact so other scenarios remain distinct.
    return hashlib.sha256(_BROWSER_DELAY.sub(r"\1*\2", script).encode()).digest(), targets


class ExecutionBudget:
    def __init__(self, config, *, clock=None):
        self.clock = clock or time.monotonic
        self.total = self._seconds(config, "timeout_seconds", 7200)
        self.idle = self._seconds(config, "idle_timeout_seconds", 600)
        self.started = self.last_progress = self.clock()

    @staticmethod
    def _seconds(config, key, default):
        value = config.get(key, default)
        if isinstance(value, bool) or not isinstance(value, (int, float)) or not math.isfinite(value) or value <= 0:
            raise BridgeError(f"PCの設定 {key} には正の秒数を指定してください。")
        return value

    def check(self):
        now = self.clock()
        if now - self.started >= self.total:
            raise BridgeError(
                f"Codexの実行時間が上限（{self.total / 60:g}分）に達しました。"
                "保存済みの変更はPCに残っています。同じチャットで続行できます。")
        if now - self.last_progress >= self.idle:
            raise BridgeError(
                f"Codexから{self.idle / 60:g}分間進捗がないため停止しました。"
                "保存済みの変更はPCに残っています。推論サーバーの状態を確認してから続行してください。")

    def observe(self, event):
        method = event.get("method", "")
        # Traffic and keepalives alone are not work. Ignore logs, token counters
        # and unrelated notifications so they cannot keep an idle turn alive.
        if (("id" in event and "result" in event) or
                method in ("turn/started", "turn/completed", "turn/plan/updated", "thread/compacted") or
                method in ("item/started", "item/completed") or
                (method.startswith("item/") and method.endswith(("/delta", "Delta")) and
                 event.get("params", {}).get("delta"))):
            self.last_progress = self.clock()


class ReadLoopGuard:
    def __init__(self, workspace):
        self.workspace = Path(workspace).resolve()
        self.files = {}
        self.recent = deque(maxlen=32)
        self.browser_checks = deque(maxlen=16)
        self.corrections = 0
        self.compactions = 0
        self.completed = deque(maxlen=256)

    def reset(self):
        self.files.clear()
        self.recent.clear()
        self.browser_checks.clear()
        self.corrections = 0
        self.compactions = 0

    def observe(self, item):
        identity = item.get("id")
        if identity:
            if identity in self.completed:
                return False
            self.completed.append(identity)
        if item.get("type") == "fileChange" and item.get("status") == "completed":
            self.reset()
            return False
        kind = item.get("type")
        if kind not in ("commandExecution", "contextCompaction") or item.get("status", "completed") != "completed":
            return False
        # Edits through a shell do not emit fileChange. Check previously read
        # files as well, including when the next command reads another file.
        for path, previous in list(self.files.items()):
            try:
                info = path.stat()
                changed = previous != (info.st_mtime_ns, info.st_size)
            except OSError:
                changed = True
            if changed:
                self.reset()
                break
        if kind == "contextCompaction":
            self.compactions += 1
            # Two summaries plus duplicate inspections with no intervening edits
            # are an earlier sign of the read/compact/restart cycle.
            if self.compactions >= 2 and len(self.recent) >= 6 and max(Counter(self.recent).values()) >= 2:
                return self.correct()
            return False
        if item.get("exitCode") != 0:
            return False
        check = browser_check(item.get("command") or "", self.workspace)
        if check:
            fingerprint, targets = check
            self.files.update(targets)
            self.browser_checks.append(fingerprint)
            if self.browser_checks.count(fingerprint) >= 4:
                return self.correct()
        actions = item.get("commandActions") or []
        if not actions or any(action.get("type") not in ("read", "search", "listFiles") for action in actions):
            return False
        for action in actions:
            if action.get("type") != "read" or not action.get("path"):
                continue
            try:
                path = (self.workspace / action["path"]).resolve()
                if not path.is_relative_to(self.workspace) or not path.is_file():
                    continue
                info = path.stat()
                self.files[path] = (info.st_mtime_ns, info.st_size)
            except OSError:
                continue
        if not self.files:
            return False
        # Include actual stdout: repeated polls that show changing results must
        # not be confused with rereading the same unchanged source.
        fingerprint = hashlib.sha256(json.dumps(
            [item.get("command"), item.get("cwd"), item.get("aggregatedOutput")],
            sort_keys=True, ensure_ascii=False).encode()).hexdigest()
        self.recent.append(fingerprint)
        if len(self.recent) < 6 or Counter(self.recent)[fingerprint] < 3:
            return False
        return self.correct()

    def correct(self):
        self.recent.clear()
        self.browser_checks.clear()
        self.compactions = 0
        self.corrections += 1
        if self.corrections > 2:
            raise BridgeError(
                "同じ確認や検証が繰り返され、軌道修正しても作業が進まないため停止しました。"
                "保存済みの変更はPCに残っています。変更点を1つずつ指定して続行してください。")
        return True
