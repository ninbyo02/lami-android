#!/usr/bin/env python3
"""Run LAMI CI on a local checkout and report verified PR merge commits."""
import argparse
from collections import deque
from dataclasses import asdict, dataclass
import fnmatch
import fcntl
import json
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
import time

GIB = 1024 ** 3
CONTEXTS = {"future": "Local CI / integration", "main": "Local CI / promotion"}
TOKENIZER_PATHS = (
    ".github/workflows/tokenizer-ci.yml", "native/tokenizer_only/**",
    "scripts/*tokenizer*", "scripts/tests/test_tokenizer_ci.py",
    "app/build.gradle.kts", "app/src/**/Standalone*",
    "app/src/**/LitertLmSentencePieceSection*", "gradle/**",
    "build.gradle.kts", "settings.gradle.kts",
)
# These files are not inputs to the Android Gradle project or native builds.
# All host checks still run when the CI implementation itself changes.
DEBUG_REUSE_FILES = frozenset((
    "AGENTS.md", "docs/update_sh_local_workflow.md",
    "scripts/local_ci.py", "scripts/tests/test_local_ci.py",
    "update.sh", "scripts/device_update.py", "scripts/tests/test_device_update.py",
    "scripts/emulator.sh",
    "scripts/install_npu_experiment_and_check_dispatch.sh",
    "scripts/lami_build_remote_control_full.sh",
    "scripts/provision_tts_comparison_models.py",
    "scripts/run_conversation_api_ab.sh",
    "scripts/run_npu_conversation_policy_device_validation.sh",
    "scripts/run_qairt244_lower_level_single_token_smoke.sh",
    "scripts/run_qairt244_npu_diagnostic_chat_ui_multirun.sh",
    "scripts/run_qairt244_npu_diagnostic_chat_ui_smoke.sh",
    "scripts/run_qairt244_npu_memory_cleanup_profile.sh",
    "scripts/run_qairt244_short_multitoken_smoke.sh",
    "scripts/run_standard_npu_release_automated_conversation_suite.sh",
    "scripts/run_standard_npu_release_conversation_validation.sh",
    "scripts/run_standard_npu_release_preflight.sh",
    "scripts/tests/test_npu_conversation_policy_device_validation.sh",
    "scripts/voice/run_qwen_android_decoder_comparison.sh",
))
DEBUG_PROOF_STEPS = frozenset((
    "debug-checks", "rust-jni", "debug-package", "debug-manifest", "room-schema-history",
))
SIWC_PATHS = (
    "tools/codex_bridge/siwc_*.py", "tools/codex_bridge/test_siwc*.py",
    "tools/codex_bridge/server.py", "tools/codex_bridge/sources.py",
    "tools/codex_bridge/chat_responses.py", "tools/codex_bridge/requirements-siwc.txt",
    ".github/workflows/codex-siwc.yml",
)


def output(args, cwd):
    return subprocess.check_output(
        [str(arg) for arg in args], cwd=cwd, text=True, timeout=90
    ).strip()


def git(root, *args):
    return output(["git", *args], root)


def gh_json(root, endpoint):
    return json.loads(output(["gh", "api", endpoint], root))


def repository(root):
    url = git(root, "remote", "get-url", "origin")
    match = re.fullmatch(r"(?:git@github\.com:|https://github\.com/|ssh://git@github\.com/)"
                         r"([\w.-]+/[\w.-]+?)(?:\.git)?", url)
    if not match:
        raise ValueError("origin must be a GitHub repository")
    return match[1]


@dataclass(frozen=True)
class PullRequest:
    number: int
    base: str
    base_sha: str
    head: str
    head_sha: str
    merge_sha: str

    @property
    def context(self):
        return CONTEXTS[self.base]

    @property
    def mode(self):
        return "promote" if self.base == "main" else "integration"


def validate_pr(data, repo):
    if data["state"] != "open" or data["base"]["repo"]["full_name"] != repo:
        raise ValueError("Expected an open pull request in the origin repository")
    base, head = data["base"], data["head"]
    if base["ref"] not in CONTEXTS:
        raise ValueError("Local CI accepts PRs targeting future or main")
    if not head["repo"] or head["repo"]["full_name"] != repo:
        raise ValueError("Review fork changes and import them into a trusted local branch first")
    if base["ref"] == "main" and head["ref"] != "future":
        raise ValueError("Only the repository's future branch may be promoted to main")
    if data["mergeable"] is not True or not data["merge_commit_sha"]:
        raise ValueError("Pull request must have a conflict-free test merge commit")
    return PullRequest(data["number"], base["ref"], base["sha"], head["ref"],
                       head["sha"], data["merge_commit_sha"])


def read_pr(root, repo, number):
    # The REST PR object and synthetic merge ref can lag behind a just-pushed
    # branch. Check the actual remote refs before and after verification.
    for _ in range(10):
        data = gh_json(root, f"repos/{repo}/pulls/{number}")
        if data["mergeable"] is not None:
            pr = validate_pr(data, repo)
            expected = {f"refs/heads/{pr.base}": pr.base_sha,
                        f"refs/heads/{pr.head}": pr.head_sha,
                        f"refs/pull/{pr.number}/merge": pr.merge_sha}
            remote = {ref: sha for sha, ref in
                      (line.split() for line in git(root, "ls-remote", "origin", *expected).splitlines())}
            if all(remote.get(ref) == sha for ref, sha in expected.items()):
                return pr
        time.sleep(2)
    raise ValueError("GitHub has not prepared the current PR merge commit; retry")


def fetch_merge(root, pr):
    ref = f"refs/lami-local-ci/pull/{pr.number}"
    git(root, "fetch", "--no-tags", "--no-write-fetch-head", "origin",
        f"+refs/pull/{pr.number}/merge:{ref}")
    sha = git(root, "rev-parse", ref)
    parents = git(root, "show", "-s", "--format=%P", sha).split()
    if sha != pr.merge_sha or parents != [pr.base_sha, pr.head_sha]:
        raise ValueError("PR changed while fetching its test merge commit; retry")
    if subprocess.run(["git", "merge-base", "--is-ancestor", pr.base_sha, pr.head_sha],
                      cwd=root, check=False).returncode != 0:
        raise ValueError(f"Update the PR branch from {pr.base} before running local CI")
    if git(root, "rev-parse", f"{pr.merge_sha}^{{tree}}") != git(
            root, "rev-parse", f"{pr.head_sha}^{{tree}}"):
        raise ValueError("PR test merge tree differs from the head tree")


def post_status(root, repo, pr, state, description):
    # GitHub requires the status on the PR head. Publish there as well as on
    # the test merge commit only after fetch_merge proved identical trees and
    # up-to-date ancestry. On success, set the head status last.
    shas = (pr.merge_sha, pr.head_sha) if state == "success" else (pr.head_sha, pr.merge_sha)
    for sha in dict.fromkeys(shas):
        subprocess.run(
            ["gh", "api", "--method", "POST", f"repos/{repo}/statuses/{sha}",
             "--silent", "-f", f"state={state}", "-f", f"context={pr.context}",
             "-f", f"description={description[:140]}"],
            cwd=root, check=True, timeout=90,
        )


def require_clean(root):
    if git(root, "status", "--porcelain", "--untracked-files=all"):
        raise ValueError(f"CI checkout has local changes: {root}")


def checkout_ci(root, common, sha):
    # This is the sole persistent CI worktree. Never switch the user's worktree.
    workspace = common.parent.with_name(common.parent.name + "-local-ci")
    if not workspace.exists():
        git(root, "worktree", "add", "--detach", workspace, sha)
    else:
        if (Path(git(workspace, "rev-parse", "--path-format=absolute", "--git-common-dir"))
                != common
                or subprocess.run(["git", "symbolic-ref", "-q", "HEAD"], cwd=workspace,
                                  stdout=subprocess.DEVNULL).returncode == 0):
            raise ValueError(f"Existing path is not the detached CI worktree: {workspace}")
        require_clean(workspace)
        git(workspace, "switch", "--detach", sha)
    require_clean(workspace)
    return workspace


def matches(paths, patterns):
    return any(fnmatch.fnmatchcase(path, pattern) for path in paths for pattern in patterns)


def find_debug_receipt(root, state, sha, sdk):
    """Reuse a recent actual Debug pass only for identical Android inputs."""
    reports = sorted(state.glob("*-*/result.json"),
                     key=lambda path: path.stat().st_mtime, reverse=True)
    for path in reports:
        age = time.time() - path.stat().st_mtime
        if not 0 <= age <= 24 * 60 * 60:
            continue
        try:
            result = json.loads(path.read_text())
        except (OSError, json.JSONDecodeError):
            continue
        checked = result.get("sha", "")
        if not result.get("passed") or not result.get("pr") or not re.fullmatch(r"[0-9a-f]{40}", checked):
            continue
        if result.get("sdk", str(sdk)) != str(sdk):
            continue
        passed_steps = {step["name"] for step in result.get("steps", []) if step["exit"] == 0}
        if not DEBUG_PROOF_STEPS.issubset(passed_steps):
            continue
        if not all((path.parent / f"{name}.log").is_file() for name in DEBUG_PROOF_STEPS):
            continue
        try:
            changed = set(git(root, "diff", "--no-renames", "--name-only", checked, sha).splitlines())
        except subprocess.CalledProcessError:
            # A former synthetic merge commit may have been garbage collected.
            continue
        if changed.issubset(DEBUG_REUSE_FILES):
            return {"sha": checked, "report": str(path), "changed_ci_files": sorted(changed)}
    return None


def sdk_path(root):
    candidates = [Path(os.environ[key]) for key in ("ANDROID_HOME", "ANDROID_SDK_ROOT")
                  if os.environ.get(key)]
    for checkout in (root, Path(git(root, "rev-parse", "--path-format=absolute",
                                    "--git-common-dir")).parent):
        properties = checkout / "local.properties"
        if properties.is_file():
            for line in properties.read_text().splitlines():
                if line.startswith("sdk.dir="):
                    candidates.append(Path(line.removeprefix("sdk.dir=")))
    candidates.append(Path.home() / "Android/Sdk")
    required = ("platforms/android-36/android.jar", "build-tools/36.0.0/zipalign",
                "ndk/28.2.13676358/source.properties")
    for sdk in candidates:
        if all((sdk / path).is_file() for path in required):
            return sdk
    raise ValueError("Set ANDROID_HOME to a complete Android SDK 36, Build Tools 36.0.0 and NDK 28.2.13676358")


class Runner:
    def __init__(self, root, state, run_dir, args, sdk, mode, pr=None):
        self.root = root
        self.state = state
        self.log_dir = run_dir
        self.args = args
        self.sdk = sdk
        self.mode = mode
        self.pr = pr
        self.reused_debug = None
        self.steps = []
        self.started = time.monotonic()
        self.deadline = self.started + 60 * args.timeout_minutes
        self.env = dict(os.environ, ANDROID_HOME=str(sdk), ANDROID_SDK_ROOT=str(sdk),
                        CARGO_BUILD_JOBS=str(args.workers))
        analyzer = sdk / "cmdline-tools/latest/bin/apkanalyzer"
        if analyzer.is_file():
            self.env["APK_ANALYZER"] = str(analyzer)
            self.env["PATH"] = str(analyzer.parent) + os.pathsep + self.env["PATH"]
        # Explicitly use the checked-in stock runtime. The application otherwise
        # discovers custom voice AARs from the developer's primary checkout.
        self.gradle = [
            "./gradlew", "--daemon", "--build-cache", "--console=plain",
            f"--max-workers={args.workers}",
            f"-Dorg.gradle.jvmargs=-Xmx{args.heap_gib}g -XX:MaxMetaspaceSize=1g -Dfile.encoding=UTF-8",
            "-Pkotlin.compiler.execution.strategy=daemon",
            f"-Pkotlin.daemon.jvmargs=-Xmx{args.heap_gib}g -XX:MaxMetaspaceSize=1g",
            "-Pkotlin.daemon.useFallbackStrategy=false",
            "-Plami.allowMissingQairt244Jni=true", "-Plami.standardNpuRuntimeEnabled=false",
            f"-Plami.standardQairtNativeDir={state / 'no-qairt'}",
            "-Plami.voiceAuditionSherpaAar=app/libs/sherpa-onnx-1.13.6.aar",
            "--stacktrace",
        ]
        if pr:
            self.gradle.append(f"-PbuildPr={pr.number}")
        if args.offline:
            self.gradle.append("--offline")

    def check_budget(self):
        if time.monotonic() >= self.deadline:
            raise TimeoutError("Local CI time budget exhausted")
        for path in (self.root, self.state, Path(tempfile.gettempdir()),
                     Path(os.environ.get("GRADLE_USER_HOME", Path.home() / ".gradle"))):
            if path.exists() and shutil.disk_usage(path).free < self.args.min_free_gib * GIB:
                raise OSError(f"Local CI disk reserve exhausted at {path}")

    def step(self, name, *command, cwd=None):
        self.check_budget()
        started = time.monotonic()
        log = self.log_dir / f"{name}.log"
        print(f"START {name} ({log})", flush=True)
        returncode = -1
        try:
            with log.open("w") as stream:
                proc = subprocess.Popen([str(arg) for arg in command],
                                        cwd=cwd or self.root, env=self.env,
                                        stdout=stream, stderr=subprocess.STDOUT,
                                        start_new_session=True)
                try:
                    while True:
                        self.check_budget()
                        try:
                            returncode = proc.wait(timeout=1)
                            break
                        except subprocess.TimeoutExpired:
                            continue
                    if returncode:
                        raise subprocess.CalledProcessError(returncode, command)
                except BaseException:
                    if proc.poll() is None:
                        os.killpg(proc.pid, signal.SIGTERM)
                        try:
                            proc.wait(timeout=10)
                        except subprocess.TimeoutExpired:
                            os.killpg(proc.pid, signal.SIGKILL)
                            proc.wait()
                    raise
        except BaseException:
            if log.is_file():
                with log.open(errors="replace") as stream:
                    print("".join(deque(stream, maxlen=25)), file=sys.stderr)
            raise
        finally:
            elapsed = round(time.monotonic() - started, 2)
            self.steps.append({"name": name, "seconds": elapsed, "exit": returncode})
            print(f"{'PASS' if returncode == 0 else 'FAIL'} {name} ({elapsed:.1f}s)",
                  flush=True)

    def host_checks(self):
        self.step("code-mode-compiler", "node", "--test", "scripts/tests/test_code_mode_compiler.cjs")
        self.step("native-binaries", "bash", "scripts/tests/test_no_tracked_native_binaries.sh")
        for script in ("test_npu_conversation_policy_artifact_verification",
                       "test_npu_conversation_policy_device_validation",
                       "test_npu_conversation_policy_device_summary",
                       "test_standard_release_automated_conversation_suite",
                       "test_conversation_api_ab_harness",
                       "test_limited_adb_install_support"):
            self.step(script, "bash", f"scripts/tests/{script}.sh")
        self.step("voice-matrix", sys.executable, "scripts/check_voice_matrix_kernel.py")
        self.step("voice-export-syntax", sys.executable, "-m", "py_compile",
                  "scripts/voice/export_main_cache.py")
        self.step("voice-profile-syntax", "bash", "-n", "scripts/voice/build_profile_runtime.sh")
        self.step("evaluation", sys.executable, "-m", "unittest", "-v",
                  "test_live_measurement", "test_geniex_latency", "test_pcm_preparation_latency",
                  cwd=self.root / "tools/evaluation")
        self.step("voice-helpers", sys.executable, "-m", "unittest", "discover",
                  "-s", "scripts/voice", "-p", "test_*.py", "-v")
        self.step("host-tests", sys.executable, "-m", "unittest", "-v",
                  "scripts.tests.test_cp_capture_guards", "scripts.tests.test_standard_gpu_opencl",
                  "scripts.tests.test_build_tts_integrated", "scripts.tests.test_gpu_token_stage_identity",
                  "scripts.tests.test_verify_litertlm_variant",
                  "scripts.tests.test_verify_dependency_audit",
                  "scripts.tests.test_refactor_inventory", "scripts.tests.test_refactor_guard",
                  "scripts.tests.test_refactor_loop_controller", "scripts.tests.test_manifest_processes",
                  "scripts.tests.test_local_ci", "scripts.tests.test_android_release",
                  "scripts.tests.test_device_update")
        manifest = "diagnostics/resident-cp-rust/Cargo.toml"
        self.step("rust-test", "cargo", "test", "--offline", "--locked",
                  "--manifest-path", manifest, "--features", "ffi-host-test")
        self.step("rust-clippy", "cargo", "clippy", "--offline", "--locked",
                  "--manifest-path", manifest, "--features", "ffi-host-test",
                  "--all-targets", "--", "-D", "warnings")

    def siwc(self):
        venv = self.state / "siwc-venv"
        requirements = self.root / "tools/codex_bridge/requirements-siwc.txt"
        stamp = venv / "requirements.txt"
        if not (venv / "bin/python").is_file():
            self.step("siwc-venv", sys.executable, "-m", "venv", venv)
        python = venv / "bin/python"
        if not stamp.is_file() or stamp.read_bytes() != requirements.read_bytes():
            if self.args.offline:
                raise ValueError("SIWC test dependencies are missing; run once online")
            self.step("siwc-dependencies", python, "-m", "pip", "install", "-r", requirements)
            shutil.copyfile(requirements, stamp)
        self.step("siwc-offline-tests", python, "-m", "unittest", "-v",
                  "test_siwc", "test_siwc_development", "test_siwc_tool_boundary",
                  cwd=self.root / "tools/codex_bridge")

    def tokenizer(self):
        pin = output([sys.executable, "-c", "from build_tokenizer_only import PIN; print(PIN)"],
                     self.root / "scripts")
        if not re.fullmatch(r"[0-9a-f]{40}", pin):
            raise ValueError("Invalid pinned SentencePiece commit")
        source = self.state / "sentencepiece"
        if not source.is_dir():
            self.step("sentencepiece-clone", "git", "init", source)
        if not (source / ".git").is_dir():
            raise ValueError("Invalid local SentencePiece cache")
        if subprocess.run(["git", "cat-file", "-e", pin + "^{commit}"], cwd=source,
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode:
            if self.args.offline:
                raise ValueError("The pinned SentencePiece source is not cached")
            self.step("sentencepiece-fetch", "git", "fetch", "--depth=1",
                      "https://github.com/google/sentencepiece.git", pin, cwd=source)
        require_clean(source)
        self.step("sentencepiece-checkout", "git", "checkout", "--detach", pin, cwd=source)
        with tempfile.TemporaryDirectory(prefix="tokenizer-", dir=self.state) as temporary:
            args = [sys.executable, "scripts/run_tokenizer_ci.py",
                    "--sentencepiece-source", source, "--ndk", self.sdk / "ndk/28.2.13676358",
                    "--output", temporary, "--local-ci", "--max-workers", self.args.workers,
                    "--ci-state", self.state, "--heap-gib", self.args.heap_gib]
            if self.args.offline:
                args.append("--offline")
            if self.pr:
                args.extend(["--build-pr", self.pr.number])
            try:
                self.step("tokenizer-native", *args)
            finally:
                evidence = self.log_dir / "tokenizer-evidence"
                evidence.mkdir(exist_ok=True)
                for path in Path(temporary).rglob("*"):
                    if path.is_file() and path.suffix in {".json", ".log"} and (
                        path.parent == Path(temporary) or path.name in {"manifest.json", "result.json"}
                    ):
                        target = evidence / path.relative_to(temporary)
                        target.parent.mkdir(parents=True, exist_ok=True)
                        shutil.copyfile(path, target)

    def artifacts(self, release=False):
        if not release:
            self.step("debug-manifest", sys.executable, "scripts/verify_manifest_processes.py",
                      "app/build/outputs/apk/standard/debug/app-standard-debug.apk", "--code-mode", "debug")
            return
        self.step("release-artifacts", "bash", "scripts/verify_local_release_artifacts.sh")

    def run(self, base, paths):
        self.step("diff-check", "git", "diff", "--check", base, "HEAD")
        if self.mode == "quick":
            self.step("working-diff-check", "git", "diff", "--check", "HEAD")
            if self.args.tests:
                tests = [item for name in self.args.tests for item in ("--tests", name)]
                self.step("quick", *self.gradle, ":app:testStandardDebugUnitTest", *tests)
            else:
                self.step("quick", *self.gradle, ":app:compileStandardDebugKotlin")
            return

        # The back-sync PR after a promotion changes Git history only.
        # Both branches already contain the same verified source tree.
        if self.pr and self.pr.base == "future" and self.pr.head == "main" and not paths:
            self.step("sync-tree", "git", "diff", "--exit-code", self.pr.head_sha, "HEAD")
            require_clean(self.root)
            return

        self.host_checks()
        self.step("dependency-audit", *self.gradle,
                  f"-Plami.dependencyAuditReport={self.log_dir / 'dependency-graph.json'}",
                  ":verifyDependencyAudit")
        self.step("litertlm-variant-dependencies", *self.gradle, ":app:verifyLiteRtLmVariantDependencies")
        self.step("infrared-tests", *self.gradle, ":infrared:testDebugUnitTest")
        if matches(paths, SIWC_PATHS):
            self.siwc()
        if self.reused_debug:
            print(f"REUSE Debug verification of {self.reused_debug['sha']} "
                  f"({self.reused_debug['report']})", flush=True)
            self.step("debug-reused-inputs", "git", "diff", "--no-renames",
                      "--name-only", self.reused_debug["sha"], "HEAD")
        else:
            # Separate invocations reuse the compiler daemon while allowing
            # Gradle to release build state before large APK packaging.
            self.step("debug-checks", *self.gradle, ":app:testStandardDebugUnitTest",
                      ":geniex-bridge:testDebugUnitTest", ":app:lintStandardDebug")
            self.step("rust-jni", sys.executable, "scripts/check_resident_cp_jni.py")
            self.step("debug-package", *self.gradle, ":app:assembleStandardDebug",
                      ":geniex-engine:assembleDebug")
            self.artifacts()
        self.step("dependency-duplicate-classes", *self.gradle, ":verifyDependencyClasses")
        if self.mode == "promote":
            self.step("release-checks", *self.gradle, ":app:testStandardReleaseUnitTest",
                      ":app:lintStandardRelease")
            self.step("release-package", *self.gradle, ":app:assembleStandardRelease",
                      ":app:bundleStandardRelease")
            self.artifacts(release=True)
            if matches(paths, TOKENIZER_PATHS):
                self.tokenizer()
        self.step("room-schema-history", "bash", "-ec",
                  'test -f app/schemas/io.github.ninbyo02.lami.db.ChatDatabase/13.json; '
                  'test -f app/schemas/io.github.ninbyo02.lami.db.ChatDatabase/14.json; '
                  'git diff --exit-code -- app/schemas; '
                  'test -z "$(git status --porcelain --untracked-files=all -- app/schemas)"')
        require_clean(self.root)


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", choices=("quick", "integration", "promote", "pr"))
    parser.add_argument("number", type=int, nargs="?", help="PR number for mode pr")
    parser.add_argument("--tests", action="append", help="JUnit test pattern (quick only)")
    parser.add_argument("--workers", type=int, choices=range(1, 5), default=4)
    parser.add_argument("--heap-gib", type=int, choices=range(4, 13), default=8)
    parser.add_argument("--min-free-gib", type=int, default=25)
    parser.add_argument("--timeout-minutes", type=int, help="Total time budget, at most 225 minutes")
    parser.add_argument("--offline", action="store_true", help="Use cached Gradle dependencies")
    parser.add_argument("--fresh-debug", action="store_true", help="Run Debug verification even when inputs match a recent pass")
    args = parser.parse_args()
    if (args.mode == "pr") != (args.number is not None) or (args.number is not None and args.number <= 0):
        parser.error("pr requires a positive PR number; other modes take no number")
    if args.tests and args.mode != "quick":
        parser.error("--tests is available only for quick")
    if args.min_free_gib < 1 or (args.timeout_minutes is not None and not 1 <= args.timeout_minutes <= 225):
        parser.error("free-space reserve must be positive; time budget must be 1–225 minutes")
    return args


def main():
    args = parse_args()
    root = Path(git(Path.cwd(), "rev-parse", "--show-toplevel"))
    common = Path(git(root, "rev-parse", "--path-format=absolute", "--git-common-dir"))
    state = common / "lami-local-ci"
    state.mkdir(exist_ok=True)
    with (state / "run.lock").open("a") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("Another local CI run is active; wait for it to complete")
        run_ci(args, root, common, state)


def run_ci(args, root, common, state):
    pr = None
    repo = None
    mode = args.mode
    if mode == "pr":
        repo = repository(root)
        pr = read_pr(root, repo, args.number)
        fetch_merge(root, pr)
        workspace = checkout_ci(root, common, pr.merge_sha)
        mode = pr.mode
        base = pr.base_sha
    else:
        workspace = root
        if mode != "quick":
            require_clean(workspace)
        target = "origin/main" if mode == "promote" else "origin/future"
        base = git(root, "merge-base", "HEAD", target)

    sha = git(workspace, "rev-parse", "HEAD")
    paths = git(workspace, "diff", "--name-only", base, sha).splitlines()
    if args.timeout_minutes is None:
        args.timeout_minutes = {"quick": 20, "integration": 60, "promote": 135}[mode]
        if mode == "promote" and matches(paths, TOKENIZER_PATHS):
            args.timeout_minutes += 90
    sdk = sdk_path(root)
    run_dir = Path(tempfile.mkdtemp(prefix=f"{sha[:12]}-{mode}-", dir=state))
    runner = Runner(workspace, state, run_dir, args, sdk, mode, pr)
    if mode != "quick" and not args.fresh_debug:
        runner.reused_debug = find_debug_receipt(workspace, state, sha, sdk)
    result = {"sha": sha, "tree_sha": git(workspace, "rev-parse", "HEAD^{tree}"),
              "base_sha": base, "mode": mode, "sdk": str(sdk),
              "reused_debug_from": runner.reused_debug,
              "pr": asdict(pr) if pr else None, "passed": False}
    try:
        if pr:
            post_status(root, repo, pr, "pending", "Local CI started on test merge commit")
        runner.run(base, paths)
        runner.check_budget()
        if pr:
            # A new push, base change or PR retarget must require a new run.
            if read_pr(root, repo, pr.number) != pr:
                raise ValueError("PR changed while local CI was running; rerun on the new merge commit")
            reused = f"; Debug reused {runner.reused_debug['sha'][:12]}" if runner.reused_debug else ""
            post_status(root, repo, pr, "success",
                        f"Local {mode} passed ({time.monotonic() - runner.started:.0f}s){reused}")
        result["passed"] = True
    except BaseException:
        if pr:
            post_status(root, repo, pr, "failure", "Local CI failed or PR changed; inspect local logs")
        raise
    finally:
        result["seconds"] = round(time.monotonic() - runner.started, 2)
        result["steps"] = runner.steps
        (run_dir / "result.json").write_text(json.dumps(result, indent=2) + "\n")
        print(f"Result: {run_dir / 'result.json'}", flush=True)
        # Only discard this script's obsolete run logs. The CI checkout and
        # developer worktrees, build outputs, and model caches stay intact.
        old_runs = sorted((p for p in state.iterdir() if p.is_dir()
                           and re.fullmatch(r"[0-9a-f]{12}-(quick|integration|promote)-.+", p.name)),
                          key=lambda p: p.stat().st_mtime, reverse=True)
        for old in old_runs[10:]:
            shutil.rmtree(old)


def interrupted(signum, frame):
    raise KeyboardInterrupt(f"Local CI interrupted by signal {signum}")


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, interrupted)
    signal.signal(signal.SIGHUP, interrupted)
    try:
        main()
    except KeyboardInterrupt:
        print("Local CI interrupted; rerun the PR check", file=sys.stderr)
        sys.exit(130)
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        print(f"Local CI: {exc}", file=sys.stderr)
        sys.exit(1)
