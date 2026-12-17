"""Publish actual HTML files, rather than asking the model to transcribe them again."""
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import stat

from execution import shell_script

MAX_HTML_BYTES = 2 * 1024 * 1024
_FENCE = re.compile(r"^\s*(`{3,}|~{3,})(.*)$")
_TOOL = re.compile(r"<tool_call\b|<function\s*=|<parameter\s*=", re.I)


def complete_html(source):
    return bool(re.match(r"\s*(?:<!doctype\s+html\b|<html\b)", source, re.I) and re.search(r"</html>\s*$", source, re.I))


def has_unexecuted_tool_call(text):
    fence = None
    for line in text.splitlines():
        match = _FENCE.match(line)
        if match:
            marker, suffix = match.groups()
            if fence is None:
                fence = marker
            elif marker[0] == fence[0] and len(marker) >= len(fence) and not suffix.strip():
                fence = None
        elif fence is None and _TOOL.search(line):
            return True
    return False


def read_html_bytes(root, path):
    try:
        if path.resolve() != path or not path.is_relative_to(root):
            return None
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as file:
            info = os.fstat(file.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_HTML_BYTES:
                return None
            data = file.read(MAX_HTML_BYTES + 1)
        if len(data) <= MAX_HTML_BYTES:
            return data
    except (OSError, ValueError, RuntimeError):
        pass
    return None


def _read_html(root, path, *, complete_only):
    data = read_html_bytes(root, path)
    if data is None:
        return None
    try:
        source = data.decode("utf-8-sig")
    except UnicodeError:
        return None
    if not complete_only or complete_html(source):
        return hashlib.sha256(data).hexdigest(), source
    return None


def is_html_backup(name):
    return any(part in name.lower() for part in (".backup.", ".bak.", ".before-"))


def html_snapshot(workspace, *, complete_only=True):
    root = Path(workspace).resolve()
    result = {}
    for directory, dirs, files in os.walk(root, followlinks=False):
        relative = Path(directory).relative_to(root)
        dirs[:] = [d for d in dirs if not d.startswith(".") and d not in ("node_modules", "build", "dist")
                   and not (Path(directory) / d).is_symlink() and len(relative.parts) < 4]
        for name in files:
            if not name.lower().endswith((".html", ".htm")):
                continue
            path = Path(directory) / name
            contents = _read_html(root, path, complete_only=complete_only)
            if contents:
                result[path.relative_to(root).as_posix()] = contents
                if len(result) >= 64:
                    return result
    return result


def checked_html(workspace, item):
    """Identify the saved revision from a successful workspace HTML check."""
    command = item.get("command") or ""
    if (item.get("type") != "commandExecution" or item.get("status") != "completed" or
            item.get("exitCode") != 0 or "check_html.py" not in command):
        return None
    root = Path(workspace).resolve()
    try:
        # An edit and its check can share one shell call. Interpret its final
        # command and the JSON report at the end of stdout.
        last_line = shell_script(command).strip().rsplit("\n", 1)[-1]
        lexer = shlex.shlex(last_line, posix=True, punctuation_chars="&;")
        lexer.whitespace_split = True
        lexer.commenters = ""
        cwd = Path(item.get("cwd") or root)
        args = []
        for token in lexer:
            if token in ("&&", ";"):
                if len(args) == 2 and args[0] == "cd":
                    cwd /= args[1]
                args.clear()
            else:
                args.append(token)
        if (len(args) < 3 or Path(args[0]).name not in ("python", "python3") or
                (cwd / args[1]).resolve() != root / ".lami" / "check_html.py"):
            return None
        output = (item.get("aggregatedOutput") or "").strip()
        report = json.loads(output[output.rfind("\n{") + 1:])
        if not isinstance(report, dict) or report.get("ok") is not True or report.get("errors") != []:
            return None
        filename = report.get("file")
        if not isinstance(filename, str) or Path(filename) not in map(Path, args[2:]):
            return None
        path = cwd / filename
        relative = path.resolve().relative_to(root)
        if relative.suffix.lower() not in (".html", ".htm"):
            return None
        contents = _read_html(root, root / relative, complete_only=True)
        if contents:
            return relative.as_posix(), contents[0]
    except (OSError, ValueError, RuntimeError):
        pass
    return None


def html_downloads(workspace, before, answer, *, incomplete=False, references="", invalid_names=(), checked=None,
                   managed=None):
    checked = checked or {}
    managed = managed or {}
    after = html_snapshot(workspace)
    # The regular snapshot is bounded. A successful check identifies a specific
    # file even when there are more documents in the workspace than it scans.
    root = Path(workspace).resolve()
    for name, digest in checked.items():
        if name in after:
            continue
        contents = _read_html(root, root / name, complete_only=True)
        if contents and contents[0] == digest:
            after[name] = contents
    for name in invalid_names:
        after.pop(name, None)
        if incomplete and name in before and complete_html(before[name][1]):
            after[name] = before[name]
    for name, contents in managed.items():
        after[name] = contents
    last_answer_line = answer.rstrip().rsplit("\n", 1)[-1].strip()
    blocks = []
    mentioned_text = answer + "\n" + references
    for name, (digest, source) in after.items():
        mentioned = name in mentioned_text or Path(name).name in mentioned_text
        changed = before.get(name, (None,))[0] != digest
        verified = checked.get(name) == digest
        if name not in managed and ((not (mentioned or verified) and (incomplete or not changed)) or
                                    (is_html_backup(name) and not mentioned)):
            continue
        # An exact completed document already present in the answer needs no second copy.
        if name not in managed and source.strip() in answer:
            continue
        fence = "`" * max(3, 1 + max((len(m[0]) for m in re.finditer(r"`+", source)), default=0))
        title = ("修正前のHTML（今回の修正は未完了）" if name in invalid_names else "保存済みのHTML（今回の修正は未完了）") if incomplete else "ダウンロード用HTML（PCの保存ファイル）"
        safe_name = name.replace("`", "").replace("\n", " ")
        heading = f"{title}: {safe_name}"
        block = f"{fence}html\n{source}\n{fence}"
        if last_answer_line == heading:
            blocks.insert(0, f"\n\n{block}")
        else:
            blocks.append(f"\n\n{heading}\n\n{block}")
    return "".join(blocks)
