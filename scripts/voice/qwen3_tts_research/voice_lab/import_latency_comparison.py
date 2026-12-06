#!/usr/bin/env python3
"""Prepare or import the approved LAMI voice and a lower-latency decoder batch."""
from __future__ import annotations
import argparse
import html
import io
import json
from pathlib import Path
from urllib.parse import quote

import numpy as np
import soundfile as sf

from import_cp_comparison import apply, require, sha, wave_info

BUNDLE = 'lami-qwen-latency-pc-20261117'
TEACHER_SHA256 = 'c569a8502034a7aa1c4524f83bd9f0923378a3347e325bccc87ec43f2a4744b9'
CASES = (
    ('dev-000', '星がよく見えるね。空気が澄んでいるのかな。', 1100, 'batch2-dev000'),
    ('dev-001', '写真を撮るなら、こっちの場所が明るいよ。', 1101, 'batch2-audition'),
)
TOLERANCES = dict(fp32_max_abs_error=3e-6, fp32_rmse=2e-7, pcm16_max_units=1)


def read_artifact(directory, raw_path, text, seed, batch_frames):
    report_path = directory / 'report.json'
    cli = json.loads(report_path.read_text())
    report = cli['report']
    config = cli['config']
    require(cli['passed'] is True and cli['tts_backend'] == 'original-graph', 'Incomplete or wrong backend')
    require(report['cp_backend'] == 'original_graph' and report['mode'] == 'teacher', 'Wrong voice backend')
    require(report['teacher_sha256'] == TEACHER_SHA256 and report['student_sha256'] is None
            and report['approximate_codebooks'] == 0, 'Approximate or changed voice weights')
    require(report['eos_reached'] is True and report['pcm_before_eos'] is True
            and report['codebooks'] == 16, 'Incomplete utterance')
    require(report['text'] == text and config['seed'] == seed, 'Text or seed differs')
    require(config == report['effective_config'], 'Effective configuration differs')
    require(config['mode'] == 'teacher' and config['decoder_kind'] == 'packed'
            and config['decoder_batch_frames'] == batch_frames
            and config['first_decoder_batch_frames'] == 1, 'Unexpected decoder configuration')
    require(cli['sample_rate'] == 24000 and cli['pcm_stdout_format'] == 'f32le mono', 'Wrong PCM format')
    if batch_frames == 2:
        require(cli['tts_stream_priority'] == 'high'
                and report['gpu_stream_priority_actual'] == -1, 'Missing tested high-priority route')
    codes_path = directory / 'codes.npy'
    codes = np.load(codes_path, allow_pickle=False)
    require(codes.ndim == 2 and codes.shape[1] == 16 and len(codes) > 0
            and np.issubdtype(codes.dtype, np.integer)
            and np.all((codes >= 0) & (codes < 2048)), 'Invalid codec arrays')
    require(np.array_equal(codes, np.asarray(report['codes']))
            and len(codes) == report['codec_frames'], 'Saved and reported codec arrays differ')
    raw = np.fromfile(raw_path, dtype='<f4')
    require(raw.size == report['pcm_samples'] == len(codes) * 1920
            and raw_path.stat().st_size == cli['pcm_stdout_bytes'] == raw.size * 4, 'PCM sample count differs')
    require(np.isfinite(raw).all() and float(np.max(np.abs(raw))) <= 1, 'Invalid PCM values')
    wav = directory / 'stream.wav'
    require(Path(cli['wav']).resolve() == wav.resolve() and sha(wav) == cli['wav_sha256'], 'Saved WAV hash differs')
    info = wave_info(wav, dict(samples=raw.size, eos_reached=True))
    encoded = io.BytesIO()
    sf.write(encoded, raw, 24000, format='WAV', subtype='PCM_16')
    require(encoded.getvalue() == wav.read_bytes(), 'PCM stdout and saved WAV differ')
    pcm16, rate = sf.read(wav, dtype='int16')
    reference = Path(cli['reference']['wav'])
    require(reference.resolve() == (directory / 'full-reference.wav').resolve()
            and sha(reference) == cli['reference']['wav_sha256'], 'Full-reference WAV hash differs')
    wave_info(reference, dict(samples=raw.size, eos_reached=True))
    full16, full_rate = sf.read(reference, dtype='int16')
    require(rate == full_rate == 24000 and pcm16.shape == full16.shape, 'Full-reference format differs')
    full_units = int(np.max(np.abs(pcm16.astype(np.int32) - full16.astype(np.int32))))
    require(full_units <= 1 and cli['reference']['pcm16_max_units'] <= 1, 'Incremental/full PCM16 parity failed')
    paths = (report_path, codes_path, raw_path, wav, reference)
    return dict(cli=cli, report=report, config=config, codes=codes, raw=raw, pcm16=pcm16,
                wav=wav, info=info, source_sha256={str(p): sha(p) for p in paths})


def prepare(root: Path, reference: Path):
    receipt_path = reference / 'audition-cli-receipt.json'
    receipt = json.loads(receipt_path.read_text())
    require(receipt['passed'] is True, 'Accepted voice receipt failed')
    require([row['id'] for row in receipt['cases']] == [row[0] for row in CASES], 'Wrong accepted utterances')
    sources = {str(receipt_path): sha(receipt_path)}
    manifest = dict(schema=1, bundle_id=BUNDLE, audio_variants=['accepted', 'lower_latency'],
        source_report_sha256=sha(root / 'batch2-audition/report.json'),
        baseline_report_sha256=sha(receipt_path),
        scope='Saved PC development audio for listening; playback here does not measure generation startup',
        candidate='Original FP32 LAMI and all codec IDs retained; decoder batches reduced from four to two',
        audio_processing='Copies of generated WAVs; no gain, pitch, denoise, cropping or resampling',
        pcm_equivalence='Numerically close within recorded tolerances; not bit-identical PCM',
        tolerances=TOLERANCES, source_sha256=sources, cases=[])
    copies = []
    for number, ((case_id, text, seed, candidate_name), approved) in enumerate(zip(CASES, receipt['cases']), 1):
        require(approved['text'] == text and approved['seed'] == seed and approved['split'] == 'dev',
                'Accepted text, seed or development split differs')
        old_dir = reference / 'auditions' / case_id
        old_raw = reference / 'auditions' / (case_id + '.f32')
        require(Path(approved['cli_report']).resolve() == (old_dir / 'report.json').resolve()
                and Path(approved['raw_pcm']).resolve() == old_raw.resolve(), 'Accepted artifact paths differ')
        old = read_artifact(old_dir, old_raw, text, seed, 4)
        new = read_artifact(root / candidate_name, root / (candidate_name + '.f32'), text, seed, 2)
        require(Path(approved['wav']).resolve() == old['wav'].resolve()
                and sha(old['wav']) == approved['wav_sha256'], 'Accepted voice WAV differs from receipt')
        require({k: v for k, v in old['config'].items() if k != 'decoder_batch_frames'}
                == {k: v for k, v in new['config'].items() if k != 'decoder_batch_frames'},
                'Configuration changed beyond decoder batching')
        require(old['report']['sampling'] == new['report']['sampling'], 'Sampling changed')
        require(np.array_equal(old['codes'], new['codes']), 'Original acoustic codec IDs changed')
        require(old['raw'].shape == new['raw'].shape, 'Audio lengths differ')
        error = new['raw'].astype(np.float64) - old['raw'].astype(np.float64)
        rmse = float(np.sqrt(np.mean(error * error)))
        signal = float(np.sqrt(np.mean(old['raw'].astype(np.float64) ** 2)))
        units = new['pcm16'].astype(np.int32) - old['pcm16'].astype(np.int32)
        quality = dict(codec_ids_equal=True, samples=int(error.size),
            fp32_byte_equal=bool(np.array_equal(old['raw'], new['raw'])),
            fp32_max_abs_error=float(np.max(np.abs(error))), fp32_rmse=rmse,
            snr_db=None if rmse == 0 else float(20 * np.log10(signal / rmse)),
            pcm16_max_units=int(np.max(np.abs(units))),
            pcm16_different_samples=int(np.count_nonzero(units)))
        require(quality['fp32_max_abs_error'] <= TOLERANCES['fp32_max_abs_error']
                and rmse <= TOLERANCES['fp32_rmse']
                and quality['pcm16_max_units'] <= TOLERANCES['pcm16_max_units'],
                'Decoder batching exceeds accepted numerical tolerances: ' + case_id)
        entry = dict(id=case_id, text=text, seed=seed, split='dev', comparison=quality)
        for variant, artifact in [('accepted', old), ('lower_latency', new)]:
            sources.update(artifact['source_sha256'])
            digest = sha(artifact['wav'])
            filename = f'{number:02d}-{case_id}-{variant}-{digest[:10]}.wav'
            entry[variant] = dict(artifact['info'], filename=filename, sha256=digest,
                bytes=artifact['wav'].stat().st_size, generation_rtf=artifact['cli']['rtf'],
                first_tts_pcm_ms=artifact['cli']['first_callback_ms'], approximate_codebooks=0,
                historical_cp_source_sha256=artifact['report']['cp_graph_source_sha256'],
                historical_priority_source_sha256=artifact['report'].get('gpu_stream_source_sha256'))
            copies.append((artifact['wav'], filename))
        manifest['cases'].append(entry)
    for path, digest in sources.items():
        require(sha(Path(path)) == digest, 'Source changed during preparation: ' + path)
    return manifest, copies


def section(manifest):
    bundle = manifest['bundle_id']
    parts = [f'<!-- BEGIN {bundle} -->',
        f'<section class="card voice-preview" id="{bundle}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — 同じ声で待ち時間を短縮（2026-11-17）</h2>',
        '<p>気に入っていただいた声と、再生開始までの待ち時間を短縮した版を、同じ2文で聴き比べられます。声や音量の加工はしていません。</p>',
        '<p>ここでは保存済みの音声を再生します。読み上げ開始の待ち時間は、この再生では比較できません。</p>',
        f'<p><a href="/?character={bundle}#summary">4音声の評価・メモを開く</a></p>']
    for index, case in enumerate(manifest['cases'], 1):
        parts.extend([f'<h3 style="font-size:16px">{index}. {html.escape(case["text"])}</h3>',
            '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-top:12px">'])
        for variant, label in [('accepted', '承認済みの声'), ('lower_latency', '待ち時間を短縮した版')]:
            row = case[variant]
            element = f'{bundle}-{case["id"]}-{variant}'
            url = '/audio/' + quote(bundle + '/' + row['filename'], safe='/')
            parts.append(f'<div><div id="{element}">{label}</div><div class="meta">音声 {row["audio_seconds"]:.2f}秒</div><audio controls preload="none" aria-labelledby="{element}" data-src="{url}"></audio></div>')
        parts.append('</div>')
    parts.extend(['</section>', f'<!-- END {bundle} -->', ''])
    return '\n'.join(parts)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--root', type=Path, required=True, help='New batch2 artifact root')
    parser.add_argument('--reference', type=Path, required=True, help='Approved original-graph artifact root')
    parser.add_argument('--lab-root', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--prepare-only', action='store_true', help='Validate and save review files without changing Voice Lab')
    args = parser.parse_args()
    require(args.prepare_only or args.lab_root is not None, '--lab-root is required for import')
    manifest, copies = prepare(args.root, args.reference)
    rendered = section(manifest)
    if args.prepare_only:
        args.output.mkdir(parents=True, exist_ok=False)
        (args.output / 'manifest.json').write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n')
        (args.output / 'section.html').write_text(rendered)
        (args.output / 'copies.json').write_text(json.dumps([(str(p), name) for p, name in copies], ensure_ascii=False, indent=2) + '\n')
        result = dict(status='prepared_only', bundle_id=BUNDLE, samples=len(copies),
                      output=str(args.output), voice_lab_changed=False, gpu_work=False)
    else:
        result = apply(args.lab_root, args.output, manifest, copies, rendered)
    print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
