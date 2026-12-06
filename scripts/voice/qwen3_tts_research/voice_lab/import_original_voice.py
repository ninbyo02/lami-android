#!/usr/bin/env python3
"""Publish the user's two affected texts only after exact original-voice checks."""
import argparse
import hashlib
import html
import io
import json
from pathlib import Path
import sys
from urllib.parse import quote
import numpy as np
import soundfile as sf

sys.path.insert(0, '/home/sato/project/lami-android/scripts/voice/qwen3_tts_research/voice_lab')
from import_cp_comparison import apply, require, sha, wave_info

BUNDLE='lami-qwen-original-graph-pc-20261117'


def prepare(root, reference):
    receipt=json.loads((root/'audition-cli-receipt.json').read_text())
    old=json.loads(reference.read_text())
    require(receipt['passed'] and old['passed'], 'Incomplete synthesis')
    cases=receipt['cases']
    require([c['id'] for c in cases]==['dev-000','dev-001'], 'Wrong affected utterances')
    refs={c['id']:c for c in old['cases']}
    manifest=dict(schema=1,bundle_id=BUNDLE,audio_variants=['previous','original_fast'],
        source_report_sha256=sha(root/'audition-cli-receipt.json'),baseline_report_sha256=sha(reference),
        scope='Original FP32 LAMI output with exact graph CP; PC warm generation measurements',
        subjective_listening='user reported robotic sound in accelerated candidates, not original LAMI; new playback pending',
        audio_processing='byte copies; no gain, pitch, denoise, resampling or seed changes',cases=[])
    copies=[]
    for number,c in enumerate(cases,1):
        ref=refs[c['id']]
        require(c['text']==ref['text'] and c['seed']==ref['seed'] and c['split']==ref['split']=='dev', 'Text/seed/split changed')
        cli=json.loads(Path(c['cli_report']).read_text());r=cli['report']
        require(cli['passed'] and cli['tts_backend']=='original-graph' and r['cp_backend']=='original_graph', 'Wrong backend')
        require(r['mode']=='teacher' and r['approximate_codebooks']==0 and r['student_sha256'] is None, 'Approximate voice used')
        require(r['eos_reached'] and r['pcm_before_eos'] and r['codebooks']==16, 'Incomplete voice')
        require(cli['reference']['pcm16_max_units']<=1, 'Incremental/full parity failed')
        for path,digest in r['cp_graph_source_sha256'].items():
            require(sha(Path(path))==digest, 'Tested graph source changed: '+path)
        codes=np.load(Path(c['cli_report']).parent/'codes.npy',allow_pickle=False)
        original=ref['variants']['original']
        require(np.array_equal(codes,np.load(original['codes'],allow_pickle=False)), 'Original codec sequence changed')
        require(np.array_equal(codes,np.asarray(r['codes'],dtype=np.int64)), 'Report code sequence changed')
        new=Path(c['wav']);old_wav=Path(original['wav'])
        require(sha(new)==c['wav_sha256']==sha(old_wav)==original['wav_sha256'], 'Original WAV bytes changed')
        raw=np.fromfile(c['raw_pcm'],dtype='<f4')
        require(np.isfinite(raw).all() and np.abs(raw).max()<1, 'Invalid raw PCM')
        require(raw.size==r['pcm_samples']==len(codes)*1920 and Path(c['raw_pcm']).stat().st_size==cli['pcm_stdout_bytes']==raw.size*4, 'Stdout/sample mismatch')
        buf=io.BytesIO();sf.write(buf,raw,24000,format='WAV',subtype='PCM_16')
        require(buf.getvalue()==new.read_bytes(), 'Diagnostics or corruption in PCM stdout')
        entry={k:c[k] for k in ['id','text','seed','split']}
        previous=ref['variants']['current_k2']
        for name,path,metadata in [('previous',Path(previous['wav']),previous),('original_fast',new,dict(samples=r['pcm_samples'],eos_reached=True))]:
            info=wave_info(path,metadata)
            digest=sha(path)
            if name=='previous':require(digest==previous['wav_sha256'], 'Prior candidate changed')
            filename=f'{number:02d}-{c["id"]}-{name}-{digest[:10]}.wav'
            entry[name]=dict(info,filename=filename,sha256=digest,bytes=path.stat().st_size)
            copies.append((path,filename))
        entry['original_fast'].update(original_codes_equal=True,original_wav_bytes_equal=True,
            raw_stdout_validated=True,generation_rtf=cli['rtf'],generation_ms=r['elapsed_ms'],
            first_tts_pcm_ms=cli['first_callback_ms'],approximate_codebooks=0,
            cp_graph_source_sha256=r['cp_graph_source_sha256'])
        manifest['cases'].append(entry)
    return manifest,copies


def section(manifest):
    parts=[f'<!-- BEGIN {BUNDLE} -->',f'<section class="card voice-preview" id="{BUNDLE}" style="scroll-margin-top:240px">',
        '<h2 style="font-size:18px;margin-top:0">LAMI — 元の声を保つ高速版（2026-11-17）</h2>',
        '<p>機械的な響きが気になった2文の比較です。新しい高速版は、元のLAMIと音声データが完全に一致することを確認しています。</p>',
        '<p>同じ文章・記号・生成条件で、以前の軽量化候補と聴き比べられます。声の加工や音量の補正はしていません。</p>',
        f'<p><a href="/?character={BUNDLE}#summary">4音声の評価・メモを開く</a></p>']
    for index,c in enumerate(manifest['cases'],1):
        parts.extend([f'<h3 style="font-size:16px">{index}. {html.escape(c["text"])}</h3>',
            '<div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(230px,1fr));gap:12px;margin-top:12px">'])
        for name,label in [('previous','以前の軽量化候補'),('original_fast','元のLAMIを保つ高速版')]:
            row=c[name];identifier=f'{BUNDLE}-{c["id"]}-{name}'
            url='/audio/'+quote(BUNDLE+'/'+row['filename'],safe='/')
            note=f'音声 {row["audio_seconds"]:.2f}秒'
            if name=='original_fast':note+=f' · PC生成 {row["generation_ms"]/1000:.2f}秒（モデル常駐後）'
            parts.append(f'<div><div id="{identifier}">{label}</div><div class="meta" style="white-space:normal">{note}</div><audio controls preload="none" aria-labelledby="{identifier}" data-src="{url}"></audio></div>')
        parts.append('</div>')
    parts.extend(['</section>',f'<!-- END {BUNDLE} -->',''])
    return '\n'.join(parts)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    for key in ['root','reference','lab-root','output']:p.add_argument('--'+key,type=Path,required=True)
    a=p.parse_args();manifest,copies=prepare(a.root,a.reference)
    result=apply(a.lab_root,a.output,manifest,copies,section(manifest))
    print(json.dumps(result,ensure_ascii=False,indent=2))


if __name__=='__main__':main()
