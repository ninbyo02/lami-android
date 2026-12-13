#!/usr/bin/env python3
"""Build the offline geography index from Japan Post, ABR, Wikidata and GSI."""

import argparse
import csv
import hashlib
import io
import json
import re
import subprocess
import xml.etree.ElementTree as ET
import zipfile
from collections import defaultdict
from datetime import date
from pathlib import Path

from build_postal_pronunciation import DOWNLOAD, HIRAGANA, compile_readings, load_rows, name_key
from pronunciation_index import write_index


ABR = "https://data.address-br.digital.go.jp/mt_town_fullset/mt_town_fullset_all.csv.zip"
GSI = "https://www.gsi.go.jp/common/000238259.pdf"
GSI_ERRATA = "https://www.gsi.go.jp/common/000240221.pdf"
WDQS = "https://query.wikidata.org/sparql"
STATION_QUERY = """SELECT DISTINCT ?station ?label ?kana WHERE {
  ?station wdt:P17 wd:Q17; wdt:P1814 ?kana; wdt:P31/wdt:P279* wd:Q55488; rdfs:label ?label .
  FILTER(LANG(?label) = "ja")
} ORDER BY ?station ?label ?kana"""
STATION_SCOPE_QUERY = """SELECT DISTINCT ?station ?prefLabel WHERE {
  VALUES ?station { %s }
  ?station wdt:P131+ ?pref .
  ?pref wdt:P31 wd:Q50337; rdfs:label ?prefLabel .
  FILTER(LANG(?prefLabel) = "ja")
} ORDER BY ?station ?prefLabel"""
WD_NAMESPACE = {"s": "http://www.w3.org/2005/sparql-results#"}
HALF_WIDTH_DIGITS = str.maketrans("０１２３４５６７８９", "0123456789")
HALF_WIDTH_ALNUM = {ord(char) + 0xFEE0: ord(char) for char in "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"}
GEOGRAPHIC_NAME = re.compile(r"[0-9A-Za-z㐀-龯\U00020000-\U0002FA1Fぁ-ゖァ-ヺ々〆〇ー・]+")
KANA = re.compile(r"[ぁ-ゖァ-ヶー・]+")
NATURAL = {
    "Mountain", "Pass", "Cape", "River", "Lake", "Sea Area", "Sea area",
    "Undersea feature", "Island", "Extensive natural feature",
}
# The 2026-03-24 errata table contains images of these cells.
ERRATA = {
    "あらぐすくしま": "あらぐすくじま",
    "きかいしま": "きかいじま",
    "みょうじんがだけ": "みょうじんがたけ",
    "おおひきしま": "おおひきじま",
    "さるがいしがわ": "さるかいしがわ",
}


def source(path, url, license_name):
    with path.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"url": url, "license": license_name, "sha256": digest}


def geography_key(name):
    return name_key(name).translate(HALF_WIDTH_ALNUM)


def kana_reading(text):
    return text.strip().translate(HIRAGANA)


def eligible(key, reading):
    return 2 <= len(key) <= 32 and len(reading) <= 75 and GEOGRAPHIC_NAME.fullmatch(key) and KANA.fullmatch(reading)


def save_unique(index, key, reading):
    # Keep a marker at a conflicting spelling, so a shorter prefix is not
    # pronounced under the wrong place's identity.
    old = index.setdefault(key, reading)
    if old != reading:
        index[key] = ""


def number_before_chome(match):
    value = int(match[0])
    digits = ("", "イチ", "ニ", "サン", "ヨン", "ゴ", "ロク", "ナナ", "ハチ", "キュウ")
    last = {0: "ジュッ", 1: "イッ", 8: "ハッ"}
    tens, ones = divmod(value, 10)
    if not tens:
        return last.get(ones, digits[ones]) if ones else match[0]
    return (digits[tens] if tens > 1 else "") + ("ジュウ" + last.get(ones, digits[ones]) if ones else last[0])


def abr_records(path, selected_date):
    with zipfile.ZipFile(path) as archive, archive.open("mt_town_fullset_all.csv") as stream:
        rows = csv.DictReader(io.TextIOWrapper(stream, encoding="utf-8-sig", newline=""))
        for row in rows:
            # Status 1 is a town or aza confirmed under the Local Autonomy Act.
            if row["status_flg"] != "1" or not row["koaza"]:
                continue
            start = row["efct_date"][:10].replace("/", "-")
            end = row["ablt_date"][:10].replace("/", "-")
            if start > selected_date.isoformat() or end and end <= selected_date.isoformat():
                continue
            values = {}
            for field in ("pref", "county", "city", "ward", "oaza_cho", "chome", "koaza"):
                name = row[field].strip()
                reading = row[f"{field}_kana"].strip().translate(HALF_WIDTH_DIGITS)
                reading = re.sub(r"[1-9][0-9]?(?=チョウメ)", number_before_chome, reading)
                if bool(name) != bool(reading) or reading and not KANA.fullmatch(reading):
                    break
                values[field] = (name, kana_reading(reading))
            else:
                yield values


def without_marker(name, reading, marker, sound):
    if name.startswith(marker) and reading.startswith(sound):
        return name.removeprefix(marker), reading.removeprefix(sound)
    return name, reading


def postal_reading(records, name, category):
    value = records.get(geography_key(name), "")
    return value[1:] if value.startswith(category) and len(value) > 1 else None


def add_abr(records, path, selected_date):
    indexed = {}
    local = {}
    for fields in abr_records(path, selected_date):
        pref, pref_kana = fields["pref"]
        pref_kana = postal_reading(records, pref, "P") or pref_kana
        county, county_kana = fields["county"]
        city, city_kana = fields["city"]
        ward, ward_kana = fields["ward"]
        oaza, oaza_kana = fields["oaza_cho"]
        chome, chome_kana = fields["chome"]
        koaza, koaza_kana = fields["koaza"]
        if not (oaza or koaza):
            continue
        municipalities = {(city + ward, city_kana + ward_kana)}
        if county:
            municipalities.add((county + city + ward, county_kana + city_kana + ward_kana))
        # Keep the registered 字/大字 and the common address spelling that omits them.
        short_oaza, short_oaza_kana = without_marker(oaza, oaza_kana, "大字", "おおあざ")
        short_koaza, short_koaza_kana = without_marker(koaza, koaza_kana, "字", "あざ")
        spellings = {(oaza, oaza_kana, koaza, koaza_kana), (short_oaza, short_oaza_kana, short_koaza, short_koaza_kana)}
        for municipality, muni_kana in municipalities:
            muni_kana = postal_reading(records, municipality, "A") or muni_kana
            for large, large_kana, small, small_kana in spellings:
                name = geography_key(municipality + large + chome + small)
                # Reuse the known postal prefix, including small kana that some
                # municipalities write as full-sized kana in their ABR entries.
                parent = postal_reading(records, municipality + large, "Q")
                if parent is None and large != short_oaza:
                    short_parent = postal_reading(records, municipality + short_oaza, "Q")
                    if short_parent and short_parent.startswith(muni_kana):
                        parent = muni_kana + "おおあざ" + short_parent.removeprefix(muni_kana)
                kana = (parent or muni_kana + large_kana) + chome_kana + small_kana
                if not eligible(name, kana) or name in records:
                    continue
                save_unique(local, name, kana)
                save_unique(indexed, (name, geography_key(pref), pref_kana), kana)
    for name, kana in local.items():
        records[name] = "Q" + kana
    for (name, pref, pref_kana), kana in indexed.items():
        if not local[name] and kana and eligible(pref + name, pref_kana + kana):
            records.setdefault(pref + name, "Q" + pref_kana + kana)
    return len(local)


def bindings(path):
    document = ET.parse(path)
    for row in document.findall("s:results/s:result", WD_NAMESPACE):
        yield {child.attrib["name"]: child[0].text for child in row}


def add_stations(records, path, scopes):
    stations = defaultdict(set)
    for row in bindings(path):
        original = row["label"]
        name = geography_key(original)
        reading = kana_reading(row["kana"])
        if not original.endswith("駅") or not reading or not KANA.fullmatch(reading):
            continue
        if not reading.endswith("えき"):
            reading += "えき"
        if eligible(name, reading):
            stations[name].add((row["station"], reading))
    prefectures = defaultdict(set)
    for row in bindings(scopes):
        prefectures[row["station"]].add(geography_key(row["prefLabel"]))
    scoped = {}
    for name, variants in stations.items():
        readings = {reading for _, reading in variants}
        if name not in records or records[name].startswith("B"):
            records[name] = "S" + (next(iter(readings)) if len(readings) == 1 else "")
        if len(readings) <= 1:
            continue
        for entity, reading in variants:
            for pref in prefectures[entity]:
                value = records.get(pref, "")
                if not value.startswith("P") or len(value) < 2:
                    continue
                pref_kana = value[1:]
                save_unique(scoped, pref + name, pref_kana + reading)
                save_unique(scoped, pref + "の" + name, pref_kana + "の" + reading)
    for key, reading in scoped.items():
        records.setdefault(key, "S" + reading)
    return len(stations), len(scoped)


def add_natural_places(records, pdf):
    indexed = {}
    seen_errata = set()
    text = subprocess.check_output(["pdftotext", "-layout", str(pdf), "-"], text=True)
    for line in text.splitlines():
        row = re.match(r"^\s*\d+\s+(?:\d{4}\s+)?(.+)$", line)
        if row is None:
            continue
        columns = re.split(r"\s{2,}", row[1].strip())
        if len(columns) < 4 or columns[-1] not in NATURAL:
            continue
        names = re.split(r"[（()）]", columns[0])
        readings = re.split(r"[（()）]", columns[1])
        for name, original in zip(names, readings):
            key = geography_key(name.strip())
            reading = kana_reading(original)
            if reading in ERRATA or reading in ERRATA.values():
                seen_errata.add(ERRATA.get(reading, reading))
            reading = ERRATA.get(reading, reading)
            if eligible(key, reading):
                save_unique(indexed, key, reading)
    if len(indexed) < 1_000 or seen_errata != set(ERRATA.values()):
        raise ValueError(f"Unexpected Gazetteer extraction: {len(indexed)} places, errata {sorted(seen_errata)}")
    for name, kana in indexed.items():
        records.setdefault(name, "N" + kana)
    return len(indexed)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postal", required=True, type=Path)
    parser.add_argument("--postal-date", required=True, type=date.fromisoformat)
    parser.add_argument("--abr", required=True, type=Path)
    parser.add_argument("--stations", required=True, type=Path)
    parser.add_argument("--station-prefectures", required=True, type=Path)
    parser.add_argument("--gazetteer", required=True, type=Path)
    parser.add_argument("--errata", required=True, type=Path)
    parser.add_argument("--retrieved", required=True, type=date.fromisoformat)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    postal = load_rows(args.postal)
    records = compile_readings(postal)
    postal_entries = len(records)
    abr_count = add_abr(records, args.abr, args.retrieved)
    station_count, scoped_count = add_stations(records, args.stations, args.station_prefectures)
    natural_count = add_natural_places(records, args.gazetteer)
    output = args.output
    payload_bytes = write_index(output, records)
    meta = {
        "format": "LPR1",
        "retrieved": args.retrieved.isoformat(),
        "entries": len(records),
        "ambiguous_entries": sum(len(value) == 1 for value in records.values()),
        "packed_bytes": output.stat().st_size,
        "payload_bytes": payload_bytes,
        "sha256": source(output, "", "")["sha256"],
        "sources": {
            "postal": dict(source(args.postal, DOWNLOAD, "Japan Post postal-code data"), date=args.postal_date.isoformat(),
                           rows=len(postal), entries=postal_entries),
            "abr": dict(source(args.abr, ABR, "Public Data License 1.0"), added_municipality_forms=abr_count),
            "stations": dict(source(args.stations, WDQS, "CC0 1.0"), query=STATION_QUERY, scope_query=STATION_SCOPE_QUERY,
                             names=station_count, prefecture_forms=scoped_count,
                             prefecture_results=source(args.station_prefectures, WDQS, "CC0 1.0")),
            "natural": dict(source(args.gazetteer, GSI, "GSI public data terms"), names=natural_count,
                            errata=source(args.errata, GSI_ERRATA, "GSI public data terms")),
        },
    }
    output.with_suffix(".json").write_text(json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(meta, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
