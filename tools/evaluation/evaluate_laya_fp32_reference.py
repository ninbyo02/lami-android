#!/usr/bin/env python3
"""Auxiliary CPU-reference accuracy check; its results do not replace the shipped quantized context."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import time
import numpy as np
import onnxruntime as ort
from tokenizers import Tokenizer


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--prefix-source', type=Path, help='Generated Kotlin question prefix; defaults to the legacy v2 question')
    parser.add_argument('--requests-file', type=Path, help='Optional JSONL text corpus, including requests not routed to classification')
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    out = args.output.resolve()
    model = root.parent / 'laya-lami-train/evaluation-20261006/qnn-htp-context-finite-train50-v79-qairt2.50.40/fixed256.onnx'
    tokenizer = Tokenizer.from_file(str(root.parent / 'laya-lami-train/releases/laya-lami-v2/tokenizer/tokenizer.json'))
    prefix_file = args.prefix_source or root / 'app/src/main/java/io/github/ninbyo02/lami/laya/LayaRouteV2Prefix.kt'
    source = prefix_file.read_text()
    prefix = list(map(int, re.findall(r'\d+', source.split('val ids = intArrayOf(', 1)[1].split(')', 1)[0])))
    markers = list(map(int, re.findall(r'\d+', source.split('val markers = intArrayOf(', 1)[1].split(')', 1)[0])))
    texts = list(dict.fromkeys(json.loads(line)['text'] for line in args.requests_file.read_text().splitlines() if line.strip())) if args.requests_file else list(dict.fromkeys(text for row in json.loads((out / 'direct-probe.json').read_text())['rows'] for text in row['laya']['classifier_texts']))
    out.mkdir(parents=True, exist_ok=True)
    options = ort.SessionOptions(); options.intra_op_num_threads = 2; options.inter_op_num_threads = 1; options.log_severity_level = 3
    start = time.perf_counter()
    session = ort.InferenceSession(str(model), sess_options=options, providers=['CPUExecutionProvider'])
    open_ms = (time.perf_counter() - start) * 1000
    labels = ['LOCAL_LLM', 'SERVER_LLM', 'DEVICE_ACTION', 'TOOL', 'ASK_USER']
    predictions = {}
    for text in texts:
        ids = prefix + tokenizer.encode(text.replace('<mask>', ' '), add_special_tokens=False).ids + [1]
        assert len(ids) <= 256, f'Classifier input would be truncated: {text}'
        inputs = dict(input_ids=np.array([ids + [0] * (256 - len(ids))], dtype=np.int64),
                      attention_mask=np.array([[1] * len(ids) + [0] * (256 - len(ids))], dtype=np.int64),
                      marker_pos=np.array([markers], dtype=np.int64), marker_mask=np.ones((1, 5), dtype=bool))
        logits = session.run(['logits'], inputs)[0][0]
        predictions[text] = dict(prediction=labels[int(logits.argmax())], logits=logits.tolist())
    report = dict(model=str(model), model_sha256=hashlib.sha256(model.read_bytes()).hexdigest(), backend='ONNX Runtime CPU FP32 reference before QNN quantization',
                  prefix_source=str(prefix_file), prefix_sha256=hashlib.sha256(prefix_file.read_bytes()).hexdigest(),
                  threads=2, session_open_ms=open_ms, measured_under_other_jobs=True, suitable_for_android_latency=False, predictions=predictions)
    (out / 'fp32-reference.json').write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n')
    print('Auxiliary FP32 reference classifications:', len(predictions), flush=True)


if __name__ == '__main__':
    main()
