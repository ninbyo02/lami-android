#!/usr/bin/env python3
"""Check multi-teacher feature caching/padding before changing the Android graph.

The generated prompt stays fixed. This is not arbitrary-text training or quality
validation. All objective/gradient comparisons use only existing train audio.
"""
import argparse
import json
from pathlib import Path
import sys
import wave
import numpy as np
import torch
from export_single_update import SpeakerUpdate
from profile_training import write_json,sha,event
from host_backend import error_metrics


class CachedSpeakerUpdate(SpeakerUpdate):
    def forward(self,target_mean,target_std):
        audio=self.model.waveform_forward(self.ids,self.mask,self.ttl,self.latent,self.latent_mask,steps=5).reshape(1,-1)
        audio=audio[...,:self.audio_samples]
        generated=self.wv.stats(audio,44100)
        loss=self.wv.distance(generated,(target_mean,target_std))
        anchor=.02*torch.nn.functional.mse_loss(self.ttl,self.initial_ttl)/(.001**2)
        return loss+anchor,loss.detach()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2);torch.manual_seed(42)
    sys.path[:0]=[str(args.clone_root/'model-port'),str(args.clone_root/'training')]
    from frozen_supertonic3 import FrozenSupertonic3,load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    from train_usual_voice_expanded import read_teacher
    rows=[json.loads(s) for s in (args.clone_root/'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    rows=sorted(rows,key=lambda r:r['duration_sec']);selected=[rows[0],rows[len(rows)//2],rows[-1]]
    model=FrozenSupertonic3(device='cpu',conversion='community');wv=WavlmStyleLoss(device='cpu')
    initial,dp=load_style_json(args.clone_root/'runs/usual-qwen-expanded-001/step-0100.json','cpu')
    prompt=model.prepare_prompt('「ありがとう」',dp,lang='ja',seed=42,speed=1.)
    raw=SpeakerUpdate(model,wv,initial,prompt).eval();cached=CachedSpeakerUpdate(model,wv,initial,prompt).eval()
    max_samples=max(read_teacher(r['audio'],'cpu').shape[-1] for r in selected)
    result={'scope':'train-only host parity of cached teacher features and masked padding; generated text stays fixed',
        'train_samples':len(rows),'teacher_duration_min':rows[0]['duration_sec'],'teacher_duration_max':rows[-1]['duration_sec'],
        'teacher_feature_shape':[1,1024],'feature_bytes_per_teacher':8192,'padding_raw_samples':max_samples,
        'wavlm_feature_norm':wv.prefix.config.feat_extract_norm,'cases':[]}
    for row in selected:
        assert row['split']=='train' and sha(row['audio'])==row['sha256']
        teacher=read_teacher(row['audio'],'cpu')
        with torch.no_grad():target=wv.stats(teacher,24000)
        raw.zero_grad(set_to_none=True);loss,_=raw(teacher);loss.backward();original=raw.ttl.grad.detach().clone()
        cached.zero_grad(set_to_none=True);cache_loss,_=cached(*target);cache_loss.backward();gradient=cached.ttl.grad.detach().clone()
        gradient_error=error_metrics(gradient.numpy(),original.numpy())
        cache_pass=bool(torch.equal(loss,cache_loss) and gradient_error['relative_l2']<=1e-6)
        assert cache_pass,(row['id'],gradient_error)
        with torch.no_grad():
            resampler=wv.resamplers['24000'];valid_length=resampler(teacher).shape[-1]
            padded=torch.nn.functional.pad(teacher,(0,max_samples-teacher.shape[-1]));resampled=resampler(padded)
            mask=(torch.arange(resampled.shape[-1]).unsqueeze(0)<valid_length);floating=mask.to(resampled.dtype)
            mean=(resampled*floating).sum(dim=-1,keepdim=True)/valid_length
            centered=(resampled-mean)*floating;variance=centered.square().sum(dim=-1,keepdim=True)/valid_length
            normalized=centered/torch.sqrt(variance+1e-7)
            hidden=wv.prefix(normalized,attention_mask=mask.long(),output_hidden_states=True).hidden_states[4]
            frames=int(wv.prefix._get_feat_extract_output_lengths(torch.tensor([valid_length]))[0])
            feature_mask=(torch.arange(hidden.shape[1])<frames).reshape(1,-1,1).to(hidden.dtype)
            padded_mean=(hidden*feature_mask).sum(dim=1)/frames
            padded_std=(((hidden-padded_mean[:,None,:]).square()*feature_mask).sum(dim=1)/frames).sqrt()
        errors={'mean':error_metrics(padded_mean.numpy(),target[0].numpy()),'std':error_metrics(padded_std.numpy(),target[1].numpy())}
        padding_pass=all(e['relative_l2']<=1e-4 for e in errors.values())
        np.savez_compressed(args.output/(row['id']+'-target.npz'),mean=target[0].numpy(),std=target[1].numpy())
        item={'id':row['id'],'teacher_sha256':row['sha256'],'teacher_samples':teacher.shape[-1],
            'teacher_seconds':row['duration_sec'],'raw_loss':float(loss.detach()),'cached_loss':float(cache_loss.detach()),
            'cached_gradient_error':gradient_error,'cached_target_passed':cache_pass,
            'masked_padding_error':errors,'masked_padding_passed':padding_pass}
        result['cases'].append(item);write_json(args.output/'multi-audio-assessment.json',result);event('teacher_checked',id=row['id'],cache_pass=cache_pass,padding_pass=padding_pass)
    result['all_cached_targets_passed']=all(r['cached_target_passed'] for r in result['cases'])
    result['all_masked_padding_passed']=all(r['masked_padding_passed'] for r in result['cases'])
    result.update(android_multi_audio_executed=False,full_quality_objective_ported=False,production_voice_changed=False)
    write_json(args.output/'multi-audio-assessment.json',result)
    event('complete',cached_targets=result['all_cached_targets_passed'],masked_padding=result['all_masked_padding_passed'])


if __name__=='__main__':main()
