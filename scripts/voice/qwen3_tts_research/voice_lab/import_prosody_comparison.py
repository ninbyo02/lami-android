#!/usr/bin/env python3
"""Validate and publish the complete PC prosody audition without changing reviews."""
import argparse
import hashlib
import html
import json
import math
from pathlib import Path
from urllib.parse import quote
import sys
import wave
import numpy as np

sys.path.insert(0, '/home/sato/project/lami-android/scripts/voice/qwen3_tts_research/voice_lab')
from import_cp_comparison import apply, require, sha, wave_info

BUNDLE = 'lami-qwen-prosody-pc-20261117'


def prepare(path):
    raw = path.read_bytes()
    report = json.loads(raw)
    require(report.get('passed') is True and report.get('schema') == 1, 'Comparison not complete')
    require(report['config']['mode'] == 'student' and report['config']['max_frames'] == 256 and report['natural_max_chars'] == 48, 'Unexpected model configuration')
    require(report['long_sentence_fallback_control_equal'] is True, 'Long fallback control changed')
    require(report['automatic_text_rewriting'] is False and report['waveform_postprocessing'] is False, 'Unexpected speech processing')
    control = report['unchanged_short_control']
    require(control['passed'] and control['current']['wav_sha256'] == control['candidate']['wav_sha256'], 'Short control changed')
    for value in [control['current'], control['candidate']]:
        require(sha(Path(value['wav'])) == value['wav_sha256'], 'Control WAV changed')
    cases = report['cases']
    require([c['id'] for c in cases] == ['boundary-01','boundary-02','greeting-01'], 'Unexpected cases')
    manifest = dict(schema=1,bundle_id=BUNDLE,audio_variants=['current','candidate'],
        source_report_sha256=sha(path),source_code_sha256=report['source_sha256'],
        subjective_naturalness='pending user listening',scope=report['scope'],
        automatic_text_rewriting=False,unchanged_short_control=True,cases=[])
    copies = []
    for index, case in enumerate([c for c in cases if c['id'] != 'boundary-02'], 1):
        entry = {k:case[k] for k in ['id','kind','seed','text','split']}
        require(case['split'] == 'dev', 'Not a development sample')
        for name in ['current','candidate']:
            row = case['variants'][name]
            text = case.get('candidate_text',case['text']) if name == 'candidate' else case['text']
            require(row['text'] == text and ''.join(p['text'] for p in row['phrases']) == text, 'Spoken text differs')
            if case['kind'] == 'sentence_boundary':
                require(text == case['text'], 'Boundary comparison rewrites words')
            wav = Path(row['wav'])
            require(sha(wav) == row['wav_sha256'], 'WAV changed')
            info = wave_info(wav,row)
            require(row['eos_reached'] and row['pcm_before_eos'] and row['finite'] and row['clipped_samples'] == 0, 'Invalid synthesis')
            require(sum(p['samples'] for p in row['phrases']) == info['samples'], 'Phrase sample count differs')
            for i, phrase in enumerate(row['phrases']):
                require(phrase['eos_reached'] and phrase['pcm_before_eos'] and phrase['full_decode_pcm16_max_units'] <= 1, 'Invalid phrase completion')
                codes = np.load(wav.parent/f'phrase-{i}.codes.npy', allow_pickle=False)
                require(codes.shape == (phrase['frames'],16) and phrase['samples'] == len(codes)*1920, 'Code shape differs')
                require(np.issubdtype(codes.dtype,np.integer) and np.all((codes>=0)&(codes<2048)), 'Invalid codes')
                require(hashlib.sha256(codes.tobytes()).hexdigest() == phrase['codes_sha256'], 'Codes changed')
            with wave.open(str(wav),'rb') as reader:
                pcm = np.frombuffer(reader.readframes(reader.getnframes()),dtype='<i2')
            require(np.max(np.abs(pcm.astype(np.int32))) < 32767, 'Clipped WAV')
            require(math.isclose(row['generation_ms'],sum(p['elapsed_ms'] for p in row['phrases']),rel_tol=1e-9), 'Time sum differs')
            require(math.isclose(row['generation_rtf'],row['generation_ms']/1000/info['audio_seconds'],rel_tol=1e-9), 'RTF differs')
            filename = f"{index:02d}-{case['id']}-{name}-{row['wav_sha256'][:10]}.wav"
            entry[name] = dict(info,filename=filename,sha256=row['wav_sha256'],bytes=wav.stat().st_size,
                text=text,phrases=row['phrases'],generation_ms=row['generation_ms'],generation_rtf=row['generation_rtf'],
                first_tts_pcm_ms=row['first_tts_pcm_ms'],clipped_samples=0)
            copies.append((wav,filename))
        manifest['cases'].append(entry)
    require(path.read_bytes() == raw, 'Report changed during preparation')
    return manifest,copies,raw


def section_for(manifest):
    parts = [f'<!-- BEGIN {BUNDLE} -->',f'<section class="card voice-preview" id="{BUNDLE}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — 抑揚と話し方の比較（2026-11-17）</h2>',
        '<p>同じ高速版の声で、文の途中を分ける読み方と、文末までまとめる読み方を比較します。声の自然さは試聴でご判断ください。</p>',
        '<p>長い文では、文末の到着を待つ分だけ話し始めが遅くなる場合があります。生成時間はPC単独・モデル常駐後の値です。</p>',
        f'<p><a href="/?character={BUNDLE}#summary">4音声の評価・メモを開く</a></p>']
    for index, case in enumerate(manifest['cases'],1):
        greeting = case['kind'] == 'explicit_punctuation_audition'
        title = '挨拶の語尾表記の比較' if greeting else '語尾を途中で切らない比較'
        parts += [f'<details open style="margin-top:16px"><summary style="cursor:pointer;font-weight:700">{index}. {title}</summary>']
        if greeting:
            parts.append('<p>「こんにちは。」と「こんにちは！」を比較します。感嘆符はこの試聴用です。文章を自動で書き換える設定ではありません。</p>')
        else:
            parts.append(f'<p>{html.escape(case["text"])}</p>')
        parts.append('<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-top:12px">')
        for name in ['current','candidate']:
            row=case[name]
            label = row['text'] if greeting else ('現在の文分割' if name == 'current' else '文末までまとめた候補')
            identifier=f'{BUNDLE}-{case["id"]}-{name}'
            url='/audio/'+quote(BUNDLE+'/'+row['filename'],safe='/')
            parts.append(f'<div><div id="{identifier}">{html.escape(label)}</div><div class="meta" style="white-space:normal">音声 {row["audio_seconds"]:.2f}秒 · 合計生成 {row["generation_ms"]/1000:.2f}秒 · {len(row["phrases"])}発話</div><audio controls preload="none" aria-labelledby="{identifier}" data-src="{url}"></audio></div>')
        parts.append('</div></details>')
    parts += ['</section>',f'<!-- END {BUNDLE} -->','']
    return '\n'.join(parts)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for key in ['report','lab-root','output']:
        parser.add_argument('--'+key,type=Path,required=True)
    args=parser.parse_args()
    manifest,copies,raw=prepare(args.report)
    receipt=apply(args.lab_root,args.output,manifest,copies,section_for(manifest))
    if receipt['status']=='imported':
        (args.output/'report.snapshot.json').write_bytes(raw)
    print(json.dumps(receipt,ensure_ascii=False,indent=2))


if __name__=='__main__': main()
