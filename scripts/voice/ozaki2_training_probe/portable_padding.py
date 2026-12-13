"""Express negative constant padding as explicit cropping for portable kernels."""
import torch


def rewrite_negative_constant_padding(program):
    graph=program.graph_module.graph;records=[]
    for node in list(graph.nodes):
        if node.op!='call_function' or node.target!=torch.ops.aten.constant_pad_nd.default:continue
        tensor,pads,*fill=node.args
        if not any(p<0 for p in pads):continue
        current=tensor;shape=tuple(tensor.meta['val'].shape)
        with graph.inserting_before(node):
            for pair in range(len(pads)//2):
                left,right=pads[2*pair:2*pair+2];axis=len(shape)-1-pair
                if left>=0 and right>=0:continue
                start=max(-left,0);end=int(shape[axis])+min(right,0)
                if start>end:raise ValueError('Negative padding removes an entire dimension')
                sliced=graph.call_function(torch.ops.aten.slice.Tensor,(current,axis,start,end,1))
                sliced.meta={**node.meta,'val':torch.ops.aten.slice.Tensor(current.meta['val'],axis,start,end,1)}
                current=sliced
        positive=[max(p,0) for p in pads]
        if any(positive):node.args=(current,positive,*fill)
        else:node.target=torch.ops.aten.clone.default;node.args=(current,)
        records.append({'original_padding':list(pads),'positive_padding':positive,'input_shape':list(shape)})
    graph.lint();program.graph_module.recompile();program.validate()
    return records
