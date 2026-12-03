#!/usr/bin/env python3
"""Export a fixed-16 Qwen3-TTS decoder with selectable CPU operator exclusions."""

import argparse
from importlib import resources
import json
import math
from pathlib import Path
import tempfile
from types import MethodType

import torch
from executorch.backends.vulkan import serialization
from executorch.backends.vulkan.partitioner.vulkan_partitioner import VulkanPartitioner
from executorch.backends.vulkan.serialization import vulkan_graph_serialize
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner
from executorch.exir import to_edge_transform_and_lower
from executorch.exir._serialize._dataclass import _DataclassEncoder
from executorch.exir._serialize._flatbuffer import _flatc_compile
from executorch.exir.dialects._ops import ops as exir_ops
from qwen_tts.core.tokenizer_12hz.modeling_qwen3_tts_tokenizer_v2 import (
    Qwen3TTSTokenizerV2CausalConvNet,
    Qwen3TTSTokenizerV2Model,
)

from export_qwen3_tts_onnx_decoder import integer_padding


def quote_nonfinite(value):
    if isinstance(value, float) and not math.isfinite(value):
        return "nan" if math.isnan(value) else ("-inf" if value < 0 else "inf")
    if isinstance(value, dict):
        return {name: quote_nonfinite(item) for name, item in value.items()}
    if isinstance(value, list):
        return [quote_nonfinite(item) for item in value]
    return value


def serialize_graph(graph) -> bytes:
    # ExecuTorch 1.4's JSON encoder emits invalid bare nonfinite union scalars.
    # FlatBuffers quoted float syntax retains the original IEEE values.
    values = quote_nonfinite(json.loads(json.dumps(graph, cls=_DataclassEncoder)))
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        schema = root / "schema.fbs"
        schema.write_bytes(resources.files(serialization).joinpath("schema.fbs").read_bytes())
        source = root / "schema.json"
        source.write_text(json.dumps(values, allow_nan=False), encoding="utf-8")
        _flatc_compile(directory, str(schema), str(source))
        return (root / "schema.bin").read_bytes()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tokenizer", type=Path, required=True, help="Local Qwen3-TTS speech_tokenizer directory")
    parser.add_argument("--cpu-scalar-comparisons", action="store_true",
                        help="Keep scalar comparisons and logical-not on CPU when the Vulkan runtime lacks them")
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True)
    torch.set_num_threads(2)
    tokenizer = Qwen3TTSTokenizerV2Model.from_pretrained(
        str(args.tokenizer), local_files_only=True, dtype=torch.float32, attn_implementation="eager",
    )
    decoder = tokenizer.decoder.eval()
    del tokenizer
    for layer in decoder.modules():
        if isinstance(layer, Qwen3TTSTokenizerV2CausalConvNet):
            layer._get_extra_padding_for_conv1d = MethodType(integer_padding, layer)
    with torch.no_grad():
        exported = torch.export.export(decoder, (torch.zeros((1, 16, 16), dtype=torch.int64),), strict=False)
    aten = exir_ops.edge.aten
    cpu_operators = [aten.embedding.default]
    if args.cpu_scalar_comparisons:
        cpu_operators.extend([aten.ne.Scalar, aten.lt.Scalar, aten.le.Scalar, aten.ge.Scalar,
                              aten.gt.Scalar, aten.logical_not.default])
    original_serializer = vulkan_graph_serialize.convert_to_flatbuffer
    vulkan_graph_serialize.convert_to_flatbuffer = serialize_graph
    try:
        lowered = to_edge_transform_and_lower(exported, partitioner=[
            VulkanPartitioner(operator_blocklist=cpu_operators),
            XnnpackPartitioner(),
        ])
    finally:
        vulkan_graph_serialize.convert_to_flatbuffer = original_serializer
    graph = lowered.exported_program().graph_module
    delegates = [child.backend_id for child in graph.modules() if hasattr(child, "backend_id")]
    if "VulkanBackend" not in delegates:
        raise RuntimeError("Expected a Vulkan partition after excluding codec embedding")
    (args.output_dir / "delegates.json").write_text(json.dumps(delegates, indent=2) + "\n", encoding="utf-8")
    model = args.output_dir / "speech-decoder-fixed16-vulkan-embedding-cpu.pte"
    model.write_bytes(lowered.to_executorch().buffer)
    print(f"Exported {model} ({model.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
