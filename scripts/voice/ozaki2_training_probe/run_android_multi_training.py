#!/usr/bin/env python3
"""Run three Android-created targets twice; test cursor, restart and input identity.

Requires TeacherFeaturesActivity to have completed with the same installed APK.
This is an emulator-only diagnostic. It never installs LAMI or activates a voice.
"""
import argparse
import hashlib
import json
from pathlib import Path
import struct
import subprocess
import time
import numpy as np
from profile_training import sha, write_json, event
from run_android_resume import PACKAGE, decode
from host_backend import error_metrics


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--export-dir', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--session', default='multi6')
    parser.add_argument('--apk', type=Path, default=Path('diagnostics/voice-learning-smoke/build/outputs/apk/debug/voice-learning-smoke-debug.apk'))
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    assert args.session.isalnum() and len(args.session) < 24
    adb = ['adb', '-s', args.serial]
    session = args.session
    dataset = 'curriculum.json'

    def call(argv, **kwargs):
        return subprocess.run(adb + argv, check=True, capture_output=True, timeout=300, **kwargs).stdout

    def pull(name):
        return call(['exec-out', 'run-as', PACKAGE, 'cat', 'files/' + name])

    def query(name):
        p = subprocess.run(adb + ['shell', 'run-as', PACKAGE, 'cat', 'files/' + name], capture_output=True, timeout=10)
        return json.loads(p.stdout) if p.returncode == 0 else None

    def push(name, data):
        command = adb + ['shell', '-T', f"run-as {PACKAGE} sh -c 'cat > files/{name}'"]
        if isinstance(data, Path):
            with data.open('rb') as stream:
                subprocess.run(command, stdin=stream, check=True, capture_output=True, timeout=300)
        else:
            subprocess.run(command, input=data, check=True, capture_output=True, timeout=300)

    def wait_json(name, predicate=lambda r: True, timeout=900):
        began = time.monotonic()
        while time.monotonic() - began < timeout:
            value = query(name)
            if value and predicate(value):
                return value
            time.sleep(.75)
        raise TimeoutError(name)

    def asleep():
        call(['shell', 'input', 'keyevent', '3'])
        call(['shell', 'input', 'keyevent', '223'])

    def control(action):
        name = 'work-status-' + session + '.json'
        call(['shell', 'run-as', PACKAGE, 'rm', '-f', 'files/' + name])
        call(['shell', 'am', 'start', '-W', '-n', PACKAGE + '/.BackgroundProbeActivity',
              '--es', 'session', session, '--es', 'action', action, '--ei', 'updates', '6', '--es', 'dataset', dataset])
        value = wait_json(name, timeout=40)
        assert value['status'] == 'ok', value
        return value

    def launch(id, name, steps, dataset_name=dataset, mode='resume'):
        call(['shell', 'am', 'force-stop', PACKAGE])
        request = dict(mode=mode, checkpoint=name, steps=steps, target_step=6,
                       learning_rate=5e-6, dataset=dataset_name)
        write_json(args.output / ('request-' + id + '.json'), request)
        push('request-' + id + '.json', json.dumps(request).encode())
        call(['shell', 'am', 'start', '-W', '-n', PACKAGE + '/.ResumeProbeActivity', '--es', 'run_id', id])
        event('foreground_run_started', id=id, steps=steps)

    assert call(['shell', 'getprop', 'ro.kernel.qemu']).strip() == b'1', 'Emulator only'
    assert query('teacher-feature-result.json')['status'] == 'teacher_features_saved'
    push('speaker-update.pte', args.export_dir / 'speaker-update.pte')
    call(['shell', 'run-as', PACKAGE, 'rm', '-f', 'files/dataset-prepare-result.json'])
    call(['shell', 'am', 'start', '-W', '-n', PACKAGE + '/.PrepareDatasetActivity', '--es', 'dataset', dataset])
    prepared = wait_json('dataset-prepare-result.json', timeout=60)
    assert prepared['status'] == 'dataset_prepared_on_android' and prepared['samples'] == 3, prepared
    dataset_dir = args.output / 'dataset'
    dataset_dir.mkdir()
    raw_manifest = pull(dataset)
    (dataset_dir / dataset).write_bytes(raw_manifest)
    manifest = json.loads(raw_manifest)
    assert hashlib.sha256(raw_manifest).hexdigest() == prepared['dataset_sha256']
    assert manifest['training_model_sha256'] == sha(args.export_dir / 'speaker-update.pte')
    for sample in manifest['samples']:
        for item in sample['inputs']:
            raw = pull(item['file'])
            assert hashlib.sha256(raw).hexdigest() == item['sha256']
            (dataset_dir / item['file']).write_bytes(raw)
    (dataset_dir / 'teacher-feature-result.json').write_bytes(pull('teacher-feature-result.json'))
    write_json(dataset_dir / 'dataset-prepare-result.json', prepared)
    event('dataset_ready', sha256=prepared['dataset_sha256'], samples=3)
    result = dict(schema=1, scope='three Android-cached targets, fixed generated text, six updates; restart/optimizer/input-integrity checks',
                  apk_sha256=sha(args.apk), model_sha256=manifest['training_model_sha256'],
                  dataset_sha256=prepared['dataset_sha256'], sample_order=[s['id'] for s in manifest['samples']],
                  physical_phone_executed=False, accuracy_gate_waived=False, production_voice_changed=False)

    def save():
        write_json(args.output / 'multi-training-result.json', result)

    checkpoint = 'state-' + session + '.bin'
    try:
        call(['shell', 'dumpsys', 'battery', 'set', 'status', '2'])
        call(['shell', 'dumpsys', 'battery', 'set', 'ac', '1'])
        call(['shell', 'dumpsys', 'battery', 'set', 'level', '99'])
        call(['shell', 'dumpsys', 'battery', 'set', 'level', '100'])
        result['queued'] = control('enqueue')
        asleep()
        seen = set()
        began = time.monotonic()
        while time.monotonic() - began < 1500:
            p = subprocess.run(adb + ['exec-out', 'run-as', PACKAGE, 'cat', 'files/' + checkpoint], capture_output=True, timeout=10)
            # adb exec-out can report success even when cat prints ENOENT.
            # Once a state has its binary magic, every byte and digest is checked.
            if p.returncode == 0 and p.stdout[:4] == struct.pack('<I', 0x32544d4c):
                raw = p.stdout
                step, _, _ = decode(raw)
                if step not in seen:
                    seen.add(step)
                    (args.output / f'main-step-{step:04d}.bin').write_bytes(raw)
                    event('checkpoint_saved', step=step, next_sample_index=step % 3)
                if step == 6:
                    break
            time.sleep(1)
        else:
            status = control('status')
            raise TimeoutError('Six background updates: ' + json.dumps(status))
        continuous = raw
        assert set(range(7)) <= seen, seen
        for _ in range(30):
            status = control('status')
            if len(status['work']) == 6 and all(r['state'] == 'SUCCEEDED' for r in status['work']):
                break
            time.sleep(1)
        assert len(status['work']) == 6 and all(r['state'] == 'SUCCEEDED' for r in status['work']), status
        result['background_elapsed_seconds'] = time.monotonic() - began
        result['final_work'] = status
        names = call(['shell', 'run-as', PACKAGE, 'ls', 'files']).decode().splitlines()
        reports = {}
        for name in names:
            if name.endswith('.json') and any(name.startswith(prefix + session) for prefix in ['service-', 'worker-', 'history-', 'report-', 'work-status-']):
                content = pull(name)
                (args.output / name).write_bytes(content)
                reports[name] = json.loads(content)
        updates = []
        for step in range(1, 7):
            matches = [v for n, v in reports.items() if n.startswith(f'report-{session}_step{step}-') and v.get('status') == 'updates_saved']
            assert len(matches) == 1, (step, matches)
            report = matches[0]
            assert report['start_step'] == step - 1 and report['end_step'] == step
            assert report['start_sample_index'] == (step - 1) % 3 and report['next_sample_index'] == step % 3
            updates.extend(report['updates'])
            raw_gradient = pull(f'{session}_step{step}-gradient-{step}.f32')
            (args.output / f'gradient-{step}.f32').write_bytes(raw_gradient)
        expected = result['sample_order'] * 2
        assert [u['sample_id'] for u in updates] == expected, updates
        result['updates'] = updates
        # Check the Java Adam and row projection with the actual six Android gradients.
        import torch
        torch.set_num_threads(4)
        torch.set_num_interop_threads(2)
        reference = np.load(args.export_dir / 'reference.npz')
        parameter = torch.tensor(reference['ttl']).requires_grad_()
        optimizer = torch.optim.Adam([parameter], lr=5e-6)
        optimizer_checks = []
        for step in range(1, 7):
            gradient = np.fromfile(args.output / f'gradient-{step}.f32', dtype='<f4').reshape(1, 50, 256)
            parameter.grad = torch.tensor(gradient.copy())
            torch.nn.utils.clip_grad_norm_([parameter], 5.)
            optimizer.step()
            with torch.no_grad():
                parameter.div_(parameter.norm(dim=-1, keepdim=True).clamp_min(1e-8))
            arrays = decode((args.output / f'main-step-{step:04d}.bin').read_bytes())[2]
            state = optimizer.state[parameter]
            errors = {k: error_metrics(arrays[i], value) for i, (k, value) in enumerate([
                ('ttl', parameter.detach().numpy()), ('m', state['exp_avg'].numpy()), ('v', state['exp_avg_sq'].numpy())])}
            assert errors['ttl']['rms'] <= 1e-6 and errors['m']['relative_l2'] <= 1e-5 and errors['v']['relative_l2'] <= 1e-5, errors
            optimizer_checks.append(dict(step=step, errors=errors))
        identity = bytes.fromhex(result['model_sha256']) + hashlib.sha256(raw_manifest).digest()
        identity += hashlib.sha256(reference['ttl'].astype('<f4').tobytes()).digest() + struct.pack('<5dQ', 5e-6, .9, .999, 1e-8, 5, 42)
        assert decode(continuous)[1] == hashlib.sha256(identity).digest()
        result['independent_adam_checks'] = optimizer_checks
        save()
        # Restore a real checkpoint from the middle of the second cycle.
        four = (args.output / 'main-step-0004.bin').read_bytes()
        restart_name = session + 'restart'
        push('state-' + restart_name + '.bin', four)
        launch('multi_interrupted', restart_name, 1)
        progress = wait_json('progress-multi_interrupted.json', lambda r: r.get('phase') == 'forward_backward', timeout=60)
        assert progress['committed_step'] == 4 and progress['next_sample_index'] == 1
        call(['shell', 'am', 'force-stop', PACKAGE])
        assert pull('state-' + restart_name + '.bin') == four
        result['interrupted'] = dict(progress=progress, preserved_checkpoint_byte_exact=True)
        save()
        launch('multi_resumed', restart_name, 2)
        resumed = wait_json('report-multi_resumed.json')
        assert resumed['status'] == 'updates_saved' and resumed['start_step'] == 4 and resumed['end_step'] == 6, resumed
        assert resumed['start_sample_index'] == 1 and resumed['next_sample_index'] == 0
        assert resumed['pid'] != progress['pid']
        restarted = pull('state-' + restart_name + '.bin')
        (args.output / 'restart-step-0006.bin').write_bytes(restarted)
        write_json(args.output / 'report-multi_resumed.json', resumed)
        assert restarted == continuous, 'Six-update endpoint differs after restore'
        result['continuous_equals_restart_byte_exact'] = True
        result['resumed'] = resumed
        save()
        negatives = []
        reordered = dict(manifest)
        reordered['samples'] = list(reversed(manifest['samples']))
        push('reordered.json', json.dumps(reordered).encode())
        launch('multi_reordered', restart_name, 0, 'reordered.json', 'verify')
        negative = wait_json('report-multi_reordered.json', timeout=60)
        assert negative['status'] == 'failed' and 'checkpoint model/input/optimizer mismatch' in negative['error'], negative
        assert pull('state-' + restart_name + '.bin') == continuous
        negatives.append(dict(test='reordered_samples', report=negative, checkpoint_unchanged=True))
        first_file = manifest['samples'][0]['inputs'][0]['file']
        valid = (dataset_dir / first_file).read_bytes()
        damaged = bytearray(valid)
        damaged[0] ^= 1
        try:
            push(first_file, bytes(damaged))
            launch('multi_corrupt_cache', restart_name, 0, mode='verify')
            negative = wait_json('report-multi_corrupt_cache.json', timeout=60)
            assert negative['status'] == 'failed' and 'feature hash mismatch' in negative['error'], negative
            assert pull('state-' + restart_name + '.bin') == continuous
            negatives.append(dict(test='feature_corruption', report=negative, checkpoint_unchanged=True))
        finally:
            push(first_file, valid)
        launch('multi_idempotent', restart_name, 1)
        no_op = wait_json('report-multi_idempotent.json', timeout=60)
        assert no_op['status'] == 'updates_saved' and no_op['already_committed'] and no_op['updates'] == [], no_op
        assert no_op['start_step'] == no_op['end_step'] == 6 and pull('state-' + restart_name + '.bin') == continuous
        result.update(status='six_updates_restart_and_input_checks_passed', negative_checks=negatives,
                      idempotent_retry=no_op, final_checkpoint_sha256=hashlib.sha256(continuous).hexdigest())
        save()
        event('complete', status=result['status'])
    finally:
        call(['shell', 'dumpsys', 'battery', 'reset'])
        call(['shell', 'input', 'keyevent', '224'])


if __name__ == '__main__':
    main()
