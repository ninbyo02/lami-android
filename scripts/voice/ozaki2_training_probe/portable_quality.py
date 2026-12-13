"""Real-arithmetic port of the pinned ReferencePitch/VoiceTargetLoss objective.

The original files stay unchanged. Real/imaginary butterflies replace complex
FFT/STFT operators; masked reductions replace dynamic
voiced indexing. Lag choice and the voiced mask retain the original detach.
Callers MUST reject voiced_count < 3, including on the native runtime.
"""
import math
import torch
from torch import nn
import torch.nn.functional as F


QUALITY_FIELDS = ['mean_semitones', 'std_semitones', 'soft_voiced_fraction',
                  'voiced_fraction', 'spectral_mean_db', 'spectral_std_db', 'harmonicity_db']


def pack_quality(value):
    return torch.cat([value[key].reshape(-1) for key in QUALITY_FIELDS]).reshape(1, 13)


def unpack_quality(vector):
    x = vector.reshape(-1)
    return dict(mean_semitones=x[0], std_semitones=x[1], soft_voiced_fraction=x[2],
                voiced_fraction=x[3], spectral_mean_db=x[4:8], spectral_std_db=x[8:12], harmonicity_db=x[12])


class PortableFFT(nn.Module):
    """Unnormalized radix-2 forward, normalized inverse, in real tensor ops."""
    def __init__(self, size, dtype=torch.float32):
        super().__init__()
        self.size = size
        self.stages = int(math.log2(size))
        assert 2**self.stages == size
        reverse = [int(f'{i:0{self.stages}b}'[::-1], 2) for i in range(size)]
        self.register_buffer('reverse', torch.tensor(reverse, dtype=torch.int64))
        for stage in range(1, self.stages+1):
            half = 2**(stage-1)
            angle = -2*math.pi*torch.arange(half, dtype=torch.float64)/(half*2)
            self.register_buffer(f'cosine_{stage}', angle.cos().to(dtype).reshape(1, 1, half))
            self.register_buffer(f'sine_{stage}', angle.sin().to(dtype).reshape(1, 1, half))

    def forward(self, real, imaginary=None, inverse=False):
        real = F.pad(real, (0, self.size-real.shape[-1])).index_select(-1, self.reverse)
        imaginary = torch.zeros_like(real) if imaginary is None else F.pad(imaginary, (0, self.size-imaginary.shape[-1])).index_select(-1, self.reverse)
        for stage in range(1, self.stages+1):
            width = 2**stage
            half = width//2
            a, b = real.reshape(-1, self.size//width, width), imaginary.reshape(-1, self.size//width, width)
            cosine = getattr(self, f'cosine_{stage}')
            sine = getattr(self, f'sine_{stage}') * (-1 if inverse else 1)
            tr = a[..., half:]*cosine-b[..., half:]*sine
            ti = a[..., half:]*sine+b[..., half:]*cosine
            real = torch.cat([a[..., :half]+tr, a[..., :half]-tr], dim=-1).reshape(-1, self.size)
            imaginary = torch.cat([b[..., :half]+ti, b[..., :half]-ti], dim=-1).reshape(-1, self.size)
        return (real/self.size, imaginary/self.size) if inverse else (real, imaginary)


class PortableQuality(nn.Module):
    def __init__(self, original, sample_rate, samples):
        super().__init__()
        self.sample_rate = int(sample_rate)
        self.samples = int(samples)
        self.resampler = original.yin.resamplers[str(sample_rate)]
        self.hop = original.yin.hop
        self.window_size = original.yin.window
        self.lo, self.hi = original.yin.lo, original.yin.hi
        self.anchor_policy = getattr(original.yin, 'anchor_policy', 'legacy')
        n16 = math.ceil(samples * 16000 / sample_rate)
        frames = n16 // self.hop + 1
        self.register_buffer('positions', torch.arange(n16).reshape(1, -1))
        self.register_buffer('frame_positions', torch.arange(frames) * self.hop)
        self.register_buffer('frame_indices', (torch.arange(frames)[:, None] * self.hop + torch.arange(1024)[None, :]).reshape(-1))
        self.register_buffer('lags', torch.arange(self.hi + 2))
        self.register_buffer('tau', torch.arange(1, self.hi + 2, dtype=torch.float32))
        self.register_buffer('window', original.window.detach().clone())
        self.fft2048 = PortableFFT(2048, dtype=original.window.dtype)
        self.fft1024 = PortableFFT(1024, dtype=original.window.dtype)
        frequencies = torch.arange(513, dtype=torch.float32) * (16000 / 1024)
        self.register_buffer('bands', torch.stack([((frequencies >= low) & (frequencies < high)).to(original.window.dtype)
                                                 for low, high in [(150,500),(500,1500),(1500,4000),(4000,7500)]], dim=1))

    def stats(self, audio, valid_samples):
        x = self.resampler(audio.reshape(1, -1).to(self.window.dtype))
        # Original resampling crops to ceil(valid_samples * 16000 / rate).
        # Remove the padded input's resampling tail before framing.
        valid16 = torch.div(valid_samples * 16000 + self.sample_rate - 1, self.sample_rate, rounding_mode='floor').reshape(())
        x = x * (self.positions < valid16).to(x.dtype)
        valid_frames = self.frame_positions <= valid16
        raw_frames = F.pad(x, (512, 512)).reshape(-1).index_select(0, self.frame_indices).reshape(-1, 1024)
        rms = raw_frames.square().mean(-1).sqrt()
        frames = raw_frames - raw_frames.mean(-1, keepdim=True)
        anchor = frames[:, :self.window_size]
        fr, fi = self.fft2048(frames)
        ar, ai = self.fft2048(anchor)
        correlation, _ = self.fft2048(fr*ar+fi*ai, fi*ar-fr*ai, inverse=True)
        correlation = correlation[:, :self.hi+2]
        prefix = F.pad(frames.square().cumsum(-1), (1, 0))
        moving = prefix.index_select(1, self.lags + self.window_size) - prefix.index_select(1, self.lags)
        difference = (anchor.square().sum(-1, keepdim=True) + moving - 2*correlation).clamp_min(0)
        normalized = difference[:, 1:] * self.tau / difference[:, 1:].cumsum(-1).clamp_min(1e-8)
        cmndf = F.pad(normalized, (1, 0), value=1)
        left, center, right = cmndf[:, :-2], cmndf[:, 1:-1], cmndf[:, 2:]
        offsets = (.5 * (left-right) / (left-2*center+right).clamp_min(1e-8)).clamp(-.5, .5)
        refined = (center + .25*(right-left)*offsets).clamp_min(0)
        with torch.no_grad():
            local = (center <= left) & (center < right)
            valid_lags = (self.lags[1:-1] >= self.lo) & (self.lags[1:-1] <= self.hi)
            scores = torch.where(local & valid_lags, refined, torch.full_like(refined, float('inf')))
            best = scores.min(-1).values
            eligible = local & valid_lags & (scores <= best[:, None] + .02)
            first = eligible.to(torch.int64).argmax(-1) + 1
            fallback = cmndf[:, self.lo:self.hi+1].argmin(-1) + self.lo
            selected = torch.where(eligible.any(-1), first, fallback)
        c = cmndf.gather(1, selected[:, None]).squeeze(1)
        l = cmndf.gather(1, (selected-1)[:, None]).squeeze(1)
        r = cmndf.gather(1, (selected+1)[:, None]).squeeze(1)
        delta = (.5 * (l-r) / (l-2*c+r).clamp_min(1e-8)).clamp(-.5, .5)
        frequency = 16000 / (selected.to(x.dtype) + delta)
        loud = rms > torch.maximum((rms.detach()*valid_frames).max()*.03, rms.new_tensor(1e-4))
        if self.anchor_policy == 'anchor_ac_v1':
            with torch.no_grad():
                ac = raw_frames[:, :self.window_size]-raw_frames[:, :self.window_size].mean(-1, keepdim=True)
                anchor_rms = ac.square().mean(-1).sqrt()
                usable = (anchor_rms > torch.maximum((anchor_rms*valid_frames).max()*.03, anchor_rms.new_tensor(1e-4))) & valid_frames
        else:
            usable = valid_frames
        voiced = ((c.detach() < .2) & loud.detach() & valid_frames & usable).detach()
        weight = voiced.to(x.dtype)
        count = weight.sum()
        denominator = count.clamp_min(1)  # Guard is enforced by callers, never a silent valid loss.
        semitones = 12*torch.log2(frequency/440)
        mean = (semitones*weight).sum()/denominator
        std = (((semitones-mean).square()*weight).sum()/denominator + 1e-8).sqrt()
        frame_count = valid_frames.to(x.dtype).sum().clamp_min(1)
        soft = (torch.sigmoid((.2-c)/.03)*valid_frames*usable).sum()/frame_count
        windowed = raw_frames*self.window
        real, imaginary = self.fft1024(windowed)
        spectrum = real[:, :513].square() + imaginary[:, :513].square()
        energies = (spectrum @ self.bands).clamp_min(1e-10)
        relative = 10*torch.log10(energies/energies.sum(1, keepdim=True))
        spectral_mean = (relative*weight[:, None]).sum(0)/denominator
        spectral_std = (((relative-spectral_mean).square()*weight[:, None]).sum(0)/denominator).sqrt()
        periodicity = 1-c
        harmonicity = 10*torch.log10(periodicity.clamp(.001, .9999)/(1-periodicity).clamp_min(1e-4))
        stats = dict(mean_semitones=mean, std_semitones=std, soft_voiced_fraction=soft,
                     voiced_fraction=count/frame_count, spectral_mean_db=spectral_mean,
                     spectral_std_db=spectral_std, harmonicity_db=(harmonicity*weight).sum()/denominator)
        return stats, dict(voiced_count=count, voiced=voiced, selected=selected, frequency=frequency, cmndf_selected=c, rms=rms, anchor_usable=usable)

    def forward(self, audio, valid_samples):
        stats, diagnostic = self.stats(audio, valid_samples)
        return pack_quality(stats).float(), diagnostic['voiced_count'].reshape(1).float()


class QualityWaveGradient(nn.Module):
    """Small native backward test with real generated audio as the parameter."""
    def __init__(self, quality, waveform, weights):
        super().__init__()
        self.quality = quality
        self.waveform = nn.Parameter(waveform.detach().clone())
        self.register_buffer('valid_samples', torch.tensor([waveform.shape[-1]], dtype=torch.int64))
        self.pitch_weight, self.spectral_weight = weights

    def forward(self, target):
        from voice_target_loss import VoiceTargetLoss
        stats, diagnostic = self.quality.stats(self.waveform, self.valid_samples)
        expected = unpack_quality(target)
        pitch = VoiceTargetLoss.pitch_distance(stats, expected)
        spectral = VoiceTargetLoss.spectral_distance(stats, expected)
        loss = self.pitch_weight*pitch + self.spectral_weight*spectral
        return loss.float(), torch.stack([pitch.detach(), spectral.detach(), diagnostic['voiced_count'], stats['voiced_fraction'].detach()]).float()


class TeacherQualityDiagnostics(nn.Module):
    """Frozen feature output plus masks, for the corrected teacher validation."""
    def __init__(self,quality):super().__init__();self.quality=quality
    def forward(self,audio,valid_samples):
        stats,debug=self.quality.stats(audio,valid_samples)
        return pack_quality(stats).float(),debug['voiced_count'].reshape(1).float(),debug['voiced'].float(),debug['anchor_usable'].float()
