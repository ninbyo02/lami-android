#!/usr/bin/env python3
"""Decompose the previously observed validation pitch regression without training.

Uses preserved initial/final styles, original float32 synthesis, teacher audio,
and independently generated native INT8 audio. No model or objective is changed.
"""
import argparse
import json
from pathlib import Path
import sys
import wave

import numpy as np
import torch

from profile_training import event,sha,write_json


def scalar_stats(pitch):
    frequency=pitch['frequency'].detach().numpy();voiced=pitch['voiced'].detach().numpy()
    active=frequency[voiced]
    return {key:float(pitch[key]) for key in ['mean_semitones','std_semitones','soft_voiced_fraction','voiced_fraction']} | {
        'frames':int(pitch['frames']),'voiced_frames':int(voiced.sum()),'median_hz':float(np.median(active)),
        'pitch_percentiles_hz':np.percentile(active,[10,25,50,75,90]).tolist(),
        'voiced_under_200_hz':int(np.sum(active<200)),'voiced_over_500_hz':int(np.sum(active>500))}


def terms(actual,target):
    return {'mean_height':((actual['mean_semitones']-target['mean_semitones'])/12)**2,
            'pitch_spread':.25*((actual['std_semitones']-target['std_semitones'])/12)**2,
            'soft_voicing':.05*(actual['soft_voiced_fraction']-target['soft_voiced_fraction'])**2}


def read_wave(path):
    with wave.open(str(path),'rb') as f:
        assert f.getnchannels()==1 and f.getsampwidth()==2
        rate=f.getframerate();samples=np.frombuffer(f.readframes(f.getnframes()),dtype='<i2').astype(np.float32)/32768.
    return torch.from_numpy(samples).unsqueeze(0),rate


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--training-run',type=Path,required=True)
    parser.add_argument('--native',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--praat-deps',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone/research/pitch-audit/deps'))
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.clone_root/'model-port'),str(args.clone_root/'training'),
                 str(args.clone_root/'reports/qwen-clear-high-20261124'),str(args.clone_root/'pitch')]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from voice_target_loss import VoiceTargetLoss
    sys.path.insert(0,str(args.praat_deps))
    import parselmouth
    def praat_stats(audio,rate):
        sound=parselmouth.Sound(audio.detach().numpy().reshape(-1).astype(np.float64),sampling_frequency=rate)
        values=sound.to_pitch_ac(time_step=.01,pitch_floor=65,pitch_ceiling=800).selected_array['frequency']
        hz=values[values>0];semi=12*np.log2(hz/440.)
        return {'median_hz':float(np.median(hz)),'mean_semitones':float(semi.mean()),
                'std_semitones':float(semi.std()),'voiced_frames':len(hz),'frames':len(values)}
    saved=json.loads((args.training_run/'longitudinal.json').read_text())
    native=json.loads(args.native.read_text())
    calibration=json.loads((args.clone_root/'runs/qwen-clear-high-20261124/clear-high/calibration.json').read_text())
    cases=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/validation.jsonl').read_text().splitlines() if s]
    variants=[('initial',args.training_run/'baseline_conv_backward/step-0000.json')]
    variants.extend((name,args.training_run/name/'step-0050.json') for name in saved['protocol']['conditions'])
    model=FrozenSupertonic3(device='cpu',conversion='community');quality=VoiceTargetLoss('cpu')
    result={'schema':1,'scope':'read-only loss decomposition of preserved 50-update outputs',
        'training_result_sha256':sha(args.training_run/'longitudinal.json'),'native_manifest_sha256':sha(args.native),
        'pitch_weight':calibration['pitch_weight'],'pitch_source_sha256':sha(args.clone_root/'reports/qwen-clear-high-20261124/reference_pitch.py'),
        'quality_source_sha256':sha(args.clone_root/'reports/qwen-clear-high-20261124/voice_target_loss.py'),'cases':[]}
    with torch.no_grad():
        for case in cases:
            teacher,rate=read_wave(case['audio']);target_pitch=quality.yin(teacher,rate);target=scalar_stats(target_pitch)
            rows=[];arrays={}
            for name,style in variants:
                ttl,dp=load_style_json(style,'cpu');p=model.prepare_prompt(case['text'],dp,lang='ja',seed=42,speed=1.)
                audio=model.waveform_forward(p.ids,p.mask,ttl,p.latent,p.latent_mask,steps=5).reshape(1,-1)
                audio=audio[...,:min(audio.shape[-1],int(p.predicted_seconds*model.sample_rate))]
                pitch=quality.yin(audio,44100);stats=scalar_stats(pitch);pieces=terms(stats,target)
                expected=quality.pitch_distance(pitch,target_pitch)
                assert abs(sum(pieces.values())-float(expected))<1e-7
                if name!='initial':
                    archived=next(r for r in saved['evaluations']['50'][name]['rows'] if r['id']==case['id'])
                    assert abs(float(expected)-archived['pitch'])<1e-7,(case['id'],name,float(expected),archived['pitch'])
                native_row=next(r for r in native['rows'] if r['variant']==name and r['id']==case['id'])
                native_audio,native_rate=read_wave(native_row['audio'])
                native_stats=scalar_stats(quality.yin(native_audio,native_rate));native_terms=terms(native_stats,target)
                rows.append({'variant':name,'style_sha256':sha(style),'float32_stats':stats,'float32_terms':pieces,
                    'float32_pitch_loss':sum(pieces.values()),'weighted_float32_terms':{k:v*calibration['pitch_weight'] for k,v in pieces.items()},
                    'native_int8_stats':native_stats,'native_int8_terms':native_terms,'native_int8_pitch_loss':sum(native_terms.values()),
                    'float32_praat':praat_stats(audio,44100),'native_int8_praat':praat_stats(native_audio,native_rate)})
                arrays[name+'_frequency']=pitch['frequency'].numpy();arrays[name+'_voiced']=pitch['voiced'].numpy()
                if case['id']=='expanded-validation-02':arrays[name+'_float32_waveform']=audio.numpy().reshape(-1)
            arrays['teacher_frequency']=target_pitch['frequency'].numpy();arrays['teacher_voiced']=target_pitch['voiced'].numpy()
            np.savez_compressed(args.output/(case['id']+'-pitch.npz'),**arrays)
            by_name={r['variant']:r for r in rows};baseline=by_name['baseline_conv_backward'];candidate=by_name['ozaki_cpu_replay_backward']
            difference={k:candidate['weighted_float32_terms'][k]-baseline['weighted_float32_terms'][k]
                        for k in baseline['weighted_float32_terms']}
            item={'id':case['id'],'text':case['text'],'teacher_audio_sha256':sha(case['audio']),
                  'teacher_stats':target,'teacher_praat':praat_stats(teacher,rate),'variants':rows,
                  'candidate_minus_baseline_weighted_pitch_terms':difference}
            result['cases'].append(item);write_json(args.output/'pitch-terms.json',result)
            event('pitch_case',id=case['id'],weighted_term_differences=difference)
    event('complete',output=str(args.output/'pitch-terms.json'))


if __name__=='__main__':main()
