"""Publish actual HTML files, rather than asking the model to transcribe them again."""
import hashlib
import os
from pathlib import Path
import re
import stat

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
            try:
                if not path.resolve().is_relative_to(root):
                    continue
                fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
                with os.fdopen(fd, "rb") as file:
                    info = os.fstat(file.fileno())
                    if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_HTML_BYTES:
                        continue
                    data = file.read(MAX_HTML_BYTES + 1)
                if len(data) > MAX_HTML_BYTES:
                    continue
                source = data.decode("utf-8-sig")
                if complete_only and not re.match(r"\s*(?:<!doctype\s+html\b|<html\b)", source, re.I):
                    continue
                if complete_only and not re.search(r"</html>\s*$", source, re.I):
                    continue
                result[path.relative_to(root).as_posix()] = (hashlib.sha256(data).hexdigest(), source)
                if len(result) >= 64:
                    return result
            except (OSError, UnicodeError):
                continue
    return result


def html_downloads(workspace, before, answer, *, incomplete=False, references="", invalid_names=()):
    after = html_snapshot(workspace)
    for name in invalid_names:
        after.pop(name, None)
        if incomplete and name in before and complete_html(before[name][1]):
            after[name] = before[name]
    blocks = []
    for name, (digest, source) in after.items():
        mentioned = name in (answer + "\n" + references) or Path(name).name in (answer + "\n" + references)
        changed = before.get(name, (None,))[0] != digest
        backup = any(part in name.lower() for part in (".backup.", ".bak.", ".before-"))
        if (incomplete and not mentioned) or (not incomplete and not changed and not mentioned) or (backup and not mentioned):
            continue
        # An exact completed document already present in the answer needs no second copy.
        if source.strip() in answer:
            continue
        fence = "`" * max(3, 1 + max((len(m[0]) for m in re.finditer(r"`+", source)), default=0))
        title = ("修正前のHTML（今回の修正は未完了）" if name in invalid_names else "保存済みのHTML（今回の修正は未完了）") if incomplete else "ダウンロード用HTML（PCの保存ファイル）"
        safe_name = name.replace("`", "").replace("\n", " ")
        blocks.append(f"\n\n{title}: {safe_name}\n\n{fence}html\n{source}\n{fence}")
    return "".join(blocks)
