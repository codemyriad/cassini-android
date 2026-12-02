#!/usr/bin/env bash
# Regenerates the committed :ui screenshot goldens in ui/src/test/screenshots in place, for the nightly
# refresh-on-UI-change workflow (.github/workflows/screenshot-refresh.yml, vendored from cassini-ux, D-1138).
# The workflow runs it from the repository root on ubuntu-24.04 (Linux x86_64, where CI compares the goldens), after
# .github/actions/screenshot-refresh-setup; locally it needs what :ui:verifyRoborazziDebug needs (JDK 17, the
# Android SDK and the native runtime of scripts/setup.sh).
#
# 1. :ui:compareRoborazziDebug :ui:recordRoborazziDebug runs Roborazzi in CompareAndRecord mode: it compares each
#    capture against its committed golden and rewrites only goldens that differ by more than the tests' change
#    threshold (or are new), leaving unchanged goldens untouched (a plain record rewrites every PNG with sub-threshold
#    noise). Unlike :ui:verifyAndRecordRoborazziDebug, CompareAndRecord does not throw on a changed capture, so test
#    methods with multiple captures (such as Phase1RecordingAdaptiveScreenshotTest.adaptive) update every changed
#    golden in one pass. Any real build or test failure exits non-zero.
# 2. :ui:verifyRoborazziDebug must then pass, as ciTest does: strict verification of every golden, exiting non-zero on
#    any remaining mismatch or test failure.
# 3. PNGs under ui/src/test/screenshots that no capture of step 2 produced or compared are obsolete and are deleted.
#    shots.json is maintained by hand (docs/development.md, "Screenshot tests"); tests/pr_shots in the refresh PR's
#    CI flags a row that a new or deleted golden needs.
set -euo pipefail
# shellcheck source=scripts/heavy-lock.sh
. "$(dirname "$0")/heavy-lock.sh"
heavy_lock "$0" "$@"

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$root"

shots=ui/src/test/screenshots
results=ui/build/test-results/roborazzi
gradle=(./gradlew --no-daemon --no-build-cache -Pandroid.builder.sdkDownload=false)

if [ ! -d "$shots" ]; then
    echo "screenshot-refresh: $shots is missing" >&2
    exit 1
fi

# Step 1 records every changed or new golden without failing on per-capture diffs (CompareAndRecord mode).
"${gradle[@]}" :ui:compareRoborazziDebug :ui:recordRoborazziDebug

# Removing the previous results makes step 2 run its tests again instead of reusing an up-to-date result.
rm -rf "$results"
"${gradle[@]}" :ui:verifyRoborazziDebug

python3 -I - "$shots" "$results/debug/results-summary.json" <<'PY'
"""Delete the PNGs under the screenshot folder that no capture of the verify run produced or compared."""
import json
import os
import sys

shots, summary = (os.path.abspath(p) for p in sys.argv[1:3])
try:
    with open(summary, encoding="utf-8") as stream:
        results = json.load(stream)["results"]
except (OSError, ValueError, KeyError, TypeError) as error:
    sys.exit("screenshot-refresh: cannot read %s: %s" % (summary, error))
kept = set()
for result in results:
    golden = result.get("golden_file_path") if isinstance(result, dict) else None
    if not golden:
        sys.exit("screenshot-refresh: a result in %s has no golden_file_path" % summary)
    kept.add(os.path.realpath(golden))
inside = {path for path in kept if path.startswith(os.path.realpath(shots) + os.sep)}
if not inside:
    sys.exit("screenshot-refresh: %s lists no golden under %s; deleting nothing" % (summary, shots))
deleted = []
for folder, _, files in os.walk(shots):
    for name in files:
        path = os.path.join(folder, name)
        if name.endswith(".png") and os.path.realpath(path) not in kept:
            os.unlink(path)
            deleted.append(os.path.relpath(path, shots))
for name in sorted(deleted):
    print("screenshot-refresh: deleted obsolete %s" % name)
print("screenshot-refresh: %d goldens verified, %d obsolete deleted" % (len(inside), len(deleted)))
PY
