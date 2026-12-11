"""Exercise the existing second-Add failure receipt filters, without Android."""
import re
import subprocess
import unittest
from pathlib import Path

SCRIPT = (Path(__file__).resolve().parents[1] /
          "tools/installed_second_add_media_consent.sh").read_text()


class SecondAddReceiptTest(unittest.TestCase):
    def test_place_preflight_refusal_is_not_silently_redacted(self):
        pattern = next(p for p in re.findall(r"grep -oE '([^']+)'", SCRIPT)
                       if "Controlled stopped Add was not observed:" in p)
        prefix = ("INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: "
                  "Controlled stopped Add was not observed: phase=REVIEWED ticket=false "
                  "native=MISSING submitVisible=true continuationVisible=false "
                  "reviewedSourceExact=true submitEnabled=true visibleReason=")
        wanted = prefix + "PLACE_PREFLIGHT_REFUSED"
        raw = "\n".join([wanted, wanted + " https://private.invalid/path",
                         prefix + "PRIVATE_PATH", prefix + "PLACE_REFUSED"]) + "\n"
        result = subprocess.run(["grep", "-oE", pattern], input=raw, text=True,
                                capture_output=True, check=True)
        self.assertEqual([wanted, prefix + "PLACE_REFUSED"], result.stdout.splitlines())

    def test_only_current_submit_fixed_place_codes_survive(self):
        marker = "CHUNKS_LOCAL_ADD_STAGE fixture-submit phase=phaseA_submitTwoSourcesAndRefreshInventory"
        detail = ("CHUNKS_LOCAL_ADD_STAGE place-root-detail "
                  "kind=PUBLIC_DOWNLOADS reason=SOURCE_IDENTITY_AFTER_WRITE")
        # Extract the actual shell's fixed-label AWK program, not a duplicate classifier.
        program = SCRIPT.split('awk -v marker="CHUNKS_LOCAL_ADD_STAGE fixture-submit phase=$method" \'', 1)[1]
        program = program.split("' <<< \"$trace\"", 1)[0]
        raw = "\n".join([marker, detail.replace("SOURCE_IDENTITY_AFTER_WRITE", "ROOT_UNAVAILABLE"),
                         marker, "CHUNKS_LOCAL_ADD_STAGE place-and-artwork-check", detail,
                         detail + " /private/path", detail.replace("PUBLIC_DOWNLOADS", "PRIVATE_PATH"),
                         detail.replace("SOURCE_IDENTITY_AFTER_WRITE", "SECRET"),
                         "CHUNKS_LOCAL_ADD_STAGE place-root-refused"]) + "\n"
        result = subprocess.run(["awk", "-v", "marker=" + marker, program], input=raw,
                                text=True, capture_output=True, check=True)
        self.assertEqual(["CHUNKS_LOCAL_ADD_STAGE place-and-artwork-check", detail,
                          "CHUNKS_LOCAL_ADD_STAGE place-root-refused"], result.stdout.splitlines())
