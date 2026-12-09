import subprocess, pathlib, re, collections, json, os
def git(*a):
    return subprocess.check_output(["git",*a],text=True,encoding="utf-8",errors="replace").rstrip("\n")
MAIN="6006700aa85efc3eadeaf47a41029eabf8ad9bf3"
AUDIT="ef899056097808f002bdfb087ee0d951c9068f35"
print("ANCHOR",git("rev-parse","HEAD"),git("rev-parse","HEAD^{tree}"))
refs=[l.split("\t") for l in git("for-each-ref","--format=%(refname:strip=3)%09%(objectname)%09%(committerdate:iso-strict)","refs/remotes/origin").splitlines()]
anc=set(git("rev-list",MAIN).splitlines()); print("REF_COUNT",len(refs),"TIP_ANCESTORS",sum(h in anc for n,h,d in refs),"TIP_NOT_ANCESTORS",sum(h not in anc for n,h,d in refs))
main_tree={}
def tree_map(commit):
    return {v.split("\t",1)[1]:v.split("\t",1)[0].split()[2] for v in git("ls-tree","-r",commit).splitlines() if "\t" in v}
main_tree=tree_map(MAIN)
recent=[(n,h,d) for n,h,d in refs if d[:10]>="2026-12-07" and h not in anc]; print("RECENT_NONANCESTOR_REFS",len(recent))
unique=collections.Counter(); remaining=[]
for name,sha,date in recent:
    mb=git("merge-base",MAIN,sha)
    changed=git("diff","--name-only",mb,sha).splitlines()
    relevant=[p for p in changed if p.startswith(("app/src/main/","app/build.gradle","docs/","AGENTS.md","tools/"))]
    # Compare the paths actually changed by the branch, not unrelated later main changes.
    other=tree_map(sha)
    different=[p for p in relevant if other.get(p)!=main_tree.get(p)]
    prod=[p for p in different if p.startswith(("app/src/main/","app/build.gradle"))]
    kind="same_changed_paths" if not different else "prod_delta" if prod else "nonprod_delta"
    unique[kind]+=1
    if prod:
        print("BRANCH_PROD_DELTA",name,sha[:12],"changed",len(changed),"remaining_prod",len(prod),";".join(prod[:12]))
        remaining.append((name,sha,prod))
print("RECENT_DELTA_COUNTS",json.dumps(unique,sort_keys=True))
print("RECENT_PROD_DELTA_REFS",len(remaining))
for name,sha,prod in remaining:
    mb=git("merge-base",MAIN,sha)
    raw=subprocess.check_output(["git","diff","--binary","--no-ext-diff","--unified=0",mb,sha,"--","app/src/main","app/build.gradle.kts"])
    p=subprocess.run(["git","apply","--reverse","--check","--unidiff-zero","--whitespace=nowarn","-"],input=raw,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    # Literal added-hunk containment, allowing later unrelated edits. Not a semantic match.
    diff=raw.decode("utf-8",errors="replace").splitlines()
    file=None; added=[]; missing=[]; count=0
    def flush():
        global added,count
        if added and file:
            count+=1
            data=pathlib.Path(file)
            s=data.read_text(errors="replace") if data.is_file() else ""
            h="\n".join(added)
            if h not in s:
                defs=[l.strip() for l in added if re.search(r"\b(?:fun|class|object|interface|typealias)\s+\w+",l)]
                significant=[l.strip() for l in added if l.strip() and not l.lstrip().startswith(("//","*","import "))]
                missing.append((file,len(added), (defs or significant or added)[0][:180]))
        added=[]
    for l in diff:
        if l.startswith("diff --git "):
            flush(); file=None
        elif l.startswith("+++ b/"):
            file=l[6:]
        elif l.startswith("@@"):
            flush()
        elif l.startswith("+") and not l.startswith("+++"):
            added.append(l[1:])
    flush()
    print("PATCH_COMPARE",name,sha[:12],"reverse_check",p.returncode==0,"hunks",count,"missing_literal",len(missing))
    # A representative missing line per changed file makes the audit actionable.
    grouped={}
    for f,n,line in missing:
        grouped.setdefault(f,(n,line))
    for f,(n,line) in grouped.items():
        # only source identifiers/ordinary code text; redact any string literals (logs are public).
        line=re.sub(r'\"[^\"\\]*(?:\\.[^\"\\]*)*\"','"<literal>"',line)
        if len(grouped)<=6 or re.search(r"\b(?:fun|class|object|interface)\b",line):
            print("PATCH_RESIDUAL",name,pathlib.Path(f).name,n,line)

# Compare exact evidence blobs for bounded outcomes on tested heads (not a regression verdict).
evidence={
 "archive":"64b9480b9526eb512f55056559362afde99150b9",
 "local":"bd3e51f7c7db8607f8dc3726608b0b92b93c4d12",
 "queues":"32352fb38d7693f648ad76a2b0858cabddd2e81b",
 "maps":"116d6318760d00697e8213a9683291329a20e884",
 "manager":"d95b16ffaad61ee5591c310a6f2599ac41f7eda8",
}
for label,h in evidence.items():
    et=tree_map(h)
    different=[p for p in set(et)|set(main_tree) if p.startswith("app/src/main/") and et.get(p)!=main_tree.get(p)]
    print("EVIDENCE_TREE",label,h[:12],len(different),"production_blobs_differ")
    targets={"archive":["LocalNestedZipReviewPanel.kt","LocalNestedZipPublication.kt","LocalSevenZipContentsPanel.kt","LocalSevenZipDownloadsPublication.kt","CombinedViewPreferences.kt","QrAddSourceButton.kt","create/CreateTorrentScreen.kt","LocalFileInspectionPanel.kt"],
             "local":["LocalTorrentEngine.kt","LocalResumeDatabase.kt","LocalResumeIdentity.kt","LocalSpeedCalendarSettings.kt","LocalTransferConditions.kt","LocalEngineService.kt","TransferSpeedHistoryStore.kt","MediaTechnicalDetails.kt"],
             "queues":["AdditionalClientInspection.kt","Aria2Rpc.kt","BiglyBtRpc.kt","ReviewedAria2Queue.kt","BiglyBtQueueReview.kt"],
             "maps":["ProtocolPieceMapPanel.kt","LocalDetailsOperations.kt","UnifiedTransferDetailPanel.kt","TransmissionClient.kt","DelugeClient.kt","QBittorrentClient.kt","RTorrentRemote.kt"],
             "manager":["MediaManagerImport.kt","MediaManagerConnectionPanel.kt","MainActivity.kt"]}[label]
    for target in targets:
        ps=[p for p in main_tree if p.startswith("app/src/main/") and p.endswith("/"+target)]
        for p in ps:
            print("EVIDENCE_BLOB",label,target,"same" if et.get(p)==main_tree[p] else "changed")
# Audit all register references, explicit identifiers, issue links, source and line range.
report=git("show",AUDIT+":docs/audits/ANDROID-V1-CLOSURE-AUDIT-2026-12-09.md")
rows=[l.split("|")[1:-1] for l in report.splitlines() if re.match(r"^\| O\d{3} \|",l)]
invalid=[]; locations=0
for r in rows:
    r=[v.strip() for v in r]
    for p,a,b in re.findall(r"/blob/"+MAIN+r"/([^)#]+)(?:#L(\d+)(?:-L(\d+))?)?",r[6]):
        locations+=1
        if p not in main_tree: invalid.append((r[0],p,"not found")); continue
        if a:
            length=len(pathlib.Path(p).read_text(errors="replace").splitlines())
            if not (1<=int(a)<=int(b or a)<=length): invalid.append((r[0],p,a,b,length))
print("REGISTER",len(rows),"LOCATIONS",locations,"INVALID",json.dumps(invalid))
# Method definitions and production callers; adapter rows with native actions, capability and setting gates.
root=pathlib.Path("app/src/main/java/io/github/gamesbyian/chunks")
sources={p:p.read_text(errors="replace").splitlines() for p in root.rglob("*.kt")}
names=["TorrentClient.kt","ClientOperations.kt","ClientJobTransfer.kt","LocalTorrentClient.kt","RTorrentClientAdapter.kt","TransmissionClient.kt","QBittorrentClient.kt","DelugeClient.kt","Aria2Rpc.kt","BiglyBtRpc.kt"]
for n in names:
    p=next(p for p in sources if p.name==n)
    lines=sources[p]
    methods=[]
    for i,l in enumerate(lines):
        m=re.search(r"\b(?:override\s+)?(?:suspend\s+)?fun\s+([A-Za-z_][A-Za-z_0-9]*)\s*\(",l)
        if not m or l.lstrip().startswith(("//","*")): continue
        if n in ("TorrentClient.kt","ClientOperations.kt","ClientJobTransfer.kt") or re.search(r"\boverride\b",l) or n in ("Aria2Rpc.kt","BiglyBtRpc.kt") and not re.search(r"\bprivate\b",l):
            methods.append(f"{m[1]}:{i+1}")
    print("ADAPTER",n,";".join(methods))
    if n!="ClientOperations.kt":
        caps=[f"{i+1}:{l.strip()}" for i,l in enumerate(lines) if re.search(r"\b(?:TorrentCapability|ClientCapability|CapabilityState|CapabilityStatus)\.",l)]
        print("CAPS",n,";".join(caps[:60])[:5000])
# Canonical document paragraph/section inventory, without guessing binding status from keywords.
docs=[p for p in pathlib.Path("docs").glob("*.md") if not re.search(r"HISTORY|HANDOFF|AUDIT|CHECKPOINT|RESEARCH|RECONCILIATION-20|INVENTORY-20|USER-GOALS|2026-10|2026-11-0",p.name)]
docs+=list(pathlib.Path("docs/design").glob("*.md"))
for p in sorted(docs):
    lines=p.read_text(errors="replace").splitlines()
    heads=[f"{i+1}:{l.lstrip('# ')}" for i,l in enumerate(lines) if re.match(r"^#{1,4} ",l)]
    print("DOC_SECTIONS",str(p),len(lines),";".join(heads))
print("AUDIT_CENSUS_END")
