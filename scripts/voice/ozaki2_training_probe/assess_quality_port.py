#!/usr/bin/env python3
"""Compare real-arithmetic quality values, masks and audio gradients with originals."""
import argparse
import json
from pathlib import Path
import sys
import numpy as np
import torch
from portable_quality import PortableQuality, pack_quality
from profile_training import write_json, sha, event
from host_backend import error_metrics


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--precision', choices=['float32','float64'], default='float32')
    parser.add_argument('--quality-revision', choices=['legacy','anchor_ac_v1'], default='legacy')
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    torch.set_num_threads(4); torch.set_num_interop_threads(2); torch.manual_seed(42)
    sys.path[:0] = [str(args.clone_root/f) for f in ['model-port', 'training', 'reports/qwen-clear-high-20261124']]
    from frozen_supertonic3 import FrozenSupertonic3, load_style_json
    from voice_target_loss import VoiceTargetLoss
    from train_usual_voice_expanded import read_teacher
    rows = [json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    ordered = sorted(rows, key=lambda r: r['duration_sec'])
    chosen = [ordered[0], ordered[len(ordered)//2], ordered[-1]]
    dtype = getattr(torch, args.precision)
    from anchor_quality import make_quality
    original = make_quality(args.quality_revision,dtype=dtype)
    calibration = json.loads((args.clone_root/'runs/qwen-clear-high-20261124/clear-high/calibration.json').read_text())
    model = FrozenSupertonic3(device='cpu', conversion='community')
    ttl, dp = load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json', 'cpu')
    result = dict(schema=1, scope='quality-only implementation equivalence; original losses/weights unchanged; train audio and synthetic probes only',
                  quality_compute_precision=args.precision, quality_revision=args.quality_revision,
                  original_float32_equivalence_claimed=args.precision=='float32' and args.quality_revision=='legacy',
                  scalar_relative_l2_limit=1e-4, gradient_relative_l2_limit=1e-4, cases=[], padded_teacher_cases=[], sources={})
    for file in ['voice_target_loss.py', 'reference_pitch.py']:
        result['sources'][file] = sha(args.clone_root/'reports/qwen-clear-high-20261124'/file)
    teacher_targets = {}
    with torch.no_grad():
        for row in rows:
            assert row['split'] == 'train' and sha(row['audio']) == row['sha256']
            teacher_targets[row['id']] = {k:v.detach() for k,v in original.stats(read_teacher(row['audio'], 'cpu').to(dtype), 24000).items()}
    cases = []
    with torch.no_grad():
        for row in chosen:
            p = model.prepare_prompt(row['text'], dp, lang='ja', seed=42, speed=1.)
            for state, value in [('initial', ttl), ('perturbed', ttl + torch.randn_like(ttl)*2e-5)]:
                wave = model.waveform_forward(p.ids, p.mask, value, p.latent, p.latent_mask, steps=5).reshape(1, -1)
                wave = wave[..., :int(p.predicted_seconds*44100)].detach()
                cases.append((row['id']+'-'+state, wave, 44100, teacher_targets[row['id']]))
        for hz in [220, 600]:
            t = torch.arange(32000)/16000
            wave = (.15*torch.sin(2*torch.pi*hz*t) + .03*torch.sin(4*torch.pi*hz*t)).reshape(1, -1)
            cases.append((f'harmonic-{hz}', wave, 16000, teacher_targets[chosen[0]['id']]))
    for name, wave, rate, target in cases:
        port = PortableQuality(original, rate, wave.shape[-1]).eval()
        raw = wave.clone().requires_grad_()
        reference = original.stats(raw.to(dtype), rate)
        ref_pitch = original.pitch_distance(reference, target)
        ref_spectral = original.spectral_distance(reference, target)
        ref_loss = calibration['pitch_weight']*ref_pitch + calibration['spectral_weight']*ref_spectral
        ref_loss.backward(); ref_gradient = raw.grad.detach().clone()
        raw = wave.clone().requires_grad_()
        actual, debug = port.stats(raw, torch.tensor([wave.shape[-1]]))
        pitch = original.pitch_distance(actual, target)
        spectral = original.spectral_distance(actual, target)
        loss = calibration['pitch_weight']*pitch + calibration['spectral_weight']*spectral
        loss.backward(); gradient = raw.grad.detach().clone()
        stats_error = error_metrics(pack_quality(actual).detach().numpy(), pack_quality(reference).detach().numpy())
        gradient_error = error_metrics(gradient.numpy(), ref_gradient.numpy())
        with torch.no_grad():
            original_pitch = original.yin(wave.to(dtype), rate)
        masks_match = torch.equal(original_pitch['voiced'], debug['voiced'])
        row = dict(id=name, rate=rate, samples=wave.shape[-1], loss=float(loss.detach()), original_loss=float(ref_loss.detach()),
                   pitch=float(pitch.detach()), original_pitch=float(ref_pitch.detach()),
                   spectral=float(spectral.detach()), original_spectral=float(ref_spectral.detach()),
                   stats_error=stats_error, gradient_error=gradient_error, voiced_mask_equal=masks_match,
                   voiced_count=int(debug['voiced_count']),
                   passed=stats_error['relative_l2']<=1e-4 and gradient_error['relative_l2']<=1e-4 and masks_match)
        result['cases'].append(row)
        if name == chosen[0]['id']+'-initial':
            np.savez_compressed(args.output/'generated-fixture.npz', waveform=wave.numpy(), target=pack_quality(target).numpy(),
                                gradient=ref_gradient.numpy(), portable_gradient=gradient.numpy(),
                                reference_stats=pack_quality(reference).detach().numpy(),
                                portable_stats=pack_quality(actual).detach().numpy(), compute_precision=args.precision,quality_revision=args.quality_revision)
        write_json(args.output/'quality-port.json', result)
        event('quality_case', id=name, stats_relative_l2=stats_error['relative_l2'], gradient_relative_l2=gradient_error['relative_l2'], mask=masks_match, passed=row['passed'])
    max_samples = max(read_teacher(r['audio'], 'cpu').shape[-1] for r in rows)
    padded_port = PortableQuality(original, 24000, max_samples).eval()
    with torch.no_grad():
        for row in rows:
            wave = read_teacher(row['audio'], 'cpu')
            padded = torch.nn.functional.pad(wave, (0, max_samples-wave.shape[-1]))
            packed, count = padded_port(padded, torch.tensor([wave.shape[-1]]))
            expected = pack_quality(teacher_targets[row['id']])
            errors = error_metrics(packed.numpy(), expected.numpy())
            _,debug=padded_port.stats(padded,torch.tensor([wave.shape[-1]]))
            reference_pitch=original.yin(wave.to(dtype),24000)
            same_mask=torch.equal(debug['voiced'][:reference_pitch['frames']],reference_pitch['voiced'])
            item = dict(id=row['id'], valid_samples=wave.shape[-1], voiced_count=int(count), errors=errors,
                        voiced_mask_equal=same_mask,passed=int(count)>=3 and errors['relative_l2']<=1e-4 and same_mask)
            if args.quality_revision=='anchor_ac_v1' and row['id'] in ['bright-c-greeting','usual-battery']:
                item['previously_false_frame_11_voiced']=bool(debug['voiced'][11])
                assert not debug['voiced'][11]
            result['padded_teacher_cases'].append(item)
        silence, count = padded_port(torch.zeros(1, max_samples), torch.tensor([max_samples]))
        result['silence_voiced_count'] = int(count)
        result['silence_must_be_rejected'] = bool(count < 3)
        if args.quality_revision=='anchor_ac_v1':
            tests=[]
            for name,wave in [('silence',torch.zeros(1,max_samples)),('constant_dc',torch.full((1,max_samples),.2)),
                              ('almost_constant_dc',torch.full((1,max_samples),.2)+torch.randn(1,max_samples)*1e-7)]:
                stats,debug=padded_port.stats(wave,torch.tensor([max_samples]))
                tests.append(dict(id=name,voiced_count=int(debug['voiced_count']),refused=bool(debug['voiced_count']<3),
                                  central_frame_11_voiced=bool(debug['voiced'][11])))
                assert debug['voiced_count']<3 and not debug['voiced'][11],tests[-1]
            result['invalid_input_checks']=tests
            result['all_invalid_inputs_rejected']=all(row['refused'] for row in tests)
    result.update(status='quality_port_assessed', all_real_generated_cases_passed=all(r['passed'] for r in result['cases'] if not r['id'].startswith('harmonic-')),
                  all_synthetic_cases_passed=all(r['passed'] for r in result['cases'] if r['id'].startswith('harmonic-')),
                  all_padded_train29_passed=all(r['passed'] for r in result['padded_teacher_cases']))
    write_json(args.output/'quality-port.json', result)
    event('complete', real=result['all_real_generated_cases_passed'], synthetic=result['all_synthetic_cases_passed'], padded29=result['all_padded_train29_passed'])
    if args.quality_revision=='anchor_ac_v1':
        assert result['all_real_generated_cases_passed'] and result['all_synthetic_cases_passed'] and result['all_padded_train29_passed']


if __name__ == '__main__':
    main()
