# qaMinified only (never release): keep the engine entry points that the
# instrumented smoke test calls directly, so R8 cannot remove or rewrite
# their signatures underneath a separately compiled test APK. Everything they
# call into (libtorrent4j JNI, alert callbacks, Compose UI) is still shrunk
# exactly as release would shrink it.
-keep class io.github.gamesbyian.chunks.engine.LocalTorrentEngine { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalEngineConfig { *; }
-keep class io.github.gamesbyian.chunks.engine.LocalAddResult** { *; }
-keep class io.github.gamesbyian.chunks.engine.LocalCommand** { *; }
-keep class io.github.gamesbyian.chunks.engine.LocalTransferStatus { *; }

# No renaming in qaMinified: the separately built test APK then needs no
# mapping. Shrinking and optimisation (the risky part for JNI) still run.
-dontobfuscate

# The instrumentation runs in the app's process and resolves the libraries it
# shares with the app (tracing, Kotlin, coroutines, Compose, AndroidX core and
# lifecycle) from the shrunk app APK. R8 removes members the app never calls,
# so AndroidJUnitRunner failed with NoSuchMethodError on androidx.tracing.Trace.
# Keep those shared libraries whole in qaMinified only; Chunks' own code and
# the libtorrent4j JNI path stay shrunk and optimised. Release shrinking of
# these libraries relies on their published consumer rules.
-keep class androidx.tracing.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.compose.** { *; }
-keep class androidx.core.** { *; }
-keep class androidx.lifecycle.** { *; }
-keep class androidx.activity.** { *; }
-keep class androidx.savedstate.** { *; }
-keep class androidx.annotation.** { *; }
-keep class androidx.collection.** { *; }

# Only QA: the separately compiled controlled HTTPS instrumentation can install
# its local counted source transport. The release source set has no override.
-keep class io.github.gamesbyian.chunks.DebugTorrentLinkTransportOverride { *; }
-keep interface io.github.gamesbyian.chunks.TorrentLinkTransport { *; }
-keep interface io.github.gamesbyian.chunks.TorrentLinkHop { *; }

# The separately compiled multipart archive instrumentation calls these app
# boundaries directly. Keep their QA signatures while shrinking their internal
# implementations and exercising the same isolated worker JNI entrypoint.
-keep class io.github.gamesbyian.chunks.ChunksThemeKt { public *** ChunksTheme(...); }
-keep class io.github.gamesbyian.chunks.EngineLocalDetailsPort { public <init>(...); }
-keep interface io.github.gamesbyian.chunks.LocalDetailsPort { public *; }
-keep class io.github.gamesbyian.chunks.LocalDetailsOperationsKt { public *** LocalDetailsOperations(...); }
# Separately compiled Compose archive instrumentation reads this stability field.
-keep class io.github.gamesbyian.chunks.DetailCopyOwner {
    public static int $stable;
    public <init>(java.lang.Object,java.lang.String,kotlin.jvm.functions.Function0,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep class io.github.gamesbyian.chunks.LocalDetailsRuns { public *; }
-keep class io.github.gamesbyian.chunks.LocalMutationFence { public *; }
-keep class io.github.gamesbyian.chunks.LocalScreenObservationRevision { public *; }
-keep class io.github.gamesbyian.chunks.LocalEngineHolder { public *; }
-keep class io.github.gamesbyian.chunks.LocalFileInspection { public *** review(...); public static *** INSTANCE; }
-keep class io.github.gamesbyian.chunks.LocalFileInspection$Review
-keep class io.github.gamesbyian.chunks.LocalCompletedMediaFiles { public <init>(...); public *** openPieceBoundary$app(...); }
-keep interface io.github.gamesbyian.chunks.media.inspection.MediaByteSource { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveInventory { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveInventory$Review { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveByteSnapshot { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveDiskStage { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveDiskStage$Companion { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveInputStage { public *; }
-keep class io.github.gamesbyian.chunks.ArchiveReadOnlyVolume { public *; }
# The separately compiled archive witness calls these publication and source-review members.
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalArchiveSourceCleanup {
    public static *** INSTANCE;
    public static *** check$default(...);
}
-keep class io.github.gamesbyian.chunks.LocalArchiveSourceCleanup$Check$Eligible {
    public long getBytes();
    public long getOutputBytes();
    public java.lang.String getOutputName();
}
-keep class io.github.gamesbyian.chunks.LocalArchiveSourceCleanup$Removal$Removed { public int getFiles(); }
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalSevenZipDownloadsPublication {
    public static *** INSTANCE;
    public java.lang.String requestedName(java.lang.String);
    public static *** extractAutomatically$default(...);
}
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalSevenZipDownloadsPublication$AllOutcome {
    public <init>(int,int,io.github.gamesbyian.chunks.LocalSevenZipDownloadsPublication$Outcome,java.lang.String,boolean,boolean,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep class io.github.gamesbyian.chunks.LocalSevenZipDownloadsPublication$Outcome$PreviouslyPublished {
    public java.lang.String getOperationId();
}
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalSevenZipDownloadsPublication$Outcome$Published {
    public *** getReceipt();
}
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalSevenZipInventory {
    public static *** INSTANCE;
    public *** review(io.github.gamesbyian.chunks.engine.LocalTorrentEngine,java.lang.String);
}
-keep class io.github.gamesbyian.chunks.LocalSevenZipInventory$Review { public java.util.List getGroups(); }
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalZipTransferExtraction {
    public static *** INSTANCE;
    public *** review(io.github.gamesbyian.chunks.engine.LocalTorrentEngine,java.lang.String);
    public boolean complete(io.github.gamesbyian.chunks.engine.LocalTransferFile);
    public java.lang.String operationId(android.content.Context,io.github.gamesbyian.chunks.LocalZipTransferExtraction$Review,io.github.gamesbyian.chunks.LocalZipTransferExtraction$Inspection$Verified,io.github.gamesbyian.chunks.LocalZipTransferExtraction$Member);
    public static *** extractAutomatically$default(...);
}
-keep class io.github.gamesbyian.chunks.LocalZipTransferExtraction$Inspection$Verified {
    public java.util.List getMembers();
}
-keep class io.github.gamesbyian.chunks.LocalZipTransferExtraction$Member {
    public java.lang.String getPath();
    public java.lang.String getSha256();
    public long getSize();
}
-keep class io.github.gamesbyian.chunks.LocalZipTransferExtraction$Outcome$Saved {
    public <init>(int,int,int,int,boolean,int,kotlin.jvm.internal.DefaultConstructorMarker);
}
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.LocalZipTransferExtraction$Review {
    public static *** copy$default(...);
    public *** getFull();
    public java.util.List getZips();
}
-keep class io.github.gamesbyian.chunks.model.SevenZipVolumeReview$Group { public java.util.List getFiles(); }
-keep,includedescriptorclasses class io.github.gamesbyian.chunks.rpc.TorrentV2Definition { public *** getIdentity(); }
-keep class io.github.gamesbyian.chunks.LocalArchiveOutputManifest$Manifest { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveOutputManifest$Member { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveOutputStage { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveControlsKt { public *** LocalArchiveOptions(...); public *** LocalArchiveTransferActions(...); }
-keep class io.github.gamesbyian.chunks.LocalArchiveAutomaticRunner { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveAutomaticSettings { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveAutomaticSettings$Values { public *; }
-keep class io.github.gamesbyian.chunks.LocalArchiveAutomaticSettings$Approval { public *; }
-keep class io.github.gamesbyian.chunks.LocalRarAndroidWorker { public *; }
# Installed 7z qualification calls the same worker supervisor through the test APK.
-keep class io.github.gamesbyian.chunks.LocalSevenZipAndroidWorker { public *; }
-keep class io.github.gamesbyian.chunks.storage.AnonymousZipReviewStageKt {
    public static java.io.FileDescriptor openAnonymousDiskFile(java.io.File);
}
-keep class io.github.gamesbyian.chunks.LocalRarDownloadsExtraction { public *; }
-keep class io.github.gamesbyian.chunks.LocalRarDownloadsExtraction$Manual** { public *; }
-keep class io.github.gamesbyian.chunks.LocalRarMember { public *** getMember(); public java.lang.String getRequestedName(); public *** getOperationId(); }
-keep class io.github.gamesbyian.chunks.LocalRarDownloadsExtraction$Outcome** { public *; }
-keep interface io.github.gamesbyian.chunks.LocalRarDownloadsExtraction$Worker { public *; }
-keep class io.github.gamesbyian.chunks.model.RarVolumeCandidates$Candidate { public *; }
-keep class io.github.gamesbyian.chunks.model.RarVolumeCandidates$Volume { public *; }
-keep enum io.github.gamesbyian.chunks.model.RarVolumeStructure { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan$CaptureBudget { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan$Piece { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalArchivePiecePlan$Slice { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalTransferFile { public *; }
-keep enum io.github.gamesbyian.chunks.engine.LocalTransferState { public *; }
-keep class io.github.gamesbyian.chunks.engine.LocalVerifiedPieceMap { public *; }
-keep class io.github.gamesbyian.chunks.rpc.TorrentMetainfoReader { public *** preview(...); public static *** INSTANCE; }
-keep class io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal { public static *** Companion; }
-keep class io.github.gamesbyian.chunks.storage.ExclusiveFsyncJournal$Companion { public *; }
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication {
    public *** publishVerified(...);
    public static *** INSTANCE;
}
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStoreDocumentPublication$Receipt { public *; }
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal { public static *** Companion; }
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal$Companion { public *; }
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal$Evidence { public *; }
-keep class io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal$Assessment { public *; }
-keep enum io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal$Phase { public *; }
-keep enum io.github.gamesbyian.chunks.storage.OwnedMediaStorePublicationJournal$Verdict { public *; }
