#!/usr/bin/env bash
set -euo pipefail

repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
laya=${LAYA_PROJECT:-"$repo/../laya-lami-train"}
python=${LAYA_EVAL_PYTHON:-"$laya/lami-v0/.venv/bin/python"}
reply_model=${LAYA_REPLY_MODEL:-/data/local/tmp/gemma-4-E2B-it_qualcomm_sm8750.litertlm}
: "${ANDROID_SERIAL:?Specify the SM8750 ADB serial}"
physical=false
case "${1:-}" in
  "") ;;
  --send-lighting-full-on) physical=true ;;
  *) printf 'Usage: %s [--send-lighting-full-on]\n' "$0" >&2; exit 2 ;;
esac
[[ $# -le 1 ]]

result=$(mktemp -d "$repo/artifacts/laya-lighting-round-trip-XXXXXXXX")
printf 'Results: %s\n' "$result"
request='ラミィ、照明を全灯にして'
"$python" "$laya/evaluation-20261006/route_sm8750.py" --serial "$ANDROID_SERIAL" \
  --output-dir "$result/route" -- "$request" > "$result/laya-routes.json"

# Android's shell receives one quoted JSON argument, not an interpolated command.
route_args=$("$python" - "$result/laya-routes.json" "$reply_model" <<'PY'
import json
import shlex
import sys

with open(sys.argv[1]) as source:
    result = json.load(source)
route, = result["routes"]
if result["backend"] != "Qualcomm HTP V79" or route["route"] != "device_action":
    raise SystemExit("Laya did not select device_action on HTP")
print(shlex.join(["-e", "layaRouteJson", json.dumps(route, ensure_ascii=False),
                  "-e", "layaReplyModel", sys.argv[2]]))
PY
)
cls=io.github.ninbyo02.lami.ui.screens.home.InlineRemoteControlRealPlannerInstrumentedTest
test_name=layaSelectedLightingRequestReceivesAcknowledgmentExecutesAndReports
runner=io.github.ninbyo02.lami.test/androidx.test.runner.AndroidJUnitRunner
report=/sdcard/Android/data/io.github.ninbyo02.lami/files/laya-lighting-round-trip.json
device=(adb -s "$ANDROID_SERIAL")
"${device[@]}" shell "rm -f $report"
"${device[@]}" shell "am instrument -w -r $route_args -e lightingFullOnPhysical $physical -e class '$cls#$test_name' $runner" |
  tee "$result/instrumentation.log"
"${device[@]}" pull "$report" "$result/report.json"
rg -q 'OK \(1 test\)' "$result/instrumentation.log"
"$python" - "$result/report.json" "$physical" <<'PY'
import json
import sys

with open(sys.argv[1]) as source:
    report = json.load(source)
physical = sys.argv[2] == "true"
if not report["passed"] or report["physical_ir_completed"] != physical:
    raise SystemExit("Lighting round trip did not complete as requested")
print(report["records"][0]["message"])
PY
