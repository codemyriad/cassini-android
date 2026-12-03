"""Verify Gradle repository policies that prevent Maven Central HTTP 429 failures (D-1243, D-1249, D-1258).

GitHub-hosted runners share outbound IPs that hit HTTP 429 Too Many Requests on repo.maven.apache.org:
- D-1243: Declaring Google's Maven Central mirror before mavenCentral() avoids 429 transport failures while
  keeping mavenCentral() as a 404 fallback.
- D-1249: Scoping the local native/m2 repository with exclusiveContent for org.cassini.native ensures
  Gradle never queries remote repositories (e.g. mavenCentral) for local-only native artifacts.
- D-1258: Robolectric fetches its android-all runtime jars itself (repo1.maven.org by default), outside Gradle's
  repositories, so build.gradle.kts must pass robolectric.dependency.repo.url = the mirror to every Test task.
"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SETTINGS_PATH = ROOT / 'settings.gradle.kts'
BUILD_PATH = ROOT / 'build.gradle.kts'
ROBOLECTRIC_REPO_PROPERTY = 'robolectric.dependency.repo.url'
GOOGLE_MIRROR_URL = 'https://maven-central.storage-download.googleapis.com/maven2/'
NATIVE_M2_PATH = 'native/m2'
NATIVE_GROUP = 'org.cassini.native'
NATIVE_GROUP_FILTER_RE = re.compile(
    r'\b(?:'
    r'includeGroup\(\s*"org\.cassini\.native"\s*\)'
    r'|includeGroupAndSubgroups\(\s*"org\.cassini\.native"\s*\)'
    r'|includeGroupByRegex\(\s*"org\\\\\.cassini\\\\\.native(?:\.\*)?"\s*\)'
    r'|includeGroupByRegex\(\s*"""org\\\.cassini\\\.native(?:\.\*)?"""\s*\)'
    r')'
)


def _extract_blocks_with_spans(text: str, header: str) -> list[tuple[int, int, str]]:
    blocks: list[tuple[int, int, str]] = []
    pos = 0
    pattern = re.compile(rf'\b{re.escape(header)}\s*\{{')
    while True:
        match = pattern.search(text, pos)
        if not match:
            break
        depth = 0
        start = match.end() - 1
        found_end: int | None = None
        for idx in range(start, len(text)):
            ch = text[idx]
            if ch == '{':
                depth += 1
            elif ch == '}':
                depth -= 1
                if depth == 0:
                    found_end = idx
                    break
        if found_end is None:
            break
        blocks.append((match.start(), found_end + 1, text[start + 1:found_end]))
        pos = found_end + 1
    return blocks


def _extract_block(text: str, header: str) -> str | None:
    blocks = _extract_blocks_with_spans(text, header)
    return blocks[0][2] if blocks else None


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


def check_native_exclusive_content_policy(settings_text: str) -> list[str]:
    problems: list[str] = []
    clean = _strip_line_comments(settings_text)
    drm = _extract_block(clean, 'dependencyResolutionManagement')
    if drm is None:
        return ['dependencyResolutionManagement block is missing']
    repos = _extract_block(drm, 'repositories')
    if repos is None:
        return ['dependencyResolutionManagement.repositories block is missing']

    exclusive_blocks = _extract_blocks_with_spans(repos, 'exclusiveContent')
    native_uri_re = re.compile(rf'\buri\(\s*"{re.escape(NATIVE_M2_PATH)}"\s*\)')
    matched_exclusive = False
    for _, _, block in exclusive_blocks:
        for_repo = _extract_block(block, 'forRepository')
        repo_filter = _extract_block(block, 'filter')
        if for_repo is None or repo_filter is None:
            continue
        maven_blocks = _extract_blocks_with_spans(for_repo, 'maven')
        has_native_repo = any(native_uri_re.search(maven_body) for _, _, maven_body in maven_blocks)
        has_native_filter = NATIVE_GROUP_FILTER_RE.search(repo_filter) is not None
        if has_native_repo and has_native_filter:
            matched_exclusive = True
            break

    if not matched_exclusive:
        problems.append(
            f'dependencyResolutionManagement.repositories must isolate {NATIVE_GROUP} in an '
            f'exclusiveContent block backed by maven {{ url = uri("{NATIVE_M2_PATH}") }} '
            'so remote repositories (e.g. mavenCentral) are never queried for it'
        )

    outside_parts: list[str] = []
    cursor = 0
    for start, end, _ in exclusive_blocks:
        outside_parts.append(repos[cursor:start])
        cursor = end
    outside_parts.append(repos[cursor:])
    outside_exclusive = ''.join(outside_parts)
    if native_uri_re.search(outside_exclusive):
        problems.append(
            f'dependencyResolutionManagement.repositories declares {NATIVE_M2_PATH} outside '
            'exclusiveContent; keep it exclusively inside exclusiveContent'
        )
    return problems


def check_robolectric_mirror_policy(build_text: str) -> list[str]:
    """build.gradle.kts must set the Robolectric repo property to the mirror inside subprojects' Test config."""
    clean = _strip_line_comments(build_text)
    subprojects = _extract_block(clean, 'subprojects')
    if subprojects is None:
        return ['build.gradle.kts has no subprojects block configuring Test tasks']
    test_config = _extract_block(subprojects, 'tasks.withType<Test>().configureEach')
    if test_config is None:
        return ['subprojects does not configure tasks.withType<Test>().configureEach']
    match = re.search(
        rf'systemProperty\(\s*"{re.escape(ROBOLECTRIC_REPO_PROPERTY)}"\s*,\s*([^)]+?)\s*\)', test_config
    )
    if match is None:
        return [f'Test tasks do not set {ROBOLECTRIC_REPO_PROPERTY}; Robolectric would fetch from repo1.maven.org']
    value = match.group(1)
    if not value.startswith('"'):
        decl = re.search(rf'\bval\s+{re.escape(value)}\s*=\s*("[^"]*")', clean)
        if decl is None:
            return [f'{ROBOLECTRIC_REPO_PROPERTY} uses {value}, which is not a string val in build.gradle.kts']
        value = decl.group(1)
    if value.strip('"').rstrip('/') != GOOGLE_MIRROR_URL.rstrip('/'):
        return [f'{ROBOLECTRIC_REPO_PROPERTY} is {value}, not the Google Maven Central mirror ({GOOGLE_MIRROR_URL})']
    return []


class RobolectricMirrorPolicyTest(unittest.TestCase):
    def test_build_points_robolectric_at_google_mirror(self):
        text = BUILD_PATH.read_text(encoding='utf-8')
        self.assertEqual([], check_robolectric_mirror_policy(text))

    def test_missing_property_is_rejected(self):
        text = BUILD_PATH.read_text(encoding='utf-8').replace(ROBOLECTRIC_REPO_PROPERTY, 'robolectric.other')
        problems = check_robolectric_mirror_policy(text)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('do not set', problems[0])

    def test_commented_out_property_is_rejected(self):
        text = BUILD_PATH.read_text(encoding='utf-8').replace(
            f'systemProperty("{ROBOLECTRIC_REPO_PROPERTY}"', f'// systemProperty("{ROBOLECTRIC_REPO_PROPERTY}"'
        )
        problems = check_robolectric_mirror_policy(text)
        self.assertEqual(1, len(problems), problems)

    def test_maven_central_url_is_rejected(self):
        bad = '''
        subprojects {
            tasks.withType<Test>().configureEach {
                systemProperty("robolectric.dependency.repo.url", "https://repo1.maven.org/maven2")
            }
        }
        '''
        problems = check_robolectric_mirror_policy(bad)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('not the Google Maven Central mirror', problems[0])

    def test_literal_mirror_without_trailing_slash_is_accepted(self):
        good = '''
        subprojects {
            tasks.withType<Test>().configureEach {
                systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            }
        }
        '''
        self.assertEqual([], check_robolectric_mirror_policy(good))

    def test_property_outside_test_config_is_rejected(self):
        bad = '''
        val robolectricRepoUrl = "https://maven-central.storage-download.googleapis.com/maven2/"
        subprojects {
            tasks.withType<Test>().configureEach {
                environment("X", "y")
            }
        }
        System.setProperty("robolectric.dependency.repo.url", robolectricRepoUrl)
        '''
        problems = check_robolectric_mirror_policy(bad)
        self.assertEqual(1, len(problems), problems)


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


class NativeExclusiveContentPolicyTest(unittest.TestCase):
    def test_settings_isolates_org_cassini_native_in_exclusive_content(self):
        text = SETTINGS_PATH.read_text(encoding='utf-8')
        self.assertEqual([], check_native_exclusive_content_policy(text))

    def test_plain_maven_content_filter_without_exclusive_content_is_rejected(self):
        bad = '''
        dependencyResolutionManagement {
            repositories {
                google()
                maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
                mavenCentral()
                maven {
                    url = uri("native/m2")
                    content { includeGroup("org.cassini.native") }
                }
            }
        }
        '''
        problems = check_native_exclusive_content_policy(bad)
        self.assertTrue(any('exclusiveContent block' in p for p in problems), problems)
        self.assertTrue(any('outside exclusiveContent' in p for p in problems), problems)

    def test_missing_filter_for_org_cassini_native_is_rejected(self):
        bad = '''
        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
                exclusiveContent {
                    forRepository {
                        maven { url = uri("native/m2") }
                    }
                    filter {
                        includeGroup("com.example.other")
                    }
                }
            }
        }
        '''
        problems = check_native_exclusive_content_policy(bad)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('exclusiveContent block', problems[0])

    def test_missing_native_repo_in_exclusive_content_is_rejected(self):
        bad = '''
        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
                exclusiveContent {
                    forRepository {
                        maven { url = uri("other/m2") }
                    }
                    filter {
                        includeGroup("org.cassini.native")
                    }
                }
            }
        }
        '''
        problems = check_native_exclusive_content_policy(bad)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('exclusiveContent block', problems[0])

    def test_duplicate_non_exclusive_native_repo_is_rejected(self):
        bad = '''
        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
                maven { url = uri("native/m2") }
                exclusiveContent {
                    forRepository {
                        maven { url = uri("native/m2") }
                    }
                    filter {
                        includeGroup("org.cassini.native")
                    }
                }
            }
        }
        '''
        problems = check_native_exclusive_content_policy(bad)
        self.assertEqual(1, len(problems), problems)
        self.assertIn('outside exclusiveContent', problems[0])

    def test_regex_group_filter_in_exclusive_content_is_accepted(self):
        good = r'''
        dependencyResolutionManagement {
            repositories {
                google()
                mavenCentral()
                exclusiveContent {
                    forRepository {
                        maven { url = uri("native/m2") }
                    }
                    filter {
                        includeGroupByRegex("org\\.cassini\\.native.*")
                    }
                }
            }
        }
        '''
        self.assertEqual([], check_native_exclusive_content_policy(good))


if __name__ == '__main__':
    unittest.main()
