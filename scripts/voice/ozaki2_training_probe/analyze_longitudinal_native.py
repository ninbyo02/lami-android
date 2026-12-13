#!/usr/bin/env python3
"""Independent Praat and local ASR diagnostics for the fixed six native outputs."""
import argparse
import hashlib
import importlib.metadata
import json
from pathlib import Path
import subprocess
import sys
import unicodedata

import numpy as np

from host_backend import error_metrics


def sha(path):return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def normalize(text):
    return ''.join(c for c in unicodedata.normalize('NFKC',text).lower() if not c.isspace() and not unicodedata.category(c).startswith(('P','Z')))


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root',type=Path,default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--native',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    args=parser.parse_args();args.output.mkdir(parents=True,exist_ok=False)
    sys.path[:0]=[str(args.clone_root/'reports/qwen-clear-high-20261124'),
                 str(args.clone_root/'evaluation/asr_deps'),str(args.clone_root/'research/pitch-audit/deps')]
    from analyze_target import acoustic
    from faster_whisper import WhisperModel
    pin=json.loads((args.clone_root/'evaluation/asr-model-manifest.json').read_text())
    for row in pin['files']:
        if sha(Path(pin['directory'])/row['name'])!=row['sha256']:raise ValueError('Local ASR model hash mismatch')
    recognizer=WhisperModel(pin['directory'],device='cpu',compute_type='int8',cpu_threads=2,num_workers=1,local_files_only=True)
    manifest=json.loads(args.native.read_text());by_key={(r['variant'],r['id']):r for r in manifest['rows']}
    cache={};rows=[]
    def recognize(path):
        key=sha(path)
        if key not in cache:
            raw=subprocess.check_output(['ffmpeg','-nostdin','-v','error','-threads','1','-i',str(path),'-ar','16000','-ac','1','-f','f32le','pipe:1'])
            segments,_=recognizer.transcribe(np.frombuffer(raw,dtype='<f4'),language='ja',beam_size=5,temperature=0,
                                             condition_on_previous_text=False,vad_filter=False)
            cache[key]=''.join(s.text for s in segments)
        return cache[key]
    for row in manifest['rows']:
        assert sha(row['audio'])==row['sha256'] and sha(row['reference_audio'])==row['reference_sha256']
        baseline=by_key[('baseline_conv_backward',row['id'])]
        assert sha(row['float_audio'])==row['float_sha256'] and sha(baseline['float_audio'])==baseline['float_sha256']
        actual=np.load(row['float_audio']);reference=np.load(baseline['float_audio'])
        if actual.shape!=reference.shape:raise ValueError('Native waveform length changed with frozen DP')
        transcript=recognize(row['audio']);baseline_transcript=recognize(baseline['audio'])
        item={'variant':row['variant'],'id':row['id'],'transcript':transcript,'baseline_transcript':baseline_transcript,
              'normalized_asr_matches_baseline':normalize(transcript)==normalize(baseline_transcript),
              'audio_difference_from_final_baseline':error_metrics(actual,reference),
              'native_metrics':{k:row[k] for k in ['seconds','peak','clipped_fraction']},
              'praat':acoustic(row['audio']),'teacher_praat':acoustic(row['reference_audio'])}
        rows.append(item);print(json.dumps({'variant':row['variant'],'id':row['id'],'asr_matches_baseline':item['normalized_asr_matches_baseline']}),flush=True)
    candidate=[r for r in rows if r['variant']=='ozaki_cpu_replay_backward']
    summary={'schema':1,'scope':'validation6; native INT8 outputs; independent Praat and local ASR hypotheses',
             'native_manifest_sha256':sha(args.native),'asr_model_revision':pin['revision'],
             'faster_whisper':importlib.metadata.version('faster-whisper'),
             'candidate_asr_matches_baseline_count':sum(r['normalized_asr_matches_baseline'] for r in candidate),
             'candidate_clipped_samples':sum(r['native_metrics']['clipped_fraction']>0 for r in candidate),
             'candidate_max_wave_relative_l2':max(r['audio_difference_from_final_baseline']['relative_l2'] for r in candidate),
             'rows':rows,'perceptual_voice_quality_reviewed':False,'physical_device_measured':False}
    (args.output/'native-analysis.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2,allow_nan=False)+'\n')
    (args.output/'asr-cache.json').write_text(json.dumps(cache,ensure_ascii=False,indent=2)+'\n')


if __name__=='__main__':
    main()
