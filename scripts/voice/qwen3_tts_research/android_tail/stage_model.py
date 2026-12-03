#!/usr/bin/env python3
"""Copy a verified experimental model only; no APK installation or voice preference changes."""
import argparse, hashlib, json, re, shlex, subprocess, uuid
from pathlib import Path

def main():
    if not __debug__:
        raise SystemExit("Do not run verification tools with python -O")
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--serial', required=True)
    p.add_argument('--export', type=Path, required=True)
    p.add_argument('--selector', required=True)
    p.add_argument('--receipt', type=Path, required=True)
    a = p.parse_args()
    assert not a.receipt.exists(), 'Receipt already exists'
    assert re.fullmatch('[a-z0-9][a-z0-9_-]{0,63}', a.selector)
    manifest_file = a.export / 'manifest.json'
    manifest = json.loads(manifest_file.read_text())
    assert manifest['schema'] == 1 and manifest['kind'] in ('experimental hybrid conditional TailGRU', 'conditional_gru')
    assert manifest['width'] == 256 and manifest['keep_original_codebooks'] in (2, 4)
    expected = ['init.pte'] + ['step-%d.pte' % n for n in range(16-manifest['keep_original_codebooks'])]
    assert [row['file'] for row in manifest['artifacts']] == expected
    files = ['manifest.json'] + expected
    def sha(path):
        return hashlib.sha256(path.read_bytes()).hexdigest()
    for row in manifest['artifacts']:
        path = a.export / row['file']
        assert path.stat().st_size == row['bytes'] and sha(path) == row['sha256']
    adb = ['adb', '-s', a.serial]
    app = 'io.github.ninbyo02.lami'
    def shell(*args, check=True):
        return subprocess.run(adb + ['shell', shlex.join(args)], check=check, capture_output=True, text=True)
    assert subprocess.check_output(adb + ['get-state'], text=True).strip() == 'device'
    target = 'files/local_models/tts_audition/qwen3/lami-cute-realtime/experimental-tail/' + a.selector
    existing = shell('run-as', app, 'test', '-d', target, check=False).returncode == 0
    if existing:
        for filename in files:
            assert shell('run-as', app, 'sha256sum', target + '/' + filename).stdout.split()[0] == sha(a.export / filename), 'Existing model differs; use a new selector'
    else:
        tmp = '/data/local/tmp/lami-tail-stage-' + uuid.uuid4().hex
        app_tmp = target + '-pending-' + uuid.uuid4().hex
        shell('mkdir', '-p', tmp)
        try:
            subprocess.run(adb + ['push', *[str(a.export / f) for f in files], tmp + '/'], check=True, stdout=subprocess.DEVNULL)
            shell('run-as', app, 'mkdir', '-p', app_tmp)
            for filename in files:
                shell('run-as', app, 'cp', tmp + '/' + filename, app_tmp + '/' + filename)
                assert shell('run-as', app, 'sha256sum', app_tmp + '/' + filename).stdout.split()[0] == sha(a.export / filename)
            exists = shell('run-as', app, 'test', '-e', target, check=False)
            assert exists.returncode == 1 and not exists.stderr.strip(), 'Destination appeared while staging'
            shell('run-as', app, 'mv', app_tmp, target)
            for filename in files:
                assert shell('run-as', app, 'sha256sum', target + '/' + filename).stdout.split()[0] == sha(a.export / filename)
        finally:
            shell('run-as', app, 'rm', '-rf', app_tmp, check=False)
            shell('rm', '-rf', tmp, check=False)
    receipt = dict(serial=a.serial, selector=a.selector, path=target, manifest_sha256=sha(manifest_file),
                   files={f:sha(a.export / f) for f in files}, normal_voice_preferences_changed=False)
    with a.receipt.open('x') as out:
        out.write(json.dumps(receipt, indent=2) + '\n')
    print(json.dumps(dict(passed=True, selector=a.selector, manifest_sha256=sha(manifest_file))))

if __name__ == '__main__':
    main()
