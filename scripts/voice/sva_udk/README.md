# LAMI Japanese UDK base model

The LAMI model is a Japanese acoustic base model that supports the Qualcomm
SVA user-defined keyword (UDK) enrollment interface on the tested NX733J.
LAMI learns its own acoustic distributions and state transitions from speech,
then encodes them in the legacy UDK language-model format. A personalized
keyword is generated locally from five utterances through the device's
installed SVA trainer.

The model and these training tools are Apache-2.0. The speech data is CC0-1.0
[Common Voice 25.0 Japanese](https://huggingface.co/datasets/FluidInference/cv-corpus-25.0-ja),
dataset revision `365b7654cd582e20e8000921ef7b0e32caa1906a`. The expanded selection
manifest contains 2,660 training clips from 2,060 contributor groups, 64 validation
clips and 64 held-out clips from disjoint contributor groups. A further evaluation
set contains recordings from 70 additional contributors. These are custom splits
of the published corpus mirror. The original selection is retained to reproduce
the initial training and augmentation stage.
The corpus directory and recordings are not required in the Android build.
Only the independent base model and its integrity/provenance manifest are
shipped. No Qualcomm base-model weights are used in the training.

The optional DSP backend and the feature-extraction tool call the existing
Qualcomm runtime on the device. The feature extractor uses the 39-dimensional
UDK front end exposed by the tested firmware's
`liblistensoundmodel2.qti.so`. Its ABI is device-dependent. The training
procedures and parameters can be inspected and changed under the project's
license. General firmware compatibility and recognition parity across arbitrary
phrases and speakers require additional validation.

## Reproduce the training

Use Python with NumPy and scikit-learn, FFmpeg, the Android NDK, ADB, and a
compatible test device with the installed SVA runtime. The evaluated training
environment used NumPy 2.5.3 and scikit-learn 1.9.1.

Download the selected CC0 recordings into an independent working directory.
Set `ANDROID_SERIAL` to the target test device and `ANDROID_NDK_HOME` to
the Android NDK root. The feature extractor handles only the downloaded
public corpus. The following command requires the Hugging Face `hf` CLI.

```bash
SOURCE="$(pwd)/scripts/voice/sva_udk"
WORK="$(mktemp -d)"
mkdir -p "$WORK/corpus" "$WORK/results"
cp "$SOURCE/corpus-selection.json" "$WORK/corpus/"
cp "$SOURCE/expanded-corpus-selection.json" "$WORK/corpus/"

python3 - "$WORK" <<'PY'
import json
from pathlib import Path
import subprocess
import sys

corpus = Path(sys.argv[1]) / "corpus"
selection = json.loads((corpus / "expanded-corpus-selection.json").read_text())
files = selection["train"] + selection["validation"] + selection["holdout"]
for start in range(0, len(files), 300):
    subprocess.run([
        "hf", "download", "FluidInference/cv-corpus-25.0-ja",
        *files[start:start + 300],
        "--repo-type", "dataset",
        "--revision", "365b7654cd582e20e8000921ef7b0e32caa1906a",
        "--local-dir", str(corpus),
    ], check=True)
PY

"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android34-clang++" \
  -std=c++17 -O2 -static-libstdc++ "$SOURCE/feature_probe.cpp" -ldl \
  -o "$WORK/feature_probe"

python3 "$SOURCE/extract_corpus.py" --root "$WORK" --serial "$ANDROID_SERIAL" \
  --output-name features-expanded.npz
python3 "$SOURCE/augment_corpus.py" --root "$WORK" --serial "$ANDROID_SERIAL"
python3 "$SOURCE/extract_corpus.py" --root "$WORK" --serial "$ANDROID_SERIAL" \
  --selection expanded-corpus-selection.json --offset 960 \
  --base-features features-robust.npz --output-name features-expanded-v2.npz
python3 "$SOURCE/augment_corpus.py" --root "$WORK" --serial "$ANDROID_SERIAL" \
  --selection expanded-corpus-selection.json --base-features features-expanded-v2.npz \
  --count 800 --seed 4091 --snr-min 6 --snr-max 28 --gain-jitter
```

The two augmentation steps add room reflections, changes in speaking rate,
speech or generated background noise, and gain variation to 1,280 training
utterances. They use the training split exclusively. The diagonal Gaussian
state estimates are refined using maximum-likelihood assignments, with a
variance floor learned from the corpus. The selected model's state count, likelihood
scales, transition constraints, file checksum, and other parameters are in
[`lami-udk-ja.json`](../../../app/src/main/assets/sva/lami-udk-ja.json).

The generated file contains the independently fitted diagonal Gaussian banks
and a finite-state transition graph. After completing the feature extraction
and augmentation, train with the options from the manifest. The shipped
384-state configuration uses the following command:

```bash
OMP_NUM_THREADS=2 OPENBLAS_NUM_THREADS=2 python3 "$SOURCE/train_model.py" \
  --features "$WORK/results/features-robust.npz" \
  --output "$WORK/results/lami-udk-ja.lm" \
  --states 384 --refine-iterations 2 --background 16 --background-samples 150000 \
  --silence-floor .2 --silence-chain --speech-scale 1.25 --penalty .5 --max-arcs 64
```

Use the manifest's exact parameters for the shipped artifact. Floating-point
implementations, worker counts, and library versions can affect the generated bytes.
The feature archive checksum and worker count are recorded with the model. The
runtime accepts the independently trained artifact whose SHA-256 digest
matches the integrity file packaged in the signed APK; update that file along
with the asset for a deliberate new model release and validate it on hardware.

## Validation

LAMI uses the on-device SVA trainer to generate a personalized first-stage
model, and only saves a new enrollment after its Sound Trigger HAL load
succeeds. The existing Japanese KWS/ASR confirmation, command handoff,
vibration, CPU fallback, encrypted recordings and prior-enrollment rollback
continue to apply to the personalized model.
