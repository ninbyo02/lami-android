#!/usr/bin/env python3
"""Build LAMI's offline place readings from Japan Post's nationwide UTF-8 ZIP."""

import argparse
import csv
import gzip
import hashlib
import io
import json
import os
import re
import unicodedata
import zipfile
from collections import defaultdict
from datetime import date
from pathlib import Path


DOWNLOAD = "https://www.post.japanpost.jp/service/search/zipcode/download/utf/zip/utf_ken_all.zip"
JIS_VARIANTS = str.maketrans("髙𠮷﨑𠮟ヶヵ", "高吉崎叱ケカ")
HIRAGANA = {code: code - 0x60 for code in range(ord("ァ"), ord("ヶ") + 1)}
NAME = re.compile(r"[一-龯々〆〇ぁ-ゖァ-ヺー・]+")
READING = re.compile(r"[ァ-ヶー・]+")
PLACEHOLDER = re.compile(r"以下に掲載がない場合|.*の次に.*番地.*がくる場合|.*[市区町村]一円")
MUNICIPAL_SUFFIXES = {"市": ("シ",), "区": ("ク",), "町": ("チョウ", "マチ"), "村": ("ムラ", "ソン")}


def name_key(name):
    return unicodedata.normalize("NFC", name).translate(JIS_VARIANTS)


def load_rows(archive):
    rows = []
    with zipfile.ZipFile(archive) as source:
        with io.TextIOWrapper(source.open("utf_ken_all.csv"), encoding="utf-8", newline="") as data:
            for number, row in enumerate(csv.reader(data), 1):
                if len(row) != 15 or not re.fullmatch(r"[0-9]{7}", row[2]):
                    raise ValueError(f"Invalid Japan Post CSV row {number}")
                rows.append(tuple(row[3:9]))
    if len(rows) < 100_000 or len({row[3] for row in rows}) != 47:
        raise ValueError("Expected the nationwide Japan Post CSV")
    return rows


def compile_readings(rows):
    # The ward names include their parent city. The common reading ends at 市
    # even in cities such as 静岡市 where シ also occurs earlier in the name.
    ward_cities = defaultdict(set)
    for _, city_reading, _, pref, city, _ in rows:
        if city.endswith("区") and (split := city.find("市")) >= 0:
            ward_cities[pref, city[:split + 1]].add(city_reading)

    def municipality_names(pref, city, reading):
        yield city, reading
        if city.endswith(("町", "村")) and "郡" in city and "グン" in reading:
            yield city.split("郡", 1)[1], reading.split("グン", 1)[1]
        if city.endswith("区") and (split := city.find("市")) >= 0:
            parent = city[:split + 1]
            common = os.path.commonprefix(list(ward_cities[pref, parent]))
            parent_reading = common[:common.rfind("シ") + 1]
            if parent_reading:
                yield parent, parent_reading
                yield city[split + 1:], reading[len(parent_reading):]

    per_place = {kind: defaultdict(set) for kind in "BAPQ"}

    def add(kind, name, reading):
        key = name_key(name)
        # Longer descriptive rows with building or lot information are outside
        # the address-name dictionary. All kept names fit one transport part.
        if len(key) in range(2, 33) and NAME.fullmatch(key) and READING.fullmatch(reading):
            per_place[kind][key].add(reading.translate(HIRAGANA))

    scopes = set()
    qualified = set()
    for pref_reading, city_reading, town_reading, pref, city, town in set(rows):
        short_pref = pref[:-1] if pref != "北海道" else pref
        short_pref_reading = pref_reading.removesuffix({"都": "ト", "府": "フ", "県": "ケン"}.get(pref[-1], ""))
        add("P", pref, pref_reading)
        add("B", short_pref, short_pref_reading)
        municipalities = list(municipality_names(pref, city, city_reading))
        for name, reading in municipalities:
            add("A", name, reading)
            add("A", pref + name, pref_reading + reading)
            for suffix in MUNICIPAL_SUFFIXES.get(name[-1], ()):
                if reading.endswith(suffix):
                    add("B", name[:-1], reading.removesuffix(suffix))
                    break
        # The parenthesis contains postal subdivisions or exceptions, such as
        # 日本橋（次のビルを除く）. Its kana column has the same separation.
        town = town.split("（", 1)[0]
        town_reading = town_reading.split("（", 1)[0]
        if not town or PLACEHOLDER.fullmatch(town):
            continue
        add("B", town, town_reading)
        for name, reading in municipalities:
            add("Q", name + town, reading + town_reading)
            qualified.add((name + town, reading + town_reading, pref, pref_reading))
        scopes.add((town, town_reading, pref, pref_reading))
        if short_pref != pref:
            scopes.add((town, town_reading, short_pref, short_pref_reading))

    for town, reading, scope, scope_reading in scopes:
        if len(per_place["B"].get(name_key(town), ())) > 1:
            add("Q", scope + "の" + town, scope_reading + "ノ" + reading)
    for name, reading, pref, pref_reading in qualified:
        if len(per_place["Q"].get(name_key(name), ())) > 1:
            add("Q", pref + name, pref_reading + reading)

    records = {}
    for kind, index in per_place.items():
        for name, readings in index.items():
            # A matched ambiguity also blocks reuse of a shorter substring.
            records[name] = kind + (next(iter(readings)) if len(readings) == 1 else "")
    return records


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("output", type=Path, help="Path to ja-address-reading.tsv.gz")
    parser.add_argument("--date", required=True, type=date.fromisoformat, help="Japan Post's published update date (YYYY-MM-DD)")
    args = parser.parse_args()
    for replacement in "高吉崎叱ケカ":
        assert replacement.encode("euc_jis_2004").decode("euc_jis_2004") == replacement
    rows = load_rows(args.archive)
    readings = compile_readings(rows)
    contents = "".join(f"{name}\t{readings[name]}\n" for name in sorted(readings)).encode()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    # An empty gzip filename and fixed mtime make a rebuild byte-for-byte repeatable.
    with args.output.open("wb") as output:
        with gzip.GzipFile(filename="", fileobj=output, mode="wb", mtime=0) as compressed:
            compressed.write(contents)

    def sha256(path):
        return hashlib.sha256(path.read_bytes()).hexdigest()

    metadata = {
        "source": DOWNLOAD,
        "published": args.date.isoformat(),
        "source_sha256": sha256(args.archive),
        "source_rows": len(rows),
        "entries": len(readings),
        "ambiguous_entries": sum(len(reading) == 1 for reading in readings.values()),
        "bytes": args.output.stat().st_size,
        "sha256": sha256(args.output),
    }
    args.output.with_suffix(".json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata, indent=2))


if __name__ == "__main__":
    main()
