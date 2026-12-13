"""Fixed-text full objective with runtime targets and the full train29 centroid.

TTS/WavLM/TTL remain float32. Pitch/spectral computation may use float64;
that precision choice is explicit in the export report and separate controls.
"""
import torch
from export_single_update import SpeakerUpdate
from portable_quality import PortableQuality, unpack_quality


class FullQualityUpdate(SpeakerUpdate):
    def __init__(self, model, wv, initial, prompt, quality, calibration):
        super().__init__(model, wv, initial, prompt)
        self.quality = PortableQuality(quality, 44100, self.audio_samples)
        self.calibration = calibration
        with torch.no_grad():
            self.register_buffer('te_baseline', model.text_encoder(prompt.ids, initial, prompt.mask).detach().clone())
            audio = model.waveform_forward(prompt.ids, prompt.mask, initial, prompt.latent, prompt.latent_mask, steps=5).reshape(1, -1)[..., :self.audio_samples]
            base = quality.stats(audio.to(quality.window.dtype), 44100)
            self.register_buffer('initial_voiced_fraction', base['voiced_fraction'].float().detach().clone())
        self.register_buffer('valid_samples', torch.tensor([self.audio_samples], dtype=torch.int64))

    def forward(self, target_mean, target_std, target_quality, centroid_mean, centroid_std):
        from voice_target_loss import VoiceTargetLoss
        from train_usual_voice_expanded import normalized_te_drift
        audio = self.model.waveform_forward(self.ids, self.mask, self.ttl, self.latent, self.latent_mask, steps=5).reshape(1, -1)[..., :self.audio_samples]
        speaker_stats = self.wv.stats(audio, 44100)
        speaker = .5*self.wv.distance(speaker_stats, (target_mean, target_std)) + .5*self.wv.distance(speaker_stats, (centroid_mean, centroid_std))
        stats, diagnostic = self.quality.stats(audio, self.valid_samples)
        target = unpack_quality(target_quality)
        pitch = VoiceTargetLoss.pitch_distance(stats, target)
        spectral = VoiceTargetLoss.spectral_distance(stats, target)
        te = normalized_te_drift(self.model.text_encoder(self.ids, self.ttl, self.mask), self.te_baseline, self.mask)
        anchor = .02*torch.nn.functional.mse_loss(self.ttl, self.initial_ttl)/(.001**2)
        loss = speaker + self.calibration['pitch_weight']*pitch + self.calibration['spectral_weight']*spectral + self.calibration['TE_weight']*te + anchor
        metrics = torch.stack([value.float() for value in [speaker.detach(), pitch.detach(), spectral.detach(), te.detach(), anchor.detach(),
            stats['voiced_fraction'].detach(), diagnostic['voiced_count'],
            stats['voiced_fraction'].detach()/self.initial_voiced_fraction, audio.detach().abs().max()]])
        return loss.float(), metrics
