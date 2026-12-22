import base64
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from scripts import prepare_android_release as release

VERSION = 17
MANIFEST = (
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
    f'package="{release.APP_ID}" android:versionCode="{VERSION}">'
    '<uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/>'
    '<application android:debuggable="false"/></manifest>'
)
REPO = Path(__file__).resolve().parents[2]


class ReleasePolicyTest(unittest.TestCase):
    def test_missing_credentials_and_invalid_fingerprint_fail_closed(self):
        valid = {release.KEYSTORE: base64.b64encode(b"temporary test fixture").decode(),
                 release.STORE_PASS: "test-store-pass", release.KEY_PASS: "test-key-pass",
                 release.KEY_ALIAS: "test-release", release.CERT: "12" * 32}
        self.assertEqual(release.require_configuration(valid),
                         ("12" * 32, b"temporary test fixture"))
        for name in valid:
            with self.subTest(name=name), self.assertRaisesRegex(release.ReleaseError, "Missing"):
                release.require_configuration({**valid, name: ""})
        for name, value in ((release.CERT, "abc"), (release.KEYSTORE, "invalid!"),
                            (release.KEY_ALIAS, "androiddebugkey")):
            with self.subTest(name=name), self.assertRaises(release.ReleaseError):
                release.require_configuration({**valid, name: value})

    def test_version_and_manifest_identity(self):
        self.assertEqual(release.expected_version(str(VERSION)), VERSION)
        for version in ("", "0", "-1", "1.5", "2100000001", "1; echo invalid"):
            with self.subTest(version=version), self.assertRaises(release.ReleaseError):
                release.expected_version(version)
        release.verify_manifest(MANIFEST, VERSION)
        for manifest in (
            MANIFEST.replace(release.APP_ID, release.APP_ID + ".npuvalidation"),
            MANIFEST.replace(release.APP_ID, release.APP_ID + ".imagebench"),
            MANIFEST.replace(release.APP_ID, release.APP_ID + ".workspacemcp"),
            MANIFEST.replace('versionCode="17"', 'versionCode="18"'),
            MANIFEST.replace('versionCode="17"', 'versionCode="17" android:versionCodeMajor="1"'),
            MANIFEST.replace('debuggable="false"', 'debuggable="true"'),
            MANIFEST.replace('debuggable="false"', 'testOnly="true"'),
        ):
            with self.subTest(manifest=manifest), self.assertRaises(release.ReleaseError):
                release.verify_manifest(manifest, VERSION)

    def test_missing_credentials_command_fails_before_build_tools(self):
        env = {key: value for key, value in os.environ.items()
               if key not in (*release.SECRET_NAMES, release.CERT)}
        result = subprocess.run(
            [sys.executable, str(REPO / "scripts/prepare_android_release.py"),
             "check-config", "--version-code", str(VERSION)],
            env=env, capture_output=True, text=True, check=False,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("Missing required release setting", result.stderr)
        self.assertEqual(result.stdout, "")

    def test_no_tracked_release_keystores(self):
        tracked = subprocess.check_output(
            ["git", "ls-files", "--", "*.keystore", "*.jks", "*.p12", "*.pfx", "key.properties"],
            cwd=REPO, text=True,
        )
        self.assertEqual(tracked, "")


class ReleaseSigningTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory(prefix="lami-test-release-")
        cls.addClassCleanup(cls.temporary.cleanup)
        cls.fixture = Path(cls.temporary.name)
        cls.sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
                       or Path.home() / "Android/Sdk")
        cls.key = cls.fixture / "test.keystore"
        cls.credentials = {
            release.STORE_PASS: "temporary-store-password",
            release.KEY_PASS: "temporary-key-password",
            release.KEY_ALIAS: "test-release",
        }
        for alias in ("test-release", "test-other"):
            cls.run_command([
                "keytool", "-genkeypair", "-alias", alias, "-keyalg", "RSA",
                "-keysize", "2048", "-validity", "2", "-dname", "CN=" + alias,
                "-storetype", "JKS", "-keystore", cls.key,
                "-storepass:env", release.STORE_PASS, "-keypass:env", release.KEY_PASS,
                "-noprompt",
            ])
        certificate = cls.run_command(
            ["keytool", "-exportcert", "-alias", "test-release", "-keystore", cls.key,
             "-storepass:env", release.STORE_PASS]
        ).stdout
        cls.fingerprint = hashlib.sha256(certificate).hexdigest()
        cls.credentials.update({
            release.KEYSTORE: base64.b64encode(cls.key.read_bytes()).decode(),
            release.CERT: cls.fingerprint,
        })
        manifest = cls.fixture / "AndroidManifest.xml"
        manifest.write_text(MANIFEST)
        unaligned = cls.fixture / "unaligned.apk"
        cls.fixture_apk = cls.fixture / "fixture.apk"
        cls.run_command([release.sdk_tool(cls.sdk, "aapt2"), "link", "-o", unaligned,
                         "--manifest", manifest, "-I", cls.sdk / "platforms/android-36/android.jar"])
        cls.run_command([release.sdk_tool(cls.sdk, "zipalign"), "-f", "-P", "16", "4",
                         unaligned, cls.fixture_apk])
        # AAB signature verification uses actual signed ZIP/JAR entries. Full
        # bundletool manifest decoding is also exercised with the release build.
        cls.fixture_bundle = cls.fixture / "fixture.aab"
        with ZipFile(cls.fixture_bundle, "w") as bundle:
            bundle.writestr("base/manifest/AndroidManifest.xml", b"manifest fixture")
            bundle.writestr("base/dex/classes.dex", b"payload fixture")

    @classmethod
    def run_command(cls, command):
        return subprocess.run([str(part) for part in command],
                              env={**os.environ, **cls.credentials},
                              check=True, capture_output=True, stdin=subprocess.DEVNULL)

    def setUp(self):
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory(dir=self.fixture)))
        self.apk = self.root / release.APK_PATH
        self.bundle = self.root / release.BUNDLE_PATH
        self.apk.parent.mkdir(parents=True)
        self.bundle.parent.mkdir(parents=True)
        shutil.copyfile(self.fixture_apk, self.apk)
        shutil.copyfile(self.fixture_bundle, self.bundle)
        self.metadata = {
            "variantName": release.VARIANT, "applicationId": release.APP_ID,
            "elements": [{"type": "SINGLE", "filters": [], "outputFile": self.apk.name,
                          "versionCode": VERSION}],
        }
        self.metadata_path = self.apk.parent / "output-metadata.json"
        self.metadata_path.write_text(json.dumps(self.metadata))
        self.output = self.root / "verified"
        self.enterContext(patch.dict(os.environ, self.credentials))

    def sign_fixture_bundle(self, source, output, alias="test-release"):
        self.run_command(
            ["jarsigner", "-keystore", self.key, "-storepass:env", release.STORE_PASS,
             "-keypass:env", release.KEY_PASS, "-signedjar", output, source, alias]
        )

    def test_actual_apk_signing_and_public_receipt(self):
        report = release.prepare(self.root, self.sdk, "apk", VERSION, self.output)
        artifact = self.output / report["artifact"]
        self.assertEqual(report["applicationId"], release.APP_ID)
        self.assertEqual(report["variant"], release.VARIANT)
        self.assertEqual(report["certificateRole"], "distribution")
        self.assertEqual(report["certificateSha256"], self.fingerprint)
        self.assertEqual(report["artifactSha256"], release.sha256_file(artifact))
        self.assertEqual(json.loads((self.output / "release.json").read_text()), report)
        self.assertEqual({path.name for path in self.output.iterdir()},
                         {artifact.name, "release.json"})
        release.verify_apk_signature(artifact, self.sdk, self.fingerprint)
        with self.assertRaises(release.ReleaseError):
            release.verify_apk_signature(artifact, self.sdk, "00" * 32)
        # Signing does not modify the unsigned verification inputs.
        self.assertEqual(release.check_unsigned(self.root, self.sdk), VERSION)

    def test_play_upload_signing_and_public_receipt(self):
        real_manifest = release.artifact_manifest

        def read_manifest(artifact, sdk, bundletool):
            if artifact.suffix == ".aab":
                return MANIFEST
            return real_manifest(artifact, sdk, bundletool)

        with patch.object(release, "artifact_manifest", side_effect=read_manifest):
            report = release.prepare(self.root, self.sdk, "play", VERSION, self.output)
        artifact = self.output / report["artifact"]
        self.assertEqual(report["certificateRole"], "playUpload")
        self.assertEqual(report["certificateSha256"], self.fingerprint)
        self.assertEqual(report["artifactSha256"], release.sha256_file(artifact))
        self.assertEqual({path.name for path in self.output.iterdir()},
                         {artifact.name, "release.json"})
        release.verify_bundle_signature(artifact, self.fingerprint)

    def test_wrong_variant_and_version_refuse_output(self):
        self.metadata["variantName"] = "npuExperimentRelease"
        self.metadata_path.write_text(json.dumps(self.metadata))
        with self.assertRaisesRegex(release.ReleaseError, "Standard Release"):
            release.prepare(self.root, self.sdk, "apk", VERSION, self.output)
        self.metadata["variantName"] = release.VARIANT
        self.metadata_path.write_text(json.dumps(self.metadata))
        with self.assertRaisesRegex(release.ReleaseError, "version code"):
            release.prepare(self.root, self.sdk, "apk", VERSION + 1, self.output)
        self.assertFalse(self.output.exists())

    def test_wrong_fingerprint_and_password_refuse_output(self):
        with patch.dict(os.environ, {release.CERT: "00" * 32}):
            with self.assertRaisesRegex(release.ReleaseError, "certificate"):
                release.prepare(self.root, self.sdk, "apk", VERSION, self.output)
        with patch.dict(os.environ, {release.KEY_PASS: "wrong-private-password"}):
            with self.assertRaises(release.ReleaseError) as error:
                release.prepare(self.root, self.sdk, "apk", VERSION, self.output)
            self.assertNotIn("wrong-private-password", str(error.exception))
        self.assertFalse(self.output.exists())

    def test_pre_signed_apk_without_jar_signatures_is_refused(self):
        signed = self.root / "signed.apk"
        self.run_command([release.sdk_tool(self.sdk, "apksigner"), "sign",
                          "--ks", self.key, "--ks-key-alias", "test-release",
                          "--ks-pass", f"env:{release.STORE_PASS}",
                          "--key-pass", f"env:{release.KEY_PASS}",
                          "--v1-signing-enabled", "false", "--v4-signing-enabled", "false",
                          "--out", signed, self.apk])
        signed.replace(self.apk)
        with self.assertRaisesRegex(release.ReleaseError, "already signed"):
            release.check_unsigned(self.root, self.sdk)

    def test_pre_signed_bundle_is_refused(self):
        signed = self.root / "signed.aab"
        self.sign_fixture_bundle(self.bundle, signed)
        signed.replace(self.bundle)
        with self.assertRaisesRegex(release.ReleaseError, "already signed"):
            release.check_unsigned(self.root, self.sdk)

    def test_bundle_verification_refuses_unsigned_wrong_and_extra_signers(self):
        signed, wrong, multi = [self.root / name for name in ("signed.aab", "wrong.aab", "multi.aab")]
        self.sign_fixture_bundle(self.bundle, signed)
        self.sign_fixture_bundle(self.bundle, wrong, "test-other")
        self.sign_fixture_bundle(signed, multi, "test-other")
        release.verify_bundle_signature(signed, self.fingerprint)
        for artifact in (self.bundle, wrong, multi):
            with self.subTest(artifact=artifact.name), self.assertRaises(release.ReleaseError):
                release.verify_bundle_signature(artifact, self.fingerprint)

    def test_bundle_verification_refuses_tampered_and_unsigned_entries(self):
        signed = self.root / "signed.aab"
        self.sign_fixture_bundle(self.bundle, signed)
        tampered = self.root / "tampered.aab"
        with ZipFile(signed) as original, ZipFile(tampered, "w") as modified:
            for entry in original.infolist():
                data = original.read(entry)
                if entry.filename == "base/dex/classes.dex":
                    data = b"modified"
                modified.writestr(entry, data)
        with ZipFile(signed, "a") as modified:
            modified.writestr("base/assets/extra.txt", b"unsigned")
        for artifact in (signed, tampered):
            with self.subTest(artifact=artifact.name), self.assertRaises(release.ReleaseError):
                release.verify_bundle_signature(artifact, self.fingerprint)


if __name__ == "__main__":
    unittest.main()
