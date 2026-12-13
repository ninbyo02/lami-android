#!/usr/bin/env python3
"""Evaluate the shipped quantized routing context using QAIRT's PC HTP simulator.

The simulator's times are NOT Android latency measurements. This script never
invokes ADB and only evaluates the classifier texts actually used by the app.
"""
import argparse
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import time

import numpy as np
from tokenizers import Tokenizer

LABELS = ['LOCAL_LLM', 'SERVER_LLM', 'DEVICE_ACTION', 'TOOL', 'ASK_USER']


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--sdk', type=Path, default=Path.home() / 'compose/qairt/workspace/sdk/qairt/2.50.40.260831')
    parser.add_argument('--jobs', type=int, default=12)
    parser.add_argument('--prefix-source', type=Path, help='Generated Kotlin question prefix; defaults to the legacy v2 question')
    parser.add_argument('--requests-file', type=Path, help='Optional JSONL text list, checked against actual classifier calls by the Android evaluation')
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[2]
    out = args.output.resolve()
    context = project.parent / 'laya-lami-train/evaluation-20261006/qnn-htp-context-finite-train50-v79-qairt2.50.40/laya-enc87-finite-train50-sm8750-v79.bin'
    digest = hashlib.sha256(context.read_bytes()).hexdigest()
    assert digest == 'ae4b461b9d785a27884954a6eecaf218507450ba74141fbeb269284475046dc9'
    tokenizer_file = project.parent / 'laya-lami-train/releases/laya-lami-v2/tokenizer/tokenizer.json'
    tokenizer = Tokenizer.from_file(str(tokenizer_file))
    prefix_file = args.prefix_source or project / 'app/src/main/java/io/github/ninbyo02/lami/laya/LayaRouteV2Prefix.kt'
    source = prefix_file.read_text()
    prefix_digest = hashlib.sha256(prefix_file.read_bytes()).hexdigest()
    tokenizer_digest = hashlib.sha256(tokenizer_file.read_bytes()).hexdigest()
    prefix = list(map(int, re.findall(r'\d+', source.split('val ids = intArrayOf(', 1)[1].split(')', 1)[0])))
    markers = list(map(int, re.findall(r'\d+', source.split('val markers = intArrayOf(', 1)[1].split(')', 1)[0])))
    assert [prefix[m] for m in markers] == [4] * 5
    if args.requests_file:
        texts = list(dict.fromkeys(json.loads(line)['text'] for line in args.requests_file.read_text().splitlines() if line.strip()))
    else:
        rows = json.loads((out / 'direct-probe.json').read_text())['rows']
        texts = list(dict.fromkeys(text for row in rows for text in row['laya']['classifier_texts']))
    env = {**os.environ, 'LD_LIBRARY_PATH': str(args.sdk / 'lib/x86_64-linux-clang')}
    out.mkdir(parents=True, exist_ok=True)
    predictions = {}
    started = time.perf_counter()

    def run_one(index_text):
        index, text = index_text
        directory = out / 'qairt-host' / f'{index:03d}'
        directory.mkdir(parents=True, exist_ok=True)
        ids = prefix + tokenizer.encode(text.replace('<mask>', ' '), add_special_tokens=False).ids + [1]
        assert len(ids) <= 256
        inputs = {'input_ids': np.array([ids + [0] * (256 - len(ids))], dtype='<i4'),
                  'attention_mask': np.array([[1] * len(ids) + [0] * (256 - len(ids))], dtype='<i4'),
                  'marker_pos': np.array([markers], dtype='<i4'), 'marker_mask': np.ones((1, 5), dtype='u1')}
        identity = dict(text=text, context_sha256=digest, prefix_sha256=prefix_digest, tokenizer_sha256=tokenizer_digest,
                        tensors={name: hashlib.sha256(tensor.tobytes()).hexdigest() for name, tensor in inputs.items()})
        identity_file = directory / 'input-identity.json'
        output = directory / 'output'
        logits_file = output / 'Result_0/logits.raw'
        if logits_file.exists():
            if not identity_file.exists() or json.loads(identity_file.read_text()) != identity:
                raise RuntimeError(f'Cached classifier inputs differ; choose a fresh output directory: {directory}')
        identity_file.write_text(json.dumps(identity, ensure_ascii=False, indent=2) + '\n')
        names = []
        for name, tensor in inputs.items():
            path = directory / f'{name}.raw'
            tensor.tofile(path)
            names.append(f'{name}:={path}')
        input_list = directory / 'input-list.txt'
        input_list.write_text(' '.join(names) + '\n')
        log = directory / 'qnn-net-run.log'
        if not logits_file.exists():
            cmd = ['/usr/bin/time', '-f', '%e %U %S %M', '-o', str(directory / 'process-time.txt'),
                   str(args.sdk / 'bin/x86_64-linux-clang/qnn-net-run'), '--backend',
                   str(args.sdk / 'lib/x86_64-linux-clang/libQnnHtp.so'), '--retrieve_context', str(context),
                   '--input_list', str(input_list), '--output_dir', str(output), '--use_native_input_files',
                   '--log_level', 'error', '--profiling_level', 'basic']
            with log.open('w') as stream:
                result = subprocess.run(cmd, stdout=stream, stderr=subprocess.STDOUT, env=env, timeout=900)
            if result.returncode:
                raise RuntimeError(f'QAIRT failed for input {index}; inspect {log}')
        logits = np.fromfile(logits_file, dtype='<f4')
        assert len(logits) == 5 and np.isfinite(logits).all()
        result = {'prediction': LABELS[int(logits.argmax())], 'logits': logits.tolist(),
                  'tokens': len(ids), 'context_sha256': digest, 'backend': 'QAIRT 2.50 PC HTP simulator',
                  'prefix_sha256': prefix_digest, 'tokenizer_sha256': tokenizer_digest,
                  'android_latency': False, 'evidence': str(directory.relative_to(out))}
        timing = directory / 'process-time.txt'
        if timing.exists():
            wall, user, system, rss = map(float, timing.read_text().split())
            result['simulator_process'] = dict(wall_seconds=wall, cpu_seconds=user + system, peak_rss_kib=rss)
        return text, result

    with concurrent.futures.ThreadPoolExecutor(max_workers=args.jobs) as pool:
        futures = [pool.submit(run_one, item) for item in enumerate(texts)]
        for future in concurrent.futures.as_completed(futures):
            text, result = future.result()
            predictions[text] = result
            (out / 'quantized-predictions.json').write_text(json.dumps(predictions, ensure_ascii=False, indent=2) + '\n')
            print(json.dumps({'completed': len(predictions), 'total': len(texts), 'elapsed_seconds': round(time.perf_counter() - started, 1),
                              'text': text, 'prediction': result['prediction']}, ensure_ascii=False), flush=True)
    (out / 'qairt-host-manifest.json').write_text(json.dumps({
        'backend': 'QAIRT 2.50.40.260831 PC HTP simulator', 'context': str(context), 'context_sha256': digest,
        'tokenizer_sha256': tokenizer_digest, 'prefix_sha256': prefix_digest, 'prefix_source': str(prefix_file),
        'classifier_inputs': len(texts), 'jobs': args.jobs, 'device_connected': False,
        'android_timing_measured': False, 'physical_transmissions': False,
    }, indent=2) + '\n')


if __name__ == '__main__':
    main()
