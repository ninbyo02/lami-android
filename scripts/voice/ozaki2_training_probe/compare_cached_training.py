#!/usr/bin/env python3
"""Audit Android gradients at each saved state against original eager autograd."""
import argparse
import json
from pathlib import Path
import numpy as np
import torch
from host_cached_training import load_problem, evaluate
from run_android_resume import decode
from host_backend import error_metrics
from profile_training import sha, write_json, event


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--android', type=Path, required=True)
    parser.add_argument('--host', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    torch.set_num_threads(4)
    torch.set_num_interop_threads(2)
    torch.manual_seed(42)
    manifest, targets, module, initial, dp = load_problem(args.clone_root, args.android / 'dataset')
    from style_pack import encode_style
    from train_usual_voice_expanded import state_hash
    frozen = dict(tts=state_hash(module.model), wavlm=state_hash(module.wv))
    android_run = json.loads((args.android / 'multi-training-result.json').read_text())
    # Numeric checks are independent of the longer restart/fault-injection run.
    assert len(android_run['updates']) == 6
    assert decode((args.android / 'main-step-0006.bin').read_bytes())[0] == 6
    assert android_run['dataset_sha256'] == sha(args.android / 'dataset/curriculum.json')
    host_run = json.loads((args.host / 'host-training.json').read_text())
    assert host_run['dataset_sha256'] == android_run['dataset_sha256']
    audit = []
    for step in range(1, 7):
        previous = decode((args.android / f'main-step-{step-1:04d}.bin').read_bytes())[2][0]
        with torch.no_grad():
            module.ttl.copy_(torch.tensor(previous))
        module.zero_grad(set_to_none=True)
        loss, _ = module(*targets[(step - 1) % 3])
        loss.backward()
        eager = module.ttl.grad.detach().numpy().copy()
        actual = np.fromfile(args.android / f'gradient-{step}.f32', dtype='<f4').reshape(eager.shape)
        errors = error_metrics(actual, eager)
        np.save(args.output / f'eager-at-android-state-gradient-{step}.npy', eager)
        row = dict(step=step, sample_id=manifest['samples'][(step - 1) % 3]['id'],
                   android_loss=android_run['updates'][step-1]['loss_before'], eager_loss=float(loss.detach()),
                   gradient_error=errors, passed=errors['relative_l2'] <= 1e-4 and errors['cosine'] >= .999999)
        audit.append(row)
        event('same_state_audited', step=step, relative_l2=errors['relative_l2'], passed=row['passed'])
    final = decode((args.android / 'main-step-0006.bin').read_bytes())[2]
    control = np.load(args.host / 'step-0006.npz')
    trajectory = {k: error_metrics(final[i], control[k]) for i, k in enumerate(['ttl', 'm', 'v'])}
    evaluations = {}
    for name, value in [('initial', initial.numpy()), ('host6', control['ttl']), ('android6', final[0])]:
        with torch.no_grad():
            module.ttl.copy_(torch.tensor(value))
        evaluations[name] = evaluate(module, targets)
        (args.output / (name + '.json')).write_bytes(encode_style(value, dp.numpy(),
            dict(kind='isolated multi-target comparison', condition=name, not_deployed=True, voice_quality='unreviewed')))
    ratios = [a['total'] / b['total'] for a, b in zip(evaluations['android6'], evaluations['host6'])]
    result = dict(schema=1, scope='same-state original eager gradient checks plus six-update trajectory; train-only speaker loss and anchor',
                  dataset_sha256=android_run['dataset_sha256'], model_sha256=android_run['model_sha256'],
                  strict_gradient_relative_l2_limit=1e-4, strict_gradient_cosine_min=.999999,
                  same_state_audits=audit, all_strict_gradient_checks_passed=all(r['passed'] for r in audit),
                  final_trajectory_error=trajectory, final_style_rms_difference_max=1e-5,
                  final_style_trajectory_passed=trajectory['ttl']['rms'] <= 1e-5,
                  train_only_losses=evaluations, android_to_host_train_total_loss_ratios=ratios,
                  android_final_delta_from_initial=error_metrics(final[0], initial.numpy()),
                  physical_phone_executed=False, full_quality_objective_ported=False, perceptual_voice_quality_reviewed=False,
                  excluded_losses=['pitch', 'spectral', 'text retention', 'train29 global speaker centroid'],
                  frozen_weights_unchanged=frozen == dict(tts=state_hash(module.model), wavlm=state_hash(module.wv)),
                  accuracy_gate_waived=False, production_voice_changed=False)
    assert result['frozen_weights_unchanged']
    write_json(args.output / 'cached-comparison.json', result)
    event('complete', strict_gradient_pass=result['all_strict_gradient_checks_passed'], trajectory_pass=result['final_style_trajectory_passed'])


if __name__ == '__main__':
    main()
