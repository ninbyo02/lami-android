"""The integrated build never substitutes a non-NPU smoke APK for runtime checks."""

import importlib.util
import io
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock
import zipfile


SCRIPT = Path(__file__).resolve().parents[1] / "build_tts_integrated.py"
SPEC = importlib.util.spec_from_file_location("build_tts_integrated", SCRIPT)
builder = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(builder)


class IntegratedBuildTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory(prefix="lami-integrated-build-test-")
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name) / "repository"
        self.root.mkdir()
        self.source = Path(folder.name) / "runtime"
        self.source.mkdir()
        self.sdk = Path(folder.name) / "sdk"
        header = self.sdk / "include/QNN/QnnSdkBuildId.h"
        header.parent.mkdir(parents=True)
        header.write_text(f'#define QNN_SDK_BUILD_ID "{builder.runtime_gate.BUILD_ID}"\n')
        self.files = {}
        runtime_contract = json.loads((builder.ROOT / builder.SDK_MANIFEST).read_text())
        sdk_paths = runtime_contract["sdk"]
        pins = {}
        for relative in sdk_paths:
            path = self.sdk / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            if relative == builder.runtime_gate.DELEGATE_AAR:
                with zipfile.ZipFile(path, "w") as archive:
                    for name in builder.runtime_gate.DELEGATE_LIBRARIES:
                        data = f"delegate fixture {name}".encode()
                        self.files[name] = data
                        archive.writestr("jni/arm64-v8a/" + name, data)
            else:
                data = f"SDK fixture {path.name}".encode()
                path.write_bytes(data)
                self.files[path.name] = data
            pins[relative] = builder.runtime_gate.digest(path)
        (self.root / "config").mkdir()
        (self.root / builder.SDK_MANIFEST).write_text(json.dumps({**runtime_contract, "sdk": pins}))
        sums = []
        for name in sorted(builder.runtime_gate.LITERT_LIBRARIES):
            data = f"LiteRT fixture {name}".encode()
            if name == builder.runtime_gate.KOTLIN_CONVERSATION_JNI:
                data += b"\0" + builder.runtime_gate.SAMPLER_MARKER + b"\0"
            path = self.source / name
            path.write_bytes(data)
            self.files[name] = data
            sums.append(f"{builder.runtime_gate.digest(path)}  {name}")
        (self.source / "SHA256SUMS").write_text("\n".join(sums))
        (self.source / "build-provenance.txt").write_text("".join(
            f"{key}={runtime_contract[key]}\n" for key in ("sdk_build", "litert_lm_commit", "litert_commit")))
        (self.root / "scripts").mkdir()
        shutil.copyfile(SCRIPT.with_name("stage_standard_qairt250.py"), self.root / "scripts/stage_standard_qairt250.py")
        self.calls = []

    def write_apk(self, bad=False, extra_qnn=False):
        apk = self.root / builder.APK
        apk.parent.mkdir(parents=True, exist_ok=True)
        with zipfile.ZipFile(apk, "w") as archive:
            for index, (name, data) in enumerate(self.files.items()):
                archive.writestr("lib/arm64-v8a/" + name, b"wrong bytes" if bad and index == 0 else data)
            archive.writestr("lib/arm64-v8a/" + builder.runtime_gate.APP_QNN_PROBE, b"LAMI diagnostic driver")
            if extra_qnn:
                archive.writestr("lib/arm64-v8a/libQnnHtpV90Skel.so", b"unmatched QAIRT library")

    def runner(self, command, **kwargs):
        self.calls.append(command)
        self.assertEqual(self.root, kwargs["cwd"])
        self.assertTrue(kwargs["check"])
        if command[0] == str(self.root / "gradlew"):
            self.write_apk()
            return subprocess.CompletedProcess(command, 0)
        return subprocess.run(command, **kwargs, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

    def test_missing_and_mismatched_inputs_stop_before_staging_or_build(self):
        name = "liblitertlm_jni.so"
        for value in (None, b"wrong bytes"):
            with self.subTest(value=value):
                path = self.source / name
                if value is None:
                    path.unlink()
                else:
                    path.write_bytes(value)
                run = mock.Mock()
                with self.assertRaises((OSError, ValueError)):
                    builder.build_integrated(self.root, self.source, run=run, sdk_dir=self.sdk)
                run.assert_not_called()
                self.assertFalse((self.root / builder.NATIVE_DIRECTORY).exists())

    def test_verify_only_never_stages_or_builds(self):
        run = mock.Mock()
        result = builder.build_integrated(self.root, self.source, verify_only=True, run=run, sdk_dir=self.sdk)
        self.assertTrue(result["verify_only"])
        self.assertEqual(len(self.files) - len(builder.runtime_gate.DELEGATE_LIBRARIES), result["library_count"])
        self.assertFalse((self.root / builder.NATIVE_DIRECTORY).exists())
        run.assert_not_called()

    def test_wrong_litert_lm_commit_fails_even_with_matching_native_checksums(self):
        provenance = self.source / "build-provenance.txt"
        provenance.write_text(provenance.read_text().replace("litert_lm_commit=", "old_litert_lm_commit="))
        with self.assertRaisesRegex(ValueError, "Unexpected litert_lm_commit"):
            builder.build_integrated(self.root, self.source, verify_only=True, sdk_dir=self.sdk)

    def test_rejects_jni_without_the_sampler_patch_even_when_its_checksum_matches(self):
        name = builder.runtime_gate.KOTLIN_CONVERSATION_JNI
        jni = self.source / name
        original_digest = builder.runtime_gate.digest(jni)
        jni.write_bytes(b"unpatched Kotlin JNI")
        sums = self.source / "SHA256SUMS"
        sums.write_text(sums.read_text().replace(original_digest, builder.runtime_gate.digest(jni)))

        run = mock.Mock()
        with self.assertRaisesRegex(ValueError, "requires the sampler-aligned liblitertlm_jni.so"):
            builder.build_integrated(self.root, self.source, run=run, sdk_dir=self.sdk)
        run.assert_not_called()

    def test_valid_inputs_build_both_apks_and_verify_final_package(self):
        result = builder.build_integrated(self.root, self.source, run=self.runner, sdk_dir=self.sdk)
        self.assertTrue(result["final_apk_verified"])
        self.assertEqual(2, len(self.calls))
        command = self.calls[0]
        self.assertEqual([":app:assembleStandardDebug", ":app:assembleStandardDebugAndroidTest"], command[-2:])
        self.assertIn("-Plami.allowMissingQairt244Jni=false", command)
        self.assertIn("-Plami.voiceIntegrationTrial=false", command)
        self.assertEqual([sys.executable, str(self.root / "scripts/stage_standard_qairt250.py"),
                          "--sdk", str(self.sdk), "--native", str(self.source), "--apk", str(self.root / builder.APK)], self.calls[1])
        self.assertFalse((self.root / builder.NATIVE_DIRECTORY).exists())
        self.assertIn(f"-Plami.standardQairtNativeDir={self.source}", command)

    def test_default_input_directory_is_checked_without_removing_unrelated_files(self):
        target = self.root / builder.NATIVE_DIRECTORY
        shutil.copytree(self.source, target)
        unrelated = target / "README.md"
        unrelated.write_text("keep this")
        result = builder.build_integrated(self.root, run=self.runner, sdk_dir=self.sdk)
        self.assertTrue(result["final_apk_verified"])
        self.assertEqual("keep this", unrelated.read_text())

    def test_final_wrong_bytes_or_mixed_qnn_fail_after_build(self):
        for extra_qnn in (False, True):
            with self.subTest(extra_qnn=extra_qnn):
                def run(command, **kwargs):
                    if command[0] == str(self.root / "gradlew"):
                        self.write_apk(bad=not extra_qnn, extra_qnn=extra_qnn)
                        return subprocess.CompletedProcess(command, 0)
                    return subprocess.run(command, **kwargs, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)

                with self.assertRaises(subprocess.CalledProcessError):
                    builder.build_integrated(self.root, self.source, run=run, sdk_dir=self.sdk)

    def test_gradle_failure_does_not_report_an_existing_old_apk_as_success(self):
        self.write_apk()
        run = mock.Mock(side_effect=subprocess.CalledProcessError(1, "gradlew"))
        with self.assertRaises(subprocess.CalledProcessError):
            builder.build_integrated(self.root, self.source, run=run, sdk_dir=self.sdk)
        self.assertEqual(1, run.call_count)

    def test_geniex_companion_preserves_sdk_bytes_and_lami_uses_rebuilt_libraries(self):
        sdk = {name: name.encode() for name in
               ("libnpu_jni.so", "libgeniex_plugin_llama_cpp.so", "libmtmd.so", "libggml-htp-v79.so", "libQnnHtp.so")}
        sherpa = {name: name.encode() for name in ("libonnxruntime.so", "libsherpa-onnx-jni.so")}

        def write(path, prefix, files):
            path = self.root / path
            path.parent.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(path, "w") as archive:
                for name, data in files.items():
                    archive.writestr(prefix + name, data)

        write(builder.GENIEX_SDK, builder.AAR_ARM64, sdk)
        write(builder.SHERPA_STREAM, builder.AAR_ARM64, sherpa)
        lami = sherpa | {
            "libexecutorch.so": b"executor",
            "liblami_voice_matrix.so": b"voice",
            "liblami_kokoro_scratch.so": b"kokoro",
            "libnpu_jni.so": sdk["libnpu_jni.so"],
            "libgeniex_plugin_llama_cpp.so": b"rebuilt plugin",
            "libmtmd.so": b"rebuilt projector",
        }
        write(builder.APK, builder.APK_ARM64, lami)
        write(builder.GENIEX_APK, builder.APK_ARM64, sdk)
        sherpa_aar = self.root / builder.SHERPA_STREAM
        self.assertEqual(len(sdk), builder.verify_geniex_packages(self.root, sherpa_aar))

        write(builder.GENIEX_APK, builder.APK_ARM64, sdk | {"libQnnHtp.so": b"wrong QAIRT"})
        with self.assertRaisesRegex(ValueError, "missing or modified libQnnHtp.so"):
            builder.verify_geniex_packages(self.root, sherpa_aar)

        write(builder.GENIEX_APK, builder.APK_ARM64, sdk)
        write(builder.APK, builder.APK_ARM64, lami | {"libmtmd.so": sdk["libmtmd.so"]})
        with self.assertRaisesRegex(ValueError, "must contain the rebuilt GenieX library libmtmd.so"):
            builder.verify_geniex_packages(self.root, sherpa_aar)

    def test_geniex_verifies_the_same_streaming_runtime_passed_to_gradle(self):
        gpu_aar = self.root / builder.SHERPA_STREAM_INPUTS[0]
        for path in (gpu_aar, self.root / builder.SHERPA_STREAM):
            path.parent.mkdir(parents=True, exist_ok=True)
            path.touch()

        with mock.patch.object(builder, "verify_geniex_packages", return_value=4) as verify:
            builder.build_integrated(self.root, self.source, run=self.runner, geniex=True, sdk_dir=self.sdk)

        self.assertIn(f"-Plami.voiceAuditionSherpaAar={gpu_aar}", self.calls[0])
        verify.assert_called_once_with(self.root, gpu_aar)

    def test_cli_has_no_gradle_argument_passthrough(self):
        with mock.patch.object(builder, "build_integrated") as build, \
                mock.patch("sys.stderr", new_callable=io.StringIO), self.assertRaises(SystemExit):
            builder.main(["-Plami.allowMissingQairt244Jni=true"])
        build.assert_not_called()


if __name__ == "__main__":
    unittest.main()
