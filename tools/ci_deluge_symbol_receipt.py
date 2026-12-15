"""Private, source-bound Deluge ELF identity and bounded fatal-stack classification.

This is diagnostic evidence only: absence of a symbol is never proof that
an engine was healthy or that the historical race did not occur.
"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import re
import stat
import subprocess
import sys

HEADER = b"Current thread's C stack trace (most recent call first):"
FRAME = re.compile(rb'  Binary file "([^"\r\n]{1,500})"(?:, at ([A-Za-z0-9_.$@]{0,500})([+-])0x([0-9a-f]{1,16}))? \[0x[0-9a-f]{1,16}\]')
BINDING = re.compile(r"libtorrent(?:\.[A-Za-z0-9_-]+)*\.so")
NATIVE = re.compile(r"libtorrent-rasterbar\.so(?:\.[0-9]+)+")
MAX_LIBRARY = 128 * 1024 * 1024
MAX_MAPS = 2 * 1024 * 1024
MARKERS = {
    b"libtorrent::session_handle::wait_for_alert(": "session-handle-alert-wait",
    b"libtorrent::aux::session_impl::wait_for_alert(": "session-impl-alert-wait",
    b"libtorrent::aux::alert_manager::wait_for_alert(": "alert-manager-wait",
}

def require(ok, reason):
    if not ok:
        raise ValueError(reason)

def read_limit(path, limit):
    with path.open("rb") as stream:
        raw = stream.read(limit+1)
    require(len(raw) <= limit, "diagnostic input exceeded bound")
    return raw

def digest(path):
    st = path.stat()
    require(stat.S_ISREG(st.st_mode) and 0 < st.st_size <= MAX_LIBRARY, "invalid ELF")
    value = hashlib.sha256()
    with path.open("rb") as stream:
        require(stream.read(4) == b"\x7fELF","not an ELF")
        stream.seek(0)
        while data := stream.read(1024*1024):
            value.update(data)
    def identity(value):
        return (value.st_dev,value.st_ino,value.st_size,value.st_mtime_ns,value.st_ctime_ns)
    require(identity(path.stat()) == identity(st), "ELF changed during observation")
    return value.hexdigest()

def start_marker(path, fixture):
    require(fixture in ("de","de2"),"unknown fixture")
    with path.open("rb") as stream:
        head = stream.read(4096)
    pattern = (rb"CHUNKS_DELUGE_PROCESS_START: fixture="+fixture.encode()
               +rb" pid=([1-9][0-9]{0,8}) epoch=([1-9][0-9]{9})")
    rows = [m.groups() for line in head.splitlines() if (m:=re.fullmatch(pattern,line))]
    require(len(rows)==1 and re.fullmatch(pattern,head.splitlines()[0]),"start marker unavailable")
    return [int(x) for x in rows[0]]

def mapped_elfs(raw):
    """Require one mapped binding and at most one mapped native ELF; reject deletion."""
    require(len(raw)<=MAX_MAPS,"oversized maps")
    found={}
    for row in raw.decode("utf-8").splitlines():
        fields=row.split(maxsplit=5)
        if len(fields)!=6:
            continue
        name=fields[5]
        deleted=name.endswith(" (deleted)")
        path=PurePosixPath(name.removesuffix(" (deleted)"))
        family=("binding" if BINDING.fullmatch(path.name) else
                "native" if NATIVE.fullmatch(path.name) else None)
        if family is None:
            continue
        require(path.is_absolute() and not deleted,"unusable library mapping")
        dev=fields[3].split(":")
        require(len(dev)==2 and re.fullmatch(r"[0-9a-f]+",dev[0])
                and re.fullmatch(r"[0-9a-f]+",dev[1]) and fields[4].isdigit(),"invalid ELF mapping")
        item=(str(path),int(dev[0],16),int(dev[1],16),int(fields[4]))
        require(item[3]>0,"anonymous ELF")
        if family in found:
            require(found[family]==item,"ambiguous mapped ELF")
        found[family]=item
    require("binding" in found,"binding mapping absent")
    return found

def elf_identity(item, allowed):
    name,major,minor,inode=item
    path=Path(name)
    resolved=path.resolve(strict=True)
    require(resolved.is_relative_to(allowed),"unexpected library origin")
    st=resolved.stat()
    require((os.major(st.st_dev),os.minor(st.st_dev),st.st_ino)==(major,minor,inode),
            "mapped file identity changed")
    return {"path":name,"resolved":str(resolved),"device":st.st_dev,"inode":st.st_ino,
            "size":st.st_size,"sha256":digest(resolved)}

def current_file(record):
    path=Path(record["resolved"])
    st=path.stat()
    require((st.st_dev,st.st_ino,st.st_size)==(record["device"],record["inode"],record["size"])
            and digest(path)==record["sha256"],"recorded ELF no longer exact")
    return path

def context(root, fixture):
    require(sys.platform=="linux" and os.environ.get("GITHUB_ACTIONS")=="true",
            "not hosted disposable fixture")
    temp=Path(os.environ["RUNNER_TEMP"]).resolve()
    require(root==temp/"interop" and root.resolve()==root,"not exact fixture root")
    run_id,attempt,source=(os.environ[k] for k in ("GITHUB_RUN_ID","GITHUB_RUN_ATTEMPT","GITHUB_SHA"))
    require(re.fullmatch(r"[0-9a-f]{40}",source) and
            all(re.fullmatch(r"[1-9][0-9]{0,19}",v) for v in (run_id,attempt)),"invalid source identity")
    return temp,{"source_sha":source,"run_id":run_id,"attempt":attempt,"fixture":fixture,
                 "start":start_marker(root/(fixture+"-process.log"),fixture)}

def capture(temp, root, owner):
    pid,epoch=owner["start"]
    proc=Path("/proc")/str(pid)
    require(proc.stat().st_uid==os.getuid(),"unexpected daemon owner")
    argv=read_limit(proc/"cmdline",16384).rstrip(b"\0").split(b"\0")
    # Deluge supervisor uses exec with exact fixture config and daemon port.
    config=os.fsencode(root/owner["fixture"])
    port=b"58946" if owner["fixture"]=="de" else b"58947"
    require(b"/usr/bin/deluged" in argv and b"-d" in argv and
            any(argv[i:i+2]==[b"-c",config] for i in range(len(argv))) and
            any(argv[i:i+2]==[b"-p",port] for i in range(len(argv))),"daemon argv not exact")
    mappings=mapped_elfs(read_limit(proc/"maps",MAX_MAPS))
    corrected=temp/"chunks-deluge-upstream-2.0.13"/"prefix"
    binding=Path(mappings["binding"][0])
    upstream=binding.is_relative_to(corrected)
    if upstream:
        require(set(mappings)=={"binding"},"unexpected static binding linkage")
        allowed={"binding":corrected}
    else:
        require(set(mappings)=={"binding","native"},"unexpected distro linkage")
        allowed={"binding":Path("/usr/lib/python3/dist-packages"),
                 "native":Path("/usr/lib/x86_64-linux-gnu")}
    records={k:elf_identity(v,allowed[k]) for k,v in mappings.items()}
    # When the existing comparison supplies an independently imported/mapped
    # binding receipt, require its digest and exact run identity too.
    runtime=temp/"chunks-deluge-upstream-pilot"/"runtime.json"
    if runtime.is_file():
        checked=json.loads(read_limit(runtime,16384))
        require(checked["binding_sha256"]==records["binding"]["sha256"] and
                checked["exact_daemon_mappings"]==2 and checked["arm"]==("upstream" if upstream else "distro")
                and all(checked[k]==owner[k] for k in ("source_sha","run_id","attempt")),
                "runtime receipt mismatch")
    else:
        require(not upstream,"corrected binding receipt absent")
    # Recheck the same live process and mapping after hashing.
    require(proc.stat().st_uid==os.getuid() and
            mapped_elfs(read_limit(proc/"maps",MAX_MAPS))==mappings,"mapping changed")
    return {"owner":owner,"arm":"upstream" if upstream else "distro","libraries":records}

def symbolize(path, symbol, sign, offset, size):
    if symbol:
        # Bounded loader symbol; no raw name is retained or printed.
        return subprocess.check_output(["c++filt"],input=symbol+b"\n",
                  stderr=subprocess.DEVNULL,timeout=3).strip()
    if sign!=b"+" or not offset or int(offset,16)>=size:
        return b""
    value=subprocess.check_output(["addr2line","-f","-C","-e",str(path),hex(int(offset,16))],
                  stderr=subprocess.DEVNULL,timeout=3).splitlines()
    return value[0] if value else b""

def classify(raw, records, resolve=symbolize):
    """Positive symbol presence only; unresolved/absent frames are not exculpatory."""
    result={"state":"unavailable","owned_frames":0,"resolved_frames":0,"markers":[]}
    if len(raw)>65536:
        return result
    lines=raw.splitlines()
    fatal=[i for i,row in enumerate(lines) if row==b"Fatal Python error: Segmentation fault"]
    heads=[i for i,row in enumerate(lines) if row==HEADER]
    if len(fatal)!=1 or len(heads)!=1 or fatal[0]>=heads[0]:
        return result
    markers=set()
    for row in lines[heads[0]+1:heads[0]+101]:
        match=FRAME.fullmatch(row)
        if not match:
            break
        owned=[(family,record) for family,record in records.items()
               if match[1] in (os.fsencode(record["path"]),os.fsencode(record["resolved"]))]
        if len(owned)!=1:
            continue
        family,record=owned[0]
        result["owned_frames"]+=1
        if result["owned_frames"]>16:
            # Bound external symbolization even in repeated or malformed stacks.
            continue
        try:
            name=resolve(Path(record["resolved"]),match[2],match[3],match[4],record["size"])
        except (OSError,ValueError,subprocess.SubprocessError):
            continue
        if name and name not in (b"??",b"?"):
            result["resolved_frames"]+=1
            for prefix,marker in MARKERS.items():
                if name.startswith(prefix):
                    markers.add(marker)
    result.update(state="observed" if result["owned_frames"] else "unavailable",
                  markers=sorted(markers))
    return result

def observation(root, fixture, raw, exit_status, *, allow_capture=False):
    """Preserve independent exit/lifetime verdict even if optional diagnostics fail."""
    result={"state":"not-applicable" if exit_status!=139 else "unavailable",
            "mapped_identity":"unavailable","libraries":{},"owned_frames":0,
            "resolved_frames":0,"markers":[]}
    try:
        temp,owner=context(root,fixture)
        saved=temp/("chunks-deluge-symbol-"+fixture+".json")
        if not saved.exists():
            # An after-snapshot must never manufacture a missing baseline,
            # even if a fresh process happens to be live at the same endpoint.
            if not allow_capture or exit_status is not None:
                return result
            record=capture(temp,root,owner)
            # Private runner state only; public artifacts contain fixed hashes/categories.
            fd=os.open(saved,os.O_CREAT|os.O_EXCL|os.O_WRONLY,0o600)
            with os.fdopen(fd,"w") as stream:
                json.dump(record,stream)
        else:
            record=json.loads(read_limit(saved,16384))
        require(record["owner"]==owner,"stale daemon identity")
        libs=record["libraries"]
        inventories={"upstream":{"binding"},"distro":{"binding","native"}}
        require(set(libs)==inventories[record["arm"]],"invalid ELF inventory")
        # Check allowed paths independently of the saved file and never
        # accept an arbitrary stack pathname as a symbolizer input.
        for family,value in libs.items():
            root_allowed=(temp/"chunks-deluge-upstream-2.0.13"/"prefix"
                if record["arm"]=="upstream" and family=="binding" else
                Path("/usr/lib/python3/dist-packages" if family=="binding" else "/usr/lib/x86_64-linux-gnu"))
            path=Path(value["resolved"])
            require(path.is_relative_to(root_allowed) and ".." not in path.parts
                    and (BINDING if family=="binding" else NATIVE).fullmatch(path.name),
                    "untrusted ELF path")
            require(re.fullmatch(r"[0-9a-f]{64}",value["sha256"]),"invalid ELF digest")
        if exit_status==139:
            for value in libs.values():
                require(Path(value["resolved"]).resolve(strict=True)==Path(value["resolved"]),
                        "recorded ELF path changed")
                current_file(value)
            result.update(classify(raw,libs))
        result.update(mapped_identity="verified",
                      libraries={k:v["sha256"] for k,v in libs.items()})
    except (OSError,ValueError,KeyError,TypeError,IndexError,RuntimeError,subprocess.SubprocessError):
        # Missing symbol evidence is not a health witness. Original process
        # loss remains independently authoritative, including exit 139.
        return result
    return result
