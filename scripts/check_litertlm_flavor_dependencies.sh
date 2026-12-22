#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${OUT_DIR:-artifacts/litertlm_flavor_dependencies/$(date +%Y%m%d_%H%M%S)}"
cd "$ROOT_DIR"
mkdir -p "$OUT_DIR"
OUT_DIR="$(realpath "$OUT_DIR")"
REPORT_DIR="$(mktemp -d "$OUT_DIR/resolved.XXXXXXXX")"

# Use the actual resolved artifacts selected by Gradle. Any unresolved or
# incompatible configuration stops the command with a non-zero exit status.
./gradlew "$@" "-Plami.liteRtLmReportDir=$REPORT_DIR" :app:verifyLiteRtLmVariantDependencies | tee "$OUT_DIR/verification.log"

# Also retain the dependency graph and selection reasons for the Standard
# debug and distribution classpaths for investigation and comparison.
for config in standardDebugRuntimeClasspath standardReleaseRuntimeClasspath; do
  ./gradlew "$@" :app:dependencies --configuration "$config" > "$OUT_DIR/${config}_dependencies.txt"
  for dependency in litertlm-android tasks-genai qnn-runtime qnn-litert-delegate; do
    ./gradlew "$@" :app:dependencyInsight --configuration "$config" --dependency "$dependency" \
      > "$OUT_DIR/${config}_${dependency}_insight.txt"
  done
done

python3 - "$OUT_DIR" "$REPORT_DIR" <<'PY'
import json
from pathlib import Path
import sys

output = Path(sys.argv[1])
reports = Path(sys.argv[2])
lines = ["# Verified LiteRT-LM variant dependencies", ""]
for path in sorted(reports.glob("*.json")):
    report = json.loads(path.read_text())
    selected = next(module for module in report["modules"] if ":litertlm-android:" in module)
    lines.append(f"- {report['variant']}: {selected}, {len(report['native_libraries'])} native entries, "
                 f"{len(report['jni_methods'])} JNI methods")
lines.extend(["", "All variant dependency checks passed."])
(output / "summary.md").write_text("\n".join(lines) + "\n")
(output / "summary.txt").write_text("\n".join(lines[2:]) + "\n")
print(f"Verified dependency reports: {reports}")
PY
