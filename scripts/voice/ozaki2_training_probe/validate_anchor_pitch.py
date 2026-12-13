#!/usr/bin/env python3
"""Independent known-frequency, DC/silence and adversarial-onset checks."""
import argparse
from pathlib import Path
import sys
import numpy as np
import torch
from anchor_quality import make_quality,REVISION
from profile_training import write_json,event


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--output',type=Path,required=True);args=p.parse_args()
    root=Path('/home/sato/project/lami-supertonic-voice/clone')
    sys.path[:0]=[str(root/'reports/qwen-clear-high-20261124'),str(root/'research/pitch-audit/deps')]
    import parselmouth
    torch.set_num_threads(4);torch.manual_seed(42)
    reference=make_quality(REVISION,dtype=torch.float64);legacy=make_quality('legacy',dtype=torch.float64)
    protocol=dict(quality_revision=REVISION,synthetic_frequencies_hz=[170,220,440,600,750],sample_rate=16000,seconds=2,
        offsets=[0,.2],median_frequency_relative_error_max=.01,voiced_fraction_min=.8,
        independent_method='Praat autocorrelation 65-800 Hz',validation_audio_accessed=False)
    rows=[];t=torch.arange(32000,dtype=torch.float64)/16000
    with torch.no_grad():
        for hz in protocol['synthetic_frequencies_hz']:
            for offset in protocol['offsets']:
                wave=(offset+.15*torch.sin(2*torch.pi*hz*t)+.03*torch.sin(4*torch.pi*hz*t)).reshape(1,-1)
                value=reference.yin(wave,16000);frequency=value['frequency'][value['voiced']].numpy()
                pitch=parselmouth.Sound(wave.numpy().reshape(-1),sampling_frequency=16000).to_pitch_ac(time_step=.01,pitch_floor=65,pitch_ceiling=800)
                praat=pitch.selected_array['frequency'];praat=praat[praat>0]
                observed=float(np.median(frequency));independent=float(np.median(praat))
                row=dict(hz=hz,dc_offset=offset,median_hz=observed,praat_median_hz=independent,voiced_fraction=float(value['voiced_fraction']),
                    relative_frequency_error=abs(observed/hz-1),praat_relative_frequency_error=abs(independent/hz-1))
                row['passed']=row['relative_frequency_error']<=.01 and row['praat_relative_frequency_error']<=.01 and row['voiced_fraction']>=.8
                rows.append(row);assert row['passed'],row
        invalid=[]
        for name,wave in [('silence',torch.zeros(1,32000,dtype=torch.float64)),('constant_dc',torch.full((1,32000),.2,dtype=torch.float64)),
                          ('almost_constant_dc',torch.full((1,32000),.2,dtype=torch.float64)+torch.randn(1,32000,dtype=torch.float64)*1e-7)]:
            value=reference.yin.analyse(wave,16000)
            refused=False
            try:reference.stats(wave,16000)
            except ValueError:refused=True
            row=dict(id=name,voiced_count=int(value['voiced_count']),soft_voiced_fraction=float(value['soft_voiced_fraction']),refused=refused)
            assert row['voiced_count']==0 and row['soft_voiced_fraction']==0 and refused,row
            invalid.append(row)
        onset=(.15*torch.sin(2*torch.pi*220*t)).reshape(1,-1);onset[:,:900]=0
        old=legacy.yin(onset,16000);new=reference.yin(onset,16000)
        transition=dict(frame_index=1,legacy_voiced=bool(old['voiced'][1]),corrected_voiced=bool(new['voiced'][1]),
                        anchor_ac_rms=float(new['anchor_ac_rms'][1]),corrected_anchor_usable=bool(new['anchor_usable'][1]))
        assert not transition['corrected_voiced'] and not transition['corrected_anchor_usable'] and transition['anchor_ac_rms']==0
    result=dict(schema=1,protocol=protocol,known_frequency_checks=rows,invalid_inputs=invalid,onset_check=transition,
                all_checks_passed=True,source_teacher_or_validation_audio_used=False)
    write_json(args.output,result);event('complete',synthetic_checks=len(rows),invalid_inputs=len(invalid),onset_frame_rejected=True)


if __name__=='__main__':main()
