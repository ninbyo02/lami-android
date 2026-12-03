#!/usr/bin/env python3
"""Review the opt-in device corpus. Recognition is evidence, not a naturalness certificate."""
import argparse
import hashlib
import html
import json
from pathlib import Path
import subprocess
import sys
import wave
import zipfile


def substring_distance(expected, actual):
    previous = [0] * (len(actual) + 1)
    for i, left in enumerate(expected, 1):
        current = [i]
        for j, right in enumerate(actual, 1):
            current.append(min(previous[j] + 1, current[-1] + 1, previous[j - 1] + (left != right)))
        previous = current
    return min(previous) if expected else 0


def occurrence_count(needle, haystack):
    count, cursor = 0, 0
    while needle and cursor + len(needle) <= len(haystack):
        if haystack[cursor:cursor + len(needle)] == needle:
            count += 1
            cursor += len(needle)
        else:
            cursor += 1
    return count


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_dir", type=Path)
    parser.add_argument("--asr-model", type=Path, required=True)
    parser.add_argument("--module-path", type=Path, action="append", default=[])
    parser.add_argument("--backend", action="append", choices=["cpu", "npu", "android"])
    parser.add_argument("--pitch", action="store_true")
    parser.add_argument("--terms-file", type=Path,
                        default=Path(__file__).resolve().parents[2] / "app/src/androidTest/assets/tts/terms.tsv")
    args = parser.parse_args()
    sys.path[:0] = [str(p) for p in args.module_path]
    import numpy as np
    import pyopenjtalk
    from faster_whisper import WhisperModel
    if args.pitch:
        import parselmouth
    root = args.run_dir.resolve()
    cache_path = root / "recognition-cache.json"
    cache = json.loads(cache_path.read_text()) if cache_path.exists() else {}
    model = WhisperModel(str(args.asr_model), device="cpu", compute_type="int8", cpu_threads=2,
                         num_workers=1, local_files_only=True)
    phone_cache = {}

    def phones(text):
        if text not in phone_cache:
            phone_cache[text] = [p.lower() if p in ["A", "I", "U", "E", "O"] else p
                                 for p in pyopenjtalk.g2p(text).split() if p not in ["pau", "sil"]]
        return phone_cache[text]

    def recognize(path):
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        key = "ja-small-beam5-v1:" + digest
        if key not in cache:
            raw = subprocess.check_output(["ffmpeg", "-nostdin", "-v", "error", "-threads", "1", "-i", str(path),
                                           "-ar", "16000", "-ac", "1", "-f", "f32le", "pipe:1"])
            segments, _ = model.transcribe(np.frombuffer(raw, dtype="<f4"), language="ja", beam_size=5,
                                           temperature=0, condition_on_previous_text=False, vad_filter=False)
            segments = list(segments)
            cache[key] = {"sha256": digest, "transcript": "".join(s.text for s in segments),
                          "avg_logprob": [s.avg_logprob for s in segments]}
        return dict(cache[key])

    def pitch(path):
        with wave.open(str(path), "rb") as source:
            rate = source.getframerate()
            pcm = np.frombuffer(source.readframes(source.getnframes()), dtype="<i2").astype(float) / 32768
        result = {"seconds": len(pcm) / rate, "clipped_pcm16_samples": int((abs(pcm) >= 32767 / 32768).sum())}
        if args.pitch:
            estimate = parselmouth.Sound(pcm, sampling_frequency=rate).to_pitch_ac(
                time_step=.01, pitch_floor=65, pitch_ceiling=1000, very_accurate=True)
            f0 = estimate.selected_array["frequency"]
            voiced = f0 > 0
            if voiced.sum() > 2:
                times = estimate.xs()[voiced]
                position = (times - times[0]) / max(.01, times[-1] - times[0])
                relative = 12 * np.log2(f0[voiced] / np.median(f0[voiced]))
                result["relative_f0"] = np.interp(np.linspace(0, 1, 60), position, relative).tolist()
        return result

    reports = {}
    requested = args.backend or ["cpu", "npu", "android"]
    for backend in requested:
        directory = root / (backend + "-corpus-wav")
        if (directory / "report.json").exists():
            reports[backend] = json.loads((directory / "report.json").read_text())
    missing = [backend for backend in requested if backend not in reports]
    if missing:
        parser.error("Missing corpus reports: " + ", ".join(missing) + ". Use --backend for an explicit partial review.")
    reference = {r["id"]: r for r in reports.get("android", {}).get("cases", [])}
    corpus = args.terms_file
    terms = {}
    for line in corpus.read_text().splitlines()[1:]:
        values = line.split("\t")
        terms[values[0]] = values
    results = []
    pitch_cache = {}
    for backend, report in reports.items():
        for i, row in enumerate(report["cases"]):
            entry = {k: row.get(k) for k in ["id", "term", "style", "target", "reading", "source", "error"]}
            entry["backend"] = backend
            if row.get("error") or not row.get("wav"):
                entry["status"] = "generation_error"
                results.append(entry)
                continue
            path = root / (backend + "-corpus-wav") / row["wav"]
            entry["audio"] = str(path.relative_to(root))
            entry.update(recognize(path))
            key = entry["sha256"]
            if key not in pitch_cache:
                pitch_cache[key] = pitch(path)
            entry.update(pitch_cache[key])
            actual = phones(entry["transcript"])
            if row.get("term"):
                term = terms[row["term"]]
                alternatives = [term[1], term[2]] + [x for x in term[3].split("|") if x]
                distances = [(substring_distance(phones(text), actual), len(phones(text))) for text in alternatives]
                distance, size = min(distances)
                entry.update(phoneme_distance=distance, target_phones=size, target_recognized=distance == 0)
            else:
                spoken = reference.get(row["id"], row).get("plan", [row["source"]])
                expected = phones(" ".join(spoken))
                distance = substring_distance(expected, actual)
                entry.update(phoneme_distance=distance, target_phones=len(expected),
                             target_recognized=distance <= max(1, int(len(expected) * .04)))
                coverage = {}
                for key, term in terms.items():
                    count = row["source"].count(term[1])
                    if count:
                        alternatives = [term[1], term[2]] + [x for x in term[3].split("|") if x]
                        recognized = max(occurrence_count(phones(text), actual) for text in alternatives)
                        coverage[key] = {"expected": count, "recognized": recognized}
                entry["term_coverage"] = coverage
                entry["target_recognized"] &= all(value["recognized"] >= value["expected"] for value in coverage.values())
            entry["status"] = "lexically_checked" if entry["target_recognized"] else "listening_review"
            results.append(entry)
            if (i + 1) % 12 == 0 or i == len(report["cases"]) - 1:
                cache_path.write_text(json.dumps(cache, ensure_ascii=False, indent=2))
                print(f"{backend}: {i + 1}/{len(report['cases'])}", flush=True)
    by_key = {(r["backend"], r["id"]): r for r in results}
    for row in results:
        ref = by_key.get(("android", row["id"]))
        if row["backend"] != "android" and ref:
            row["reference_recognized"] = ref.get("target_recognized")
            if row["status"] == "listening_review" and not ref.get("target_recognized"):
                row["status"] = "asr_ambiguous"
            if row.get("relative_f0") and ref.get("relative_f0"):
                row["relative_f0_rmse_semitones"] = float(np.sqrt(np.mean(
                    (np.asarray(row["relative_f0"]) - np.asarray(ref["relative_f0"])) ** 2)))
    summary = {"scope": "Finite historical corpus. Lexical recognition and F0 hints do not certify naturalness.",
               "cases": len({r["id"] for r in results}), "backends": list(reports),
               "status_counts": {b: {status: sum(r["backend"] == b and r["status"] == status for r in results)
                                     for status in ["lexically_checked", "listening_review", "asr_ambiguous", "generation_error"]}
                                 for b in reports}, "results": results}
    (root / "pronunciation-review.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n")
    cache_path.write_text(json.dumps(cache, ensure_ascii=False, indent=2))
    esc = html.escape
    labels = {"lexically_checked": "自動照合済み", "listening_review": "要試聴",
              "asr_ambiguous": "音声認識が不安定", "generation_error": "合成エラー"}
    metrics = []
    host = root / "host-summary.properties"
    if host.exists():
        counts = dict(line.split("=", 1) for line in host.read_text().splitlines() if "=" in line)
        conditions = int(counts["manual_checks"]) + int(counts["streaming_checks"])
        metrics.append(f'文字処理 {conditions:,} 条件、失敗 {int(counts["failures"])} 件。')
    waveform = root / "audio-review.json"
    if waveform.exists():
        audit = json.loads(waveform.read_text())
        for backend, row in audit.get("playback", {}).items():
            metrics.append(f'{backend.upper()} の実再生 {row["seconds"]:.1f} 秒、語の接続 {row["ordered_pairs"]} 通り、供給不足 {row["underruns"]} 回。')
    metrics_html = "<p>" + "<br>".join(esc(value) for value in metrics) + "</p>" if metrics else ""
    table = []
    for case in sorted({r["id"] for r in results}):
        items = [by_key.get((b, case)) for b in ["cpu", "npu", "android"]]
        base = next(x for x in items if x)
        flagged = any(x and x["backend"] != "android" and x["status"] != "lexically_checked" for x in items)
        cells = []
        for item in items:
            if not item:
                cells.append("<td>未実施</td>")
                continue
            audio = f'<audio controls preload="none" src="{esc(item["audio"], quote=True)}"></audio>' if item.get("audio") else ""
            cells.append("<td>" + audio + "<p>" + esc(item.get("transcript", item.get("error") or "")) +
                         "</p><small>" + esc(labels[item["status"]]) + "</small></td>")
        table.append(f'<tr data-flag="{int(flagged)}"><th>{esc(case)}<p>{esc(base["source"] or "")}</p></th>' + "".join(cells) + "</tr>")
    page = '<!doctype html><html lang="ja"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>LAMI 読み上げ検査</title><style>' \
           'body{font:16px system-ui;margin:24px;background:#f7f8fa;color:#152432}table{width:100%;border-collapse:collapse;background:white}td,th{padding:12px;border:1px solid #d5dde5;vertical-align:top;text-align:left}th{width:24%}audio{width:220px}small{color:#526476}p{white-space:pre-wrap}input{padding:8px;margin:8px}</style>' \
           f'<h1>LAMI 読み上げ検査</h1><p>指定された{len(terms)}語・表現と回答文を対象にした有限の検査です。音声認識の一致は、発音・アクセントの自然さを保証しません。CPU、NPU、端末の日本語音声を聞き比べてください。</p>' \
           '<p>自動照合済み＝音声認識の転記を音素で照合、要試聴＝照合不一致、音声認識が不安定＝参考音声でも同様に不一致。合成入力が同じ条件は音声を共有しています。</p>' + metrics_html + \
           '<input id="q" placeholder="語句・ケースで検索"><label><input id="f" type="checkbox">要試聴だけ表示</label>' \
           '<table><thead><tr><th>入力条件</th><th>CPU</th><th>NPU</th><th>日本語参考音声</th></tr></thead><tbody>' + "".join(table) + \
           '</tbody></table><script>const q=document.getElementById("q"),f=document.getElementById("f");function filter(){for(const r of document.querySelectorAll("tbody tr")){r.hidden=(!r.textContent.toLowerCase().includes(q.value.toLowerCase()))||(f.checked&&r.dataset.flag!=="1")}}q.oninput=filter;f.onchange=filter;</script></html>'
    (root / "listening-review.html").write_text(page)
    if len(reports) == 3:
        with zipfile.ZipFile(root / "listening-review.zip", "w", compression=zipfile.ZIP_DEFLATED) as archive:
            archive.write(root / "listening-review.html", "listening-review.html")
            archive.write(root / "pronunciation-review.json", "pronunciation-review.json")
            for name in ["audio-review.json", "host-summary.properties"]:
                if (root / name).exists():
                    archive.write(root / name, name)
            for path in sorted({root / row["audio"] for row in results if row.get("audio")}):
                archive.write(path, str(path.relative_to(root)))
    print(json.dumps(summary["status_counts"], ensure_ascii=False), flush=True)


if __name__ == "__main__":
    main()
