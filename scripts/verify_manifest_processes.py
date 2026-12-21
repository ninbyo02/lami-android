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


def verify_manifest(root):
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
    return {"passed": not missing and not assistant_violations, "enforced": bool(declared),
            "declared_processes": sorted(declared), "undefined_components": missing,
            "assistant_violations": assistant_violations}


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
    args = parser.parse_args()
    try:
        result = verify_manifest(load_manifest(args.manifest_or_apk, args.apkanalyzer))
    except (OSError, ValueError, ET.ParseError, subprocess.CalledProcessError) as error:
        result = {"passed": False, "error": str(error)}
    print(json.dumps(result, indent=2))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
