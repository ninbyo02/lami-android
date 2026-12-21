"""Build contract and environment selection: no downloads or host changes."""
from pathlib import Path
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import build_env


ROOT = Path(__file__).resolve().parents[2]
SPEC = build_env.load_spec(ROOT)


def fake_sdk(root):
    for _, marker in build_env.sdk_packages(SPEC):
        path = root / marker
        path.parent.mkdir(parents=True, exist_ok=True)
        path.touch()
    ndk = root / "ndk" / SPEC["android"]["ndk"]
    (ndk / "source.properties").write_text(f'Pkg.Revision = {SPEC["android"]["ndk"]}\n')
    clang = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
    clang.parent.mkdir(parents=True)
    clang.touch()
    return root


class BuildEnvTest(unittest.TestCase):
    def test_repository_matches_contract(self):
        build_env.validate_repository(ROOT, SPEC)

    def test_gradle_drift_rejected(self):
        spec = build_env.load_spec(ROOT)
        spec["gradle"]["wrapper"] = "0.0"
        with self.assertRaisesRegex(ValueError, "gradle-wrapper"):
            build_env.validate_repository(ROOT, spec)

    def test_sdk_requires_all_packages(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = fake_sdk(Path(tmp))
            self.assertEqual(build_env.missing_sdk(sdk, SPEC), [])
            (sdk / "build-tools" / SPEC["android"]["build_tools"] / "zipalign").unlink()
            self.assertEqual(build_env.missing_sdk(sdk, SPEC),
                             [f'build-tools;{SPEC["android"]["build_tools"]}'])

    def test_ndk_wrong_revision_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = fake_sdk(Path(tmp))
            ndk = SPEC["android"]["ndk"]
            (sdk / "ndk" / ndk / "source.properties").write_text("Pkg.Revision = 0.0\n")
            self.assertIn(f"ndk;{ndk}", build_env.missing_sdk(sdk, SPEC))

    def test_conflicting_sdk_paths_fail_and_override_is_explicit(self):
        environ = {"ANDROID_HOME": "/tmp/sdk1", "ANDROID_SDK_ROOT": "/tmp/sdk2"}
        with self.assertRaisesRegex(ValueError, "differ"):
            build_env.choose_sdk(ROOT, SPEC, environ)
        self.assertEqual(build_env.choose_sdk(ROOT, SPEC, environ, "/tmp/sdk3"), Path("/tmp/sdk3"))

    def test_jdk_17_explicit_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            jdk = Path(tmp)
            (jdk / "bin").mkdir()
            (jdk / "bin/java").touch()
            (jdk / "bin/javac").touch()
            with patch("build_env.capture", side_effect=['openjdk version "17.0.1"', "javac 17.0.1"]):
                with self.assertRaisesRegex(ValueError, "JDK 21 required"):
                    build_env.choose_jdk(SPEC, {"JAVA_HOME": tmp})

    def test_effective_env_does_not_modify_parent(self):
        inherited = {"PATH": "/old", "JAVA_HOME": "/jdk17", "ANDROID_HOME": "/old-sdk"}
        env = build_env.effective_env(SPEC, Path("/jdk21"), Path("/sdk"), inherited)
        self.assertEqual(env["JAVA_HOME"], "/jdk21")
        self.assertEqual(env["ANDROID_HOME"], env["ANDROID_SDK_ROOT"])
        self.assertEqual(env["RUSTUP_TOOLCHAIN"], SPEC["host"]["rust"])
        self.assertTrue(env["PATH"].startswith("/jdk21/bin" + os.pathsep))
        self.assertEqual(inherited["JAVA_HOME"], "/jdk17")

    def test_rust_exact_and_clippy_version_format(self):
        v = SPEC["host"]["rust"]
        clippy = "0.1." + v.split(".")[1]
        with patch("build_env.capture", side_effect=[f"rustc {v} (abc)", f"cargo {v} (def)",
                                                    f"clippy {clippy} (abc)"]):
            self.assertEqual(len(build_env.rust_versions(SPEC, {})), 3)
        with patch("build_env.capture", return_value="rustc 1.0.0"):
            with self.assertRaises(ValueError):
                build_env.rust_versions(SPEC, {})

    def test_environment_file_protects_existing_content(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "env.sh"
            path.write_text("user configuration\n")
            env = build_env.effective_env(SPEC, Path("/jdk with spaces"), Path("/sdk"), {"PATH": "/old"})
            with self.assertRaisesRegex(ValueError, "Refusing"):
                build_env.write_environment(path, env)
            self.assertEqual(path.read_text(), "user configuration\n")
            path.unlink()
            build_env.write_environment(path, env)
            text = path.read_text()
            self.assertIn("export JAVA_HOME='/jdk with spaces'", text)
            self.assertIn('"$PATH"', text)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            build_env.write_environment(path, env)

    def test_sdk_install_only_missing_and_requires_sdkmanager(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = fake_sdk(Path(tmp))
            manager = sdk / "cmdline-tools/latest/bin/sdkmanager"
            manager.parent.mkdir(parents=True)
            manager.touch(mode=0o755)
            (sdk / "platform-tools/adb").unlink()
            with patch("build_env.ensure_space"), patch("build_env.subprocess.run") as run, \
                 patch("build_env.rust_versions"), patch("build_env.native_versions"):
                build_env.install_missing(ROOT, SPEC, Path("/jdk"), sdk, {})
            self.assertEqual(run.call_args.args[0], [manager, f"--sdk_root={sdk}", "--install", "platform-tools"])


if __name__ == "__main__":
    unittest.main()
