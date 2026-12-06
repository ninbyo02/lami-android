#!/usr/bin/env python3
"""Export the Qwen3-TTS Code Predictor with exact BF16 weight storage."""

import argparse
from pathlib import Path

import torch
from executorch.backends.xnnpack.partition.xnnpack_partitioner import XnnpackPartitioner
from executorch.exir import EdgeCompileConfig, to_edge_transform_and_lower
from qwen_tts import Qwen3TTSModel
from qwen_tts.core.models.modeling_qwen3_tts import apply_rotary_pos_emb


ops = torch.library.Library("lami_voice", "DEF")
ops.define("bf16_linear(Tensor input, Tensor weight) -> Tensor")
ops.define("bf16_linear.out(Tensor input, Tensor weight, *, Tensor(a!) out) -> Tensor(a!)")


@torch.library.register_fake("lami_voice::bf16_linear")
def linear_shape(inputs, weights):
    return inputs.new_empty((*inputs.shape[:-1], weights.shape[0] * 16))


class PackedLinear(torch.nn.Module):
    def __init__(self, *linears):
        super().__init__()
        packed = [self.pack(linear) for linear in linears]
        # Packed tiles belong to independent outputs. Combining them leaves each
        # output's ascending-column FP32 FMA chain exactly as it was.
        self.register_buffer("weights", packed[0] if len(packed) == 1 else torch.cat(packed, dim=0))

    @staticmethod
    def pack(linear):
        weights = linear.weight.detach()
        bf16 = weights.to(torch.bfloat16)
        if (linear.bias is not None or weights.size(0) % 16 != 0
                or not torch.equal(weights.view(torch.int32), bf16.float().view(torch.int32))):
            raise ValueError("Expected an unbiased projection with exactly representable BF16 weights")
        packed = bf16.view(torch.int16).reshape(weights.size(0) // 16, 16, weights.size(1)).transpose(1, 2)
        return packed.contiguous()

    def forward(self, inputs):
        return torch.ops.lami_voice.bf16_linear(inputs, self.weights)


class Predictor(torch.nn.Module):
    def __init__(self, model, fuse_shared_input_projections=False, independent_batch=1):
        super().__init__()
        self.layers = model.layers
        self.norm = model.norm
        self.fuse_shared_input_projections = fuse_shared_input_projections
        self.independent_batch = independent_batch
        for layer in self.layers:
            attention, mlp = layer.self_attn, layer.mlp
            if fuse_shared_input_projections:
                qkv = (attention.q_proj, attention.k_proj, attention.v_proj)
                gate_up = (mlp.gate_proj, mlp.up_proj)
                attention.qkv_sizes = tuple(linear.out_features for linear in qkv)
                mlp.gate_up_sizes = tuple(linear.out_features for linear in gate_up)
                attention.qkv_proj = PackedLinear(*qkv)
                mlp.gate_up_proj = PackedLinear(*gate_up)
                del attention.q_proj, attention.k_proj, attention.v_proj
                del mlp.gate_proj, mlp.up_proj
            else:
                attention.q_proj = PackedLinear(attention.q_proj)
                attention.k_proj = PackedLinear(attention.k_proj)
                attention.v_proj = PackedLinear(attention.v_proj)
                mlp.gate_proj = PackedLinear(mlp.gate_proj)
                mlp.up_proj = PackedLinear(mlp.up_proj)
            attention.o_proj = PackedLinear(attention.o_proj)
            mlp.down_proj = PackedLinear(mlp.down_proj)

    def forward(self, hidden, keys, values, cosine, sine, mask, position):
        width = hidden.size(1)
        key_delta, value_delta = [], []
        for index, layer in enumerate(self.layers):
            residual = hidden
            inputs = layer.input_layernorm(hidden)
            attention = layer.self_attn
            shape = (*inputs.shape[:-1], -1, attention.head_dim)
            if self.fuse_shared_input_projections:
                query, key, value = attention.qkv_proj(inputs).split(attention.qkv_sizes, dim=-1)
                query = attention.q_norm(query.view(shape)).transpose(1, 2)
                key = attention.k_norm(key.view(shape)).transpose(1, 2)
                value = value.view(shape).transpose(1, 2)
            else:
                query = attention.q_norm(attention.q_proj(inputs).view(shape)).transpose(1, 2)
                key = attention.k_norm(attention.k_proj(inputs).view(shape)).transpose(1, 2)
                value = attention.v_proj(inputs).view(shape).transpose(1, 2)
            query, key = apply_rotary_pos_emb(query, key, cosine, sine)
            if self.independent_batch > 1:
                attended_batch = []
                for lane in range(self.independent_batch):
                    # Each stream owns its cache bank and can use a different
                    # slot. Preserve the exact one-row attention geometry.
                    row = slice(lane, lane + 1)
                    updated_key = keys[index, row].index_copy(2, position[row], key[row])
                    updated_value = values[index, row].index_copy(2, position[row], value[row])
                    grouped_query = query[row].reshape(1, 8, 2, 128)
                    weights = (grouped_query @ updated_key.transpose(2, 3)) * attention.scaling
                    weights = torch.softmax(weights + mask[row], dim=-1, dtype=torch.float32)
                    attended_batch.append(weights @ updated_value)
                attended = torch.cat(attended_batch, dim=0)
            else:
                updated_key = keys[index].index_copy(2, position, key)
                updated_value = values[index].index_copy(2, position, value)
                transposed_key = updated_key.transpose(2, 3)
                if width == 1:
                    grouped_query = query.reshape(1, 8, 2, 128)
                    weights = (grouped_query @ transposed_key) * attention.scaling
                    weights = torch.softmax(weights + mask, dim=-1, dtype=torch.float32)
                    attended = weights @ updated_value
                else:
                    grouped_query = query.reshape(1, 8, 2, width, 128)
                    attended_rows = []
                    for row in range(width):
                        # Keep the one-token attention geometry and causal mask for each row.
                        weights = (grouped_query.select(3, row) @ transposed_key) * attention.scaling
                        weights = torch.softmax(weights + mask[:, :, row:row + 1], dim=-1, dtype=torch.float32)
                        attended_rows.append(weights @ updated_value)
                    attended = torch.stack(attended_rows, dim=3)
            attended = attended.reshape(query.shape).transpose(1, 2).contiguous()
            hidden = residual + attention.o_proj(attended.reshape(*inputs.shape[:-1], -1))
            normalized = layer.post_attention_layernorm(hidden)
            if self.fuse_shared_input_projections:
                gate, up = layer.mlp.gate_up_proj(normalized).split(layer.mlp.gate_up_sizes, dim=-1)
                hidden = hidden + layer.mlp.down_proj(layer.mlp.act_fn(gate) * up)
            else:
                hidden = hidden + layer.mlp(normalized)
            key_delta.append(key)
            value_delta.append(value)
        return self.norm(hidden), torch.stack(key_delta), torch.stack(value_delta)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--width", type=int, choices=(1, 2, 3, 4), default=1,
                        help="Number of consecutive predictor positions to verify in one call")
    parser.add_argument("--fuse-shared-input-projections", action="store_true",
                        help="Combine the Q/K/V and MLP gate/up projections in the width-1 graph")
    parser.add_argument("--independent-batch", type=int, choices=(1, 2), default=1,
                        help="Number of streams with independent caches and positions")
    args = parser.parse_args()
    if args.output.exists():
        parser.error("Use a new output path")
    if args.fuse_shared_input_projections and args.width != 1:
        parser.error("Shared-input projection fusion requires --width 1")
    if args.independent_batch > 1 and (args.width != 1 or args.fuse_shared_input_projections):
        parser.error("Independent stream batching requires the unfused width-1 graph")
    torch.set_num_threads(2)
    qwen = Qwen3TTSModel.from_pretrained(str(args.checkpoint), device_map="cpu", dtype=torch.float32,
                                         attn_implementation="eager")
    core = qwen.model.talker.code_predictor.model.eval()
    assert len(core.layers) == 5
    hidden = torch.zeros(args.independent_batch, args.width, 1024)
    keys = torch.zeros(5, args.independent_batch, 8, 16, 128)
    position = torch.arange(max(args.width, args.independent_batch), dtype=torch.int64)
    cosine, sine = core.rotary_emb(hidden, position.reshape(args.independent_batch, args.width))
    causal = torch.arange(keys.size(-2)) <= position.unsqueeze(-1)
    mask = torch.where(causal, 0.0, -1e9).reshape(args.independent_batch, 1, args.width, keys.size(-2))
    model = Predictor(core, args.fuse_shared_input_projections, args.independent_batch).eval().requires_grad_(False)
    inputs = hidden, keys, torch.zeros_like(keys), cosine, sine, mask, position
    exported = torch.export.export(model, inputs, strict=False)
    lowered = to_edge_transform_and_lower(exported, partitioner=[XnnpackPartitioner()],
                                           compile_config=EdgeCompileConfig(_check_ir_validity=False))
    program = lowered.to_executorch()
    with args.output.open("xb") as file:
        program.write_to_file(file)


if __name__ == "__main__":
    main()
