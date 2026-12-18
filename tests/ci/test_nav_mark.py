"""Verify the launcher exports and themed geometry without a renderer in CI."""
import importlib.util
import json
import tempfile
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('nav_mark', ROOT / 'scripts/check-nav-mark.py')
MARK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(MARK)


class NavMarkTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.receipts = ['scripts/launcher-mark.json']
        launcher = json.loads((ROOT / self.receipts[0]).read_text())
        self.paths = [*self.receipts, 'scripts/launcher-mark.svg', *[row['path'] for row in launcher['images']]]
        for name in self.paths:
            target = self.root / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes((ROOT / name).read_bytes())

    def test_exact_exports_pass(self):
        MARK.check(self.root)

    def test_source_and_every_export_reject_drift(self):
        for name in self.paths[len(self.receipts):]:
            with self.subTest(path=name):
                target = self.root / name
                original = target.read_bytes()
                target.write_bytes(original + b'changed')
                with self.assertRaises(ValueError):
                    MARK.check(self.root)
                target.write_bytes(original)

    def test_omitting_a_launcher_density_does_not_hide_it(self):
        launcher = json.loads((self.root / 'scripts/launcher-mark.json').read_text())
        launcher['images'].pop()
        (self.root / 'scripts/launcher-mark.json').write_text(json.dumps(launcher))
        with self.assertRaisesRegex(ValueError, 'launcher.*density'):
            MARK.check(self.root)

    def test_themed_launcher_matches_approved_foreground_geometry(self):
        svg = ET.parse(ROOT / 'scripts/launcher-mark.svg').getroot()
        vector = ET.parse(ROOT / 'ui/src/main/res/drawable/ui_ic_launcher_monochrome.xml').getroot()
        android = '{http://schemas.android.com/apk/res/android}'
        width = vector.attrib[android + 'viewportWidth']
        height = vector.attrib[android + 'viewportHeight']
        self.assertEqual(svg.get('viewBox'), f'0 0 {width} {height}')
        source, = svg
        themed, = vector
        x = themed.attrib[android + 'translateX']
        y = themed.attrib[android + 'translateY']
        scale = themed.attrib[android + 'scaleX']
        self.assertEqual(scale, themed.attrib[android + 'scaleY'])
        self.assertEqual(source.get('transform'), f'translate({x} {y}) scale({scale})')
        self.assertEqual([path.get('d') for path in source],
                         [path.get(android + 'pathData') for path in themed])
        for path in themed:
            self.assertEqual(source.get('stroke-width'), path.get(android + 'strokeWidth'))
            self.assertEqual(source.get('stroke-linecap'), path.get(android + 'strokeLineCap'))

    def test_launcher_foreground_is_the_full_adaptive_canvas(self):
        for density, (width, height) in MARK.MARKS['launcher'][3].items():
            with self.subTest(density=density):
                self.assertEqual(width, height)
                self.assertEqual(width * 160, 108 * {'mdpi': 160, 'hdpi': 240, 'xhdpi': 320, 'xxhdpi': 480,
                                                     'xxxhdpi': 640}[density])
