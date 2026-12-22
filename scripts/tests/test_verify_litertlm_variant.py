import tempfile
from pathlib import Path
import unittest
from unittest import mock
import warnings
import zipfile

from scripts import verify_litertlm_variant as verifier


class VariantNativeVerificationTests(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.abi = self.root / "arm64-v8a"
        self.abi.mkdir()
        self.core = self.abi / "libLiteRt.so"
        self.jni = self.abi / verifier.JNI_LIBRARY
        self.core.write_bytes(b"core fixture")
        self.jni.write_bytes(b"JNI fixture")
        self.files = {f"arm64-v8a/{path.name}": path for path in (self.core, self.jni)}
        self.expected = {name: verifier.digest(path) for name, path in self.files.items()}

    def package(self, filename, prefix, *, wrong=False, extra=False):
        path = self.root / filename
        with zipfile.ZipFile(path, "w") as archive:
            for name, library in self.files.items():
                data = b"wrong JNI" if wrong and library == self.jni else library.read_bytes()
                archive.writestr(prefix + name, data)
            if extra:
                archive.writestr(prefix + "arm64-v8a/libQnnUnexpected.so", b"old QNN")
        return path

    def test_checks_apk_and_aab_with_same_native_providers(self):
        for filename, prefix in (("app.apk", "lib/"), ("app.aab", "base/lib/")):
            with self.subTest(filename=filename):
                artifact = self.package(filename, prefix)
                verifier.verify_package(artifact, self.expected, self.files, self.root, [])

    def test_rejects_wrong_packaged_provider_and_unexpected_vendor_library(self):
        wrong = self.package("app.apk", "lib/", wrong=True)
        with self.assertRaisesRegex(ValueError, "required unstripped provider"):
            verifier.verify_package(wrong, self.expected, self.files, self.root, ["**/liblitertlm_jni.so"])
        extra = self.package("app.aab", "base/lib/", extra=True)
        with self.assertRaisesRegex(ValueError, "libQnnUnexpected.so"):
            verifier.verify_package(extra, self.expected, self.files, self.root, [])

    def test_rejects_duplicate_native_entries(self):
        artifact = self.package("app.apk", "lib/")
        with warnings.catch_warnings(), zipfile.ZipFile(artifact, "a") as archive:
            warnings.simplefilter("ignore", UserWarning)
            archive.writestr("lib/arm64-v8a/libLiteRt.so", b"duplicate")
        with self.assertRaisesRegex(ValueError, "Duplicate native entries"):
            verifier.verify_package(artifact, self.expected, self.files, self.root, [])

    def test_minimal_gpu_overlay_must_be_the_resolved_pair(self):
        verifier.overlay_inventory(dict(self.expected), self.root, identical=True)
        self.core.write_bytes(b"different core")
        with self.assertRaisesRegex(ValueError, "must match the resolved AAR"):
            verifier.overlay_inventory(dict(self.expected), self.root, identical=True)

    def test_partial_local_pair_is_rejected(self):
        self.jni.unlink()
        with self.assertRaisesRegex(ValueError, "Incomplete LiteRT-LM native pair"):
            verifier.overlay_inventory(dict(self.expected), self.root, identical=False)

    def test_staged_media_pipe_jni_cannot_replace_unrelated_jvm_artifact(self):
        (self.abi / "libllm_inference_engine_jni.so").write_bytes(b"unrelated JNI")
        with self.assertRaisesRegex(ValueError, "does not match the resolved AAR's JVM classes"):
            verifier.overlay_inventory(dict(self.expected), self.root, identical=False)

    def test_staged_qnn_runtime_cannot_override_another_sdk(self):
        qnn = self.abi / "libQnnSystem.so"
        qnn.write_bytes(b"different SDK")
        expected = {**self.expected, "arm64-v8a/libQnnSystem.so": "other SDK hash"}
        with self.assertRaisesRegex(ValueError, "Mixed QNN runtime providers"):
            verifier.overlay_inventory(expected, self.root, identical=False)

    def test_jni_symbols_must_be_defined_visible_exports(self):
        required = {"Java_com_google_ai_edge_litertlm_LiteRtLmJni_nativeCreateEngine": "()J"}
        symbol = next(iter(required))
        with mock.patch.object(verifier.subprocess, "check_output", return_value=
                               f"1: 0000 0 FUNC GLOBAL DEFAULT UND {symbol}\n"):
            with self.assertRaisesRegex(ValueError, "missing JNI exports"):
                verifier.verify_jni_exports(self.jni, required, "readelf")
        with mock.patch.object(verifier.subprocess, "check_output", return_value=
                               f"1: 0001 16 FUNC GLOBAL DEFAULT 3 {symbol}@@VERS_1.0\n"):
            verifier.verify_jni_exports(self.jni, required, "readelf")
        with mock.patch.object(verifier.subprocess, "check_output", return_value=
                               f"1: 0001 16 FUNC GLOBAL DEFAULT 3 {symbol}\n"
                               f"2: 0002 16 FUNC GLOBAL DEFAULT 3 {symbol}New\n"):
            with self.assertRaisesRegex(ValueError, "unexpected JNI exports"):
                verifier.verify_jni_exports(self.jni, required, "readelf")


if __name__ == "__main__":
    unittest.main()
