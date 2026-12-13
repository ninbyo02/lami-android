#!/usr/bin/env python3
"""Run the offline Kotlin appliance probe against an already built Standard Debug runtime.

No APK installation, ADB calls, network model, microphone or physical transmission.
Requires the Gradle unit-test dependencies to have been resolved on this workstation.
"""
import argparse
from pathlib import Path
import shlex
import subprocess


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--runtime-jar', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[2]
    runtime = args.runtime_jar.resolve()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=True)
    cache = Path.home() / '.gradle/caches/modules-2/files-2.1'

    def jar(group, name, version):
        return str(next((cache / group / name / version).rglob('*.jar')))

    compiler = [jar('org.jetbrains.kotlin', name, version) for name, version in [
        ('kotlin-compiler-embeddable', '2.3.0'), ('kotlin-stdlib', '2.3.0'),
        ('kotlin-script-runtime', '2.3.0'), ('kotlin-reflect', '1.6.10'),
        ('kotlin-daemon-embeddable', '2.3.0')]]
    compiler += [jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.8.0'), jar('org.jetbrains', 'annotations', '13.0')]
    candidates = sorted((Path.home() / '.gradle/.tmp').glob('gradle-worker-classpath*txt'), key=lambda p: p.stat().st_mtime, reverse=True)
    for candidate in candidates:
        values = shlex.split(candidate.read_text())
        if '-cp' not in values:
            continue
        classpath = values[values.index('-cp') + 1]
        if str(runtime) in classpath and '/robolectric/' in classpath:
            break
    else:
        raise SystemExit('No matching resolved app unit-test classpath; run the app unit-test task first.')
    classes = output / 'host-classes'
    result = subprocess.run(['java', '-Xmx4g', '-cp', ':'.join(compiler), 'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
        '-no-stdlib', '-no-reflect', '-classpath', classpath, '-Xfriend-paths=' + str(runtime),
        '-d', str(classes), str(Path(__file__).with_name('LayaApplianceAbHostTest.kt')),
        str(project / 'app/src/androidTest/java/io/github/ninbyo02/lami/ui/screens/home/LayaApplianceAbEvaluation.kt')], cwd=project)
    if result.returncode:
        raise SystemExit(result.returncode)
    result = subprocess.run(['java', '-Xmx4g', '-Dlami.ab.directory=' + str(output),
        '-cp', str(classes) + ':' + classpath, 'org.junit.runner.JUnitCore',
        'io.github.ninbyo02.lami.ui.screens.home.LayaApplianceAbHostTest'], cwd=project / 'app')
    raise SystemExit(result.returncode)


if __name__ == '__main__':
    main()
