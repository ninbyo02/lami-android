#!/usr/bin/env python3
"""Isolate graph/runtime changes using byte-identical tokenizer and latent inputs.

The numeric seed used by native sherpa does not establish identical random
noise. This diagnostic therefore compares original ONNX float and shipped
INT8 ONNX directly, using the exact NumPy noise of the training experiment.
It examines the existing pitch outlier without fitting to validation audio.
"""
import argparse
import hashlib
import importlib.util
import json
from pathlib import Path
import sys

import numpy as np
import onnxruntime as ort
import torch

from host_backend import error_metrics
from profile_training import event, sha, write_json


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--native-models',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/runtime/models/sherpa-supertonic3-int8'))
    parser.add_argument('--training-run',type=Path,required=True)
    parser.add_argument('--pitch-report',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    torch.set_num_threads(4);torch.set_num_interop_threads(2)
    sys.path[:0]=[str(args.clone_root/'reports/qwen-clear-high-20261124'),str(args.clone_root/'pitch'),
                 str(args.clone_root/'research/pitch-audit/deps')]
    from voice_target_loss import VoiceTargetLoss
    import parselmouth
    quality=VoiceTargetLoss('cpu')
    case=next(r for r in json.loads(args.pitch_report.read_text())['cases'] if r['id']=='expanded-validation-02')
    archived=np.load(args.pitch_report.parent/(case['id']+'-pitch.npz'))
    models=args.clone_root/'model-port/models'
    helper_path=args.clone_root/'model-port/source/supertonic_embeddings_trainer/pipeline/helper.py'
    spec=importlib.util.spec_from_file_location('pinned_synthesis_tokenizer',helper_path)
    helper=importlib.util.module_from_spec(spec);spec.loader.exec_module(helper)
    tokenizer=helper.UnicodeProcessor(str(models/'unicode_indexer.json'))
    ids,mask=tokenizer([case['text']],['ja']);ids=np.asarray(ids,dtype=np.int64);mask=np.asarray(mask,dtype=np.float32)
    cfg=json.loads((models/'tts.json').read_text());rate=int(cfg['ae']['sample_rate'])
    factor=int(cfg['ttl']['chunk_compress_factor']);chunk=int(cfg['ae']['base_chunk_size'])*factor
    samples=archived['baseline_conv_backward_float32_waveform'].size
    noise=np.random.default_rng(42).standard_normal((1,int(cfg['ttl']['latent_dim'])*factor,int(np.ceil(samples/chunk))),dtype=np.float32)
    latent_mask=np.ones((1,1,noise.shape[-1]),dtype=np.float32)
    arrays={'ids':ids,'text_mask':mask,'noise':noise,'latent_mask':latent_mask}
    np.savez_compressed(args.output/'identical-inputs.npz',**arrays)
    variants=['initial','baseline_conv_backward','ozaki_cpu_replay_backward','torch_fp32_matmul_backward']
    styles={name:args.training_run/('baseline_conv_backward/step-0000.json' if name=='initial' else name+'/step-0050.json') for name in variants}
    report={'schema':1,'case_id':case['id'],'text':case['text'],
            'scope':'controlled original float vs INT8 ONNX; fixed identical training tokenizer, noise, shapes, 5 steps and truncation',
            'native_rng_identical_to_training':False,'sample_rate':rate,'samples':samples,
            'noise_shape':list(noise.shape),'noise_sha256':hashlib.sha256(noise.tobytes()).hexdigest(),
            'input_archive_sha256':sha(args.output/'identical-inputs.npz'),'onnxruntime':ort.__version__,'rows':[]}
    options=ort.SessionOptions();options.intra_op_num_threads=4;options.inter_op_num_threads=2
    waveforms={}
    def stats(wave):
        sound=parselmouth.Sound(wave.astype(np.float64),sampling_frequency=rate)
        hz=sound.to_pitch_ac(time_step=.01,pitch_floor=65,pitch_ceiling=800).selected_array['frequency'];hz=hz[hz>0]
        tensor=torch.from_numpy(wave.copy()).reshape(1,-1)
        with torch.no_grad():pitch=quality.yin(tensor,rate)
        return {'praat_median_hz':float(np.median(hz)),'praat_mean_semitones':float(np.mean(12*np.log2(hz/440.))),
                'yin_mean_semitones':float(pitch['mean_semitones']),'yin_std_semitones':float(pitch['std_semitones'])}
    for domain,root,suffix in [('ort_float32',models,'.onnx'),('ort_int8',args.native_models,'.int8.onnx')]:
        names=['duration_predictor','text_encoder','vector_estimator','vocoder']
        sessions={name:ort.InferenceSession(str(root/(name+suffix)),options,providers=['CPUExecutionProvider']) for name in names}
        report[domain+'_models']={name:sha(root/(name+suffix)) for name in names}
        for variant,path in styles.items():
            payload=json.loads(path.read_text());ttl=np.array(payload['style_ttl']['data'],dtype=np.float32).reshape(1,50,256)
            dp=np.array(payload['style_dp']['data'],dtype=np.float32).reshape(1,8,16)
            duration=sessions['duration_predictor'].run(None,{'text_ids':ids,'style_dp':dp,'text_mask':mask})[0]
            embedding=sessions['text_encoder'].run(None,{'text_ids':ids,'style_ttl':ttl,'text_mask':mask})[0]
            latent=noise.copy()
            for step in range(5):
                latent=sessions['vector_estimator'].run(None,{'noisy_latent':latent,'text_emb':embedding,'style_ttl':ttl,
                    'latent_mask':latent_mask,'text_mask':mask,'current_step':np.full(1,step,dtype=np.float32),
                    'total_step':np.full(1,5,dtype=np.float32)})[0]
            wave=sessions['vocoder'].run(None,{'latent':latent})[0].reshape(-1)[:samples]
            assert wave.size==samples and np.isfinite(wave).all()
            waveforms[domain+'_'+variant]=wave
            item={'domain':domain,'variant':variant,'style_sha256':sha(path),'predicted_seconds':float(duration.reshape(())),
                  'pitch':stats(wave),'waveform_error_vs_archived_torch':error_metrics(wave,archived[variant+'_float32_waveform'])}
            report['rows'].append(item);write_json(args.output/'domain-crosscheck.json',report)
            event('synthesis_crosscheck',domain=domain,variant=variant,pitch=item['pitch'])
        del sessions
    def delta(a,b):return float(12*np.log2(a/b))
    by_key={(r['domain'],r['variant']):r for r in report['rows']}
    report['candidate_minus_baseline_praat_median_semitones']={domain:delta(
        by_key[(domain,'ozaki_cpu_replay_backward')]['pitch']['praat_median_hz'],
        by_key[(domain,'baseline_conv_backward')]['pitch']['praat_median_hz']) for domain in ['ort_float32','ort_int8']}
    report['int8_minus_float_praat_median_semitones']={variant:delta(
        by_key[('ort_int8',variant)]['pitch']['praat_median_hz'],
        by_key[('ort_float32',variant)]['pitch']['praat_median_hz']) for variant in variants}
    np.savez_compressed(args.output/'controlled-waveforms.npz',**waveforms)
    write_json(args.output/'domain-crosscheck.json',report)
    event('complete',comparison=report['candidate_minus_baseline_praat_median_semitones'])


if __name__=='__main__':main()
