"""Lower frozen 1D convolution dX to portable training primitives.

ExecuTorch 1.4 portable convolution_backward supports only non-transposed 2D.
The forward convolution primitive supports 1D/transposed/grouped cases. Since
only TTL is trainable, no dWeight/dBias is requested here. Reject other masks.
"""
import operator
import torch


def rewrite_frozen_convolution_backward(program,method='adjoint'):
    records=[];graph=program.graph_module.graph
    for node in list(graph.nodes):
        if node.op!='call_function' or node.target!=torch.ops.aten.convolution_backward.default:continue
        dy,x,weight,bias_size,stride,padding,dilation,transposed,old_output_padding,groups,mask=node.args
        if list(mask)!=[True,False,False]:raise ValueError('Only frozen-weight input gradients may be rewritten')
        dims=len(stride)
        users=list(node.users)
        if any(u.op!='call_function' or u.target!=operator.getitem or u.args[1]!=0 for u in users):
            raise ValueError('Unexpected convolution backward result use')
        if method=='lift2d' and dims==1 and not transposed:
            original=node.meta['val'];value=original[0]
            with graph.inserting_before(node):
                expanded=[]
                for tensor in (dy,x,weight):
                    extra=graph.call_function(torch.ops.aten.unsqueeze.default,(tensor,2))
                    extra.meta={**tensor.meta,'val':tensor.meta['val'].unsqueeze(2)};expanded.append(extra)
            node.args=(*expanded,bias_size,[1,*stride],[0,*padding],[1,*dilation],False,[0,*old_output_padding],groups,mask)
            node.meta['val']=(value.unsqueeze(2),*original[1:])
            for user in users:
                consumers=list(user.users);user.meta['val']=value.unsqueeze(2)
                with graph.inserting_after(user):
                    squeezed=graph.call_function(torch.ops.aten.squeeze.dim,(user,2))
                    squeezed.meta={**user.meta,'val':value}
                for consumer in consumers:consumer.replace_input_with(user,squeezed)
                for spec in program.graph_signature.output_specs:
                    if hasattr(spec.arg,'name') and spec.arg.name==user.name:spec.arg.name=squeezed.name
            records.append({'method':'lift_1d_to_2d','dimensions':dims,'original_transposed':False,'groups':groups,
                            'stride':list(stride),'padding':list(padding)})
            continue
        if transposed:output_padding=[0]*dims
        else:
            xshape=x.meta['val'].shape;dshape=dy.meta['val'].shape;wshape=weight.meta['val'].shape
            output_padding=[int(xshape[2+i]-((dshape[2+i]-1)*stride[i]-2*padding[i]+dilation[i]*(wshape[2+i]-1)+1)) for i in range(dims)]
            if any(p<0 or p>=max(stride[i],dilation[i]) for i,p in enumerate(output_padding)):
                raise ValueError('Invalid adjoint output padding')
        value=node.meta['val'][0]
        node.target=torch.ops.aten.convolution.default
        node.args=(dy,weight,None,stride,padding,dilation,not transposed,output_padding,groups)
        node.meta['val']=value
        for user in users:
            for spec in program.graph_signature.output_specs:
                if hasattr(spec.arg,'name') and spec.arg.name==user.name:spec.arg.name=node.name
            user.replace_all_uses_with(node);graph.erase_node(user)
        records.append({'method':'adjoint_forward','dimensions':dims,'original_transposed':transposed,'groups':groups,
                        'stride':list(stride),'padding':list(padding),'adjoint_output_padding':output_padding})
    graph.lint();program.graph_module.recompile();program.validate()
    return records
