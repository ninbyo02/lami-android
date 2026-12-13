#!/usr/bin/env python3
"""Build independent contextual pronunciation indexes from Sudachi Full and JMnedict."""

import argparse
import csv
import gzip
import io
import json
import re
import xml.etree.ElementTree as ET
import zipfile
from collections import Counter
from datetime import date
from pathlib import Path

from build_japanese_geography import eligible, geography_key, kana_reading, save_unique, source
from pronunciation_index import write_index


SUDACHI = "https://sudachi.s3.ap-northeast-1.amazonaws.com/sudachidict-raw/v1/{date}/notcore_lex.zip"
JMNEDICT = "https://www.edrdg.org/pub/Nihongo/JMnedict.xml.gz"
KANJI = re.compile(r"[㐀-龯\U00020000-\U0002FA1F]")
KATAKANA = re.compile(r"[ァ-ヶ]")
JMN_TYPES = {
    "full name of a particular person": "H",
    "family or surname": "F",
    "given name or forename, gender not specified": "F",
    "male given name or forename": "F",
    "female given name or forename": "F",
    "company name": "C",
    "organization name": "C",
    "product name": "T",
    "service": "T",
    "work of art, literature, music, etc. name": "W",
    "document": "W",
}


def mark_type(kinds, key, kind):
    kinds[key] = min(kinds.get(key, kind), kind, key="HFCWTG".index)


def sudachi(path):
    readings, kinds = {}, {}
    with zipfile.ZipFile(path) as archive, archive.open("notcore_lex.csv") as stream:
        for row in csv.DictReader(io.TextIOWrapper(stream, encoding="utf-8-sig", newline="")):
            key = geography_key(row["IndexForm"])
            if not KANJI.search(key) or not 3 <= len(key) <= 20:
                continue
            reading = kana_reading(row["ReadingForm"])
            if not eligible(key, reading):
                continue
            save_unique(readings, key, reading)
            if row["POS1"] != "名詞":
                continue
            if row["POS2"] == "固有名詞" and row["POS3"] == "人名":
                mark_type(kinds, key, "F")
            elif row["POS2"] == "固有名詞" and row["POS3"] == "一般":
                # Sudachi does not distinguish company and product labels here.
                mark_type(kinds, key, "T")
            elif row["POS2"] == "普通名詞" and KATAKANA.search(key):
                # Mixed-script new terms, in explicit terminology context.
                mark_type(kinds, key, "G")
    return {key: kind + readings[key] for key, kind in kinds.items()}


def jmnedict(path, selected_date):
    readings, kinds = {}, {}
    with gzip.open(path, "rb") as stream:
        header = stream.peek(16_384)
        if f"JMnedict created: {selected_date}".encode() not in header:
            # gzip.peek can return only the first compressed read's data.
            if f"JMnedict created: {selected_date}".encode() not in stream.read(16_384):
                raise ValueError("JMnedict release date differs from --jmnedict-date")
            stream.seek(0)
        events = ET.iterparse(stream, events=("start", "end"))
        _, root = next(events)
        for event, entry in events:
            if event != "end" or entry.tag != "entry":
                continue
            types = {JMN_TYPES[node.text] for node in entry.findall("trans/name_type") if node.text in JMN_TYPES}
            if types:
                for written in entry.findall("k_ele/keb"):
                    key = geography_key(written.text)
                    if not KANJI.search(key) or not 2 <= len(key) <= 24:
                        continue
                    for form in entry.findall("r_ele"):
                        restrictions = {node.text for node in form.findall("re_restr")}
                        if restrictions and written.text not in restrictions:
                            continue
                        reading = kana_reading(form.findtext("reb"))
                        if eligible(key, reading):
                            save_unique(readings, key, reading)
                            for kind in types:
                                mark_type(kinds, key, kind)
            root.remove(entry)
    return {key: kind + readings[key] for key, kind in kinds.items()}


def publish(path, records, upstream, licenses, selected_date):
    if len(records) < 1_000:
        raise ValueError(f"Unexpectedly few readings from {upstream['url']}")
    payload_bytes = write_index(path, records)
    meta = {
        "format": "LPR1",
        "date": selected_date.isoformat(),
        "source": upstream,
        "license_url": licenses,
        "modifications": "LAMI selected exact forms, projected readings and contexts, and marked ambiguous readings.",
        "entries": dict(sorted(Counter(value[0] for value in records.values()).items())),
        "ambiguous_entries": sum(len(value) == 1 for value in records.values()),
        "payload_bytes": payload_bytes,
        "packed_bytes": path.stat().st_size,
        "sha256": source(path, "", "")["sha256"],
    }
    path.with_suffix(".json").write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(meta, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sudachi", required=True, type=Path)
    parser.add_argument("--sudachi-date", required=True, type=date.fromisoformat)
    parser.add_argument("--jmnedict", required=True, type=Path)
    parser.add_argument("--jmnedict-date", required=True, type=date.fromisoformat)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    publish(args.output / "ja-sudachi-full.bin.gz", sudachi(args.sudachi),
            source(args.sudachi, SUDACHI.format(date=f"{args.sudachi_date:%Y%m%d}"), "Apache-2.0"),
            "https://github.com/WorksApplications/SudachiDict", args.sudachi_date)
    publish(args.output / "ja-jmnedict.bin.gz", jmnedict(args.jmnedict, args.jmnedict_date),
            source(args.jmnedict, JMNEDICT, "CC BY-SA 4.0"),
            "https://creativecommons.org/licenses/by-sa/4.0/", args.jmnedict_date)


if __name__ == "__main__":
    main()
