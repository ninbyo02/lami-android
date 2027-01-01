"""Contract checks for the approved LAMI master wordmark and Android variants."""
import hashlib
import math
import unittest
from pathlib import Path
from xml.etree import ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
RES = ROOT / "app/src/main/res"
ANDROID = "{http://schemas.android.com/apk/res/android}"
SVG = "{http://www.w3.org/2000/svg}"

class LamiBrandAssetsTest(unittest.TestCase):
    def setUp(self):
        self.source = ET.parse(ROOT / "assets/icons/lami.svg").getroot()
        self.group = self.source.find(SVG + "g")
        self.paths = {p.attrib["id"]: p for p in self.group.findall(SVG + "path")}

    def test_master_theme_and_geometry(self):
        self.assertEqual(self.source.get("viewBox"), "0 0 1024 1024")
        self.assertEqual(self.source.find(SVG + "rect").get("fill"), "#000000")
        self.assertEqual(self.group.get("fill"), "#D0BCFF")
        self.assertEqual(set(self.paths), {"L", "A", "M", "I"})
        self.assertEqual(self.paths["A"].get("fill-rule"), "evenodd")
        self.assertEqual(hashlib.sha256((ROOT / "assets/icons/lami.svg").read_bytes()).hexdigest(),
                         "04902a9f0642214b5fa18dcafa676a5d589a4f2be1e4f24b212d6f7e34b7b14d")

    def test_vectors_preserve_master_paths_and_color(self):
        for name, color, adaptive in (
            ("logo.xml", "#D0BCFF", False),
            ("ic_launcher_foreground.xml", "#D0BCFF", True),
            ("ic_launcher_foreground_inset70.xml", "#D0BCFF", True),
            ("ic_launcher_monochrome.xml", "#FFFFFFFF", True),
            ("ic_notification_lami.xml", "#FFFFFFFF", False),
        ):
            with self.subTest(name=name):
                vector = ET.parse(RES / "drawable" / name).getroot()
                actual = {p.get(ANDROID + "name"): p for p in vector.iter("path")
                          if p.get(ANDROID + "name")}
                self.assertEqual(set(actual), set(self.paths))
                for key, p in self.paths.items():
                    self.assertEqual(actual[key].get(ANDROID + "pathData"), p.get("d"))
                    self.assertEqual(actual[key].get(ANDROID + "fillColor"), color)
                self.assertEqual(actual["A"].get(ANDROID + "fillType"), "evenOdd")
                if adaptive:
                    group = vector.find("group")
                    self.assertEqual(float(group.get(ANDROID + "scaleX")), .6)
                    self.assertEqual(float(group.get(ANDROID + "scaleY")), .6)
                    # 66dp diameter safe circle in a 108dp adaptive icon layer.
                    self.assertLess(math.hypot(348, 372) / 1024 * 108 * .6, 33)
                else:
                    self.assertIsNone(vector.find("group"))

    def test_adaptive_resources_and_monochrome(self):
        for version in (26, 33):
            for name in ("ic_launcher.xml", "ic_launcher_round.xml"):
                root = ET.parse(RES / f"mipmap-anydpi-v{version}" / name).getroot()
                self.assertEqual(root.find("background").get(ANDROID + "drawable"),
                                 "@color/ic_launcher_background")
                self.assertEqual(root.find("foreground").get(ANDROID + "drawable"),
                                 "@drawable/ic_launcher_foreground_inset70")
                if version == 33:
                    self.assertEqual(root.find("monochrome").get(ANDROID + "drawable"),
                                     "@drawable/ic_launcher_monochrome")
                else:
                    self.assertIsNone(root.find("monochrome"))
        mono = ET.parse(ROOT / "assets/icons/lami-monochrome.svg").getroot()
        self.assertEqual([p.get("d") for p in mono.iter(SVG + "path")],
                         [p.get("d") for p in self.paths.values()])
        self.assertEqual(ET.parse(RES / "values/ic_launcher_background.xml")
                         .getroot().find("color").text, "#000000")

class LamiOriginAssetsTest(unittest.TestCase):
    def test_historical_artwork_is_exact(self):
        for file, expected in (
            ("lami-origin.svg", "d5c2fd2b14d1616773bbdc8d347ae3ef0e7044a337455cedb15de41613e4839f"),
            ("lami-origin-monochrome.svg", "2af2c4d65a172031b51daf30e1fd9a64e811bcb17388be1cee2de7201f6103c0"),
            ("lami-origin-playstore.png", "ccfe2cf6630963b249b1f9bc2264ffb92c1938e76eec6ce5d603053cd6c6dab2"),
        ):
            self.assertEqual(hashlib.sha256((ROOT / "assets/icons" / file).read_bytes()).hexdigest(), expected)

    def test_original_rasters_and_adaptive_resources(self):
        hashes = {
            "mdpi": "5c625cf03d72010ab858a9b4d1075ec28d584096160362d904396a4e5e6f7d98",
            "hdpi": "72c51c1fae43273bbcdf80d7f6891054882071057377ff3ff4a1fa20d57ab193",
            "xhdpi": "f04eca4621f02d515e4d553ed8db9fe2d6c8db45af43026a38676a763288f39c",
            "xxhdpi": "f32f23752b5aae386394fe54e21e142b5678245eef75f36c0c7ef61ce5e4d89f",
            "xxxhdpi": "f4a1b10a586b89d59916caf3bc6a2068a4c145ae0c9c34596f38bc70263f6fab",
        }
        for density, digest in hashes.items():
            for suffix in ("", "_round"):
                asset = RES / f"mipmap-{density}/ic_launcher_origin{suffix}.webp"
                self.assertEqual(hashlib.sha256(asset.read_bytes()).hexdigest(), digest)
        self.assertEqual(hashlib.sha256((RES / "drawable-nodpi/lami_origin_preview.webp").read_bytes()).hexdigest(), hashes["xxxhdpi"])
        for version in (26, 33):
            for suffix in ("", "_round"):
                adaptive = ET.parse(RES / f"mipmap-anydpi-v{version}/ic_launcher_origin{suffix}.xml").getroot()
                self.assertEqual(adaptive.find("background").get(ANDROID + "drawable"),
                                 "@color/ic_launcher_origin_background")
                self.assertEqual(adaptive.find("foreground").get(ANDROID + "drawable"),
                                 "@drawable/ic_launcher_origin_foreground")
                if version == 33:
                    self.assertEqual(adaptive.find("monochrome").get(ANDROID + "drawable"),
                                     "@drawable/ic_launcher_origin_monochrome")
                else:
                    self.assertIsNone(adaptive.find("monochrome"))
        background = ET.parse(RES / "values/ic_launcher_origin_background.xml").getroot()
        self.assertEqual(background.find("color").text, "#D0BCFF")


    def test_origin_notification_preserves_monochrome_geometry(self):
        original = ET.parse(RES / "drawable/ic_launcher_origin_monochrome.xml").getroot()
        notification = ET.parse(RES / "drawable/ic_notification_lami_origin.xml").getroot()
        self.assertEqual(notification.get(ANDROID + "width"), "24dp")
        self.assertEqual(notification.get(ANDROID + "height"), "24dp")
        self.assertIsNone(notification.find("group"))
        source_paths = list(original.iter("path"))
        notification_paths = list(notification.iter("path"))
        self.assertEqual(len(source_paths), len(notification_paths))
        for source, dest in zip(source_paths, notification_paths):
            expected = dict(source.attrib)
            for field in ("fillColor", "strokeColor"):
                attr = ANDROID + field
                if expected.get(attr) == "#000000":
                    expected[attr] = "#FFFFFFFF"
            self.assertEqual(expected, dest.attrib)

    def test_all_notification_producers_use_brand_selection(self):
        producers = set()
        count = 0
        for source_set in (ROOT / "app/src").iterdir():
            if source_set.name.startswith(("test", "androidTest")):
                continue
            for path in (source_set / "java").rglob("*"):
                if path.suffix not in (".kt", ".java"):
                    continue
                for line in path.read_text().splitlines():
                    calls = line.count(".setSmallIcon(")
                    if not calls or path.name == "LamiNotificationIcons.kt":
                        continue
                    self.assertEqual(calls, line.count(".setSmallIcon(LamiNotificationIcons.smallIcon("), str(path))
                    producers.add(path.name)
                    count += calls
        self.assertEqual(producers, {
            "SvaAdbPairingService.kt", "BluetoothAssistStandbyService.kt",
            "JabraUsbButtonService.kt", "LamiVoiceInteractionService.kt", "ChatTimers.kt",
            "ScreenConversationService.kt", "HtmlBrowserPlayerService.kt",
            "LiteRtLmGpuBenchmarkService.kt", "CpuBackgroundIntegrationService.kt",
            "GenerationIntegrationTestService.kt", "LamiNeuralVoiceDiagnosticService.kt",
        })
        self.assertEqual(count, 15)

    def test_manifest_has_exclusive_default_and_unchanged_target(self):
        app = ET.parse(ROOT / "app/src/main/AndroidManifest.xml").getroot().find("application")
        launcher = "android.intent.category.LAUNCHER"
        def is_launcher(component):
            return any(category.get(ANDROID + "name") == launcher
                       for f in component.findall("intent-filter") for category in f.findall("category"))
        components = [c for c in app if c.tag in ("activity", "activity-alias") and is_launcher(c)]
        self.assertEqual(len(components), 2)
        aliases = {c.get(ANDROID + "name"): c for c in components}
        for name, enabled, icon in (("LauncherOfficial", "true", "@mipmap/ic_launcher"),
                                    ("LauncherOrigin", "false", "@mipmap/ic_launcher_origin")):
            c = aliases["io.github.ninbyo02.lami." + name]
            self.assertEqual(c.tag, "activity-alias")
            self.assertEqual(c.get(ANDROID + "enabled"), enabled)
            self.assertEqual(c.get(ANDROID + "exported"), "true")
            self.assertEqual(c.get(ANDROID + "targetActivity"), "io.github.ninbyo02.lami.MainActivity")
            self.assertEqual(c.get(ANDROID + "icon"), icon)
            self.assertEqual(c.get(ANDROID + "roundIcon"), icon + "_round")
        target = next(c for c in app.findall("activity") if c.get(ANDROID + "name") == "io.github.ninbyo02.lami.MainActivity")
        self.assertNotEqual(target.get(ANDROID + "enabled"), "false")
        self.assertEqual(target.get(ANDROID + "exported"), "true")
        self.assertEqual(app.get(ANDROID + "icon"), "@mipmap/ic_launcher")


if __name__ == "__main__":
    unittest.main()
