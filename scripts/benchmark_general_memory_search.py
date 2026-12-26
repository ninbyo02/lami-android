#!/usr/bin/env python3
"""Synthetic host baseline for DB-05d; not an Android or production measurement."""
import argparse
import json
import sqlite3
import statistics
import time
import unicodedata


def normalize(value):
    return unicodedata.normalize("NFKC", value).lower()


def elapsed_ms(start):
    return (time.perf_counter_ns() - start) / 1_000_000


def summary(times):
    ordered = sorted(times)
    return {
        "p50_ms": round(statistics.median(ordered), 4),
        "p95_ms": round(ordered[min(len(ordered) - 1, int(len(ordered) * .95))], 4),
    }


def build_fts(records):
    db = sqlite3.connect(":memory:")
    try:
        db.execute("CREATE VIRTUAL TABLE notes USING fts5(id UNINDEXED,title,content,tokenize='trigram')")
        db.executemany("INSERT INTO notes VALUES (?,?,?)", records)
        return db
    except Exception:
        db.close()
        raise


def fts_match(db, query):
    quoted = '"' + query.replace('"', '""') + '"'
    return {row[0] for row in db.execute("SELECT id FROM notes WHERE notes MATCH ?", (quoted,))}


def benchmark(count, repetitions):
    records = [
        (i, normalize(f"合成メモ{i} 日本語検索実験"),
         normalize(f"合成データの文章です。機器ではなく一般記憶の検証用です。分類番号{i % 37:02d} 開発環境を確認します。"
                   + ("電気数学" if i % 11 == 0 else "日常知識")))
        for i in range(count)
    ]
    queries = [normalize(s) for s in
               ("日本語検索", "電気数学", "存在しない", "分類番号07", "ＡＢＣ", "開発環境")] * repetitions
    exact_times, rebuild_times, cached_times = [], [], []
    try:
        start = time.perf_counter_ns()
        cached = build_fts(records)
        build_ms = elapsed_ms(start)
    except sqlite3.Error:
        cached, build_ms = None, None
    parity = True if cached is not None else None
    try:
        for query in queries:
            start = time.perf_counter_ns()
            exact = {i for i, title, content in records if query in title or query in content}
            exact_times.append(elapsed_ms(start))
            if cached is None:
                continue
            start = time.perf_counter_ns()
            rebuilt = build_fts(records)
            try:
                rebuilt_hits = fts_match(rebuilt, query)
            finally:
                rebuilt.close()
            rebuild_times.append(elapsed_ms(start))
            start = time.perf_counter_ns()
            cached_hits = fts_match(cached, query)
            cached_times.append(elapsed_ms(start))
            parity = parity and exact == rebuilt_hits == cached_hits
    finally:
        if cached is not None:
            cached.close()
    return {
        "synthetic_rows": count,
        "queries": len(queries),
        "fts5_trigram_available": build_ms is not None,
        "literal_match_parity": parity,
        "exact": summary(exact_times),
        "fts5_rebuild_each_query": summary(rebuild_times) if rebuild_times else None,
        "fts5_reused_index": summary(cached_times) if cached_times else None,
        "fts5_build_ms": round(build_ms, 4) if build_ms is not None else None,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sizes", type=int, nargs="+", default=[128, 1024, 4096])
    parser.add_argument("--repetitions", type=int, default=5)
    args = parser.parse_args()
    if not all(1 <= size <= 10000 for size in args.sizes) or not 1 <= args.repetitions <= 20:
        parser.error("sizes must be 1..10000 and repetitions 1..20")
    results = [benchmark(size, args.repetitions) for size in args.sizes]
    print(json.dumps({"scope": "host synthetic, pre-normalized, no Android/Keystore/CRUD/energy",
                      "sqlite_version": sqlite3.sqlite_version, "results": results}, ensure_ascii=False, indent=2))
    return 1 if any(result["literal_match_parity"] is False for result in results) else 0


if __name__ == "__main__":
    raise SystemExit(main())
