import pathlib,re,collections,subprocess,json,datetime
root=pathlib.Path(".")
def run(*args):
    return subprocess.check_output(args,text=True,encoding="utf-8",errors="replace").strip()
print("CENSUS SOURCE",run("git","rev-parse","HEAD"),run("git","rev-parse","HEAD^{tree}"))
src=[p for p in root.glob("app/src/main/**/*") if p.is_file() and p.suffix in (".kt",".java",".xml",".cpp",".h",".c")]
tests=[p for p in root.glob("app/src/**/*") if p.is_file() and p.suffix in (".kt",".java") and not p.as_posix().startswith("app/src/main/")]
texts={p:p.read_text(errors="replace").splitlines() for p in src}
print("SOURCE",len(src),"TEST",len(tests),"LINES",sum(map(len,texts.values())))
contracts=[p for p in sorted(root.glob("docs/*.md")) if not re.search(r"HISTORY|ARCHIVE|HANDOFF|AUDIT|CHECKPOINT|RESEARCH|WITNESS|REVIEW-20|RECONCILIATION-20|2026-11-0[3-9]|2026-10",p.name)]
contracts+=sorted(root.glob("docs/design/*.md"))
for p in contracts:
    s=p.read_text(errors="replace")
    heads=[l.lstrip("# ") for l in s.splitlines() if re.match(r"^#{1,3} ",l)]
    print("DOC",p.as_posix(),len(s.splitlines()),"HEADINGS",len(heads),"NORMATIVE_WORDS",len(re.findall(r"\b(?:must|shall|required|binding|acceptance|owner-approved)\b",s,re.I)))
symbols="""UniversalAddSourceSection UniversalAddAttemptOwner UniversalAddSubmission OriginalSourceRetirement SourceTorrentArchive LocalDownloadPlaces RemoteFolderPicker QrAddSourceButton TransferInventorySearch CombinedSelectedFileSearch CombinedTransfersScreen UnifiedTransferDetailPanel ConnectionRoster NativeClientSettingsTarget NativeBandwidthSettings NativeQueueSettings NativeDownloadsSettings NativeNetworkSettings NativeScheduleSettings NativeSeedingLimitSettings SettingsRegistry SmartRoutingEvaluator SmartRoutingAddSuggestion DiscoveryGate MediaEnrichmentDispatchPlanner StorageCleanupPreview RelocationPlanner SnapshotDocumentWriterV1 LocalMovedFolderRecovery LocalRenamedFileReview LocalReattachmentBackingProof LocalPayloadAccess RemotePathMapping LocalArchiveAutomaticRunner LocalArchiveControls LocalArchiveTransferActions LocalNestedZipReviewPanel LocalSevenZipDownloadsPublication LocalRarDownloadsExtraction LocalFileInspectionPanel LocalPreviewPanel LocalPreviewAccess LocalCrossSeedComparison PlexNameCheck MediaTechnicalDetails LocalTransferConditions LocalSpeedCalendarSettings LocalWatchdog LocalDataBudget LocalSpaceGuard LocalPeerProxySettings LocalNetworkIdentity LocalCompletionAutomationOptions LocalCompletionNotices LocalCompletionWatches TransferOutcomeSection TransferAnnotationsSection TransferObservationHistoryStore TransferSpeedHistoryStore DiscoveryWatch LocalWatchedFolderJobService DiscoverScreen ProwlarrClient MediaManagerConnectionPanel MediaManagerImport PortableSetupPanel SnapshotSettingsPreview InformationClipboard SelectableInformation TransferDetailCopyMenu TorrentIdentity TorrentV2Definition TorrentMetainfoReader LocalResumeDatabase UnifiedTransferKey ClientHashes BiglyBtQueueReview ReviewedAria2Queue TorrentMetainfoBuilder CreateTorrentScreen OwnedMediaStoreDocumentPublication ProtocolOperationReceipts FinishInOrderController TransferMoveControl RemotePeerBans TransferSwarmHealthSection SlowDownloadDiagnosisSection RemotePolicyLoop ProtocolPolicyLoop""".split()
for sym in symbols:
    pattern=re.compile(r"\b"+re.escape(sym)+r"\b")
    hit=[]; calls=[]
    for p,ls in texts.items():
        found=[i+1 for i,l in enumerate(ls) if pattern.search(l) and not l.strip().startswith(("import ","//","*","/*"))]
        if found:
            hit.append((p.name,found))
            actual=[i for i in found if re.search(r"\b"+re.escape(sym)+r"(?:\s*\(|\s*\.\s*\w+)",ls[i-1]) and not re.search(r"\b(?:class|object|fun|interface|typealias)\s+"+re.escape(sym)+r"\b",ls[i-1])]
            if actual: calls.append((p.name,actual))
    print("SYMBOL",sym,"FILES",len(hit),"CALL_FILES",len(calls),"LOC",";".join(f"{n}:{','.join(map(str,ix[:8]))}" for n,ix in calls))
# Broad text, route and platform capability signals; lexical census is not semantic proof.
for tag,pat in {
    "VPN":r"\b(?:VpnService|TRANSPORT_VPN|bindProcessToNetwork|bindSocket|NetworkCallback|listen_interfaces|outgoing_interfaces)\b",
    "CLOUD":r"\b(?:WebDav|WebDAV|Sftp|SFTP|FTPS|FtpClient|DriveClient|GoogleDrive|CloudDelivery|ExternalDelivery)\b",
    "SWARM_MERGE":r"\b(?:SwarmMerge|SwarmMerging|swarmMerge|injectPiece|addPiece|add_piece)\b",
    "SHARING":r"\b(?:WebRTC|WebTorrent|EmbeddedTracker|ShareFeed|PublicShareFeed)\b",
    "UNATTENDED":r"\b(?:autoAdd|autoStart|unattendedAdd|unattendedStart|enqueueAdd)\b",
    "COPY":r"\b(?:SelectionContainer|SelectableInformation|rememberInformationClipboard|setPrimaryClip)\b",
    "EXPANSION":r"\b(?:BitComet|BiglyBT|BiglyBt|Aria2|aria2|Synology|DownloadStation|uTorrent|UTorrent|Vuze|KTorrent)\b",
    "AUTOMATION":r"\b(?:Webhook|webhook|WhenIfThen|CompletionWatches|LocalCompletionWatches|RuleHistory|AutomationRule)\b"
}.items():
    rx=re.compile(pat)
    hits=[(p.name,[i+1 for i,l in enumerate(ls) if rx.search(l)]) for p,ls in texts.items()]
    hits=[(p,i) for p,i in hits if i]
    print("SIGNAL",tag,len(hits),";".join(f"{n}:{','.join(map(str,ix[:6]))}" for n,ix in hits))
print("CENSUS END")
