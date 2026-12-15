"""Disposable guest Perfetto capability calibration; never publish raw trace content."""
import csv
import hashlib
import io
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time
import zipfile

PIN = "7deb8c2572c6ae7ec80cd719d388041079827b0c44a1659694d5d88faa4f501e"
URL = "https://github.com/google/perfetto/releases/download/v59.1/linux-amd64.zip"
CONFIG = """
duration_ms: 18000
buffers { size_kb: 49152 fill_policy: DISCARD }
data_sources { config { name: "linux.ftrace" ftrace_config {
  ftrace_events: "sched/sched_switch"
  ftrace_events: "sched/sched_wakeup"
  ftrace_events: "sched/sched_waking"
  ftrace_events: "binder/binder_transaction"
  ftrace_events: "binder/binder_transaction_received"
  atrace_categories: "am"
  atrace_categories: "wm"
  atrace_categories: "input"
  atrace_categories: "view"
  atrace_categories: "binder_driver"
} } }
data_sources { config { name: "linux.process_stats"
  process_stats_config { scan_all_processes_on_start: true }
} }
"""
QUERY = """
SELECT
  (SELECT count(*) FROM sched WHERE dur > 0) AS sched_rows,
  (SELECT coalesce(max(ts)-min(ts),0) FROM sched) AS sched_span_ns,
  (SELECT count(*) FROM thread_state s JOIN thread t USING(utid)
     JOIN process p USING(upid) WHERE p.name='system_server') AS system_states,
  (SELECT count(*) FROM slice s JOIN thread_track tr ON s.track_id=tr.id
     JOIN thread t USING(utid) JOIN process p USING(upid)
     WHERE p.name='system_server') AS system_slices,
  (SELECT count(*) FROM slice WHERE lower(name) LIKE 'binder%') AS binder_slices,
  (SELECT count(*) FROM slice s JOIN thread_track tr ON s.track_id=tr.id
     JOIN thread t USING(utid)
     WHERE t.name IN ('InputDispatcher','InputReader')) AS input_slices,
  (SELECT count(*) FROM stats WHERE severity='data_loss' AND value != 0) AS loss_stats;
"""
FIELDS = ("sched_rows", "sched_span_ns", "system_states", "system_slices",
          "binder_slices", "input_slices", "loss_stats")

def summarize(raw):
    if len(raw) > 4096:
        raise ValueError("unexpected query output size")
    reader = csv.DictReader(io.StringIO(raw))
    rows = list(reader)
    if tuple(reader.fieldnames or ()) != FIELDS or len(rows) != 1:
        raise ValueError("unexpected aggregate schema")
    result = {}
    for key in FIELDS:
        value = rows[0].get(key)
        if not isinstance(value, str) or not re.fullmatch(r"[0-9]{1,20}", value):
            raise ValueError("invalid aggregate")
        result[key] = int(value)
    if None in rows[0]:
        raise ValueError("extra query values")
    result["usable"] = (result["sched_rows"] > 0 and
                        result["sched_span_ns"] >= 1_000_000_000 and
                        result["system_states"] > 0 and result["loss_stats"] == 0)
    return result

def run(args, timeout=30, **kwargs):
    return subprocess.run(args, check=True, timeout=timeout, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, **kwargs).stdout

def processor(work):
    archive = work / "processor.zip"
    run(["curl", "--fail", "--silent", "--show-error", "--location",
         "--proto", "=https", "--proto-redir", "=https", "--max-time", "90",
         "--max-filesize", "20000000", "--output", str(archive), URL], timeout=100)
    if hashlib.sha256(archive.read_bytes()).hexdigest() != PIN:
        raise ValueError("trace processor release digest mismatch")
    target = work / "trace_processor_shell"
    with zipfile.ZipFile(archive) as bundle:
        entries = [x for x in bundle.infolist()
                   if Path(x.filename).name == target.name and not x.is_dir()]
        if len(entries) != 1 or not 0 < entries[0].file_size <= 80 * 1024 * 1024:
            raise ValueError("unexpected trace processor member")
        target.write_bytes(bundle.read(entries[0]))
    target.chmod(0o700)
    return target

def main():
    if os.environ.get("GITHUB_ACTIONS") != "true" or sys.platform != "linux":
        raise ValueError("hosted Linux disposable emulator only")
    source = run(["git", "rev-parse", "HEAD"]).decode().strip()
    if source != os.environ["GITHUB_SHA"]:
        raise ValueError("source identity mismatch")
    devices = run(["adb", "devices"]).decode().splitlines()[1:]
    online = [x.split()[0] for x in devices if x.strip() and x.split()[-1] == "device"]
    if len(online) != 1 or not re.fullmatch(r"emulator-[0-9]+", online[0]):
        raise ValueError("expected exactly one online disposable emulator")
    adb = ["adb", "-s", online[0]]
    if run(adb + ["shell", "getprop", "ro.kernel.qemu"]).strip() != b"1":
        raise ValueError("not a QEMU guest")
    boot = run(adb + ["shell", "cat", "/proc/sys/kernel/random/boot_id"]).strip()
    if not re.fullmatch(rb"[a-f0-9-]{36}", boot):
        raise ValueError("guest boot identity unavailable")
    runid, attempt = os.environ["GITHUB_RUN_ID"], os.environ["GITHUB_RUN_ATTEMPT"]
    if not all(re.fullmatch(r"[0-9]+", x) for x in (runid, attempt)):
        raise ValueError("invalid run identity")
    remote = f"/data/misc/perfetto-traces/chunks-cal-{runid}-{attempt}.pftrace"
    output = Path(os.environ["RUNNER_TEMP"]) / "chunks-perfetto-calibration"
    output.mkdir(exist_ok=False)
    receipt = {"schema": 1, "source_sha": source, "run_id": runid,
               "attempt": attempt, "guest_boot_sha256": hashlib.sha256(boot).hexdigest(),
               "processor_sha256": PIN, "status": "unavailable"}
    try:
        with tempfile.TemporaryDirectory(dir=os.environ["RUNNER_TEMP"]) as tmp:
            work = Path(tmp)
            tp = processor(work)
            trace = work / "capture.pftrace"
            config = work / "config.pbtxt"
            config.write_text(CONFIG)
            # A fixed experiment duration, not an app readiness timeout or retry.
            with config.open("rb") as inp:
                capture = subprocess.Popen(adb + ["shell", "perfetto", "--txt", "-c", "-",
                                                "-o", remote], stdin=inp,
                                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                try:
                    time.sleep(2)
                    start = run(adb + ["shell", "am", "start", "-W", "-a",
                                       "android.settings.SETTINGS"], timeout=8)
                    if b"Status: ok" not in start or capture.poll() is not None:
                        raise ValueError("controlled Settings transition not observed in capture")
                    run(adb + ["shell", "input", "keyevent", "KEYCODE_HOME"], timeout=4)
                    if capture.poll() is not None or capture.wait(timeout=25) != 0:
                        raise ValueError("capture stopped before controlled transition or failed")
                finally:
                    if capture.poll() is None:
                        capture.kill()
                        capture.wait(timeout=5)
            if run(adb + ["shell", "cat", "/proc/sys/kernel/random/boot_id"]).strip() != boot:
                raise ValueError("guest boot changed")
            # Read only the owned trace and bound host storage before transfer.
            size = int(run(adb + ["shell", "stat", "-c", "%s", remote]).strip())
            if not 0 < size <= 64 * 1024 * 1024:
                raise ValueError("capture size unavailable or outside bounds")
            run(adb + ["pull", remote, str(trace)])
            if trace.stat().st_size != size:
                raise ValueError("capture transfer size mismatch")
            receipt["trace_bytes"] = size
            raw = run([str(tp), "query", "--format", "csv", str(trace), QUERY], timeout=60)
            receipt["aggregates"] = summarize(raw.decode("utf-8"))
            receipt["status"] = "observed" if receipt["aggregates"]["usable"] else "incomplete"
            if not receipt["aggregates"]["usable"]:
                raise ValueError("scheduler/system coverage or loss control failed")
    finally:
        # No trace, trace names, process memory or query stderr are uploaded.
        try:
            run(adb + ["shell", "rm", "-f", remote], timeout=5)
        except (subprocess.SubprocessError, OSError):
            receipt["guest_cleanup"] = "unavailable"
        else:
            receipt["guest_cleanup"] = "confirmed"
        (output / "receipt.json").write_text(json.dumps(receipt, sort_keys=True) + "\n")
        print("CHUNKS_PERFETTO_CALIBRATION:", json.dumps(receipt, sort_keys=True))
    if receipt["guest_cleanup"] != "confirmed":
        raise ValueError("guest cleanup unavailable")

if __name__ == "__main__":
    main()
