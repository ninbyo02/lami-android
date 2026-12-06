#!/usr/bin/env python3
"""Export the LAMI Qwen3-TTS Code Predictor with explicit GPU-friendly operators."""

import argparse
import json
from pathlib import Path

import torch
from torch import nn
from torch.nn import functional as F

from benchmark_qwen3_tts_onnx_code_predictor import sha256


LAYERS = 5
HEAD_DIM = 128
KV_HEADS = 8
HEADS = 16
WIDTH = 1024
CACHE = 32


def rms_norm(value, weight):
    return value * torch.rsqrt(value.square().mean(dim=-1, keepdim=True) + 1e-6) * weight


def rotate(value, cosine, sine):
    first, second = value.split(HEAD_DIM // 2, dim=-1)
    return value * cosine + torch.cat((-second, first), dim=-1) * sine


class PredictorLayer(nn.Module):
    def __init__(self, reader, prefix):
        super().__init__()
        for name, suffix in {
            "attention_norm": "input_layernorm.weight",
            "query": "self_attn.q_proj.weight",
            "key": "self_attn.k_proj.weight",
            "value": "self_attn.v_proj.weight",
            "query_norm": "self_attn.q_norm.weight",
            "key_norm": "self_attn.k_norm.weight",
            "attention_out": "self_attn.o_proj.weight",
            "ffn_norm": "post_attention_layernorm.weight",
            "gate": "mlp.gate_proj.weight",
            "up": "mlp.up_proj.weight",
            "down": "mlp.down_proj.weight",
        }.items():
            self.register_buffer(name, reader.get_tensor(prefix + suffix).to(torch.float32))

    def forward(self, hidden, keys, values, cosine, sine, attention_mask, write_mask):
        normalized = rms_norm(hidden, self.attention_norm)
        query = rms_norm(F.linear(normalized, self.query).reshape(1, HEADS, 1, HEAD_DIM), self.query_norm)
        key = rms_norm(F.linear(normalized, self.key).reshape(1, KV_HEADS, 1, HEAD_DIM), self.key_norm)
        query = rotate(query, cosine, sine)
        key = rotate(key, cosine, sine)
        value = F.linear(normalized, self.value).reshape(1, KV_HEADS, 1, HEAD_DIM)
        # This is an exact one-hot replacement for finite cache values. It avoids
        # a broadcasted SELECT_V2, which the LiteRT GPU delegate rejects.
        retain_mask = 1.0 - write_mask
        keys = keys * retain_mask + key * write_mask
        values = values * retain_mask + value * write_mask
        full_keys = torch.cat((keys, keys), dim=2).reshape(1, HEADS, CACHE, HEAD_DIM)
        full_values = torch.cat((values, values), dim=2).reshape(1, HEADS, CACHE, HEAD_DIM)
        attention = (query @ full_keys.transpose(-1, -2)) * (HEAD_DIM ** -0.5)
        attention = attention + attention_mask
        out = torch.softmax(attention, dim=-1) @ full_values
        hidden = hidden + F.linear(out.reshape(1, 1, HEADS * HEAD_DIM), self.attention_out)
        normalized = rms_norm(hidden, self.ffn_norm)
        hidden = hidden + F.linear(F.silu(F.linear(normalized, self.gate)) * F.linear(normalized, self.up), self.down)
        return hidden, keys, values


class Predictor(nn.Module):
    def __init__(self, reader):
        super().__init__()
        prefix = "talker.code_predictor.model."
        self.layers = nn.ModuleList(PredictorLayer(reader, f"{prefix}layers.{index}.") for index in range(LAYERS))
        self.register_buffer("norm", reader.get_tensor(prefix + "norm.weight").to(torch.float32))

    def forward(self, embeddings, cosine, sine, mask, write_mask, **cache):
        hidden = embeddings
        result = {}
        for index, layer in enumerate(self.layers):
            key_name = f"kv_cache_k_{index}"
            value_name = f"kv_cache_v_{index}"
            hidden, result[key_name], result[value_name] = layer(
                hidden, cache[key_name], cache[value_name], cosine, sine, mask, write_mask,
            )
        return {"hidden": rms_norm(hidden, self.norm), **result}


def main():
    import litert_torch
    from litert_torch.generative.quantize import quant_recipes
    from safetensors import safe_open

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--checkpoint", type=Path, required=True, help="Trained Qwen3-TTS model.safetensors")
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--precision", choices=("fp32", "fp16", "w8"), default="fp32")
    parser.add_argument("--threads", type=int, default=4)
    args = parser.parse_args()
    if args.output.exists() or args.threads < 1:
        parser.error("Expected a new output file and positive thread count")
    torch.set_num_threads(args.threads)
    recipes = {"fp32": lambda: None, "fp16": quant_recipes.full_fp16_recipe,
               "w8": quant_recipes.full_weight_only_recipe}
    sample_inputs = {
        "embeddings": torch.zeros(1, 1, WIDTH),
        "cosine": torch.ones(1, 1, 1, HEAD_DIM),
        "sine": torch.zeros(1, 1, 1, HEAD_DIM),
        "mask": torch.zeros(1, 1, 1, CACHE),
        "write_mask": torch.zeros(1, 1, CACHE, 1),
        **{f"kv_cache_{kind}_{i}": torch.zeros(1, KV_HEADS, CACHE, HEAD_DIM)
           for kind in ("k", "v") for i in range(LAYERS)},
    }
    with safe_open(args.checkpoint, framework="pt", device="cpu") as reader:
        model = Predictor(reader).eval()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    litert_torch.convert(model, sample_kwargs=sample_inputs, quant_config=recipes[args.precision]()).export(str(args.output))
    print(json.dumps({"checkpoint_sha256": sha256(args.checkpoint), "model_sha256": sha256(args.output),
                      "bytes": args.output.stat().st_size, "weight_precision": args.precision}, indent=2))


if __name__ == "__main__":
    main()
