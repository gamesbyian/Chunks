#!/usr/bin/env python3
"""Validate the isolated 4.1.4 journey and retain its legacy progress stream."""

from pathlib import Path
import re
import sys

from tools.parse_instrumentation_stream import parse_stream, write_junit


def main(evidence: Path) -> None:
    raw = (evidence / "instrumentation-TRANSMISSION-positive.txt").read_text().splitlines()
    reported = (evidence / "stages-TRANSMISSION-positive.txt").read_text().splitlines()
    cases, stages = [], []
    # Each legacy progress bundle has exactly one allowlisted field and code 0.
    # Keep all other packets untouched for the strict parser.
    stage_prefix = "INSTRUMENTATION_STATUS: chunks_stage="
    previous = ""
    lines = iter(raw)
    for line in lines:
        if line.startswith(stage_prefix):
            if (not previous.startswith("INSTRUMENTATION_STATUS_CODE: ") or
                    not re.fullmatch(r"[a-z][a-z0-9-]{0,80}", line.removeprefix(stage_prefix)) or
                    next(lines, "") != "INSTRUMENTATION_STATUS_CODE: 0"):
                raise ValueError("Unexpected Transmission progress packet")
            stages.append(line)
        else:
            cases.append(line)
        previous = "INSTRUMENTATION_STATUS_CODE: 0" if line.startswith(stage_prefix) else line
    if not stages or stages != reported or len(stages) != len(set(stages)):
        raise ValueError("Transmission progress receipts do not agree")

    case, = parse_stream("\n".join(cases))
    if (case.classname != "io.github.gamesbyian.chunks.ProtocolClientInstalledJourneyTest" or
            case.method != "protocolClientConnectTransfersDetailsAddAndRemove" or case.outcome != "passed"):
        raise ValueError("The exact installed Transmission case did not pass")
    write_junit([case], evidence / "TEST-transmission-4.1.4-installed.xml")


if __name__ == "__main__":
    main(Path(sys.argv[1]))
