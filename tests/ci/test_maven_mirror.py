"""Verify settings.gradle.kts routes Maven Central through Google's mirror before repo.maven.apache.org (D-1243).

GitHub-hosted runners share outbound IPs that hit HTTP 429 Too Many Requests on repo.maven.apache.org
(e.g. run 46897178436 failed resolving org.robolectric:nativeruntime-dist-compat during :data:testDebugUnitTest).
Declaring Google's Maven Central mirror before mavenCentral() avoids 429 transport failures while keeping
mavenCentral() as a 404 fallback.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SETTINGS_PATH = ROOT / 'settings.gradle.kts'
GOOGLE_MIRROR_URL = 'https://maven-central.storage-download.googleapis.com/maven2/'


def _extract_block(text: str, header: str) -> str | None:
    match = re.search(rf'\b{re.escape(header)}\s*\{{', text)
    if not match:
        return None
    depth = 0
    start = match.end() - 1
    for idx in range(start, len(text)):
        ch = text[idx]
        if ch == '{':
            depth += 1
        elif ch == '}':
            depth -= 1
            if depth == 0:
                return text[start + 1:idx]
    return None


def _strip_line_comments(text: str) -> str:
    lines = []
    for line in text.splitlines():
        in_string = False
        escaped = False
        cut = len(line)
        for idx, ch in enumerate(line):
            if escaped:
                escaped = False
            elif ch == '\\' and in_string:
                escaped = True
            elif ch == '"':
                in_string = not in_string
            elif not in_string and ch == '/' and idx + 1 < len(line) and line[idx + 1] == '/':
                cut = idx
                break
        lines.append(line[:cut])
    return '\n'.join(lines)


def check_maven_mirror_policy(settings_text: str) -> list[str]:
    problems: list[str] = []
    clean = _strip_line_comments(settings_text)
    for section in ('pluginManagement', 'dependencyResolutionManagement'):
        block = _extract_block(clean, section)
        if block is None:
            problems.append(f'{section} block is missing')
            continue
        repos = _extract_block(block, 'repositories')
        if repos is None:
            problems.append(f'{section}.repositories block is missing')
            continue
        mirror_pos = repos.find(GOOGLE_MIRROR_URL)
        central_pos = repos.find('mavenCentral()')
        if mirror_pos < 0:
            problems.append(f'{section}.repositories does not declare Google Maven Central mirror ({GOOGLE_MIRROR_URL})')
        if central_pos < 0:
            problems.append(f'{section}.repositories does not keep mavenCentral() fallback')
        if mirror_pos >= 0 and central_pos >= 0 and mirror_pos > central_pos:
            problems.append(
                f'{section}.repositories declares Google Maven Central mirror after mavenCentral(); '
                'HTTP 429 from repo.maven.apache.org aborts before falling back'
            )
    return problems


class MavenMirrorPolicyTest(unittest.TestCase):
    def test_settings_declares_google_mirror_before_maven_central(self):
        text = SETTINGS_PATH.read_text(encoding='utf-8')
        self.assertEqual([], check_maven_mirror_policy(text))

    def test_missing_mirror_is_rejected(self):
        text = SETTINGS_PATH.read_text(encoding='utf-8').replace(GOOGLE_MIRROR_URL, 'https://example.invalid/')
        problems = check_maven_mirror_policy(text)
        self.assertEqual(2, len(problems), problems)
        self.assertTrue(all('does not declare Google Maven Central mirror' in p for p in problems), problems)

    def test_mirror_after_maven_central_is_rejected(self):
        bad = '''
        pluginManagement {
            repositories {
                google()
                mavenCentral()
                maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
            }
        }
        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
                maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
            }
        }
        '''
        problems = check_maven_mirror_policy(bad)
        self.assertEqual(2, len(problems), problems)
        self.assertTrue(all('after mavenCentral()' in p for p in problems), problems)

    def test_missing_maven_central_fallback_is_rejected(self):
        text = SETTINGS_PATH.read_text(encoding='utf-8').replace('mavenCentral()', '')
        problems = check_maven_mirror_policy(text)
        self.assertEqual(2, len(problems), problems)
        self.assertTrue(all('does not keep mavenCentral() fallback' in p for p in problems), problems)


if __name__ == '__main__':
    unittest.main()
