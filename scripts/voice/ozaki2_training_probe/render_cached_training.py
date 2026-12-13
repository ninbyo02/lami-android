#!/usr/bin/env python3
"""Render isolated initial/host/Android styles through actual sherpa INT8."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import wave
import numpy as np


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def write_json(path, value):
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, allow_nan=False) + '\n')


def event(name, **fields):
    print(json.dumps(dict(event=name, **fields), ensure_ascii=False), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--clone-root', type=Path, default=Path('/home/sato/project/lami-supertonic-voice/clone'))
    parser.add_argument('--comparison', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--report-name', default='cached-comparison.json')
    parser.add_argument('--variants', default='initial,host6,android6')
    args = parser.parse_args()
    report = json.loads((args.comparison / args.report_name).read_text())
    variants = args.variants.split(',')
    assert variants and all(name.replace('_','').isalnum() for name in variants)
    args.output.mkdir(parents=True, exist_ok=False)
    sys.path[:0] = [str(args.clone_root / 'export'), str(args.clone_root.parent / 'runtime')]
    from style_pack import export, load_style, extract
    from supertonic_runtime import REQUIRED_FILES, verify_bundle, create_engine, generation_config, file_hash
    source = args.clone_root.parent / 'runtime/models/sherpa-supertonic3-int8'
    base = verify_bundle(source)
    base_pack = (source / 'voice.bin').read_bytes()
    _, base_dp = extract(base_pack, 0)
    cases = [json.loads(s) for s in (args.clone_root / 'reports/qwen-expanded-20261110/validation.jsonl').read_text().splitlines() if s]
    assert len(cases) == 6 and all(r['split'] == 'validation' for r in cases)
    train = [json.loads(s) for s in (args.clone_root / 'reports/qwen-expanded-20261110/train.jsonl').read_text().splitlines() if s]
    fixed = next(r for r in train if r['id'] == 'usual-thanks')
    assert fixed['text'] == '「ありがとう」'
    cases = [fixed] + cases
    rows, bundles = [], {}
    for variant in variants:
        style = args.comparison / (variant + '.json')
        directory = args.output / variant
        model = directory / 'model'
        model.mkdir(parents=True)
        ttl, dp = load_style(style)
        assert dp.tobytes() == base_dp.tobytes()
        for name in REQUIRED_FILES:
            if name != 'voice.bin':
                (model / name).symlink_to((source / name).resolve())
        patch = export(style, source / 'voice.bin', model / 'voice.bin', 0)
        files = sorted([dict(name=name, bytes=(model/name).stat().st_size, sha256=file_hash(model/name)) for name in REQUIRED_FILES], key=lambda r: r['name'])
        bundle = dict(files=files, bundle_sha256=hashlib.sha256(json.dumps(files, sort_keys=True, separators=(',', ':')).encode()).hexdigest(),
                      bundle_hash_scope=base['bundle_hash_scope'], source_style_sha256=sha(style),
                      source_base_bundle_sha256=base['bundle_sha256'], kind='isolated numerical training comparison; voice quality unreviewed')
        write_json(model / 'manifest.json', bundle)
        verify_bundle(model)
        bundles[variant] = dict(**bundle, patch=patch)
        engine = create_engine(model, threads=2)
        config = generation_config(sid=0, steps=5, seed=42, speed=1., lang='ja', silence_duration=0)
        for case in cases:
            assert case['id'].replace('-', '').isalnum() and sha(case['audio']) == case['sha256']
            audio = engine.generate(case['text'], config)
            samples = np.asarray(audio.samples, dtype=np.float32)
            assert audio.sample_rate == 44100 and samples.ndim == 1 and samples.size and np.isfinite(samples).all()
            wav = directory / (case['id'] + '.wav')
            array = directory / (case['id'] + '.npy')
            np.save(array, samples)
            with wave.open(str(wav), 'wb') as stream:
                stream.setnchannels(1)
                stream.setsampwidth(2)
                stream.setframerate(44100)
                stream.writeframes((np.clip(samples, -1, 1) * 32767).round().astype('<i2').tobytes())
            row = dict(variant=variant, id=case['id'], text=case['text'], audio=str(wav.resolve()), sha256=sha(wav),
                       float_audio=str(array.resolve()), float_sha256=sha(array), sample_rate=44100, samples=len(samples),
                       seconds=len(samples)/44100, peak=float(np.max(np.abs(samples))), clipped_fraction=float(np.mean(np.abs(samples)>1.)),
                       reference_audio=case['audio'], reference_sha256=case['sha256'], style_sha256=sha(style),
                       model_bundle_sha256=bundle['bundle_sha256'], split=case['split'], physical_device=False)
            rows.append(row)
            event('native_rendered', variant=variant, id=case['id'], seconds=row['seconds'])
        patch['runtime_synthesis_verified'] = True
        write_json(model / 'voice.bin.json', patch)
        del engine
    assert sha(source / 'voice.bin') == hashlib.sha256(base_pack).hexdigest()
    write_json(args.output / 'native.json', dict(schema=1, scope='actual sherpa INT8 CPU; fixed training text plus existing development validation6; no playback or install',
               training_comparison_sha256=sha(args.comparison / args.report_name), rows=rows, bundles=bundles,
               source_stock_voice_unchanged=True, production_voice_changed=False,
               settings=dict(sid=0, steps=5, seed=42, speed=1., language='ja', threads=2),
               strict_training_gradient_gate_passed=report.get('all_strict_gradient_checks_passed')))
    event('complete', clips=len(rows))


if __name__ == '__main__':
    main()
