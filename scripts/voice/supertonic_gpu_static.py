"""Specialize ONNX2Torch's shape controls without freezing tensor input data.

Only constants and Shape results are folded. Other controls must derive entirely
from those values. The caller validates changing tensor data at the fixed shape.
No installed library or source model is modified.
"""

from collections import Counter
import copy


def specialize(graph, values):
    import torch
    import torch.nn.functional as functional
    from onnx2torch.node_converters.pad import _onnx_padding_to_torch, _torch_padding_to_mode_format
    from onnx2torch.node_converters.slice import _get_slices

    graph = copy.deepcopy(graph)
    interpreter = torch.fx.Interpreter(graph, garbage_collect_values=False)
    interpreter.run(*values)
    captured = interpreter.env
    static = {}
    for node in graph.graph.nodes:
        kind = type(graph.get_submodule(node.target)).__name__ if node.op == "call_module" else None
        static[node] = node.op == "get_attr" or kind == "OnnxShape" or (
            node.op in ("call_module", "call_function", "call_method")
            and all(static[parent] for parent in node.all_input_nodes)
        )

    controls = {"OnnxSlice", "OnnxReshape", "OnnxPadDynamic", "OnnxExpand", "OnnxTile",
                "OnnxSqueezeDynamicAxes", "OnnxSplit13"}
    counts = Counter()

    class StaticControl(torch.nn.Module):
        def __init__(self, kind, module, args, result):
            super().__init__()
            self.kind = kind
            if kind == "OnnxSlice":
                controls = (*args[1:], *([None] * (5 - len(args))))
                flip, positive, negative = _get_slices(*controls)
                def python_slices(items):
                    return tuple(slice(*(None if value is None else int(value)
                                         for value in (item.start, item.stop, item.step)))
                                 if isinstance(item, slice) else item for item in items)
                self.flip = tuple(int(axis) for axis in flip)
                self.positive = python_slices(positive)
                self.negative = python_slices(negative)
            elif kind == "OnnxReshape":
                self.shape = tuple(args[0].shape[i] if int(size) == 0 else int(size)
                                   for i, size in enumerate(args[1]))
            elif kind == "OnnxPadDynamic":
                self.mode = module.mode
                self.pads = tuple(_torch_padding_to_mode_format(_onnx_padding_to_torch(args[1].tolist()), self.mode))
                self.value = float(args[2]) if len(args) > 2 else 0.0
            elif kind == "OnnxExpand":
                self.shape = tuple(result.shape)
            elif kind == "OnnxTile":
                self.repeats = tuple(int(size) for size in args[1])
            elif kind == "OnnxSqueezeDynamicAxes":
                self.axes = tuple(sorted((int(axis) for axis in args[1]), reverse=True)) if len(args) > 1 and args[1] is not None else ()
            elif kind == "OnnxSplit13":
                self.axis = module.axis
                self.sections = tuple(int(size) for size in args[1]) if len(args) > 1 and args[1] is not None else args[0].shape[module.axis] // module.num_splits

        def forward(self, tensor):
            if self.kind == "OnnxSlice":
                if self.flip:
                    tensor = torch.flip(tensor, self.flip)
                if self.positive:
                    tensor = tensor[self.positive]
                if self.negative:
                    tensor = tensor[self.negative]
                return tensor
            if self.kind == "OnnxReshape":
                return torch.reshape(tensor, self.shape)
            if self.kind == "OnnxPadDynamic":
                # LiteRT lowers replicate pad to GATHER_ND, unsupported by its
                # Android GPU delegate. Edge slices + concatenation are exact.
                if self.mode == "replicate":
                    for pair in range(len(self.pads) // 2):
                        before, after = self.pads[2 * pair:2 * pair + 2]
                        if before < 0 or after < 0:
                            raise ValueError("Negative replicate padding is not specialized")
                        axis = tensor.ndim - 1 - pair
                        pieces = ([tensor.narrow(axis, 0, 1)] * before + [tensor]
                                  + [tensor.narrow(axis, tensor.shape[axis] - 1, 1)] * after)
                        if len(pieces) > 1:
                            tensor = torch.cat(pieces, dim=axis)
                    return tensor
                return functional.pad(tensor, self.pads, self.mode, self.value)
            if self.kind == "OnnxExpand":
                tensor = tensor.reshape((1,) * (len(self.shape) - tensor.ndim) + tuple(tensor.shape))
                for axis, wanted in enumerate(self.shape):
                    if tensor.shape[axis] != wanted:
                        if tensor.shape[axis] != 1:
                            raise ValueError("Unexpected Expand dimension")
                        tensor = torch.cat([tensor] * wanted, dim=axis)
                return tensor
            if self.kind == "OnnxTile":
                tensor = tensor.reshape((1,) * (len(self.repeats) - tensor.ndim) + tuple(tensor.shape))
                for axis, repeats in enumerate(self.repeats):
                    if repeats != 1:
                        if repeats < 1:
                            raise ValueError("Nonpositive Tile repeat is not specialized")
                        tensor = torch.cat([tensor] * repeats, dim=axis)
                return tensor
            if self.kind == "OnnxSqueezeDynamicAxes":
                if not self.axes:
                    return torch.squeeze(tensor)
                for axis in self.axes:
                    tensor = torch.squeeze(tensor, dim=axis)
                return tensor
            if self.kind == "OnnxSplit13":
                return torch.split(tensor, self.sections, self.axis)
            raise RuntimeError(self.kind)

    for index, node in enumerate(list(graph.graph.nodes)):
        if node.op in ("placeholder", "output", "get_attr"):
            continue
        result = captured[node]
        # Fold small shape/control constants. Large frozen weights remain in
        # their original modules; there is no folding of input tensor data.
        if static[node] and isinstance(result, torch.Tensor) and result.numel() <= 8192:
            name = f"light5_constant_{index}"
            graph.register_buffer(name, result.detach().clone())
            with graph.graph.inserting_before(node):
                replacement = graph.graph.get_attr(name)
            node.replace_all_uses_with(replacement)
            captured[replacement] = result
            static[replacement] = True
            graph.graph.erase_node(node)
            counts["folded_shape_or_constant"] += 1
        elif node.op == "call_module":
            module = graph.get_submodule(node.target)
            kind = type(module).__name__
            if kind not in controls:
                continue
            control_nodes = []
            torch.fx.map_arg(node.args[1:], lambda parent: control_nodes.append(parent))
            if not all(static[parent] for parent in control_nodes):
                raise ValueError(f"Cannot specialize data-dependent controls: {node.target}")
            actual_args = torch.fx.map_arg(node.args, lambda parent: captured[parent])
            name = f"light5_control_{index}"
            graph.add_submodule(name, StaticControl(kind, module, actual_args, result))
            node.target = name
            node.args = (node.args[0],)
            counts[kind] += 1
    graph.graph.eliminate_dead_code()
    graph.graph.lint()
    graph.recompile()
    graph.delete_all_unused_submodules()
    return graph, dict(counts)
