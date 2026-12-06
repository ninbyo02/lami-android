#!/usr/bin/env python3
"""Prepare Qwen Talker signatures for GPU delegation."""

import argparse
import copy
import hashlib
import mmap
from pathlib import Path
from tempfile import TemporaryDirectory

from ai_edge_litert import schema_py_generated as schema
import flatbuffers
import numpy as np


def rewrite_talker(model):
    signatures = {signature.signatureKey: signature.subgraphIndex for signature in model.signatureDefs}
    if len(model.signatureDefs) != 2 or signatures != {b"prefill_32": 0, b"decode": 1}:
        raise ValueError("Expected Qwen Talker prefill_32 and decode signatures")
    removed = set()
    primitive_ops = {schema.BuiltinOperator.ADD, schema.BuiltinOperator.MEAN, schema.BuiltinOperator.MUL,
                     schema.BuiltinOperator.RESHAPE, schema.BuiltinOperator.RSQRT}
    for graph in model.subgraphs[:2]:
        operators = []
        for op in graph.operators:
            code = model.operatorCodes[op.opcodeIndex].builtinCode
            if code in primitive_ops or code in (
                    schema.BuiltinOperator.BATCH_MATMUL, schema.BuiltinOperator.CAST, schema.BuiltinOperator.CONCATENATION,
                    schema.BuiltinOperator.COS, schema.BuiltinOperator.DYNAMIC_UPDATE_SLICE,
                    schema.BuiltinOperator.FULLY_CONNECTED, schema.BuiltinOperator.LOGISTIC, schema.BuiltinOperator.PACK,
                    schema.BuiltinOperator.SIN, schema.BuiltinOperator.SLICE, schema.BuiltinOperator.SOFTMAX,
                    schema.BuiltinOperator.TRANSPOSE, schema.BuiltinOperator.DEQUANTIZE):
                operators.append(op)
                continue
            if code != schema.BuiltinOperator.STABLEHLO_COMPOSITE or op.builtinOptions2.name != b"odml.rms_norm":
                raise ValueError(f"Unexpected Talker operator code {code}")
            index = op.builtinOptions2.decompositionSubgraphIndex
            if index < 2 or index >= len(model.subgraphs):
                raise ValueError("Invalid RMSNorm decomposition index")
            norm = model.subgraphs[index]
            removed.add(index)
            if (len(op.inputs) != 2 or len(op.outputs) != 1 or len(norm.inputs) != 2 or len(norm.outputs) != 1
                    or any(model.operatorCodes[part.opcodeIndex].builtinCode not in primitive_ops for part in norm.operators)):
                raise ValueError("Unexpected RMSNorm decomposition")
            tensor_map = dict(zip(norm.inputs, op.inputs, strict=True))
            tensor_map.update(zip(norm.outputs, op.outputs, strict=True))
            for idx, tensor in enumerate(norm.tensors):
                if idx not in tensor_map:
                    tensor_map[idx] = len(graph.tensors)
                    graph.tensors.append(tensor)
            for part in norm.operators:
                expanded = copy.copy(part)
                expanded.inputs = np.asarray([tensor_map[idx] for idx in part.inputs], np.int32)
                expanded.outputs = np.asarray([tensor_map[idx] for idx in part.outputs], np.int32)
                operators.append(expanded)
        graph.operators = operators
    if removed != set(range(2, len(model.subgraphs))):
        raise ValueError("Unexpected subgraphs outside the RMSNorm decompositions")
    model.subgraphs = model.subgraphs[:2]
    return len(removed)


def keep_decode_signature(model):
    signature = next(item for item in model.signatureDefs if item.signatureKey == b"decode")
    graph = model.subgraphs[signature.subgraphIndex]
    caches = {f"kv_cache_{kind}_{layer}".encode() for kind in ("k", "v") for layer in range(28)}
    for bindings, indices, names in (
        (signature.inputs, graph.inputs, caches | {b"embeddings", b"input_pos", b"mask"}),
        (signature.outputs, graph.outputs, caches | {b"logits"}),
    ):
        if (len(bindings) != len(names) or {item.name for item in bindings} != names
                or {item.tensorIndex for item in bindings} != set(indices)):
            raise ValueError("Unexpected Talker decode signature bindings")
    # rewrite_talker has already rejected operators that can reference another subgraph.
    signature.subgraphIndex = 0
    model.signatureDefs = [signature]
    model.subgraphs = [graph]


def serialize(model):
    builder = flatbuffers.Builder()
    builder.Finish(model.Pack(builder), file_identifier=b"TFL3")
    return memoryview(builder.Bytes)[builder.Head():]


def verify_decode_model(output, packed, external_weights, external_offset):
    with output.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as result:
        model = schema.Model.GetRootAsModel(result)
        if (model.SubgraphsLength() != 1 or model.SignatureDefsLength() != 1
                or model.SignatureDefs(0).SignatureKey() != b"decode"
                or model.SignatureDefs(0).SubgraphIndex() != 0
                or memoryview(result)[:len(packed)] != packed):
            raise ValueError("Decode-only Talker FlatBuffer verification failed")
        if external_weights is not None and (
                hashlib.sha256(memoryview(result)[external_offset:]).digest()
                != hashlib.sha256(external_weights).digest()):
            raise ValueError("Decode-only Talker external weights verification failed")


def write_model(mapping, output, decode_only):
    model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(mapping))
    inlined = rewrite_talker(model)
    if decode_only:
        keep_decode_signature(model)
    # Keep buffer indices and the original external weight bytes for every retained tensor.
    external = [item for item in model.buffers if item.offset or item.size]
    if any(item.offset <= 0 or item.size <= 0 or item.offset + item.size > len(mapping) for item in external):
        raise ValueError("Invalid external Talker weight bounds")
    packed = serialize(model)
    weights = None
    offset = 0
    if external:
        start = min(item.offset for item in external)
        delta = max(0, (len(packed) - start + 63) // 64 * 64)
        if delta:
            for item in external:
                item.offset += delta
            packed = serialize(model)
        offset = start + delta
        if len(packed) > offset:
            raise ValueError("FlatBuffer would overlap external weights")
        weights = memoryview(mapping)[start:]
    try:
        stream = output.open("xb")
        try:
            with stream:
                stream.write(packed)
                if weights is not None:
                    stream.seek(offset)
                    stream.write(weights)
            if decode_only:
                verify_decode_model(output, packed, weights, offset)
        except (OSError, ValueError):
            output.unlink()
            raise
    finally:
        if weights is not None:
            weights.release()
    return inlined


def convert(source, output, decode_only=False):
    with source.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        return write_model(mapping, output, decode_only)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--fp16-weights", action="store_true",
                        help="Store fully connected weights in FP16, preserving FP32 inputs and activations")
    parser.add_argument("--decode-only", action="store_true",
                        help="Remove the unused prefill graph for the single-step Android Talker runtime")
    args = parser.parse_args()
    if args.output.exists() or not args.source.is_file():
        parser.error("Pass an existing Talker model and a new output file")
    if args.fp16_weights:
        from ai_edge_quantizer import qtyping, quantizer

        with TemporaryDirectory(dir=args.output.parent) as directory:
            intermediate = Path(directory) / "fp16.tflite"
            casting = quantizer.Quantizer(args.source)
            casting.add_weight_only_config(".*", "FULLY_CONNECTED", 16,
                                           granularity=qtyping.QuantGranularity.TENSORWISE,
                                           algorithm_key=quantizer.AlgorithmName.FLOAT_CASTING)
            casting.quantize(serialize_to_path=intermediate)
            count = convert(intermediate, args.output, args.decode_only)
    else:
        count = convert(args.source, args.output, args.decode_only)
    print(f"Inlined {count} RMSNorm decompositions")
    with args.output.open("rb") as stream:
        print(f"{hashlib.file_digest(stream, 'sha256').hexdigest()}  {args.output}")


if __name__ == "__main__":
    main()
