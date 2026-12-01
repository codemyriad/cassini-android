"""The single emulator retry: runner failures and system_server crashes retry, test failures do not (D-1219)."""

import contextlib
import importlib.util
import io
import re
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location('retry', ROOT / 'scripts/ci-emulator-retry.py')
RETRY = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RETRY)
WORKFLOW = (ROOT / '.github/workflows/android.yml').read_text()
SMOKE = (ROOT / 'scripts/ci-emulator-smoke.sh').read_text()

DRY = 'Selected tests (dry run): 50\n'
PASSED = """INSTRUMENTATION_STATUS: class=io.codemyriad.cassini.acceptance.ScreenshotFrameTest
INSTRUMENTATION_STATUS: current=17
INSTRUMENTATION_STATUS: test=aHardwareWindowWaitsForItsFrameCommit
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: class=io.codemyriad.cassini.acceptance.ScreenshotFrameTest
INSTRUMENTATION_STATUS: current=17
INSTRUMENTATION_STATUS: stream=.
INSTRUMENTATION_STATUS: test=aHardwareWindowWaitsForItsFrameCommit
INSTRUMENTATION_STATUS_CODE: 0
"""
STARTED = """INSTRUMENTATION_STATUS: class=io.codemyriad.cassini.background.PlaybackSessionTest
INSTRUMENTATION_STATUS: current=18
io.codemyriad.cassini.background.PlaybackSessionTest:
INSTRUMENTATION_STATUS: test=theSessionMirrorsThePlayerAndItsCommandsReachIt
INSTRUMENTATION_STATUS_CODE: 1
"""
# Nightly run 46563502384, job 142359149466 (API 29).
SYSTEM_CRASH = """onError: commandError=false message=INSTRUMENTATION_ABORTED: System has crashed.
INSTRUMENTATION_ABORTED: System has crashed.
Device tests failed; inspect the instrumentation output above.
"""
FAILED = """INSTRUMENTATION_STATUS: class=io.codemyriad.cassini.acceptance.ScreenshotFrameTest
INSTRUMENTATION_STATUS: stack=java.lang.AssertionError
INSTRUMENTATION_STATUS: test=aRootWithoutHardwareRenderingIsRejected
INSTRUMENTATION_STATUS_CODE: -2
"""
ERRORED = FAILED.replace('INSTRUMENTATION_STATUS_CODE: -2', 'INSTRUMENTATION_STATUS_CODE: -1')
APP_CRASH = """INSTRUMENTATION_RESULT: shortMsg=Process crashed.
INSTRUMENTATION_CODE: 0
Device tests failed; inspect the instrumentation output above.
"""
DRY_RUN_FAILED = 'INSTRUMENTATION_ABORTED: System has crashed.\nThe dry run of the selection failed.\n'


def run(command, files, api='29'):
    with tempfile.TemporaryDirectory() as directory:
        results = Path(directory)
        for name, text in files.items():
            (results / name).write_text(text, encoding='utf-8')
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            code = RETRY.main([command, str(results), '--api', api])
        return code, out.getvalue()


class Classify(unittest.TestCase):
    def test_a_system_crash_with_no_failed_test_retries(self):
        self.assertEqual(RETRY.classify(DRY + PASSED + STARTED + SYSTEM_CRASH), 'system-crash')

    def test_a_system_crash_after_a_failed_test_is_a_test_failure(self):
        self.assertEqual(RETRY.classify(DRY + FAILED + STARTED + SYSTEM_CRASH), 'test-failure')
        self.assertEqual(RETRY.classify(DRY + ERRORED + STARTED + SYSTEM_CRASH), 'test-failure')

    def test_an_app_process_crash_is_a_test_failure(self):
        self.assertEqual(RETRY.classify(DRY + PASSED + STARTED + APP_CRASH), 'test-failure')
        self.assertEqual(RETRY.classify(DRY + STARTED + APP_CRASH + SYSTEM_CRASH), 'test-failure')

    def test_a_failed_test_is_a_test_failure(self):
        self.assertEqual(RETRY.classify(DRY + PASSED + FAILED + 'FAILURES!!!\n'), 'test-failure')

    def test_another_abort_is_a_test_failure(self):
        self.assertEqual(RETRY.classify(DRY + STARTED + 'INSTRUMENTATION_ABORTED: User interrupted.\n'),
                         'test-failure')

    def test_no_dry_run_count_is_a_runner_failure(self):
        self.assertEqual(RETRY.classify(''), 'before-tests')
        self.assertEqual(RETRY.classify(DRY_RUN_FAILED), 'before-tests')

    def test_a_failed_count_check_after_the_dry_run_is_a_test_failure(self):
        report = DRY + 'The selection has 50 tests, but CASSINI_EXPECTED_TESTS is 49.\n'
        self.assertEqual(RETRY.classify(report), 'test-failure')


class Main(unittest.TestCase):
    def test_the_system_crash_retries_and_prints_bounded_crash_diagnostics(self):
        crash = ''.join(f'crash line {n}\n' for n in range(200))
        crash += 'E AndroidRuntime: *** FATAL EXCEPTION IN SYSTEM PROCESS: android.bg\n'
        logcat = ''.join(f'I system_server: line {n}\n' for n in range(100)) + 'I ActivityManager: unrelated\n'
        code, out = run('classify', {
            'instrumentation.txt': DRY + PASSED + STARTED + SYSTEM_CRASH,
            'crash-logcat.txt': crash,
            'logcat.txt': logcat,
        })
        self.assertEqual(code, 0)
        self.assertIn('::warning title=Emulator retry (API 29)::The Android system crashed', out)
        self.assertIn('::group::Crash diagnostics (API 29)', out)
        self.assertIn('last 80 of 201 lines', out)
        self.assertNotIn('crash line 120\n', out)
        self.assertIn('crash line 199\n', out)
        self.assertIn('last 40 of 100', out)
        self.assertNotIn('unrelated', out)
        self.assertIn('System process fatal exception in the crash buffer: yes; '
                      'app process crash in the crash buffer: no', out)
        self.assertLessEqual(len(out.splitlines()), 80 + 40 + 6)

    def test_an_app_crash_in_the_crash_buffer_is_reported(self):
        crash = ('E AndroidRuntime: FATAL EXCEPTION: main\n'
                 'E AndroidRuntime: Process: io.codemyriad.cassini.talk.debug, PID: 4242\n')
        code, out = run('classify', {'instrumentation.txt': DRY + STARTED + APP_CRASH + SYSTEM_CRASH,
                                     'crash-logcat.txt': crash})
        self.assertEqual(code, 1)
        self.assertIn('::error title=Device checks (API 29)::The tests ran and failed', out)
        self.assertIn('app process crash in the crash buffer: yes', out)
        self.assertIn('(none)', out)

    def test_a_test_failure_fails_without_diagnostics_noise(self):
        code, out = run('classify', {'instrumentation.txt': DRY + FAILED + 'FAILURES!!!\n'})
        self.assertEqual(code, 1)
        self.assertNotIn('::group::', out)

    def test_missing_results_retry_as_a_runner_failure(self):
        code, out = run('classify', {})
        self.assertEqual(code, 0)
        self.assertIn('failed before the tests', out)

    def test_diagnose_prints_only_for_an_aborted_run(self):
        code, out = run('diagnose', {'instrumentation.txt': DRY + STARTED + SYSTEM_CRASH})
        self.assertEqual((code, '::group::' in out), (0, True))
        code, out = run('diagnose', {'instrumentation.txt': DRY + FAILED})
        self.assertEqual((code, out), (0, ''))


class Wiring(unittest.TestCase):
    def test_the_workflow_classifies_the_first_attempt_with_the_script(self):
        step = re.search(r'- name: Keep the results of the first attempt\n(.*?)\n      - name:', WORKFLOW, re.S)
        self.assertIsNotNone(step)
        self.assertIn('python3 -I scripts/ci-emulator-retry.py classify .tools/emulator-results', step.group(1))
        self.assertNotIn('grep', step.group(1))
        self.assertIn("if: failure() && steps.second-attempt.outcome == 'failure'", WORKFLOW)
        self.assertIn('id: second-attempt', WORKFLOW)

    def test_the_smoke_script_saves_the_crash_buffer(self):
        self.assertIn('adb logcat -d -b crash > .tools/emulator-results/crash-logcat.txt', SMOKE)

    def test_the_dry_run_marker_matches_device_smoke(self):
        smoke = (ROOT / 'scripts/device-smoke.sh').read_text()
        self.assertIn("printf 'Selected tests (dry run): %s\\n'", smoke)
        self.assertTrue(RETRY.DRY_RUN.search('Selected tests (dry run): 3\n'))


if __name__ == '__main__':
    unittest.main()
