"""Opt-in, fixed-case Perfetto discriminator for an owned disposable Android guest.

The existing exact harness retains sole responsibility for the test verdict.
This wrapper never repeats a test, uploads a trace, or alters a test assertion.
"""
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

from tools.ci_perfetto_calibration import CONFIG, PIN, processor, run

ALIAS = "watched-picker-add-review"
SELECTOR = ("io.github.gamesbyian.chunks.InstalledWatchedFolderPickerInstrumentedTest"
            "#selectPersistsReadOnlyAndTheExactFileOpensOrdinaryAddReview")
WORKFLOW = "Disposable exact picker Perfetto comparison"
DURATION = 60
# The API 35 trace on 49488862096 filled 64 MiB in ~37s. Drain the
# same memory budget to a bounded guest file throughout the 60s capture.
MAX_BYTES = 160 * 1024 * 1024
PROCESS_POLL_MS = 500
FIELDS = ("sched_start_ns", "sched_end_ns", "loss_stats", "app_main_threads",
          "app_main_states", "app_running_ns", "app_runnable_ns",
          "app_max_runnable_ns", "app_uninterruptible_ns",
          "system_main_threads", "system_main_states", "system_running_ns",
          "system_runnable_ns", "system_max_runnable_ns",
          "system_uninterruptible_ns", "binder_slices", "input_slices")

def require(ok, reason):
    if not ok:
        raise ValueError(reason)

def capture_config():
    # A DISCARD buffer paired with write_into_file is itself a Perfetto
    # data-loss condition. Keep calibration unchanged and retain its sources.
    header, sources = CONFIG.split("data_sources", 1)
    require(header.strip() == "duration_ms: 18000\nbuffers { size_kb: 49152 fill_policy: DISCARD }",
            "unexpected calibration config")
    # Instrumentation starts after the trace. Refresh process metadata so
    # the scheduler rows can be tied to the newly launched app's full name.
    startup_scan = "process_stats_config { scan_all_processes_on_start: true }"
    require(sources.count(startup_scan) == 1, "unexpected process metadata source")
    sources = sources.replace(
        startup_scan,
        "process_stats_config { scan_all_processes_on_start: true "
        f"proc_stats_poll_ms: {PROCESS_POLL_MS} }}",
    )
    return (f"duration_ms: {DURATION * 1000}\n"
            "buffers { size_kb: 65536 fill_policy: RING_BUFFER }\n"
            "write_into_file: true\nfile_write_period_ms: 1000\n"
            f"max_file_size_bytes: {MAX_BYTES}\n"
            "data_sources" + sources)


def boot_ns(raw):
    # /proc/uptime is a guest boot-clock observation, not host wall time.
    match = re.fullmatch(rb"([0-9]{1,10})\.([0-9]{2}) [0-9]{1,12}\.[0-9]{2}\s*", raw)
    require(match is not None, "guest uptime unavailable")
    return int(match[1]) * 1_000_000_000 + int(match[2]) * 10_000_000

def query(start, end):
    require(type(start) is int and type(end) is int and 0 <= start < end
            and end - start <= 300_000_000_000, "invalid guest interval")
    # Intersect durations with the observed instrument interval. Report only
    # the exact package and system_server main-thread aggregates, no names.
    return f"""
WITH interval AS (
 SELECT p.name AS owner, t.utid, s.state,
        max(0,min(s.ts+s.dur,{end})-max(s.ts,{start})) AS clipped
 FROM thread_state s JOIN thread t USING(utid) JOIN process p USING(upid)
 WHERE t.tid=p.pid AND p.name IN ('io.github.gamesbyian.chunks','system_server')
   AND s.dur>0 AND s.ts<{end} AND s.ts+s.dur>{start}
), app AS (SELECT * FROM interval WHERE owner='io.github.gamesbyian.chunks'),
sys AS (SELECT * FROM interval WHERE owner='system_server')
SELECT
 (SELECT coalesce(min(ts),0) FROM sched WHERE dur>0) AS sched_start_ns,
 (SELECT coalesce(max(ts+dur),0) FROM sched WHERE dur>0) AS sched_end_ns,
 (SELECT count(*) FROM stats WHERE value!=0 AND (severity='data_loss' OR name IN
    ('traced_buf_bytes_overwritten','traced_buf_chunks_overwritten','traced_buf_chunks_discarded',
     'traced_chunks_discarded','traced_patches_discarded'))) AS loss_stats,
 (SELECT count(DISTINCT utid) FROM app) AS app_main_threads,
 (SELECT count(*) FROM app) AS app_main_states,
 (SELECT coalesce(sum(clipped),0) FROM app WHERE state='Running') AS app_running_ns,
 (SELECT coalesce(sum(clipped),0) FROM app WHERE state IN ('R','R+')) AS app_runnable_ns,
 (SELECT coalesce(max(clipped),0) FROM app WHERE state IN ('R','R+')) AS app_max_runnable_ns,
 (SELECT coalesce(sum(clipped),0) FROM app WHERE state LIKE 'D%') AS app_uninterruptible_ns,
 (SELECT count(DISTINCT utid) FROM sys) AS system_main_threads,
 (SELECT count(*) FROM sys) AS system_main_states,
 (SELECT coalesce(sum(clipped),0) FROM sys WHERE state='Running') AS system_running_ns,
 (SELECT coalesce(sum(clipped),0) FROM sys WHERE state IN ('R','R+')) AS system_runnable_ns,
 (SELECT coalesce(max(clipped),0) FROM sys WHERE state IN ('R','R+')) AS system_max_runnable_ns,
 (SELECT coalesce(sum(clipped),0) FROM sys WHERE state LIKE 'D%') AS system_uninterruptible_ns,
 (SELECT count(*) FROM slice WHERE lower(name) LIKE 'binder%' AND ts BETWEEN {start} AND {end}) AS binder_slices,
 (SELECT count(*) FROM slice s JOIN thread_track tr ON s.track_id=tr.id
    JOIN thread t USING(utid) WHERE t.name IN ('InputDispatcher','InputReader')
    AND s.ts BETWEEN {start} AND {end}) AS input_slices;
"""

def summarize(raw, start, end):
    require(len(raw) <= 4096, "oversized aggregate")
    reader = csv.DictReader(io.StringIO(raw))
    rows = list(reader)
    require(tuple(reader.fieldnames or ()) == FIELDS and len(rows) == 1
            and None not in rows[0], "unexpected aggregate schema")
    result = {}
    for field in FIELDS:
        value = rows[0].get(field)
        require(isinstance(value,str) and re.fullmatch(r"[0-9]{1,20}",value),
                "invalid aggregate")
        result[field] = int(value)
    # Uptime readback has 10ms resolution; allow only that known rounding
    # at the end. Require a single app and system main thread in interval.
    covered = (0 < result["sched_start_ns"] <= start and
               result["sched_end_ns"] >= end - 10_000_000)
    usable = (covered and result["loss_stats"] == 0
              and result["app_main_threads"] == result["system_main_threads"] == 1
              and result["app_main_states"] > 0 and result["system_main_states"] > 0)
    for owner in ("app", "system"):
        values = [result[f"{owner}_{key}_ns"] for key in
                  ("running", "runnable", "uninterruptible")]
        require(sum(values) <= end-start and
                result[f"{owner}_max_runnable_ns"] <= values[1], "inconsistent thread duration")
    return result, covered, usable

def verified_context(alias, selector):
    require(os.environ.get("GITHUB_ACTIONS") == "true" and sys.platform == "linux"
            and os.environ.get("GITHUB_WORKFLOW") == WORKFLOW,
            "only the fixed hosted comparison")
    require(alias == ALIAS and selector == SELECTOR, "unexpected exact case")
    source = run(["git","rev-parse","HEAD"]).decode().strip()
    require(source == os.environ["GITHUB_SHA"], "source mismatch")
    serial = os.environ["ANDROID_SERIAL"]
    require(re.fullmatch(r"emulator-[0-9]+",serial), "not an owned emulator")
    devices = run(["adb","devices"]).decode().splitlines()[1:]
    online = [x.split()[0] for x in devices if x.strip() and x.split()[-1]=="device"]
    require(online == [serial], "ambiguous device")
    adb = ["adb","-s",serial]
    require(run(adb+["shell","getprop","ro.kernel.qemu"]).strip()==b"1"
            and run(adb+["shell","getprop","ro.build.version.sdk"]).strip()==b"35"
            and run(adb+["shell","getprop","ro.product.cpu.abi"]).strip()==b"x86_64",
            "wrong disposable guest")
    boot = run(adb+["shell","cat","/proc/sys/kernel/random/boot_id"]).strip()
    require(re.fullmatch(rb"[a-f0-9-]{36}",boot),"guest boot unavailable")
    run_id, attempt = os.environ["GITHUB_RUN_ID"],os.environ["GITHUB_RUN_ATTEMPT"]
    require(all(re.fullmatch(r"[1-9][0-9]{0,19}",x) for x in (run_id,attempt)),
            "invalid run identity")
    return adb,boot,{"source_sha":source,
                    "source_tree":run(["git","rev-parse","HEAD^{tree}"]).decode().strip(),
                    "run_id":run_id,"attempt":attempt,
                    "guest_boot_sha256":hashlib.sha256(boot).hexdigest(),
                    "case":SELECTOR,"processor_sha256":PIN,"schema":1}

def main(alias, selector):
    adb,boot,receipt = verified_context(alias,selector)
    temp = Path(os.environ["RUNNER_TEMP"])
    raw = temp/"chunks-exact-case-raw.txt"
    out = temp/"chunks-exact-case-installed"
    require(out.is_dir() and not raw.exists(),"invalid exact harness output")
    remote = f"/data/misc/perfetto-traces/chunks-exact-{receipt['run_id']}-{receipt['attempt']}.pftrace"
    receipt.update(status="unavailable",guest_cleanup="not-created",command_exit=None)
    pid = None
    start = end = None
    launch_time = None
    case_status = 125
    with tempfile.TemporaryDirectory(dir=temp) as tmp:
        work=Path(tmp)
        try:
            tp=processor(work)
            config=capture_config()
            # The fixed upstream background-wait admission waits for data
            # sources; natural bounded expiry avoids premature file reads.
            run(adb+["shell","test","!","-e",remote])
            launch_time=time.monotonic()
            output=run(adb+["shell","perfetto","--txt","-c","-","-o",remote,
                           "--background-wait"],timeout=40,input=config.encode()).strip()
            require(re.fullmatch(rb"[1-9][0-9]{0,8}",output),"trace PID unavailable")
            pid=output.decode()
            receipt["guest_cleanup"]="pending"
            start=boot_ns(run(adb+["shell","cat","/proc/uptime"]))
        except (OSError,ValueError,subprocess.SubprocessError):
            receipt["capture_start"]="unavailable"
        # Always execute the original instrumentation exactly once, even if
        # tracing is unavailable. The shell later verifies this actual result.
        try:
            began=time.monotonic()
            with raw.open("wb") as stream:
                case_status=subprocess.run(["timeout","--kill-after=15s","4m",*adb,
                    "shell","am","instrument","--user","0","-w","-r","-e","class",
                    SELECTOR,"io.github.gamesbyian.chunks.test/androidx.test.runner.AndroidJUnitRunner"],
                    stdout=stream,stderr=subprocess.STDOUT,check=False).returncode
            receipt["case_host_elapsed_ms"]=int((time.monotonic()-began)*1000)
            receipt["command_exit"]=case_status
            if pid is not None and start is not None:
                end=boot_ns(run(adb+["shell","cat","/proc/uptime"]))
        except (OSError,ValueError,subprocess.SubprocessError):
            receipt["case_boundary"]="unavailable"
        if pid is not None:
            try:
                # Wait only for our naturally expiring capture. Confirm the
                # exact guest remained online and the owned client exited.
                while True:
                    state=subprocess.run(adb+["shell","test","-d",f"/proc/{pid}"],
                                         stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,
                                         timeout=5).returncode
                    require(state in (0,1),"trace process observation unavailable")
                    if state==1:
                        break
                    require(time.monotonic()-launch_time<DURATION+45,"trace finalization unavailable")
                    time.sleep(1)
                require(run(adb+["shell","cat","/proc/sys/kernel/random/boot_id"]).strip()==boot,
                        "guest boot changed")
                size=int(run(adb+["shell","stat","-c","%s",remote]).strip())
                require(0<size<=MAX_BYTES,"trace exceeds bound")
                trace=work/"capture.pftrace"
                run(adb+["pull",remote,str(trace)])
                require(trace.stat().st_size==size,"trace size mismatch")
                receipt["trace_bytes"]=size
                if start is not None and end is not None:
                    stats,covered,usable=summarize(run([str(tp),"query","--format","csv",
                        str(trace),query(start,end)],timeout=60).decode(),start,end)
                    receipt.update(aggregates=stats,interval_ns=end-start,
                                   interval_covered=covered,status="observed" if usable else "incomplete")
            except (OSError,ValueError,subprocess.SubprocessError):
                receipt["status"]="unavailable"
            finally:
                try:
                    run(adb+["shell","rm","-f",remote],timeout=5)
                    receipt["guest_cleanup"]="confirmed"
                except (OSError,subprocess.SubprocessError):
                    receipt["guest_cleanup"]="unavailable"
    (out/"perfetto-exact.json").write_text(json.dumps(receipt,sort_keys=True)+"\n")
    print("CHUNKS_PERFETTO_EXACT:",json.dumps(receipt,sort_keys=True))
    return case_status

if __name__=="__main__":
    try:
        require(len(sys.argv)==3,"invalid fixed selector")
        raise SystemExit(main(sys.argv[1],sys.argv[2]))
    except (OSError,ValueError,KeyError,subprocess.SubprocessError):
        raise SystemExit("CHUNKS_PERFETTO_EXACT: invalid diagnostic context") from None
