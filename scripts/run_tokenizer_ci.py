"""One-command clean native build, real JNI checks and APK packaging verification.

Requires pinned tools on PATH, JAVA_HOME=JDK21, Android SDK36 and the pinned NDK.
No device, production model, private runtime or secret is needed.
"""
import argparse
from functools import partial
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys
import time
from build_tokenizer_only import PIN
from verify_tokenizer_ci import artifact_files, digest, distributable_snapshot, elf, verify_apk

ROOT=Path(__file__).resolve().parents[1]
MAVEN_CENTRAL_RATE_LIMIT = re.compile(
    r"Could not (?:GET|HEAD) 'https://repo\.maven\.apache\.org/maven2/[^'\n]+'"
    r"\. Received status code 429\b"
)


def run_step(out, label, command, *, retry_maven_rate_limit=False):
    command = list(map(str, command))
    retry_delays = (30, 60, None) if retry_maven_rate_limit else (None,)
    for attempt, retry_delay in enumerate(retry_delays, start=1):
        step_name = label if attempt == 1 else f"{label}-attempt-{attempt}"
        log_path = out / f"{step_name}.log"
        print(f"START {step_name}", flush=True)
        try:
            with log_path.open("w") as log:
                subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True)
        except subprocess.CalledProcessError:
            if retry_delay is None or not MAVEN_CENTRAL_RATE_LIMIT.search(
                log_path.read_text(errors="replace")
            ):
                raise
            print(f"Maven Central returned HTTP 429 in {step_name}. Retrying in {retry_delay}s.", flush=True)
            time.sleep(retry_delay)
        else:
            print(f"PASS {step_name}", flush=True)
            return


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--sentencepiece-source',type=Path,required=True)
    parser.add_argument('--ndk',type=Path,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--local-ci', action='store_true', help='Reuse the bounded local Gradle daemon and cache')
    parser.add_argument('--max-workers', type=int, choices=range(1, 5), default=2)
    parser.add_argument('--heap-gib', type=int, choices=range(4, 13), default=8)
    parser.add_argument('--offline', action='store_true')
    parser.add_argument('--ci-state', type=Path)
    parser.add_argument('--build-pr', type=int)
    args=parser.parse_args();out=args.output.resolve();source=args.sentencepiece_source.resolve();ndk=args.ndk.resolve()
    if args.local_ci and args.ci_state is None:
        parser.error('--local-ci requires --ci-state')
    if out.exists() and any(out.iterdir()):parser.error('--output must be new or empty')
    out.mkdir(parents=True,exist_ok=True)
    run = partial(run_step, out)
    run('verifier-tests',[sys.executable,'-m','unittest','discover','-s','scripts/tests','-p','test_tokenizer_ci.py','-v'])
    run('clone-second-source',['git','clone','--no-local',source,out/'source-two'])
    # Match the requested source commit even if its branch name differs.
    run('checkout-second-source',['git','-C',out/'source-two','checkout','--detach',PIN])
    artifacts={}
    for label,src,android in [('host',source,False),('android-one',source,True),('android-two',out/'source-two',True)]:
        dest=out/label;artifacts[label]=dest
        command=[sys.executable,ROOT/'scripts/build_tokenizer_only.py','--sentencepiece-source',src,'--output',dest]
        if android:command+=['--ndk',ndk]
        run('build-'+label,command)
    one=artifacts['android-one'];two=artifacts['android-two']
    first=artifact_files(one)
    if distributable_snapshot(one) != distributable_snapshot(two):
        raise ValueError('Android clean distributable artifacts differ')
    report={'two_android_builds_identical':True,'android_sha256':digest(first[0]),'elf':elf(one),'packages':{}}
    (out/'reproducibility.json').write_text(json.dumps(report,indent=2)+'\n')
    strategy = 'daemon' if args.local_ci else 'in-process'
    heap = f'{args.heap_gib}g' if args.local_ci else '4096m'
    gradle = [ROOT/'gradlew', '--daemon' if args.local_ci else '--no-daemon',
              f'--max-workers={args.max_workers}',
              f'-Dorg.gradle.jvmargs=-Xmx{heap} -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8',
              f'-Pkotlin.compiler.execution.strategy={strategy}',
              '-Plami.allowMissingQairt244Jni=true', '--console=plain']
    if args.local_ci:
        gradle += ['--build-cache', '-Plami.standardNpuRuntimeEnabled=false',
                   f'-Pkotlin.daemon.jvmargs=-Xmx{args.heap_gib}g -XX:MaxMetaspaceSize=1g',
                   '-Pkotlin.daemon.useFallbackStrategy=false',
                   '-Plami.standardQairtNativeDir=' + str(args.ci_state.resolve()/'no-qairt'),
                   '-Plami.voiceAuditionSherpaAar=app/libs/sherpa-onnx-1.13.6.aar']
    if args.offline:
        gradle.append('--offline')
    if args.build_pr is not None:
        gradle.append(f'-PbuildPr={args.build_pr}')
    run_apk = partial(run, retry_maven_rate_limit=True)
    enabled=['-Plami.tokenizerOnlyArtifactDir='+str(one)]
    apk=ROOT/'app/build/outputs/apk/standard/debug/app-standard-debug.apk'
    run_apk(
        'apk-enabled',
        gradle + enabled + [
            '-I', ROOT/'scripts/tokenizer-ci.init.gradle',
            '-PtokenizerCiClasspathOutput=' + str(out/'stdlib-path.txt'),
            ':app:assembleStandardDebug', ':app:writeTokenizerCiClasspath',
        ],
    )
    shutil.copy2(apk,out/'enabled.apk')
    report['packages']['enabled']=verify_apk(out/'enabled.apk',one,True)
    run('jni-fixture',[sys.executable,ROOT/'scripts/run_tokenizer_ci_jni.py','--library',artifacts['host']/'jniLibs/host/liblami_tokenizer_only.so',
        '--kotlin-classes',ROOT/'app/build/tmp/kotlin-classes/standardDebug','--kotlin-stdlib',(out/'stdlib-path.txt').read_text().strip(),'--output',out/'fixture'])
    run_apk('apk-disabled', gradle + ['-Plami.tokenizerOnlyGpuEnabled=false', ':app:assembleStandardDebug'])
    shutil.copy2(apk,out/'disabled.apk')
    report['packages']['disabled']=verify_apk(out/'disabled.apk',one,False)
    report['packages']['enabled']=verify_apk(out/'enabled.apk',one,True,out/'disabled.apk')
    run_apk('apk-reenabled', gradle + enabled + [':app:assembleStandardDebug'])
    shutil.copy2(apk,out/'reenabled.apk')
    report['packages']['reenabled']=verify_apk(out/'reenabled.apk',one,True,out/'disabled.apk')
    run_apk('apk-release', gradle + enabled + [':app:assembleStandardRelease'])
    release=list((ROOT/'app/build/outputs/apk/standard/release').glob('*.apk'))
    if len(release)!=1:raise ValueError('expected exactly one release APK')
    shutil.copy2(release[0],out/'release.apk')
    report['packages']['release']=verify_apk(out/'release.apk',one,False)
    report['jni']=json.loads((out/'fixture/result.json').read_text())
    report['passed']=True
    (out/'result.json').write_text(json.dumps(report,indent=2)+'\n')
    print(json.dumps(report,indent=2),flush=True)

if __name__=='__main__':main()
