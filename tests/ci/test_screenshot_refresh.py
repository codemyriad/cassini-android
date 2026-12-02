"""The vendored nightly screenshot refresh (D-1138) and scripts/screenshot-refresh.sh, offline (D-1240).

The script runs here against a stand-in gradlew that plays the two Roborazzi passes, so no Android build is needed.
"""

import importlib.util
import json
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('refresh_check', ROOT / 'scripts/check-screenshot-refresh.py')
CHECK = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(CHECK)

SHOTS = 'ui/src/test/screenshots'

# Stands in for ./gradlew. FAKE_RECORD: what CompareAndRecord (:ui:compareRoborazziDebug :ui:recordRoborazziDebug)
# does (changed: rewrites light/a.png and adds light/new.png; multi_changed: models one test method capturing two
# changed goldens — adaptive/banner.png and adaptive/feedback.png — and updates both without aborting at the first;
# same: leaves every golden untouched; broken: real test/build failure, exits 1). If invoked with
# :ui:verifyAndRecordRoborazziDebug, multi_changed models Roborazzi's throw-on-first-diff behavior by updating only
# adaptive/banner.png and aborting before adaptive/feedback.png. FAKE_VERIFY: pass or fail. FAKE_EXPECT_NEW: optional
# comma-separated goldens that :ui:verifyRoborazziDebug requires to have been updated to 'new'. FAKE_GOLDENS: the
# comma-separated goldens the verify run reports in results-summary.json (absolute paths, as Roborazzi writes them).
# Every call is appended to gradlew.log.
FAKE_GRADLEW = textwrap.dedent('''\
    #!/usr/bin/env bash
    set -euo pipefail
    echo "$*" >> gradlew.log
    shots=ui/src/test/screenshots
    case "$*" in
    *:ui:verifyAndRecordRoborazziDebug*)
        case "$FAKE_RECORD" in
        changed) printf 'new' > "$shots/light/a.png"; printf 'added' > "$shots/light/new.png"; exit 1 ;;
        multi_changed)
            # Single test method aborts on the first changed capture; second capture never runs.
            mkdir -p "$shots/adaptive"
            printf 'new' > "$shots/adaptive/banner.png"
            exit 1 ;;
        same) exit 0 ;;
        *) exit 1 ;;
        esac ;;
    *:ui:compareRoborazziDebug*:ui:recordRoborazziDebug*|*:ui:recordRoborazziDebug*:ui:compareRoborazziDebug*)
        case "$FAKE_RECORD" in
        changed) printf 'new' > "$shots/light/a.png"; printf 'added' > "$shots/light/new.png"; exit 0 ;;
        multi_changed)
            # CompareAndRecord does not throw on a changed capture; both captures in the test method run.
            mkdir -p "$shots/adaptive"
            for capture in adaptive/banner.png adaptive/feedback.png; do
                printf 'new' > "$shots/$capture"
            done
            exit 0 ;;
        same) exit 0 ;;
        *) exit 1 ;;
        esac ;;
    *:ui:verifyRoborazziDebug*)
        [ "$FAKE_VERIFY" = pass ] || exit 1
        if [ -n "${FAKE_EXPECT_NEW:-}" ]; then
            IFS=, read -r -a expected <<< "$FAKE_EXPECT_NEW"
            for golden in "${expected[@]}"; do
                [ -f "$shots/$golden" ] && [ "$(cat "$shots/$golden")" = new ] || exit 1
            done
        fi
        mkdir -p ui/build/test-results/roborazzi/debug
        python3 - "$PWD" "$FAKE_GOLDENS" > ui/build/test-results/roborazzi/debug/results-summary.json <<'PY'
    import json, sys
    root, goldens = sys.argv[1], [g for g in sys.argv[2].split(',') if g]
    results = [{"golden_file_path": f"{root}/ui/src/test/screenshots/{g}", "type": "unchanged"} for g in goldens]
    print(json.dumps({"summary": {"total": len(results)}, "results": results}))
    PY
        ;;
    *) exit 2 ;;
    esac
''')


class VendoredPinTest(unittest.TestCase):
    def test_repository_passes(self):
        self.assertEqual([], CHECK.problems(ROOT))

    def copy(self) -> Path:
        tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmp)
        for path in [*CHECK.VENDORED.values(), CHECK.VENDOR / 'SHA256SUMS', Path(CHECK.COMMAND), CHECK.SETUP,
                     Path('ui/build.gradle.kts')]:
            (tmp / path).parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(ROOT / path, tmp / path)
        self.assertEqual([], CHECK.problems(tmp))
        return tmp

    def test_edited_vendored_file_is_rejected(self):
        for path in CHECK.VENDORED.values():
            with self.subTest(path=str(path)):
                tmp = self.copy()
                with open(tmp / path, 'a', encoding='utf-8') as stream:
                    stream.write('\n')
                issues = CHECK.problems(tmp)
                self.assertTrue(any(str(path) in issue and 'differs' in issue for issue in issues), issues)

    def test_resummed_edit_is_rejected_by_the_upstream_pin(self):
        tmp = self.copy()
        apps_path = tmp / CHECK.VENDOR / 'apps.json'
        apps_path.write_text(apps_path.read_text().replace('"ubuntu-24.04"', '"self-hosted"', 1))
        sums = tmp / CHECK.VENDOR / 'SHA256SUMS'
        lines = [f'{CHECK.sha256(apps_path)}  apps.json' if line.endswith('  apps.json') else line
                 for line in sums.read_text().splitlines()]
        sums.write_text('\n'.join(lines) + '\n')
        issues = CHECK.problems(tmp)
        self.assertTrue(any('not the one of cassini-ux' in issue for issue in issues), issues)
        self.assertFalse(any('differs' in issue for issue in issues), issues)

    def test_missing_script_or_setup_is_rejected(self):
        for path, needle in ((Path(CHECK.COMMAND), 'is missing'), (CHECK.SETUP, 'is missing')):
            with self.subTest(path=str(path)):
                tmp = self.copy()
                (tmp / path).unlink()
                self.assertTrue(any(str(path) in i and needle in i for i in CHECK.problems(tmp)))

    def test_non_executable_script_is_rejected(self):
        tmp = self.copy()
        (tmp / CHECK.COMMAND).chmod(0o644)
        self.assertIn(f'{CHECK.COMMAND} is not executable', CHECK.problems(tmp))

    def test_verify_and_record_script_is_rejected(self):
        tmp = self.copy()
        script = tmp / CHECK.COMMAND
        script.write_text(script.read_text().replace(
            ':ui:compareRoborazziDebug :ui:recordRoborazziDebug',
            ':ui:verifyAndRecordRoborazziDebug',
        ))
        issues = CHECK.problems(tmp)
        self.assertTrue(any('verifyAndRecordRoborazziDebug' in issue for issue in issues), issues)

    def test_setup_that_saves_a_cache_is_rejected(self):
        tmp = self.copy()
        with open(tmp / CHECK.SETUP, 'a', encoding='utf-8') as stream:
            stream.write('    - uses: actions/cache/save@0000000000000000000000000000000000000000\n')
        self.assertTrue(any('only restore caches' in issue for issue in CHECK.problems(tmp)))

    def test_vendored_workflow_runs_the_setup_action_and_the_command(self):
        workflow = (ROOT / CHECK.VENDORED['screenshot-refresh.yml']).read_text()
        self.assertIn('uses: ./.github/actions/screenshot-refresh-setup', workflow)
        self.assertIn('run: ./"$COMMAND"', workflow)
        apps = json.loads((ROOT / CHECK.VENDORED['apps.json']).read_text())['apps']
        android = next(app for app in apps.values() if app['repository'] == CHECK.REPOSITORY)
        self.assertEqual('scripts/screenshot-refresh.sh', android['command'])
        self.assertTrue((ROOT / android['command']).is_file())


class RefreshScriptTest(unittest.TestCase):
    def setUp(self):
        self.repo = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.repo)
        (self.repo / 'scripts').mkdir()
        for name in ('screenshot-refresh.sh', 'heavy-lock.sh'):
            shutil.copy2(ROOT / 'scripts' / name, self.repo / 'scripts' / name)
        gradlew = self.repo / 'gradlew'
        gradlew.write_text(FAKE_GRADLEW)
        gradlew.chmod(0o755)
        shots = self.repo / SHOTS
        for name in ('light/a.png', 'light/b.png', 'dark/a.png', 'dark/old.png', 'shots.json'):
            (shots / name).parent.mkdir(parents=True, exist_ok=True)
            (shots / name).write_text('old')

    def run_script(self, record, verify, goldens, cwd=None, expect_new=()):
        env = {**os.environ, 'FAKE_RECORD': record, 'FAKE_VERIFY': verify, 'FAKE_GOLDENS': ','.join(goldens),
               'FAKE_EXPECT_NEW': ','.join(expect_new), 'CASSINI_HEAVY_LOCK': 'off'}
        return subprocess.run([str(self.repo / 'scripts/screenshot-refresh.sh')], cwd=cwd or self.repo, env=env,
                              capture_output=True, text=True, timeout=60)

    def files(self):
        shots = self.repo / SHOTS
        return {str(p.relative_to(shots)): p.read_text() for p in shots.rglob('*') if p.is_file()}

    def test_changed_goldens_are_kept_and_obsolete_ones_deleted(self):
        done = self.run_script('changed', 'pass', ['light/a.png', 'light/b.png', 'light/new.png', 'dark/a.png'],
                               cwd=self.repo / 'ui',  # the script runs from the repository root itself
                               expect_new=['light/a.png'])
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual({'light/a.png': 'new', 'light/b.png': 'old', 'light/new.png': 'added',
                          'dark/a.png': 'old', 'shots.json': 'old'}, self.files())
        self.assertIn('deleted obsolete dark/old.png', done.stdout)
        calls = (self.repo / 'gradlew.log').read_text().splitlines()
        self.assertEqual(2, len(calls))
        self.assertTrue(calls[0].endswith(':ui:compareRoborazziDebug :ui:recordRoborazziDebug'), calls)
        self.assertTrue(calls[1].endswith(':ui:verifyRoborazziDebug'), calls)
        self.assertIn('--no-build-cache', calls[1])

    def test_two_changed_captures_in_one_test_method_both_update(self):
        shots = self.repo / SHOTS
        for name in ('adaptive/banner.png', 'adaptive/feedback.png'):
            (shots / name).parent.mkdir(parents=True, exist_ok=True)
            (shots / name).write_text('old')
        done = self.run_script(
            'multi_changed',
            'pass',
            ['light/a.png', 'light/b.png', 'dark/a.png', 'adaptive/banner.png', 'adaptive/feedback.png'],
            expect_new=['adaptive/banner.png', 'adaptive/feedback.png'],
        )
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual({
            'adaptive/banner.png': 'new',
            'adaptive/feedback.png': 'new',
            'light/a.png': 'old',
            'light/b.png': 'old',
            'dark/a.png': 'old',
            'shots.json': 'old',
        }, self.files())
        self.assertIn('deleted obsolete dark/old.png', done.stdout)
        calls = (self.repo / 'gradlew.log').read_text().splitlines()
        self.assertEqual(2, len(calls))
        self.assertTrue(calls[0].endswith(':ui:compareRoborazziDebug :ui:recordRoborazziDebug'), calls)
        self.assertTrue(calls[1].endswith(':ui:verifyRoborazziDebug'), calls)

    def test_unchanged_run_changes_nothing(self):
        done = self.run_script('same', 'pass', ['light/a.png', 'light/b.png', 'dark/a.png', 'dark/old.png'])
        self.assertEqual(0, done.returncode, done.stderr)
        self.assertEqual({name: 'old' for name in ('light/a.png', 'light/b.png', 'dark/a.png', 'dark/old.png',
                                                   'shots.json')}, self.files())

    def test_failed_record_fails_immediately_and_deletes_nothing(self):
        done = self.run_script('broken', 'pass', ['light/a.png'])
        self.assertNotEqual(0, done.returncode)
        self.assertIn('dark/old.png', self.files())
        calls = (self.repo / 'gradlew.log').read_text().splitlines()
        self.assertEqual(1, len(calls), calls)

    def test_failed_verify_fails_and_deletes_nothing(self):
        for record in ('changed', 'same'):
            with self.subTest(record=record):
                done = self.run_script(record, 'fail', ['light/a.png'])
                self.assertNotEqual(0, done.returncode)
                self.assertIn('dark/old.png', self.files())

    def test_stale_results_are_not_reused(self):
        results = self.repo / 'ui/build/test-results/roborazzi/debug'
        results.mkdir(parents=True)
        (results / 'results-summary.json').write_text(json.dumps({'results': [
            {'golden_file_path': str(self.repo / SHOTS / 'light/a.png')}]}))
        done = self.run_script('same', 'fail', [])
        self.assertNotEqual(0, done.returncode)
        self.assertEqual(5, len(self.files()))

    def test_results_without_goldens_delete_nothing(self):
        done = self.run_script('same', 'pass', [])
        self.assertNotEqual(0, done.returncode)
        self.assertIn('deleting nothing', done.stderr)
        self.assertEqual(5, len(self.files()))


if __name__ == '__main__':
    unittest.main()
