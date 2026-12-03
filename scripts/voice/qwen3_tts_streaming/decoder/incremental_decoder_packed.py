"""Opt-in CPU FP32 decoder with bounded immutable oneDNN weight packing.

Original eager attention, RVQ codebooks, convolution histories, and transpose
bias/overlap/cropping remain unchanged. Internal Torch ops require validation
on each target Torch build. Extra packed weight storage is reported separately.
"""
import torch
from torch.nn import functional as F
from incremental_decoder import IncrementalDecoder as BaseIncrementalDecoder


class PackedConv1dOps:
    """Bound frozen-weight formats to two input geometries per module."""
    def __init__(self, max_geometries=2):
        self.max_geometries=max_geometries
        self.cache={}
        self.fallback_calls=0

    @torch.inference_mode()
    def __call__(self,x,conv,*,transpose=False):
        if x.ndim!=3 or x.device.type!='cpu' or x.dtype!=torch.float32:
            raise ValueError('Expected CPU FP32 [N,C,T]')
        entries=self.cache.setdefault((conv,bool(transpose)),{})
        shape=(x.shape[0],x.shape[1],1,x.shape[2])
        if shape not in entries and len(entries)>=self.max_geometries:
            self.fallback_calls+=1
            if transpose:
                return F.conv_transpose1d(x,conv.weight,None,stride=conv.stride,
                    padding=conv.padding,output_padding=conv.output_padding,
                    groups=conv.groups,dilation=conv.dilation).contiguous()
            return conv(x).contiguous()
        args=[[0,conv.padding[0]],[1,conv.stride[0]],[1,conv.dilation[0]],conv.groups]
        ops=torch.ops.mkldnn
        if transpose:
            args.insert(1,[0,conv.output_padding[0]])
            reorder=ops._reorder_convolution_transpose_weight.default
            operation=ops._convolution_transpose_pointwise.default
        else:
            reorder=ops._reorder_convolution_weight.default
            operation=ops._convolution_pointwise.default
        if shape not in entries:
            weight=conv.weight.detach().unsqueeze(2).contiguous()
            entries[shape]=reorder(weight,*args,list(shape))
        x4=x.unsqueeze(2).contiguous(memory_format=torch.channels_last)
        bias=None if transpose else conv.bias
        y4=operation(x4,entries[shape],bias,*args,'none',[],'')
        return y4.squeeze(2).contiguous()

    def statistics(self):
        weights=[w for entries in self.cache.values() for w in entries.values()]
        return {'packed_geometries':len(weights),
            'packed_weight_logical_bytes':sum(w.numel()*w.element_size() for w in weights),
            'fallback_calls':self.fallback_calls,'max_geometries_per_module':self.max_geometries}

    def clear(self):
        self.cache.clear()


class PackedIncrementalDecoder(BaseIncrementalDecoder):
    def __init__(self, decoder, codebooks: int = 16):
        self._packed_ops = PackedConv1dOps(max_geometries=2)
        super().__init__(decoder, codebooks=codebooks)

    def _conv(self, x, module, name):
        convolution = module.conv
        if convolution.stride != (1,) or convolution.padding != (0,):
            raise ValueError("Unsupported causal convolution stride or padding")
        length = (convolution.kernel_size[0] - 1) * convolution.dilation[0]
        if not length:
            return self._packed_ops(x, convolution)
        previous = self._histories.get(name)
        if previous is None:
            previous = x.new_zeros((1, x.shape[1], length))
        joined = torch.cat((previous, x), dim=-1)
        # Clone the small history, so no reference retains an entire PCM batch.
        self._histories[name] = joined[..., -length:].clone()
        return self._packed_ops(joined, convolution)

    def _transpose(self, x, module, name):
        convolution = module.conv
        stride = convolution.stride[0]
        if convolution.padding != (0,) or convolution.output_padding != (0,) or convolution.dilation != (1,):
            raise ValueError("Unsupported transposed convolution layout")
        output = self._packed_ops(x, convolution, transpose=True)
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

    def statistics(self):
        with self._lock:
            cache_frames = [] if self._past is None else [int(layer.keys.shape[-2]) for layer in self._past.layers]
            tensors = list(self._histories.values()) + list(self._tails.values())
            if self._past is not None:
                tensors += [value for layer in self._past.layers for value in (layer.keys, layer.values)]
            return {"decoded_frames": self.decoded_frames, "kv_frames_by_layer": cache_frames,
                    "state_payload_bytes": sum(t.numel() * t.element_size() for t in tensors),
                    "finished": self._finished, "failed": self._failed,
                    "codebooks": self.codebooks, "samples_per_frame": self.samples_per_frame,
                    "packed_convolutions": self._packed_ops.statistics()}

    def close(self):
        super().close()
        with self._lock:
            self._packed_ops.clear()
