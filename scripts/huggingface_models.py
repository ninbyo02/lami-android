#!/usr/bin/env python3
"""Prepare, verify and transfer the explicitly listed LAMI model release files.

Preparation/verification use only the Python standard library and never access a
phone or the network. Uploads create private repositories and require local HF
authentication. Large-file downloads use the Hub cache for resuming transfers.
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shutil
import sys
import tempfile


ROOT = Path(__file__).resolve().parents[1]
DISTRIBUTION = ROOT / "distribution/huggingface"
CATALOG = json.loads((DISTRIBUTION / "catalog.json").read_text())
COMMIT = re.compile(r"[0-9a-f]{40}")
DIGEST = re.compile(r"[0-9a-f]{64}")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def safe_name(name):
    require(isinstance(name, str), "File name must be a string")
    path = PurePosixPath(name)
    require(name and path.parts and not path.is_absolute() and path.as_posix() == name and
            not any(part in (".", "..", ".git", ".cache") for part in path.parts) and
            not any(char in name for char in "\\\r\n\x00"), f"Unsafe file name: {name!r}")
    return name


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def file_entry(path, name):
    return {"name": safe_name(name), "bytes": path.stat().st_size, "sha256": digest(path)}


def check_file(path, entry):
    require(type(entry.get("bytes")) is int and entry["bytes"] > 0 and
            isinstance(entry.get("sha256"), str) and DIGEST.fullmatch(entry["sha256"]),
            f"Invalid file metadata: {entry.get('name')}")
    require(path.is_file() and path.stat().st_size == entry["bytes"],
            f"Missing/truncated file: {entry['name']}")
    require(digest(path) == entry["sha256"], f"SHA-256 mismatch: {entry['name']}")


def write_json(path, document):
    path.write_text(json.dumps(document, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def recipe_for(component):
    return CATALOG["components"][component]


def public_names(recipe):
    return ({row["name"] for row in recipe["files"]} |
            {"README.md", "NOTICE", "LICENSE", ".gitattributes", "runtime-requirements.json"} |
            {f"licenses/{name}" for name in recipe["licenses"][1:]} |
            ({"manifest.json"} if "bundle_sha256" in recipe else set()))


def verify(directory, component):
    recipe = recipe_for(component)
    require(directory.is_dir() and not directory.is_symlink(), "Expected a regular release directory")
    actual = set()
    for path in directory.rglob("*"):
        require(not path.is_symlink(), f"Release symlink is not allowed: {path.name}")
        if path.is_file():
            actual.add(safe_name(path.relative_to(directory).as_posix()))
    names = public_names(recipe)
    require(actual == names | {"release-manifest.json", "SHA256SUMS"},
            f"Release file set differs: {sorted(actual ^ (names | {'release-manifest.json', 'SHA256SUMS'}))}")
    manifest = json.loads((directory / "release-manifest.json").read_text())
    require(manifest["schema_version"] == 1 and manifest["component"] == component and
            manifest["repo_id"] == recipe["repo_id"], "Release identity mismatch")
    rows = manifest["files"]
    require(len(rows) == len(names) and {row["name"] for row in rows} == names,
            "Release manifest file set differs")
    for row in rows:
        check_file(directory / safe_name(row["name"]), row)
    for row in recipe["files"]:
        check_file(directory / row["name"], row)
    sums = "".join(f"{digest(directory / name)}  {name}\n"
                   for name in sorted(names | {"release-manifest.json"}))
    require((directory / "SHA256SUMS").read_text() == sums, "SHA256SUMS mismatch")
    if "bundle_sha256" in recipe:
        from provision_tts_comparison_models import validate_supertonic
        validate_supertonic(directory)
    return manifest


def new_directory(output, build):
    output = output.absolute()
    require(not output.exists() and not output.is_symlink(), f"Output already exists: {output}")
    output.parent.mkdir(parents=True, exist_ok=True)
    scratch = Path(tempfile.mkdtemp(prefix=f".{output.name}-", dir=output.parent))
    try:
        result = build(scratch)
        require(not output.exists() and not output.is_symlink(), "Output appeared during preparation")
        scratch.rename(output)
        return result
    finally:
        if scratch.exists():
            shutil.rmtree(scratch)


def prepare(component, sources, output):
    recipe = recipe_for(component)

    def build(directory):
        for row in recipe["files"]:
            require(row["source"] in sources, f"Missing --source {row['source']}=DIRECTORY")
            source = (sources[row["source"]] / safe_name(row["source_path"])).resolve(strict=True)
            target = directory / safe_name(row["name"])
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(source, target)
            check_file(target, row)
        for index, name in enumerate(recipe["licenses"]):
            target = directory / ("LICENSE" if index == 0 else f"licenses/{name}")
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(DISTRIBUTION / "licenses" / name, target)
        shutil.copyfile(DISTRIBUTION / "cards" / recipe["card"], directory / "README.md")
        shutil.copyfile(DISTRIBUTION / "cards" / f"{component}.NOTICE", directory / "NOTICE")
        (directory / ".gitattributes").write_text(
            "*.onnx filter=lfs diff=lfs merge=lfs -text\n*.bin filter=lfs diff=lfs merge=lfs -text\n")
        write_json(directory / "runtime-requirements.json", recipe["runtime"])
        if "bundle_sha256" in recipe:
            rows = [{key: row[key] for key in ("name", "bytes", "sha256")} for row in recipe["files"]]
            write_json(directory / "manifest.json", {
                "files": sorted(rows, key=lambda row: row["name"]),
                "bundle_sha256": recipe["bundle_sha256"], "total_bytes": sum(row["bytes"] for row in rows),
                "profile": "light5", "recommended_runtime_options": {"steps": 5, "sid": 0},
                "provenance": recipe["provenance"],
            })
        names = public_names(recipe)
        write_json(directory / "release-manifest.json", {
            "schema_version": 1, "component": component, "repo_id": recipe["repo_id"],
            "status": recipe["status"], "provenance": recipe["provenance"],
            "files": [file_entry(directory / name, name) for name in sorted(names)],
        })
        (directory / "SHA256SUMS").write_text("".join(
            f"{digest(directory / name)}  {name}\n" for name in sorted(names | {"release-manifest.json"})))
        return verify(directory, component)

    return new_directory(output, build)


def hub():
    try:
        import huggingface_hub
        import huggingface_hub.errors
        return huggingface_hub
    except ImportError:
        raise ValueError("Install the transfer dependency from distribution/huggingface/requirements.txt") from None


def upload(component, directory):
    manifest = verify(directory, component)
    library = hub()
    api = library.HfApi()
    require(api.whoami()["name"].lower() == CATALOG["namespace"].lower(),
            f"Log in as {CATALOG['namespace']} using hf auth login")
    repo_id = manifest["repo_id"]
    try:
        info = api.repo_info(repo_id=repo_id, repo_type="model")
    except library.errors.RepositoryNotFoundError:
        info = None
    require(info is None or info.private, "This command only uploads to private repositories")
    api.create_repo(repo_id=repo_id, repo_type="model", private=True, exist_ok=True)
    result = api.upload_folder(
        repo_id=repo_id, repo_type="model", folder_path=str(directory),
        allow_patterns=sorted(public_names(recipe_for(component)) | {"release-manifest.json", "SHA256SUMS"}),
        commit_message=f"Add verified LAMI {component} candidate",
    )
    return {"repo_id": repo_id, "revision": result.oid, "url": result.commit_url,
            "release_manifest_sha256": digest(directory / "release-manifest.json")}


def download(component, revision, output):
    require(COMMIT.fullmatch(revision), "Use the complete 40-character Hub commit SHA")
    repo_id = recipe_for(component)["repo_id"]
    library = hub()

    def build(directory):
        names = public_names(recipe_for(component)) | {"release-manifest.json", "SHA256SUMS"}
        # A fixed allowlist is used even before reading the remote manifest.
        for name in sorted(names):
            cached = library.hf_hub_download(repo_id, name, revision=revision)
            target = directory / name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(cached, target)
        return verify(directory, component)

    return new_directory(output, build)


def fetch_upstream(component, output, text_only):
    recipe = CATALOG["upstream_models"][component]
    library = hub()

    def build(directory):
        rows = [row for row in recipe["files"] if not (text_only and row["name"].startswith("mmproj"))]
        for row in rows:
            cached = Path(library.hf_hub_download(recipe["repo_id"], row["name"], revision=recipe["revision"]))
            check_file(cached, row)
            target = directory / safe_name(row["name"])
            shutil.copyfile(cached, target)
            check_file(target, row)
        write_json(directory / "upstream-manifest.json", {
            "repo_id": recipe["repo_id"], "revision": recipe["revision"], "files": rows,
            "runtime_status": recipe["status"],
        })
        return {"repo_id": recipe["repo_id"], "revision": recipe["revision"], "files": len(rows)}

    return new_directory(output, build)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    for command in ("prepare", "verify", "upload", "download"):
        sub = commands.add_parser(command)
        sub.add_argument("component", choices=CATALOG["components"])
        if command in ("verify", "upload"):
            sub.add_argument("directory", type=Path)
        else:
            sub.add_argument("--output", type=Path, required=True)
        if command == "prepare":
            sub.add_argument("--source", action="append", default=[], metavar="NAME=DIRECTORY")
        if command == "download":
            sub.add_argument("--revision", required=True)
    sub = commands.add_parser("fetch-upstream")
    sub.add_argument("component", choices=[key for key, value in CATALOG["upstream_models"].items() if "files" in value])
    sub.add_argument("--output", type=Path, required=True)
    sub.add_argument("--text-only", action="store_true", help="Download the GGUF without mmproj")
    args = parser.parse_args()
    if args.command == "prepare":
        sources = {}
        for item in args.source:
            name, separator, directory = item.partition("=")
            require(separator and name and directory and name not in sources, "Use unique --source NAME=DIRECTORY")
            sources[name] = Path(directory)
        result = prepare(args.component, sources, args.output)
    elif args.command == "verify":
        result = verify(args.directory, args.component)
    elif args.command == "upload":
        result = upload(args.component, args.directory)
    elif args.command == "download":
        result = download(args.component, args.revision, args.output)
    else:
        result = fetch_upstream(args.component, args.output, args.text_only)
    print(json.dumps({key: result[key] for key in ("repo_id", "revision", "url", "component", "status", "release_manifest_sha256") if key in result},
                     ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except (ValueError, KeyError, OSError) as error:
        print(f"Error: {error}", file=sys.stderr)
        raise SystemExit(1)
