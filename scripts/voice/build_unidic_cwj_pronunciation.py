#!/usr/bin/env python3
"""Extract current UniDic exact predicates missing from the shipped LUD2 index."""

import argparse
import csv
import gzip
import json
import mmap
import re
import shutil
import struct
import tempfile
import zipfile
from collections import defaultdict
from pathlib import Path

from build_japanese_geography import source


UNIDIC = "https://clrd.ninjal.ac.jp/unidic_archive/2512/unidic-cwj-202512.zip"
KANJI = re.compile(r"[㐀-龯\U00020000-\U0002FA1F]")
WRITTEN = re.compile(r"[㐀-龯\U00020000-\U0002FA1F々〆〇ぁ-ゖァ-ヶー]+")
READING = re.compile(r"[ァ-ヶー]+")
TOKEN = struct.Struct("<HHHhII")
FORMS = {
    "終止形-一般", "連体形-一般", "連用形-一般", "連用形-促音便", "連用形-撥音便", "連用形-イ音便",
    "未然形-一般", "仮定形-一般", "命令形", "意志推量形",
}


def legacy_keys(path):
    with gzip.open(path, "rb") as stream:
        data = stream.read()
    magic, count = struct.unpack_from(">4sI", data)
    if magic != b"LUD2":
        raise ValueError("Expected the existing UniDic LUD2 index")
    start = 8 + (count + 1) * 4
    for index in range(count):
        at = start + struct.unpack_from(">I", data, 8 + index * 4)[0]
        yield data[at:data.index(0, at)].decode()


def features(archive):
    # MeCab dictionary.cpp writes ten little-endian uint32s, a 32-byte
    # charset, the trie, 16-byte tokens and a NUL-terminated feature table.
    with tempfile.TemporaryFile(dir=archive.parent) as raw, zipfile.ZipFile(archive) as zipped:
        with zipped.open("sys.dic") as stream:
            shutil.copyfileobj(stream, raw)
        raw.flush()
        with mmap.mmap(raw.fileno(), 0, access=mmap.ACCESS_READ) as data:
            magic, version, kind, entry_count, _, _, trie_bytes, token_bytes, feature_bytes, _ = struct.unpack_from("<10I", data)
            tokens = 72 + trie_bytes
            features_start = tokens + token_bytes
            if (magic != len(data) ^ 0xEF718F77 or version != 102 or kind != 0 or data[40:45] != b"UTF-8" or
                    token_bytes // TOKEN.size != entry_count or len(data) != features_start + feature_bytes):
                raise ValueError("Unexpected UTF-8 MeCab dictionary layout")
            for at in range(tokens, tokens + entry_count * TOKEN.size, TOKEN.size):
                position = features_start + TOKEN.unpack_from(data, at)[4]
                # CSV fields can contain punctuation and quotes.
                yield next(csv.reader([data[position:data.find(b"\0", position)].decode()]))


def model_spelling(pron, kana):
    if not READING.fullmatch(pron):
        return ""
    if "ー" not in pron:
        return pron
    if len(pron) != len(kana) or any(c == "ー" and kana[i] not in "アイウエオー" for i, c in enumerate(pron)):
        return ""
    return "".join(kana[i] if c == "ー" else c for i, c in enumerate(pron))


def build(archive, legacy):
    entries = defaultdict(set)
    accents = defaultdict(set)
    predicates = set()
    previous = set(legacy_keys(legacy))
    for fields in features(archive):
        pos, conjugation, key, pron, kana, accent = (fields[i] for i in (0, 5, 8, 9, 20, 24))
        if key in previous or not 2 <= len(key) <= 24 or not KANJI.search(key) or not WRITTEN.fullmatch(key):
            continue
        spelling = model_spelling(pron, kana)
        entries[key].add((pron, spelling))
        accents[key].update(value for value in accent.split(",") if value.isascii() and value.isdigit())
        if pos in {"動詞", "形容詞"} and conjugation in FORMS:
            predicates.add(key)
    readings = []
    for key in sorted(predicates, key=lambda item: item.encode()):
        if len(entries[key]) == 1:
            pron, spelling = next(iter(entries[key]))
            if spelling:
                readings.append((key, pron, spelling, ",".join(sorted(accents[key], key=int))))
    return readings


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("legacy", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    rows = build(args.archive, args.legacy)
    if not 1_000 <= len(rows) < 300_000:
        raise ValueError(f"Unexpected UniDic supplement size: {len(rows)}")
    offsets, data = [0], bytearray()
    for row in rows:
        data.extend("\0".join(row).encode() + b"\0")
        offsets.append(len(data))
    payload = b"LUD2" + struct.pack(f">I{len(offsets)}I", len(rows), *offsets) + data
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(gzip.compress(payload, compresslevel=9, mtime=0))
    metadata = {
        "format": "LUD2",
        "source": source(args.archive, UNIDIC, "UniDic modified BSD"),
        "version": "2025.12",
        "base_sha256": source(args.legacy, "", "")["sha256"],
        "entries": len(rows),
        "uncompressed_bytes": len(payload),
        "packed_bytes": args.output.stat().st_size,
        "sha256": source(args.output, "", "")["sha256"],
        "fields": ["exact_written_form", "pronunciation", "model_spelling", "accent_types"],
        "policy": "Unambiguous verb and adjective forms missing from the existing UniDic index.",
    }
    args.output.with_suffix(".json").write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
