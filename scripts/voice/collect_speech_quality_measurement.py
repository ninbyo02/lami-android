#!/usr/bin/env python3
"""Collect the app's aggregate-only real-use report; never fetch state.json or PCM."""
import argparse
import datetime
import json
import pathlib
import re
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--package", default="io.github.ninbyo02.lami")
    parser.add_argument("--out", required=True, type=pathlib.Path)
    args = parser.parse_args()
    if not re.fullmatch(r"[a-zA-Z0-9_.]+", args.package):
        parser.error("invalid package")
    command = ["adb", "-s", args.serial, "exec-out", "run-as", args.package,
               "cat", "no_backup/speech_quality/measurement-summary.json"]
    result = subprocess.run(command, capture_output=True, timeout=30)
    if result.returncode:
        parser.exit(1, "測定概要を取得できません。接続と、充電中の検査完了を確認してください。\n")
    report = json.loads(result.stdout)
    # Fail closed if the app's export shape changes. In particular, never forward
    # utterances, context hashes, recognition transcripts or internal state.
    fields = {
        "schema", "model_fingerprint", "started_at", "last_at", "original_playbacks",
        "reading_correct", "reading_errors", "uncertain", "audio_errors", "generalized_playbacks",
        "validation_contexts_excluded", "eligible_pairs", "indeterminate_pairs", "determinate_pairs",
        "distinct_contexts", "context_count_capped", "baseline_kind", "actual_kind",
        "baseline_reading_errors", "actual_reading_errors", "baseline_error_percent", "actual_error_percent",
        "improved_pairs", "regressed_pairs", "both_correct", "both_wrong", "status",
    }
    if set(report) != fields or report["schema"] != 1:
        parser.exit(1, "未知の測定形式です。会話データを出力せず停止しました。\n")
    if not re.fullmatch(r"[a-f0-9]{64}", report["model_fingerprint"]):
        parser.exit(1, "モデルの識別情報がありません。検査の完了を待ってください。\n")
    for field in fields - {"model_fingerprint", "baseline_kind", "actual_kind", "status"}:
        if report[field] is not None and not isinstance(report[field], (int, float, bool)):
            parser.exit(1, "測定値の形式が不正です。\n")
    if (report["baseline_kind"] != "regenerated_without_generalized_rule_cpu"
            or report["actual_kind"] != "completed_playback_pcm"
            or report["status"] not in {"awaiting_real_use_data", "limited_data", "descriptive_auto_evaluation"}):
        parser.exit(1, "測定条件の形式が不正です。\n")
    output = {"collected_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
              "package": args.package, "measurement": report}
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\n")
    print(f"比較 {report['determinate_pairs']}件、判定不能 {report['indeterminate_pairs']}件。保存先: {args.out}")


if __name__ == "__main__":
    main()
