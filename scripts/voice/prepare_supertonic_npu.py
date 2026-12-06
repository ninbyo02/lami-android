#!/usr/bin/env python3
"""Compile Supertonic's SM8750 HTP graphs and package the verified release pair."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile


SDK_VERSION = "2.44.0.260225"
SDK_HOST = "x86_64-linux-clang"
CPU_VECTOR_SHA256 = "20cd86fa5c6effedfda0e7cffe5b0569ca401c440a0c3a1d72bf39286c0db3fd"
FP32_VECTOR_SHA256 = "883ac868ea0275ef0e991524dc64f16b3c0376efd7c320af6b53f5b780d7c61c"
BUCKETS = {
    (32, 64): (133033984, "96a4039b75bb1059557a4be6abc823f08a43a71a35e53c196abda07b24ca5d0a"),
    (64, 128): (137027584, "86facb118fb3b5ccf5cbd656ba3e72a3b53e80ece52425d014309fb4ab3b9bdd"),
}


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def write_json(path, payload):
    path.write_text(json.dumps(payload, indent=2) + "\n", encoding="utf-8")


def tensor_shapes(text, latent):
    return {
        "noisy_latent": [1, 144, latent],
        "text_emb": [1, 256, text],
        "style_ttl": [1, 50, 256],
        "latent_mask": [1, 1, latent],
        "text_mask": [1, 1, text],
        "current_step": [1],
        "total_step": [1],
        "denoised_latent": [1, 144, latent],
    }


def fix_onnx(source, destination, text, latent):
    """Keep the convolution edge of the real latent prefix inside a padded graph."""
    import numpy as np
    import onnx

    model = onnx.load(source)
    graph = model.graph
    shapes = tensor_shapes(text, latent)
    for value in (*graph.input, *graph.output):
        dimensions = value.type.tensor_type.shape.dim
        for dimension, size in zip(dimensions, shapes[value.name], strict=True):
            dimension.dim_value = size

    prefix = "lami.bucket.edge"
    mask = "latent_mask"

    def initializer(name, values, dtype):
        qualified_name = f"{prefix}.{name}"
        graph.initializer.append(onnx.numpy_helper.from_array(np.array(values, dtype), qualified_name))
        return qualified_name

    def node(operation, inputs, output, **attributes):
        return onnx.helper.make_node(operation, inputs, [output], name=output, **attributes)

    one = initializer("one", [1.0], np.float32)
    start = initializer("start", [1], np.int64)
    end = initializer("end", [latent], np.int64)
    axis = initializer("axis", [2], np.int64)
    zero = initializer("zero", [[[0.0]]], np.float32)
    shifted_head = f"{prefix}.shifted_head"
    shifted = f"{prefix}.shifted_mask"
    last_valid = f"{prefix}.last_valid"
    invalid = f"{prefix}.invalid"
    nodes = [
        node("Slice", [mask, start, end, axis], shifted_head),
        node("Concat", [shifted_head, zero], shifted, axis=2),
        node("Sub", [mask, shifted], last_valid),
        node("Sub", [one, mask], invalid),
    ]
    producers = {output: layer for layer in graph.node for output in layer.output}
    repaired = 0
    for layer in graph.node:
        if layer.op_type == "Pad":
            mode = next((onnx.helper.get_attribute_value(attribute) for attribute in layer.attribute
                         if attribute.name == "mode"), None)
            previous = layer.input[0]
            preceding = producers[previous]
            if mode != b"edge" or preceding.op_type != "Mul" or "/vector_estimator/Tile_3_output_0" not in preceding.input:
                raise ValueError(f"Unexpected convolution padding at {layer.name}")
            name = f"{prefix}.{repaired}"
            selected = f"{name}.selected"
            edge = f"{name}.activation"
            extension = f"{name}.extension"
            filled = f"{name}.filled"
            # Select the last valid activation and extend it into the masked tail.
            nodes.extend([
                node("Mul", [previous, last_valid], selected),
                node("ReduceSum", [selected, axis], edge, keepdims=1),
                node("Mul", [edge, invalid], extension),
                node("Add", [previous, extension], filled),
            ])
            layer.input[0] = filled
            repaired += 1
        nodes.append(layer)
    if repaired != 28:
        raise ValueError(f"Expected 28 Supertonic edge pads, found {repaired}")
    del graph.node[:]
    graph.node.extend(nodes)
    onnx.checker.check_model(model)
    onnx.save_model(model, destination)


def run_logged(command, log, env):
    with log.open("w", encoding="utf-8") as stream:
        try:
            subprocess.run(command, cwd=log.parent, env=env, stdout=stream,
                           stderr=subprocess.STDOUT, check=True, timeout=300)
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired, OSError) as error:
            raise RuntimeError(f"{command[0]} failed. See {log}") from error


def inspect_context(path, text, latent):
    info = json.loads(path.read_text(encoding="utf-8"))["info"]
    if (info["backendId"] != 6 or info["socModel"] != 69 or info["numGraphs"] != 1
            or info["contextMetadata"]["info"]["dspArch"] != 79
            or not info["buildId"].startswith(f"v{SDK_VERSION}")):
        raise ValueError(f"Expected one QAIRT {SDK_VERSION} graph for SM8750 HTP v79")
    graph = info["graphs"][0]["info"]
    shapes = tensor_shapes(text, latent)
    expected_output = ("denoised_latent", shapes.pop("denoised_latent"))

    def signature(entries):
        tensors = [entry["info"] for entry in entries]
        if any(tensor["dataType"] != "QNN_DATATYPE_FLOAT_32" or
               tensor["dataFormat"] != "QNN_TENSOR_DATA_FORMAT_FLAT_BUFFER" for tensor in tensors):
            raise ValueError("Expected flat float32 graph inputs and output")
        return [(tensor["name"], tensor["dimensions"]) for tensor in tensors]

    if (graph["graphName"] != "model" or signature(graph["graphInputs"]) != list(shapes.items())
            or signature(graph["graphOutputs"]) != [expected_output]):
        raise ValueError(f"Unexpected HTP context signature in {path}")


def tool_env(library):
    return {**os.environ, "LD_LIBRARY_PATH": str(library)}


def prepare_models(args):
    sdk = args.sdk.resolve(strict=True)
    source = args.fp32_vector.resolve(strict=True)
    if sha256(source) != FP32_VECTOR_SHA256:
        raise ValueError("The FP32 vector estimator does not match the Supertonic model used for HTP")
    work = args.output_dir.resolve()
    work.mkdir(parents=True)
    tool = sdk / "bin" / SDK_HOST
    library = sdk / "lib" / SDK_HOST
    env = {
        **tool_env(library),
        "PYTHONPATH": os.pathsep.join(filter(None, [str(sdk / "lib/python"), os.environ.get("PYTHONPATH")])),
        "QNN_SDK_ROOT": str(sdk),
        "QAIRT_SDK_ROOT": str(sdk),
        "OMP_NUM_THREADS": "2",
        "OPENBLAS_NUM_THREADS": "2",
    }
    for text, latent in BUCKETS:
        folder = work / f"ve-edge-t{text}-l{latent}"
        folder.mkdir()
        onnx = folder / "estimator.onnx"
        fix_onnx(source, onnx, text, latent)
        run_logged([sys.executable, tool / "qnn-onnx-converter", "--input_network", onnx,
                    "--output_path", "model.cpp", "--float_bitwidth", "16", "--preserve_io"],
                   folder / "convert.log", env)
        run_logged([sys.executable, tool / "qnn-model-lib-generator", "-c", "model.cpp", "-b", "model.bin",
                    "-o", "lib", "-t", SDK_HOST], folder / "library.log", env)
    print(work)


def compile_contexts(args):
    sdk = args.sdk.resolve(strict=True)
    prepared = args.prepared_dir.resolve(strict=True)
    work = args.output_dir.resolve()
    work.mkdir(parents=True)
    tool = sdk / "bin" / SDK_HOST
    library = sdk / "lib" / SDK_HOST
    env = tool_env(library)
    for text, latent in BUCKETS:
        name = f"ve-edge-t{text}-l{latent}"
        target_name = f"ve-t{text}-l{latent}"
        model_library = prepared / name / "lib" / SDK_HOST / "libmodel.so"
        folder = work / name
        folder.mkdir()
        write_json(folder / "htp-graph.json", {
            "graphs": [{"graph_names": ["model"], "vtcm_mb": 8}],
            "devices": [{"soc_model": 69, "dsp_arch": "v79"}],
        })
        write_json(folder / "htp-config.json", {"backend_extensions": {
            "shared_library_path": str(library / "libQnnHtpNetRunExtensions.so"),
            "config_file_path": str(folder / "htp-graph.json"),
        }})
        run_logged([tool / "qnn-context-binary-generator", "--model", model_library,
                    "--backend", library / "libQnnHtp.so", "--config_file", folder / "htp-config.json",
                    "--binary_file", target_name, "--output_dir", folder, "--log_level", "info"],
                   folder / "compile.log", env)
        context, metadata = folder / f"{target_name}.bin", folder / "context-info.json"
        run_logged([tool / "qnn-context-binary-utility", "--context_binary", context, "--json_file", metadata],
                   folder / "context-info.log", env)
        inspect_context(metadata, text, latent)
        artifact = work / f"{name}.bin"
        context.rename(artifact)
        print(f"{sha256(artifact)}  {artifact}", flush=True)


def package_contexts(args):
    if sha256(args.cpu_vector) != CPU_VECTOR_SHA256:
        raise ValueError("The CPU vector estimator does not match the verified Supertonic 3 Light5 model")
    destination = args.output_dir.resolve()
    if destination.exists():
        raise FileExistsError(destination)
    destination.parent.mkdir(parents=True, exist_ok=True)
    manifest = {
        "version": 1,
        "backend": "qnn-htp",
        "soc": "SM8750",
        "qairtVersion": SDK_VERSION,
        "vectorEstimatorSha256": CPU_VECTOR_SHA256,
        "buckets": [],
    }
    with tempfile.TemporaryDirectory(prefix=".supertonic-npu-", dir=destination.parent) as temp:
        staged = Path(temp) / "payload"
        staged.mkdir()
        for (text, latent), (size, digest) in BUCKETS.items():
            filename = f"ve-edge-t{text}-l{latent}.bin"
            context = staged / filename
            shutil.copyfile(args.contexts / filename, context)
            if context.stat().st_size != size or sha256(context) != digest:
                raise ValueError(f"{filename} does not match the device-verified HTP context")
            manifest["buckets"].append({
                "textTokens": text, "latentFrames": latent, "file": filename, "sha256": digest, "bytes": size,
            })
        write_json(staged / "manifest.json", manifest)
        staged.rename(destination)
    print(destination)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(required=True)
    prepare_parser = commands.add_parser("prepare", help="Build the libraries in the QAIRT 2.44 Python environment")
    prepare_parser.add_argument("--sdk", required=True, type=Path)
    prepare_parser.add_argument("--fp32-vector", required=True, type=Path)
    prepare_parser.add_argument("--output-dir", required=True, type=Path, help="New directory for model libraries")
    prepare_parser.set_defaults(action=prepare_models)
    compile_parser = commands.add_parser("compile", help="Compile the HTP contexts on the host from prepared libraries")
    compile_parser.add_argument("--sdk", required=True, type=Path)
    compile_parser.add_argument("--prepared-dir", required=True, type=Path)
    compile_parser.add_argument("--output-dir", required=True, type=Path, help="New directory for contexts and build logs")
    compile_parser.set_defaults(action=compile_contexts)
    package_parser = commands.add_parser("package", help="Package the two device-verified contexts for LAMI")
    package_parser.add_argument("--contexts", required=True, type=Path)
    package_parser.add_argument("--cpu-vector", required=True, type=Path)
    package_parser.add_argument("--output-dir", required=True, type=Path, help="New directory for the app payload")
    package_parser.set_defaults(action=package_contexts)
    args = parser.parse_args()
    try:
        args.action(args)
    except (OSError, ValueError, RuntimeError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
