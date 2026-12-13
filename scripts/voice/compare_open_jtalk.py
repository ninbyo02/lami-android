#!/usr/bin/env python3
"""Compare original text and LAMI synthesis input using the Open JTalk frontend."""

import argparse
import csv
import importlib.metadata
import json
import sys
from contextlib import redirect_stdout
from pathlib import Path


def cases(path):
    if path.suffix == ".json":
        sweep = json.loads(path.read_text(encoding="utf-8"))
        for row in sweep["cases"]:
            if not row.get("native_inputs"):
                raise ValueError(f"{row['id']} has no Supertonic native_inputs in the sweep")
            yield row["id"], row["source"], row["native_inputs"]
        return
    with path.open(encoding="utf-8-sig", newline="") as stream:
        reader = csv.DictReader(stream, delimiter="\t")
        if not {"id", "source", "lami_native"}.issubset(reader.fieldnames or []):
            raise ValueError("TSV must include id, source and lami_native columns")
        for row in reader:
            yield row["id"], row["source"], [row["lami_native"]]


def inspect(engine, text, options):
    features = engine.run_frontend(text, **options)
    return {
        "text": text,
        "kana": engine.g2p(text, kana=True, **options),
        "tokens": [{
            "surface": word["string"], "reading": word["read"], "pronunciation": word["pron"],
            "accent_type": word["acc"], "mora_count": word["mora_size"], "chain_flag": word["chain_flag"],
        } for word in features],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path, help="TTS sweep report.json or a TSV with id, source and lami_native")
    parser.add_argument("--vanilla", action="store_true", help="use the original Open JTalk frontend rules")
    args = parser.parse_args()
    try:
        with redirect_stdout(sys.stderr):
            import pyopenjtalk
        version = importlib.metadata.version("pyopenjtalk-plus")
    except (ImportError, importlib.metadata.PackageNotFoundError):
        parser.error("Install pyopenjtalk-plus==0.4.1.post10 in the comparison environment")

    options = {"use_vanilla": args.vanilla, "predict_nani": False, "use_tsqyomi": False}
    rows = []
    for identifier, source, parts in cases(args.input):
        with redirect_stdout(sys.stderr):
            baseline = inspect(pyopenjtalk, source, options)
            combined = "".join(parts)
            prepared = baseline if source == combined else inspect(pyopenjtalk, combined, options)
        rows.append({"id": identifier, "original": baseline, "lami_input": prepared, "lami_parts": parts,
                     "changes_reference_kana": baseline["kana"] != prepared["kana"]})
    if not rows:
        parser.error("The input has no comparison cases")
    print(json.dumps({"engine": "pyopenjtalk-plus", "version": version, "vanilla": args.vanilla,
                      "cases": rows}, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
