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

if __name__ == "__main__":
    unittest.main()
