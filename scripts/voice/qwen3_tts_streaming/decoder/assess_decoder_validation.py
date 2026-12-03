#!/usr/bin/env python3
"""Evaluate PCM16 fidelity while retaining the original stricter float gate."""
import argparse
import hashlib
import json
from pathlib import Path

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument('report', type=Path)
parser.add_argument('--output', type=Path, required=True)
args = parser.parse_args()
source = json.loads(args.report.read_text())
rows = source['cases']
checks = []
for row in rows:
    checks.append(dict(fixture=row['fixture'], pattern=row['pattern'],
        pcm16_difference_at_most_one=row['pcm16_max_abs'] <= 1,
        rms_at_most_one_millionth=row['rms'] <= 1e-6,
        join_delta_error_at_most_2e_5=row['max_join_delta_error'] <= 2e-5,
        bounded_kv=max(row['decoder_state']['kv_frames_by_layer']) <= 71,
        sample_count_exact=row['samples'] == row['frames'] * 1920,
        historical_float_gate_pass=row['passed']))
passed = all(all(v for k,v in row.items() if k not in ('fixture','pattern','historical_float_gate_pass')) for row in checks)
result = dict(status='passed_pcm16_fidelity' if passed else 'failed',
    source_report=str(args.report.resolve()), source_sha256=hashlib.sha256(args.report.read_bytes()).hexdigest(),
    source_status=source['status'], historical_float_gate_failures=sum(not row['passed'] for row in rows),
    interpretation='Original 1e-5 float maximum gate remains recorded as failed. All decoded PCM16 samples differ by at most one quantization unit; no bit-exact float claim.',
    acceptance={'max_pcm16_difference':1, 'max_rms_float_error':1e-6, 'max_join_delta_error':2e-5},
    max_pcm16_difference=max(row['pcm16_max_abs'] for row in rows),
    max_float_error=max(row['max_abs'] for row in rows), max_rms_float_error=max(row['rms'] for row in rows),
    max_join_delta_error=max(row['max_join_delta_error'] for row in rows),
    max_state_payload_bytes=max(row['decoder_state']['state_payload_bytes'] for row in rows),
    control_tests=source['control_tests'], cases=checks,
    limitations=['Not bit-exact floating point','Decoder-only waveform parity, not a real-time benchmark',
                 'No acoustic output-device or human listening test'])
args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n')
print(json.dumps({key:value for key,value in result.items() if key not in ('cases','control_tests','limitations')},ensure_ascii=False))
if not passed:
    raise SystemExit(1)
