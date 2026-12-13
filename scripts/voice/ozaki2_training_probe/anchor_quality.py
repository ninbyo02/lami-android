"""Versioned YIN correction: the comparison anchor must contain usable AC energy.

Independent reference uses the original complex FFT. PortableQuality uses its
real/imaginary FFT and reads the same explicit policy. Original sources and the
legacy default remain unchanged. Thresholds are declared before validation:
anchor AC RMS > max(0.03 * utterance peak anchor AC RMS, 1e-4).
"""
import torch
from torch import nn
import torch.nn.functional as F

REVISION = 'anchor_ac_v1'


class AnchorPitch(nn.Module):
    def __init__(self, base):
        super().__init__()
        self.resamplers=base.resamplers
        self.hop,self.window,self.lo,self.hi=base.hop,base.window,base.lo,base.hi
        self.anchor_policy=REVISION

    def analyse(self,wave,sample_rate):
        if wave.ndim==1:wave=wave.unsqueeze(0)
        if wave.ndim!=2 or wave.shape[0]!=1:raise ValueError('Expected one utterance')
        wave=self.resamplers[str(sample_rate)](wave)
        raw=F.pad(wave,(512,512)).unfold(-1,1024,self.hop)[0]
        rms=raw.square().mean(-1).sqrt()
        frames=raw-raw.mean(-1,keepdim=True);anchor=frames[:,:self.window]
        correlation=torch.fft.irfft(torch.fft.rfft(frames,n=2048)*torch.fft.rfft(anchor,n=2048).conj(),n=2048)
        prefix=F.pad(frames.square().cumsum(-1),(1,0));lags=torch.arange(self.hi+2,device=wave.device)
        moving=prefix[:,lags+self.window]-prefix[:,lags]
        difference=(anchor.square().sum(-1,keepdim=True)+moving-2*correlation[:,:self.hi+2]).clamp_min(0)
        tau=torch.arange(1,self.hi+2,device=wave.device,dtype=wave.dtype)
        cmndf=F.pad(difference[:,1:]*tau/difference[:,1:].cumsum(-1).clamp_min(1e-8),(1,0),value=1)
        left,center,right=cmndf[:,:-2],cmndf[:,1:-1],cmndf[:,2:]
        offsets=(.5*(left-right)/(left-2*center+right).clamp_min(1e-8)).clamp(-.5,.5)
        refined=(center+.25*(right-left)*offsets).clamp_min(0)
        with torch.no_grad():
            local=(center<=left)&(center<right)
            valid=(lags[1:-1]>=self.lo)&(lags[1:-1]<=self.hi)
            scores=torch.where(local&valid,refined,torch.full_like(refined,float('inf')))
            best=scores.min(-1).values
            eligible=local&valid&(scores<=best[:,None]+.02)
            first=eligible.to(torch.int64).argmax(-1)+1
            fallback=cmndf[:,self.lo:self.hi+1].argmin(-1)+self.lo
            selected=torch.where(eligible.any(-1),first,fallback)
        c=cmndf.gather(1,selected[:,None]).squeeze(1)
        l=cmndf.gather(1,(selected-1)[:,None]).squeeze(1)
        r=cmndf.gather(1,(selected+1)[:,None]).squeeze(1)
        delta=(.5*(l-r)/(l-2*c+r).clamp_min(1e-8)).clamp(-.5,.5)
        frequency=16000/(selected.to(wave.dtype)+delta)
        with torch.no_grad():
            ac=raw[:,:self.window]-raw[:,:self.window].mean(-1,keepdim=True)
            anchor_rms=ac.square().mean(-1).sqrt()
            usable=anchor_rms>torch.maximum(anchor_rms.max()*.03,anchor_rms.new_tensor(1e-4))
            loud=rms>torch.maximum(rms.max()*.03,rms.new_tensor(1e-4))
            voiced=(c.detach()<.2)&loud&usable
        weight=voiced.to(wave.dtype);count=weight.sum();denominator=count.clamp_min(1)
        semitones=12*torch.log2(frequency/440)
        mean=(semitones*weight).sum()/denominator
        std=(((semitones-mean).square()*weight).sum()/denominator+1e-8).sqrt()
        return dict(frequency=frequency,voiced=voiced,periodicity=1-c,mean_semitones=mean,std_semitones=std,
            voiced_fraction=weight.mean(),frames=len(weight),voiced_count=count,
            soft_voiced_fraction=(torch.sigmoid((.2-c)/.03)*usable).mean(),anchor_usable=usable,anchor_ac_rms=anchor_rms)

    def forward(self,wave,sample_rate):
        value=self.analyse(wave,sample_rate)
        if int(value['voiced_count'])<3:raise ValueError('Fewer than three anchor-qualified voiced frames')
        return value


def make_quality(revision='legacy',dtype=torch.float64,device='cpu'):
    from voice_target_loss import VoiceTargetLoss
    quality=VoiceTargetLoss(device)
    if revision==REVISION:quality.yin=AnchorPitch(quality.yin)
    elif revision!='legacy':raise ValueError('Unknown quality revision: '+revision)
    return quality.to(dtype=dtype).eval()
