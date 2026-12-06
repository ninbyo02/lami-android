#!/usr/bin/env python3
"""Export the LAMI Qwen3-TTS 12 Hz waveform decoder as an experimental ONNX model."""

import argparse
from pathlib import Path
from types import MethodType

import torch
from qwen_tts.core.tokenizer_12hz.modeling_qwen3_tts_tokenizer_v2 import (
    Qwen3TTSTokenizerV2CausalConvNet,
    Qwen3TTSTokenizerV2Model,
)


def integer_padding(layer, hidden):
    length = hidden.shape[-1]
    return ((length + layer.stride - 1) // layer.stride) * layer.stride - length


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tokenizer", type=Path, required=True, help="Local speech_tokenizer checkpoint directory")
    parser.add_argument("--output", type=Path, required=True, help="New ONNX output path")
    parser.add_argument("--fixed-frames", type=int, help="Use a static input shape for backend feasibility tests")
    args = parser.parse_args()
    if not (args.tokenizer / "model.safetensors").is_file():
        parser.error("--tokenizer must contain model.safetensors")
    if args.output.exists() or args.output.with_suffix(args.output.suffix + ".data").exists():
        parser.error("refusing to overwrite an existing ONNX artifact")
    if args.fixed_frames is not None and not 2 <= args.fixed_frames <= 256:
        parser.error("--fixed-frames must be in 2..256")

    torch.set_num_threads(2)
    tokenizer = Qwen3TTSTokenizerV2Model.from_pretrained(
        str(args.tokenizer), local_files_only=True, dtype=torch.float32, attn_implementation="eager",
    )
    decoder = tokenizer.decoder.eval()
    del tokenizer
    # The integrated ExecuTorch export uses this equivalent integer padding formula.
    for layer in decoder.modules():
        if isinstance(layer, Qwen3TTSTokenizerV2CausalConvNet):
            layer._get_extra_padding_for_conv1d = MethodType(integer_padding, layer)

    codes = torch.zeros((1, 16, args.fixed_frames or 32), dtype=torch.int64)
    shapes = ({2: torch.export.Dim("frames", min=2, max=256)},) if args.fixed_frames is None else None
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with torch.no_grad():
        graph = torch.export.export(
            decoder, (codes,), dynamic_shapes=shapes, strict=False,
        )
        torch.onnx.export(
            graph, (), args.output, input_names=["codes"], output_names=["pcm"],
            opset_version=18, dynamo=True, external_data=False,
        )
    print(f"Exported {args.output} ({args.output.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
