#!/usr/bin/env python3
"""Original eager six-update control using the exact Android-created targets."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import time
import numpy as np
import torch
from assess_multi_audio import CachedSpeakerUpdate
from profile_training import sha, write_json, event


def load_problem(clone, dataset):
    sys.path[:0] = [str(clone / 'model-port'), str(clone / 'training'), str(clone / 'export')]
    from frozen_supertonic3 import FrozenSupertonic3, load_style_json
    from wavlm_style_loss import WavlmStyleLoss
    manifest = json.loads((dataset / 'curriculum.json').read_bytes())
    targets = []
    for sample in manifest['samples']:
        pair = []
        for item in sample['inputs']:
            path = dataset / item['file']
            assert sha(path) == item['sha256']
            array = np.fromfile(path, dtype='<f4').reshape(item['shape']).copy()
            assert np.isfinite(array).all()
            pair.append(torch.tensor(array))
        targets.append(tuple(pair))
    initial, dp = load_style_json(clone / 'runs/usual-qwen-expanded-001/step-0100.json', 'cpu')
    model = FrozenSupertonic3(device='cpu', conversion='community')
    wv = WavlmStyleLoss(device='cpu')
    prompt = model.prepare_prompt(manifest['generated_text'], dp, lang='ja', seed=42, speed=1.)
    module = CachedSpeakerUpdate(model, wv, initial, prompt).eval()
    assert [n for n, p in module.named_parameters() if p.requires_grad] == ['ttl']
    return manifest, targets, module, initial, dp


def evaluate(module, targets):
    with torch.no_grad():
        return [dict(total=float(total), speaker=float(speaker)) for total, speaker in [module(*target) for target in targets]]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--dataset', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=False)
    torch.set_num_threads(4)
    torch.set_num_interop_threads(2)
    torch.manual_seed(42)
    manifest, targets, module, initial, dp = load_problem(args.clone_root, args.dataset)
    from train_usual_voice_expanded import state_hash, read_teacher
    from style_pack import encode_style
    rows = {r['id']: r for r in [json.loads(s) for s in (args.clone_root / 'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]}
    # Confirm that all cached teacher inputs originate from the existing train split.
    for sample in manifest['samples']:
        row = rows[sample['id']]
        assert row['split'] == 'train' and sha(row['audio']) == row['sha256']
        raw = read_teacher(row['audio'], 'cpu').numpy().astype('<f4').tobytes()
        assert hashlib.sha256(raw).hexdigest() == sample['source_pcm_sha256']
    frozen = dict(tts=state_hash(module.model), wavlm=state_hash(module.wv))
    optimizer = torch.optim.Adam([module.ttl], lr=5e-6)
    result = dict(schema=1, scope='original eager control; three exact Android target pairs; fixed generated text; speaker loss plus anchor',
                  dataset_sha256=sha(args.dataset / 'curriculum.json'), sample_order=[s['id'] for s in manifest['samples']],
                  initial_losses=evaluate(module, targets), updates=[], torch=torch.__version__)

    def snapshot(step):
        ttl = module.ttl.detach().numpy().copy()
        state = optimizer.state.get(module.ttl, {})
        np.savez_compressed(args.output / f'step-{step:04d}.npz', ttl=ttl,
                            m=state['exp_avg'].numpy() if state else np.zeros_like(ttl),
                            v=state['exp_avg_sq'].numpy() if state else np.zeros_like(ttl))
        (args.output / f'step-{step:04d}.json').write_bytes(encode_style(ttl, dp.numpy(),
            dict(kind='isolated eager control', step=step, not_deployed=True, voice_quality='unreviewed')))

    snapshot(0)
    for step in range(1, 7):
        index = (step - 1) % 3
        began = time.monotonic()
        optimizer.zero_grad(set_to_none=True)
        loss, speaker = module(*targets[index])
        loss.backward()
        np.save(args.output / f'gradient-{step}.npy', module.ttl.grad.detach().numpy())
        norm = torch.nn.utils.clip_grad_norm_([module.ttl], 5.)
        optimizer.step()
        with torch.no_grad():
            module.ttl.div_(module.ttl.norm(dim=-1, keepdim=True).clamp_min(1e-8))
        snapshot(step)
        item = dict(step=step, sample_index=index, sample_id=manifest['samples'][index]['id'],
                    loss_before=float(loss.detach()), speaker_before=float(speaker), gradient_norm=float(norm),
                    seconds=time.monotonic() - began)
        result['updates'].append(item)
        write_json(args.output / 'host-training.json', result)
        event('host_update', **item)
    result.update(status='six_eager_updates_complete', final_losses=evaluate(module, targets),
                  frozen_weights_unchanged=frozen == dict(tts=state_hash(module.model), wavlm=state_hash(module.wv)))
    assert result['frozen_weights_unchanged']
    write_json(args.output / 'host-training.json', result)
    event('complete', status=result['status'])


if __name__ == '__main__':
    main()
