#!/usr/bin/env python3
"""Verify the selected LiteRT-LM JVM/native dependencies and packaged libraries."""

import argparse
from collections import Counter
from fnmatch import fnmatchcase
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import zipfile


LITERT_MODULE = "com.google.ai.edge.litertlm:litertlm-android"
JAVA_PACKAGE = "com.google.ai.edge.litertlm"
JNI_LIBRARY = "liblitertlm_jni.so"
CORE_PAIR = {"libLiteRt.so", JNI_LIBRARY}
AAR_JNI_ONLY = {"libllm_inference_engine_jni.so", "libQnnTFLiteDelegate.so", "libqnn_delegate_jni.so"}
ABI_TRIPLES = {
    "arm64-v8a": "aarch64-linux-android", "armeabi-v7a": "arm-linux-androideabi",
    "x86": "i686-linux-android", "x86_64": "x86_64-linux-android",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def archive_inventory(archive, prefix):
    """Return all ABI/library entries, rejecting ambiguous ZIP duplicates."""
    pattern = re.compile(re.escape(prefix) + r"([^/]+/[^/]+\.so)$")
    entries = [match[1] for name in archive.namelist() if (match := pattern.fullmatch(name))]
    duplicates = [name for name, count in Counter(entries).items() if count > 1]
    if duplicates:
        raise ValueError(f"Duplicate native entries in {archive.filename}: {duplicates}")
    inventory = {}
    for name in entries:
        with archive.open(prefix + name) as stream:
            inventory[name] = hashlib.file_digest(stream, "sha256").hexdigest()
    return inventory


def native_methods(classes_jar):
    """Read the actual JVM native declarations, including their descriptors."""
    methods = {}
    for class_name in ("LiteRtLmJni", "NativeLibraryLoader"):
        listing = subprocess.check_output(
            ["javap", "-p", "-s", "-classpath", str(classes_jar), f"{JAVA_PACKAGE}.{class_name}"],
            text=True,
        )
        natives = re.findall(r"\bnative\s+\S+\s+(\w+)\([^\n]*\);\s*\n\s*descriptor: (\S+)", listing)
        if not natives or len({name for name, _ in natives}) != len(natives):
            raise ValueError(f"Missing or overloaded native declarations in {class_name}; review its JNI ABI")
        for name, descriptor in natives:
            symbol = "Java_" + JAVA_PACKAGE.replace(".", "_") + f"_{class_name}_{name.replace('_', '_1')}"
            methods[symbol] = descriptor
    return methods


def ndk_tools(ndk):
    for directory in (ndk / "toolchains/llvm/prebuilt").iterdir():
        if (directory / "bin/llvm-readelf").is_file() and (directory / "bin/llvm-strip").is_file():
            return directory
    raise ValueError(f"Missing LLVM tools in {ndk}")


def verify_jni_exports(library, methods, readelf):
    listing = subprocess.check_output([str(readelf), "--dyn-syms", "--wide", str(library)], text=True)
    exports = set()
    for line in listing.splitlines():
        fields = line.split()
        if len(fields) >= 8 and fields[3] in {"FUNC", "IFUNC"} and fields[4] in {"GLOBAL", "WEAK"} and fields[6] != "UND":
            if fields[5] in {"DEFAULT", "PROTECTED"}:
                exports.add(fields[7].split("@", 1)[0])
    missing = sorted(methods.keys() - exports)
    public_jni = {symbol for symbol in exports if symbol.startswith("Java_" + JAVA_PACKAGE.replace(".", "_") + "_")}
    extra = sorted(public_jni - methods.keys())
    if missing or extra:
        raise ValueError(f"{library} is incompatible with the selected classes.jar; "
                         f"missing JNI exports: {missing}, unexpected JNI exports: {extra}")


def add_inventory(target, source, origin):
    duplicates = target.keys() & source.keys()
    if duplicates:
        raise ValueError(f"Ambiguous native library providers in {origin}: {sorted(duplicates)}")
    target.update(source)


def inspect_dependencies(variant, aars, ndk, report):
    libraries = {}
    modules = {}
    methods = None
    with tempfile.TemporaryDirectory(prefix="lami-litertlm-") as temporary:
        directory = Path(temporary)
        for coordinate, path in aars:
            with zipfile.ZipFile(path) as archive:
                native = archive_inventory(archive, "jni/")
                if not native:
                    raise ValueError(f"No native libraries in resolved {coordinate}")
                add_inventory(libraries, native, coordinate)
                modules[coordinate] = {"aar_sha256": digest(path), "native_libraries": native}
                if coordinate.rsplit(":", 1)[0] != LITERT_MODULE:
                    continue
                jar = directory / "classes.jar"
                jar.write_bytes(archive.read("classes.jar"))
                with zipfile.ZipFile(jar) as classes:
                    for name in ("Engine", "EngineConfig", "Backend$CPU", "Backend$GPU", "Conversation"):
                        if f"{JAVA_PACKAGE.replace('.', '/')}/{name}.class" not in classes.namelist():
                            raise ValueError(f"Missing JVM API {name} in {coordinate}")
                methods = native_methods(jar)
                modules[coordinate]["classes_sha256"] = digest(jar)
                jni_entries = [name for name in native if name.endswith("/" + JNI_LIBRARY)]
                if not jni_entries:
                    raise ValueError(f"Missing {JNI_LIBRARY} in {coordinate}")
                for name in jni_entries:
                    library = directory / JNI_LIBRARY
                    library.write_bytes(archive.read("jni/" + name))
                    verify_jni_exports(library, methods, ndk_tools(ndk) / "bin/llvm-readelf")
    if methods is None:
        raise ValueError("No resolved LiteRT-LM AAR")
    report.parent.mkdir(parents=True, exist_ok=True)
    report.write_text(json.dumps({"variant": variant, "modules": modules, "native_libraries": libraries,
                                  "jni_methods": methods}, indent=2) + "\n")
    print(f"{variant}: verified {len(modules)} resolved AARs, {len(libraries)} native entries, {len(methods)} JNI methods")


def managed_library(name):
    return (name.startswith(("libLiteRt", "libQnn", "libqnn_")) and name != "libqnn_direct_probe_debug.so"
            or name in {JNI_LIBRARY, "libGemmaModelConstraintProvider.so", "liblami_qairt244_npu_jni.so",
                        "libllm_inference_engine_jni.so"})


def directory_inventory(directory):
    return {path.relative_to(directory).as_posix(): path for path in directory.glob("*/*.so")}


def overlay_inventory(expected, directory, identical):
    """Only explicit variant sources may replace an AAR library."""
    overlay = {name: path for name, path in directory_inventory(directory).items() if managed_library(path.name)}
    for abi in ABI_TRIPLES:
        present = {name for name in CORE_PAIR if f"{abi}/{name}" in overlay}
        if present and present != CORE_PAIR:
            raise ValueError(f"Incomplete LiteRT-LM native pair in {directory}/{abi}: {sorted(present)}")
    for name, path in overlay.items():
        sha = digest(path)
        if path.name in AAR_JNI_ONLY and expected.get(name) != sha:
            raise ValueError(f"Staged {path.name} does not match the resolved AAR's JVM classes: {path}")
        if identical and (Path(name).name not in CORE_PAIR or expected.get(name) != sha):
            raise ValueError(f"Staged minimal GPU runtime must match the resolved AAR: {path}")
        if path.name.startswith("libQnn") and name in expected and expected[name] != sha:
            raise ValueError(f"Mixed QNN runtime providers for {path}; select the variant's staged runtime explicitly")
        expected[name] = sha


def verify_inventory(expected, actual, label):
    missing = expected.keys() - actual.keys()
    extra = actual.keys() - expected.keys()
    if missing or extra:
        raise ValueError(f"Unexpected native inventory in {label}: missing={sorted(missing)}, extra={sorted(extra)}")


def verify_link_dependencies(name, library, available, tools, min_sdk):
    abi, _ = name.split("/", 1)
    sysroot = tools / "sysroot/usr/lib" / ABI_TRIPLES[abi] / str(min_sdk)
    system = {path.name for path in sysroot.glob("*.so")}
    if not system:
        raise ValueError(f"Missing NDK system library directory: {sysroot}")
    listing = subprocess.check_output([str(tools / "bin/llvm-readelf"), "--dynamic", str(library)], text=True)
    needed = set(re.findall(r"Shared library: \[(.*?)\]", listing))
    missing = needed - system - available
    if missing:
        raise ValueError(f"Unresolved Android libraries for {name}: {sorted(missing)}")


def verify_merged(report, merged, ndk, overlay_dirs, overlay_aars, excludes, identical, min_sdk):
    expected = dict(report["native_libraries"])
    for path in overlay_aars:
        with zipfile.ZipFile(path) as archive:
            add_inventory(expected, archive_inventory(archive, "jni/"), path)
    for directory in overlay_dirs:
        overlay_inventory(expected, directory, identical)
    excluded_core = [name for name in expected if Path(name).name in CORE_PAIR | {"libllm_inference_engine_jni.so"}
                     and any(fnmatchcase(name, pattern) for pattern in excludes)]
    if excluded_core:
        raise ValueError(f"Packaging excludes required inference libraries: {excluded_core}")
    expected = {name: sha for name, sha in expected.items() if not any(fnmatchcase(name, p) for p in excludes)}
    all_libraries = directory_inventory(merged / "lib")
    actual = {name: path for name, path in all_libraries.items() if name in expected or managed_library(path.name)}
    verify_inventory(expected, actual, merged)
    tools = ndk_tools(ndk)
    for name, path in actual.items():
        if digest(path) != expected[name]:
            raise ValueError(f"Wrong native provider for {name} in {merged}")
        if path.name == JNI_LIBRARY:
            verify_jni_exports(path, report["jni_methods"], tools / "bin/llvm-readelf")
        # These Android ELFs are dynamically loaded by LiteRT. The Qualcomm DSP
        # skels are for a different OS and are covered by the QAIRT SDK verifier.
        if path.name.startswith("libLiteRt") or path.name in CORE_PAIR | {"libGemmaModelConstraintProvider.so", "libllm_inference_engine_jni.so"}:
            abi = name.split("/", 1)[0]
            available = {Path(key).name for key in all_libraries if key.startswith(abi + "/")}
            verify_link_dependencies(name, path, available, tools, min_sdk)
    print(f"{report['variant']}: verified {len(actual)} merged native entries")
    return expected, actual


def verify_package(artifact, expected, merged, ndk, keep_symbols):
    with zipfile.ZipFile(artifact) as archive, tempfile.TemporaryDirectory(prefix="lami-native-strip-") as temporary:
        inventory = archive_inventory(archive, "base/lib/" if artifact.suffix == ".aab" else "lib/")
        actual = {name: sha for name, sha in inventory.items() if name in expected or managed_library(Path(name).name)}
        verify_inventory(expected, actual, artifact)
        stripped = Path(temporary) / "stripped.so"
        for name, sha in actual.items():
            if sha == expected[name]:
                continue
            if any(fnmatchcase(name, pattern) for pattern in keep_symbols):
                raise ValueError(f"Packaged {name} differs from its required unstripped provider in {artifact}")
            # AGP strips unneeded symbols using the selected NDK before packaging.
            subprocess.run([str(ndk_tools(ndk) / "bin/llvm-strip"), "--strip-unneeded", "-o", str(stripped),
                            str(merged[name])], check=True, capture_output=True)
            if sha != digest(stripped):
                raise ValueError(f"Packaged {name} differs from the resolved native provider in {artifact}")
    print(f"{artifact.name}: verified {len(actual)} packaged native entries")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    subparsers = parser.add_subparsers(dest="operation", required=True)
    dependencies = subparsers.add_parser("dependencies")
    dependencies.add_argument("--variant", required=True)
    dependencies.add_argument("--aar", action="append", required=True)
    dependencies.add_argument("--ndk", type=Path, required=True)
    dependencies.add_argument("--report", type=Path, required=True)
    verify = subparsers.add_parser("verify")
    verify.add_argument("--report", type=Path, required=True)
    verify.add_argument("--merged", type=Path, required=True)
    verify.add_argument("--ndk", type=Path, required=True)
    verify.add_argument("--min-sdk", type=int, required=True)
    verify.add_argument("--overlay-dir", type=Path, action="append", default=[])
    verify.add_argument("--overlay-aar", type=Path, action="append", default=[])
    verify.add_argument("--exclude", action="append", default=[])
    verify.add_argument("--keep-symbols", action="append", default=[])
    verify.add_argument("--identical-overlay", action="store_true")
    verify.add_argument("--artifact", type=Path)
    args = parser.parse_args()
    try:
        if args.operation == "dependencies":
            aars = [(coordinate, Path(path)) for coordinate, path in (value.split("=", 1) for value in args.aar)]
            inspect_dependencies(args.variant, aars, args.ndk, args.report)
        else:
            report = json.loads(args.report.read_text())
            expected, merged = verify_merged(report, args.merged, args.ndk, args.overlay_dir, args.overlay_aar,
                                             args.exclude, args.identical_overlay, args.min_sdk)
            if args.artifact:
                verify_package(args.artifact, expected, merged, args.ndk, args.keep_symbols)
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, subprocess.SubprocessError) as error:
        parser.exit(1, f"LiteRT-LM verification failed: {error}\n")


if __name__ == "__main__":
    main()
