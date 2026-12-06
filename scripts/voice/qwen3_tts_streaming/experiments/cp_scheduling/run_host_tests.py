#!/usr/bin/env python3
"""Run isolated scheduling lifecycle/fallback tests; no Android device is used."""
import argparse
import json
import os
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path, required=True, help='Directory for test binaries and JSON logs')
    parser.add_argument('--cxx', default='c++')
    args = parser.parse_args()
    out = args.output.resolve()
    if out.is_relative_to(HERE):
        parser.error('Keep generated binaries outside the experiment source directory')
    out.mkdir(parents=True, exist_ok=True)
    common = [args.cxx, '-std=c++20', '-O2', '-pthread']
    commands = []
    def compile(source, target, *flags):
        command = common + list(flags) + [str(HERE / source), '-o', str(target), '-ldl']
        commands.append(command)
        subprocess.run(command, check=True)
    for name, flags in [('mock', []), ('mock-no-setthreads', ['-DMOCK_NO_SET_THREADS'])]:
        folder = out / name
        folder.mkdir(exist_ok=True)
        compile('mock_android.cpp', folder / 'libandroid.so', '-shared', '-fPIC', *flags)
    compile('policy_test.cpp', out / 'policy-adpf', '-DLAMI_CP_HINT_TARGET_NS=40000000LL')
    compile('policy_test.cpp', out / 'policy-affinity', '-DLAMI_CP_AFFINITY_TOP_N=4')
    compile('allocation_fallback_test.cpp', out / 'allocation-fallback')
    cases = [
        ('adpf', 'policy-adpf', 'mock', {}),
        ('unsupported', 'policy-adpf', 'mock', {'MOCK_HINT_UNSUPPORTED': '1'}),
        ('report-failure', 'policy-adpf', 'mock', {'MOCK_HINT_REPORT_FAILURE': '1'}),
        ('no-setthreads', 'policy-adpf', 'mock-no-setthreads', {}),
        ('affinity', 'policy-affinity', None, {}),
    ]
    results = []
    for name, binary, mock, overrides in cases:
        env = os.environ.copy()
        for key in ['MOCK_HINT_UNSUPPORTED', 'MOCK_HINT_REPORT_FAILURE', 'LD_LIBRARY_PATH']:
            env.pop(key, None)
        if mock:
            env['LD_LIBRARY_PATH'] = str(out / mock)
        env.update(overrides)
        text = subprocess.check_output([str(out / binary)], env=env, text=True)
        (out / f'{name}.jsonl').write_text(text)
        rows = [json.loads(line) for line in text.splitlines()]
        policy = rows[0]['policy']
        assert rows[1]['lifecycle_checks'] and policy['observed_persistent_workers'] == 3
        assert policy['affinity_restore_failures'] == 0
        if name == 'adpf':
            assert policy['hint_sessions_created'] == 1 and policy['hint_reports_ok'] >= 1
            assert policy['hint_thread_updates'] >= 2
            assert rows[0]['original_caller'] in policy['hint_tids']
            assert rows[0]['other_caller'] not in policy['hint_tids']
        elif name == 'unsupported':
            assert policy['hint_create_attempts'] == 0 and not policy['hint_session_active']
            assert policy['hint_unavailable_reason'] == 'preferred_update_rate_nonpositive'
        elif name == 'report-failure':
            assert policy['hint_reports_failed'] == 1 and not policy['hint_session_active']
            assert policy['hint_sessions_closed'] == 1 and policy['hint_unavailable_reason'] == 'report_failed'
        elif name == 'no-setthreads':
            assert policy['hint_sessions_created'] == 3 and policy['hint_sessions_closed'] == 2
            assert policy['hint_thread_updates'] == 0
        else:
            assert policy['affinity_active'] and policy['affinity_failures'] == 0
            assert all(w['allowed_cpus'] == policy['selected_cpus'] for w in policy['workers'])
        results.append({'test': name, 'passed': True})
    text = subprocess.check_output([str(out / 'allocation-fallback')], text=True)
    (out / 'allocation-fallback.json').write_text(text)
    assert json.loads(text)['scheduling_probe_failures'] == 1
    results.append({'test': 'optional_telemetry_allocation_failure', 'passed': True})
    (out / 'build-commands.json').write_text(json.dumps(commands, indent=2) + '\n')
    (out / 'results.json').write_text(json.dumps(results, indent=2) + '\n')
    print(json.dumps(results))

if __name__ == '__main__':
    main()
