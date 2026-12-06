#!/usr/bin/env python3
"""Wrap a QAIRT Qwen PCM context for ORT and compare strict QNN EP on Android."""

import argparse
import hashlib
import json
import math
import re
import shlex
import statistics
import subprocess
import sys
import tempfile
import uuid
import wave
from array import array
from pathlib import Path


def sha256(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def read_pcm(path):
    samples = array("f", path.read_bytes())
    if sys.byteorder != "little":
        samples.byteswap()
    return samples


def write_wav(path, samples):
    encoded = array("h", (round(min(max(sample, -1), 1) * 32767) for sample in samples))
    if sys.byteorder != "little":
        encoded.byteswap()
    with wave.open(str(path), "wb") as stream:
        stream.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
        stream.writeframes(encoded.tobytes())


def prepare_gpu(args):
    import onnx
    from onnx import TensorProto, helper, numpy_helper

    from qwen3_tts_qnn_decoder import prepare_int32_codes

    source = args.onnx.resolve(strict=True)
    output = args.output.resolve()
    if output.exists() or not 2 <= args.frames <= 256:
        raise ValueError("Expected a new output path and a valid fixed frame count")
    with tempfile.TemporaryDirectory() as scratch:
        narrowed = Path(scratch) / "int32.onnx"
        prepare_int32_codes(source, narrowed, args.frames)
        model = onnx.load(narrowed)
    graph = model.graph
    constants = {item.name: item for item in graph.initializer}
    producers = {name: node for node in graph.node for name in node.output}
    consumers = {}
    for node in graph.node:
        for name in node.input:
            consumers.setdefault(name, []).append(node)

    def scalar(name, expected):
        tensor = constants.get(name)
        return (tensor is not None and not tensor.dims and tensor.data_type == TensorProto.FLOAT and
                math.isclose(float(numpy_helper.to_array(tensor)), expected, rel_tol=2e-8))

    def next_op(previous, kind):
        successors = consumers.get(previous.output[0], [])
        if len(successors) != 1 or successors[0].op_type != kind:
            raise ValueError("Unexpected exact GELU pattern")
        return successors[0]

    def other_input(node, link):
        values = [name for name in node.input if name != link]
        if len(node.input) != 2 or len(values) != 1:
            raise ValueError("Unexpected exact GELU inputs")
        return values[0]

    removed = set()
    replaced = {}
    for erf in (node for node in graph.node if node.op_type == "Erf"):
        div = producers[erf.input[0]]
        add = next_op(erf, "Add")
        scale = next_op(add, "Mul")
        mul = next_op(scale, "Mul")
        if (div.op_type != "Div" or len(div.input) != 2 or next_op(div, "Erf") != erf or
                not scalar(div.input[1], math.sqrt(2)) or
                not scalar(other_input(add, erf.output[0]), 1) or
                not scalar(other_input(scale, add.output[0]), 0.5) or
                other_input(mul, scale.output[0]) != div.input[0]):
            raise ValueError("Erf is not part of an exact GELU")
        removed.update(node.output[0] for node in (div, erf, add, scale))
        # ORT 1.23 QNN supports Gelu but has no standalone Erf builder. The
        # Microsoft-domain Gelu is exact and can coexist with the ONNX 18 graph.
        replaced[mul.output[0]] = helper.make_node(
            "Gelu", [div.input[0]], list(mul.output), name=mul.name, domain="com.microsoft")

    if len(replaced) != 2 or any(item.domain == "com.microsoft" for item in model.opset_import):
        raise ValueError("Expected two exact GELU patterns in the original fixed decoder")
    nodes = [replaced.get(node.output[0], node) for node in graph.node if node.output[0] not in removed]
    value_info = [item for item in graph.value_info if item.name not in removed]
    del graph.node[:]
    del graph.value_info[:]
    graph.node.extend(nodes)
    graph.value_info.extend(value_info)
    model.opset_import.append(helper.make_opsetid("com.microsoft", 1))
    onnx.checker.check_model(model)
    onnx.save(model, output)
    print(json.dumps({"source_sha256": sha256(source), "model_sha256": sha256(output),
                      "frames": args.frames, "gelu_fusions": len(replaced)}, indent=2))


def prepare_adreno(args):
    import numpy as np
    import onnx
    from onnx import helper, numpy_helper

    source = args.onnx.resolve(strict=True)
    output = args.output.resolve()
    if output.exists():
        raise ValueError("Expected a new output path")
    model = onnx.load(source)
    graph = model.graph
    shapes = {item.name: tuple(dim.dim_value for dim in item.type.tensor_type.shape.dim)
              for item in (*graph.input, *graph.value_info, *graph.output)}
    initializers = {item.name: item for item in graph.initializer}
    if len(graph.input) != 1 or graph.input[0].name != "codes" or len(graph.output) != 1 or graph.output[0].name != "pcm":
        raise ValueError("Expected the fixed-shape Qwen waveform decoder")

    # The export uses allowzero on inferred shapes. QNN requires the default
    # setting, which has identical semantics when every dimension is positive.
    reshape_count = 0
    allowzero_count = 0
    replacements = {}
    transposes = {"node_convolution_3": 5, "node_convolution_4": 4, "node_convolution_5": 3}
    for node in graph.node:
        if node.op_type == "Reshape":
            initializer = initializers[node.input[1]]
            original = numpy_helper.to_array(initializer)
            if np.any(original < 0):
                shape = shapes[node.output[0]]
                if (any(dim <= 0 for dim in shape) or np.prod(shapes[node.input[0]]) != np.prod(shape) or
                        len(shape) != len(original) or any(a not in {-1, b} for a, b in zip(original, shape, strict=True))):
                    raise ValueError(f"Unexpected fixed Reshape at {node.name}")
                initializer.CopyFrom(numpy_helper.from_array(np.asarray(shape, dtype=np.int64), name=initializer.name))
                reshape_count += 1
            if any(item.name == "allowzero" and helper.get_attribute_value(item) == 1 for item in node.attribute):
                if np.any(numpy_helper.to_array(initializer) <= 0):
                    raise ValueError(f"Cannot remove allowzero from {node.name}")
                attributes = [item for item in node.attribute if item.name != "allowzero"]
                del node.attribute[:]
                node.attribute.extend(attributes)
                allowzero_count += 1
        if node.name not in transposes:
            continue
        stride = transposes[node.name]
        attributes = {item.name: helper.get_attribute_value(item) for item in node.attribute}
        if node.op_type != "ConvTranspose" or attributes != {"group": 1, "auto_pad": b"NOTSET", "strides": [stride],
                "pads": [0, 0], "output_padding": [0], "dilations": [1], "kernel_shape": [2 * stride]}:
            raise ValueError(f"Unexpected transposed convolution at {node.name}")
        inputs, weights, bias = node.input
        weights = numpy_helper.to_array(initializers[weights])
        bias = numpy_helper.to_array(initializers[bias])
        in_channels, out_channels, taps = weights.shape
        batch, channels, length = shapes[inputs]
        result, = node.output
        if (channels != in_channels or taps != 2 * stride or bias.shape != (out_channels,) or
                shapes[result] != (batch, out_channels, (length + 1) * stride)):
            raise ValueError(f"Unexpected transposed convolution shape at {node.name}")

        # Each phase p combines x[t-1] * weight[stride+p] and x[t] * weight[p].
        # A two-tap convolution produces every phase at input rate, including the tail.
        phases = np.stack((weights[:, :, stride:], weights[:, :, :stride]), axis=-1)
        kernels = phases.transpose(1, 2, 0, 3).reshape(out_channels * stride, in_channels, 2).copy()
        prefix = node.name + "_polyphase"
        constants = {"weight": kernels, "bias": np.repeat(bias, stride),
                     "phase_shape": np.asarray([batch, out_channels, stride, length + 1], dtype=np.int64),
                     "pcm_shape": np.asarray(shapes[result], dtype=np.int64)}
        for name, data in constants.items():
            graph.initializer.append(numpy_helper.from_array(data, name=prefix + "_" + name))
        conv, phases, interleaved = (prefix + "_" + name for name in ("conv", "phases", "interleaved"))
        replacements[node.name] = [
            helper.make_node("Conv", [inputs, prefix + "_weight", prefix + "_bias"], [conv],
                             name=prefix + "_conv", pads=[1, 1], kernel_shape=[2]),
            helper.make_node("Reshape", [conv, prefix + "_phase_shape"], [phases], name=prefix + "_reshape"),
            helper.make_node("Transpose", [phases], [interleaved], name=prefix + "_transpose", perm=[0, 1, 3, 2]),
            helper.make_node("Reshape", [interleaved, prefix + "_pcm_shape"], [result], name=prefix + "_interleave"),
        ]

    if reshape_count != 2 or allowzero_count != 32 or replacements.keys() != transposes.keys():
        raise ValueError("Expected 32 fixed Reshapes and three rejected transposed convolutions")
    nodes = [node for original in graph.node for node in replacements.get(original.name, [original])]
    del graph.node[:]
    graph.node.extend(nodes)
    onnx.checker.check_model(model)
    onnx.save(model, output)
    print(json.dumps({"source_sha256": sha256(source), "model_sha256": sha256(output),
                      "static_reshape_initializers": reshape_count, "static_reshape_nodes": allowzero_count,
                      "polyphase_convolutions": len(replacements)}, indent=2))


def wrap(args):
    import onnx
    from onnx import TensorProto, helper

    context = args.context.resolve(strict=True)
    output = args.output.resolve()
    if output.exists() or output.parent != context.parent:
        raise ValueError("The new ONNX wrapper must be next to the external QNN context")
    if sha256(context) != args.context_sha256:
        raise ValueError("QNN context hash mismatch")
    info = json.loads(args.context_info.read_text(encoding="utf-8"))["info"]
    if (info["backendId"] != 6 or info["socModel"] != 69 or info["numGraphs"] != 1 or
            info["contextMetadata"]["info"]["dspArch"] != 79):
        raise ValueError("Expected one SM8750 HTP context graph")
    graph = info["graphs"][0]["info"]
    input_info = graph["graphInputs"][0]["info"]
    output_info = graph["graphOutputs"][0]["info"]
    shape = input_info["dimensions"]
    if (graph["numGraphInputs"] != 1 or graph["numGraphOutputs"] != 1 or
            len(shape) != 3 or shape[:2] != [1, 16] or not 2 <= shape[2] <= 256 or
            input_info["name"] != "codes" or input_info["dataType"] != "QNN_DATATYPE_INT_64" or
            output_info["name"] != "pcm" or output_info["dataType"] != "QNN_DATATYPE_FLOAT_32" or
            output_info["dimensions"] != [1, 1, shape[2] * 1920]):
        raise ValueError("Unexpected QNN PCM decoder graph contract")
    node = helper.make_node(
        "EPContext", ["codes"], ["pcm"], name=graph["graphName"], domain="com.microsoft",
        source="QNNExecutionProvider", partition_name=graph["graphName"], embed_mode=0,
        main_context=1, ep_cache_context=context.name, ep_sdk_version=info["buildId"],
    )
    model = helper.make_model(helper.make_graph(
        [node], "Qwen3-TTS decoder", [helper.make_tensor_value_info("codes", TensorProto.INT64, shape)],
        [helper.make_tensor_value_info("pcm", TensorProto.FLOAT, output_info["dimensions"])],
    ), opset_imports=[helper.make_opsetid("", 18), helper.make_opsetid("com.microsoft", 1)], ir_version=10)
    onnx.checker.check_model(model)
    onnx.save(model, output)
    print(json.dumps({"model_sha256": sha256(output), "context_sha256": sha256(context),
                      "context_file": context.name, "frames": shape[2], "graph": graph["graphName"],
                      "qairt_build": info["buildId"]}, indent=2))


def run(args):
    if not args.serial or not (1 <= args.threads <= 8 and 1 <= args.warmups <= 20 and 2 <= args.repeats <= 100):
        raise ValueError("Invalid serial, thread count or repeat counts")
    if not math.isfinite(args.max_abs) or args.max_abs <= 0 or not math.isfinite(args.max_rms) or args.max_rms <= 0:
        raise ValueError("PCM comparison tolerances must be finite and positive")
    if args.backend == "npu" and args.context is None:
        raise ValueError("Pass the HTP context referenced by the ONNX wrapper")
    if args.context is not None and args.backend != "npu":
        raise ValueError("External QAIRT contexts are used only by the NPU route")
    sdk = args.sdk.resolve(strict=True)
    arm = sdk / "lib/aarch64-android"
    output = args.output_dir.resolve()
    output.mkdir(parents=True)
    remote = "/data/local/tmp/lami-qwen-ort-" + uuid.uuid4().hex
    adb = [args.adb, "-s", args.serial]

    def device(*argv, timeout=30):
        return subprocess.check_output([*adb, *argv], text=True, timeout=timeout).strip()

    if device("shell", "getprop", "ro.soc.model") != "SM8750" or device("shell", "getprop", "ro.product.cpu.abi") != "arm64-v8a":
        raise RuntimeError("Benchmark requires a connected arm64 SM8750 Android device")
    paths = {"runner": args.runner, "liblami_onnxruntime_qnn.so": args.runtime, "decoder.onnx": args.model,
             "codes.i64le": args.codes}
    if args.backend == "gpu":
        paths["libQnnGpu.so"] = arm / "libQnnGpu.so"
    if args.backend == "npu":
        for name in ("libQnnHtp.so", "libQnnSystem.so", "libQnnHtpV79Stub.so", "libQnnHtpPrepare.so"):
            paths[name] = arm / name
        paths["libQnnHtpV79Skel.so"] = sdk / "lib/hexagon-v79/unsigned/libQnnHtpV79Skel.so"
        if not re.fullmatch(r"[A-Za-z0-9_-]+\.bin", args.context.name):
            raise ValueError("Unsafe QNN context filename")
        paths[args.context.name] = args.context
    hashes = {name: sha256(path) for name, path in paths.items()}
    if args.model_sha256 and hashes["decoder.onnx"] != args.model_sha256:
        raise ValueError("ONNX decoder hash mismatch")
    device("shell", "mkdir", "-m", "700", remote)
    try:
        for name, path in paths.items():
            device("push", str(path), f"{remote}/{name}", timeout=180)
            if device("shell", "sha256sum", f"{remote}/{name}").split()[0] != hashes[name]:
                raise RuntimeError(f"Device payload hash mismatch for {name}")
        device("shell", "chmod", "700", f"{remote}/runner")
        provider = {"cpu": "-", "gpu": f"{remote}/libQnnGpu.so", "npu": f"{remote}/libQnnHtp.so"}[args.backend]
        arguments = [f"{remote}/runner", f"{remote}/decoder.onnx", f"{remote}/codes.i64le", f"{remote}/pcm.f32le",
                     args.backend, f"{remote}/liblami_onnxruntime_qnn.so", provider,
                     str(args.threads), str(args.warmups), str(args.repeats), f"{remote}/ort"]
        command = f"LD_LIBRARY_PATH={remote} ADSP_LIBRARY_PATH={remote} {shlex.join(arguments)}"
        with (output / "device.log").open("w", encoding="utf-8") as log:
            completed = subprocess.run([*adb, "shell", command], stdout=log, stderr=subprocess.STDOUT, timeout=600)
        if completed.returncode != 0:
            raise RuntimeError(f"Strict ORT route did not run. See {output / 'device.log'}")
        text = (output / "device.log").read_text(encoding="utf-8")
        profile = re.search(r"^profile_path=(.+)$", text, re.MULTILINE)
        if profile is None or not profile[1].startswith(f"{remote}/ort_"):
            raise RuntimeError("Missing ORT profile output")
        for source, target in ((profile[1], "ort-profile.json"), (f"{remote}/pcm.f32le", "pcm.f32le")):
            device("pull", source, str(output / target), timeout=90)
    finally:
        subprocess.run([*adb, "shell", "rm", "-rf", remote], timeout=30, check=False)

    trace = json.loads((output / "ort-profile.json").read_text(encoding="utf-8"))
    provider_names = sorted({event["args"]["provider"] for event in trace
                             if event.get("cat") == "Node" and "provider" in event.get("args", {})})
    expected = "CPUExecutionProvider" if args.backend == "cpu" else "QNNExecutionProvider"
    if provider_names != [expected]:
        raise RuntimeError(f"Unexpected ORT profile assignment: {provider_names}")
    timings = [float(value) for value in re.findall(r"^warm_ms=(\S+)$", text, re.MULTILINE)]
    load = re.search(r"^decoder .* capacity=(\d+) load_ms=(\S+)$", text, re.MULTILINE)
    if (load is None or len(timings) != args.repeats or
            not all(math.isfinite(value) and value > 0 for value in (float(load[2]), *timings))):
        raise RuntimeError("Missing or invalid timing measurements")
    pcm, reference = (read_pcm(path) for path in (output / "pcm.f32le", args.reference_pcm))
    if not pcm or len(pcm) != len(reference) or not all(math.isfinite(value) for value in (*pcm, *reference)):
        raise RuntimeError("PCM reference and candidate must be finite and have equal lengths")
    write_wav(output / "reference.wav", reference)
    write_wav(output / "candidate.wav", pcm)
    difference = [abs(left - right) for left, right in zip(pcm, reference, strict=True)]
    peak = max(difference)
    rms = math.sqrt(sum(delta * delta for delta in difference) / len(difference))
    quality_passed = peak <= args.max_abs and rms <= args.max_rms
    report = {"scope": "same-code Android PCM decoder, resident forward including host buffer transfers",
              "backend": args.backend, "profiles": provider_names, "frames_capacity": int(load[1]),
              "load_ms": float(load[2]), "repeats_ms": timings,
              "median_ms": statistics.median(timings), "pcm_samples": len(pcm), "max_abs": peak, "rms": rms,
              "pcm_limits": {"max_abs": args.max_abs, "rms": args.max_rms}, "quality_passed": quality_passed,
              "reference_sha256": sha256(args.reference_pcm), "candidate_sha256": sha256(output / "pcm.f32le"),
              "payload_sha256": hashes}
    result = json.dumps(report, indent=2) + "\n"
    (output / "report.json").write_text(result, encoding="utf-8")
    print(result, end="")
    if not quality_passed:
        raise SystemExit("QNN route executed, but waveform parity did not pass")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    gpu = sub.add_parser("prepare-gpu")
    gpu.add_argument("--onnx", type=Path, required=True)
    gpu.add_argument("--output", type=Path, required=True)
    gpu.add_argument("--frames", type=int, required=True)
    gpu.set_defaults(func=prepare_gpu)
    adreno = sub.add_parser("prepare-adreno")
    adreno.add_argument("--onnx", type=Path, required=True)
    adreno.add_argument("--output", type=Path, required=True)
    adreno.set_defaults(func=prepare_adreno)
    wrapper = sub.add_parser("wrap-htp")
    wrapper.add_argument("--context", type=Path, required=True)
    wrapper.add_argument("--context-info", type=Path, required=True)
    wrapper.add_argument("--context-sha256", required=True)
    wrapper.add_argument("--output", type=Path, required=True)
    wrapper.set_defaults(func=wrap)
    device = sub.add_parser("benchmark")
    device.add_argument("--backend", choices=("cpu", "gpu", "npu"), required=True)
    for key in ("runner", "runtime", "model", "codes", "reference-pcm", "sdk", "output-dir"):
        device.add_argument(f"--{key}", type=Path, required=True)
    device.add_argument("--context", type=Path)
    device.add_argument("--model-sha256")
    device.add_argument("--adb", default="adb")
    device.add_argument("--serial", required=True)
    device.add_argument("--threads", type=int, default=2)
    device.add_argument("--warmups", type=int, default=2)
    device.add_argument("--repeats", type=int, default=7)
    device.add_argument("--max-abs", type=float, default=2e-3)
    device.add_argument("--max-rms", type=float, default=1e-4)
    device.set_defaults(func=run)
    args = parser.parse_args()
    args.func(args)


if __name__ == "__main__":
    main()
