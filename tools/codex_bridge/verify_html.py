"""Check saved HTML and return concrete failures to the same local Codex model."""
import argparse
from html.parser import HTMLParser
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time


class Scripts(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=False)
        self.scripts = []
        self.current = None

    def handle_starttag(self, tag, attrs):
        if tag == "script":
            attrs = dict(attrs)
            kind = attrs.get("type", "").lower()
            if not attrs.get("src") and kind in ("", "text/javascript", "application/javascript", "module"):
                self.current = [kind, ""]

    def handle_data(self, data):
        if self.current is not None:
            self.current[1] += data

    def handle_endtag(self, tag):
        if tag == "script" and self.current is not None:
            self.scripts.append(self.current)
            self.current = None


def verify_html(path, settings=None, screenshots=None, *, sandbox=None, heartbeat=None):
    path = Path(path).resolve()
    settings = settings or {}
    try:
        source = path.read_text(encoding="utf-8-sig")
    except (OSError, UnicodeError) as error:
        return ["HTMLを読み込めません: " + str(error)]
    if not re.match(r"\s*(?:<!doctype\s+html\b|<html\b)", source, re.I) or not re.search(r"</html>\s*$", source, re.I):
        return ["単体で開ける完全なHTML文書にしてください（開始タグと </html> が必要です）。"]
    parser = Scripts()
    parser.feed(source)
    if parser.current is not None:
        return ["閉じられていない <script> タグがあります。"]
    node = settings.get("node") or shutil.which("node")
    if parser.scripts and not node:
        return ["JavaScriptの検証に必要なNode.jsが見つかりません。"]
    errors = []
    for index, (kind, script) in enumerate(parser.scripts, 1):
        try:
            checked = subprocess.run([node, "--check", "--input-type=" + ("module" if kind == "module" else "commonjs")],
                input=script, text=True, capture_output=True, timeout=8)
            if checked.returncode:
                errors.append(f"script {index}: " + checked.stderr[:1800])
        except (OSError, subprocess.TimeoutExpired) as error:
            errors.append("JavaScriptの検証に失敗しました: " + str(error))
    if errors or not settings.get("playwright") or not settings.get("chrome"):
        return errors
    argv = [node, str(Path(__file__).with_name("verify_html.cjs")), str(path), settings["chrome"], settings["playwright"]]
    if screenshots:
        argv.append(str(Path(screenshots).resolve()))
    env = None
    if sandbox:
        workspace, state = map(Path, sandbox)
        env = os.environ.copy()
        for key, name in {"TMPDIR": "tmp", "XDG_CACHE_HOME": "cache", "XDG_CONFIG_HOME": "config", "XDG_STATE_HOME": "state"}.items():
            directory = state / name
            directory.mkdir(parents=True, exist_ok=True)
            env[key] = str(directory)
        argv = [sys.executable, str(Path(__file__).with_name("sandbox_runner.py")), str(workspace), str(state), "--", *argv]
    try:
        process = subprocess.Popen(argv, text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env)
        deadline = time.monotonic() + 35
        try:
            while True:
                try:
                    stdout, stderr = process.communicate(timeout=0.5)
                    break
                except subprocess.TimeoutExpired:
                    if heartbeat:
                        heartbeat()
                    if time.monotonic() >= deadline:
                        raise subprocess.TimeoutExpired(argv, 35)
        except BaseException:
            process.terminate()
            try:
                process.communicate(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.communicate()
            raise
        result = json.loads(stdout)
        return result.get("errors", []) if process.returncode == 0 else result.get("errors") or [stderr[:1800]]
    except (BrokenPipeError, ConnectionResetError):
        raise
    except (OSError, ValueError, subprocess.TimeoutExpired) as error:
        return ["ブラウザでのHTML検証に失敗しました: " + str(error)]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("file", type=Path)
    parser.add_argument("--settings", type=Path)
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    settings = json.loads(args.settings.read_text()) if args.settings else {}
    errors = verify_html(args.file, settings, args.screenshots)
    print(json.dumps({"file": str(args.file), "ok": not errors, "errors": errors}, ensure_ascii=False, indent=2))
    raise SystemExit(1 if errors else 0)


if __name__ == "__main__":
    main()
