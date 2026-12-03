#!/usr/bin/env python3
"""Train a weather-intent scorer over Laya v2's frozen encoder and export its trial graph."""

import argparse
import importlib.util
import json
from pathlib import Path

import numpy as np

from laya_weather_training_data import additional_training_rows, training_rows


HERE = Path(__file__).resolve().parent
DEFAULT_TRAINING = HERE.parents[1] / "laya-lami-train"
CONTEXT_LENGTH = 256


def load_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def checkpoint_dir(training_dir):
    return training_dir / "releases/laya-lami-v2"


def encode_setup(training_dir):
    from laya.agent import Agent
    from laya.common import build_sequence
    from transformers import AutoTokenizer

    checkpoint = checkpoint_dir(training_dir)
    tokenizer = AutoTokenizer.from_pretrained(checkpoint / "tokenizer", local_files_only=True)
    question = Agent._to_internal(load_json(HERE / "laya_weather_question.json"))

    def encode(text):
        return build_sequence(tokenizer, text, question, CONTEXT_LENGTH, 180)

    return tokenizer, encode


def load_encoder(training_dir, device):
    from safetensors.torch import load_file

    checkpoint = checkpoint_dir(training_dir)
    spec = importlib.util.spec_from_file_location("laya_release_common", checkpoint / "rl_common.py")
    release_common = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(release_common)
    model = release_common.build_model(
        load_json(checkpoint / "rl_agent_config.json"), encoder_dir=str(checkpoint / "encoder")
    )
    model.load_state_dict(load_file(checkpoint / "model.safetensors"), strict=True)
    model.encoder.config.reference_compile = False
    return model.encoder.eval().to(device)


def tensors(tokenizer, encode, texts):
    ids = np.full((len(texts), CONTEXT_LENGTH), tokenizer.pad_token_id, dtype=np.int64)
    attention = np.zeros_like(ids)
    marker_positions = np.empty((len(texts), 5), dtype=np.int64)
    for row, text in enumerate(texts):
        tokens, markers = encode(text)
        ids[row, :len(tokens)] = tokens
        attention[row, :len(tokens)] = 1
        marker_positions[row] = markers
    return ids, attention, marker_positions


def train_weights(args):
    import torch
    from torch import nn

    torch.set_num_threads(6)
    torch.manual_seed(82349)
    device = args.device or ("cuda:0" if torch.cuda.is_available() else "cpu")
    encoder = load_encoder(args.training_dir, device)
    tokenizer, encode = encode_setup(args.training_dir)
    prefix_length = len(encode("")[0]) - 1
    rows = training_rows() + additional_training_rows()
    saved_features = []
    with torch.no_grad():
        for offset in range(0, len(rows), args.batch_size):
            texts = [row[1] for row in rows[offset:offset + args.batch_size]]
            ids, attn, _ = tensors(tokenizer, encode, texts)
            token_ids = torch.from_numpy(ids).to(device)
            attention = torch.from_numpy(attn).to(device)
            hidden = encoder(input_ids=token_ids, attention_mask=attention).last_hidden_state
            positions = torch.arange(CONTEXT_LENGTH, device=device)[None, :]
            request = (positions >= prefix_length) & (positions < (attention.sum(1) - 1)[:, None])
            pooled = (hidden * request[:, :, None]).sum(1) / request.sum(1)[:, None]
            saved_features.append(pooled.float().cpu())

    x = torch.cat(saved_features)
    targets = torch.tensor([row[0] for row in rows], dtype=torch.float32)
    mean, scale = x.mean(0), x.std(0).clamp(min=0.03)
    scaled = (x - mean) / scale
    weights = nn.Parameter(torch.zeros(scaled.shape[1]))
    bias = nn.Parameter(torch.zeros(1))
    optimizer = torch.optim.LBFGS([weights, bias], max_iter=160, line_search_fn="strong_wolfe")

    def objective():
        optimizer.zero_grad()
        loss = nn.functional.binary_cross_entropy_with_logits(scaled @ weights + bias, targets)
        loss = loss + args.regularization * weights.square().sum()
        loss.backward()
        return loss

    optimizer.step(objective)
    unscaled = (weights / scale).detach()
    args.output.parent.mkdir(parents=True, exist_ok=True)
    np.savez(args.output, weights=unscaled.numpy(), bias=(bias.detach() - mean @ unscaled).numpy())
    print(f"Trained weather head on {len(rows)} rows using the frozen Laya encoder.", flush=True)


def add_weather_graph(graph, prefix_length, weights, bias):
    from onnx import helper, numpy_helper

    # Keep the original action branch's inputs and output, including all five marker positions.
    # The new routing output is a learned margin over the request token states.
    for node in graph.node:
        for index, name in enumerate(node.input):
            if name == "logits":
                node.input[index] = "laya_base_logits"
        for index, name in enumerate(node.output):
            if name == "logits":
                node.output[index] = "laya_base_logits"

    dims = CONTEXT_LENGTH - 1 - prefix_length
    weights = np.asarray(weights, dtype=np.float32).reshape(768)
    bias = float(np.asarray(bias).reshape(-1)[0])
    slots = np.array([0.5, -0.5, -0.5, -0.5, -0.5], dtype=np.float32)
    constants = {
        "weather_axis": np.array([1], dtype=np.int64),
        "weather_start": np.array([prefix_length], dtype=np.int64),
        "weather_end": np.array([CONTEXT_LENGTH - 1], dtype=np.int64),
        "weather_next_start": np.array([prefix_length + 1], dtype=np.int64),
        "weather_next_end": np.array([CONTEXT_LENGTH], dtype=np.int64),
        "weather_mask_shape": np.array([1, dims, 1], dtype=np.int64),
        "weather_count_min": np.array(1.0, dtype=np.float32),
        "weather_weights": weights[:, None] * slots[None, :],
        "weather_bias": bias * slots,
    }
    graph.initializer.extend(numpy_helper.from_array(value, name=key) for key, value in constants.items())
    # Position N is a text token iff N+1 is still attended. This excludes the final separator.
    operations = [
        ("Slice", ["layer_norm_44", "weather_start", "weather_end", "weather_axis"], "weather_states"),
        ("Slice", ["attention_mask", "weather_next_start", "weather_next_end", "weather_axis"], "weather_mask_ids"),
        ("Cast", ["weather_mask_ids"], "weather_mask"),
        ("Reshape", ["weather_mask", "weather_mask_shape"], "weather_mask_3d"),
        ("Mul", ["weather_states", "weather_mask_3d"], "weather_attended_states"),
        ("ReduceSum", ["weather_attended_states", "weather_axis"], "weather_sum"),
        ("ReduceSum", ["weather_mask", "weather_axis"], "weather_count"),
        ("Clip", ["weather_count", "weather_count_min"], "weather_nonzero_count"),
        ("Div", ["weather_sum", "weather_nonzero_count"], "weather_embedding"),
        ("Gemm", ["weather_embedding", "weather_weights", "weather_bias"], "logits"),
    ]
    for op, inputs, output in operations:
        attrs = {"to": 1} if op == "Cast" else {}
        if output == "weather_sum":
            attrs["keepdims"] = 0
        graph.node.append(helper.make_node(op, inputs, [output], name=f"trial_{output}", **attrs))


def export_graph(args):
    import onnx

    _, encode = encode_setup(args.training_dir)
    ids, markers = encode("")
    assert len(markers) == 5 and len(ids) < CONTEXT_LENGTH
    config = {
        "version": 1,
        "input_ids": ids[:-1],
        "marker_positions": markers,
        "minimum_weather_margin": args.minimum_weather_margin,
        "maximum_other_margin": args.maximum_other_margin,
    }
    source = args.training_dir / "evaluation-20261006/qnn-htp-context-finite-train50-v79-qairt2.50.40/fixed256.onnx"
    graph = onnx.load(source, load_external_data=False)
    with np.load(args.weights) as head:
        add_weather_graph(graph.graph, len(ids) - 1, head["weights"], head["bias"])
    onnx.checker.check_model(graph)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    onnx.save(graph, args.output_dir / "weather-router.onnx")
    write_json(args.output_dir / "weather-router.json", config)


def calibration_rows():
    # Sample both outcomes and all intent families using training rows only.
    rows = training_rows() + additional_training_rows()
    families = dict.fromkeys((row[0], row[2]) for row in rows)
    for label_family in families:
        group = [row for row in rows if (row[0], row[2]) == label_family]
        yield from group[:5]


def evaluation_rows(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


def save_inputs(tokenizer, encode, texts, directory, relative_paths):
    directory.mkdir(parents=True, exist_ok=True)
    ids, mask, markers = tensors(tokenizer, encode, texts)
    lines = []
    for index in range(len(texts)):
        data = {
            "input_ids": ids[index].astype("<i4"),
            "attention_mask": mask[index].astype("<i4"),
            "marker_pos": markers[index].astype("<i4"),
            "marker_mask": np.ones(5, dtype=np.uint8),
        }
        items = []
        for name, values in data.items():
            path = directory / f"{index:04d}_{name}.raw"
            values.tofile(path)
            items.append(f"{name}:={path.name if relative_paths else path.resolve()}")
        lines.append(" ".join(items))
    (directory / "input_list.txt").write_text("\n".join(lines) + "\n", encoding="utf-8")


def encode_inputs(args):
    tokenizer, encode = encode_setup(args.training_dir)
    if args.cases:
        texts = [row["text"] for row in evaluation_rows(args.cases)]
    else:
        texts = [row[1] for row in calibration_rows()]
    save_inputs(tokenizer, encode, texts, args.output_dir, relative_paths=args.cases is not None)


def predict(args):
    import time

    cases = evaluation_rows(args.cases)
    config = load_json(args.config)
    threshold = config["minimum_weather_margin"]
    other_threshold = config["maximum_other_margin"]
    if not args.qnn_result:
        import onnxruntime as ort

        tokenizer, encode = encode_setup(args.training_dir)
        ids, mask, markers = tensors(tokenizer, encode, [case["text"] for case in cases])
        options = ort.SessionOptions()
        options.intra_op_num_threads = 4
        options.inter_op_num_threads = 1
        session = ort.InferenceSession(str(args.onnx), sess_options=options, providers=["CPUExecutionProvider"])
    with args.output.open("w", encoding="utf-8") as stream:
        for index, case in enumerate(cases):
            elapsed = None
            if args.qnn_result:
                output = np.fromfile(args.qnn_result / f"Result_{index}" / "logits.raw", dtype="<f4")
            else:
                start = time.perf_counter()
                output, = session.run(["logits"], {
                    "input_ids": ids[index:index + 1], "attention_mask": mask[index:index + 1],
                    "marker_pos": markers[index:index + 1], "marker_mask": np.ones((1, 5), dtype=np.bool_),
                })
                elapsed = (time.perf_counter() - start) * 1000
            output = np.asarray(output).reshape(-1)
            if len(output) != 5 or not np.isfinite(output).all():
                raise ValueError(f"Invalid weather logits for {case['id']}")
            score = float(output[0] - max(output[1:]))
            selected = True if score >= threshold else False if score <= other_threshold else None
            row = {"id": case["id"], "selected": selected, "score": score, "threshold": threshold}
            if elapsed is not None:
                row["duration_ms"] = elapsed
            stream.write(json.dumps(row) + "\n")


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--training-dir", type=Path, default=DEFAULT_TRAINING)
    command = parser.add_subparsers(dest="command", required=True)
    train = command.add_parser("train", help="Fit the named weather scorer")
    train.add_argument("--output", type=Path, required=True)
    train.add_argument("--device")
    train.add_argument("--batch-size", type=int, default=32)
    train.add_argument("--regularization", type=float, default=0.001)
    train.set_defaults(run=train_weights)
    export = command.add_parser("export", help="Create the fixed-shape QAIRT converter input and Android config")
    export.add_argument("--weights", type=Path, required=True)
    export.add_argument("--output-dir", type=Path, required=True)
    export.add_argument("--minimum-weather-margin", type=float, default=0.75)
    export.add_argument("--maximum-other-margin", type=float, default=-1.0)
    export.set_defaults(run=export_graph)
    encode = command.add_parser("encode", help="Build native input files for QAIRT calibration or a separately supplied evaluation set")
    encode.add_argument("--cases", type=Path)
    encode.add_argument("--output-dir", type=Path, required=True)
    encode.set_defaults(run=encode_inputs)
    test = command.add_parser("predict", help="Write evaluation predictions from CPU graph or native QNN outputs")
    inputs = test.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--onnx", type=Path)
    inputs.add_argument("--qnn-result", type=Path)
    test.add_argument("--cases", type=Path, required=True)
    test.add_argument("--config", type=Path, required=True)
    test.add_argument("--output", type=Path, required=True)
    test.set_defaults(run=predict)
    return parser


if __name__ == "__main__":
    parsed = build_parser().parse_args()
    parsed.training_dir = parsed.training_dir.resolve()
    parsed.run(parsed)
