#!/usr/bin/env python3
"""Project pinned UniDic inflected pronunciation forms into a small, auditable index.

UniDicExport.java supplies the exact written form and pron, never lemma readings.
Ambiguous surfaces, proper-name-only entries and invalid readings are excluded.
"""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import struct


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    parser.add_argument('--source-manifest', type=Path, required=True)
    args = parser.parse_args()
    entries = {}
    source_rows = 0
    for line in args.source.read_text().splitlines():
        source_rows += 1
        surface, pron, kana, accent, pos, subpos, form = line.split('\t')
        if not 1 <= len(surface) <= 32 or not any('\u3400' <= char <= '\u9fff' for char in surface):
            continue
        value = entries.setdefault(surface, {'readings': set(), 'spellings': set(), 'accents': set(), 'ordinary': False})
        value['readings'].add(pron)
        # Supertonic consumes graphemes, not phonemes. Keep the lexical spelling
        # of long vowels (テイネイ/キョウユウ) instead of feeding テーネー/キョーユー.
        if 'ー' not in pron:
            spelling = pron
        elif len(pron) == len(kana) and all(c != 'ー' or kana[i] in 'アイウエオー' for i, c in enumerate(pron)):
            spelling = ''.join(kana[i] if c == 'ー' else c for i, c in enumerate(pron))
        else:
            spelling = ''
        value['spellings'].add(spelling)
        value['accents'].update(part for part in accent.split(',') if part and part != '*')
        value['ordinary'] |= subpos != '固有名詞' and pos not in ['補助記号', '記号', '空白']
    assert source_rows == 756463, source_rows
    rows = []
    ambiguous = 0
    for surface, value in entries.items():
        if len(value['readings']) != 1 or len(value['spellings']) != 1:
            ambiguous += 1
            continue
        pron = next(iter(value['readings']))
        spelling = next(iter(value['spellings']))
        if not value['ordinary'] or not pron or not spelling or not all('\u30a1' <= c <= '\u30fa' or c == 'ー' for c in pron + spelling):
            continue
        rows.append((surface, pron, spelling, ','.join(sorted(value['accents']))))
    rows.sort(key=lambda row: row[0].encode('utf-8'))
    offsets = [0]
    blob = bytearray()
    for row in rows:
        blob.extend('\0'.join(row).encode('utf-8') + b'\0')
        offsets.append(len(blob))
    payload = b'LUD2' + struct.pack('>I', len(rows)) + struct.pack('>' + 'I' * len(offsets), *offsets) + blob
    assert len(payload) < 32 * 1024 * 1024
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(gzip.compress(payload, compresslevel=9, mtime=0))
    metadata = {'format': 'LUD2', 'source': 'UniDic Kana Accent 2.1.2 via Kuromoji0.9.0',
                'source_rows': source_rows, 'source_sha256': hashlib.sha256(args.source.read_bytes()).hexdigest(),
                'source_artifacts': json.loads(args.source_manifest.read_text()),
                'entries': len(rows), 'ambiguous_surfaces_excluded': ambiguous,
                'uncompressed_bytes': len(payload), 'compressed_bytes': args.output.stat().st_size,
                'sha256': hashlib.sha256(args.output.read_bytes()).hexdigest(),
                'fields': ['exact_written_form', 'pronunciation', 'model_spelling', 'accent_types'],
                'license': 'UniDic modified BSD; Kuromoji Apache2.0',
                'policy': 'Unambiguous exact forms only; contextual token boundaries use existing IPADIC. Unknown/ambiguous/proper names and numeric compounds stay in original script.'}
    args.output.with_suffix('.json').write_text(json.dumps(metadata, ensure_ascii=False, indent=2) + '\n')
    print(json.dumps({k: metadata[k] for k in ['entries', 'ambiguous_surfaces_excluded', 'uncompressed_bytes', 'compressed_bytes', 'sha256']}, ensure_ascii=False), flush=True)


if __name__ == '__main__':
    main()
