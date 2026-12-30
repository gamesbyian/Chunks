#!/usr/bin/env python3
"""Fail-closed AndroidJUnitRunner raw-status to JUnit adapter for a CI experiment.

Input must come from actual 'adb shell am instrument -w -r'. Only conventional
test identities and pass/fail/skip outcomes enter XML, never raw stack traces,
stdout, endpoints or environment values.
"""
from __future__ import annotations

import argparse
from collections import Counter, deque
from collections.abc import Callable
import hashlib
import re
import sys
from dataclasses import dataclass
from pathlib import Path
import xml.etree.ElementTree as ET

STATUS = "INSTRUMENTATION_STATUS: "
STATUS_CODE = "INSTRUMENTATION_STATUS_CODE: "
RESULT_CODE = "INSTRUMENTATION_CODE: "
OUTCOMES = {0: "passed", -1: "error", -2: "failed", -3: "skipped", -4: "skipped"}

DISCOVERY_COMPARISON_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG discovery-comparison roots=([0-3]|unavailable) cards=([0-3]|unavailable)"
    r" compare=([0-3]|unavailable) expanded=([0-3]|unavailable) next=([0-3]|unavailable)"
    r" ime=(true|false|unavailable)\Z"
)


def safe_discovery_comparison_log(lines) -> str | None:
    latest = None
    for line in lines:
        match = DISCOVERY_COMPARISON_LOG.search(line.rstrip("\r\n"))
        if match:
            latest = match[0]
    return latest


DISCOVERY_OPEN_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG (discovery-open-readiness stage=discovery-(open|reopen)"
    r" resumed=(true|false) focused=(true|false) roots=([0-3]|unavailable)"
    r" sources=([0-3]|unavailable) actions=([0-3]|unavailable) actionable=(true|false)"
    r"|discovery-next-readback ordinal=(true|false) title=(true|false) seeders=(true|false))\Z"
)


def safe_discovery_open_log(lines) -> str | None:
    latest = None
    for line in lines:
        match = DISCOVERY_OPEN_LOG.search(line.rstrip("\r\n"))
        if match:
            latest = match[0]
    return latest


COMPOSE_ACTION_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG compose-action phase=(lookup|reveal|refetch|dispatch|idle)"
    r" category=(assertion|illegal-state|timeout|not-idle|other)"
    r" (?:nodes=[0-3] enabled=(true|false) actionable=(true|false)"
    r"|nodes=unavailable enabled=unavailable actionable=unavailable)"
    r" dispatched=(true|false)( helperLine=([1-9][0-9]{0,6}|unavailable))?\Z"
)


def safe_compose_action_log(lines) -> list[str]:
    recent: deque[str] = deque(maxlen=6)
    for line in lines:
        match = COMPOSE_ACTION_LOG.search(line.rstrip("\r\n"))
        if match:
            recent.append(match[0])
    return list(recent)


STORAGE_CAP_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG storage-cap stage=(before-save draft=(true|false) ready=(true|false)"
    r"|after-save persisted=(true|false) refused=(true|false)"
    r"|rendered limit=(true|false) warning=(true|false))\Z"
)


def safe_storage_cap_log(lines) -> list[str]:
    recent: deque[str] = deque(maxlen=3)
    for line in lines:
        match = STORAGE_CAP_LOG.search(line.rstrip("\r\n"))
        if match:
            recent.append(match[0])
    return list(recent)


# Accept only the fixed disposable artwork fields even if logcat prefixes them.
ARTWORK_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG (artwork-toggle attempted=(true|false) callbacks=[0-3]"
    r"|artwork-toggle-ready focused=(true|false|unavailable)( sameActivity=(true|false|unavailable))?"
    r"|artwork-readback category=(timeout|assertion|illegal-state|other)"
    r" lifecycle=(DESTROYED|INITIALIZED|CREATED|STARTED|RESUMED|unavailable)"
    r" focused=(true|false|unavailable) optedOut=(true|false|unavailable)"
    r" nodes=([0-3]|unavailable) renderedOff=(true|false|unavailable)"
    r"|artwork-details lifecycle=(DESTROYED|INITIALIZED|CREATED|STARTED|RESUMED|unavailable)"
    r" snapshot=(true|false) matching=[0-3] actionable=[0-3] inRoot=([0-3]|unavailable)"
    r"|artwork-toggle-host mounts=[0-3] disposals=[0-3]"
    r" roots=([0-3]|unavailable) tagged=([0-3]|unavailable) labelled=([0-3]|unavailable)"
    r"( sameActivity=(true|false|unavailable))?"
    r"|artwork-details-host mounts=[0-3] disposals=[0-3]"
    r" roots=([0-3]|unavailable) choose=([0-3]|unavailable) edit=([0-3]|unavailable))\Z"
)


def safe_artwork_log(lines) -> list[str]:
    recent: deque[str] = deque(maxlen=8)
    for line in lines:
        match = ARTWORK_LOG.search(line.rstrip("\r\n"))
        if match:
            recent.append(match[0])
    return list(recent)


FOCUS_OWNER_FIELDS = (
    r" attached=(true|false|unavailable) focused=(true|false|unavailable)"
    r" otherFocused=([0-3]|unavailable) wm=(target|same-app|external|none|unavailable)"
    r" input=(target|same-app|external|none|unavailable)\Z"
)
CLIPBOARD_FOCUS_OWNER_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG clipboard-focus-owner case=(magnet|uri|information)" + FOCUS_OWNER_FIELDS
)
WATCHED_PICKER_FOCUS_OWNER_LOG = re.compile(
    r"CHUNKS_SAFE_DIAG watched-picker-focus-owner case=(review|revocation)"
    r" stage=(before-navigation|before-launch)"
    r" lifecycle=(DESTROYED|INITIALIZED|CREATED|STARTED|RESUMED|unavailable)" + FOCUS_OWNER_FIELDS
)


def safe_focus_owner_log(lines, pattern) -> list[str]:
    recent: deque[str] = deque(maxlen=4)
    for line in lines:
        match = pattern.search(line.rstrip("\r\n"))
        if match:
            recent.append(match[0])
    return list(recent)


def safe_clipboard_focus_owner_log(lines) -> list[str]:
    return safe_focus_owner_log(lines, CLIPBOARD_FOCUS_OWNER_LOG)


def safe_watched_picker_focus_owner_log(lines) -> list[str]:
    return safe_focus_owner_log(lines, WATCHED_PICKER_FOCUS_OWNER_LOG)


def interrupted_stream_witness(text: str) -> str:
    """Keep count and fixed platform categories when a structural receipt cannot be issued."""
    events: Counter[str] = Counter()
    terminators: Counter[str] = Counter()
    crash = False
    for line in text.splitlines():
        line = line.strip()
        if line.startswith(STATUS_CODE):
            code = line[len(STATUS_CODE):].strip()
            if code in ("1", "0", "-1", "-2", "-3", "-4"):
                events[code] += 1
            else:
                events["invalid"] += 1
        elif line.startswith(RESULT_CODE):
            code = line[len(RESULT_CODE):].strip()
            terminators["complete" if code == "-1" else
                        "rejected" if re.fullmatch(r"-?[0-9]{1,9}", code) else "invalid"] += 1
        elif line == "INSTRUMENTATION_RESULT: shortMsg=Process crashed.":
            crash = True
    total = terminators.total()
    eof = "missing" if total == 0 else "multiple" if total > 1 else next(iter(terminators))
    return (f"started={events['1']} passed={events['0']} errors={events['-1']} "
            f"failed={events['-2']} skipped={events['-3'] + events['-4']} "
            f"invalid_status={events['invalid']} terminator={eof} process_crash={str(crash).lower()}")


def failure_locations(text: str) -> list[str]:
    """Keep only bounded project source frames from failed status records.

    Exception messages, stdout, external frames and request values never enter
    this diagnostic. Original outcomes and structural JUnit remain unchanged.
    """
    frame = re.compile(
        r"\s*at (io\.github\.gamesbyian\.chunks\.[A-Za-z0-9_.$]{1,200}"
        r"\([A-Za-z0-9_]{1,100}\.kt:[1-9][0-9]{0,6}\))\s*")
    pending: list[str] = []
    result: list[str] = []
    in_stack = False
    for line in text.splitlines():
        if line.startswith(STATUS_CODE):
            if line[len(STATUS_CODE):].strip() in ("-1", "-2"):
                for location in pending:
                    if location not in result and len(result) < 16:
                        result.append(location)
            pending = []
            in_stack = False
        elif line.startswith(STATUS):
            in_stack = line.startswith(STATUS + "stack=")
        elif in_stack and len(pending) < 16:
            match = frame.fullmatch(line)
            if match and match[1] not in pending:
                pending.append(match[1])
    return result


# A deliberately narrow exception to the default stack-message redaction:
# one project-owned local fixture test reports only fixed Boolean/integer native
# state. Never forward arbitrary stack/error text or values from sources.
_SAFE_RECHECK_TEST = (
    "io.github.gamesbyian.chunks.LocalStoppedRecheckInstrumentedTest",
    "stoppedMagnetOverPartialDataVerifiesWhenMetadataArrives",
)
_RECHECK_FINGERPRINT = re.compile(
    r"^java\.lang\.AssertionError: stopped-magnet timeout: "
    r"handle=(true|false) metadata=(true|false|null) "
    r"stopped=(true|false|null) stopsAfterCheck=(true|false|null) "
    r"checking=(true|false) valid64KiBpieces=(-?[0-9]{1,12}) "
    r"peers=(-?[0-9]{1,12}) errorPresent=(true|false) "
    r"seedStarted=(true|false) seedPeers=(-?[0-9]{1,12})$"
)


def safe_stopped_magnet_failure(text: str) -> str | None:
    """Only emit verified, bounded condition flags for one failed fixture test.

    The raw instrumentation stream may contain passkeys and private paths. Do
    not copy arbitrary exception text, stdout, source names or Android frames.
    """
    fields: dict[str, str] = {}
    stack: str | None = None
    for line in text.splitlines():
        if line.startswith(STATUS):
            value = line[len(STATUS):]
            if value.startswith("class="):
                fields["class"] = value[len("class="):]
            elif value.startswith("test="):
                fields["test"] = value[len("test="):]
            elif value.startswith("stack="):
                stack = value[len("stack="):]
        elif line.startswith(STATUS_CODE):
            if (line[len(STATUS_CODE):].strip() == "-2" and
                    (fields.get("class"), fields.get("test")) == _SAFE_RECHECK_TEST and
                    stack is not None):
                match = _RECHECK_FINGERPRINT.fullmatch(stack)
                if match:
                    keys = ("handle", "metadata", "stopped", "stopsAfterCheck",
                            "checking", "valid64KiBpieces", "peers", "errorPresent",
                            "seedStarted", "seedPeers")
                    return " ".join(f"{key}={value}" for key, value in zip(keys, match.groups()))
            fields = {}
            stack = None
    return None


# Only app-owned installed Open With fixtures may emit this fixed Boolean
# fingerprint. No arbitrary exception, URI, filename or tracker value passes.
_SAFE_OPENWITH_TESTS = {
    ("io.github.gamesbyian.chunks.InstalledOpenWithHandoffInstrumentedTest",
     "installedSecondOpenWithReentersSameTaskAndQueuesSourceWithoutSubmitting"),
    ("io.github.gamesbyian.chunks.InstalledOpenWithHandoffInstrumentedTest",
     "installedSecondOpenWithReturnsToExistingChunksAndOffersAnExplicitSourceChoice"),
    ("io.github.gamesbyian.chunks.InstalledOpenWithHandoffInstrumentedTest",
     "installedGenericBinaryOpenWithKeepsUnsubmittedReviewAcrossBackgroundAndRecreation"),
}
_OPENWITH_FINGERPRINT = re.compile(
    r"^java\.lang\.AssertionError: openwith second-source timeout: "
    r"intent=(true|false) queued=(true|false) reviewed=(true|false) "
    r"choice=(true|false) finishing=(true|false)$"
)


_OPENWITH_STAGE_FINGERPRINT = re.compile(
    r"^java\.lang\.AssertionError: openwith staged failure: "
    r"stage=(fixture|launch|initial-review|owner|second-source|second-intent|"
    r"delivery|choice|final|explicit-finish|cleanup) "
    r"kind=(timeout|assertion|security|state|other)$"
)


def safe_openwith_failure(text: str) -> str | None:
    fields: dict[str, str] = {}
    stack: str | None = None
    for line in text.splitlines():
        if line.startswith(STATUS):
            value = line[len(STATUS):]
            if value.startswith("class="):
                fields["class"] = value[len("class="):]
            elif value.startswith("test="):
                fields["test"] = value[len("test="):]
            elif value.startswith("stack="):
                stack = value[len("stack="):]
        elif line.startswith(STATUS_CODE):
            if (line[len(STATUS_CODE):].strip() == "-2" and
                    (fields.get("class"), fields.get("test")) in _SAFE_OPENWITH_TESTS and
                    stack is not None):
                match = _OPENWITH_FINGERPRINT.fullmatch(stack)
                if match:
                    keys = ("intent", "queued", "reviewed", "choice", "finishing")
                    return " ".join(f"{key}={value}" for key, value in zip(keys, match.groups()))
                stage = _OPENWITH_STAGE_FINGERPRINT.fullmatch(stack)
                if stage:
                    return "stage=" + stage[1] + " kind=" + stage[2]
            fields = {}
            stack = None
    return None


# This installed controlled-HTTPS case uses only fixed booleans and the
# recognizer's bounded enum, never names, requests, tracker URLs or hashes.
# Retain the original test failure. This is diagnostic, not acceptance.
_SAFE_MEDIA_FIRST_TEST = (
    "io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest",
    "phaseA_submitTwoSourcesAndRefreshInventory",
)
_MEDIA_FIRST_FINGERPRINT = re.compile(
    r"^java\.lang\.AssertionError: Controlled first metadata request absent: "
    r"sourceFetched=(true|false) online=(true|false) "
    r"metered=(true|false) powerSaver=(true|false) "
    r"onlineConsent=(true|false) automatic=(true|false) "
    r"showArtwork=(true|false) downloadArtwork=(true|false) "
    r"tvmazeEnabled=(true|false) localTransferPresent=(true|false) "
    r"kind=([A-Z][A-Z0-9_]{0,39})$"
)


def safe_media_first_positive_failure(text: str) -> str | None:
    """Only expose a bounded diagnostic if the entire stack is syntax-safe.

    Android instrumentation prints the throwable's first line under stack=,
    then prints its frames as raw continuation lines. Reject unexpected lines
    rather than silently treating the first line as the entire assertion.
    """
    fields: dict[str, str] = {}
    stack: str | None = None
    stack_continuation = False
    unsafe_suffix = False
    java_frame = re.compile(
        r"^[ \\t]+at [A-Za-z_$][A-Za-z0-9_.$]{0,239}"
        r"\\([A-Za-z0-9_.$<>-]{1,140}(?::[0-9]{1,7})?\\)$"
    )
    omitted_frames = re.compile(r"^[ \\t]*\\.\\.\\. [1-9][0-9]{0,3} more$")
    for line in text.splitlines():
        if line.startswith(STATUS):
            value = line[len(STATUS):]
            stack_continuation = False
            if value.startswith("class="):
                fields["class"] = value[len("class="):]
            elif value.startswith("test="):
                fields["test"] = value[len("test="):]
            elif value.startswith("stack="):
                stack = value[len("stack="):]
                stack_continuation = True
        elif line.startswith(STATUS_CODE):
            if (line[len(STATUS_CODE):].strip() == "-2" and
                    (fields.get("class"), fields.get("test")) == _SAFE_MEDIA_FIRST_TEST and
                    stack is not None and not unsafe_suffix):
                match = _MEDIA_FIRST_FINGERPRINT.fullmatch(stack)
                if match:
                    keys = ("sourceFetched", "online", "metered", "powerSaver",
                            "onlineConsent", "automatic", "showArtwork",
                            "downloadArtwork", "tvmazeEnabled", "localTransferPresent", "kind")
                    return " ".join(f"{key}={value}" for key, value in zip(keys, match.groups()))
            fields = {}
            stack = None
            stack_continuation = False
            unsafe_suffix = False
        elif stack_continuation and not (
                java_frame.fullmatch(line) or omitted_frames.fullmatch(line)):
            unsafe_suffix = True
    return None


# The controlled HTTPS second-Add fixture may fail *before* metadata is
# reviewed. Only local fixture counts and exact Boolean UI-state witnesses are
# allowed into CI. Untrusted stack messages remain redacted in full.
_MEDIA_REVIEW_FAILURE_TESTS = {
    ("io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest",
     "phaseA_submitTwoSourcesAndRefreshInventory"),
    ("io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest",
     "phaseB_restoredExclusionAndFreshPositiveControl"),
    ("io.github.gamesbyian.chunks.InstalledSecondAddMediaConsentInstrumentedTest",
     "sharedSignedLinkWaitsForReplacementAndExplicitFetch"),
}
_MEDIA_REVIEW_FINGERPRINT = re.compile(
    r"^java\.lang\.AssertionError: Controlled HTTPS review was not retained: "
    r"fixtureSourceRequests=(unavailable|0|[1-9][0-9]{0,3}) "
    r"ownerHasAnyReviewedTorrent=(true|false|unavailable) "
    r"addFooterVisible=(true|false|unavailable) "
    r"sourceFieldVisible=(true|false|unavailable) "
    r"intakeProblem=(NONE|UNAVAILABLE|NO_HOST|LOCAL_NETWORK|OFFLINE|TIMEOUT|"
    r"REFUSED|NOT_FOUND|NOT_TORRENT|UNEXPECTED|BUSY|DOWNGRADE|WEB_PAGE|TOO_LARGE)$"
)


def _safe_timeout_signature(
    text: str, tests: set[tuple[str, str]], signature: re.Pattern[str], timeout_ms: int,
    diagnostic_line: Callable[[re.Match[str]], str] | None = None,
    *, multiline_signature: bool = False,
) -> re.Match[str] | None:
    """Match only a named test's exact assertion and allowlisted Java continuation."""
    fields: dict[str, str] = {}
    stack: str | None = None
    stack_continuation = False
    stack_untrusted_suffix = False
    diagnostic_seen = False
    # Android puts Java stack frames on separate raw lines after its initial
    # INSTRUMENTATION_STATUS: stack= assertion. Do not silently ignore an
    # arbitrary second line (including a URL, tracker token or injected text).
    # Recognize syntax only; never print the stack frame or captured contents.
    java_frame = re.compile(
        r"^[ \t]+at [A-Za-z_$][A-Za-z0-9_.$]{0,239}"
        r"\([A-Za-z0-9_.$<>-]{1,140}(?::[0-9]{1,7})?\)$"
    )
    # Java prints an explicit, stable cause for a Compose wait timeout.
    # Accept only that class and fixed duration sentence, never an arbitrary
    # cause message (which may contain user values or a source URL).
    timeout_cause = re.compile(
        r"^Caused by: androidx\.compose\.ui\.test\.ComposeTimeoutException"
        rf"(?:: Condition still not satisfied after {timeout_ms} ms)?$"
    )
    omitted_frames = re.compile(r"^[ \t]*\.\.\. [1-9][0-9]{0,3} more$")
    for line in text.splitlines():
        if line.startswith(STATUS):
            value = line[len(STATUS):]
            stack_continuation = False
            if value.startswith("class="):
                fields["class"] = value[len("class="):]
            elif value.startswith("test="):
                fields["test"] = value[len("test="):]
            elif value.startswith("stack="):
                stack = value[len("stack="):]
                stack_continuation = True
        elif line.startswith(STATUS_CODE):
            if (line[len(STATUS_CODE):].strip() == "-2" and
                    (fields.get("class"), fields.get("test")) in tests and
                    stack is not None and not stack_untrusted_suffix):
                match = signature.fullmatch(stack)
                if match:
                    return match
            fields = {}
            stack = None
            stack_continuation = False
            stack_untrusted_suffix = False
            diagnostic_seen = False
        elif stack_continuation:
            if multiline_signature and not diagnostic_seen:
                diagnostic_seen = True
                combined = (stack or "") + "\n" + line
                if signature.fullmatch(combined) is not None:
                    stack = combined
                    continue
                stack_untrusted_suffix = True
            if (java_frame.fullmatch(line) or timeout_cause.fullmatch(line) or
                    omitted_frames.fullmatch(line)):
                continue
            # A test may repeat exactly the already matched, fixed fields for
            # Gradle JUnit diagnostics. No generic marker or arbitrary value is
            # accepted, and inconsistent or repeated lines invalidate the match.
            match = signature.fullmatch(stack or "")
            if (diagnostic_line is not None and not diagnostic_seen and
                    match is not None and line == diagnostic_line(match)):
                diagnostic_seen = True
            else:
                stack_untrusted_suffix = True
    return None


def safe_media_review_failure(text: str) -> str | None:
    """One bounded failure-only fingerprint; no source URL, hash or stack."""
    match = _safe_timeout_signature(text, _MEDIA_REVIEW_FAILURE_TESTS,
                                    _MEDIA_REVIEW_FINGERPRINT, 30_000)
    if match is None:
        return None
    names = ("fixtureSourceRequests", "ownerHasAnyReviewedTorrent",
             "addFooterVisible", "sourceFieldVisible", "intakeProblem")
    return " ".join(f"{key}={value}" for key, value in zip(names, match.groups()))


_IME_FOCUS_TESTS = {
    ("io.github.gamesbyian.chunks.FooterImeInstalledInstrumentedTest",
     "footerRemainsAvailableThroughSoftKeyboardAndAfterSearchKey"),
}
_IME_FOCUS_FINGERPRINT = re.compile(
    r"java\.lang\.AssertionError: Installed keyboard journey did not acquire Chunks window focus; "
    r"foregroundIsChunks=(true|false|unavailable); "
    r"externalLauncherAnrVisible=(true|false|unavailable); "
    r"externalLauncherWaitClicked=(true|false)\. No input or transfer write was attempted\."
)


def safe_ime_focus_failure(text: str) -> str | None:
    """Expose foreground and exact external ANR witnesses without dumping Android windows."""
    def diagnostic_line(match: re.Match[str]) -> str:
        foreground, launcher, clicked = match.groups()
        return (f"CHUNKS_SAFE_DIAG ime-focus foregroundIsChunks={foreground} "
                f"launcherAnr={launcher} waitClicked={clicked}")

    match = _safe_timeout_signature(text, _IME_FOCUS_TESTS, _IME_FOCUS_FINGERPRINT, 15_000,
                                    diagnostic_line)
    if match is None:
        return None
    names = ("foregroundIsChunks", "externalLauncherAnrVisible", "externalLauncherWaitClicked")
    return " ".join(f"{key}={value}" for key, value in zip(names, match.groups()))


_CLIPBOARD_FOCUS_TESTS = {
    ("io.github.gamesbyian.chunks.ClipboardUriIntakeInstrumentedTest",
     "singleCopiedUriPrefillsButAmbiguousOrUnrelatedUrisNeverDo"),
}
_CLIPBOARD_FOCUS_FINGERPRINT = re.compile(
    r"java\.lang\.AssertionError: Installed clipboard journey did not acquire Chunks window focus; "
    r"targetFocused=(true|false|unavailable); "
    r"targetPackageForeground=(true|false|unavailable); "
    r"pixelLauncherAnr=(true|false|unavailable); "
    r"targetAnr=(true|false|unavailable); "
    r"launcherAnrDismissed=(true|false)\. No clipboard read or transfer write was attempted\."
)
_CLIPBOARD_READ_FOCUS_FINGERPRINT = re.compile(
    r"java\.lang\.AssertionError: Clipboard fixture (?P<fixture>[1-9]): "
    r"Activity did not regain window focus within 5 s\.\n"
    r"CHUNKS_SAFE_DIAG clipboard-read-focus fixture=(?P=fixture) "
    r"focus=(?P<focus>none|test-activity|clipboard-overlay|systemui|launcher|other|unavailable)"
)


def safe_clipboard_focus_failure(text: str) -> str | None:
    names = ("targetFocused", "targetPackageForeground", "pixelLauncherAnr",
             "targetAnr", "launcherAnrDismissed")

    def fields(match: re.Match[str]) -> str:
        return " ".join(f"{key}={value}" for key, value in zip(names, match.groups()))

    match = _safe_timeout_signature(
        text, _CLIPBOARD_FOCUS_TESTS, _CLIPBOARD_FOCUS_FINGERPRINT, 30_000,
        lambda m: "CHUNKS_SAFE_DIAG clipboard-focus " + fields(m))
    return fields(match) if match is not None else None


def safe_clipboard_read_focus_failure(text: str) -> str | None:
    """Retain the bounded fixture ordinal and window kind, never the window name."""
    match = _safe_timeout_signature(
        text, _CLIPBOARD_FOCUS_TESTS, _CLIPBOARD_READ_FOCUS_FINGERPRINT, 5_000,
        multiline_signature=True)
    if match is None:
        return None
    return f"fixture={match['fixture']} focus={match['focus']}"


def focus_diagnostics(text: str) -> dict[tuple[str, str], str]:
    """Only exact, allowlisted focus diagnostics may survive into JUnit."""
    found = {}
    for identities, label, fingerprint in (
            (_IME_FOCUS_TESTS, "ime-focus", safe_ime_focus_failure(text)),
            (_CLIPBOARD_FOCUS_TESTS, "clipboard-focus", safe_clipboard_focus_failure(text)),
            (_CLIPBOARD_FOCUS_TESTS, "clipboard-read-focus", safe_clipboard_read_focus_failure(text))):
        if fingerprint is not None:
            for identity in identities:
                found[identity] = "CHUNKS_SAFE_DIAG " + label + " " + fingerprint
    return found


@dataclass(frozen=True)
class TestResult:
    classname: str
    method: str
    outcome: str


@dataclass(frozen=True)
class _StatusEvents:
    started: set[tuple[str, str]]
    finished: dict[tuple[str, str], TestResult]
    announced: set[int]
    finals: list[int]
    pending_status: bool


def _read_status_events(text: str, *, strict: bool, serial_diagnostic: bool = False) -> _StatusEvents:
    fields: dict[str, str] = {}
    started: set[tuple[str, str]] = set()
    finished: dict[tuple[str, str], TestResult] = {}
    announced: set[int] = set()
    finals: list[int] = []
    pending_status = False
    active: tuple[str, str] | None = None
    for line in text.splitlines():
        line = line.strip()
        if serial_diagnostic and any(line == prefix.rstrip() for prefix in (STATUS, STATUS_CODE, RESULT_CODE)):
            raise ValueError("Truncated instrumentation status or result")
        if strict and (line == "INSTRUMENTATION_RESULT: shortMsg=Process crashed." or
                       (finals and line.startswith((STATUS, STATUS_CODE, RESULT_CODE)))):
            raise ValueError("Instrumentation did not terminate cleanly")
        if line.startswith(STATUS):
            pending_status = True
            value = line[len(STATUS):]
            if "=" in value:
                key, content = value.split("=", 1)
                if key in ("class", "test", "numtests"):
                    if strict and key in fields:
                        raise ValueError("Duplicate instrumentation identity or count field")
                    fields[key] = content.strip()
            continue
        if line.startswith(RESULT_CODE):
            if strict and (pending_status or not finished or started - finished.keys()):
                raise ValueError("Instrumentation terminated before the final completed event")
            try:
                finals.append(int(line[len(RESULT_CODE):].strip()))
            except ValueError as exc:
                raise ValueError("Invalid instrumentation terminator") from exc
            continue
        if not line.startswith(STATUS_CODE):
            continue
        try:
            code = int(line[len(STATUS_CODE):].strip())
        except ValueError as exc:
            raise ValueError("Invalid instrumentation status code") from exc
        if "numtests" in fields:
            try:
                announced.add(int(fields["numtests"]))
            except ValueError as exc:
                raise ValueError("Invalid declared test count") from exc
        ident = (fields.get("class"), fields.get("test"))
        if not all(ident) or code not in (1, *OUTCOMES):
            raise ValueError("Unrecognized or unidentifiable Android test status")
        if serial_diagnostic:
            if code == 1:
                if active is not None or "numtests" not in fields:
                    raise ValueError("Ambiguous or incomplete serial instrumentation start")
                active = ident
            else:
                if active != ident and not (active is None and code == -3):
                    raise ValueError("Out-of-order serial instrumentation outcome")
                active = None
        if code == 1:
            if ident in started or ident in finished:
                raise ValueError("Repeated test start")
            started.add(ident)
        else:
            if ident in finished:
                raise ValueError("Duplicated completed testcase")
            if ident not in started and code != -3:
                raise ValueError("Test completion without start")
            finished[ident] = TestResult(ident[0], ident[1], OUTCOMES[code])
        fields = {}
        pending_status = False
    return _StatusEvents(started, finished, announced, finals, pending_status)


def parse_stream(text: str, *, strict: bool = False) -> list[TestResult]:
    events = _read_status_events(text, strict=strict)
    if events.finals != [-1]:
        raise ValueError("Missing or non-successful instrumentation terminator")
    if not events.finished or events.started - events.finished.keys():
        raise ValueError("Missing completed test events")
    if events.announced != {len(events.finished)}:
        raise ValueError("Declared Android test count differs from completed identities")
    return list(events.finished.values())


def exact_recovery_case_passed(text: str, classname: str, method: str) -> bool:
    """A unique exact executed case plus the existing runner summary control."""
    if text.splitlines().count("OK (1 test)") != 1 or "AssumptionViolatedException" in text or any(
            line.startswith("FAILURES") for line in text.splitlines()):
        return False
    try:
        return parse_stream(text, strict=True) == [TestResult(classname, method, "passed")]
    except ValueError:
        return False


def interrupted_case_sha256(text: str) -> str | None:
    """Identify one confirmed open callback without publishing a case name or fabricating JUnit."""
    if not text.endswith("\n"):
        return None
    try:
        events = _read_status_events(text, strict=True, serial_diagnostic=True)
    except ValueError:
        return None
    active = events.started - events.finished.keys()
    if (events.finals or events.pending_status or len(active) != 1 or len(events.announced) != 1
            or next(iter(events.announced)) < len(events.finished) + 1):
        return None
    classname, method = next(iter(active))
    if (len(classname) > 240 or len(method) > 160
            or not re.fullmatch(r"io\.github\.gamesbyian\.chunks(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+", classname)
            or not re.fullmatch(r"[A-Za-z_$][A-Za-z0-9_$]*", method)):
        return None
    return hashlib.sha256(f"{classname}\\0{method}".encode("utf-8")).hexdigest()


def write_junit(cases: list[TestResult], path: Path,
                diagnostics: dict[tuple[str, str], str] | None = None) -> None:
    failures = sum(x.outcome == "failed" for x in cases)
    errors = sum(x.outcome == "error" for x in cases)
    skipped = sum(x.outcome == "skipped" for x in cases)
    suite = ET.Element("testsuite", {
        "name": "ChunksPrebuiltAndroidJUnitRunner",
        "tests": str(len(cases)), "failures": str(failures),
        "errors": str(errors), "skipped": str(skipped),
    })
    for result in cases:
        case = ET.SubElement(suite, "testcase", {
            "classname": result.classname, "name": result.method,
        })
        if result.outcome == "failed":
            failure = ET.SubElement(case, "failure", message="instrumentation reported failure")
            if diagnostics:
                failure.text = diagnostics.get((result.classname, result.method))
        elif result.outcome == "error":
            ET.SubElement(case, "error", message="instrumentation reported error")
        elif result.outcome == "skipped":
            ET.SubElement(case, "skipped")
    path.parent.mkdir(parents=True, exist_ok=True)
    ET.ElementTree(suite).write(path, encoding="utf-8", xml_declaration=True)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("--raw", type=Path, required=True)
    p.add_argument("--junit", type=Path, required=True)
    p.add_argument("--require-case", help="Require exactly one passing Class#method testcase")
    args = p.parse_args()
    raw = args.raw.read_text(encoding="utf-8", errors="replace")
    try:
        cases = parse_stream(raw, strict=bool(args.require_case))
    except ValueError:
        print("CHUNKS_PREBUILT_INTERRUPTED: " + interrupted_stream_witness(raw))
        if not args.require_case:
            active_case = interrupted_case_sha256(raw)
            if active_case is not None:
                print("CHUNKS_PREBUILT_INTERRUPTED_CASE: id_sha256=" + active_case)
            for location in failure_locations(raw):
                print("CHUNKS_PREBUILT_FAILURE_LOCATION: " + location)
        raise SystemExit("Android instrumentation receipt could not be verified")
    if args.require_case and (len(cases) != 1 or
                              f"{cases[0].classname}#{cases[0].method}" != args.require_case):
        raise SystemExit("Required exact Android instrumentation case did not execute alone")
    write_junit(cases, args.junit, focus_diagnostics(raw))
    values = {kind: sum(x.outcome == kind for x in cases)
              for kind in ("passed", "failed", "error", "skipped")}
    print("CHUNKS_PREBUILT_INSTRUMENT: " + " ".join(
        f"{kind}={values[kind]}" for kind in ("passed", "failed", "error", "skipped")))
    failed = values["failed"] or values["error"] or not values["passed"]
    if failed:
        for location in failure_locations(raw):
            print("CHUNKS_PREBUILT_FAILURE_LOCATION: " + location)
        safe_recheck = safe_stopped_magnet_failure(raw)
        if safe_recheck is not None:
            print("CHUNKS_PREBUILT_SAFE_STOPPED_MAGNET: " + safe_recheck)
        safe_openwith = safe_openwith_failure(raw)
        if safe_openwith is not None:
            print("CHUNKS_PREBUILT_SAFE_OPENWITH: " + safe_openwith)
        safe_media = safe_media_first_positive_failure(raw)
        if safe_media is not None:
            print("CHUNKS_PREBUILT_SAFE_MEDIA_FIRST: " + safe_media)
        safe_source = safe_media_review_failure(raw)
        if safe_source is not None:
            print("CHUNKS_PREBUILT_SAFE_MEDIA_REVIEW: " + safe_source)
        safe_focus = safe_ime_focus_failure(raw)
        if safe_focus is not None:
            print("CHUNKS_PREBUILT_SAFE_IME_FOCUS: " + safe_focus)
        safe_clipboard = safe_clipboard_focus_failure(raw)
        if safe_clipboard is not None:
            print("CHUNKS_PREBUILT_SAFE_CLIPBOARD_FOCUS: " + safe_clipboard)
        safe_clipboard_read = safe_clipboard_read_focus_failure(raw)
        if safe_clipboard_read is not None:
            print("CHUNKS_PREBUILT_SAFE_CLIPBOARD_READ_FOCUS: " + safe_clipboard_read)
    if args.require_case and cases[0].outcome != "passed":
        raise SystemExit("Required exact Android instrumentation case did not pass alone")
    if failed:
        raise SystemExit("Android instrumentation has failed or no executed tests")


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] == "--exact-recovery-case":
        sys.stdin.reconfigure(errors="replace")
        raise SystemExit(0 if exact_recovery_case_passed(sys.stdin.read(), *sys.argv[2:]) else 1)
    if sys.argv[1:] == ["--safe-artwork-log"]:
        sys.stdin.reconfigure(errors="replace")
        for observation in safe_artwork_log(sys.stdin):
            print(observation)
    elif sys.argv[1:] == ["--safe-discovery-comparison-log"]:
        sys.stdin.reconfigure(errors="replace")
        observation = safe_discovery_comparison_log(sys.stdin)
        if observation:
            print(observation)
    elif sys.argv[1:] == ["--safe-discovery-open-log"]:
        sys.stdin.reconfigure(errors="replace")
        observation = safe_discovery_open_log(sys.stdin)
        if observation:
            print(observation)
    elif sys.argv[1:] == ["--safe-compose-action-log"]:
        sys.stdin.reconfigure(errors="replace")
        for observation in safe_compose_action_log(sys.stdin):
            print(observation)
    elif sys.argv[1:] == ["--safe-storage-cap-log"]:
        sys.stdin.reconfigure(errors="replace")
        for observation in safe_storage_cap_log(sys.stdin):
            print(observation)
    elif sys.argv[1:] == ["--safe-watched-picker-focus-owner-log"]:
        sys.stdin.reconfigure(errors="replace")
        for observation in safe_watched_picker_focus_owner_log(sys.stdin):
            print(observation)
    elif sys.argv[1:] == ["--safe-clipboard-focus-owner-log"]:
        sys.stdin.reconfigure(errors="replace")
        for observation in safe_clipboard_focus_owner_log(sys.stdin):
            print(observation)
    else:
        main()
