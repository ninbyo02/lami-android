# Laya-LAMI v2 tokenizer

Android uses Hugging Face `tokenizers` 0.23.2 through Rust JNI. The imported `tokenizer.json` is the original Laya-LAMI v2 mmBERT tokenizer. Its SHA-256 is `609d8f4c067cd3950f88594c5a802616cea245823836ef5848ee4fc40aab5b6f`. The APK includes the JNI library and the five-choice question prefix. The 33 MB tokenizer remains in the app-private model directory.

Build the arm64 Android library into the JNI directory passed to the trial APK build.

```bash
tools/laya-tokenizer/build-android.sh artifacts/laya-tokenizer-native
```

Use the checkpoint's Python environment to regenerate the prefix and parity vectors. The Kotlin check uses the same tokenizer bridge compiled for the Linux host.

```bash
laya="$HOME/project/laya-lami-train"
checkpoint="$laya/releases/laya-lami-v2"
python="$laya/lami-v0/.venv/bin/python"
sources=app/src/main/java/io/github/ninbyo02/lami/laya
out=artifacts/laya-tokenizer-native/parity
mkdir -p "$out"
"$python" tools/laya-tokenizer/generate-reference.py "$checkpoint" \
  | cmp - "$sources/LayaRouteV2Prefix.kt"
"$python" tools/laya-tokenizer/generate-reference.py "$checkpoint" \
  --sealed "$laya/sealed-final/sealed1000.jsonl" > "$out/reference.tsv"
cargo build --locked --release --manifest-path tools/laya-tokenizer/Cargo.toml \
  --target x86_64-unknown-linux-gnu --target-dir build/laya-tokenizer
kotlinc "$sources/LayaTokenizer.kt" "$sources/LayaRouteV2Prefix.kt" \
  tools/laya-tokenizer/CheckParity.kt -include-runtime -d "$out/parity.jar"
java -Djava.library.path="$PWD/build/laya-tokenizer/x86_64-unknown-linux-gnu/release" \
  -jar "$out/parity.jar" "$checkpoint/tokenizer/tokenizer.json" "$out/reference.tsv"
```

All four input tensors matched Python for the sealed 1,000 requests and seven extra requests covering lighting commands, Unicode and whitespace. The check also covers over-length and blank requests and use after close. The verified graph accepts 256 tokens total, leaving 92 tokens for request text after the fixed question prefix and separator.
