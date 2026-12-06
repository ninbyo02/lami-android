#!/usr/bin/env python3
"""Recreate the rejected CP scheduling experiment in a separate output tree."""
import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys

HERE = Path(__file__).resolve().parent
VARIANTS = {'baseline': (0, 0), 'affinity-top4': (4, 0), 'adpf40ms': (0, 40_000_000)}

def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--repo', type=Path, default=HERE.parents[4])
    parser.add_argument('--output', type=Path, required=True, help='New directory outside the repository')
    parser.add_argument('--build', action='store_true', help='Also build explicit diagnostic ARM64 variants')
    parser.add_argument('--template', type=Path, help='Existing pinned Android build-commands.json; required with --build')
    parser.add_argument('--variant', choices=['all', *VARIANTS], default='all')
    args = parser.parse_args()
    repo, output = args.repo.resolve(), args.output.resolve()
    if output.is_relative_to(repo) or output.exists():
        parser.error('--output must be a new path outside the repository')
    if args.build and not args.template:
        parser.error('--build requires --template with the existing NDK/ET/GGML archive recipe')
    pins = json.loads((HERE / 'source_pins.json').read_text())
    for relative, expected in pins['baseline'].items():
        source = repo / relative
        if not source.is_file() or sha(source) != expected:
            raise RuntimeError(f'Baseline changed; review and update experiment pins before applying: {relative}')
    original = repo / 'scripts/voice/qwen3_tts_bf16_runner'
    staged = output / 'source/scripts/voice/qwen3_tts_bf16_runner'
    staged.parent.mkdir(parents=True)
    shutil.copytree(original, staged, ignore=shutil.ignore_patterns('__pycache__', '*.pyc'))
    shutil.copy2(original.parent / 'qwen3_tts_bf16_linear.h', staged.parent)
    patch = HERE / 'native_hooks.patch'
    subprocess.run(['git', 'apply', '--check', str(patch)], cwd=staged, check=True)
    subprocess.run(['git', 'apply', str(patch)], cwd=staged, check=True)
    shutil.copy2(HERE / 'scheduling_probe.h', staged)
    for name, expected in pins['prepared'].items():
        if sha(staged / name) != expected:
            raise RuntimeError(f'Prepared source differs from tested experiment: {name}')
    receipt = {'main_source_modified': False, 'experimental_default_enabled': False,
               'prepared_source': str(staged), 'source_sha256': pins['prepared'], 'variants': []}
    if args.build:
        template = json.loads(args.template.read_text())
        builder = repo / 'scripts/voice/qwen3_tts_streaming/android_cp/build.py'
        variants = VARIANTS if args.variant == 'all' else {args.variant: VARIANTS[args.variant]}
        for name, (affinity, target) in variants.items():
            folder = output / name
            folder.mkdir()
            recipe = dict(template)
            recipe['compile'] = [x for x in template['compile'] if not x.startswith(
                ('-DLAMI_CP_AFFINITY_TOP_N=', '-DLAMI_CP_HINT_TARGET_NS='))]
            recipe['compile'] += [f'-DLAMI_CP_AFFINITY_TOP_N={affinity}', f'-DLAMI_CP_HINT_TARGET_NS={target}LL']
            prepared_template = folder / 'template.json'
            prepared_template.write_text(json.dumps(recipe, indent=2) + '\n')
            command = [sys.executable, str(builder), '--kernel', 'bf16-dot2', '--source', str(staged / 'runner.cpp'),
                       '--template', str(prepared_template), '--output', str(folder / 'arm64-v8a')]
            subprocess.run(command, check=True)
            receipt['variants'].append(json.loads((folder / 'arm64-v8a/manifest.json').read_text()))
    (output / 'experiment-receipt.json').write_text(json.dumps(receipt, indent=2) + '\n')
    print(json.dumps({'prepared_source': str(staged), 'source_pins_match': True, 'built_variants': len(receipt['variants'])}))

if __name__ == '__main__':
    main()
