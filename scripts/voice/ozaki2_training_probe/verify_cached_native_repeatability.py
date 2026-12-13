#!/usr/bin/env python3
"""Check fixed-seed repeatability for the two largest Android/PC wave differences."""
import argparse
import json
from pathlib import Path
import sys
import numpy as np
from render_cached_training import sha, write_json


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--native', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    sys.path.insert(0, '/home/sato/project/lami-supertonic-voice/runtime')
    from supertonic_runtime import create_engine, generation_config
    manifest = json.loads(args.native.read_text())
    records = []
    for variant in ['initial', 'host6', 'android6']:
        selected = [r for r in manifest['rows'] if r['variant'] == variant and r['id'] in ['bright-c-battery', 'expanded-validation-01']]
        for instance in range(2):
            engine = create_engine(args.native.parent/variant/'model', threads=2)
            config = generation_config(sid=0, steps=5, seed=42, speed=1., lang='ja', silence_duration=0)
            for repeat in range(2):
                for row in selected:
                    assert sha(row['float_audio']) == row['float_sha256']
                    expected = np.load(row['float_audio'])
                    actual = np.asarray(engine.generate(row['text'], config).samples, dtype=np.float32)
                    same = np.array_equal(expected, actual)
                    records.append(dict(variant=variant, id=row['id'], instance=instance, repeat=repeat,
                                        byte_exact=same, max_absolute=float(np.max(np.abs(actual-expected)))))
            del engine
    result = dict(schema=1, scope='fixed-seed same style/text; repeated calls and fresh engine instances on host sherpa INT8 CPU',
                  native_manifest_sha256=sha(args.native), all_repeats_byte_exact=all(r['byte_exact'] for r in records), records=records)
    write_json(args.output, result)
    assert result['all_repeats_byte_exact'], result


if __name__ == '__main__':
    main()
