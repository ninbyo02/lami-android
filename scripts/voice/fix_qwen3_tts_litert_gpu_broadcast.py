#!/usr/bin/env python3
"""Preserve the batch axis of the Qwen3-TTS decoder's layer-scale inputs."""

import argparse
from collections import Counter
import hashlib
import mmap
from pathlib import Path

from ai_edge_litert import schema_py_generated as schema
import flatbuffers
import numpy as np


def rewrite_decoder(model):
    if len(model.subgraphs) != 1 or len(model.signatureDefs) != 1:
        raise ValueError("Expected one Qwen waveform decoder graph and signature")
    graph = model.subgraphs[0]
    if len(graph.inputs) != 1 or len(graph.outputs) != 1:
        raise ValueError("Expected one codes input and one PCM output")
    codes = graph.tensors[graph.inputs[0]]
    pcm = graph.tensors[graph.outputs[0]]
    if (len(codes.shape) != 3 or tuple(codes.shape[:2]) != (1, 16) or codes.type != schema.TensorType.INT32
            or tuple(pcm.shape) != (1, 1, codes.shape[2] * 1920) or pcm.type != schema.TensorType.FLOAT32):
        raise ValueError("Unexpected Qwen waveform decoder tensor contract")

    op_types = [model.operatorCodes[op.opcodeIndex].builtinCode for op in graph.operators]
    consumers = Counter(int(tensor) for op in graph.operators for tensor in op.inputs if tensor >= 0)
    matches = []
    for index, (fc, mul) in enumerate(zip(graph.operators, graph.operators[1:])):
        if op_types[index:index + 2] != [schema.BuiltinOperator.FULLY_CONNECTED, schema.BuiltinOperator.MUL]:
            continue
        if (fc.builtinOptions.keepNumDims or len(fc.outputs) != 1 or len(mul.inputs) != 2
                or len(mul.outputs) != 1 or fc.outputs[0] != mul.inputs[0] or consumers[fc.outputs[0]] != 1):
            continue
        fc_input = graph.tensors[fc.inputs[0]]
        fc_out = graph.tensors[fc.outputs[0]]
        layer_scale = graph.tensors[mul.inputs[1]]
        mul_out = graph.tensors[mul.outputs[0]]
        if (len(fc_out.shape) != 2 or len(fc_input.shape) != 3
                or tuple(fc_input.shape[:2]) != (1, fc_out.shape[0])
                or tuple(layer_scale.shape) != (1, 1, fc_out.shape[1])
                or tuple(mul_out.shape) != (1, *fc_out.shape)
                or any(t.type != schema.TensorType.FLOAT32 for t in (fc_input, fc_out, layer_scale, mul_out))
                or model.buffers[layer_scale.buffer].data is None):
            continue
        if fc_out.shapeSignature is not None and tuple(fc_out.shapeSignature) != tuple(fc_out.shape):
            raise ValueError("Expected a static layer-scale tensor shape")
        matches.append((index, fc, fc_out, mul_out))
    if len(matches) != 2:
        raise ValueError(f"Expected two rank-changing layer-scale multiplications, found {len(matches)}")
    for index, fc, fc_out, mul_out in matches:
        fc_out.shape = mul_out.shape.copy()
        if fc_out.shapeSignature is not None:
            fc_out.shapeSignature = np.array(mul_out.shape, dtype=np.int32)
        fc.builtinOptions.keepNumDims = True
        print(f"FULLY_CONNECTED #{index}: preserve output shape {tuple(int(value) for value in fc_out.shape)}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.output.exists() or not args.source.is_file():
        parser.error("Pass an existing source decoder and a new output file")
    with args.source.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(mapping))
        rewrite_decoder(model)
        builder = flatbuffers.Builder(args.source.stat().st_size + 4096)
        builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
        del model
        with args.output.open("xb") as output:
            output.write(memoryview(builder.Bytes)[builder.Head():])
    with args.output.open("rb") as output:
        print(f"{hashlib.file_digest(output, 'sha256').hexdigest()}  {args.output}")


if __name__ == "__main__":
    main()
