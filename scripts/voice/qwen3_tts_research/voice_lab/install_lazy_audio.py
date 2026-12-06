#!/usr/bin/env python3
"""Install lazy, one-at-a-time audio playback in an existing Voice Lab page."""
from __future__ import annotations
import argparse
import hashlib
import json
import os
import re
import tempfile
from pathlib import Path

def require(ok, message):
    if not ok:
        raise ValueError(message)

def migrate_html(source, controller):
    if "function setupVoiceAudio(audio)" in source:
        require(not re.search(r'<audio\b[^>]*(?<![\w-])src=', source), "Partly migrated audio markup; inspect before modifying")
        require('void playVoiceAudio(cards[i].querySelector("audio"));' in source, "Continuous playback is not migrated")
        return source
    def convert(match):
        return re.sub(r'(?<![\w-])src=', 'data-src=', match.group(0)).replace('preload="metadata"', 'preload="none"')
    result, count = re.subn(r'<audio\b[^>]*>', convert, source)
    require(count > 0, "No expected audio markup")
    replacements = [
        ('<script>', '<script>\n' + controller),
        ('  const list=$("#list");\n', '  const list=$("#list");\n  list.querySelectorAll("audio[src]").forEach(releaseVoiceAudio);\n'),
        ('    let timer=null;\n', '    setupVoiceAudio(audio);\n    let timer=null;\n'),
        ('            cards[i].querySelector("audio").play();', '            void playVoiceAudio(cards[i].querySelector("audio"));'),
        ('load().catch(e=>{', 'document.querySelectorAll("audio").forEach(setupVoiceAudio);\nload().catch(e=>{'),
        ('</style>', '.audio-action{display:flex;align-items:center;gap:10px;flex-wrap:wrap;margin:8px 0 10px}\n.audio-playback-status{font-size:13px;color:#c5cad3}\n.audio-load-play{min-width:88px;min-height:44px}\n</style>'),
    ]
    for old,new in replacements:
        require(result.count(old) == 1, "Unexpected page structure near " + old[:60])
        result = result.replace(old,new,1)
    require(not re.search(r'<audio\b[^>]*(?<![\w-])src=', result), "Nonlazy media source remains")
    return result

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--lab-root",required=True,type=Path)
    parser.add_argument("--backup",required=True,type=Path)
    args=parser.parse_args()
    index=args.lab_root/"voice-review/index.html"
    reviews=args.lab_root/"voice_reviews.json"
    original=index.read_bytes()
    old_reviews=reviews.read_bytes() if reviews.exists() else None
    controller=Path(__file__).with_name("lazy_audio_controller.js").read_text()
    result=migrate_html(original.decode(),controller).encode()
    if result == original:
        print(json.dumps({"status":"already_installed","index_sha256":hashlib.sha256(original).hexdigest()}))
        return
    require(not args.backup.exists(),"Preserve previous backup")
    args.backup.parent.mkdir(parents=True,exist_ok=True)
    args.backup.write_bytes(original)
    temporary=None
    try:
        with tempfile.NamedTemporaryFile(prefix=".voice-lazy-",suffix=".html",dir=index.parent,delete=False) as out:
            out.write(result)
            temporary=Path(out.name)
        os.chmod(temporary,index.stat().st_mode)
        require(index.read_bytes()==original,"Index changed concurrently")
        os.replace(temporary,index)
        temporary=None
    finally:
        if temporary is not None and temporary.exists():
            temporary.unlink()
    require((reviews.read_bytes() if reviews.exists() else None)==old_reviews,"Reviews changed concurrently; inspect user activity")
    print(json.dumps({"status":"installed","backup":str(args.backup),"index_sha256":hashlib.sha256(result).hexdigest()}))

if __name__=="__main__":
    main()
