#!/usr/bin/env python3
"""Export trained Qwen3-TTS speech components through the upstream LiteRT Torch exporter."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil

from litert_torch.generative.export_hf.core.exportable_module_config import ExportableModuleConfig
from litert_torch.generative.export_hf.model_ext.qwen3_tts.patch import qwen3_tts_litert_patch
from litert_torch.generative.export_hf.model_ext.qwen3_tts.qwen3_tts import Qwen3Tts
import torch


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True, help="Local Hugging Face Qwen3-TTS checkpoint directory")
    parser.add_argument("--output", type=Path, required=True, help="New output directory")
    parser.add_argument("--component", choices=("codec", "talker", "mtp"), required=True)
    parser.add_argument("--talker-precision", choices=("int4", "fp32"), default="int4")
    parser.add_argument("--threads", type=int, default=4)
    args = parser.parse_args()
    checkpoint = args.model / "model.safetensors"
    tokenizer = args.model / "speech_tokenizer" / "model.safetensors"
    if args.threads < 1 or args.output.exists() or not checkpoint.is_file():
        parser.error("Expected positive thread count, new output directory and local Qwen3-TTS checkpoint")
    if args.component == "codec" and not tokenizer.is_file():
        parser.error("Expected local speech tokenizer checkpoint for codec export")
    args.output.mkdir(parents=True)
    torch.set_num_threads(args.threads)
    model = Qwen3Tts(str(args.model))
    if args.component == "codec":
        artifact = model.export_codec_decoder(str(args.output))
    else:
        config = ExportableModuleConfig(
            model=str(args.model), output_dir=str(args.output), work_dir=str(args.output),
            cache_length=256, prefill_lengths=[32], externalize_embedder=True,
            quantization_recipe="BOCTAV4" if args.talker_precision == "int4" else None,
            bundle_litert_lm=False, use_jinja_template=False,
        )
        with qwen3_tts_litert_patch():
            artifact = (model.export_talker(str(args.output), config) if args.component == "talker"
                        else model.export_mtp(str(args.output)))
        if args.component == "talker" and args.talker_precision == "fp32":
            # The outer helper can select the default quantized file even with
            # recipe None. Its stock exporter retains the unquantized graph.
            unquantized = args.output / "talker_export" / "model.tflite"
            artifact = args.output / "talker_fp32.tflite"
            shutil.copyfile(unquantized, artifact)
    if not artifact or not Path(artifact).is_file():
        raise RuntimeError("LiteRT exporter did not produce a model")
    artifact = Path(artifact)
    source = tokenizer if args.component == "codec" else checkpoint
    report = {
        "component": args.component, "artifact": str(artifact), "bytes": artifact.stat().st_size,
        "artifact_sha256": sha256(artifact), "source": str(source), "source_sha256": sha256(source),
    }
    (args.output / "export.json").write_text(json.dumps(report, indent=2) + "\n")
    print(json.dumps(report), flush=True)


if __name__ == "__main__":
    main()
