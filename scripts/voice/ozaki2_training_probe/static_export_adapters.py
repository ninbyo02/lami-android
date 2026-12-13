"""Freeze converter padding/reshape metadata for one explicitly fixed shape.

Metadata is observed and checked over an actual eager pass before replacement.
This does not generalize to other text/latent shapes; export is a fixed-shape
functional prototype. All installed converter sources stay unchanged.
"""
import torch


class StaticPad(torch.nn.Module):
    def __init__(self,pads,mode,value):
        super().__init__();self.pads=pads;self.mode=mode;self.value=value

    def forward(self,x,pads,constant_value=0.):
        if self.mode=='replicate' and len(self.pads)==2 and x.ndim==3:
            left,right=self.pads;parts=[]
            if left:parts.append(x[:,:,:1].expand(x.shape[0],x.shape[1],left))
            parts.append(x)
            if right:parts.append(x[:,:,-1:].expand(x.shape[0],x.shape[1],right))
            return torch.cat(parts,dim=-1)
        return torch.nn.functional.pad(x,self.pads,mode=self.mode,value=self.value)


class StaticReshape(torch.nn.Module):
    def __init__(self,shape):super().__init__();self.shape=shape

    def forward(self,x,*shape):return x.reshape(self.shape)


class StaticExpand(torch.nn.Module):
    def __init__(self,shape):super().__init__();self.shape=shape

    def forward(self,x,*shape):return x.expand(self.shape)


class StaticTile(torch.nn.Module):
    def __init__(self,repeats):super().__init__();self.repeats=repeats

    def forward(self,x,repeats):return x.repeat(self.repeats)


class StaticFull(torch.nn.Module):
    def __init__(self,metadata):super().__init__();self.shape,self.value,self.dtype_name=metadata

    def forward(self,*args):return torch.full(self.shape,self.value,dtype=getattr(torch,self.dtype_name))


class StaticResize(torch.nn.Module):
    def __init__(self,metadata):
        super().__init__();self.size,self.scales,self.mode,self.align=metadata

    def forward(self,x,roi=None,scales=None,sizes=None):
        return torch.nn.functional.interpolate(x,size=self.size,scale_factor=self.scales,mode=self.mode,align_corners=self.align)


class StaticSlice(torch.nn.Module):
    def __init__(self,metadata):
        super().__init__()
        starts,ends,axes,steps=metadata
        axes=tuple(range(len(starts))) if axes is None else axes
        steps=(1,)*len(starts) if steps is None else steps
        slices={};flips=[]
        for start,end,axis,step in zip(starts,ends,axes,steps):
            if step<0:flips.append(axis);start,end,step=-start-1,-end-1,-step
            slices[axis]=slice(start,end,step)
        self.flips=tuple(flips)
        self.positive=tuple(slices.get(a,slice(None)) for a in range(max(axes)+1))
        negative=tuple(slices.get(a,slice(None)) for a in range(min(axes),0))
        self.negative=(Ellipsis,*negative) if negative else ()

    def forward(self,x,starts,ends,axes=None,steps=None):
        if self.flips:x=torch.flip(x,self.flips)
        if self.positive:x=x[self.positive]
        if self.negative:x=x[self.negative]
        return x


def freeze_converter_metadata(module,args):
    recorded={};handles=[]
    named=dict(module.named_modules())
    for name,child in named.items():
        kind=type(child).__name__
        if kind not in ['OnnxPadDynamic','OnnxReshape','OnnxSlice','OnnxSqueezeDynamicAxes',
                        'OnnxSqueezeStaticAxes','OnnxUnsqueezeDynamicAxes','OnnxUnsqueezeStaticAxes',
                        'OnnxExpand','OnnxFlatten','OnnxTile','OnnxConstantOfShape','OnnxResize']:continue
        def hook(child,inputs,kwargs,output,name=name,kind=kind):
            if kind=='OnnxPadDynamic':
                raw=inputs[1].tolist();mid=len(raw)//2
                pads=tuple(int(x) for pair in zip(raw[:mid][::-1],raw[mid:][::-1]) for x in pair)
                if child.mode in ('reflect','replicate'):
                    assert pads[-4:]==(0,0,0,0);pads=pads[:-4]
                value=float(inputs[2]) if len(inputs)>2 else 0.
                value=(pads,child.mode,value)
            elif kind=='OnnxSlice':
                raw=list(inputs[1:])+[None]*4
                value=tuple(tuple(int(x) for x in t.reshape(-1).tolist()) if t is not None else None for t in raw[:4])
            elif kind=='OnnxTile':value=tuple(int(x) for x in inputs[1].reshape(-1).tolist())
            elif kind=='OnnxConstantOfShape':
                fill=output.reshape(-1)[0].item() if output.numel() else 0
                assert not output.numel() or bool((output==fill).all())
                value=(tuple(output.shape),fill,str(output.dtype).removeprefix('torch.'))
            elif kind=='OnnxResize':
                values={k:v for k,v in zip(['x','roi','scales','sizes'],inputs)}|kwargs
                scales=values.get('scales');sizes=values.get('sizes')
                scales=tuple(float(x) for x in scales.reshape(-1).tolist()[2:]) if scales is not None and scales.numel() else None
                sizes=tuple(int(x) for x in sizes.reshape(-1).tolist()[2:]) if sizes is not None and sizes.numel() else None
                dim=inputs[0].ndim-2
                mode={('nearest',1):'nearest',('nearest',2):'nearest',('nearest',3):'nearest',
                      ('linear',1):'linear',('linear',2):'bilinear',('linear',3):'trilinear',('cubic',2):'bicubic'}[(child.onnx_mode,dim)]
                value=(sizes,scales,mode,child.align_corners)
            else:value=tuple(output.shape)
            if name in recorded:assert recorded[name]==(kind,value),(name,recorded[name],value)
            recorded[name]=(kind,value)
        handles.append(child.register_forward_hook(hook,with_kwargs=True))
    try:
        with torch.no_grad():module(*args)
    finally:
        for handle in handles:handle.remove()
    for name,(kind,value) in recorded.items():
        parent_name,_,key=name.rpartition('.')
        parent=named[parent_name] if parent_name else module
        parent._modules[key]=(StaticPad(*value) if kind=='OnnxPadDynamic' else
                              StaticSlice(value) if kind=='OnnxSlice' else
                              StaticTile(value) if kind=='OnnxTile' else
                              StaticFull(value) if kind=='OnnxConstantOfShape' else
                              StaticResize(value) if kind=='OnnxResize' else
                              StaticExpand(value) if kind=='OnnxExpand' else StaticReshape(value))
    return {name:{'kind':kind,'metadata':value} for name,(kind,value) in recorded.items()}
