#!/usr/bin/env bash
# Branch-only execution of the three named Local cases before full qualification.
set -euo pipefail
source "$(dirname "$0")/instrumentation_result.sh"
out="$RUNNER_TEMP/interop/evidence"
pkg=io.github.gamesbyian.chunks
class="$pkg.LocalRenamedFileReviewInstrumentedTest"
raw="$out/instrumentation-local-file-layouts.txt"
test "$(timeout 5s adb shell getprop ro.kernel.qemu | tr -d '\r')" = 1
timeout 15s adb shell pm clear --user 0 "$pkg" >/dev/null
timeout --signal=TERM --kill-after=10s 4m adb shell am instrument --user 0 -w -r \
  -e class "$class" "$pkg.test/androidx.test.runner.AndroidJUnitRunner" > "$raw" 2>&1
junit="$out/TEST-local-file-layouts.xml"
python3 tools/parse_instrumentation_stream.py --raw "$raw" --junit "$junit"
instrumentation_passed "$raw" 3
python3 - "$junit" "$class" <<'PY'
import sys
from xml.etree import ElementTree

suite = ElementTree.parse(sys.argv[1]).getroot()
expected = {
    "chooseAnIndependentMultiFileMemberAndCompareItsEveryPieceFromTheProvider",
    "selectedRenamedFileIsCheckedAgainstItsStoppedJobWithoutRelinking",
    "sharedPieceUsesTheExplicitSiblingDocumentAndRejectsItsWrongBytes",
}
cases = suite.findall("testcase")
assert len(cases) == len(expected)
assert {case.attrib["name"] for case in cases} == expected
assert all(case.attrib["classname"] == sys.argv[2] and not len(case) for case in cases)
print("CHUNKS_LOCAL_FILE_LAYOUTS_DIAGNOSTIC: three exact passed Android cases")
PY
