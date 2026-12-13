#!/usr/bin/env python3
"""Measure the existing paired WavLM speaker metric on actual INT8 outputs.

This uses the same feature model as training, so it is not an independent
speaker-identity certificate or a perceptual quality assessment.
"""
import argparse
import json
from pathlib import Path
import sys
import numpy as np
import torch
from profile_training import sha, write_json, event


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--native', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--host-variant', default='host6')
    parser.add_argument('--quality-revision', choices=['legacy','anchor_ac_v1'])
    parser.add_argument('--calibration', type=Path)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    torch.set_num_threads(4)
    torch.set_num_interop_threads(2)
    sys.path[:0] = [str(args.clone_root/'training'),str(args.clone_root/'reports/qwen-clear-high-20261124')]
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import read_teacher, state_hash
    from anchor_quality import make_quality
    wv = WavlmStyleLoss(device='cpu')
    quality=make_quality(args.quality_revision,dtype=torch.float64) if args.quality_revision else None
    weights=json.loads(args.calibration.read_text()) if args.calibration else None
    if quality is not None:assert weights and weights.get('quality_revision',args.quality_revision)==args.quality_revision
    before = state_hash(wv)
    manifest = json.loads(args.native.read_text())
    references, quality_references, rows = {}, {}, []
    with torch.no_grad():
        for row in manifest['rows']:
            assert sha(row['float_audio']) == row['float_sha256'] and sha(row['reference_audio']) == row['reference_sha256']
            if row['reference_sha256'] not in references:
                references[row['reference_sha256']] = wv.stats(read_teacher(row['reference_audio'], 'cpu'), 24000)
                if quality is not None:quality_references[row['reference_sha256']]=quality.stats(read_teacher(row['reference_audio'],'cpu').double(),24000)
            audio=torch.tensor(np.load(row['float_audio'])).reshape(1,-1)
            generated = wv.stats(audio, row['sample_rate'])
            score = float(wv.distance(generated, references[row['reference_sha256']]))
            rows.append(dict(variant=row['variant'], id=row['id'], split=row['split'], paired_wavlm_distance=score))
            if quality is not None:
                stats=quality.stats(audio.double(),row['sample_rate']);target=quality_references[row['reference_sha256']]
                pitch=float(quality.pitch_distance(stats,target));spectral=float(quality.spectral_distance(stats,target))
                rows[-1].update(corrected_pitch_distance=pitch,corrected_spectral_distance=spectral,
                    audio_objective=score+weights['pitch_weight']*pitch+weights['spectral_weight']*spectral,
                    voiced_fraction=float(stats['voiced_fraction']))
            event('speaker_metric', variant=row['variant'], id=row['id'], distance=score)
    by_key = {(r['variant'], r['id']): r for r in rows}
    for row in rows:
        row['ratio_to_host'] = row['paired_wavlm_distance']/by_key[(args.host_variant, row['id'])]['paired_wavlm_distance']
        row['ratio_to_initial'] = row['paired_wavlm_distance']/by_key[('initial', row['id'])]['paired_wavlm_distance']
    summary = {}
    for variant in dict.fromkeys(r['variant'] for r in rows):
        group = [r for r in rows if r['variant'] == variant and r['split'] == 'validation']
        summary[variant] = dict(validation_mean_distance=float(np.mean([r['paired_wavlm_distance'] for r in group])),
                                max_ratio_to_host=max(r['ratio_to_host'] for r in group))
        if quality is not None:
            for key in ['corrected_pitch_distance','corrected_spectral_distance','audio_objective']:
                summary[variant]['validation_mean_'+key]=float(np.mean([r[key] for r in group]))
    if quality is not None:
        for variant in summary:
            summary[variant]['audio_objective_ratio_to_initial']=summary[variant]['validation_mean_audio_objective']/summary['initial']['validation_mean_audio_objective']
    assert state_hash(wv) == before
    write_json(args.output/'native-speaker.json', dict(schema=1, scope='same paired WavLM metric as training, applied to actual native INT8 audio; validation6 is development evaluation only',
        native_manifest_sha256=sha(args.native), summaries=summary, rows=rows, frozen_weights_unchanged=True,
        quality_revision=args.quality_revision,calibration_sha256=sha(args.calibration) if args.calibration else None,
        audio_objective_scope='paired speaker + weighted pitch/spectrum; excludes TE and anchor because this scores serving audio',
        independent_speaker_identity_validation=False, perceptual_quality_passed=False))


if __name__ == '__main__':
    main()
