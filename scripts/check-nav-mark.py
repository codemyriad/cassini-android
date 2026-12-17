#!/usr/bin/env python3
"""Verify the approved launcher source and every density export Android draws."""
import hashlib
import json
import struct
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

# Mark -> (receipt, source SVG path, resource path template, pixel size per density).
MARKS = {
    'launcher': ('scripts/launcher-mark.json', 'scripts/launcher-mark.svg',
                 'ui/src/main/res/mipmap-{density}/ui_ic_launcher_foreground.png',
                 {'mdpi': (108, 108), 'hdpi': (162, 162), 'xhdpi': (216, 216), 'xxhdpi': (324, 324),
                  'xxxhdpi': (432, 432)}),
}


def check_mark(root, mark, receipt_path, source_path, template, wanted):
    receipt = json.loads((root / receipt_path).read_text())
    source = root / source_path
    if hashlib.sha256(source.read_bytes()).hexdigest() != receipt['source_sha256']:
        raise ValueError(f'{source.name} changed: regenerate the {mark} Android exports')
    images = receipt['images']
    if len(images) != len(wanted) or {row['density'] for row in images} != wanted.keys():
        raise ValueError(f'Missing {mark} mark density')
    for row in images:
        density = row['density']
        path = template.format(density=density)
        if row['path'] != path:
            raise ValueError(f'Unexpected {mark} mark path')
        raw = (root / path).read_bytes()
        if (not raw.startswith(b'\x89PNG\r\n\x1a\n') or len(raw) > 256_000
                or hashlib.sha256(raw).hexdigest() != row['sha256']
                or struct.unpack('>II', raw[16:24]) != wanted[density]):
            raise ValueError(f'{mark} mark export drifted: {density}')


def check(root):
    for mark, (receipt_path, source_path, template, wanted) in MARKS.items():
        check_mark(root, mark, receipt_path, source_path, template, wanted)


if __name__ == '__main__':
    check(ROOT)
