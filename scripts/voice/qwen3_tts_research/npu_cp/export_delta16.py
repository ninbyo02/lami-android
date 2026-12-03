"""Rebuild the pinned FP32 CP graph for static per-position K/V-delta HTP replay."""
import argparse
from pathlib import Path

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper

parser = argparse.ArgumentParser()
parser.add_argument("source", type=Path)
parser.add_argument("destination", type=Path)
parser.add_argument("--decompose-rms", action="store_true")
args = parser.parse_args()
source = onnx.load(args.source).graph
original = {item.name: item for item in source.initializer}
linears = [name for node in source.node if node.op_type == "MatMul"
           and (name := node.input[1]) in original and len(original[name].dims) == 2]
assert len(linears) == 35
nodes, initializers = [], []

def constant(name, value, dtype):
    initializers.append(numpy_helper.from_array(np.asarray(value, dtype=dtype), name))
    return name

def weight(old_name, new_name, shape):
    original_item = original[old_name]
    assert list(original_item.dims) == shape
    item = onnx.TensorProto()
    item.CopyFrom(original_item)
    item.name = new_name
    initializers.append(item)
    return new_name

def op(kind, output, *inputs, **attributes):
    nodes.append(helper.make_node(kind, inputs, [output], name=output, **attributes))
    return output

def update_shape(name, value, shape):
    return op("Reshape", name, value, constant(name + "_shape", shape, np.int64))

def transpose(name, value, *permutation):
    return op("Transpose", name, value, perm=permutation)

def normalize(prefix, value, old_weight, size):
    square = op("Mul", prefix + "_squares", value, value)
    axis = 2 if size == 128 else 1
    if args.decompose_rms:
        axes = constant(prefix + "_axes", [axis], np.int64)
        total = op("ReduceSum", prefix + "_sum", square, axes, keepdims=1)
        mean_scale = constant(prefix + "_mean_scale", 1.0 / size, np.float32)
        mean = op("Mul", prefix + "_mean", total, mean_scale)
    else:
        mean = op("ReduceMean", prefix + "_mean", square, axes=[axis], keepdims=1)
    epsilon = weight("val_4", prefix + "_epsilon", [])
    denom = op("Sqrt", prefix + "_rms", op("Add", prefix + "_raised", mean, epsilon))
    inverse = op("Reciprocal", prefix + "_inverse", denom)
    normalized = op("Mul", prefix + "_normalized", value, inverse)
    return op("Mul", prefix + "_output", normalized, weight(old_weight, prefix + "_weight", [size]))

def linear(prefix, value, name, ni, no, channel_index):
    matrix = weight(linears[channel_index], prefix + "_" + name + "_weight", [ni, no])
    return op("MatMul", prefix + "_" + name, value, matrix)

def rope(prefix, value):
    out = prefix + "_rotate"
    low = op("Slice", out + "_low", value, starts_first, starts_second, last_axis)
    high = op("Slice", out + "_high", value, starts_second, ends_second, last_axis)
    rotated = op("Concat", out + "_swap", op("Neg", out + "_negative", high), low, axis=2)
    a = op("Mul", out + "_cos", value, "cosine")
    b = op("Mul", out + "_sin", rotated, "sine")
    return op("Add", out, a, b)

starts_first = constant("half_low", [0], np.int64)
starts_second = constant("half_mid", [64], np.int64)
ends_second = constant("half_high", [128], np.int64)
last_axis = constant("axis_last", [2], np.int64)
first_axis = constant("axis_first", [0], np.int64)
scale = weight("val_131", "attention_scale", [])
hidden = "hidden"
key_deltas, value_deltas = [], []
for layer in range(5):
    prefix = f"layer{layer}"
    source_prefix = f"layers.{layer}"
    pre = normalize(prefix + "_input_norm", hidden, source_prefix + ".input_layernorm.weight", 1024)
    query = linear(prefix, pre, "q", 1024, 2048, 7 * layer)
    query = update_shape(prefix + "_q_view", query, [8, 2, 128])
    query = normalize(prefix + "_q_norm", query, source_prefix + ".self_attn.q_norm.weight", 128)
    query = rope(prefix + "_query", query)
    key = linear(prefix, pre, "k", 1024, 1024, 7 * layer + 1)
    key = update_shape(prefix + "_k_view", key, [8, 1, 128])
    key = normalize(prefix + "_k_norm", key, source_prefix + ".self_attn.k_norm.weight", 128)
    key = rope(prefix + "_key", key)
    value = linear(prefix, pre, "v", 1024, 1024, 7 * layer + 2)
    value = update_shape(prefix + "_value", value, [8, 1, 128])
    gather = constant(prefix + "_layer", layer, np.int64)
    past_keys = op("Gather", prefix + "_past_key", "keys", gather, axis=0)
    past_values = op("Gather", prefix + "_past_value", "values", gather, axis=0)
    keys = transpose(prefix + "_transpose_key",
                     op("Concat", prefix + "_attn_keys", past_keys, key, axis=1), 0, 2, 1)
    values = op("Concat", prefix + "_attn_values", past_values, value, axis=1)
    dots = op("MatMul", prefix + "_attention_dots", query, keys)
    scaled = op("Mul", prefix + "_scaled", dots, scale)
    masked = op("Add", prefix + "_masked", scaled, "mask")
    scores = op("Softmax", prefix + "_softmax", masked, axis=2)
    attended = update_shape(prefix + "_attended",
                            op("MatMul", prefix + "_combine", scores, values), [1, 2048])
    pre_mlp = op("Add", prefix + "_attention_residual", hidden,
                 linear(prefix, attended, "o", 2048, 1024, 7 * layer + 3))
    mlp = normalize(prefix + "_mlp_norm", pre_mlp, source_prefix + ".post_attention_layernorm.weight", 1024)
    gate = linear(prefix, mlp, "gate", 1024, 3072, 7 * layer + 4)
    up = linear(prefix, mlp, "up", 1024, 3072, 7 * layer + 5)
    silu = op("Mul", prefix + "_silu", gate, op("Sigmoid", prefix + "_sigmoid", gate))
    product = op("Mul", prefix + "_product", silu, up)
    hidden = op("Add", prefix + "_mlp_residual", pre_mlp,
                linear(prefix, product, "down", 3072, 1024, 7 * layer + 6))
    key_deltas.append(op("Unsqueeze", prefix + "_key_delta", key, first_axis))
    value_deltas.append(op("Unsqueeze", prefix + "_value_delta", value, first_axis))

op("Identity", "next_hidden", normalize("output_norm", hidden, "norm.weight", 1024))
op("Concat", "next_keys", *key_deltas, axis=0)
op("Concat", "next_values", *value_deltas, axis=0)
def signature(info):
    return [helper.make_tensor_value_info(name, TensorProto.FLOAT, shape) for name, shape in info]
graph = helper.make_graph(
    nodes, "model",
    signature([("hidden", [1, 1024]), ("keys", [5, 8, 15, 128]), ("values", [5, 8, 15, 128]),
               ("cosine", [1, 1, 128]), ("sine", [1, 1, 128]), ("mask", [1, 1, 16])]),
    signature([("next_hidden", [1, 1024]), ("next_keys", [5, 8, 1, 128]), ("next_values", [5, 8, 1, 128])]),
    initializers)
model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 13)], ir_version=8)
onnx.checker.check_model(model)
onnx.save_model(model, args.destination)
print(f"ONNX {len(nodes)} nodes, {len(linears)} FP32 weight matrices")
