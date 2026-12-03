#!/usr/bin/env python3
"""Build a standalone Android probe from explicitly supplied ET1.4 ARM archives."""
import argparse
import hashlib
import json
import subprocess
from pathlib import Path

p = argparse.ArgumentParser()
p.add_argument("--variant", choices=["mlp", "gru"], required=True)
for name in ["ndk", "executorch-source", "native-build", "output-dir"]:
    p.add_argument("--" + name, type=Path, required=True)
p.add_argument("--host-tag", default="linux-x86_64")
p.add_argument("--android-api", type=int, default=28)
a = p.parse_args()
root = Path(__file__).resolve().parent
ndk = a.ndk.resolve(strict=True)
source_tree = a.executorch_source.resolve(strict=True)
native_build = a.native_build.resolve(strict=True)
if not 28 <= a.android_api <= 40:
    p.error("Expected Android API 28 or later (validated with 28)")
if not a.host_tag or any(c not in "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-" for c in a.host_tag):
    p.error("Invalid NDK host tag")
source_name = "student_benchmark.cpp" if a.variant == "mlp" else "student_gru_benchmark.cpp"
source = root / a.variant / source_name
recipe_path = root / "native-recipe.json"
recipe = json.loads(recipe_path.read_text())
out = a.output_dir.resolve()
out.mkdir(parents=True, exist_ok=False)
binary = out / ("student-benchmark-arm64" if a.variant == "mlp" else "student-gru-benchmark-arm64")
values = {
    "NDK": ndk, "ET_SOURCE": source_tree, "NATIVE_BUILD": native_build,
    "HOST_TAG": a.host_tag, "API": a.android_api, "SOURCE": source,
    "OBJECT": out / "benchmark.o", "DEPENDENCY": out / "benchmark.o.d", "BINARY": binary,
}
def expand(value):
    for key, replacement in values.items():
        value = value.replace("@" + key + "@", str(replacement))
    if "@" in value:
        raise ValueError("Unresolved recipe placeholder: " + value)
    return value
commands = {name: [expand(x) for x in recipe[name]] for name in ["compile", "link"]}
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()
with (out / "build.log").open("w") as log:
    for name in ["compile", "link"]:
        subprocess.run(commands[name], cwd=native_build, stdout=log, stderr=subprocess.STDOUT, check=True)
unstripped_sha = sha(binary)
tool_dir = Path(commands["compile"][0]).parent
subprocess.run([str(tool_dir / "llvm-strip"), "--strip-unneeded", str(binary)], check=True)
elf = subprocess.check_output([str(tool_dir / "llvm-readelf"), "-l", "-d", str(binary)], text=True)
(out / "elf.txt").write_text(elf)
archives = []
for token in commands["link"]:
    if token.endswith(".a"):
        path = Path(token)
        path = path if path.is_absolute() else native_build / path
        if str(path) not in {x["path"] for x in archives}:
            archives.append({"path": str(path), "bytes": path.stat().st_size, "sha256": sha(path)})
receipt = {
    "scope": "Standalone ET1.4 Android CLI build; no model, SDK, runtime binary, app build, or device activity",
    "variant": a.variant, "source": str(source), "source_sha256": sha(source),
    "binary": str(binary), "binary_bytes": binary.stat().st_size, "binary_sha256": sha(binary),
    "unstripped_sha256": unstripped_sha, "commands": commands, "cwd": str(native_build),
    "recipe_sha256": sha(recipe_path), "original_recipe_sha256": recipe["original_recipe_sha256"],
    "expected_executorch_revision": recipe["executorch_revision"],
    "ndk": str(ndk), "executorch_source": str(source_tree), "native_build": str(native_build),
    "archives": archives, "validation_note": "Expected source revision is provenance, not automatic proof of the supplied checkout; source/header/archive compatibility is the caller's responsibility.",
}
(out / "build-receipt.json").write_text(json.dumps(receipt, indent=2) + "\n")
print(json.dumps({key: receipt[key] for key in ["binary", "binary_bytes", "binary_sha256", "source_sha256"]}))
