#!/usr/bin/env python3
"""Checks the vendored nightly screenshot refresh (D-1138, D-1240) and this repository's wiring of it.

- .github/screenshot-refresh/{refresh_gate.py,apps.json} and .github/workflows/screenshot-refresh.yml are byte for byte
  the files SHA256SUMS lists, and SHA256SUMS is the one of the pinned cassini-ux commit (UPSTREAM below). Never edit
  the vendored copies: change them in cassini-ux (tools/screenshot-refresh), copy them again and bump the pin here.
- apps.json's entry for this repository refreshes ui/src/test/screenshots (the Roborazzi output folder of :ui) with
  an executable, committed scripts/screenshot-refresh.sh on one literal GitHub-hosted image, and the gate watches the
  script itself.
- The setup action exists, only restores the Gradle home, and fetches the native runtime the :ui tests build with.

Run from the repository root: python3 -I scripts/check-screenshot-refresh.py
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = 'codemyriad/cassini-android'
VENDOR = Path('.github/screenshot-refresh')
# Where each file that SHA256SUMS lists lives in this repository.
VENDORED = {
    'apps.json': VENDOR / 'apps.json',
    'refresh_gate.py': VENDOR / 'refresh_gate.py',
    'screenshot-refresh.yml': Path('.github/workflows/screenshot-refresh.yml'),
}
# cassini-ux tools/screenshot-refresh/SHA256SUMS at this commit (D-1138: close an obsolete refresh PR).
UPSTREAM = {
    'commit': '64e7eefe064d095df43fa8b242ece83b989c3784',
    'sha256sums': '2c5db952e6c99fb8b20f50cad5fe8f984a6a550b6cd7180bb5cc8dea445d41b6',
}
SHOTS = 'ui/src/test/screenshots'
COMMAND = 'scripts/screenshot-refresh.sh'
SETUP = Path('.github/actions/screenshot-refresh-setup/action.yml')
HOSTED_IMAGE = re.compile(r'^(?:ubuntu|macos|windows)-[0-9a-z.-]+$')


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def parse_sums(text: str) -> dict[str, str]:
    sums = {}
    for line in text.splitlines():
        match = re.fullmatch(r'([0-9a-f]{64})  ([A-Za-z0-9_.-]+)', line)
        if not match:
            raise ValueError(f'unexpected SHA256SUMS line {line!r}')
        sums[match.group(2)] = match.group(1)
    return sums


def pin_problems(root: Path) -> list[str]:
    sums_path = root / VENDOR / 'SHA256SUMS'
    if not sums_path.is_file():
        return [f'{VENDOR}/SHA256SUMS is missing']
    found = []
    if sha256(sums_path) != UPSTREAM['sha256sums']:
        found.append(f'{VENDOR}/SHA256SUMS is not the one of cassini-ux {UPSTREAM["commit"][:12]}; '
                     'bump UPSTREAM in scripts/check-screenshot-refresh.py when you vendor a new revision')
    try:
        sums = parse_sums(sums_path.read_text(encoding='utf-8'))
    except ValueError as error:
        return [*found, f'{VENDOR}/SHA256SUMS: {error}']
    if set(sums) != set(VENDORED):
        found.append(f'{VENDOR}/SHA256SUMS lists {sorted(sums)}, expected {sorted(VENDORED)}')
    for name, path in sorted(VENDORED.items()):
        if not (root / path).is_file():
            found.append(f'{path} is missing')
        elif name in sums and sha256(root / path) != sums[name]:
            found.append(f'{path} differs from the vendored SHA256SUMS: copy it again from cassini-ux, do not edit it')
    return found


def git_mode(root: Path, path: str) -> str | None:
    """The mode git records for a tracked file, or None outside a checkout or for an untracked file."""
    try:
        out = subprocess.run(['git', '-C', str(root), 'ls-files', '--stage', '--', path],
                             capture_output=True, text=True, check=True).stdout
    except (OSError, subprocess.CalledProcessError):
        return None
    return out.split()[0] if out.strip() else None


def wiring_problems(root: Path) -> list[str]:
    found = []
    try:
        apps = json.loads((root / VENDOR / 'apps.json').read_text(encoding='utf-8'))['apps']
    except (OSError, ValueError, KeyError) as error:
        return [f'cannot read {VENDOR}/apps.json: {error}']
    mine = [app for app in apps.values() if isinstance(app, dict) and app.get('repository') == REPOSITORY]
    if len(mine) != 1:
        return [f'{VENDOR}/apps.json has {len(mine)} entries for {REPOSITORY}, expected 1']
    app = mine[0]
    if app.get('shots') != [SHOTS]:
        found.append(f'apps.json shots is {app.get("shots")!r}, expected [{SHOTS!r}]')
    if app.get('command') != COMMAND:
        found.append(f'apps.json command is {app.get("command")!r}, expected {COMMAND!r}')
    if COMMAND not in app.get('ui', []):
        found.append(f'apps.json ui does not watch {COMMAND}, so a change to it would not refresh the screenshots')
    labels = app.get('runs_on')
    if not (isinstance(labels, list) and len(labels) == 1 and HOSTED_IMAGE.match(str(labels[0]))):
        found.append(f'apps.json runs_on must be one literal GitHub-hosted image, not {labels!r}')

    script = root / COMMAND
    if not script.is_file():
        found.append(f'{COMMAND} is missing')
    else:
        if not os.access(script, os.X_OK):
            found.append(f'{COMMAND} is not executable')
        mode = git_mode(root, COMMAND)
        if mode is not None and mode != '100755':
            found.append(f'{COMMAND} is committed with mode {mode}, expected 100755')
        text = script.read_text(encoding='utf-8')
        for needle in (':ui:compareRoborazziDebug :ui:recordRoborazziDebug', ':ui:verifyRoborazziDebug', SHOTS,
                       'set -euo pipefail'):
            if needle not in text:
                found.append(f'{COMMAND} does not contain {needle!r}')
        if re.search(r'(?m)^[^#\n]*:ui:verifyAndRecordRoborazziDebug\b', text):
            found.append(f'{COMMAND} must not run :ui:verifyAndRecordRoborazziDebug '
                         '(aborts multi-capture tests on the first changed golden)')

    gradle = root / 'ui/build.gradle.kts'
    if 'outputDir.set(file("src/test/screenshots"))' not in gradle.read_text(encoding='utf-8'):
        found.append(f'ui/build.gradle.kts no longer records the Roborazzi goldens into {SHOTS}')

    setup = root / SETUP
    if not setup.is_file():
        found.append(f'{SETUP} is missing')
    else:
        text = setup.read_text(encoding='utf-8')
        if 'using: composite' not in text:
            found.append(f'{SETUP} is not a composite action')
        if 'cache-read-only: true' not in text or re.search(r'actions/cache/save@|actions/cache@', text):
            found.append(f'{SETUP} may only restore caches: android.yml\'s main build writes them')
        if './scripts/setup.sh --prebuilt-only' not in text:
            found.append(f'{SETUP} does not fetch the pinned native runtime')
    return found


def problems(root: Path = ROOT) -> list[str]:
    return pin_problems(root) + wiring_problems(root)


if __name__ == '__main__':
    issues = problems()
    for issue in issues:
        print(issue, file=sys.stderr)
    sys.exit(1 if issues else 0)
