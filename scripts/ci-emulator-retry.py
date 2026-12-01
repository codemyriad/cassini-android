#!/usr/bin/env python3
"""Decide whether a failed first attempt of the emulator job gets its single retry (.github/workflows/android.yml).

  ci-emulator-retry.py classify <results-dir>   exit 0: retry on a new emulator; exit 1: the tests failed
  ci-emulator-retry.py diagnose <results-dir>   print the crash diagnostics of an aborted run (always exit 0)

<results-dir> is what scripts/ci-emulator-smoke.sh writes: instrumentation.txt (the device-smoke.sh output),
logcat.txt and crash-logcat.txt (`adb logcat -d -b crash`, saved when the script exits).

A retry is for the runner, not for the tests:
- before-tests: device-smoke.sh never printed the dry-run count, so the emulator or adb failed before any test ran;
- system-crash: the run ended with `INSTRUMENTATION_ABORTED: System has crashed.` (system_server died under the
  instrumentation) and no test had failed, errored or crashed the app process before that (D-1219, nightly run
  46563502384 on API 29).
Anything else after the dry-run count is a test failure and gets no retry. A crash that comes back on the new
emulator fails the job there.
"""
import argparse
import re
import sys
from pathlib import Path

DRY_RUN = re.compile(r'^Selected tests \(dry run\):', re.M)
SYSTEM_CRASH = 'INSTRUMENTATION_ABORTED: System has crashed.'
ABORTED = 'INSTRUMENTATION_ABORTED:'
# -1: a test errored; -2: a test failed. shortMsg= is the app process crashing (`Process crashed.`).
TEST_FAILURE = re.compile(r'^INSTRUMENTATION_STATUS_CODE: -(1|2)\b|FAILURES!!!|INSTRUMENTATION_FAILED|shortMsg=', re.M)
SYSTEM_SERVER = re.compile(r'FATAL EXCEPTION IN SYSTEM PROCESS|system_server|SystemServer|Watchdog')
CRASH_TAIL = 80
SYSTEM_SERVER_TAIL = 40


def read(path: Path) -> str:
    try:
        return path.read_text(encoding='utf-8', errors='replace')
    except OSError:
        return ''


def classify(report: str) -> str:
    """Return before-tests, system-crash or test-failure for a failed first attempt."""
    if not DRY_RUN.search(report):
        return 'before-tests'
    tests = DRY_RUN.split(report, maxsplit=1)[1]
    if SYSTEM_CRASH in tests and not TEST_FAILURE.search(tests):
        return 'system-crash'
    return 'test-failure'


def tail(lines: list[str], count: int) -> list[str]:
    return lines[-count:] if len(lines) > count else lines


def diagnostics(results: Path) -> list[str]:
    """Bounded crash-buffer and system_server lines, so an app crash and an emulator crash stay distinguishable."""
    out = []
    crash = read(results / 'crash-logcat.txt').splitlines()
    out.append(f'--- logcat -b crash (last {min(len(crash), CRASH_TAIL)} of {len(crash)} lines) ---')
    out.extend(tail(crash, CRASH_TAIL) or ['(empty or missing)'])
    server = [line for line in read(results / 'logcat.txt').splitlines() if SYSTEM_SERVER.search(line)]
    out.append(f'--- system_server lines of logcat (last {min(len(server), SYSTEM_SERVER_TAIL)} of {len(server)}) ---')
    out.extend(tail(server, SYSTEM_SERVER_TAIL) or ['(none)'])
    text = '\n'.join(crash)
    system = 'FATAL EXCEPTION IN SYSTEM PROCESS' in text
    app = re.search(r'Process: io\.codemyriad\.cassini\b', text) is not None
    out.append(f'System process fatal exception in the crash buffer: {"yes" if system else "no"}; '
               f'app process crash in the crash buffer: {"yes" if app else "no"}')
    return out


def print_diagnostics(results: Path, api: str) -> None:
    print(f'::group::Crash diagnostics (API {api})')
    print('\n'.join(diagnostics(results)))
    print('::endgroup::')


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument('command', choices=['classify', 'diagnose'])
    parser.add_argument('results', type=Path)
    parser.add_argument('--api', default='?')
    args = parser.parse_args(argv)
    report = read(args.results / 'instrumentation.txt')
    if args.command == 'diagnose':
        if ABORTED in report:
            print_diagnostics(args.results, args.api)
        return 0
    verdict = classify(report)
    if ABORTED in report:
        print_diagnostics(args.results, args.api)
    title = f'Device checks (API {args.api})'
    if verdict == 'before-tests':
        print(f'::warning title=Emulator retry (API {args.api})::The emulator or adb failed before the tests; '
              'the job runs the checks one more time.')
        return 0
    if verdict == 'system-crash':
        print(f'::warning title=Emulator retry (API {args.api})::The Android system crashed under the tests '
              f'({SYSTEM_CRASH}) before any test failed; the job runs the checks one more time on a new emulator.')
        return 0
    print(f'::error title={title}::The tests ran and failed; the job does not retry them.')
    return 1


if __name__ == '__main__':
    sys.exit(main())
