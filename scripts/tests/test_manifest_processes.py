import sys
from pathlib import Path
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from verify_manifest_processes import verify_manifest


def manifest(body, attributes="", package="test.app"):
    return ET.fromstring(
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        f'package="{package}"><application ' + attributes + '>' + body +
        '</application></manifest>')


class ManifestProcessesTest(unittest.TestCase):
    def test_no_allowlist_keeps_android_default_behavior(self):
        result = verify_manifest(manifest(
            '<service android:name=".Worker" android:process=":worker"/>'))
        self.assertTrue(result["passed"])
        self.assertFalse(result["enforced"])

    def test_disabled_diagnostic_components_still_need_registration(self):
        result = verify_manifest(manifest(
            '<processes><process/></processes>'
            '<activity android:name=".Prewarm" android:enabled="false" '
            'android:process=":gpu_idle_prewarm"/>'
            '<receiver android:name=".Benchmark" android:process=":generic_benchmark"/>'
            '<service android:name=".Decoder" android:process=":voice_decoder"/>'
            '<provider android:name=".Provider" android:process=":provider"/>'))
        self.assertFalse(result["passed"])
        self.assertEqual({"test.app:gpu_idle_prewarm", "test.app:generic_benchmark",
                          "test.app:voice_decoder", "test.app:provider"},
                         {row["process"] for row in result["undefined_components"]})

    def test_local_global_and_inherited_process_names(self):
        result = verify_manifest(manifest(
            '<processes><process/><process android:process=":worker"/>'
            '<process android:process="test.shared"/></processes>'
            '<activity android:name=".Main"/>'
            '<service android:name=".Worker" android:process=":worker"/>'
            '<receiver android:name=".Receiver" android:process="test.shared"/>'))
        self.assertTrue(result["passed"])

    def test_custom_application_process_must_be_registered(self):
        result = verify_manifest(manifest(
            '<processes><process/></processes><activity android:name=".Main"/>',
            'android:process=":ui"'))
        self.assertEqual(["application", "activity"],
                         [row["type"] for row in result["undefined_components"]])
        self.assertTrue(verify_manifest(manifest(
            '<processes><process android:process=":ui"/></processes>'
            '<activity android:name=".Main"/>', 'android:process=":ui"'))["passed"])

    def test_lami_assistant_boundary_in_merged_variants(self):
        components = (
            '<service android:name="io.github.ninbyo02.lami.assistant.BluetoothAssistStandbyService" '
            'android:exported="false"/>'
            '<service android:name="io.github.ninbyo02.lami.assistant.JabraUsbButtonService" '
            'android:exported="false"/>'
            '<activity android:name="io.github.ninbyo02.lami.assistant.AssistantEntryActivity" '
            'android:permission="android.permission.STATUS_BAR_SERVICE"/>'
        )
        for package in ("io.github.ninbyo02.lami", "io.github.ninbyo02.lami.npuvalidation"):
            self.assertTrue(verify_manifest(manifest(components, package=package))["passed"])
            for unsafe in (components.replace('android:exported="false"', 'android:exported="true"', 1),
                           components.replace(' android:exported="false"', '', 1),
                           components.replace('android:permission="android.permission.STATUS_BAR_SERVICE"', '')):
                result = verify_manifest(manifest(unsafe, package=package))
                self.assertFalse(result["passed"])
                self.assertEqual(1, len(result["assistant_violations"]))

    def test_code_mode_sandbox_debug_and_release_boundaries(self):
        process = ('<processes><process/><process android:process=":code_mode_sandbox">'
                   '<deny-permission android:name="android.permission.INTERNET"/></process></processes>')
        service = ('<service android:name=".task.CodeModeSandboxService" '
                   'android:exported="false" android:isolatedProcess="true" '
                   'android:process=":code_mode_sandbox"/>')
        self.assertTrue(verify_manifest(manifest(process + service), "debug")["passed"])
        self.assertFalse(verify_manifest(manifest(process + service), "release")["passed"])
        self.assertTrue(verify_manifest(manifest(process), "release")["passed"])
        self.assertFalse(verify_manifest(manifest(process), "debug")["passed"])
        for unsafe in (service.replace('android:exported="false"', 'android:exported="true"'),
                       service.replace('android:isolatedProcess="true"', ''),
                       service.replace('android:process=":code_mode_sandbox"', ''),
                       service + '<service android:name=".Other" android:process=":code_mode_sandbox"/>'):
            self.assertFalse(verify_manifest(manifest(process + unsafe), "debug")["passed"])
        self.assertFalse(verify_manifest(manifest(
            process.replace('<deny-permission android:name="android.permission.INTERNET"/>', '') + service),
            "debug")["passed"])

    def test_multiple_process_blocks_cannot_hide_missing_entries(self):
        with self.assertRaises(ValueError):
            verify_manifest(manifest('<processes><process/></processes><processes/>'))


if __name__ == "__main__":
    unittest.main()
