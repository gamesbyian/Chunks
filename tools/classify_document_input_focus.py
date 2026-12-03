#!/usr/bin/env python3
"""Path-free Android InputDispatcher evidence for a failed document handoff."""

import re
import sys
from pathlib import Path


LAST_ANR_HEADER = "Input Dispatcher State at time of last ANR:"


def classify(raw, package):
    # Android's InputDispatcher::dump appends a full copy of the dispatcher state
    # captured at the last ANR of any app. That copy repeats every field, so read
    # the current state only and report the ANR copy as a separate category.
    current, separator, last_anr = raw.partition(LAST_ANR_HEADER)
    result = classify_state(current, package)
    result["last_anr"] = "present" if separator else "absent"
    result["last_anr_application"] = (
        classify_state(last_anr, package)["application"] if separator else "none")
    return result


def classify_state(raw, package):
    def single(pattern, content=raw):
        hits = re.findall(pattern, content, re.MULTILINE)
        return hits[0] if len(hits) == 1 else None

    def endpoint(name):
        if not name:
            return "unknown"
        if package + ".test/" in name:
            return "external-sender"
        if package + "/" in name:
            return "chunks"
        folded = name.lower()
        if "launcher" in folded:
            return "launcher"
        if "latinime" in folded or "inputmethod" in folded:
            return "keyboard"
        if "com.android.systemui" in folded:
            return "system-ui"
        return "other"

    display = single(r"^ +FocusedDisplayId: (-?[0-9]+)\s*$")
    active_display = "unknown" if display is None else {
        "0": "default", "-1": "none",
    }.get(display, "non-default")

    def focus_on_display(label):
        sections = list(re.finditer(
            rf"^( +){label}:[ \t]*(<none>)?[ \t]*$", raw, re.MULTILINE))
        if len(sections) != 1 or display is None:
            return "unknown", "unknown"
        section = sections[0]
        if section.group(2):
            return "none", "none"
        rows = []
        indent = len(section.group(1))
        for line in raw[section.end() + 1:].splitlines():
            if len(line) - len(line.lstrip(" ")) <= indent:
                break
            if not line.lstrip().startswith(f"displayId={display},"):
                continue
            match = re.fullmatch(
                rf" +displayId={re.escape(display)}, name='(.*?)'(?: result='([A-Z_]*)')?"
                r"(?:, dispatchingTimeout=[0-9]+ms)?", line)
            if not match:
                return "unknown", "unknown"
            rows.append(match.groups())
        if len(rows) != 1:
            return ("none", "none") if not rows else ("unknown", "unknown")
        name, result = rows[0]
        return endpoint(name), result if result in {
            "OK", "NO_WINDOW", "NOT_FOCUSABLE", "NOT_VISIBLE",
        } else "unknown"

    window, _ = focus_on_display("FocusedWindows")
    application, _ = focus_on_display("FocusedApplications")
    requested_window, request_reason = focus_on_display("FocusRequests")
    return {
        "display": active_display,
        "dispatch_enabled": single(r"^ +DispatchEnabled: (true|false)\s*$") or "unknown",
        "dispatch_frozen": single(r"^ +DispatchFrozen: (true|false)\s*$") or "unknown",
        "window": window,
        "application": application,
        "requested_window": requested_window,
        "request_reason": request_reason,
    }


if __name__ == "__main__":
    with Path(sys.argv[1]).open(encoding="utf-8", errors="replace") as stream:
        raw = stream.read(4 * 1024 * 1024 + 1)
    result = classify(raw if len(raw) <= 4 * 1024 * 1024 else "", sys.argv[2])
    print("CHUNKS_DOCUMENT_INPUT_FOCUS: " + " ".join(f"{k}={v}" for k, v in result.items()))
