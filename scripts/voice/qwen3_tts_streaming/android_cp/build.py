#!/usr/bin/env python3
"""Build an isolated JNI runtime with explicit precision from pinned ARM64 ET/GGML archives."""
import argparse, hashlib, json, subprocess
from pathlib import Path

root = Path(__file__).resolve().parent
p = argparse.ArgumentParser(description=__doc__)
p.add_argument('--output', type=Path, required=True)
p.add_argument('--kernel', choices=('exact', 'bf16-dot2', 'q8_0', 'q6_k', 'q5_k', 'q4_k'), default='q4_k',
               help='Projection kernel; only q8_0/q6_k/q5_k/q4_k use read-only sidecaches (default: q4_k)')
p.add_argument('--template', type=Path, default=Path('/mnt/cache/lami-cp-dot-20261116/android-q4_cached-delegate1/arm64-v8a/build-commands.json'))
p.add_argument('--source', type=Path, default=root.parents[1] / 'qwen3_tts_bf16_runner/runner.cpp')
a = p.parse_args()
a.output.mkdir(parents=True, exist_ok=True)
source = a.source.resolve()
recipe = json.loads(a.template.read_text())
commands = {'cwd': recipe['cwd']}
quantized = a.kernel in ('q8_0', 'q6_k', 'q5_k', 'q4_k')
# The requested kernel overrides template defaults, including exact/no-cache builds.
replaced_macros = ('-DLAMI_QWEN_REALTIME_JNI=', '-DLAMI_QWEN_BF16_LINEAR_KERNEL=',
                   '-DLAMI_QWEN_QUANT_CACHE=')
compile_args = [value for value in recipe['compile']
                if not value.startswith(replaced_macros)]
compile_args[1:1] = ['-DLAMI_QWEN_REALTIME_JNI=1',
                     f'-DLAMI_QWEN_BF16_LINEAR_KERNEL="{a.kernel}"']
if quantized:
    compile_args.insert(1, '-DLAMI_QWEN_QUANT_CACHE=1')
delegate_flags = [value.split('=', 1)[1] for value in compile_args
                  if value.startswith('-DLAMI_QWEN_BF16_DELEGATE_THREADS=')]
if len(delegate_flags) > 1:
    raise ValueError('Template contains multiple delegate thread definitions')
delegate_threads = int(delegate_flags[0]) if delegate_flags else 4
if not 1 <= delegate_threads <= 8:
    raise ValueError('Template delegate thread count must be in 1..8')
for flag, value in [('-c', source), ('-o', a.output / 'runner.cpp.o'),
                    ('-MT', a.output / 'runner.cpp.o'), ('-MF', a.output / 'runner.cpp.o.d')]:
    compile_args[compile_args.index(flag) + 1] = str(value)
link_args = recipe['link'][:]
old_object = next(value for value in link_args if value.endswith('/runner.cpp.o'))
link_args[link_args.index(old_object)] = str(a.output / 'runner.cpp.o')
library = a.output / 'liblami_qwen_realtime_cp.so'
link_args[link_args.index('-o') + 1] = str(library)
link_args = ['-Wl,-soname,liblami_qwen_realtime_cp.so' if value.startswith('-Wl,-soname,') else value for value in link_args]
link_args.append('-Wl,--version-script=' + str(root / 'realtime_cp.exports'))
commands.update(compile=compile_args, link=link_args)
(a.output / 'build-commands.json').write_text(json.dumps(commands, indent=2) + '\n')
with (a.output / 'build.log').open('w') as log:
    subprocess.run(compile_args, cwd=recipe['cwd'], stdout=log, stderr=subprocess.STDOUT, check=True)
    subprocess.run(link_args, cwd=recipe['cwd'], stdout=log, stderr=subprocess.STDOUT, check=True)
tool_dir = Path(compile_args[0]).parent
subprocess.run([str(tool_dir / 'llvm-strip'), '--strip-unneeded', str(library)], check=True)
symbols = subprocess.check_output([str(tool_dir / 'llvm-nm'), '-D', '--defined-only', str(library)], text=True)
names = [line.split()[-1] for line in symbols.splitlines()]
expected = ['Java_io_github_ninbyo02_lami_tts_LamiQwenRealtimePredictorStage_' + name for name in ['openNative', 'resetNative', 'stepNative', 'closeNative']]
if sorted(names) != sorted(expected):
    raise RuntimeError('Unexpected exported runtime symbols: ' + repr(names))
elf = subprocess.check_output([str(tool_dir / 'llvm-readelf'), '-h', '-d', '-l', str(library)], text=True)
if 'AArch64' not in elf or 'libggml' in elf:
    raise RuntimeError('Unexpected architecture or shared GGML dependency')
(a.output / 'elf.txt').write_text(elf)
sha = lambda path: hashlib.sha256(Path(path).read_bytes()).hexdigest()
manifest = dict(library=str(library), bytes=library.stat().st_size, sha256=sha(library), architecture='Android ARM64',
    default_exact_library_unchanged=True, kernel=a.kernel, delegate_threads=delegate_threads, projection_threads_from_jni=True,
    cache_directory='model.path + .quant-cache' if quantized else None,
    cache_mode='read-only' if quantized else 'disabled', exports=names,
    source_sha256={str(path):sha(path) for path in [source, root / 'realtime_cp.exports', Path(__file__), a.template] + sorted(source.parent.glob('*.h'))},
    caveat='Host compile/ELF validation only; on-device output, cache-hit and speed checks are required.')
(a.output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
print(json.dumps({key:manifest[key] for key in ['library','bytes','sha256','exports']}))
