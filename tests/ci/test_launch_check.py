"""Replay the raw launch events through both the adb filter and the script's final checks."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[2] / "scripts" / "launch-check.sh"
APP = "io.codemyriad.zirmeto"
DEBUG = APP + ".debug"
SHORT = f"Fully drawn {APP}/.MainActivity: +1s550ms"
CRASH = f"Process: {APP}, PID: 421"

ADB = """#!/usr/bin/env python3
import os
import re
import sys

args = sys.argv[1:]
app = os.environ["APP"]
since = "1797466325.123456"
if args[:2] == ["install", "-r"] or args == ["shell", "am", "force-stop", app]:
    pass
elif args[:4] == ["shell", "log", "-p", "i"]:
    pass
elif args[:4] == ["logcat", "-d", "-b", "main"]:
    print(since, "launch marker")
elif args == ["shell", "am", "start", "-S", "-W", "-n", app + "/io.codemyriad.zirmeto.MainActivity"]:
    print("Status: ok")
elif args[:2] == ["logcat", "-b"]:
    assert args[args.index("-T") + 1] == since
    assert args[args.index("-m") + 1] == "1"
    pattern = args[args.index("-e") + 1]
    for event in os.environ["EVENTS"].splitlines():
        if re.search(pattern, event):
            print(event)
            break
elif args == ["logcat", "-d", "-b", "crash", "-T", since]:
    print(os.environ["CRASH_LOG"])
elif args == ["shell", "pidof", app]:
    print("421")
else:
    sys.exit("Unexpected adb command: " + repr(args))
"""


class LaunchCheckTest(unittest.TestCase):
    def launch(self, package, *events, crash_log=""):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            apk = root / "app.apk"
            apk.touch()
            aapt = root / "build-tools" / "36.0.0" / "aapt"
            aapt.parent.mkdir(parents=True)
            aapt.write_text("""#!/bin/sh
printf 'A: package="%s"\\n' "$APP"
""")
            aapt.chmod(0o755)
            adb = root / "adb"
            adb.write_text(ADB)
            adb.chmod(0o755)
            return subprocess.run(
                ["bash", str(SCRIPT), str(apk)], text=True, capture_output=True, timeout=10,
                env=dict(PATH=directory + os.pathsep + os.environ["PATH"], ANDROID_HOME=directory,
                         APP=package, EVENTS="\n".join(events), CRASH_LOG=crash_log),
            )

    def test_release_accepts_the_short_component_and_both_builds_accept_the_full_class(self):
        for app, event in [(APP, SHORT), (APP, f"Fully drawn {APP}/{APP}.MainActivity: +1s52ms"),
                           (DEBUG, f"Fully drawn {DEBUG}/{APP}.MainActivity: +2s492ms")]:
            with self.subTest(app=app, event=event):
                result = self.launch(app, event)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertIn(event, result.stdout)

    def test_logcat_does_not_stop_on_a_lookalike_before_the_real_event(self):
        lookalikes = ("earlier " + SHORT, SHORT.replace(APP, DEBUG), SHORT.replace(APP, APP.replace(".", "x")),
                      SHORT.replace(".MainActivity", "xMainActivity"), SHORT.replace("MainActivity", "MainActivityExtra"))
        self.assertNotEqual(0, self.launch(APP, *lookalikes).returncode)
        result = self.launch(APP, *lookalikes, SHORT)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn(SHORT, result.stdout.splitlines())

    def test_short_form_would_name_a_different_activity_for_debug(self):
        self.assertNotEqual(0, self.launch(DEBUG, SHORT.replace(APP, DEBUG)).returncode)

    def test_a_crash_before_or_after_the_draw_fails(self):
        before = self.launch(APP, CRASH, SHORT)
        self.assertNotEqual(0, before.returncode)
        self.assertIn("crashed before", before.stderr)
        after = self.launch(APP, SHORT, crash_log=CRASH)
        self.assertNotEqual(0, after.returncode)
        self.assertIn("crashed or exited after", after.stderr)
