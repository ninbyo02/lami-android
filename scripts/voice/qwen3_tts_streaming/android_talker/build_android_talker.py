#!/usr/bin/env python3
"""Build the ARM64 Talker JNI shim using existing pinned ET1.4 static archives.

No checkout, dependency download, CMake regeneration, or device operation occurs.
The template records the already built Android CP runtime's compiler and link
inputs; CP/GGML definitions and libraries are removed from this Talker-only build.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import subprocess

ROOT = Path(__file__).resolve().parent
DEFAULT_TEMPLATE = Path("/mnt/cache/lami-cp-dot-20261116/android-q4_cached-delegate1/arm64-v8a/build-commands.json")
JNI_PREFIX = "Java_io_github_ninbyo02_lami_tts_LamiQwenAdaptiveTalker_"
JNI_METHODS = {"openNative", "capacityNative", "stepNative", "resetNative", "savePrefixNative",
               "restorePrefixNative", "growFromNative", "closeNative"}

def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--commands-template", type=Path, default=DEFAULT_TEMPLATE)
    parser.add_argument("--source", type=Path, default=ROOT / "lami_qwen_adaptive_talker.cpp")
    parser.add_argument("--core-source", type=Path, default=ROOT.parent / "native_talker/talker_capi.cpp")
    parser.add_argument("--exports", type=Path, default=ROOT / "talker_jni.exports")
    parser.add_argument("--output", type=Path, required=True, help="Build artifact root; library goes in arm64-v8a/")
    parser.add_argument("--dry-run", action="store_true", help="Validate dependencies and emit commands; do not compile")
    args = parser.parse_args()
    source, core, exports = args.source.resolve(), args.core_source.resolve(), args.exports.resolve()
    for path in (args.commands_template, source, core, exports):
        if not path.is_file():
            raise FileNotFoundError(path)
    if core.name != "talker_capi.cpp":
        raise ValueError("The shared core include must be named talker_capi.cpp")
    original = json.loads(args.commands_template.read_text())
    cwd = Path(original["cwd"])
    if not cwd.is_dir():
        raise FileNotFoundError(cwd)
    out = args.output.resolve() / "arm64-v8a"
    out.mkdir(parents=True, exist_ok=True)
    obj = out / "talker_jni.o"
    library = out / "liblami_qwen_talker.so"
    compile_args = [x for x in original["compile"]
                    if not x.startswith(("-DLAMI_QWEN", "-Dlami_qwen_bf16_EXPORTS")) and "ggml" not in x]
    for flag, value in (("-o", obj), ("-MF", out / "talker_jni.o.d"), ("-MT", obj), ("-c", source)):
        compile_args[compile_args.index(flag) + 1] = str(value)
    compile_args[1:1] = ["-I" + str(core.parent), "-ffp-contract=off"]
    link_args = [x for x in original["link"] if "ggml" not in x
                 and x not in ("-Wl,--start-group", "-Wl,--end-group")]
    objects = [x for x in link_args if x.endswith("/runner.cpp.o")]
    if len(objects) != 1:
        raise ValueError("Expected exactly one original CP translation unit")
    link_args[link_args.index(objects[0])] = str(obj)
    link_args[link_args.index("-o") + 1] = str(library)
    link_args = ["-Wl,-soname,liblami_qwen_talker.so" if x.startswith("-Wl,-soname,") else x
                 for x in link_args if not x.startswith("-Wl,--version-script=")]
    link_args.append("-Wl,--version-script=" + str(exports))
    if not any("aarch64" in x and x.startswith("--target=") for x in compile_args):
        raise ValueError("Template must target Android ARM64")
    if not any(x == "-Wl,-z,max-page-size=16384" for x in link_args):
        raise ValueError("Template must preserve Android 16 KiB page alignment")
    for value in link_args:
        if value.endswith(".a"):
            dependency = Path(value)
            if not dependency.is_absolute():
                dependency = cwd / dependency
            if not dependency.is_file():
                raise FileNotFoundError(dependency)
    compiler = Path(compile_args[0])
    if not compiler.is_file():
        raise FileNotFoundError(compiler)
    commands = dict(cwd=str(cwd), compile=compile_args, link=link_args)
    (out / "build-commands.json").write_text(json.dumps(commands, indent=2) + "\n")
    provenance = dict(source=str(source), source_sha256=digest(source), core_source=str(core),
                      core_source_sha256=digest(core), exports_sha256=digest(exports),
                      template=str(args.commands_template), template_sha256=digest(args.commands_template),
                      executorch_commit="3dd7ccd1d863fad22639dd2d918ae34a41ce45f0",
                      target="Android ARM64", dry_run=args.dry_run)
    if not args.dry_run:
        with (out / "build.log").open("w") as log:
            subprocess.run(compile_args, cwd=cwd, stdout=log, stderr=subprocess.STDOUT, check=True)
            subprocess.run(link_args, cwd=cwd, stdout=log, stderr=subprocess.STDOUT, check=True)
        tools = compiler.parent
        provenance["unstripped_library_bytes"] = library.stat().st_size
        provenance["unstripped_library_sha256"] = digest(library)
        subprocess.run([str(tools / "llvm-strip"), "--strip-unneeded", str(library)], check=True)
        header = subprocess.check_output([str(tools / "llvm-readelf"), "-h", str(library)], text=True)
        symbols = subprocess.check_output([str(tools / "llvm-nm"), "-D", "--defined-only", str(library)], text=True)
        dynamic = subprocess.check_output([str(tools / "llvm-readelf"), "-d", str(library)], text=True)
        segments = subprocess.check_output([str(tools / "llvm-readelf"), "-l", str(library)], text=True)
        exported = {line.split()[-1] for line in symbols.splitlines() if line.split()}
        expected = {JNI_PREFIX + method for method in JNI_METHODS}
        if "AArch64" not in header or exported != expected:
            raise RuntimeError("Unexpected library architecture or JNI exports: " + repr(exported))
        needed = set(re.findall(r"Shared library: \[([^]]+)\]", dynamic))
        if not needed <= {"libc.so", "libdl.so", "libm.so", "liblog.so"}:
            raise RuntimeError("Unexpected non-system runtime dependency: " + repr(needed))
        loads = [line.split() for line in segments.splitlines() if line.lstrip().startswith("LOAD ")]
        if not loads or any(int(line[-1], 16) < 0x4000 for line in loads):
            raise RuntimeError("Library lacks 16 KiB LOAD alignment")
        provenance.update(library=str(library), library_bytes=library.stat().st_size,
                          library_sha256=digest(library), exported_symbols=sorted(exported),
                          needed=sorted(needed), elf_arm64=True, page_alignment=16384)
        (out / "elf-checks.txt").write_text(header + "\n" + symbols + "\n" + dynamic + "\n" + segments)
    (out / "build-provenance.json").write_text(json.dumps(provenance, indent=2) + "\n")
    print(json.dumps(provenance), flush=True)

if __name__ == "__main__":
    main()
