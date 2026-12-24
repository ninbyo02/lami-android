#!/usr/bin/env python3
"""Verify APK process allowlists and assistant entry boundaries."""
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
COMPONENTS = {"activity", "service", "receiver", "provider"}


def verify_manifest(root, code_mode=None):
    package = root.get("package")
    app = root.find("application")
    if not package or app is None:
        raise ValueError("Expected a merged manifest with package and application")

    def resolve(value, default):
        if not value:
            return default
        return package + value if value.startswith(":") else value

    blocks = app.findall("processes")
    if len(blocks) > 1:
        raise ValueError("Process declarations must share one application/processes block")
    declared = {
        resolve(node.get(ANDROID + "process"), package)
        for block in blocks for node in block.findall("process")
    }
    app_process = resolve(app.get(ANDROID + "process"), package)
    components = [("application", package, app_process)] + [
        (node.tag, node.get(ANDROID + "name"),
         resolve(node.get(ANDROID + "process"), app_process))
        for node in app if node.tag in COMPONENTS
    ]
    # Android checks disabled components too. With no explicit process map it
    # permits component-defined processes without an allowlist.
    missing = [
        {"type": tag, "name": name, "process": process}
        for tag, name, process in components if declared and process not in declared
    ]
    assistant_violations = []
    namespace = "io.github.ninbyo02.lami"
    if package == namespace or package.startswith(namespace + "."):
        for component_type, names, attribute, expected in (
            ("service", ("BluetoothAssistStandbyService", "JabraUsbButtonService"),
             "exported", "false"),
            ("activity", ("AssistantEntryActivity",), "permission", "android.permission.STATUS_BAR_SERVICE"),
        ):
            for name in names:
                qualified = namespace + ".assistant." + name
                matches = [node for node in app.findall(component_type)
                           if node.get(ANDROID + "name") in (qualified, ".assistant." + name)]
                if len(matches) != 1 or matches[0].get(ANDROID + attribute) != expected:
                    assistant_violations.append({"component": qualified, "required": attribute,
                                                 "expected": expected})
    code_mode_violations = []
    sandbox_name = namespace + ".task.CodeModeSandboxService"
    sandbox = [node for node in app.findall("service")
               if node.get(ANDROID + "name") in (sandbox_name, ".task.CodeModeSandboxService")]
    if code_mode == "debug" and len(sandbox) != 1:
        code_mode_violations.append("Debug APK must declare exactly one Code Mode sandbox")
    if code_mode == "release" and sandbox:
        code_mode_violations.append("Release APK must not declare the Code Mode sandbox")
    if sandbox:
        if len(sandbox) != 1 or any(sandbox[0].get(ANDROID + key) != expected
                for key, expected in (("exported", "false"), ("isolatedProcess", "true"))):
            code_mode_violations.append("Sandbox must be private and isolated")
        sandbox_process = package + ":code_mode_sandbox"
        if resolve(sandbox[0].get(ANDROID + "process"), app_process) != sandbox_process:
            code_mode_violations.append("Sandbox process must be dedicated")
        if any(process == sandbox_process and name not in (sandbox_name, ".task.CodeModeSandboxService")
               for _, name, process in components):
            code_mode_violations.append("Sandbox process is shared with another component")
        definitions = [node for block in blocks for node in block.findall("process")
                       if resolve(node.get(ANDROID + "process"), package) == sandbox_process]
        if len(definitions) != 1 or not any(
            node.get(ANDROID + "name") == "android.permission.INTERNET"
            for node in definitions[0].findall("deny-permission")
        ):
            code_mode_violations.append("Sandbox process must explicitly deny Internet")
    return {"passed": not missing and not assistant_violations and not code_mode_violations, "enforced": bool(declared),
            "declared_processes": sorted(declared), "undefined_components": missing,
            "assistant_violations": assistant_violations,
            "code_mode_violations": code_mode_violations}


def load_manifest(path, analyzer=None):
    if path.suffix.lower() != ".apk":
        return ET.parse(path).getroot()
    analyzer = analyzer or os.environ.get("APK_ANALYZER") or shutil.which("apkanalyzer")
    if not analyzer:
        for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
            sdk = os.environ.get(key)
            if sdk:
                candidate = Path(sdk) / "cmdline-tools/latest/bin/apkanalyzer"
                if candidate.is_file():
                    analyzer = str(candidate)
                    break
    if not analyzer:
        raise ValueError("apkanalyzer is required to inspect an APK")
    return ET.fromstring(subprocess.check_output(
        [analyzer, "manifest", "print", str(path)], text=True))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest_or_apk", type=Path)
    parser.add_argument("--apkanalyzer")
    parser.add_argument("--code-mode", choices=("debug", "release"))
    args = parser.parse_args()
    try:
        result = verify_manifest(load_manifest(args.manifest_or_apk, args.apkanalyzer), args.code_mode)
    except (OSError, ValueError, ET.ParseError, subprocess.CalledProcessError) as error:
        result = {"passed": False, "error": str(error)}
    print(json.dumps(result, indent=2))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
