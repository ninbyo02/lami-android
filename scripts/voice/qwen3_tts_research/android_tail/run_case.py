#!/usr/bin/env python3
"""Explicit foreground quality/NPU measurement; never changes saved voice settings."""
import argparse, hashlib, io, json, os, re, shlex, subprocess, tarfile, time
from pathlib import Path

def main():
    if not __debug__:
        raise SystemExit("Do not run verification tools with python -O")
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--output', type=Path, required=True)
    p.add_argument('--guard', type=Path, required=True,
                   help='Repository scripts/voice/check_lami_test_device.sh')
    p.add_argument('--mode', choices=['quality', 'npu'], required=True)
    choice = p.add_mutually_exclusive_group(required=True)
    choice.add_argument('--student-export', type=Path)
    choice.add_argument('--baseline', action='store_true')
    p.add_argument('--selector', default='gru256-corpus')
    p.add_argument('--threads', type=int, choices=[1, 2, 4], default=4)
    p.add_argument('--rounds', type=int, choices=[1, 2], default=2)
    p.add_argument('--require-continuous', action='store_true')
    p.add_argument('--require-playback-overlap', action='store_true')
    p.add_argument('--text', help='Explicit quality text; NPU mode uses established benchmark prompt')
    a = p.parse_args()
    assert os.environ.get('LAMI_ALLOW_FOREGROUND_DEVICE_TEST') == '1', 'Foreground test guard required'
    assert a.guard.is_file() and re.fullmatch('[a-z0-9][a-z0-9_-]{0,63}', a.selector)
    assert a.mode == 'quality' or a.text is None
    assert a.mode == 'npu' or not (a.require_continuous or a.require_playback_overlap)
    adb = ['adb', '-s', a.serial]
    app = 'io.github.ninbyo02.lami'
    def shell(*args, check=True):
        return subprocess.run(adb + ['shell', shlex.join(args)], check=check,
                              capture_output=True, text=True)
    assert subprocess.check_output(adb + ['get-state'], text=True).strip() == 'device'
    subprocess.run(['bash', str(a.guard), *adb], check=True)
    a.output.mkdir(parents=True, exist_ok=False)
    root = 'files/diagnostics/' + ('qwen-quality' if a.mode == 'quality' else 'qwen-realtime')
    def directories():
        exists = shell('run-as', app, 'test', '-d', root, check=False)
        if exists.returncode == 1 and not exists.stderr.strip():
            return set()
        exists.check_returncode()
        result = shell('run-as', app, 'ls', '-1', root)
        return set(result.stdout.splitlines())
    before = directories()
    args = {'voiceQuality': 'true', 'voiceQualityVoice': 'realtime',
            'voiceQualityRounds': str(a.rounds), 'voiceQualityForeground': 'true',
            'voiceQualitySegmentation': 'reference', 'voiceQualitySchedule': 'overlap'} if a.mode == 'quality' else {
            'qwenNpuConcurrent': 'true', 'qwenNpuRounds': str(a.rounds),
            'qwenNpuForeground': 'true', 'qwenNpuAudible': 'false'}
    if a.mode == 'npu':
        args.update(qwenNpuRequireContinuous=str(a.require_continuous).lower(),
                    qwenNpuRequirePlaybackOverlap=str(a.require_playback_overlap).lower())
    if a.text:
        args['voiceQualityText'] = a.text
    cls = 'LamiQwenVoiceQualityInstrumentedTest' if a.mode == 'quality' else 'LamiQwenNpuConcurrentInstrumentedTest'
    if a.student_export:
        manifest = a.student_export / 'manifest.json'
        digest = hashlib.sha256(manifest.read_bytes()).hexdigest()
        device_manifest = 'files/local_models/tts_audition/qwen3/lami-cute-realtime/experimental-tail/' + a.selector + '/manifest.json'
        assert shell('run-as', app, 'sha256sum', device_manifest).stdout.split()[0] == digest
        args.update(qwenStudent='true', qwenStudentMode=a.mode, qwenStudentModel=a.selector,
                    qwenStudentManifestSha256=digest, qwenStudentThreads=str(a.threads))
        cls = 'LamiQwenStudentInstrumentedTest'
    command = ['am', 'instrument', '-w', '-r', '-e', 'class', 'io.github.ninbyo02.lami.tts.' + cls]
    for key, value in args.items():
        command.extend(['-e', key, value])
    command.append(app + '.test/androidx.test.runner.AndroidJUnitRunner')
    started = time.monotonic()
    before_battery = shell('dumpsys', 'battery').stdout
    with (a.output / 'instrumentation.log').open('x') as log:
        ret = subprocess.run(adb + ['shell', shlex.join(command)], stdout=log, stderr=subprocess.STDOUT).returncode
    log = (a.output / 'instrumentation.log').read_text()
    passed = ret == 0 and 'OK (1 test)' in log and 'FAILURES!!!' not in log and 'INSTRUMENTATION_STATUS_CODE: -3' not in log
    new = directories() - before
    receipt = dict(passed=False, instrumentation_passed=passed, acceptance_scope=('strict requested assertions' if a.require_continuous or a.require_playback_overlap else 'measurement only; no realtime continuity or overlap claim'), serial=a.serial, command=command, exit_code=ret,
                   elapsed_seconds=time.monotonic()-started, diagnostic_directories=sorted(new),
                   battery_before=before_battery, battery_after=shell('dumpsys', 'battery', check=False).stdout)
    (a.output / 'receipt.json').write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + '\n')
    if len(new) == 1:
        folder = next(iter(new))
        assert re.fullmatch('(run-[0-9]+-[0-9]+|npu-run-[0-9]+)', folder), folder
        data = subprocess.check_output(adb + ['exec-out', 'run-as', app, 'tar', 'cf', '-', '-C', root + '/' + folder, '.'])
        with tarfile.open(fileobj=io.BytesIO(data)) as archive:
            archive.extractall(a.output / 'diagnostics', filter='data')
        report = json.loads((a.output / 'diagnostics/report.json').read_text())
        passed = passed and report.get('passed') is True
    else:
        passed = False
    receipt['passed'] = passed
    (a.output / 'receipt.json').write_text(json.dumps(receipt, indent=2, ensure_ascii=False) + '\n')
    print(json.dumps(dict(passed=passed, output=str(a.output)), ensure_ascii=False))
    return 0 if passed else 1

if __name__ == '__main__':
    raise SystemExit(main())
