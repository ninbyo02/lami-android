#!/usr/bin/env python3
"""Audit the static8 FP32 stateful LiteRT ABI and fix exactly two layer-scale broadcasts.

No inference. Only FC keepNumDims and its two output shapes are changed; the
source remains immutable and all serialized buffers must retain their digest.
"""
from __future__ import annotations
import argparse
from collections import Counter
import gc
import hashlib
import json
import mmap
from pathlib import Path
import time

from ai_edge_litert import schema_py_generated as schema
import flatbuffers
import numpy as np

INPUTS = [
    ('codes', (1, 16, 8), schema.TensorType.INT32),
    ('keys', (8, 16, 71, 64), schema.TensorType.FLOAT32),
    ('values', (8, 16, 71, 64), schema.TensorType.FLOAT32),
    ('hist', (132352,), schema.TensorType.FLOAT32),
    ('tails', (9120,), schema.TensorType.FLOAT32),
    ('cosine', (1, 1, 8, 64), schema.TensorType.FLOAT32),
    ('sine', (1, 1, 8, 64), schema.TensorType.FLOAT32),
    ('attention_mask', (1, 1, 8, 79), schema.TensorType.FLOAT32),
]
OUTPUTS = [
    ('pcm', (1, 1, 15360), schema.TensorType.FLOAT32),
    ('new_keys', (8, 16, 71, 64), schema.TensorType.FLOAT32),
    ('new_values', (8, 16, 71, 64), schema.TensorType.FLOAT32),
    ('new_hist', (132352,), schema.TensorType.FLOAT32),
    ('new_tails', (9120,), schema.TensorType.FLOAT32),
]

def enum_names(cls):
    return {value: name for name, value in vars(cls).items() if isinstance(value, int) and not name.startswith('_')}

DTYPES, OPERATORS = enum_names(schema.TensorType), enum_names(schema.BuiltinOperator)

def text(value):
    return value.decode('utf-8', errors='strict') if isinstance(value, bytes) else (value or '')

def shape(tensor):
    return tuple(int(value) for value in tensor.shape) if tensor.shape is not None else ()

def signature_shape(tensor):
    return [int(value) for value in tensor.shapeSignature] if tensor.shapeSignature is not None else None

def opcode(model, op):
    code = model.operatorCodes[op.opcodeIndex]
    number = max(int(code.builtinCode), int(code.deprecatedBuiltinCode))
    return number, OPERATORS.get(number, f'UNKNOWN_{number}'), text(code.customCode)

def tensor_record(graph, index):
    tensor = graph.tensors[int(index)]
    return {'tensor_index': int(index), 'tensor_name': text(tensor.name), 'shape': list(shape(tensor)),
            'shape_signature': signature_shape(tensor), 'dtype': DTYPES.get(tensor.type, str(tensor.type)),
            'buffer_index': int(tensor.buffer)}

def validate_contract(model):
    if len(model.subgraphs) != 1 or len(model.signatureDefs) != 1:
        raise ValueError('Expected exactly one subgraph and one signature')
    graph, signature = model.subgraphs[0], model.signatureDefs[0]
    if signature.subgraphIndex != 0 or text(signature.signatureKey) != 'serving_default':
        raise ValueError('Expected serving_default for subgraph0')
    for direction, expected, indices, mappings in (
        ('input', INPUTS, graph.inputs, signature.inputs),
        ('output', OUTPUTS, graph.outputs, signature.outputs),
    ):
        if len(indices) != len(expected) or len(mappings) != len(expected):
            raise ValueError(f'Unexpected {direction} count')
        mapping = {text(entry.name): int(entry.tensorIndex) for entry in mappings}
        names = [f'args_{i}' if direction == 'input' else f'output_{i}' for i in range(len(expected))]
        if len(mapping) != len(expected) or set(mapping) != set(names):
            raise ValueError(f'Unexpected or ambiguous {direction} signature names: {mapping}')
        for ordinal, ((semantic, dimensions, dtype), index, name) in enumerate(zip(expected, indices, names)):
            if mapping[name] != int(index):
                raise ValueError(f'{direction} signature/graph order differs for {name}')
            tensor = graph.tensors[int(index)]
            if shape(tensor) != dimensions or tensor.type != dtype:
                raise ValueError(f'Unexpected {direction} {ordinal}/{semantic}: {tensor_record(graph, index)}')
            dimensions_signature = signature_shape(tensor)
            if dimensions_signature is not None and dimensions_signature != list(dimensions):
                raise ValueError(f'Dynamic or incompatible {direction} signature: {semantic}')
    return graph, signature

def audit(model):
    graph, signature = validate_contract(model)
    operator_counts, dtype_counts, constant_dtypes, ranks = Counter(), Counter(), Counter(), Counter()
    custom, quantized, dynamic, high_rank, floating_types = [], [], [], [], set()
    for index, op in enumerate(graph.operators):
        number, name, custom_name = opcode(model, op)
        operator_counts[name] += 1
        if number == schema.BuiltinOperator.CUSTOM:
            custom.append({'operator_index': index, 'custom_code': custom_name, 'flex': custom_name.startswith('Flex')})
    for index, tensor in enumerate(graph.tensors):
        dtype = DTYPES.get(tensor.type, str(tensor.type))
        dtype_counts[dtype] += 1
        ranks[len(shape(tensor))] += 1
        if 'FLOAT' in dtype:
            floating_types.add(dtype)
        data = model.buffers[tensor.buffer].data
        if data is not None and len(data):
            constant_dtypes[dtype] += 1
        quantization = tensor.quantization
        if quantization is not None and quantization.scale is not None and len(quantization.scale):
            quantized.append(index)
        dimensions_signature = signature_shape(tensor)
        if dimensions_signature is not None and any(value < 0 for value in dimensions_signature):
            dynamic.append(tensor_record(graph, index))
        if len(shape(tensor)) > 4:
            high_rank.append(tensor_record(graph, index))
    interface = {}
    for name, expected, indices, mappings in (
        ('inputs', INPUTS, graph.inputs, signature.inputs),
        ('outputs', OUTPUTS, graph.outputs, signature.outputs),
    ):
        mapping = {int(entry.tensorIndex): text(entry.name) for entry in mappings}
        interface[name] = [tensor_record(graph, index) | {'ordinal': ordinal, 'semantic': expected[ordinal][0],
                           'signature_name': mapping[int(index)]} for ordinal, index in enumerate(indices)]
    return {'schema_version': int(model.version), 'subgraphs': len(model.subgraphs),
        'signature': text(signature.signatureKey), **interface,
        'operator_count': len(graph.operators), 'operators': dict(sorted(operator_counts.items())),
        'custom_operators': custom, 'flex_operator_count': sum(item['flex'] for item in custom),
        'tensor_count': len(graph.tensors), 'tensor_dtypes': dict(sorted(dtype_counts.items())),
        'constant_tensor_dtypes': dict(sorted(constant_dtypes.items())),
        'floating_dtypes': sorted(floating_types), 'quantized_tensor_indices': quantized,
        'tensor_rank_counts': {str(key): value for key, value in sorted(ranks.items())},
        'rank_above_four': high_rank, 'dynamic_shape_tensors': dynamic}

def buffers_digest(model):
    result = hashlib.sha256()
    for index, buffer in enumerate(model.buffers):
        data = buffer.data
        length = len(data) if data is not None else 0
        result.update(index.to_bytes(8, 'little'))
        result.update(length.to_bytes(8, 'little'))
        if length:
            result.update(memoryview(data))
    return result.hexdigest()

def find_patterns(model):
    graph, _ = validate_contract(model)
    consumers = Counter(int(index) for op in graph.operators for index in op.inputs if index >= 0)
    matches = []
    for index, (fc, mul) in enumerate(zip(graph.operators, graph.operators[1:])):
        if (opcode(model, fc)[0], opcode(model, mul)[0]) != (schema.BuiltinOperator.FULLY_CONNECTED, schema.BuiltinOperator.MUL):
            continue
        if (fc.builtinOptions is None or fc.builtinOptions.keepNumDims or len(fc.inputs) != 3 or
                len(fc.outputs) != 1 or len(mul.inputs) != 2 or len(mul.outputs) != 1 or
                fc.outputs[0] != mul.inputs[0] or consumers[int(fc.outputs[0])] != 1):
            continue
        incoming = graph.tensors[int(fc.inputs[0])]
        weight = graph.tensors[int(fc.inputs[1])]
        bias = graph.tensors[int(fc.inputs[2])]
        outgoing = graph.tensors[int(fc.outputs[0])]
        scale = graph.tensors[int(mul.inputs[1])]
        product = graph.tensors[int(mul.outputs[0])]
        dimensions = shape(outgoing)
        if (dimensions not in ((16, 1024), (32, 1024)) or shape(incoming) != (1, dimensions[0], 4096) or
                shape(weight) != (1024, 4096) or shape(bias) != (1024,) or
                shape(scale) != (1, 1, 1024) or shape(product) != (1, *dimensions) or
                any(tensor.type != schema.TensorType.FLOAT32 for tensor in (incoming, weight, bias, outgoing, scale, product))):
            continue
        scale_data = model.buffers[scale.buffer].data
        if scale_data is None or len(scale_data) != 1024 * 4:
            raise ValueError('Expected a constant FP32 layer scale')
        dimensions_signature = signature_shape(outgoing)
        if dimensions_signature is not None and dimensions_signature != list(dimensions):
            raise ValueError('Expected static FC output shape signature')
        matches.append((index, fc, outgoing, product))
    return matches

def correct(model):
    matches = find_patterns(model)
    if len(matches) != 2 or sorted(shape(match[2])[0] for match in matches) != [16, 32]:
        raise ValueError(f'Expected exactly two known layer-scale broadcasts at lengths16/32; found {len(matches)}')
    changes = []
    for index, fc, outgoing, product in matches:
        changes.append({'fc_operator_index': index, 'mul_operator_index': index + 1,
            'output_tensor_index': int(fc.outputs[0]), 'output_tensor_name': text(outgoing.name),
            'old_shape': list(shape(outgoing)), 'new_shape': list(shape(product)),
            'keep_num_dims_before': False, 'keep_num_dims_after': True})
        outgoing.shape = product.shape.copy()
        if outgoing.shapeSignature is not None:
            outgoing.shapeSignature = np.asarray(product.shape, dtype=np.int32).copy()
        fc.builtinOptions.keepNumDims = True
    if find_patterns(model):
        raise ValueError('Uncorrected layer-scale broadcast remains')
    return changes

def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--report', type=Path)
    parser.add_argument('--source-sha256')
    args = parser.parse_args()
    report_path = args.report or args.output.with_suffix('.audit.json')
    if not args.source.is_file() or args.output.exists() or report_path.exists():
        parser.error('Source must exist; output and audit report must both be new paths')
    if args.output.resolve() == report_path.resolve() or not args.output.parent.is_dir() or not report_path.parent.is_dir():
        parser.error('Distinct output/report paths and existing destination directories are required')
    started = time.monotonic()
    source_sha = digest(args.source)
    if args.source_sha256 and source_sha != args.source_sha256:
        raise ValueError('Source SHA256 mismatch')
    with args.source.open('rb') as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(mapping))
        before = audit(model)
        if before['floating_dtypes'] != ['FLOAT32'] or before['quantized_tensor_indices']:
            raise ValueError('Expected unquantized FP32 floating tensors throughout the graph')
        if before['custom_operators'] or before['dynamic_shape_tensors']:
            raise ValueError('Expected static builtin-only graph without custom/Flex operators')
        original_buffers = buffers_digest(model)
        changes = correct(model)
        after = audit(model)
        if before['inputs'] != after['inputs'] or before['outputs'] != after['outputs'] or before['operators'] != after['operators']:
            raise ValueError('External ABI or operator inventory changed')
        if buffers_digest(model) != original_buffers:
            raise ValueError('Serialized buffer bytes were mutated')
        builder = flatbuffers.Builder(args.source.stat().st_size + 4096)
        builder.Finish(model.Pack(builder), file_identifier=b'TFL3')
        with args.output.open('xb') as output:
            output.write(memoryview(builder.Bytes)[builder.Head():])
        del builder, model
        gc.collect()
    with args.output.open('rb') as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as mapping:
        model = schema.ModelT.InitFromObj(schema.Model.GetRootAsModel(mapping))
        serialized = audit(model)
        if serialized != after or buffers_digest(model) != original_buffers or find_patterns(model):
            raise ValueError('Serialized correction did not preserve audit/constant-buffer invariants')
        del model
        gc.collect()
    if digest(args.source) != source_sha:
        raise ValueError('Raw source changed during correction')
    report = {'scope': 'Flatbuffer audit and two rank corrections only; no inference or device delegation claim',
        'source': str(args.source.resolve()), 'source_sha256': source_sha, 'source_bytes': args.source.stat().st_size,
        'output': str(args.output.resolve()), 'output_sha256': digest(args.output), 'output_bytes': args.output.stat().st_size,
        'script_sha256': digest(Path(__file__)), 'seconds': time.monotonic() - started,
        'all_serialized_buffers_sha256': original_buffers, 'serialized_buffers_unchanged': True,
        'raw_source_unchanged': True, 'changes': changes, 'before': before, 'after': serialized}
    with report_path.open('x') as stream:
        json.dump(report, stream, ensure_ascii=False, indent=2, allow_nan=False)
        stream.write('\n')
    print(json.dumps({'audit': str(report_path), 'output': str(args.output), 'sha256': report['output_sha256'],
        'bytes': report['output_bytes'], 'corrections': len(changes), 'ops': after['operator_count'],
        'dtypes': after['tensor_dtypes'], 'custom_ops': len(after['custom_operators'])}), flush=True)

if __name__ == '__main__':
    main()
