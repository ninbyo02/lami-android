"""Incremental CPU Qwen 12-Hz waveform decoding, with real RVQ prefix omission.

Uses the original trained modules and equations. Convolution histories and
transposed-convolution overlaps persist; the original Transformer uses its
bounded 72-frame sliding KV cache. Each append processes only new frames.
No waveform normalization, crossfade, filler, or prefix re-decoding is used.
"""
from __future__ import annotations

import threading

import numpy as np
import torch
from torch.nn import functional as F


class IncrementalDecoder:
    sample_rate = 24000
    samples_per_frame = 1920
    max_batch_frames = 8

    def __init__(self, decoder, codebooks: int = 8):
        config = decoder.config
        if codebooks not in (8, 16):
            raise ValueError("Only the validated K8 and full16 RVQ layouts are supported")
        expected = {"num_hidden_layers": 8, "num_attention_heads": 16,
                    "num_key_value_heads": 16, "head_dim": 64,
                    "sliding_window": 72, "num_semantic_quantizers": 1}
        for name, value in expected.items():
            if getattr(config, name) != value:
                raise ValueError(f"Unsupported decoder {name}: {getattr(config, name)}")
        if list(config.upsample_rates) != [8, 5, 4, 3] or list(config.upsampling_ratios) != [2, 2]:
            raise ValueError("Unsupported waveform upsampling layout")
        if set(decoder.pre_transformer.config.layer_types) != {"sliding_attention"}:
            raise ValueError("A bounded sliding-attention decoder is required")
        if decoder.training:
            raise ValueError("The waveform decoder must already be in eval mode")
        for parameter in decoder.parameters():
            if parameter.device.type != "cpu" or parameter.dtype != torch.float32:
                raise ValueError("The current streaming decoder requires original CPU FP32 weights")
        self.decoder = decoder
        self.codebooks = codebooks
        self._lock = threading.Lock()
        self._closed = False
        # This is exactly the original codebook division, evaluated once while
        # loading. No trained coefficient or output gain is changed.
        self._tables = []
        with torch.inference_mode():
            for rvq, count in ((decoder.quantizer.rvq_first, 1),
                               (decoder.quantizer.rvq_rest, codebooks - 1)):
                for layer in rvq.vq.layers[:count]:
                    cb = layer._codebook
                    self._tables.append((cb.embedding_sum / cb.cluster_usage.clamp(min=1e-5)[:, None]).detach())
        if len(self._tables) != codebooks:
            raise ValueError("The full trained RVQ weights must be loaded before selecting a prefix")
        self.reset()

    def reset(self):
        """Discard an utterance, including any decoder state left by cancellation."""
        with self._lock:
            if self._closed:
                raise RuntimeError("The decoder is closed")
            self._histories = {}
            self._tails = {}
            self._past = None
            self.decoded_frames = 0
            self._finished = False
            self._failed = False

    def _validate_codes(self, codes, *, maximum=None):
        values = np.asarray(codes)
        if values.ndim != 2 or values.shape[1] != self.codebooks or not len(values):
            raise ValueError(f"Expected a nonempty [frames,{self.codebooks}] code array")
        if values.dtype.kind not in "iu":
            raise ValueError("Codec indices must be integers")
        if maximum is not None and len(values) > maximum:
            raise ValueError(f"A decoder append accepts at most {maximum} frames")
        for book, table in enumerate(self._tables):
            if np.any(values[:, book] < 0) or np.any(values[:, book] >= table.shape[0]):
                raise ValueError(f"Codec index outside codebook {book}")
        return torch.from_numpy(np.array(values.T[None], dtype=np.int64, copy=True))

    def _conv(self, x, module, name):
        convolution = module.conv
        if convolution.stride != (1,) or convolution.padding != (0,):
            raise ValueError("Unsupported causal convolution stride or padding")
        length = (convolution.kernel_size[0] - 1) * convolution.dilation[0]
        if not length:
            return convolution(x).contiguous()
        previous = self._histories.get(name)
        if previous is None:
            previous = x.new_zeros((1, x.shape[1], length))
        joined = torch.cat((previous, x), dim=-1)
        # Clone the small history, so no reference retains an entire PCM batch.
        self._histories[name] = joined[..., -length:].clone()
        return convolution(joined).contiguous()

    def _transpose(self, x, module, name):
        convolution = module.conv
        stride = convolution.stride[0]
        if convolution.padding != (0,) or convolution.output_padding != (0,) or convolution.dilation != (1,):
            raise ValueError("Unsupported transposed convolution layout")
        output = F.conv_transpose1d(x, convolution.weight, None, stride=stride,
                                    groups=convolution.groups)
        overlap = convolution.kernel_size[0] - stride
        count = x.shape[-1] * stride
        if overlap:
            previous = self._tails.get(name)
            if previous is not None:
                output = torch.cat((output[..., :overlap] + previous,
                                    output[..., overlap:]), dim=-1)
            self._tails[name] = output[..., count:].clone()
        result = output[..., :count]
        if convolution.bias is not None:
            result = result + convolution.bias[None, :, None]
        return result.contiguous()

    def _quantize_decode(self, codes):
        semantic = F.embedding(codes[:, 0, :], self._tables[0]).transpose(1, 2)
        acoustic = torch.zeros((), dtype=torch.float32)
        for book in range(1, self.codebooks):
            acoustic = acoustic + F.embedding(codes[:, book, :], self._tables[book]).transpose(1, 2)
        quantizer = self.decoder.quantizer
        return quantizer.rvq_first.output_proj(semantic) + quantizer.rvq_rest.output_proj(acoustic)

    @torch.inference_mode()
    def append(self, codes) -> np.ndarray:
        """Return only new PCM for 1..8 new frames, [frames,codebooks]."""
        with self._lock:
            if self._closed or self._finished or self._failed:
                raise RuntimeError("The decoder is closed, finished, or failed; reset before a new utterance")
            tensor = self._validate_codes(codes, maximum=self.max_batch_frames)
            count = tensor.shape[-1]
            try:
                decoder = self.decoder
                x = self._conv(self._quantize_decode(tensor), decoder.pre_conv, "pre_conv").transpose(1, 2)
                # Reuse the upstream causal/sliding mask, RoPE and Transformer
                # equations. DynamicCache retains only the previous 71 frames.
                position = torch.arange(self.decoded_frames, self.decoded_frames + count)
                result = decoder.pre_transformer(inputs_embeds=x, past_key_values=self._past,
                    use_cache=True, cache_position=position, position_ids=position[None])
                self._past = result.past_key_values
                x = result.last_hidden_state.transpose(1, 2)
                for index, (up, block) in enumerate(decoder.upsample):
                    x = self._transpose(x, up, f"upsample.{index}.0")
                    residual = x
                    x = self._conv(x, block.dwconv, f"upsample.{index}.1.dwconv").transpose(1, 2)
                    x = block.pwconv2(block.act(block.pwconv1(block.norm(x))))
                    x = residual + (block.gamma * x).transpose(1, 2)
                x = self._conv(x, decoder.decoder[0], "decoder.0")
                for index, wrapper in enumerate(decoder.decoder[1:5], start=1):
                    block = wrapper.block
                    x = self._transpose(block[0](x), block[1], f"decoder.{index}.block.1")
                    for unit_index, unit in enumerate(block[2:], start=2):
                        residual = x
                        x = self._conv(unit.act1(x), unit.conv1, f"decoder.{index}.block.{unit_index}.conv1")
                        x = residual + self._conv(unit.act2(x), unit.conv2, f"decoder.{index}.block.{unit_index}.conv2")
                x = self._conv(decoder.decoder[5](x), decoder.decoder[6], "decoder.6").clamp(-1, 1)
                if x.shape != (1, 1, count * self.samples_per_frame) or not bool(torch.isfinite(x).all()):
                    raise RuntimeError("Invalid incremental waveform")
                if any(layer.keys.shape[-2] > 71 or layer.values.shape[-2] > 71 for layer in self._past.layers):
                    raise RuntimeError("Decoder KV state unexpectedly grew beyond its sliding window")
                self.decoded_frames += count
                return x.reshape(-1).numpy().copy()
            except BaseException:
                # A failed forward may already have advanced convolutions/KV.
                # Never resume it or expose a partial chunk as valid audio.
                self._failed = True
                raise

    def finish(self) -> np.ndarray:
        """End a stream without adding PCM: upstream crops the final causal tails."""
        with self._lock:
            if self._closed or self._failed:
                raise RuntimeError("Cannot finish a closed or failed decoder")
            self._finished = True
            return np.empty(0, dtype=np.float32)

    @torch.inference_mode()
    def decode_full(self, codes) -> np.ndarray:
        """Reference only; never used by append or the streaming production path."""
        with self._lock:
            if self._closed:
                raise RuntimeError("The decoder is closed")
            tensor = self._validate_codes(codes)
            # The caller loads all original trained weights before selecting K8.
            if self.decoder.config.num_quantizers != self.codebooks:
                raise ValueError("Reference decoder config must match the selected codebook count")
            return self.decoder(tensor).reshape(-1).numpy().copy()

    def statistics(self):
        with self._lock:
            cache_frames = [] if self._past is None else [int(layer.keys.shape[-2]) for layer in self._past.layers]
            tensors = list(self._histories.values()) + list(self._tails.values())
            if self._past is not None:
                tensors += [value for layer in self._past.layers for value in (layer.keys, layer.values)]
            return {"decoded_frames": self.decoded_frames, "kv_frames_by_layer": cache_frames,
                    "state_payload_bytes": sum(t.numel() * t.element_size() for t in tensors),
                    "finished": self._finished, "failed": self._failed,
                    "codebooks": self.codebooks, "samples_per_frame": self.samples_per_frame}

    def close(self):
        with self._lock:
            self._histories.clear()
            self._tails.clear()
            self._past = None
            self._closed = True
