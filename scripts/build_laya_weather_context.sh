#!/usr/bin/env bash
# Convert a trained Laya weather ONNX to the matching trial SM8750 context.
set -eo pipefail
source_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
training=${LAYA_TRAINING_DIR:-"$source_dir/../../laya-lami-train"}
evaluation="$training/evaluation-20261006"
sdk=${QAIRT_SDK_ROOT:-"$HOME/compose/qairt/workspace/sdk/qairt/2.50.40.260831"}
python=${LAYA_EVAL_PYTHON:-"$training/lami-v0/.venv/bin/python"}
[[ $# -eq 1 ]] || { echo "Usage: $0 EXPORTED_MODEL_DIRECTORY" >&2; exit 1; }
work=$(realpath -- "$1")
host_bin="$sdk/bin/x86_64-linux-clang"
[[ -f "$work/weather-router.onnx" && -f "$work/weather-router.json" ]] ||
  { echo "Create weather-router.onnx and weather-router.json with train_laya_weather_router.py export." >&2; exit 1; }

"$python" "$evaluation/verify_qairt_sdk.py" "$sdk"
"$python" "$source_dir/train_laya_weather_router.py" --training-dir "$training" encode --output-dir "$work/calibration"
source "$sdk/bin/envsetup.sh"
cd "$work"
"$python" "$evaluation/qnn_converter_launcher.py" "$host_bin/qnn-onnx-converter" \
  --input_network "$work/weather-router.onnx" --output_path "$work/weather-router.cpp" \
  --out_node logits --out_node act_logits --input_list "$work/calibration/input_list.txt" \
  --act_bitwidth 16 --use_native_input_files > converter.log 2>&1
# Match the existing Android loader's graph name and positional output ABI.
"$python" - <<'PY'
from pathlib import Path

source = Path("weather-router.cpp")
contents = source.read_text(encoding="utf-8")
action = "  VALIDATE(addNode_node_linear_99(weather_router), err);\n"
weather = "  VALIDATE(addNode_trial_logits(weather_router), err);\n"
name = '"weather_router"'
if contents.count(action) != 1 or contents.count(weather) != 1 or contents.count(name) != 2:
    raise SystemExit("The converter's graph declaration changed")
contents = contents.replace(action, "").replace(weather, weather + action)
source.write_text(contents.replace(name, '"laya_enc87_finite_qnn"'), encoding="utf-8")
PY
# Move the converter weights aside before context generation gives the deployable binary its name.
mv weather-router.bin weather-router-weights.bin
"$host_bin/qnn-model-lib-generator" -c weather-router.cpp -b weather-router-weights.bin \
  -t x86_64-linux-clang -l laya_weather_router -o model-lib > model-lib.log 2>&1
cp "$evaluation/qnn-htp-context-finite-train50-v79/"{backend,htp}-config.json ./
"$host_bin/qnn-context-binary-generator" \
  --model ./model-lib/x86_64-linux-clang/liblaya_weather_router.so \
  --backend "$sdk/lib/x86_64-linux-clang/libQnnHtp.so" --config_file ./backend-config.json \
  --output_dir . --binary_file weather-router --log_level warn > generation.log 2>&1
"$host_bin/qnn-context-binary-utility" --context_binary weather-router.bin \
  --json_file context-info.json > context-info.log 2>&1
"$python" "$evaluation/verify_sm8750_context.py" context-info.json
"$python" - <<'PY'
import json
from pathlib import Path

graph = json.loads(Path("context-info.json").read_text())["info"]["graphs"][0]["info"]
if graph["graphName"] != "laya_enc87_finite_qnn":
    raise SystemExit("The graph name does not match the Android loader")
PY
sha256sum weather-router.bin weather-router.json > SHA256SUMS
printf '%s\n' "Wrote trial bundle: $work/weather-router.bin"
