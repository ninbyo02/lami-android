#!/usr/bin/env python3
"""Export the LAMI talker with its original group-32 INT4 QAT checkpoint for an ORT pilot."""

import argparse
import importlib.util
from pathlib import Path

import torch
from qwen_tts import Qwen3TTSModel
from torchao.quantization.qat import Int8DynActInt4WeightQATQuantizer


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--qat-state", type=Path, required=True)
    parser.add_argument("--reference-exporter", type=Path, required=True, help="Existing export_main_cache.py")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists() or args.output.with_suffix(args.output.suffix + ".data").exists():
        parser.error("refusing to overwrite an existing ONNX artifact")

    torch.set_num_threads(2)
    spec = importlib.util.spec_from_file_location("lami_main_export", args.reference_exporter)
    exporter = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(exporter)
    qwen = Qwen3TTSModel.from_pretrained(
        str(args.model), local_files_only=True, device_map="cpu", dtype=torch.float32, attn_implementation="eager",
    )
    quantizer = Int8DynActInt4WeightQATQuantizer(groupsize=32)
    talker = quantizer.prepare(qwen.model.talker.model.eval())
    del qwen
    talker.load_state_dict(torch.load(args.qat_state, map_location="cpu", weights_only=True, mmap=True))
    talker = quantizer.convert(talker).eval()
    for parameter in talker.parameters():
        parameter.requires_grad_(False)
    wrapper = exporter.StatelessTalker(talker).eval()
    hidden = torch.zeros(1, 1, 1024)
    keys = torch.zeros(28, 1, 8, 256, 128)
    cosine = torch.ones(3, 1, 1, 128)
    mask = torch.full((1, 1, 1, 256), -1e9)
    mask[..., 0] = 0
    inputs = (hidden, keys, torch.zeros_like(keys), cosine, torch.zeros_like(cosine), mask, torch.tensor([0]))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with torch.no_grad():
        print("Exporting the QAT talker graph", flush=True)
        graph = torch.export.export(wrapper, inputs, strict=False)
        # ONNX lowers the quantized arithmetic to standard operators. Its
        # CPU EP does not reuse ExecuTorch's packed groupwise INT4 kernel.
        torch.onnx.export(
            graph, (), args.output, input_names=["hidden", "keys", "values", "cosine", "sine", "mask", "position"],
            output_names=["next_hidden", "next_keys", "next_values"], opset_version=18,
            dynamo=True, external_data=True, optimize=False,
        )
    print(f"Exported {args.output} and its external weights")


if __name__ == "__main__":
    main()
